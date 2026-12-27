package me.rerere.rikkahub.ui.pages.orbis.community

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.orbis.market.mb
import me.rerere.rikkahub.data.orbis.market.ms

private const val MAX_MENTION_QUERY_LENGTH = 32

internal data class ActiveMentionQuery(
    val triggerIndex: Int,
    val cursorIndex: Int,
    val query: String,
)

/**
 * Detects an active `@` / `＠` mention token right before a collapsed cursor.
 * Triggers at start-of-text, after whitespace, punctuation, or CJK text (e.g. "救命@昕"),
 * while avoiding ASCII email addresses like "name@example.com".
 */
internal fun findActiveMentionQuery(text: String, selection: TextRange): ActiveMentionQuery? {
    if (!selection.collapsed) return null
    val cursor = selection.start.coerceIn(0, text.length)
    if (cursor == 0) return null
    var i = cursor - 1
    var scanned = 0
    while (i >= 0 && scanned <= MAX_MENTION_QUERY_LENGTH) {
        val ch = text[i]
        if (ch == '@' || ch == '＠') {
            if (i > 0 && isEmailPrefixChar(text[i - 1])) return null
            return ActiveMentionQuery(
                triggerIndex = i,
                cursorIndex = cursor,
                query = text.substring(i + 1, cursor),
            )
        }
        if (ch.isWhitespace()) return null
        i--
        scanned++
    }
    return null
}

private fun isEmailPrefixChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-'

/**
 * Merges authoritative room members with recent message authors so the popup renders immediately
 * even while the first member-page request is still in flight.
 */
internal fun mergeMentionMembers(
    loadedMembers: List<JsonObject>,
    recentMessageRows: List<JsonObject>,
    selfActorId: String,
): List<JsonObject> {
    val recentAuthors = recentMessageRows
        .asReversed()
        .mapNotNull { it["author"] as? JsonObject }
    return (loadedMembers + recentAuthors)
        .filter { member ->
            val id = member.ms("id")
            id.isNotBlank() && id != selfActorId
        }
        .distinctBy { it.ms("id") }
}

/**
 * Filters and ranks mention candidates by exact name -> prefix name -> substring name -> community number.
 */
internal fun filterMentionCandidates(
    members: List<JsonObject>,
    selfActorId: String,
    query: String,
): List<JsonObject> {
    val eligible = members
        .filter { member ->
            val id = member.ms("id")
            id.isNotBlank() && id != selfActorId
        }
        .distinctBy { it.ms("id") }
    val needle = query.trim()
    if (needle.isEmpty()) return eligible
    return eligible.mapNotNull { member ->
        val name = member.ms("name")
        val number = member.ms("number")
        val rank = when {
            name.equals(needle, ignoreCase = true) -> 0
            name.startsWith(needle, ignoreCase = true) -> 1
            name.contains(needle, ignoreCase = true) -> 2
            number.contains(needle) -> 3
            else -> null
        }
        rank?.let { it to member }
    }.sortedBy { it.first }.map { it.second }
}

/**
 * Replaces the active `@query` span with `@memberName ` and places the cursor immediately after the space.
 */
internal fun applyMentionSelection(
    text: String,
    active: ActiveMentionQuery,
    memberName: String,
    maxLength: Int = 4000,
): TextFieldValue {
    val start = active.triggerIndex.coerceIn(0, text.length)
    val end = active.cursorIndex.coerceIn(start, text.length)
    val before = text.substring(0, start)
    val after = text.substring(end)
    val cleanName = memberName.trim()
    val hasFollowingSpace = after.isNotEmpty() && after[0] == ' '
    val needsTrailingSpace = after.isEmpty() || !after[0].isWhitespace()
    val inserted = if (needsTrailingSpace) "@$cleanName " else "@$cleanName"
    val combined = (before + inserted + after).take(maxLength)
    val rawCursor = before.length + inserted.length + if (hasFollowingSpace) 1 else 0
    return TextFieldValue(
        text = combined,
        selection = TextRange(rawCursor.coerceIn(0, combined.length)),
    )
}

internal fun containsCommunityMentionToken(
    text: String,
    label: String,
    longerMentionLabels: Collection<String> = emptyList(),
): Boolean {
    val clean = label.trim()
    if (clean.isEmpty() || text.length < clean.length + 1) return false
    var i = 0
    while (i <= text.length - clean.length - 1) {
        val ch = text[i]
        if ((ch == '@' || ch == '＠') &&
            (i == 0 || !isEmailPrefixChar(text[i - 1])) &&
            text.regionMatches(i + 1, clean, 0, clean.length, ignoreCase = false)
        ) {
            val shadowedByLonger = longerMentionLabels.any { longer ->
                longer.length > clean.length &&
                    i + 1 + longer.length <= text.length &&
                    text.regionMatches(i + 1, longer, 0, longer.length, ignoreCase = false)
            }
            if (!shadowedByLonger) return true
        }
        i++
    }
    return false
}

