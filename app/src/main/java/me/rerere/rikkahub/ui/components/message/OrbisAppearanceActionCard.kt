package me.rerere.rikkahub.ui.components.message

import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.OrbisBubbleStyle
import me.rerere.rikkahub.data.model.OrbisProcessCardStyle
import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.withAppearanceForStyle
import me.rerere.rikkahub.data.orbis.theme.MaterialThemePreset
import me.rerere.rikkahub.data.orbis.theme.ThemeRef
import me.rerere.rikkahub.data.orbis.theme.ThemeState
import me.rerere.rikkahub.data.orbis.theme.importThemeImage
import me.rerere.rikkahub.data.orbis.theme.openThemes
import me.rerere.rikkahub.ui.floating.FLOATING_CARD_MAX_OPACITY
import me.rerere.rikkahub.ui.floating.FLOATING_CARD_MIN_OPACITY
import me.rerere.rikkahub.ui.floating.OrbisFloatingCardPreset
import me.rerere.rikkahub.ui.floating.OrbisFloatingTextColorOption
import me.rerere.rikkahub.ui.pages.orbis.OrbisSeason
import me.rerere.rikkahub.ui.theme.isDeepSeekAppearance
import me.rerere.rikkahub.ui.theme.presets.DeepSeekThemeId
import me.rerere.rikkahub.ui.theme.presets.OrbisThemePreset
import me.rerere.rikkahub.ui.theme.resolveThemeForAppearance
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Lightweight read-only summary of an already-installed official Market popup skin. */
internal data class OrbisInstalledPopupSkinSummary(
    val id: String,
    val name: String,
    val base: String,
    val opacity: Float,
)

internal val ORBIS_APPEARANCE_TARGETS: Set<String> = setOf(
    "floating_popup_preset",
    "floating_popup_skin",
    "floating_popup_enabled",
    "chat_material_preset",
    "chat_theme",
    "system_palette",
    "bubble_style",
    "process_card_style",
    "appearance_toggle",
)

internal data class OrbisAppearanceToggleSpec(
    val key: String,
    val title: String,
    val subtitle: String,
    val portalDestinationId: String,
)

internal val ORBIS_APPEARANCE_TOGGLE_SPECS: Map<String, OrbisAppearanceToggleSpec> = listOf(
    OrbisAppearanceToggleSpec(
        key = "floating_stars",
        title = "季节漂浮物",
        subtitle = "聊天背景上的柔和飘落星点/花瓣装饰",
        portalDestinationId = "appearance_bubbles",
    ),
    OrbisAppearanceToggleSpec(
        key = "reduce_motion",
        title = "减少动效",
        subtitle = "关闭或减弱界面过渡与漂浮动效，阅读更安静省电",
        portalDestinationId = "appearance_bubbles",
    ),
    OrbisAppearanceToggleSpec(
        key = "long_press_bubble_actions",
        title = "将气泡功能改为长按",
        subtitle = "隐藏消息下方操作图标与用量条，长按气泡弹出快捷菜单",
        portalDestinationId = "appearance_bubbles",
    ),
    OrbisAppearanceToggleSpec(
        key = "compact_thinking_and_tools",
        title = "气泡上方单行收起思考与工具",
        subtitle = "把已完成的思考和工具调用收成气泡上方精致窄条",
        portalDestinationId = "appearance_bubbles",
    ),
).associateBy { it.key }

internal data class OrbisPaletteOption(
    val id: String,
    val title: String,
    val isCustom: Boolean = false,
)

internal fun selectableOrbisPaletteOptions(settings: Settings): List<OrbisPaletteOption> = buildList {
    add(OrbisPaletteOption(OrbisThemePreset.id, "Orbis · 星夜与奶油"))
    add(OrbisPaletteOption(DeepSeekThemeId, "DeepSeek · 极简蓝白"))
    OrbisSeason.entries.filter { it != OrbisSeason.NONE }.forEach { season ->
        add(OrbisPaletteOption(season.themeId, "Orbis · ${season.title}"))
    }
    settings.customThemes.forEach { custom ->
        add(OrbisPaletteOption(custom.id, custom.name.ifBlank { "自定义色盘" }, isCustom = true))
    }
}

