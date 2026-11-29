package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.data.orbis.theme.nativeContextFrame
import me.rerere.rikkahub.data.orbis.theme.nativeContextMeter
import me.rerere.rikkahub.ui.components.message.ThemeRingDecoration

@Composable internal fun NativeThemePaletteGrid(themes: List<CustomTheme>, selected: String,
    onSelect: (CustomTheme)->Unit, onEdit: (CustomTheme)->Unit,
    onExport: (CustomTheme)->Unit, onDelete: (CustomTheme)->Unit) {
    val dark=LocalDarkMode.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val columns = ((maxWidth.value - 24f) / (96f * LocalDensity.current.fontScale)).toInt().coerceIn(1, 4)
    FlowRow(Modifier.fillMaxWidth().padding(12.dp),horizontalArrangement=Arrangement.spacedBy(4.dp),
        verticalArrangement=Arrangement.spacedBy(8.dp),maxItemsInEachRow=columns) {
        themes.forEach { theme -> key(theme.id) {
            var menu by remember { mutableStateOf(false) }
            Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                ThemePaletteButton(theme.generateColorScheme(dark),selected==theme.id,
                    Modifier.fillMaxWidth().testTag("native-theme-${theme.id}"),onClick={onSelect(theme)}) {
                    Text(theme.name,textAlign=TextAlign.Center,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Text("【AI设计】",style=MaterialTheme.typography.labelSmall,textAlign=TextAlign.Center,maxLines=1)
                }
                Box {
                    TextButton(onClick={menu=true},modifier=Modifier.testTag("native-theme-manage-${theme.id}")) {Text("···")}
                    DropdownMenu(menu,{menu=false}) {
                        DropdownMenuItem(text={Text("编辑副本")},onClick={menu=false;onEdit(theme)})
                        DropdownMenuItem(text={Text("导出")},onClick={menu=false;onExport(theme)})
                        DropdownMenuItem(text={Text("删除")},onClick={menu=false;onDelete(theme)})
                    }
                }
            }
        } }
        repeat((columns-themes.size%columns)%columns) {Spacer(Modifier.weight(1f))}
    }
    }
}

/** Real Material schemes and widgets, with synthetic text; no global theme/settings mutation. */
@Composable internal fun NativeThemePalettePreview(theme: CustomTheme) {
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        listOf(false,true).forEach { dark ->
            val scheme=remember(theme,dark) {theme.generateColorScheme(dark)}
            MaterialTheme(colorScheme=scheme) {
                Surface(color=scheme.background,contentColor=scheme.onBackground,shape=RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text(if(dark) "深色模式" else "浅色模式",style=MaterialTheme.typography.titleMedium)
                        ThemePaletteButton(scheme,false,Modifier.width(104.dp),onClick={}) {
                            Text(theme.name); Text("【AI设计】",style=MaterialTheme.typography.labelSmall)
                        }
                        Card {Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Text("会话与设置",style=MaterialTheme.typography.titleMedium)
                            Text("这是原生主题的文字和表面配色。",style=MaterialTheme.typography.bodyMedium)
                        }}
                        if (theme.nativeContextFrame() != null || theme.nativeContextMeter() != null) {
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                Box(Modifier.size(48.dp),contentAlignment=Alignment.Center) {
                                    me.rerere.rikkahub.ui.components.message.ThemeContextMeterView(theme.nativeContextMeter(), .66,
                                        scheme.primary, scheme.outlineVariant, Modifier.size(44.dp))
                                    theme.nativeContextFrame()?.let { ThemeRingDecoration(it,Modifier.fillMaxSize(),animate=false) }
                                    Text("66%",style=MaterialTheme.typography.labelSmall)
                                }
                                Text("用量环与外框 · 合成读数",style=MaterialTheme.typography.bodySmall)
                            }
                        }
                        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            Button(onClick={}) {Text("主要操作")}
                            FilledTonalButton(onClick={}) {Text("次要操作")}
                            Switch(checked=true,onCheckedChange={})
                        }
                    }
                }
            }
        }
    }
}
