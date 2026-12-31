package me.rerere.rikkahub.ui.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.body.OrbisBody
import me.rerere.rikkahub.data.orbis.body.OrbisBodyDeviceObserver
import me.rerere.rikkahub.data.orbis.character.CharacterFloatingPetRuntime
import me.rerere.rikkahub.data.orbis.character.CharacterRules
import me.rerere.rikkahub.service.CharacterFloatingPetService
import me.rerere.rikkahub.data.orbis.character.CharacterAssetKind
import me.rerere.rikkahub.data.orbis.character.CharacterPresentation
import me.rerere.rikkahub.data.orbis.character.WIDGET_CARD_FROSTED_DARK
import me.rerere.rikkahub.data.orbis.character.WIDGET_CARD_FROSTED_LIGHT
import me.rerere.rikkahub.data.orbis.character.WIDGET_CARD_MAX_EDGE
import me.rerere.rikkahub.data.orbis.character.WIDGET_CARD_TRANSPARENT
import me.rerere.rikkahub.data.orbis.character.WIDGET_SPRITE_MAX_EDGE
import me.rerere.rikkahub.data.orbis.character.decodeCharacterBounded
import me.rerere.rikkahub.data.orbis.character.WidgetTouchThrottle
import me.rerere.rikkahub.data.orbis.character.WidgetTouchZone
import me.rerere.rikkahub.data.orbis.character.WidgetUnlockStateStore
import me.rerere.rikkahub.data.orbis.character.characterSpecialWidgetCards
import me.rerere.rikkahub.data.orbis.character.cycle
import me.rerere.rikkahub.data.orbis.character.WidgetGreetingPage
import me.rerere.rikkahub.data.orbis.character.WidgetAdaptiveLayout
import me.rerere.rikkahub.data.orbis.character.computeWidgetAdaptiveLayout
import me.rerere.rikkahub.data.orbis.character.paginateWidgetGreeting
import me.rerere.rikkahub.data.orbis.character.resolveEffectiveWidgetCardAlpha
import me.rerere.rikkahub.data.orbis.character.resolveWidgetBoundsDpFromOptions
import me.rerere.rikkahub.data.orbis.character.resolveWidgetTextColors
import me.rerere.rikkahub.data.orbis.character.widgetAsset
import me.rerere.rikkahub.data.orbis.character.widgetLayers
import me.rerere.rikkahub.data.orbis.character.characterCardNames
import me.rerere.rikkahub.data.orbis.character.openCharacterStore
import me.rerere.rikkahub.data.orbis.character.ensureBuiltinCharacter
import me.rerere.rikkahub.data.orbis.character.resolveCharacterOwner
import me.rerere.rikkahub.data.orbis.loadTodayCareSummary
import me.rerere.rikkahub.ui.activity.OrbisCharacterActivity
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.DataInputStream
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** Device-local bindings are deliberately excluded from portable packs and system backup. */
object CharacterWidgetBindings {
    private fun file(context: Context, id: Int): AtomicFile {
        require(id > 0)
        val root = File(context.noBackupFilesDir.canonicalFile, "orbis-character-widgets")
        require(root.canonicalFile == root)
        require(root.isDirectory || root.mkdirs())
        return AtomicFile(File(root, "$id.txt"))
    }
    @Synchronized fun owner(context: Context, id: Int): String? = runCatching {
        val bytes = DataInputStream(file(context, id).openRead()).use { stream -> val bytes = ByteArray(36); stream.readFully(bytes); require(stream.read() == -1); bytes }
        bytes.toString(Charsets.US_ASCII).takeIf(CharacterRules::owner)
    }.getOrNull()
    @Synchronized fun bind(context: Context, id: Int, owner: String) {
        require(CharacterRules.owner(owner) && hosted(context, id))
        val target = file(context, id); val out = target.startWrite()
        try { out.write(owner.toByteArray(Charsets.US_ASCII)); target.finishWrite(out) }
        catch (error: Exception) { target.failWrite(out); throw error }
    }
    @Synchronized fun remove(context: Context, id: Int) {
        if (id > 0) {
            val target = file(context, id); target.delete()
            check(!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists() && !File(target.baseFile.path + ".new").exists()) { "character_binding_remove_failed" }
        }
    }
    /** Called before normal backup restoration, including a retry after interrupted restoration. */
    @Synchronized fun invalidateForRestore(context: Context) {
        val root = File(context.noBackupFilesDir.canonicalFile, "orbis-character-widgets")
        require(root.canonicalFile == root)
        root.listFiles().orEmpty().mapNotNull { it.name.substringBefore('.').toIntOrNull() }.distinct()
            .filter { it > 0 }.forEach { remove(context, it) }
        OrbisCharacterWidget.refresh(context)
    }
    fun hosted(context: Context, id: Int): Boolean = id > 0 &&
        AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider == ComponentName(context, OrbisCharacterWidget::class.java)
}

class OrbisCharacterWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EXPRESSION &&
            intent.action != ACTION_POSE &&
            intent.action != ACTION_GREETING_NEXT &&
            intent.action != ACTION_TOGGLE_FLOATING_PET
        ) {
            super.onReceive(context, intent); return
        }
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
        if (!CharacterWidgetBindings.hosted(context, id)) return
        val tapElapsedMs = SystemClock.elapsedRealtime()
        val tapWallMs = System.currentTimeMillis()
        val pending = goAsync()
        worker.launch { try { runCatching { withTimeout(7_000) {
            val owner = CharacterWidgetBindings.owner(context, id) ?: return@withTimeout
            val settings = GlobalContext.get().get<SettingsStore>().settingsFlow.first { !it.init }
            val boundOwner = resolveCharacterOwner(owner, settings.assistants.map { it.id.toString() }, true) ?: return@withTimeout
            val assistant = settings.assistants.firstOrNull { it.id.toString() == boundOwner } ?: return@withTimeout
            if (intent.action == ACTION_TOGGLE_FLOATING_PET) {
                val petActiveHere = CharacterFloatingPetRuntime.isActiveFor(context, boundOwner)
                if (petActiveHere) {
                    CharacterFloatingPetService.dockBack(context)
                } else if (android.provider.Settings.canDrawOverlays(context)) {
                    CharacterFloatingPetService.popOut(context, boundOwner, assistant.name.ifBlank { "伙伴" })
                } else {
                    val cfgIntent = Intent(context, OrbisCharacterActivity::class.java)
                        .putExtra("character_owner", boundOwner)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    runCatching { context.startActivity(cfgIntent) }
                }
                update(context, id, immediatePlaceholder = false)
                return@withTimeout
            }
            ownerMutex(boundOwner).withLock {
                val store = openCharacterStore(context, boundOwner)
                val p = store.read()
                if (intent.action == ACTION_GREETING_NEXT) {
                    val greeting = resolveWidgetDisplayText(context, boundOwner, p.presentation)
                    val layout = resolveWidgetAdaptiveLayout(context, id)
                    val prev = greetingPages[id]
                    val currentIdx = if (prev != null && prev.first == greeting) prev.second else 0
                    val nextPage = paginateWidgetGreeting(
                        greeting,
                        currentIdx + 1,
                        singlePageMaxUnits = layout.singlePageMaxUnits,
                        multiPageMaxUnits = layout.multiPageMaxUnits,
                    )
                    if (nextPage.pageCount > 1) greetingPages[id] = greeting to nextPage.pageIndex else greetingPages.remove(id)
                } else {
                    val kind = if (intent.action == ACTION_EXPRESSION) CharacterAssetKind.EXPRESSION else CharacterAssetKind.POSE
                    // Isolate sprite cycle/save conflicts from touch-to-body counting so rapid triple taps never drop bursts.
                    runCatching {
                        val next = p.presentation.cycle(kind, tapWallMs)
                        if (next != p.presentation) store.save(p.copy(presentation = next), p.revision)
                    }
                    if (p.presentation.widgetTouchBodyEnabled && assistant.orbisBodyEnabled) {
                        val zone = if (intent.action == ACTION_EXPRESSION) WidgetTouchZone.HEAD else WidgetTouchZone.HAND
                        val events = WidgetTouchThrottle.recordTap(boundOwner, zone, tapElapsedMs)
                        events.forEach { eventName ->
                            runCatching { OrbisBody.dispatchWidgetTouchIfExists(context, boundOwner, eventName, tapWallMs) }
                        }
                    }
                }
                update(context, id, immediatePlaceholder = false)
            }
        } } } finally { pending.finish() } }
    }
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        runCatching { OrbisBodyDeviceObserver.get(context.applicationContext) }
        val pending = goAsync()
        worker.launch { try { runCatching { withTimeout(7_000) { ids.forEach { update(context, it) } } } } finally { pending.finish() } }
    }
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) {
        onUpdate(context, manager, intArrayOf(appWidgetId))
    }
    override fun onDeleted(context: Context, ids: IntArray) {
        ids.forEach { greetingPages.remove(it); CharacterWidgetBindings.remove(context, it) }
    }
    override fun onRestored(context: Context, oldIds: IntArray, newIds: IntArray) {
        // Widget IDs and assistant IDs from another installation are not trustworthy bindings.
        (oldIds + newIds).forEach { greetingPages.remove(it); CharacterWidgetBindings.remove(context, it) }
        onUpdate(context, AppWidgetManager.getInstance(context), newIds)
    }
    companion object {
        private const val ACTION_EXPRESSION = "org.orbis.character.EXPRESSION"
        private const val ACTION_POSE = "org.orbis.character.POSE"
        internal const val ACTION_GREETING_NEXT = "org.orbis.character.GREETING_NEXT"
        internal const val ACTION_TOGGLE_FLOATING_PET = "org.orbis.character.TOGGLE_FLOATING_PET"
        private val greetingPages = ConcurrentHashMap<Int, Pair<String, Int>>()
        private val ownerLocks = ConcurrentHashMap<String, Mutex>()
        private fun ownerMutex(owner: String): Mutex = ownerLocks.computeIfAbsent(owner) { Mutex() }
        private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun refresh(context: Context) {
            val app = context.applicationContext
            worker.launch { runCatching { withTimeout(7_000) {
                AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, OrbisCharacterWidget::class.java)).forEach { update(app, it) }
            } } }
            CharacterFloatingPetService.refreshIfRunning(app)
        }
        fun onDeviceUnlocked(context: Context) {
            val app = context.applicationContext
            val widgetIds = runCatching {
                AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, OrbisCharacterWidget::class.java))
            }.getOrNull() ?: return
            if (widgetIds.isEmpty()) return
            worker.launch {
                runCatching {
                    withTimeout(7_000) {
                        val settings = withTimeoutOrNull(3_000) {
                            GlobalContext.get().get<SettingsStore>().settingsFlow.first { !it.init }
                        } ?: return@withTimeout
                        val assistantIds = settings.assistants.map { it.id.toString() }
                        val idsByOwner = LinkedHashMap<String, MutableList<Int>>()
                        for (widgetId in widgetIds) {
                            val rawOwner = CharacterWidgetBindings.owner(app, widgetId) ?: continue
                            val bound = resolveCharacterOwner(rawOwner, assistantIds, true) ?: continue
                            idsByOwner.getOrPut(bound) { mutableListOf() }.add(widgetId)
                        }
                        if (idsByOwner.isEmpty()) return@withTimeout
                        val unlockStore = WidgetUnlockStateStore.forContext(app)
                        val nowMs = System.currentTimeMillis()
                        for ((owner, ids) in idsByOwner) {
                            val presentation = runCatching { openCharacterStore(app, owner).read().presentation }.getOrNull()
                                ?: continue
                            if (!presentation.widgetUnlockRefreshEnabled) {
                                if (presentation.showTodayNoteOnWidget) {
                                    ids.forEach { widgetId -> update(app, widgetId, immediatePlaceholder = false) }
                                }
                                continue
                            }
                            val decision = unlockStore.recordUnlock(
                                owner = owner,
                                nowMs = nowMs,
                                greetings = presentation.widgetUnlockGreetings,
                                fallbackGreeting = presentation.greeting,
                                quietStart = presentation.widgetUnlockQuietStart,
                                quietEnd = presentation.widgetUnlockQuietEnd,
                            )
                            if (decision.refreshed || decision.displayChanged) {
                                ids.forEach { widgetId ->
                                    greetingPages.remove(widgetId)
                                    update(app, widgetId, immediatePlaceholder = false)
                                }
                            } else if (presentation.showTodayNoteOnWidget) {
                                // Keep today-care widgets fresh across date rollovers / local updates on unlock.
                                ids.forEach { widgetId -> update(app, widgetId, immediatePlaceholder = false) }
                            }
                        }
                    }
                }
            }
        }
        internal fun resolveWidgetAdaptiveLayout(context: Context, id: Int): WidgetAdaptiveLayout {
            val options = runCatching { AppWidgetManager.getInstance(context).getAppWidgetOptions(id) }.getOrNull()
            val config = context.resources.configuration
            val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
            val sizesDp: List<Pair<Float, Float>> = if (Build.VERSION.SDK_INT >= 31 && options != null) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val raw = if (Build.VERSION.SDK_INT >= 33) {
                        options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, android.util.SizeF::class.java)
                    } else {
                        options.getParcelableArrayList<android.util.SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                    }
                    raw.orEmpty().map { it.width to it.height }
                }.getOrDefault(emptyList())
            } else emptyList()
            val (widthDp, heightDp) = resolveWidgetBoundsDpFromOptions(
                sizesDp = sizesDp,
                minWidthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0,
                maxWidthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0) ?: 0,
                minHeightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0,
                maxHeightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) ?: 0,
                isLandscape = isLandscape,
            )
            return computeWidgetAdaptiveLayout(
                widgetWidthDp = widthDp,
                widgetHeightDp = heightDp,
                fontScale = config.fontScale,
                canAdjustCardMargins = Build.VERSION.SDK_INT >= 31,
            )
        }

        private fun applyWidgetAdaptiveLayout(context: Context, views: RemoteViews, layout: WidgetAdaptiveLayout) {
            if (Build.VERSION.SDK_INT >= 31) {
                views.setViewLayoutHeight(R.id.character_widget_canvas, layout.stageHeightDp.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutMargin(
                    R.id.character_widget_card_container,
                    RemoteViews.MARGIN_TOP,
                    layout.cardTopMarginDp.toFloat(),
                    TypedValue.COMPLEX_UNIT_DIP,
                )
                views.setViewLayoutMargin(
                    R.id.character_widget_card_container,
                    RemoteViews.MARGIN_BOTTOM,
                    layout.cardBottomMarginDp.toFloat(),
                    TypedValue.COMPLEX_UNIT_DIP,
                )
                views.setViewLayoutMargin(
                    R.id.character_widget_text_column,
                    RemoteViews.MARGIN_START,
                    layout.textStartMarginDp.toFloat(),
                    TypedValue.COMPLEX_UNIT_DIP,
                )
            }
            val density = context.resources.displayMetrics.density
            val padStartPx = (8f * density).toInt()
            val padEndPx = (10f * density).toInt()
            val padVertPx = (layout.textVerticalPaddingDp * density).toInt()
            views.setViewPadding(R.id.character_widget_text_column, padStartPx, padVertPx, padEndPx, padVertPx)
            views.setTextViewTextSize(R.id.character_widget_title, TypedValue.COMPLEX_UNIT_DIP, layout.titleSizeDp)
            views.setTextViewTextSize(R.id.character_widget_date, TypedValue.COMPLEX_UNIT_DIP, layout.dateSizeDp)
            views.setTextViewTextSize(R.id.character_widget_clock, TypedValue.COMPLEX_UNIT_DIP, layout.clockSizeDp)
            views.setTextViewTextSize(R.id.character_widget_hint, TypedValue.COMPLEX_UNIT_DIP, layout.hintSizeDp)
        }

        suspend fun update(context: Context, id: Int, immediatePlaceholder: Boolean = true) {
            if (!CharacterWidgetBindings.hosted(context, id)) return
            val layout = resolveWidgetAdaptiveLayout(context, id)
            val layoutRes = if (Build.VERSION.SDK_INT < 31 && layout.stageHeightDp < 150) {
                R.layout.orbis_character_widget_compact
            } else {
                R.layout.orbis_character_widget
            }
            val views = RemoteViews(context.packageName, layoutRes)
            applyWidgetAdaptiveLayout(context, views, layout)
            views.setTextViewText(R.id.character_widget_title, "Orbis · 互动")
            views.setTextViewText(R.id.character_widget_hint, "点此选择助手")
            views.setImageViewResource(R.id.character_widget_image, R.mipmap.ic_launcher)
            val owner = CharacterWidgetBindings.owner(context, id)
            // Use the persisted explicit binding, never the currently selected / last chatted assistant.
            // Publish a safe placeholder immediately, including when settings cannot be read.
            val configure = Intent(context, CharacterWidgetConfigActivity::class.java).setData(Uri.parse("orbis-internal://character-widget/$id"))
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            views.setOnClickPendingIntent(R.id.character_widget_root, PendingIntent.getActivity(context, id, configure, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            if (immediatePlaceholder) AppWidgetManager.getInstance(context).updateAppWidget(id, views)
            val assistant = owner?.let {
                val settings = withTimeoutOrNull(4_000) { GlobalContext.get().get<SettingsStore>().settingsFlow.first { !it.init } }
                val bound = resolveCharacterOwner(owner, settings?.assistants?.map { it.id.toString() }.orEmpty(), settings != null && !settings.init)
                settings?.assistants?.firstOrNull { it.id.toString() == bound }
            }
            var thumb: Bitmap? = null
            var card: Bitmap? = null
            var greetingPageCount = 1
            try {
                if (assistant != null) {
                    views.setTextViewText(R.id.character_widget_title, assistant.name.take(40).ifBlank { "伙伴" })
                    views.setTextViewText(R.id.character_widget_hint, "点卡片，进入聊天")
                    runCatching {
                        val store = openCharacterStore(context, owner)
                        val p = ensureBuiltinCharacter(context, store)
                        val displayGreeting = resolveWidgetDisplayText(context, owner, p.presentation)
                        val savedPage = greetingPages[id]?.takeIf { it.first == displayGreeting }?.second ?: 0
                        val artwork = populateCharacterWidgetArtwork(
                            context = context,
                            store = store,
                            p = p,
                            views = views,
                            stageHeightDp = layout.stageHeightDp,
                            greetingPage = savedPage,
                            displayGreetingOverride = displayGreeting,
                            adaptiveLayout = layout,
                        )
                        thumb = artwork.sprite; card = artwork.card
                        greetingPageCount = artwork.greetingPageCount
                        if (greetingPageCount <= 1) greetingPages.remove(id)
                        listOf(R.id.character_widget_head to ACTION_EXPRESSION, R.id.character_widget_hand to ACTION_POSE).forEach { (view, action) ->
                            val click = Intent(context, OrbisCharacterWidget::class.java).setAction(action)
                                .setData(Uri.parse("orbis-internal://widget-action/$id/$action"))
                                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                            views.setOnClickPendingIntent(view, PendingIntent.getBroadcast(context, id, click, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                        }
                        val petActive = CharacterFloatingPetRuntime.isActiveFor(context, owner)
                        val textColors = resolveWidgetTextColors(p.presentation.widgetTextColor)
                        views.setViewVisibility(R.id.character_widget_popout, View.VISIBLE)
                        views.setTextViewText(R.id.character_widget_popout, if (petActive) "↙" else "↗")
                        views.setTextColor(R.id.character_widget_popout, textColors.secondaryArgb)
                        views.setContentDescription(R.id.character_widget_popout, if (petActive) "放回小部件" else "放出桌面悬浮桌宠")
                        val popoutClick = Intent(context, OrbisCharacterWidget::class.java)
                            .setAction(ACTION_TOGGLE_FLOATING_PET)
                            .setData(Uri.parse("orbis-internal://widget-action/$id/$ACTION_TOGGLE_FLOATING_PET"))
                            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                        views.setOnClickPendingIntent(
                            R.id.character_widget_popout,
                            PendingIntent.getBroadcast(context, id, popoutClick, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                        )
                    }
                } else if (owner != null) views.setTextViewText(R.id.character_widget_hint, "绑定待核对 · 点此重新选择")
                val target = if (assistant == null) CharacterWidgetConfigActivity::class.java else OrbisCharacterActivity::class.java
                val intent = Intent(context, target).setData(Uri.parse("orbis-internal://character-widget/$id"))
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                val rootPending = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                views.setOnClickPendingIntent(R.id.character_widget_root, rootPending)
                if (assistant != null && greetingPageCount > 1) {
                    val pageClick = Intent(context, OrbisCharacterWidget::class.java).setAction(ACTION_GREETING_NEXT)
                        .setData(Uri.parse("orbis-internal://widget-action/$id/$ACTION_GREETING_NEXT"))
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    views.setOnClickPendingIntent(
                        R.id.character_widget_hint,
                        PendingIntent.getBroadcast(context, id, pageClick, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                    )
                } else {
                    views.setOnClickPendingIntent(R.id.character_widget_hint, rootPending)
                }
                AppWidgetManager.getInstance(context).updateAppWidget(id, views)
            } finally { thumb?.recycle(); card?.recycle() }
        }
    }
}

internal data class CharacterWidgetArtwork(val sprite: Bitmap?, val card: Bitmap?, val greetingPageCount: Int = 1) {
    fun recycle() { sprite?.recycle(); card?.recycle() }
}

internal fun computeWidgetCardBitmapSize(cardWidthDp: Int, cardHeightDp: Int): Pair<Int, Int> {
    val safeCardW = cardWidthDp.coerceIn(180, 600)
    val safeCardH = cardHeightDp.coerceIn(64, 220)
    val aspect = safeCardW.toFloat() / safeCardH.toFloat()
    val baseWidth = 640
    val rawHeight = kotlin.math.round(baseWidth / aspect).toInt()
    return when {
        rawHeight < 96 -> {
            val h = 96
            val w = kotlin.math.round(h * aspect).toInt().coerceIn(180, 960)
            w to h
        }
        rawHeight > 560 -> {
            val h = 560
            val w = kotlin.math.round(h * aspect).toInt().coerceIn(180, 960)
            w to h
        }
        else -> baseWidth to rawHeight
    }
}

internal fun renderWidgetCardBitmap(
    context: Context,
    store: me.rerere.rikkahub.data.orbis.character.CharacterStore,
    presentation: CharacterPresentation,
    sampleSize: Int = 4,
    cardWidthDp: Int = 318,
    cardHeightDp: Int = 144,
): Bitmap? {
    val effectiveAlpha = resolveEffectiveWidgetCardAlpha(presentation.card, presentation.widgetCardAlpha)
    if (effectiveAlpha <= 0.01f) return null
    val safeCardW = cardWidthDp.coerceIn(180, 600)
    val safeCardH = cardHeightDp.coerceIn(64, 220)
    val (targetW, targetH) = computeWidgetCardBitmapSize(safeCardW, safeCardH)
    if (presentation.card == WIDGET_CARD_FROSTED_LIGHT || presentation.card == WIDGET_CARD_FROSTED_DARK) {
        // Match the actual container aspect ratio so ImageView centerCrop never slices off rounded corners or side strokes.
        val width = targetW
        val height = targetH
        val pxPerDp = width.toFloat() / safeCardW.toFloat()
        val radius = (24f * pxPerDp).coerceIn(20f, minOf(width, height) * 0.45f)
        val strokeWidth = (1.5f * pxPerDp).coerceIn(2f, 4f)
        val inset = strokeWidth / 2f + 0.5f
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val rect = RectF(inset, inset, width - inset, height - inset)
        val isDark = presentation.card == WIDGET_CARD_FROSTED_DARK
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDark) {
                Color.argb((255f * 0.56f * effectiveAlpha).toInt().coerceIn(0, 255), 20, 25, 35)
            } else {
                Color.argb((255f * 0.62f * effectiveAlpha).toInt().coerceIn(0, 255), 255, 255, 255)
            }
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            color = if (isDark) {
                Color.argb((255f * 0.28f * effectiveAlpha).toInt().coerceIn(0, 255), 255, 255, 255)
            } else {
                Color.argb((255f * 0.72f * effectiveAlpha).toInt().coerceIn(0, 255), 255, 255, 255)
            }
        }
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)
        return bitmap
    }
    var decoded: Bitmap? = presentation.assets.firstOrNull { it.kind == CharacterAssetKind.CARD && it.tag == presentation.card }?.let {
        decodeCharacterBounded(store.assetBytes(it), WIDGET_CARD_MAX_EDGE)
    }
    if (decoded == null) {
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val cardName = presentation.card.takeIf { it in characterCardNames } ?: "cloud-blue"
        decoded = context.assets.open("orbis-character/cards/$cardName.png").use { BitmapFactory.decodeStream(it, null, options) }
    }
    val source = decoded ?: return null
    if (effectiveAlpha >= 0.99f) return source
    // Pre-crop translucent image cards to the target container aspect ratio before applying 24dp-equivalent corners,
    // so ImageView centerCrop keeps all four rounded corners intact.
    val outW = targetW
    val outH = targetH
    val outAspect = outW.toFloat() / outH.toFloat()
    val result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    val pxPerDp = outW.toFloat() / safeCardW.toFloat()
    val radius = (24f * pxPerDp).coerceIn(20f, minOf(outW, outH) * 0.45f)
    val clipPath = Path().apply {
        addRoundRect(RectF(0f, 0f, outW.toFloat(), outH.toFloat()), radius, radius, Path.Direction.CW)
    }
    canvas.clipPath(clipPath)
    val srcAspect = source.width.toFloat() / source.height.toFloat()
    val dstRect = if (srcAspect > outAspect) {
        val drawW = outH * srcAspect
        val dx = (outW - drawW) / 2f
        RectF(dx, 0f, dx + drawW, outH.toFloat())
    } else {
        val drawH = outW / srcAspect
        val dy = (outH - drawH) / 2f
        RectF(0f, dy, outW.toFloat(), dy + drawH)
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        alpha = (effectiveAlpha * 255f).toInt().coerceIn(0, 255)
    }
    canvas.drawBitmap(source, null, dstRect, paint)
    source.recycle()
    return result
}

internal suspend fun resolveWidgetDisplayText(
    context: Context,
    owner: String,
    presentation: CharacterPresentation,
): String {
    val todayDate = LocalDate.now().toString()
    val unlockStore = if (presentation.widgetUnlockRefreshEnabled) {
        runCatching { WidgetUnlockStateStore.forContext(context) }.getOrNull()
    } else null
    if (presentation.showTodayNoteOnWidget) {
        val todayText = runCatching {
            loadTodayCareSummary(context, owner).takeUnless { it.isEmpty }?.widgetText()
        }.getOrNull()
        if (!todayText.isNullOrBlank()) {
            val unlockCount = unlockStore?.todayCount(owner, todayDate) ?: 0
            return if (unlockCount > 0) "今日第 $unlockCount 次见面 · $todayText" else todayText
        }
    }
    val unlockBanner = unlockStore?.currentBannerForToday(
        owner = owner,
        todayDate = todayDate,
        greetings = presentation.widgetUnlockGreetings,
        fallbackGreeting = presentation.greeting,
    )
    if (!unlockBanner.isNullOrBlank()) return unlockBanner
    return presentation.greeting
}

internal fun populateCharacterWidgetArtwork(context: Context,
    store: me.rerere.rikkahub.data.orbis.character.CharacterStore,
    p: me.rerere.rikkahub.data.orbis.character.CharacterProfile,
    views: RemoteViews, stageHeightDp: Int = 180, greetingPage: Int = 0,
    displayGreetingOverride: String? = null,
    adaptiveLayout: WidgetAdaptiveLayout = computeWidgetAdaptiveLayout(
        widgetWidthDp = 340,
        widgetHeightDp = stageHeightDp,
        canAdjustCardMargins = false,
    )): CharacterWidgetArtwork {
    var thumb: Bitmap? = null
    var card: Bitmap? = null
    try {
        val textColors = resolveWidgetTextColors(p.presentation.widgetTextColor)
        views.setTextColor(R.id.character_widget_title, textColors.primaryArgb)
        views.setTextColor(R.id.character_widget_date, textColors.secondaryArgb)
        views.setTextColor(R.id.character_widget_clock, textColors.primaryArgb)
        views.setTextColor(R.id.character_widget_hint, textColors.secondaryArgb)
        val effectiveGreeting = displayGreetingOverride ?: p.presentation.greeting
        val pagedGreeting = if (effectiveGreeting.isBlank()) {
            WidgetGreetingPage("点卡片，进入聊天", 0, 1)
        } else {
            paginateWidgetGreeting(
                effectiveGreeting,
                greetingPage,
                singlePageMaxUnits = adaptiveLayout.singlePageMaxUnits,
                multiPageMaxUnits = adaptiveLayout.multiPageMaxUnits,
            )
        }
        views.setTextViewText(R.id.character_widget_hint, pagedGreeting.text)
        // The full-screen portrait is deliberately not a fallback widget sprite.
        val layers = p.presentation.widgetLayers(System.currentTimeMillis())
        val asset = layers.pose
        if (asset != null) {
            thumb = decodeCharacterBounded(store.assetBytes(asset), WIDGET_SPRITE_MAX_EDGE)
            layers.expression?.let { expression ->
                val face = decodeCharacterBounded(store.assetBytes(expression), WIDGET_SPRITE_MAX_EDGE)
                if (face != null) try {
                    thumb?.let { original ->
                        thumb = characterFaceComposite(original, face, requireNotNull(asset.faceAnchor), requireNotNull(expression.faceAnchor))
                        original.recycle()
                    }
                } finally { face.recycle() }
            }
            thumb?.let { original ->
                val colored = characterColoredSprite(original, asset, p.presentation.colors, layers.expression?.emotion ?: asset.emotion)
                thumb = colored
                if (colored !== original) original.recycle()
            }
            thumb?.let { decoded ->
                val framed = characterWidgetSprite(
                    decoded,
                    adaptiveLayout.stageHeightDp,
                    asset.trimBodyAtCardEdge,
                    bottomInsetDp = adaptiveLayout.cardBottomMarginDp,
                )
                thumb = framed
                if (framed !== decoded) decoded.recycle()
            }
        }
        thumb?.let { views.setImageViewBitmap(R.id.character_widget_image, it) }
        val effectiveAlpha = resolveEffectiveWidgetCardAlpha(p.presentation.card, p.presentation.widgetCardAlpha)
        val useOpaqueFallbackBg = p.presentation.card !in characterSpecialWidgetCards && effectiveAlpha >= 0.99f
        views.setInt(
            R.id.character_widget_card_container,
            "setBackgroundResource",
            if (useOpaqueFallbackBg) R.drawable.orbis_character_widget_background else android.R.color.transparent,
        )
        card = renderWidgetCardBitmap(
            context = context,
            store = store,
            presentation = p.presentation,
            cardWidthDp = adaptiveLayout.cardWidthDp,
            cardHeightDp = adaptiveLayout.cardHeightDp,
        )
        if (card != null) {
            views.setViewVisibility(R.id.character_widget_card, View.VISIBLE)
            views.setImageViewBitmap(R.id.character_widget_card, card)
        } else {
            views.setViewVisibility(R.id.character_widget_card, View.GONE)
            views.setImageViewBitmap(R.id.character_widget_card, null)
        }
        return CharacterWidgetArtwork(thumb, card, pagedGreeting.pageCount)
    } catch (error: Exception) { thumb?.recycle(); card?.recycle(); throw error }
}
