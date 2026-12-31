package me.rerere.rikkahub.ui.pages.orbis

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.OrbisDraftStore
import me.rerere.rikkahub.data.orbis.integration.*
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.json.JSONObject
import org.koin.compose.koinInject
import java.io.File

/**
 * Embedded TechHub collaboration view.
 *
 * Strictly isolated from AI prompts, tool execution, and global Settings exports:
 * - Only loads the user's explicitly bound TechHub origin inside the authenticated WebView.
 * - Any external link opens in the system browser instead of the authenticated WebView.
 * - Provides full TechHub 0.2.4 feature parity (decision board, avatars, quotes, themes,
 *   150 MiB SAF attachment downloads, file/image picker, and native `TechHubVoice` recording).
 */
@Composable
fun OrbisTechHubPage(hostVisible: Boolean = true) {
    val store = koinInject<OrbisIntegrationConnections>()[OrbisIntegration.TECH_HUB]
    val connection by store.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var useLegacyNative by remember { mutableStateOf(false) }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Clear WebView session cookie for any previous origin whenever the connection is edited or switched.
    var lastBoundBaseUrl by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(connection.revision, connection.available, connection.activeBaseUrl) {
        val prev = lastBoundBaseUrl
        val cur = if (connection.available) connection.activeBaseUrl else null
        if (prev != null && prev != cur) {
            clearTechHubWebSessionCookie(prev)
        }
        lastBoundBaseUrl = cur
    }

    // A changed/disconnected authorization drops the old room scope and cancels
    // its pending network calls; old credentials never serve the new view.
    key(connection.revision, connection.available, useLegacyNative) {
        if (useLegacyNative && connection.available) {
            LegacyNativeTechHubContent(
                store = store,
                available = connection.available,
                active = hostVisible && resumed,
                onSwitchToWeb = { useLegacyNative = false },
            )
        } else {
            EmbeddedTechHubWebContent(
                store = store,
                connection = connection,
                active = hostVisible && resumed,
                onSwitchToLegacy = { useLegacyNative = true },
            )
        }
    }
}

private fun clearTechHubWebSessionCookie(baseUrl: String) {
    runCatching {
        val cm = CookieManager.getInstance()
        cm.setCookie(baseUrl, "techhub_session=; Max-Age=0; Path=/")
        cm.flush()
    }
}

