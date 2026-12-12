package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.orbis.theme.isAiNativeTheme

import android.content.ClipData
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsTopBar as LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsScaffold as Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.Edit02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.orbis.orbisColorsFromColorScheme
import me.rerere.rikkahub.ui.pages.setting.components.PresetThemeButtonGroup
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.legacyThemeColorOptionEnabled
import me.rerere.rikkahub.ui.theme.resolveThemeForAppearance
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private val themeJson = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingThemePage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val clipboardManager = LocalClipboard.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val exportSuccessMsg = stringResource(R.string.setting_theme_page_export_success)
    val importSuccessMsg = stringResource(R.string.setting_theme_page_import_success)
    val dynamicColorActive = legacyThemeColorOptionEnabled(settings.dynamicColor)

    var showEditSheet by remember { mutableStateOf(false) }
    var editingTheme by remember { mutableStateOf<CustomTheme?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importOwner by remember { mutableStateOf<String?>(null) }
    var deletingTheme by remember { mutableStateOf<CustomTheme?>(null) }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_page_theme_setting)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (dynamicColorActive) {
                item("dynamicColorHint") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.setting_theme_page_dynamic_color_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (!dynamicColorActive) {
                item("presetThemes") {
                    Column(
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.setting_theme_page_preset_themes),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 8.dp)
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .background(MaterialTheme.colorScheme.surfaceBright)
                        ) {
                            PresetThemeButtonGroup(
                                themeId = resolveThemeForAppearance(settings.themeId, settings.customThemes).id,
                                modifier = Modifier.fillMaxWidth(),
                                onChangeTheme = {
                                    vm.updateSettings(settings.copy(themeId = it))
                                }
                            )
                        }
                    }
                }

                item("customThemesHeader") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_theme_page_custom_themes),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = {
                                    importOwner = settings.assistants.firstOrNull { it.id == settings.assistantId }?.id?.toString()
                                    showImportDialog = true
                                }
                            ) {
                                Icon(HugeIcons.FileImport, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED) "导入主题（JSON / ZIP）" else stringResource(R.string.setting_theme_page_import_theme))
                            }
                            FilledTonalButton(
                                onClick = {
                                    editingTheme = null
                                    showEditSheet = true
                                }
                            ) {
                                Icon(HugeIcons.PlusSign, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.setting_theme_page_add_theme))
                            }
                        }
                    }
                }

                if (settings.customThemes.isEmpty()) {
                    item("emptyCustomThemes") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.setting_theme_page_no_custom_themes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if(settings.customThemes.any { it.isAiNativeTheme() }) item("aiNativeThemes") {
                    me.rerere.rikkahub.ui.pages.setting.components.NativeThemePaletteGrid(
                        settings.customThemes.filter { it.isAiNativeTheme() },
                        settings.themeId,
                        onSelect={vm.updateSettings(settings.copy(themeId=it.id))},
                        onEdit={editingTheme=it.copy(id=Uuid.random().toString());showEditSheet=true},
                        onExport={theme ->scope.launch {
                            clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("theme",themeJson.encodeToString(theme))))
                            toaster.show(exportSuccessMsg,type=ToastType.Success)
                        }},
                        onDelete={deletingTheme=it},
                    )
                }

                items(settings.customThemes.filterNot { it.isAiNativeTheme() }, key = { it.id }) { theme ->
                    CustomThemeItem(
                        theme = theme,
                        isSelected = settings.themeId == theme.id,
                        onSelect = {
                            vm.updateSettings(settings.copy(themeId = theme.id))
                        },
                        onExport = {
                            val json = themeJson.encodeToString(theme)
                            scope.launch {
                                clipboardManager.setClipEntry(
                                    ClipEntry(ClipData.newPlainText("theme", json))
                                )
                            }
                            toaster.show(exportSuccessMsg, type = ToastType.Success)
                        },
                        onEdit = {
                            editingTheme = theme
                            showEditSheet = true
                        },
                        onDelete = {
                            deletingTheme = theme
                        }
                    )
                }
            }
        }
    }

    if (showEditSheet) {
        CustomThemeEditSheet(
            theme = editingTheme,
            onDismiss = { showEditSheet = false },
            onSave = { theme ->
                val newThemes = if (settings.customThemes.any { it.id == theme.id }) {
                    settings.customThemes.map { if (it.id == theme.id) theme else it }
                } else {
                    settings.customThemes + theme
                }
                vm.updateSettings(
                    settings.copy(
                        customThemes = newThemes,
                        themeId = theme.id
                    )
                )
                showEditSheet = false
            }
        )
    }

    if (showImportDialog && me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED) {
        me.rerere.rikkahub.ui.pages.orbis.ThemeLocalImportDialog(importOwner) { showImportDialog = false }
    } else if (showImportDialog) {
        ImportThemeDialog(
            onDismiss = { showImportDialog = false },
            onImport = { theme ->
                val importedTheme = theme.copy(id = Uuid.random().toString())
                vm.updateSettings(
                    settings.copy(
                        customThemes = settings.customThemes + importedTheme,
                        themeId = importedTheme.id
                    )
                )
                showImportDialog = false
                toaster.show(importSuccessMsg, type = ToastType.Success)
            }
        )
    }

    RikkaConfirmDialog(
        show = deletingTheme != null,
        title = stringResource(R.string.setting_theme_page_delete_theme_title),
        confirmText = stringResource(android.R.string.ok),
        dismissText = stringResource(android.R.string.cancel),
        onConfirm = {
            deletingTheme?.let { theme ->
                val newThemes = settings.customThemes.filter { it.id != theme.id }
                val newThemeId = if (settings.themeId == theme.id) PresetThemes.first().id else settings.themeId
                vm.updateSettings(settings.copy(customThemes = newThemes, themeId = newThemeId))
            }
            deletingTheme = null
        },
        onDismiss = { deletingTheme = null },
        text = {
            Text(stringResource(R.string.setting_theme_page_delete_theme_message))
        }
    )
}