internal fun resolveBubbleStyleOrNull(raw: String?): OrbisBubbleStyle? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
    "silk", "云绸" -> OrbisBubbleStyle.SILK
    "glass", "星雾" -> OrbisBubbleStyle.GLASS
    "stars", "星芒" -> OrbisBubbleStyle.STARS
    "book", "书页" -> OrbisBubbleStyle.BOOK
    else -> null
}

internal fun bubbleStyleLabel(style: OrbisBubbleStyle): String = when (style) {
    OrbisBubbleStyle.SILK -> "云绸"
    OrbisBubbleStyle.GLASS -> "星雾"
    OrbisBubbleStyle.STARS -> "星芒"
    OrbisBubbleStyle.BOOK -> "书页"
}

internal fun resolveProcessCardStyleOrNull(raw: String?): OrbisProcessCardStyle? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
    "match_bubble", "同款气泡框" -> OrbisProcessCardStyle.MATCH_BUBBLE
    "frosted", "柔和磨砂" -> OrbisProcessCardStyle.FROSTED
    "minimal", "极简轻透" -> OrbisProcessCardStyle.MINIMAL
    "borderless", "无边框" -> OrbisProcessCardStyle.BORDERLESS
    else -> null
}

internal fun processCardStyleLabel(style: OrbisProcessCardStyle): String = when (style) {
    OrbisProcessCardStyle.MATCH_BUBBLE -> "同款气泡框"
    OrbisProcessCardStyle.FROSTED -> "柔和磨砂"
    OrbisProcessCardStyle.MINIMAL -> "极简轻透"
    OrbisProcessCardStyle.BORDERLESS -> "无边框"
}

internal fun resolveMaterialThemePresetOrNull(raw: String?): MaterialThemePreset? {
    val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (norm.isEmpty()) return null
    return MaterialThemePreset.entries.firstOrNull {
        it.id == norm || it.key == norm || it.title.lowercase(Locale.ROOT) == norm
    } ?: when (norm) {
        "雾蓝", "雾蓝毛玻璃", "毛玻璃" -> MaterialThemePreset.FROSTED
        "流光", "液态玻璃" -> MaterialThemePreset.LIQUID
        "静澜", "静态液态玻璃" -> MaterialThemePreset.LIQUID_STILL
        "霜花", "冰玻璃" -> MaterialThemePreset.ICE
        else -> null
    }
}

internal fun resolveFloatingPresetExplicitOrNull(raw: String?): OrbisFloatingCardPreset? {
    val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (norm.isEmpty()) return null
    OrbisFloatingCardPreset.entries.firstOrNull {
        it.key == norm || it.shortLabel == norm || it.label.lowercase(Locale.ROOT) == norm
    }?.let { return it }
    return when (norm) {
        "frosted", "mist_blue", "雾蓝", "雾蓝毛玻璃" -> OrbisFloatingCardPreset.MIST_BLUE
        "liquid-still", "liquid_still", "still_water", "静澜" -> OrbisFloatingCardPreset.STILL_WATER
        "ice", "ice_flower", "霜花", "冰玻璃" -> OrbisFloatingCardPreset.ICE_FLOWER
        "dark", "night_glass", "暗雾", "暗雾磨砂" -> OrbisFloatingCardPreset.FROSTED_GLASS
        "light", "冰透", "冰透玻璃" -> OrbisFloatingCardPreset.FROSTED_LIGHT
        "blue", "蓝白", "蓝白简洁", "ds" -> OrbisFloatingCardPreset.DEEPSEEK_OFFICIAL
        else -> null
    }
}

internal fun resolveFloatingTextColorOptionKeyOrNull(raw: String?): String? {
    val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (norm.isEmpty()) return null
    OrbisFloatingTextColorOption.entries.firstOrNull {
        it.key == norm || it.label == norm
    }?.let { return it.key }
    return null
}

internal fun normalizeFloatingOpacityOrNull(raw: Double?): Float? {
    if (raw == null || !raw.isFinite()) return null
    val asFraction = if (raw > 1.0 && raw <= 100.0) raw / 100.0 else raw
    return asFraction.toFloat().coerceIn(FLOATING_CARD_MIN_OPACITY, FLOATING_CARD_MAX_OPACITY)
}

