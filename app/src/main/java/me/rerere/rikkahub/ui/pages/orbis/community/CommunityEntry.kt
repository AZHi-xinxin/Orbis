package me.rerere.rikkahub.ui.pages.orbis.community

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import me.rerere.rikkahub.data.orbis.community.CommunityClient
import me.rerere.rikkahub.data.orbis.community.CommunityScreenCache
import me.rerere.rikkahub.data.orbis.community.communityNextRoomsOffset
import me.rerere.rikkahub.data.orbis.community.computeCommunityUnreadCount
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme

private const val COMMUNITY_ENTRY_IDENTITY_REFRESH_MS = 10 * 60 * 1000L

/** Human-only foreground indicator. No model request, push notification or read receipt. */
@Composable internal fun CommunityEntry(assistantId: String) {
    val context=LocalContext.current.applicationContext
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val account=remember(context) { MarketClient(context) }
    var open by remember { mutableStateOf(false) }
    var unread by remember { mutableIntStateOf(0) }
    LaunchedEffect(account,lifecycle,open) {
        if(open) return@LaunchedEffect
        var cachedOwner: String? = null
        var cachedApi: CommunityClient? = null
        var cachedHumanId: String? = null
        var identityRefreshedAtMs = 0L
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(true) {
                try {
                    val session = account.loadSessionUiState()
                    val owner = session.owner
                    if (!session.hasSession || owner.isNullOrBlank()) {
                        cachedOwner?.let(CommunityScreenCache::clear)
                        cachedOwner = null
                        cachedApi = null
                        cachedHumanId = null
                        identityRefreshedAtMs = 0L
                        unread = 0
                    } else {
                        if (cachedOwner != owner || cachedApi == null) {
                            cachedOwner = owner
                            cachedApi = CommunityClient(context, initialOwner = owner)
                            cachedHumanId = null
                            identityRefreshedAtMs = 0L
                        }
                        val api = cachedApi!!
                        val now = System.currentTimeMillis()
                        if (cachedHumanId.isNullOrBlank()) {
                            cachedHumanId = api.readCachedIdentities()
                                .singleOrNull { it.ms("kind") == "human" }?.ms("id")
                                ?.takeIf { it.isNotBlank() }
                            if (!cachedHumanId.isNullOrBlank() && identityRefreshedAtMs == 0L) {
                                identityRefreshedAtMs = now
                            }
                        }
                        if (cachedHumanId.isNullOrBlank() ||
                            (identityRefreshedAtMs > 0L && now - identityRefreshedAtMs >= COMMUNITY_ENTRY_IDENTITY_REFRESH_MS)
                        ) {
                            cachedHumanId = api.identities()
                                .singleOrNull { it.ms("kind") == "human" }?.ms("id")
                                ?.takeIf { it.isNotBlank() }
                            identityRefreshedAtMs = now
                        }
                        val humanId = cachedHumanId
                        unread = if (humanId.isNullOrBlank()) {
                            0
                        } else {
                            val page1 = try {
                                api.get("/rooms?limit=50", humanId)
                            } catch (problem: MarketProblem) {
                                if (problem.status in setOf(400, 403, 404)) {
                                    // Cached actor may have rotated; refresh identities once and retry.
                                    val refreshedHuman = api.identities()
                                        .singleOrNull { it.ms("kind") == "human" }?.ms("id")
                                        ?.takeIf { it.isNotBlank() }
                                    cachedHumanId = refreshedHuman
                                    identityRefreshedAtMs = System.currentTimeMillis()
                                    if (refreshedHuman.isNullOrBlank()) null
                                    else api.get("/rooms?limit=50", refreshedHuman)
                                } else {
                                    throw problem
                                }
                            }
                            if (page1 == null) {
                                0
                            } else {
                                val activeHumanId = cachedHumanId ?: humanId
                                val firstItems = page1.ma("items")
                                val nextOffset = communityNextRoomsOffset(page1, pageLimit = 50)
                                val rooms = if (nextOffset != null) {
                                    firstItems + api.get("/rooms?limit=50&offset=$nextOffset", activeHumanId).ma("items")
                                } else {
                                    firstItems
                                }
                                CommunityScreenCache.putRooms(api.owner, activeHumanId, rooms)
                                computeCommunityUnreadCount(rooms)
                            }
                        }
                    }
                } catch(e:CancellationException) { throw e }
                catch(e:MarketProblem) {
                    if (e.status == 401) {
                        cachedOwner?.let(CommunityScreenCache::clear)
                        cachedOwner = null
                        cachedApi = null
                        cachedHumanId = null
                    }
                    unread = 0
                }
                catch(_:Exception) { unread=0 }
                delay(30_000)
            }
        }
    }
    CommunityEntryButton(unread=unread,onClick={ open=true })
    if(open) CommunityPage(assistantId) { open=false }
}

@Composable
internal fun CommunityEntryButton(unread: Int, onClick: () -> Unit, modifier: Modifier=Modifier) {
    // Both pieces reserve their own space outside the circular touch feedback clip.
    // The slot grows with accessibility fonts, so neither digits nor the icon are hidden.
    Box(modifier.sizeIn(minWidth=40.dp,minHeight=40.dp)) {
        IconButton(onClick=onClick,modifier=Modifier.matchParentSize().semantics {
            contentDescription=if(unread>0) "打开社区，$unread 条未读群消息" else "打开社区"
        }) { }
        Column(Modifier.align(Alignment.Center),horizontalAlignment=Alignment.CenterHorizontally) {
            if(unread>0) Badge(modifier=Modifier.align(Alignment.End).testTag("community-unread-badge")) {
                Text(if(unread>99) "99+" else unread.toString(),maxLines=1)
            }
            Text("♧",modifier=Modifier.testTag("community-entry-icon"),fontSize=23.sp,color=me.rerere.rikkahub.ui.pages.orbis.orbisHeaderIconColor())
        }
    }
}