@Composable
private fun CustomThemeItem(
    theme: CustomTheme,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onExport: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val darkMode = LocalDarkMode.current
    val scheme = theme.generateColorScheme(darkMode)

    ListItem(
        modifier = Modifier
            .padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable { onSelect() },
        headlineContent = { Text(theme.name.ifEmpty { "Unnamed" }) },
        leadingContent = {
            Box(contentAlignment = Alignment.Center) {
                Canvas(
                    modifier = Modifier
                        .clip(CircleShape)
                        .size(40.dp)
                ) {
                    drawRect(color = scheme.primaryContainer, size = size)
                    drawRect(
                        color = scheme.secondaryContainer,
                        size = size,
                        topLeft = Offset(x = size.width / 2, y = 0f)
                    )
                    drawRect(
                        color = if (theme.backgroundColorArgb != null) scheme.background else scheme.surfaceContainerHigh,
                        size = size,
                        topLeft = Offset(x = 0f, y = size.height / 2)
                    )
                    drawRect(
                        color = scheme.tertiaryContainer,
                        size = size,
                        topLeft = Offset(x = size.width / 2, y = size.height / 2)
                    )
                    drawCircle(
                        color = scheme.primary,
                        radius = if (isSelected) 10.dp.toPx() else 6.dp.toPx(),
                        center = Offset(x = size.width / 2, y = size.height / 2)
                    )
                }
                if (isSelected) {
                    Icon(
                        HugeIcons.Tick01,
                        contentDescription = null,
                        tint = scheme.onPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        },
        trailingContent = {
            Row {
                IconButton(onClick = onExport) {
                    Icon(HugeIcons.Copy01, null)
                }
                IconButton(onClick = onEdit) {
                    Icon(HugeIcons.Edit02, null)
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        HugeIcons.Delete02,
                        null,
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        colors = CustomColors.listItemColors,
    )
}

private val ACCENT_PALETTE_SWATCHES = listOf(
    0xFFE87CA3L, // 樱粉
    0xFFC9567AL, // 玫瑰
    0xFFE26D5AL, // 珊瑚
    0xFFD48A3BL, // 琥珀
    0xFFB8934AL, // 暖金
    0xFF6E9B63L, // 抹茶
    0xFF3F8F85L, // 青瓷
    0xFF4A88B8L, // 海盐
    0xFF3B63D9L, // 钴蓝
    0xFF62749EL, // 雾蓝
    0xFF7E64B8L, // 星紫
    0xFF8F5E88L, // 暮梅
    0xFF8B6B56L, // 咖啡
    0xFF5B606AL, // 墨灰
)

private val BACKGROUND_PALETTE_SWATCHES = listOf(
    0xFF808080L, // 纯中性灰（无色偏）
    0xFFE6D7C3L, // 暖奶油
    0xFFF2C6D6L, // 樱花粉
    0xFFF0CCB8L, // 桃杏
    0xFFC2D6BEL, // 抹茶雾
    0xFFB8D9D4L, // 薄荷青
    0xFFBDD4EAL, // 海盐蓝
    0xFFBDC7DCL, // 雾霾蓝
    0xFFD2C5E8L, // 薰衣草
    0xFFD6BECFL, // 暮梅
    0xFFC9B5A5L, // 咖啡棕
    0xFF3A3D42L, // 深炭墨
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomThemeEditSheet(
    theme: CustomTheme?,
    onDismiss: () -> Unit,
    onSave: (CustomTheme) -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    var currentTheme by remember {
        mutableStateOf(theme ?: CustomTheme())
    }
    val derivedLightScheme = remember(currentTheme) {
        currentTheme.generateColorScheme(false)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
        ) {
            Text(
                text = if (theme == null) stringResource(R.string.setting_theme_page_create_theme)
                else stringResource(R.string.setting_theme_page_edit_theme),
                style = MaterialTheme.typography.titleLarge,
            )

            Spacer(Modifier.height(16.dp))

            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                OutlinedTextField(
                    value = currentTheme.name,
                    onValueChange = { currentTheme = currentTheme.copy(name = it) },
                    label = { Text(stringResource(R.string.setting_theme_page_theme_name)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                ThemePreview(currentTheme)

                Text(
                    text = stringResource(R.string.setting_theme_page_primary_color),
                    style = MaterialTheme.typography.titleSmall,
                )
                ColorPickerRow(
                    color = Color(currentTheme.primaryColorArgb.toInt()),
                    swatches = ACCENT_PALETTE_SWATCHES,
                    onColorChange = {
                        currentTheme = currentTheme.copy(primaryColorArgb = it.toArgb().toLong() and 0xFFFFFFFFL)
                    }
                )

                ColorSectionHeader(
                    title = stringResource(R.string.setting_theme_page_secondary_color),
                    hasCustomValue = currentTheme.secondaryColorArgb != null,
                    onReset = { currentTheme = currentTheme.copy(secondaryColorArgb = null) },
                )
                ColorPickerRow(
                    color = if (currentTheme.secondaryColorArgb != null) {
                        Color(currentTheme.secondaryColorArgb!!.toInt())
                    } else {
                        derivedLightScheme.secondary
                    },
                    swatches = ACCENT_PALETTE_SWATCHES,
                    onColorChange = {
                        currentTheme = currentTheme.copy(secondaryColorArgb = it.toArgb().toLong() and 0xFFFFFFFFL)
                    }
                )

                ColorSectionHeader(
                    title = stringResource(R.string.setting_theme_page_tertiary_color),
                    hasCustomValue = currentTheme.tertiaryColorArgb != null,
                    onReset = { currentTheme = currentTheme.copy(tertiaryColorArgb = null) },
                )
                ColorPickerRow(
                    color = if (currentTheme.tertiaryColorArgb != null) {
                        Color(currentTheme.tertiaryColorArgb!!.toInt())
                    } else {
                        derivedLightScheme.tertiary
                    },
                    swatches = ACCENT_PALETTE_SWATCHES,
                    onColorChange = {
                        currentTheme = currentTheme.copy(tertiaryColorArgb = it.toArgb().toLong() and 0xFFFFFFFFL)
                    }
                )

                ColorSectionHeader(
                    title = "界面背景基调（可选）",
                    hasCustomValue = currentTheme.backgroundColorArgb != null,
                    onReset = { currentTheme = currentTheme.copy(backgroundColorArgb = null) },
                    inactiveActionLabel = "自选色值",
                    onInactiveAction = {
                        currentTheme = currentTheme.copy(
                            backgroundColorArgb = derivedLightScheme.surfaceContainerHigh.toArgb().toLong() and 0xFFFFFFFFL
                        )
                    },
                )
                Text(
                    text = if (currentTheme.backgroundColorArgb == null) {
                        "当前随主色自动柔和着色；点选下方色盘可独立定制全局白天/夜间页面底色与卡片基调（选第一个纯灰可去除色偏）。"
                    } else {
                        "已启用自定义背景基调，白天与夜间模式均自动保持文字对比度可读。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (currentTheme.backgroundColorArgb == null) {
                    PaletteSwatchGrid(
                        swatches = BACKGROUND_PALETTE_SWATCHES,
                        selectedArgb = null,
                        onSelect = { argb ->
                            currentTheme = currentTheme.copy(backgroundColorArgb = argb)
                        }
                    )
                } else {
                    ColorPickerRow(
                        color = Color(currentTheme.backgroundColorArgb!!.toInt()),
                        swatches = BACKGROUND_PALETTE_SWATCHES,
                        onColorChange = {
                            currentTheme = currentTheme.copy(backgroundColorArgb = it.toArgb().toLong() and 0xFFFFFFFFL)
                        }
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel))
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { onSave(currentTheme) },
                    enabled = currentTheme.name.isNotBlank()
                ) {
                    Text(stringResource(R.string.setting_theme_page_save))
                }
            }
        }
    }
}

@Composable
private fun ColorSectionHeader(
    title: String,
    hasCustomValue: Boolean,
    onReset: () -> Unit,
    inactiveActionLabel: String? = null,
    onInactiveAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
        )
        if (hasCustomValue) {
            TextButton(
                onClick = onReset,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text("恢复随主色", style = MaterialTheme.typography.labelMedium)
            }
        } else if (inactiveActionLabel != null && onInactiveAction != null) {
            TextButton(
                onClick = onInactiveAction,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text(inactiveActionLabel, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun PaletteSwatchGrid(
    swatches: List<Long>,
    selectedArgb: Int?,
    onSelect: (Long) -> Unit,
) {
    val outlineColor = MaterialTheme.colorScheme.outline
    val activeRingColor = MaterialTheme.colorScheme.onSurface
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        swatches.forEach { swatchArgb ->
            val swatchInt = swatchArgb.toInt()
            val swatchColor = Color(swatchInt)
            val isSelected = selectedArgb != null && ((selectedArgb and 0xFFFFFF) == (swatchInt and 0xFFFFFF))
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .border(
                        width = if (isSelected) 2.5.dp else 1.dp,
                        color = if (isSelected) activeRingColor else outlineColor.copy(alpha = 0.35f),
                        shape = CircleShape,
                    )
                    .clickable { onSelect(swatchArgb) },
                contentAlignment = Alignment.Center,
            ) {
                if (isSelected) {
                    Icon(
                        HugeIcons.Tick01,
                        contentDescription = null,
                        tint = if (swatchColor.luminance() > 0.45f) Color(0xFF1A1A1A) else Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportThemeDialog(
    onDismiss: () -> Unit,
    onImport: (CustomTheme) -> Unit,
) {
    var jsonText by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_theme_page_import_theme)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = jsonText,
                    onValueChange = {
                        jsonText = it
                        errorMessage = null
                    },
                    label = { Text("JSON") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 4,
                    maxLines = 8,
                    isError = errorMessage != null,
                    supportingText = errorMessage?.let { msg -> { Text(msg) } },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    try {
                        val theme = themeJson.decodeFromString<CustomTheme>(jsonText)
                        onImport(theme)
                    } catch (e: Exception) {
                        errorMessage = e.message
                    }
                },
                enabled = jsonText.isNotBlank()
            ) {
                Text(stringResource(R.string.setting_theme_page_import_theme))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
private fun ColorPickerRow(
    color: Color,
    swatches: List<Long> = ACCENT_PALETTE_SWATCHES,
    onColorChange: (Color) -> Unit,
) {
    val initialArgb = color.toArgb()
    val initialHsl = remember {
        FloatArray(3).also { ColorUtils.colorToHSL(initialArgb, it) }
    }
    var hue by remember { mutableFloatStateOf(initialHsl[0]) }
    var saturation by remember { mutableFloatStateOf(initialHsl[1]) }
    var lightness by remember { mutableFloatStateOf(initialHsl[2]) }
    var colorCode by remember { mutableStateOf(formatThemeHexCode(initialArgb)) }
    var colorCodeError by remember { mutableStateOf(false) }
    var lastEmittedArgb by remember { mutableIntStateOf(initialArgb) }

    LaunchedEffect(color) {
        val currentArgb = color.toArgb()
        if (currentArgb != lastEmittedArgb) {
            val nextHsl = FloatArray(3).also { ColorUtils.colorToHSL(currentArgb, it) }
            hue = nextHsl[0]
            saturation = nextHsl[1]
            lightness = nextHsl[2]
            colorCode = formatThemeHexCode(currentArgb)
            colorCodeError = false
            lastEmittedArgb = currentArgb
        }
    }

    fun updateFromHsl(newHue: Float, newSaturation: Float, newLightness: Float) {
        hue = newHue
        saturation = newSaturation
        lightness = newLightness
        val argb = ColorUtils.HSLToColor(floatArrayOf(newHue, newSaturation, newLightness))
        colorCode = formatThemeHexCode(argb)
        colorCodeError = false
        lastEmittedArgb = argb
        onColorChange(Color(argb))
    }

    fun updateFromArgb(argb: Int) {
        val nextHsl = FloatArray(3).also { ColorUtils.colorToHSL(argb, it) }
        hue = nextHsl[0]
        saturation = nextHsl[1]
        lightness = nextHsl[2]
        colorCode = formatThemeHexCode(argb)
        colorCodeError = false
        lastEmittedArgb = argb
        onColorChange(Color(argb))
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PaletteSwatchGrid(
            swatches = swatches,
            selectedArgb = color.toArgb(),
            onSelect = { swatchArgb -> updateFromArgb(swatchArgb.toInt()) },
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Canvas(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
            ) {
                drawCircle(color = color)
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("H", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(16.dp))
                    Slider(
                        value = hue,
                        onValueChange = {
                            updateFromHsl(it, saturation, lightness)
                        },
                        valueRange = 0f..360f,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("S", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(16.dp))
                    Slider(
                        value = saturation,
                        onValueChange = {
                            updateFromHsl(hue, it, lightness)
                        },
                        valueRange = 0f..1f,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("L", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(16.dp))
                    Slider(
                        value = lightness,
                        onValueChange = {
                            updateFromHsl(hue, saturation, it)
                        },
                        valueRange = 0f..1f,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        OutlinedTextField(
            value = colorCode,
            onValueChange = { value ->
                colorCode = value
                val parsedArgb = parseThemeColorCode(value)
                colorCodeError = parsedArgb == null
                if (parsedArgb != null) {
                    val parsedHsl = FloatArray(3).also { ColorUtils.colorToHSL(parsedArgb, it) }
                    hue = parsedHsl[0]
                    saturation = parsedHsl[1]
                    lightness = parsedHsl[2]
                    lastEmittedArgb = parsedArgb
                    onColorChange(Color(parsedArgb))
                }
            },
            label = { Text("色值（HEX / HSL）") },
            placeholder = { Text("#E87CA3 或 hsl(338 69% 70%)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            isError = colorCodeError,
            supportingText = if (colorCodeError) {
                { Text("请输入 #RRGGBB 或 hsl(338 69% 70%)") }
            } else {
                null
            },
        )
    }
}

private val hslNumberRegex = Regex("""[-+]?\d*\.?\d+""")
private val hexColorRegex = Regex("""^#?([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$""")

internal fun formatThemeHexCode(argb: Int): String =
    String.format(Locale.US, "#%06X", argb and 0xFFFFFF)

internal fun parseThemeColorCode(value: String): Int? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null
    val hexMatch = hexColorRegex.matchEntire(trimmed)
    if (hexMatch != null) {
        val digits = hexMatch.groupValues[1]
        val rgb = when (digits.length) {
            3 -> {
                val r = digits[0].digitToInt(16) * 17
                val g = digits[1].digitToInt(16) * 17
                val b = digits[2].digitToInt(16) * 17
                (r shl 16) or (g shl 8) or b
            }
            6 -> digits.toInt(16)
            8 -> digits.substring(2).toInt(16)
            else -> return null
        }
        return (0xFF shl 24) or (rgb and 0xFFFFFF)
    }
    val hsl = parseHslCode(trimmed) ?: return null
    return hslToArgb(hsl[0], hsl[1], hsl[2])
}

internal fun hslToArgb(hue: Float, saturation: Float, lightness: Float): Int {
    val h = ((hue % 360f) + 360f) % 360f
    val s = saturation.coerceIn(0f, 1f)
    val l = lightness.coerceIn(0f, 1f)
    val c = (1f - abs(2f * l - 1f)) * s
    val x = c * (1f - abs((h / 60f) % 2f - 1f))
    val m = l - c / 2f
    val (r1, g1, b1) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private fun parseHslCode(value: String): FloatArray? {
    val values = buildList {
        for (match in hslNumberRegex.findAll(value)) {
            add(match.value.toFloatOrNull() ?: return null)
            if (size == 3) break
        }
    }

    if (values.size != 3) return null

    val hue = values[0].coerceIn(0f, 360f)
    val saturation = parseHslPercentOrFraction(values[1]) ?: return null
    val lightness = parseHslPercentOrFraction(values[2]) ?: return null

    return floatArrayOf(hue, saturation, lightness)
}

private fun parseHslPercentOrFraction(value: Float): Float? {
    if (!value.isFinite()) return null
    return if (value > 1f) {
        (value / 100f).coerceIn(0f, 1f)
    } else {
        value.coerceIn(0f, 1f)
    }
}

@Composable
private fun ThemePreview(theme: CustomTheme) {
    val darkMode = LocalDarkMode.current
    val lightScheme = remember(theme) { theme.generateColorScheme(false) }
    val darkScheme = remember(theme) { theme.generateColorScheme(true) }
    val activeScheme = if (darkMode) darkScheme else lightScheme

    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "${stringResource(R.string.setting_theme_page_preview)}（白天 / 夜间实时同步）",
            style = MaterialTheme.typography.titleSmall,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OrbisModePreviewCard(
                label = "白天模式",
                scheme = lightScheme,
                dark = false,
                modifier = Modifier.weight(1f),
            )
            OrbisModePreviewCard(
                label = "夜间模式",
                scheme = darkScheme,
                dark = true,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(activeScheme.surfaceContainerLow)
                .border(1.dp, activeScheme.outlineVariant, RoundedCornerShape(14.dp))
                .padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            ColorSwatch(activeScheme.primary, "主色")
            ColorSwatch(activeScheme.secondary, "辅色")
            ColorSwatch(activeScheme.tertiary, "点缀")
            ColorSwatch(activeScheme.primaryContainer, "气泡")
            ColorSwatch(activeScheme.surfaceContainerHigh, "卡片")
            ColorSwatch(activeScheme.background, "底色")
        }
    }
}

@Composable
private fun OrbisModePreviewCard(
    label: String,
    scheme: androidx.compose.material3.ColorScheme,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = remember(scheme, dark) { orbisColorsFromColorScheme(scheme, dark) }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Brush.verticalGradient(listOf(colors.pageTop, colors.page)))
            .border(1.dp, colors.border, RoundedCornerShape(16.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.ink,
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(colors.accent)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text("按钮", fontSize = 9.sp, color = colors.onAccent)
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth(0.86f)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.panel)
                .border(0.5.dp, colors.border, RoundedCornerShape(10.dp))
                .padding(horizontal = 8.dp, vertical = 5.dp),
        ) {
            Text("界面卡片与助手消息", fontSize = 9.sp, color = colors.ink, maxLines = 1)
        }
        Box(
            modifier = Modifier
                .align(Alignment.End)
                .fillMaxWidth(0.76f)
                .clip(RoundedCornerShape(10.dp))
                .background(Brush.linearGradient(listOf(colors.tintedPanel, colors.sand)))
                .padding(horizontal = 8.dp, vertical = 5.dp),
        ) {
            Text("用户气泡配色", fontSize = 9.sp, color = colors.ink, maxLines = 1)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(99.dp))
                .background(colors.dock)
                .border(0.5.dp, colors.border, RoundedCornerShape(99.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("导航栏", fontSize = 8.sp, color = colors.mutedInk)
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(colors.star)
            )
            Text("设置", fontSize = 8.sp, color = colors.onDock)
        }
    }
}

@Composable
private fun ColorSwatch(color: Color, label: String) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Canvas(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
        ) {
            drawCircle(color = color)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