internal fun buildOrbisAppearanceCatalogJson(
    settings: Settings,
    assistantId: String,
    installedPopupSkins: List<OrbisInstalledPopupSkinSummary>,
    themeState: ThemeState?,
): JsonObject {
    val ds = settings.displaySetting
    val isDeepSeek = isDeepSeekAppearance(resolveThemeForAppearance(settings.themeId, settings.customThemes))
    val appearance = ds.appearanceForStyle(isDeepSeek)
    val activePopupPreset = OrbisFloatingCardPreset.fromKey(ds.floatingChatStyle)
    val activePopupSkin = ds.floatingChatSkinId?.let { sid -> installedPopupSkins.firstOrNull { it.id == sid } }
    val palettes = selectableOrbisPaletteOptions(settings)
    val activeThemeEntry = themeState?.active?.let { ref ->
        themeState.entries.firstOrNull { it.id == ref.id }
    }
    return buildJsonObject {
        put("ok", true)
        put("catalog_only", true)
        put("assistant_id", assistantId)
        put("current", buildJsonObject {
            put("floating_popup_enabled", ds.enableFloatingChatWindow)
            put("floating_popup_preset", activePopupPreset.key)
            put("floating_popup_preset_label", activePopupPreset.label)
            activePopupSkin?.let {
                put("floating_popup_skin_id", it.id)
                put("floating_popup_skin_name", it.name)
            }
            ds.floatingChatOpacity?.let { put("floating_popup_opacity", it) }
            ds.floatingChatTextColor?.let { put("floating_popup_text_color", it) }
            put("system_palette_id", settings.themeId)
            put("chat_theme_active_id", themeState?.active?.id ?: "original")
            put("chat_theme_active_name", activeThemeEntry?.versions?.lastOrNull()?.body?.name ?: "原生外观")
            put("bubble_style", appearance.bubbleStyle.name.lowercase(Locale.ROOT))
            put("process_card_style", appearance.processCardStyle.name.lowercase(Locale.ROOT))
            put("floating_stars", appearance.floatingStars)
            put("reduce_motion", appearance.reduceMotion)
            put("long_press_bubble_actions", ds.longPressBubbleActions)
            put("compact_thinking_and_tools", ds.compactThinkingAndTools)
        })
        put("floating_popup_presets", buildJsonArray {
            OrbisFloatingCardPreset.entries.forEach { preset ->
                add(buildJsonObject {
                    put("value", preset.key)
                    put("label", preset.label)
                    put("adjustable", preset.finish == null)
                })
            }
        })
        put("floating_popup_text_colors", buildJsonArray {
            OrbisFloatingTextColorOption.entries.forEach { opt ->
                add(buildJsonObject { put("key", opt.key); put("label", opt.label) })
            }
        })
        put("installed_floating_popup_skins", buildJsonArray {
            installedPopupSkins.forEach { skin ->
                add(buildJsonObject {
                    put("value", skin.id)
                    put("name", skin.name)
                    put("base", skin.base)
                })
            }
        })
        put("chat_material_presets", buildJsonArray {
            MaterialThemePreset.entries.forEach { preset ->
                add(buildJsonObject {
                    put("value", preset.id)
                    put("label", preset.title)
                    put("description", preset.description)
                })
            }
        })
        put("installed_chat_themes", buildJsonArray {
            add(buildJsonObject { put("value", "original"); put("name", "原生外观（取消主题包）") })
            themeState?.entries.orEmpty().forEach { entry ->
                val latest = entry.versions.lastOrNull() ?: return@forEach
                add(buildJsonObject {
                    put("value", entry.id)
                    put("name", latest.body.name)
                    put("author_role", entry.authorRole)
                    put("revision", latest.revision)
                })
            }
        })
        put("system_palettes", buildJsonArray {
            palettes.forEach { p ->
                add(buildJsonObject {
                    put("value", p.id)
                    put("label", p.title)
                    if (p.isCustom) put("custom", true)
                })
            }
        })
        put("bubble_styles", buildJsonArray {
            OrbisBubbleStyle.entries.forEach { st ->
                add(buildJsonObject { put("value", st.name.lowercase(Locale.ROOT)); put("label", bubbleStyleLabel(st)) })
            }
        })
        put("process_card_styles", buildJsonArray {
            OrbisProcessCardStyle.entries.forEach { st ->
                add(buildJsonObject { put("value", st.name.lowercase(Locale.ROOT)); put("label", processCardStyleLabel(st)) })
            }
        })
        put("appearance_toggles", buildJsonArray {
            ORBIS_APPEARANCE_TOGGLE_SPECS.values.forEach { spec ->
                add(buildJsonObject { put("target_key", spec.key); put("title", spec.title) })
            }
        })
        put("note", "只读目录。传 appearance_target 与对应 appearance_value（或 enabled/target_key）即可递出由人类亲手点击才生效的一键美化确认卡。")
    }
}