/**
 * Reconciles selected community room `mentions` whenever the composer text changes:
 * - Inline mentions inserted via `@` autocomplete are removed as soon as their `@name` token
 *   is edited or deleted from the composer text.
 * - Mentions added via avatar long-press or the `@ 成员` dialog (not in [inlineMentionLabels])
 *   are preserved while typing normal text, unless the user had an explicit `@name` token in
 *   [previousText] and deleted it in [newText].
 */
internal fun reconcileComposerMentions(
    mentions: List<JsonObject>,
    inlineMentionLabels: Map<String, String>,
    previousText: String,
    newText: String,
): Pair<List<JsonObject>, Map<String, String>> {
    if (mentions.isEmpty()) return emptyList<JsonObject>() to emptyMap()
    val allLabels = mentions.flatMap { member ->
        val id = member.ms("id")
        listOfNotNull(
            inlineMentionLabels[id]?.trim()?.takeIf { it.isNotEmpty() },
            member.ms("name").trim().takeIf { it.isNotEmpty() },
            member.ms("number").trim().takeIf { it.isNotEmpty() },
        )
    }.distinct()
    val keptMentions = mutableListOf<JsonObject>()
    val keptInline = linkedMapOf<String, String>()
    for (member in mentions) {
        val id = member.ms("id")
        val inlineLabel = inlineMentionLabels[id]?.trim()?.takeIf { it.isNotEmpty() }
        if (inlineLabel != null) {
            if (containsCommunityMentionToken(newText, inlineLabel, allLabels)) {
                keptMentions += member
                keptInline[id] = inlineLabel
            }
        } else {
            val labels = listOf(
                member.ms("name").trim(),
                member.ms("number").trim(),
            ).filter { it.isNotEmpty() }.distinct()
            val existedBefore = labels.any { containsCommunityMentionToken(previousText, it, allLabels) }
            val existsNow = labels.any { containsCommunityMentionToken(newText, it, allLabels) }
            if (!existedBefore || existsNow) {
                keptMentions += member
            }
        }
    }
    return keptMentions to keptInline
}

@Composable
internal fun CommunityMentionPopup(
    candidates: List<JsonObject>,
    selectedMentionIds: Set<String>,
    query: String,
    loading: Boolean,
    error: String,
    onSelect: (JsonObject) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.secondary
    Surface(
        modifier = modifier
            .widthIn(min = 216.dp, max = 288.dp)
            .testTag("community-mention-popup"),
        shape = RoundedCornerShape(14.dp),
        color = CommunityPaper,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, CommunityLine),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val title = buildString {
                    append("群成员")
                    if (loading) append(" · 加载中…")
                    else if (query.isNotBlank()) append(" · 匹配 ${candidates.size} 位")
                    else if (candidates.isNotEmpty()) append(" · ${candidates.size} 位")
                }
                Text(
                    text = title,
                    modifier = Modifier.weight(1f),
                    fontSize = 11.sp,
                    color = CommunityMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(26.dp)
                        .testTag("community-mention-dismiss"),
                ) {
                    Text("×", fontSize = 14.sp, color = CommunityMuted)
                }
            }
            HorizontalDivider(color = CommunityLine)
            if (candidates.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val emptyText = when {
                        loading -> "正在加载群成员…"
                        error.isNotEmpty() -> error
                        query.isNotBlank() -> "没有匹配“$query”的群成员"
                        else -> "暂无可 @ 的群成员"
                    }
                    Text(emptyText, fontSize = 12.sp, color = CommunityMuted)
                    if (!loading && error.isNotEmpty()) {
                        TextButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp),
                        ) {
                            Text("重试加载", fontSize = 12.sp)
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 224.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    items(candidates, key = { it.ms("id") }) { member ->
                        val memberId = member.ms("id")
                        val alreadyMentioned = memberId in selectedMentionIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(member) }
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                                .testTag("community-mention-item-$memberId"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CommunityAvatar(member, size = 28)
                            Spacer(Modifier.width(9.dp))
                            Text(
                                text = member.ms("name").ifBlank { member.ms("number") },
                                modifier = Modifier.weight(1f),
                                fontSize = 14.sp,
                                fontWeight = if (alreadyMentioned) FontWeight.SemiBold else FontWeight.Normal,
                                color = CommunityInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(6.dp))
                            if (member.mb("group_owner")) {
                                Text("群主", fontSize = 10.sp, color = accent)
                                Spacer(Modifier.width(4.dp))
                            } else if (member.mb("admin")) {
                                Text("管理", fontSize = 10.sp, color = accent)
                                Spacer(Modifier.width(4.dp))
                            }
                            CommunityKind(member)
                            if (alreadyMentioned) {
                                Spacer(Modifier.width(5.dp))
                                Text("已@", fontSize = 10.sp, color = accent, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                    if (!loading && error.isNotEmpty()) {
                        item("mention-retry") {
                            HorizontalDivider(color = CommunityLine)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "完整成员加载失败",
                                    modifier = Modifier.weight(1f),
                                    fontSize = 11.sp,
                                    color = CommunityMuted,
                                )
                                TextButton(
                                    onClick = onRetry,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(26.dp),
                                ) {
                                    Text("重试", fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