private data class PendingTechHubDownload(
    val file: File,
    val name: String,
    val mime: String,
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun EmbeddedTechHubWebContent(
    store: OrbisConnectionStore,
    connection: OrbisConnectionState,
    active: Boolean,
    onSwitchToLegacy: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val settings = LocalSettings.current
    val appearance = communityAppearance()
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val webClient = remember { OrbisTechHubWebClient() }

    var showConnectDialog by remember { mutableStateOf(false) }
    var showInfoDialog by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webViewInitFailed by remember { mutableStateOf(false) }

    var authBusy by remember { mutableStateOf(false) }
    var authError by remember { mutableStateOf<String?>(null) }
    var authenticatedOnce by remember { mutableStateOf(false) }
    var statusLabel by remember { mutableStateOf(if (connection.available) "正在连接…" else "未接入") }
    var pageProgress by remember { mutableIntStateOf(0) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    val boundBaseUrl = remember(connection.activeBaseUrl, connection.available) {
        if (connection.available) runCatching { normalizeTechHubBaseUrl(connection.activeBaseUrl) }.getOrNull() else null
    }
    val dualRouteLabels = remember(connection.baseUrl, connection.secondaryBaseUrl, connection.hasSecondaryBaseUrl) {
        if (connection.hasSecondaryBaseUrl) {
            OrbisTechHubWebPolicy.routeDisplayLabels(connection.baseUrl, connection.secondaryBaseUrl)
        } else null
    }
    val activeRouteLabel = dualRouteLabels?.let { if (connection.usingSecondary) it.second else it.first }
    val alternateRouteLabel = dualRouteLabels?.let { if (connection.usingSecondary) it.first else it.second }
    var switchingRoute by remember { mutableStateOf(false) }

    fun toggleRoute() {
        if (switchingRoute || authBusy || !connection.hasSecondaryBaseUrl) return
        switchingRoute = true
        scope.launch {
            try {
                store.switchActiveEndpoint(!connection.usingSecondary)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(appContext, "切换路线失败，请稍后重试", Toast.LENGTH_SHORT).show()
            } finally {
                switchingRoute = false
            }
        }
    }

    // Track currently loaded main-frame URL for strict JS-bridge origin gating.
    val currentMainUrlRef = remember { java.util.concurrent.atomic.AtomicReference<String?>(null) }
    fun currentOriginIsTrustedHub(): Boolean {
        val bound = boundBaseUrl ?: return false
        val raw = currentMainUrlRef.get() ?: return false
        return OrbisTechHubWebPolicy.isSameOrigin(raw, bound)
    }

    // File chooser state (image / file uploads in TechHub composer)
    var fileChooserCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val fileChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = if (result.resultCode == Activity.RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        } else null
        fileChooserCallback?.onReceiveValue(uris)
        fileChooserCallback = null
    }

    // 150 MiB SAF attachment download state
    var pendingDownload by remember { mutableStateOf<PendingTechHubDownload?>(null) }
    var downloadBusy by remember { mutableStateOf(false) }
    val saveDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri ->
        val pending = pendingDownload
        pendingDownload = null
        if (destUri == null || pending == null) {
            pending?.file?.delete()
            downloadBusy = false
            Toast.makeText(appContext, "已取消保存附件", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        if (destUri.scheme != "content") {
            pending.file.delete()
            downloadBusy = false
            Toast.makeText(appContext, "文件保存位置无效，请重新选择", Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        scope.launch(Dispatchers.IO) {
            val msg = try {
                appContext.contentResolver.openOutputStream(destUri, "w")?.use { output ->
                    pending.file.inputStream().use { input -> input.copyTo(output) }
                } ?: throw java.io.IOException("无法打开保存位置")
                "附件已保存：${pending.name}"
            } catch (_: Exception) {
                "保存失败，请检查存储空间或重新选择位置"
            } finally {
                pending.file.delete()
            }
            withContext(Dispatchers.Main.immediate) {
                downloadBusy = false
                Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun beginAttachmentDownload(url: String) {
        val bound = boundBaseUrl ?: return
        if (downloadBusy) return
        if (!OrbisTechHubWebPolicy.isAllowedAttachmentDownload(url, bound)) {
            Toast.makeText(appContext, "仅支持下载当前已连接 TechHub 的附件", Toast.LENGTH_LONG).show()
            return
        }
        val cookie = CookieManager.getInstance().getCookie(url).orEmpty()
        if (OrbisTechHubWebPolicy.sessionCookie(cookie) == null) {
            Toast.makeText(appContext, "登录已失效，请点右上角刷新后重试", Toast.LENGTH_LONG).show()
            return
        }
        downloadBusy = true
        Toast.makeText(appContext, "正在准备附件，完成后请选择保存位置", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            var temp: File? = null
            try {
                temp = File.createTempFile("orbis-techhub-dl-", ".tmp", appContext.cacheDir)
                val meta = webClient.downloadAttachment(url, bound, cookie, temp)
                val fileName = OrbisTechHubWebPolicy.decodeDispositionFilename(meta.contentDisposition)
                    ?: OrbisTechHubWebPolicy.safeDownloadName(
                        URLUtil.guessFileName(url, meta.contentDisposition, meta.mimeType)
                    )
                val ready = PendingTechHubDownload(temp, fileName, meta.mimeType)
                withContext(Dispatchers.Main.immediate) {
                    pendingDownload = ready
                    try {
                        saveDocumentLauncher.launch(ready.name)
                    } catch (_: Exception) {
                        ready.file.delete()
                        pendingDownload = null
                        downloadBusy = false
                        Toast.makeText(appContext, "无法打开系统文件保存器", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (cancelled: CancellationException) {
                temp?.delete()
                throw cancelled
            } catch (error: Exception) {
                temp?.delete()
                withContext(Dispatchers.Main.immediate) {
                    downloadBusy = false
                    val msg = (error as? OrbisTechHubWebException)?.message ?: "下载失败，请检查网络后重试"
                    Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // Native `TechHubVoice` 16 kHz `.m4a` voice recorder bridge (same contract as TechHub APK 0.2.4)
    val voiceLock = remember { Any() }
    var voiceRecorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var voiceFile by remember { mutableStateOf<File?>(null) }
    var voiceStartElapsedMs by remember { mutableLongStateOf(0L) }

    fun releaseVoiceRecorder(deleteFile: Boolean) {
        synchronized(voiceLock) {
            val rec = voiceRecorder
            voiceRecorder = null
            if (rec != null) {
                runCatching { rec.stop() }
                runCatching { rec.reset() }
                runCatching { rec.release() }
            }
            if (deleteFile) {
                voiceFile?.delete()
                voiceFile = null
            }
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            appContext,
            if (granted) "已获得麦克风权限，可再次按住说话" else "未授予麦克风权限，暂时无法发语音",
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun emitVoiceResultToJs(jsonStr: String) {
        mainHandler.post {
            val wv = webViewRef ?: return@post
            if (!currentOriginIsTrustedHub()) return@post
            val quoted = JSONObject.quote(jsonStr)
            wv.evaluateJavascript("window.__onTechHubVoiceDone && window.__onTechHubVoiceDone($quoted);", null)
        }
    }

    val voiceBridge = remember(boundBaseUrl) {
        object {
            @JavascriptInterface
            fun isAvailable(): Boolean = currentOriginIsTrustedHub()

            @JavascriptInterface
            fun start(): String {
                if (!currentOriginIsTrustedHub()) return "forbidden"
                if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    mainHandler.post { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    return "permission_requested"
                }
                synchronized(voiceLock) {
                    releaseVoiceRecorder(deleteFile = true)
                    return try {
                        val out = File.createTempFile("orbis-techhub-voice-", ".m4a", appContext.cacheDir)
                        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(appContext)
                        else @Suppress("DEPRECATION") MediaRecorder()
                        rec.setAudioSource(MediaRecorder.AudioSource.MIC)
                        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                        rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                        rec.setAudioChannels(1)
                        rec.setAudioSamplingRate(16_000)
                        rec.setAudioEncodingBitRate(32_000)
                        rec.setMaxDuration(120_000)
                        rec.setOutputFile(out.absolutePath)
                        rec.prepare()
                        rec.start()
                        voiceRecorder = rec
                        voiceFile = out
                        voiceStartElapsedMs = SystemClock.elapsedRealtime()
                        "ok"
                    } catch (_: Exception) {
                        releaseVoiceRecorder(deleteFile = true)
                        "recorder_error"
                    }
                }
            }

            @JavascriptInterface
            fun cancel(): String {
                if (!currentOriginIsTrustedHub()) return "forbidden"
                releaseVoiceRecorder(deleteFile = true)
                return "cancelled"
            }

            @JavascriptInterface
            fun stopAndSend(room: String, toCsv: String, replyTo: String) {
                val bound = boundBaseUrl
                if (bound == null || !currentOriginIsTrustedHub()) {
                    emitVoiceResultToJs(JSONObject(mapOf("ok" to false, "error" to "非授权页面")).toString())
                    return
                }
                val recorded: File?
                val durationMs: Long
                synchronized(voiceLock) {
                    val rec = voiceRecorder
                    voiceRecorder = null
                    recorded = voiceFile
                    voiceFile = null
                    durationMs = (SystemClock.elapsedRealtime() - voiceStartElapsedMs).coerceAtLeast(0L)
                    if (rec != null) {
                        runCatching { rec.stop() }
                        runCatching { rec.reset() }
                        runCatching { rec.release() }
                    }
                }
                if (recorded == null || !recorded.isFile || recorded.length() <= 0L || durationMs < 400L) {
                    recorded?.delete()
                    emitVoiceResultToJs(JSONObject(mapOf("ok" to false, "error" to "说话时间太短啦")).toString())
                    return
                }
                val cookie = CookieManager.getInstance().getCookie(bound).orEmpty()
                scope.launch(Dispatchers.IO) {
                    try {
                        val resJson = webClient.uploadVoice(
                            boundBaseUrl = bound,
                            cookieHeader = cookie,
                            room = room.ifBlank { "general" },
                            file = recorded,
                            durationMs = durationMs,
                            toCsv = toCsv,
                            replyTo = replyTo,
                        )
                        emitVoiceResultToJs(resJson)
                    } catch (e: Exception) {
                        val msg = (e as? OrbisTechHubWebException)?.message ?: "发送失败，请检查网络后重试"
                        emitVoiceResultToJs(JSONObject(mapOf("ok" to false, "error" to msg)).toString())
                    } finally {
                        recorded.delete()
                    }
                }
            }
        }
    }

    // Release voice recorder when page loses visibility; clean up all resources on dispose.
    DisposableEffect(active) {
        if (!active) releaseVoiceRecorder(deleteFile = true)
        onDispose { }
    }
    DisposableEffect(Unit) {
        onDispose {
            releaseVoiceRecorder(deleteFile = true)
            fileChooserCallback?.onReceiveValue(null)
            fileChooserCallback = null
            pendingDownload?.file?.delete()
            pendingDownload = null
            webViewRef?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.removeJavascriptInterface("TechHubVoice")
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
            webViewRef = null
        }
    }

    // Authenticate via `/ui/login` on initial mount or explicit reload; avoid wiping scroll on resume.
    var lastLoadedNonce by remember { mutableIntStateOf(-1) }
    LaunchedEffect(boundBaseUrl, active, reloadNonce, webViewRef) {
        val bound = boundBaseUrl ?: return@LaunchedEffect
        val wv = webViewRef ?: return@LaunchedEffect
        if (!active) return@LaunchedEffect
        if (authenticatedOnce && reloadNonce == lastLoadedNonce && authError == null) {
            return@LaunchedEffect
        }
        val credential = store.readCredential() ?: return@LaunchedEffect
        authBusy = true
        authError = null
        statusLabel = "正在登录…"
        try {
            val setCookie = withContext(Dispatchers.IO) {
                webClient.createUiSession(credential.baseUrl, credential.token)
            }
            ensureActive()
            lastLoadedNonce = reloadNonce
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, false)
            cm.setCookie(bound, setCookie) {
                cm.flush()
                if (webViewRef === wv) {
                    authenticatedOnce = true
                    statusLabel = "正在加载…"
                    wv.loadUrl("$bound/ui")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            authError = OrbisTechHubWebPolicy.formatConnectionError(failure, bound)
            statusLabel = "连接异常"
        } finally {
            authBusy = false
        }
    }

    BackHandler(enabled = webViewRef?.canGoBack() == true) {
        webViewRef?.goBack()
    }

    OrbisCommunityBackdrop(settings, active) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = OrbisTheme.colors.ink,
            topBar = {
                Surface(color = OrbisTheme.colors.panel.copy(alpha = appearance.composerOpacity)) {
                    Row(
                        modifier = Modifier
                            .statusBarsPadding()
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BackButton()
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "TechHub · 星光茶室",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (activeRouteLabel != null) "$statusLabel · $activeRouteLabel" else statusLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = OrbisTheme.colors.mutedInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (connection.available && alternateRouteLabel != null) {
                            TextButton(
                                onClick = ::toggleRoute,
                                enabled = !authBusy && !switchingRoute,
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                modifier = Modifier.testTag("orbis-techhub-switch-route"),
                            ) {
                                Text("切$alternateRouteLabel")
                            }
                        }
                        if (connection.available) {
                            TextButton(
                                onClick = {
                                    authError = null
                                    reloadNonce++
                                },
                                enabled = !authBusy,
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) {
                                Text("刷新")
                            }
                        }
                        TextButton(
                            onClick = { showConnectDialog = true },
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Text(if (connection.available) "连接" else "接入")
                        }
                        IconButton(onClick = { showInfoDialog = true }) {
                            Text("ⓘ")
                        }
                    }
                }
            },
            bottomBar = { OrbisChatDock(currentLabel = "当前 TechHub") },
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding()
                    .testTag("orbis-techhub-embedded-root"),
            ) {
                when {
                    !connection.available || boundBaseUrl == null -> {
                        // Welcoming foolproof setup state
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 24.dp, vertical = 32.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = OrbisTheme.colors.panel.copy(alpha = 0.94f),
                                tonalElevation = 2.dp,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(
                                        text = "接入 TechHub · 星光茶室",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = OrbisTheme.colors.ink,
                                    )
                                    Text(
                                        text = "填上你的 TechHub 地址和 human Token，就能直接在 Orbis 里使用完整版星光茶室（群聊、拍板看板、语音、附件下载与主题实时同步）。",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = OrbisTheme.colors.mutedInk,
                                    )
                                    Text(
                                        text = "提示：也可以直接在聊天里跟 AI 说「帮我接入 TechHub」并把网址发给它，让 AI 帮你填好地址弹出接入卡。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OrbisTheme.colors.mutedInk,
                                    )
                                    connection.error?.let {
                                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Button(
                                        onClick = { showConnectDialog = true },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("立即接入 TechHub")
                                    }
                                }
                            }
                        }
                    }

                    webViewInitFailed -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("本机系统 WebView 暂时无法启动，可切换至轻量原生视图。")
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = onSwitchToLegacy) { Text("切换轻量原生模式") }
                        }
                    }

                    else -> {
                        AndroidView(
                            modifier = Modifier.fillMaxSize().testTag("orbis-techhub-webview"),
                            factory = { ctx ->
                                runCatching {
                                    WebView(ctx).apply {
                                        configureOrbisHomeLayout()
                                        webViewRef = this
                                        CookieManager.getInstance().setAcceptCookie(true)
                                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                                        this.settings.apply {
                                            javaScriptEnabled = true
                                            domStorageEnabled = true
                                            databaseEnabled = true
                                            allowFileAccess = false
                                            allowContentAccess = false
                                            mediaPlaybackRequiresUserGesture = false
                                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                            javaScriptCanOpenWindowsAutomatically = false
                                            setSupportMultipleWindows(false)
                                            setGeolocationEnabled(false)
                                            userAgentString = "$userAgentString ${OrbisTechHubWebPolicy.USER_AGENT_SUFFIX}"
                                        }
                                        addJavascriptInterface(voiceBridge, "TechHubVoice")
                                        setDownloadListener { url, _, _, _, _ ->
                                            beginAttachmentDownload(url)
                                        }
                                        webChromeClient = object : WebChromeClient() {
                                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                pageProgress = newProgress
                                            }

                                            override fun onPermissionRequest(request: PermissionRequest) {
                                                // Voice recording uses the native TechHubVoice bridge + RECORD_AUDIO permission.
                                                request.deny()
                                            }

                                            override fun onGeolocationPermissionsShowPrompt(
                                                origin: String?,
                                                callback: GeolocationPermissions.Callback?,
                                            ) {
                                                callback?.invoke(origin, false, false)
                                            }

                                            override fun onShowFileChooser(
                                                webView: WebView?,
                                                callback: ValueCallback<Array<Uri>>?,
                                                fileChooserParams: FileChooserParams?,
                                            ): Boolean {
                                                callback ?: return false
                                                fileChooserCallback?.onReceiveValue(null)
                                                fileChooserCallback = callback
                                                val pickerIntent = runCatching {
                                                    fileChooserParams?.createIntent()
                                                }.getOrNull() ?: Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                                    addCategory(Intent.CATEGORY_OPENABLE)
                                                    type = "*/*"
                                                }
                                                return try {
                                                    fileChooserLauncher.launch(
                                                        Intent.createChooser(pickerIntent, "选择图片或文件")
                                                    )
                                                    true
                                                } catch (_: ActivityNotFoundException) {
                                                    fileChooserCallback?.onReceiveValue(null)
                                                    fileChooserCallback = null
                                                    Toast.makeText(appContext, "手机上没有可用的文件选择器", Toast.LENGTH_LONG).show()
                                                    false
                                                }
                                            }
                                        }
                                        webViewClient = object : WebViewClient() {
                                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                                currentMainUrlRef.set(url)
                                                statusLabel = "正在加载…"
                                            }

                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                currentMainUrlRef.set(url)
                                                if (authError == null) {
                                                    statusLabel = "已连接 · 完整同步"
                                                }
                                            }

                                            override fun onReceivedError(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                                error: WebResourceError?,
                                            ) {
                                                if (request?.isForMainFrame != true) return
                                                statusLabel = "连接中断"
                                                authError = OrbisTechHubWebPolicy.formatConnectionError(
                                                    OrbisTechHubWebException("network"),
                                                    boundBaseUrl,
                                                )
                                            }

                                            override fun shouldOverrideUrlLoading(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                            ): Boolean {
                                                val uri = request?.url ?: return false
                                                val urlStr = uri.toString()
                                                if (request.isForMainFrame &&
                                                    OrbisTechHubWebPolicy.isAllowedAttachmentDownload(urlStr, boundBaseUrl)
                                                ) {
                                                    beginAttachmentDownload(urlStr)
                                                    return true
                                                }
                                                if (OrbisTechHubWebPolicy.isSameOrigin(urlStr, boundBaseUrl)) {
                                                    return false
                                                }
                                                // Never load external origins inside the authenticated TechHub WebView.
                                                if (uri.scheme in setOf("http", "https")) {
                                                    runCatching {
                                                        context.startActivity(
                                                            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        )
                                                    }
                                                }
                                                return true
                                            }
                                        }
                                    }
                                }.getOrElse {
                                    webViewInitFailed = true
                                    android.view.View(ctx)
                                }
                            },
                        )

                        if (authBusy || pageProgress in 1..99) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter),
                            )
                        }

                        authError?.let { errText ->
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = OrbisTheme.colors.panel.copy(alpha = 0.96f),
                                tonalElevation = 4.dp,
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(horizontal = 22.dp)
                                    .fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "暂时连不上 TechHub",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                    Text(
                                        text = errText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = OrbisTheme.colors.ink,
                                    )
                                    Text(
                                        text = "当前地址：$boundBaseUrl",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OrbisTheme.colors.mutedInk,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (alternateRouteLabel != null) {
                                            Button(
                                                onClick = ::toggleRoute,
                                                enabled = !authBusy && !switchingRoute,
                                            ) {
                                                Text("切到$alternateRouteLabel")
                                            }
                                        }
                                        Button(
                                            onClick = {
                                                authError = null
                                                reloadNonce++
                                            },
                                            enabled = !authBusy && !switchingRoute,
                                        ) {
                                            Text("重试连接")
                                        }
                                        OutlinedButton(
                                            onClick = { showConnectDialog = true },
                                            enabled = !authBusy && !switchingRoute,
                                        ) {
                                            Text("修改地址 / Token")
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

    if (showConnectDialog) {
        OrbisTechHubConnectDialog(
            onConnectedOpenHub = {
                authError = null
                reloadNonce++
            },
            onDismiss = { showConnectDialog = false },
        )
    }

    if (showInfoDialog) {
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            title = { Text("Orbis 内嵌 TechHub · 说明") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "这里直接安全加载你自己的 TechHub 服务端界面，功能与 TechHub 网页版及独立 APK 保持实时同步（含拍板看板、Q版头像、引用回复、语音消息、150 MiB 附件下载与主题）。",
                    )
                    Text(
                        "安全隔离：仅允许访问你绑定的这一个 TechHub 地址，点击聊天里的外部链接会自动交由系统浏览器打开；你的 Token 仅加密保存在本机，不会进入 Orbis 聊天记录或泄露给 AI。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (connection.available) {
                        TextButton(onClick = { showInfoDialog = false; onSwitchToLegacy() }) {
                            Text("切换旧版轻量原生视图")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) { Text("知道了") }
            },
        )
    }
}

/** Legacy lightweight native TechHub view retained as fallback for WebView-restricted devices. */
@Composable
private fun LegacyNativeTechHubContent(
    store: OrbisConnectionStore,
    available: Boolean,
    active: Boolean,
    onSwitchToWeb: () -> Unit,
) {
    val client = remember { OrbisTechHubClient() }
    val previewCache = remember { HubPreviewPageCache() }
    DisposableEffect(previewCache) { onDispose { previewCache.close() } }
    DisposableEffect(active) { previewCache.setActive(active); onDispose { } }
    val context = LocalContext.current.applicationContext
    val settings = LocalSettings.current
    val appearance = communityAppearance()
    val clipboard = LocalClipboardManager.current
    val dark = LocalDarkMode.current
    val mediaFiles = remember(context) { HubMediaFiles(context.noBackupFilesDir) }
    val mediaDraftOwner = remember(mediaFiles) { HubMediaDraftOwner { runCatching { mediaFiles.discard(it) } } }
    var pickedMedia by remember { mutableStateOf<HubUploadAttachment?>(null) }
    var about by remember { mutableStateOf(false) }
    val outbox = remember(context) { OrbisTechHubOutbox.get(context) }
    val outboxState by outbox.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var rooms by remember { mutableStateOf<List<HubRoom>>(emptyList()) }
    var room by remember { mutableStateOf<String?>(null) }
    var roomMenu by remember { mutableStateOf(false) }
    var messages by remember { mutableStateOf<List<HubMessage>>(emptyList()) }
    var cursor by remember { mutableLongStateOf(0) }
    var hasOlder by remember { mutableStateOf(false) }
    var historyMode by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var olderUntil by remember { mutableLongStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var olderLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val draftStore = remember(context) { OrbisDraftStore.get(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val activeDraftKey = room?.let { OrbisDraftStore.techHubKey(it) }.orEmpty()
    var draft by remember(activeDraftKey) {
        mutableStateOf(if (activeDraftKey.isEmpty()) "" else draftStore.read(activeDraftKey)?.text.orEmpty())
    }
    val roomDraftHolder = remember(activeDraftKey) { object { var text = draft } }
    SideEffect { roomDraftHolder.text = draft }
    LaunchedEffect(activeDraftKey, draft) {
        if (activeDraftKey.isEmpty()) return@LaunchedEffect
        delay(350)
        withContext(Dispatchers.IO) { draftStore.save(activeDraftKey, draft) }
    }
    DisposableEffect(lifecycleOwner, activeDraftKey, roomDraftHolder) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && activeDraftKey.isNotEmpty()) {
                draftStore.save(activeDraftKey, roomDraftHolder.text)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (activeDraftKey.isNotEmpty()) {
                draftStore.save(activeDraftKey, roomDraftHolder.text)
            }
        }
    }
    var pending by remember { mutableStateOf<HubSendIntent?>(null) }
    var sending by remember { mutableStateOf(false) }
    var sendJob by remember { mutableStateOf<Job?>(null) }
    var sendStatus by remember { mutableStateOf<String?>(null) }
    var clearPending by remember { mutableStateOf(false) }
    var retryPending by remember { mutableStateOf(false) }
    var jumpToBottom by remember { mutableIntStateOf(0) }
    DisposableEffect(mediaDraftOwner) { onDispose { mediaDraftOwner.clear() } }

    DisposableEffect(active, available) {
        if (!active || !available) sendJob?.cancel()
        onDispose { sendJob?.cancel() }
    }
    LaunchedEffect(available, active, outboxState) {
        outbox.load()
        pending = if (available && active) store.readCredential()?.let { outbox.pendingFor(it) } else null
        pending?.let { if (!sending) room = it.room }
    }
    LaunchedEffect(active, available, refresh) {
        if (!active || !available) return@LaunchedEffect
        try {
            val credential = store.readCredential() ?: return@LaunchedEffect
            rooms = client.rooms(credential)
            val pendingRoom = outbox.pendingFor(credential)?.room
            if (pendingRoom != null) room = pendingRoom
            else if (room !in rooms.map { it.room }) room = rooms.firstOrNull()?.room
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { error = "暂时无法读取房间，请检查连接后刷新。" }
    }
    LaunchedEffect(room, active, available, historyMode, refresh) {
        val selected = room ?: return@LaunchedEffect
        if (!active || !available || historyMode) return@LaunchedEffect
        val credential = store.readCredential() ?: return@LaunchedEffect
        loading = true
        try {
            val first = client.page(credential, selected, tail = true)
            ensureActive()
            messages = first.events; cursor = first.nextCursor; hasOlder = first.hasOlder
            error = null; jumpToBottom++
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (failure: Exception) {
            error = hubReadError(failure)
            return@LaunchedEffect
        } finally { loading = false }
        var failures = 0
        while (isActive) {
            try {
                val page = client.page(credential, selected, after = cursor, waitSeconds = 25)
                ensureActive()
                val nearBottom = !listState.canScrollForward
                val bounded = messages.size + page.events.size > HUB_VISIBLE_MESSAGES
                messages = mergeHubMessages(messages, page.events, keepNewest = true)
                cursor = page.nextCursor
                if (bounded) hasOlder = true
                if (nearBottom && page.events.isNotEmpty()) jumpToBottom++
                failures = 0; error = null
                if (page.events.isEmpty()) delay(500)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (failure: Exception) {
                error = hubReadError(failure)
                if ((failure as? OrbisTechHubException)?.reason in setOf("unauthorized", "invalid_response", "not_found")) break
                failures = (failures + 1).coerceAtMost(5)
                delay((1L shl failures) * 1000)
            }
        }
    }
    LaunchedEffect(olderUntil, room, active, available) {
        val selected = room ?: return@LaunchedEffect
        if (olderUntil <= 0 || !active || !available) return@LaunchedEffect
        val credential = store.readCredential() ?: return@LaunchedEffect
        olderLoading = true
        try {
            val page = client.page(credential, selected, until = olderUntil, tail = true)
            ensureActive()
            messages = mergeHubMessages(messages, page.events, keepNewest = false)
            hasOlder = page.hasOlder
            error = null
            listState.scrollToItem(0)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (failure: Exception) { error = hubReadError(failure)
        } finally { olderLoading = false }
    }
    LaunchedEffect(jumpToBottom) {
        if (messages.isNotEmpty() && !historyMode) listState.scrollToItem(messages.lastIndex + 1)
    }

    fun send(retry: Boolean) {
        if (sending || outboxState.busy || !active || !available) return
        if (retry && (!outboxState.canRetry || pending == null)) return
        if (!retry && !outboxState.canSendNew) return
        val selected = (if (retry) pending?.room else room) ?: return
        sending = true
        val message = draft
        val attachment = if (retry) null else pickedMedia
        sendStatus = "正在保存发送编号并发送…"
        sendJob = scope.launch {
            try {
                val credential = store.readCredential() ?: error("disconnected")
                val sent = outbox.send(credential, selected, message, retry, attachment = attachment,
                    onAttachmentClaimed = { claimed ->
                        mediaDraftOwner.claim(claimed)
                        if (pickedMedia == claimed) pickedMedia = null
                    }) { intent ->
                    check(store.state.value.available && store.state.value.revision == credential.revision)
                    if (intent.attachment == null) client.send(credential, intent)
                    else { client.upload(credential, intent, mediaFiles); emptyList() }
                }
                ensureActive()
                if (room == selected) {
                    messages = mergeHubMessages(messages, sent, keepNewest = true)
                    jumpToBottom++
                }
                draftStore.clear(OrbisDraftStore.techHubKey(selected))
                if (room == selected) roomDraftHolder.text = ""
                pending = null; draft = ""; sendStatus = "已由服务确认接收。"
            } catch (cancelled: CancellationException) {
                sendStatus = "发送结果尚未确认；不会自动补发。返回后可使用同一发送编号重试。"
                throw cancelled
            } catch (failure: Exception) {
                sendStatus = when ((failure as? HubOutboxException)?.reason) {
                    "receipt_cleanup_failed" -> "服务已确认接收，但本机发送记录未能清理。已锁定新发送；请先核实，勿重发。"
                    "storage_unavailable" -> "发送记录无法安全保存或读取，已锁定发送。不会自动补发或覆盖旧记录。"
                    "configuration_changed", "pending_exists" -> "仍有待确认的发送，请切回原连接核实或明确放弃后再发。"
                    "retry_expired" -> "原发送编号已超过 24 小时，禁止重试；请先核实群消息。"
                    else -> if (failure is IllegalArgumentException) "消息最多 4,000 个字符；附件需完整且在大小限制内。"
                        else "发送结果尚未确认；不会自动补发。可用同一发送编号重试，请勿另发重复消息。"
                }
            } finally { sending = false }
        }
    }

    OrbisCommunityBackdrop(settings, active) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = OrbisTheme.colors.ink,
            topBar = {
                Surface(color = OrbisTheme.colors.panel.copy(alpha = appearance.composerOpacity)) {
                    Row(Modifier.statusBarsPadding().fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                        BackButton()
                        Box(Modifier.weight(1f)) {
                            TextButton(onClick = { roomMenu = true }, enabled = available && !sending && !outboxState.busy && !outboxState.hasPending) {
                                Text(room?.let { "TechHub · $it ▾" } ?: "TechHub · 选择房间", maxLines = 1)
                            }
                            DropdownMenu(expanded = roomMenu, onDismissRequest = { roomMenu = false }, modifier = Modifier.heightIn(max = 280.dp)) {
                                rooms.forEach { entry ->
                                    DropdownMenuItem(text = { Text(entry.room) }, onClick = {
                                        if (activeDraftKey.isNotEmpty()) draftStore.save(activeDraftKey, draft)
                                        roomMenu = false; room = entry.room; messages = emptyList(); cursor = 0
                                        historyMode = false; olderUntil = 0; sendStatus = null; error = null; refresh++
                                        mediaDraftOwner.clear(); pickedMedia = null
                                    })
                                }
                            }
                        }
                        TextButton(onClick = onSwitchToWeb) { Text("完整版") }
                        TextButton(onClick = { historyMode = false; olderUntil = 0; refresh++ }, enabled = available && !sending) { Text("最新") }
                        IconButton(onClick = { about = true }) { Text("ⓘ") }
                    }
                }
            },
            bottomBar = { OrbisChatDock(currentLabel = "当前 TechHub") },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().padding(horizontal = 12.dp)) {
                if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp))
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 10.dp)) {
                    item(key = "history") {
                        if (hasOlder || historyMode) Row {
                            TextButton(onClick = {
                                val oldest = messages.firstOrNull()?.seq ?: 0
                                if (oldest > 1) { historyMode = true; olderUntil = oldest - 1 }
                            }, enabled = hasOlder && !olderLoading && active) {
                                Text(if (olderLoading) "读取中…" else "更早消息")
                            }
                            if (historyMode) Text("正在看历史 · 暂停实时跟随", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    items(messages, key = { "message-${it.seq}" }) { message ->
                        val memberColor = communityMemberColor(message.from, dark)
                        val human = message.from == "human"
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (human) UIAvatar(settings.displaySetting.userNickname, settings.displaySetting.userAvatar, Modifier.size(28.dp))
                                else Surface(color = memberColor.copy(alpha = .28f), shape = CircleShape) {
                                    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) { Text(hubMemberLabel(message.from).take(1)) }
                                }
                                Text("${if (human && settings.displaySetting.userNickname.isNotBlank()) settings.displaySetting.userNickname else hubMemberLabel(message.from)} · #${message.seq}",
                                    color = OrbisTheme.colors.ink, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    runCatching { clipboard.setText(AnnotatedString(message.text)) }
                                        .onSuccess { sendStatus = "已复制消息 #${message.seq}。" }
                                        .onFailure { sendStatus = "复制未完成，请长按正文选择。" }
                                }, enabled = message.text.isNotEmpty(), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text("复制", style = MaterialTheme.typography.labelSmall) }
                            }
                            Surface(color = memberColor.copy(alpha = appearance.bubbleOpacityForRole(human)), shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth().padding(start = 34.dp)) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                    SelectionContainer { Text(message.text, modifier = Modifier.padding(vertical = 6.dp)) }
                                    message.attachment?.let { attachment ->
                                        val visible by remember(message.seq) {
                                            derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key == "message-${message.seq}" } }
                                        }
                                        HubAttachmentCard(attachment, store, client, active, visible, previewCache) { sendStatus = it }
                                    }
                                    Text(message.createdAt, style = MaterialTheme.typography.labelSmall, color = OrbisTheme.colors.mutedInk)
                                }
                            }
                        }
                    }
                    if (messages.isEmpty() && !loading) item { Text("此房间暂时没有已读取的消息。") }
                }
                if (sendStatus != null) Text(sendStatus!!, style = MaterialTheme.typography.bodySmall)
                if (outboxState.failed) Text("本机发送记录异常，已停止新发送和重试。不会覆盖它；请先核实群消息后再明确放弃记录。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                if (outboxState.hasPending && pending == null) Text("另一连接仍有一条待确认消息。切回原连接可用原编号核实重试；这里不会显示它的正文或自动发送。",
                    style = MaterialTheme.typography.bodySmall)
                pending?.let { intent ->
                    Text(if (outboxState.receiptConfirmed) "服务已确认接收，本机记录尚待清理；请勿重发。"
                        else "已保留待确认发送（退出或重启后仍保留，不自动重发）。",
                        style = MaterialTheme.typography.bodySmall)
                    Text("房间 ${intent.room} · ${intent.attachment?.filename?.plus(" · ").orEmpty()}${intent.text.take(100)}${if (intent.text.length > 100) "…" else ""}",
                        maxLines = 2, style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick = { retryPending = true }, enabled = active && !sending && outboxState.canRetry && intent.retryAllowed(System.currentTimeMillis())) {
                            Text("同一编号重试")
                        }
                    }
                    if (!intent.retryAllowed(System.currentTimeMillis())) Text("已超过 24 小时，原幂等保障过期，禁止重试。请先人工核实群消息。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (outboxState.hasPending || outboxState.failed) TextButton(onClick = { clearPending = true },
                    enabled = !sending && !outboxState.busy) { Text("核实后放弃本机重试记录") }
                OrbisCommunityComposer(value = draft, onValueChange = { if (it.codePointCount(0, it.length) <= 4000) draft = it },
                    onSend = { send(false) }, enabled = outboxState.canSendNew && !sending,
                    sendEnabled = active && !sending && outboxState.canSendNew && (draft.isNotBlank() || pickedMedia != null) && room != null,
                    placeholder = "发送到 TechHub…", appearance = appearance, sending = sending,
                    attachmentActions = {
                        HubMediaPicker(outboxState.canSendNew && !sending && room != null, active, mediaFiles,
                            onPicked = { next -> mediaDraftOwner.replace(next); pickedMedia = next },
                            onStatus = { sendStatus = it })
                    },
                    pendingContent = {
                        pickedMedia?.let { media ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("附件 · ${media.filename}", Modifier.weight(1f).padding(start = 12.dp), maxLines = 1, style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { mediaDraftOwner.clear(); pickedMedia = null }) { Text("移除") }
                            }
                        }
                    })
            }
        }
    }
    if (about) AlertDialog(onDismissRequest = { about = false }, title = { Text("TechHub 轻量原生模式") },
        text = { Text("此模式为旧版轻量原生视图（不支持拍板看板与新版语音消息）；点右上角「完整版」即可回到完整内嵌星光茶室。") },
        confirmButton = { TextButton(onClick = { about = false }) { Text("知道了") } })
    if (retryPending) AlertDialog(onDismissRequest = { retryPending = false }, title = { Text("先核对群消息") },
        text = { Text("原消息或附件可能已到达群里。将使用原编号和原内容重试，请先点“最新”检查。确定尚未看到原消息，再继续。") },
        confirmButton = { TextButton(onClick = { retryPending = false; send(true) }) { Text("已核对，原编号重试") } },
        dismissButton = { TextButton(onClick = { retryPending = false }) { Text("先检查") } })
    if (clearPending) AlertDialog(onDismissRequest = { clearPending = false },
        title = { Text("仅放弃本机重试？") },
        text = { Text("原消息可能已到达群里。这不会撤回或删除服务器消息；再次发送会是新消息，请先核实。") },
        confirmButton = {
            TextButton(onClick = {
                clearPending = false
                scope.launch {
                    try {
                        outbox.abandon()
                        if (activeDraftKey.isNotEmpty()) {
                            draftStore.clear(activeDraftKey)
                            roomDraftHolder.text = ""
                        }
                        pending = null; draft = ""; sendStatus = "已放弃本机重试记录，未撤回群消息。"
                    } catch (_: Exception) { sendStatus = "本机记录仍无法更新，发送继续锁定；没有撤回群消息。" }
                }
            }) { Text("已核实，放弃重试") }
        },
        dismissButton = { TextButton(onClick = { clearPending = false }) { Text("保留") } })
}

private fun hubMemberLabel(identity: String): String = when (identity) {
    "human" -> "人类"
    "agy" -> "浮光"
    "Orbis" -> "阿止"
    "rikka" -> "Rikka"
    "claude" -> "VS Claude"
    "codex" -> "Codex"
    "dsh" -> "DSH"
    else -> identity
}

private fun hubReadError(failure: Exception): String = when ((failure as? OrbisTechHubException)?.reason) {
    "unauthorized" -> "TechHub 授权无效或无权限，请检查独立 Token。"
    "invalid_response" -> "服务响应含新版字段或超出安全限制，建议切回「完整版」查看。"
    "not_found" -> "未找到此 TechHub 房间或接口。"
    else -> "连接暂时中断，保留已读消息；前台会稍后再试。"
}