internal data class OrbisAppearanceCardPreview(
    val title: String,
    val description: String,
    val statusLabel: String,
    val actionButtonLabel: String,
    val alreadySatisfied: Boolean,
    val actionable: Boolean,
    val secondaryLabel: String,
    val secondaryDestinationId: String,
)

internal fun resolveOrbisAppearancePreview(
    card: OrbisActionCardData,
    settings: Settings,
    currentOwnerAssistantId: String,
    installedPopupSkinName: String? = null,
    themeState: ThemeState? = null,
): OrbisAppearanceCardPreview {
    val target = card.appearanceTarget.orEmpty()
    val value = card.appearanceValue.orEmpty()
    val ds = settings.displaySetting
    val isDeepSeek = isDeepSeekAppearance(resolveThemeForAppearance(settings.themeId, settings.customThemes))
    val appearance = ds.appearanceForStyle(isDeepSeek)

    if (target in setOf("chat_material_preset", "chat_theme") &&
        (card.ownerAssistantId.isNullOrBlank() || card.ownerAssistantId != currentOwnerAssistantId)
    ) {
        return OrbisAppearanceCardPreview(
            title = card.title,
            description = "该主题切换卡属于另一位助手，不能跨助手修改当前聊天外观。",
            statusLabel = "非当前助手",
            actionButtonLabel = "不可操作",
            alreadySatisfied = false,
            actionable = false,
            secondaryLabel = "去主题工作室",
            secondaryDestinationId = "appearance_theme_store",
        )
    }

    return when (target) {
        "floating_popup_preset" -> {
            val preset = resolveFloatingPresetExplicitOrNull(value) ?: OrbisFloatingCardPreset.MIST_BLUE
            val adjustable = preset.finish == null
            val desiredOpacity = if (adjustable) card.appearanceOpacity else null
            val desiredColor = if (adjustable) card.appearanceTextColor else null
            val currentPreset = OrbisFloatingCardPreset.fromKey(ds.floatingChatStyle)
            val opacityMatches = !adjustable || desiredOpacity == null ||
                (ds.floatingChatOpacity != null && abs(ds.floatingChatOpacity - desiredOpacity) < 0.015f)
            val colorMatches = !adjustable || desiredColor == null ||
                (desiredColor == "auto" && (ds.floatingChatTextColor == null || ds.floatingChatTextColor == "auto")) ||
                ds.floatingChatTextColor.equals(desiredColor, ignoreCase = true)
            val done = ds.floatingChatSkinId == null && currentPreset == preset && opacityMatches && colorMatches
            val extras = buildList {
                if (desiredOpacity != null) add("不透明度 ${(desiredOpacity * 100f).roundToInt()}%")
                if (desiredColor != null) {
                    val cLabel = OrbisFloatingTextColorOption.fromKey(desiredColor).label
                    add("字色 $cLabel")
                }
            }.joinToString(" · ")
            val detail = if (extras.isNotEmpty()) {
                "${preset.subtitle}（同时设置 $extras）。"
            } else {
                "${preset.subtitle}。"
            }
            OrbisAppearanceCardPreview(
                title = "切换后台悬浮窗为「${preset.label}」",
                description = if (done) "后台悬浮回复窗当前已是「${preset.label}」。" else detail,
                statusLabel = if (done) "当前已生效" else "待确认切换",
                actionButtonLabel = if (done) "已生效" else "一键切换",
                alreadySatisfied = done,
                actionable = !done,
                secondaryLabel = "去悬浮窗设置",
                secondaryDestinationId = "setting_notification",
            )
        }

        "floating_popup_skin" -> {
            val skinName = installedPopupSkinName ?: card.appearanceDisplayName ?: "已下载弹窗皮肤"
            val missing = installedPopupSkinName == null && card.appearanceDisplayName != null && false
            val available = installedPopupSkinName != null
            val done = available && ds.floatingChatSkinId == value
            OrbisAppearanceCardPreview(
                title = "应用弹窗皮肤「$skinName」",
                description = when {
                    !available -> "本机弹窗皮肤库中已找不到该皮肤（可能已被移除），可前往市场重新下载。"
                    done -> "后台悬浮回复窗当前正在使用官方成品皮肤「$skinName」。"
                    else -> "仅美化展开后的后台悬浮回复窗，收起圆球与主聊天保持原样；随时可切回内置样式。"
                },
                statusLabel = when {
                    !available -> "皮肤已移除"
                    done -> "当前已生效"
                    else -> "待确认应用"
                },
                actionButtonLabel = when {
                    !available -> "皮肤不可用"
                    done -> "已生效"
                    else -> "一键应用"
                },
                alreadySatisfied = done,
                actionable = available && !done && !missing,
                secondaryLabel = "去悬浮窗设置",
                secondaryDestinationId = "setting_notification",
            )
        }

        "floating_popup_enabled" -> {
            val targetEnabled = card.desiredEnabled ?: !ds.enableFloatingChatWindow
            val done = ds.enableFloatingChatWindow == targetEnabled
            val verb = if (targetEnabled) "开启" else "关闭"
            OrbisAppearanceCardPreview(
                title = "${verb}后台悬浮回复窗",
                description = when {
                    done -> "后台悬浮回复窗当前已${if (targetEnabled) "开启" else "关闭"}。"
                    targetEnabled -> "开启后切出 Orbis 时会显示圆球与快速回复弹窗（若尚未授悬浮窗权限将引导你到设置页开启）。"
                    else -> "关闭后不再在系统桌面或其他应用上方显示后台悬浮球。"
                },
                statusLabel = if (done) "当前已生效" else "待确认$verb",
                actionButtonLabel = if (done) "已${if (targetEnabled) "开启" else "关闭"}" else "确认$verb",
                alreadySatisfied = done,
                actionable = !done,
                secondaryLabel = "去悬浮窗设置",
                secondaryDestinationId = "setting_notification",
            )
        }

        "chat_material_preset" -> {
            val preset = resolveMaterialThemePresetOrNull(value) ?: MaterialThemePreset.FROSTED
            val done = themeState?.active?.id == preset.id
            OrbisAppearanceCardPreview(
                title = "切换聊天主题为「${preset.title}」",
                description = if (done) {
                    "当前助手已在使用内置材质主题「${preset.title}」。"
                } else {
                    "${preset.description}；若当前已有自选壁纸将保留原壁纸，随时可切回原生外观。"
                },
                statusLabel = if (done) "当前已生效" else "待确认切换",
                actionButtonLabel = if (done) "已生效" else "一键切换",
                alreadySatisfied = done,
                actionable = !done,
                secondaryLabel = "去主题工作室",
                secondaryDestinationId = "appearance_theme_store",
            )
        }

        "chat_theme" -> {
            val isOriginal = value.equals("original", ignoreCase = true)
            if (isOriginal) {
                val done = themeState != null && themeState.active == null
                OrbisAppearanceCardPreview(
                    title = "恢复聊天原生外观",
                    description = if (done) "当前助手已使用原生外观（未启用自定义主题包）。" else "停用当前聊天主题包并切回 Orbis 原生外观，已保存的主题文件不会删除。",
                    statusLabel = if (done) "当前已生效" else "待确认恢复",
                    actionButtonLabel = if (done) "已生效" else "恢复原生",
                    alreadySatisfied = done,
                    actionable = !done,
                    secondaryLabel = "去主题工作室",
                    secondaryDestinationId = "appearance_theme_store",
                )
            } else {
                val entry = themeState?.entries?.firstOrNull { it.id == value }
                val latest = entry?.versions?.lastOrNull()
                val themeName = latest?.body?.name ?: card.appearanceDisplayName ?: value
                val available = latest != null
                val done = available && themeState?.active?.id == value
                OrbisAppearanceCardPreview(
                    title = "切换聊天主题包「$themeName」",
                    description = when {
                        !available -> "当前助手的主题库中未找到该已发布主题（可能已删除）。"
                        done -> "当前助手正在使用主题包「$themeName」。"
                        else -> "立即为当前助手切换至本机已保存的主题包「$themeName」，随时可在主题工作室切回。"
                    },
                    statusLabel = when {
                        !available -> "主题不存在"
                        done -> "当前已生效"
                        else -> "待确认切换"
                    },
                    actionButtonLabel = when {
                        !available -> "不可用"
                        done -> "已生效"
                        else -> "一键应用"
                    },
                    alreadySatisfied = done,
                    actionable = available && !done,
                    secondaryLabel = "去主题工作室",
                    secondaryDestinationId = "appearance_theme_store",
                )
            }
        }

        "system_palette" -> {
            val opt = selectableOrbisPaletteOptions(settings).firstOrNull { it.id == value }
            val label = opt?.title ?: card.appearanceDisplayName ?: value
            val available = opt != null
            val done = available && settings.themeId == opt!!.id
            OrbisAppearanceCardPreview(
                title = "切换系统配色为「$label」",
                description = when {
                    !available -> "未找到对应的系统配色或自定义色盘（可能已删除）。"
                    done -> "当前全局系统配色已是「$label」。"
                    else -> "切换 Orbis 全局界面色盘为「$label」，不影响已启用的自定义聊天壁纸。"
                },
                statusLabel = when {
                    !available -> "色盘不存在"
                    done -> "当前已生效"
                    else -> "待确认切换"
                },
                actionButtonLabel = when {
                    !available -> "不可用"
                    done -> "已生效"
                    else -> "一键切换"
                },
                alreadySatisfied = done,
                actionable = available && !done,
                secondaryLabel = "去系统配色",
                secondaryDestinationId = "appearance_theme_palette",
            )
        }

        "bubble_style" -> {
            val style = resolveBubbleStyleOrNull(value) ?: OrbisBubbleStyle.SILK
            val label = bubbleStyleLabel(style)
            val done = appearance.bubbleStyle == style
            OrbisAppearanceCardPreview(
                title = "切换聊天气泡款式为「$label」",
                description = if (done) "当前聊天气泡款式已是「$label」。" else "切换原生聊天气泡造型为「$label」，即时生效且随时可改回。",
                statusLabel = if (done) "当前已生效" else "待确认切换",
                actionButtonLabel = if (done) "已生效" else "一键切换",
                alreadySatisfied = done,
                actionable = !done,
                secondaryLabel = "去气泡设置",
                secondaryDestinationId = "appearance_bubbles",
            )
        }

        "process_card_style" -> {
            val style = resolveProcessCardStyleOrNull(value) ?: OrbisProcessCardStyle.MATCH_BUBBLE
            val label = processCardStyleLabel(style)
            val done = appearance.processCardStyle == style
            OrbisAppearanceCardPreview(
                title = "切换思考与工具折叠条为「$label」",
                description = if (done) "当前思考与工具折叠条已是「$label」。" else "把气泡上方的思考与工具折叠条切为「$label」风格。",
                statusLabel = if (done) "当前已生效" else "待确认切换",
                actionButtonLabel = if (done) "已生效" else "一键切换",
                alreadySatisfied = done,
                actionable = !done,
                secondaryLabel = "去气泡设置",
                secondaryDestinationId = "appearance_bubbles",
            )
        }

        "appearance_toggle" -> {
            val spec = ORBIS_APPEARANCE_TOGGLE_SPECS[card.targetKey.orEmpty()]
            if (spec == null) {
                OrbisAppearanceCardPreview(
                    title = card.title,
                    description = "未识别的美化开关项。",
                    statusLabel = "不可用",
                    actionButtonLabel = "不可操作",
                    alreadySatisfied = false,
                    actionable = false,
                    secondaryLabel = "去美化面板",
                    secondaryDestinationId = "appearance_diy",
                )
            } else {
                val currentVal = when (spec.key) {
                    "floating_stars" -> appearance.floatingStars
                    "reduce_motion" -> appearance.reduceMotion
                    "long_press_bubble_actions" -> ds.longPressBubbleActions
                    "compact_thinking_and_tools" -> ds.compactThinkingAndTools
                    else -> false
                }
                val targetVal = card.desiredEnabled ?: !currentVal
                val done = currentVal == targetVal
                val verb = if (targetVal) "开启" else "关闭"
                OrbisAppearanceCardPreview(
                    title = "${verb}「${spec.title}」",
                    description = if (done) "「${spec.title}」当前已${if (targetVal) "开启" else "关闭"}。" else spec.subtitle,
                    statusLabel = if (done) "当前已生效" else "待确认$verb",
                    actionButtonLabel = if (done) "已${if (targetVal) "开启" else "关闭"}" else "确认$verb",
                    alreadySatisfied = done,
                    actionable = !done,
                    secondaryLabel = "去美化设置",
                    secondaryDestinationId = spec.portalDestinationId,
                )
            }
        }

        else -> OrbisAppearanceCardPreview(
            title = card.title,
            description = "未识别的外观美化项。",
            statusLabel = "不可用",
            actionButtonLabel = "不可操作",
            alreadySatisfied = false,
            actionable = false,
            secondaryLabel = "去美化面板",
            secondaryDestinationId = "appearance_diy",
        )
    }
}

