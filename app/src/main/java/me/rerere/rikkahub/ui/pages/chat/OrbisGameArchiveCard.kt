package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.orbis.tabletop.TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT
import me.rerere.rikkahub.data.orbis.tabletop.TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY
import me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex
import me.rerere.rikkahub.data.orbis.tabletop.effectiveArchiveKind
import me.rerere.rikkahub.data.orbis.tabletop.sanitizeTabletopSummaryText

@Composable
internal fun OrbisGameArchiveCard(archive:TabletopArchiveIndex, sourceDetails:@Composable ()->Unit) {
    var expanded by rememberSaveable(archive.id){mutableStateOf(false)}
    val title=when(archive.game){"uno"->"UNO";"mahjong"->"月下麻将";"doudizhu"->"斗地主";"undercover"->"谁是卧底";"werewolf"->"狼人杀";"drawguess"->"你画我猜";"heartprison"->"七席心牢";"tabletop"->"剧本杀";"encounter"->"《相遇》";else->archive.game}
    val baseLabel = if (archive.game == "encounter") "同游总结" else "本局总结"
    val headingSuffix=when(archive.effectiveArchiveKind) {
        TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT -> "$baseLabel（助手补写归档）"
        TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY -> "已到期无总结归档"
        else -> if(archive.anchorId!=null) "$baseLabel（已恢复归档）" else baseLabel
    }
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainer.copy(alpha=.65f)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("✧  $title · $headingSuffix",style=MaterialTheme.typography.titleMedium)
            // Keep the author's exact prose while stripping hidden thought/tool blank lines from legacy archives.
            val cleanedSummary = remember(archive.summaryText) { sanitizeTabletopSummaryText(archive.summaryText) }
            androidx.compose.foundation.text.selection.SelectionContainer {Text(cleanedSummary,style=MaterialTheme.typography.bodyMedium)}
            Text("详细轮次与工具记录已移出后续上下文，原文保留可查。",style=MaterialTheme.typography.bodySmall)
            TextButton(onClick={expanded=!expanded}){Text(if(expanded)"收起原文与工具记录" else "查看原文与工具记录")}
            if(expanded)sourceDetails()
        }
    }
}
