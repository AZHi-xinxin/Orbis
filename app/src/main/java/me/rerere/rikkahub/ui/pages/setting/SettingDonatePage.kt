package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.data.api.SponsorAPI
import me.rerere.rikkahub.data.model.Sponsor
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.utils.UiState
import org.koin.compose.koinInject

@Composable
fun SettingDonatePage() {
    val sponsorAPI = koinInject<SponsorAPI>()
    val colors = OrbisTheme.colors
    var reloadNonce by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf<UiState<List<Sponsor>>>(UiState.Loading) }

    LaunchedEffect(reloadNonce) {
        state = UiState.Loading
        state = runCatching {
            sponsorAPI.getSponsors(forceRefresh = reloadNonce > 0)
        }.fold(
            onSuccess = { UiState.Success(it) },
            onFailure = { UiState.Error(it) },
        )
    }

    OrbisSettingsScaffold(
        topBar = {
            OrbisSettingsTopBar(
                title = { Text("赞助与发电致谢") },
                subtitle = { Text("爱发电 · 沈止戈 · afdian.com/a/azhi1") },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = { reloadNonce++ }) {
                        Icon(
                            imageVector = HugeIcons.Refresh01,
                            contentDescription = "刷新赞助用户列表",
                            tint = colors.ink,
                        )
                    }
                },
            )
        },
    ) { padding ->
        val sponsorRows = remember(state) {
            (state as? UiState.Success<List<Sponsor>>)?.data.orEmpty().chunked(4)
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item("support-card") {
                OrbisSupportCard(showSponsorsShortcut = false)
            }
            item("sponsors-header") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.panel,
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = "爱发电赞助用户列表",
                                    color = colors.ink,
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = when (val current = state) {
                                        is UiState.Success -> "已同步近期 ${current.data.size} 位公开发电用户 · 谢谢每一份支持"
                                        is UiState.Loading -> "正在从爱发电同步公开赞助名单…"
                                        is UiState.Error -> "暂未获取到赞助名单，可点击重试"
                                        UiState.Idle -> ""
                                    },
                                    color = colors.mutedInk,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                )
                            }
                        }

                        when (val current = state) {
                            UiState.Idle, UiState.Loading -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 28.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(30.dp),
                                        strokeWidth = 2.5.dp,
                                        color = colors.indigo,
                                    )
                                }
                            }

                            is UiState.Error -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = current.error.message ?: "网络连接失败，请稍后重试",
                                        color = colors.mutedInk,
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.Center,
                                    )
                                    OutlinedButton(onClick = { reloadNonce++ }) {
                                        Text("重新加载")
                                    }
                                }
                            }

                            is UiState.Success -> {
                                if (current.data.isEmpty()) {
                                    Text(
                                        text = "暂无公开显示的赞助用户",
                                        color = colors.mutedInk,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(vertical = 12.dp),
                                    )
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                        sponsorRows.forEach { rowItems ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                rowItems.forEach { sponsor ->
                                                    SponsorAvatarTile(
                                                        sponsor = sponsor,
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                }
                                                repeat(4 - rowItems.size) {
                                                    Spacer(modifier = Modifier.weight(1f))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item("bottom-spacer") { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun SponsorAvatarTile(
    sponsor: Sponsor,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(colors.indigo.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = sponsor.userName.take(1).ifBlank { "✦" },
                color = colors.indigo,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (sponsor.avatar.isNotBlank()) {
                AsyncImage(
                    model = sponsor.avatar,
                    contentDescription = sponsor.userName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Text(
            text = sponsor.userName,
            style = MaterialTheme.typography.labelSmall,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