/** Pure settings mutation for all SettingsStore-backed appearance cards (floating popup, palette, bubbles, toggles). */
internal fun applyOrbisAppearanceSettingsChange(
    settings: Settings,
    card: OrbisActionCardData,
    installedPopupSkinName: String? = null,
): Pair<Settings, String> {
    val target = card.appearanceTarget.orEmpty()
    val value = card.appearanceValue.orEmpty()
    val ds = settings.displaySetting
    val isDeepSeek = isDeepSeekAppearance(resolveThemeForAppearance(settings.themeId, settings.customThemes))

    return when (target) {
        "floating_popup_preset" -> {
            val preset = resolveFloatingPresetExplicitOrNull(value)
                ?: return settings to "未识别的悬浮窗款式，未修改原设置。"
            val adjustable = preset.finish == null
            val nextOpacity = if (adjustable) card.appearanceOpacity else null
            val nextColor = if (adjustable) card.appearanceTextColor?.takeUnless { it == "auto" } else null
            val nextDs = ds.copy(
                floatingChatStyle = preset.key,
                floatingChatSkinId = null,
                floatingChatOpacity = nextOpacity,
                floatingChatTextColor = nextColor,
            )
            settings.copy(displaySetting = nextDs) to "已将后台悬浮回复窗切换为「${preset.label}」。"
        }

        "floating_popup_skin" -> {
            val skinName = installedPopupSkinName
                ?: return settings to "本机未找到该已下载弹窗皮肤，未修改原设置。"
            val nextDs = ds.copy(
                floatingChatSkinId = value,
                floatingChatOpacity = null,
                floatingChatTextColor = null,
            )
            settings.copy(displaySetting = nextDs) to "已应用弹窗皮肤「$skinName」。"
        }

        "floating_popup_enabled" -> {
            val desired = card.desiredEnabled ?: !ds.enableFloatingChatWindow
            settings.copy(displaySetting = ds.copy(enableFloatingChatWindow = desired)) to
                if (desired) "已开启后台悬浮回复窗。" else "已关闭后台悬浮回复窗。"
        }

        "system_palette" -> {
            val opt = selectableOrbisPaletteOptions(settings).firstOrNull { it.id == value }
                ?: return settings to "未找到对应系统配色，未修改原设置。"
            settings.copy(themeId = opt.id) to "已将系统配色切换为「${opt.title}」。"
        }

        "bubble_style" -> {
            val style = resolveBubbleStyleOrNull(value)
                ?: return settings to "未识别的气泡款式，未修改原设置。"
            val nextDs = ds.withAppearanceForStyle(isDeepSeek) { it.copy(bubbleStyle = style) }
            settings.copy(displaySetting = nextDs) to "已将气泡款式切换为「${bubbleStyleLabel(style)}」。"
        }

        "process_card_style" -> {
            val style = resolveProcessCardStyleOrNull(value)
                ?: return settings to "未识别的折叠条风格，未修改原设置。"
            val nextDs = ds.withAppearanceForStyle(isDeepSeek) { it.copy(processCardStyle = style) }
            settings.copy(displaySetting = nextDs) to "已将思考与工具折叠条切换为「${processCardStyleLabel(style)}」。"
        }

        "appearance_toggle" -> {
            val spec = ORBIS_APPEARANCE_TOGGLE_SPECS[card.targetKey.orEmpty()]
                ?: return settings to "未识别的美化开关，未修改原设置。"
            val appearance = ds.appearanceForStyle(isDeepSeek)
            val currentVal = when (spec.key) {
                "floating_stars" -> appearance.floatingStars
                "reduce_motion" -> appearance.reduceMotion
                "long_press_bubble_actions" -> ds.longPressBubbleActions
                "compact_thinking_and_tools" -> ds.compactThinkingAndTools
                else -> false
            }
            val desired = card.desiredEnabled ?: !currentVal
            val nextDs = when (spec.key) {
                "floating_stars" -> ds.withAppearanceForStyle(isDeepSeek) { it.copy(floatingStars = desired) }
                "reduce_motion" -> ds.withAppearanceForStyle(isDeepSeek) { it.copy(reduceMotion = desired) }
                "long_press_bubble_actions" -> ds.copy(longPressBubbleActions = desired)
                "compact_thinking_and_tools" -> ds.copy(compactThinkingAndTools = desired)
                else -> ds
            }
            settings.copy(displaySetting = nextDs) to "已${if (desired) "开启" else "关闭"}「${spec.title}」。"
        }

        else -> settings to "暂不支持该外观切换项。"
    }
}

/** Disk-backed ThemeRepository mutation on Dispatchers.IO for chat_material_preset & chat_theme. */
internal fun applyOrbisChatThemeAction(
    context: Context,
    ownerAssistantId: String,
    card: OrbisActionCardData,
): String {
    if (card.ownerAssistantId.isNullOrBlank() || card.ownerAssistantId != ownerAssistantId) {
        return "该主题切换卡不属于当前助手，未修改任何主题。"
    }
    val store = openThemes(context.applicationContext, ownerAssistantId)
    return when (card.appearanceTarget) {
        "chat_material_preset" -> {
            val preset = resolveMaterialThemePresetOrNull(card.appearanceValue)
                ?: return "未识别的内置材质主题，未修改原主题。"
            val resource = if (preset == MaterialThemePreset.ICE) R.drawable.market_cover_rain else R.drawable.market_cover_cafe
            val fallbackWallpaper = importThemeImage(store, context.resources.openRawResource(resource).use { it.readBytes() })
            val ref = store.prepareMaterialPreset(preset, fallbackWallpaper)
            store.confirm(ref)
            "已将当前助手聊天主题切换为「${preset.title}」。"
        }

        "chat_theme" -> {
            val value = card.appearanceValue.orEmpty()
            if (value.equals("original", ignoreCase = true)) {
                store.useOriginal()
                "已恢复为 Orbis 原生外观。"
            } else {
                val snap = store.snapshot()
                val entry = snap.entries.firstOrNull { it.id == value }
                    ?: return "未找到该主题包（可能已被删除），未修改原主题。"
                val latest = entry.versions.lastOrNull()
                    ?: return "该主题包暂无可应用的已发布版本，未修改原主题。"
                store.confirm(ThemeRef(entry.id, latest.revision))
                "已将当前助手聊天主题切换为「${latest.body.name}」。"
            }
        }

        else -> "不支持的主题操作类型。"
    }
}
