package me.rerere.rikkahub.ui.components.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Gps01
import me.rerere.hugeicons.stroke.Location01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.data.model.OrbisLocationCardData
import me.rerere.rikkahub.data.model.formatOrbisLatLng
import me.rerere.rikkahub.data.model.panLatLngByPixels
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private data class LocationCandidate(
    val title: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
)

private val nominatimJson = Json { ignoreUnknownKeys = true }
private val nominatimClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(3_500L, TimeUnit.MILLISECONDS)
        .readTimeout(4_000L, TimeUnit.MILLISECONDS)
        .build()
}

@Composable
internal fun OrbisLocationPickerDialog(
    initialCard: OrbisLocationCardData? = null,
    onDismiss: () -> Unit,
    onConfirm: (OrbisLocationCardData) -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // Default fallback center (Beijing) until GPS fix or search updates it
    var latitude by remember { mutableDoubleStateOf(initialCard?.latitude ?: 39.9042) }
    var longitude by remember { mutableDoubleStateOf(initialCard?.longitude ?: 116.4074) }
    var zoom by remember { mutableIntStateOf(16) }
    var hasLocatedFix by remember { mutableStateOf(initialCard != null) }

    var searchQuery by remember { mutableStateOf("") }
    var placeTitle by remember { mutableStateOf(initialCard?.title.orEmpty()) }
    var placeAddress by remember { mutableStateOf(initialCard?.address.orEmpty()) }
    var userEditedTitle by remember { mutableStateOf(initialCard != null) }

    var candidates by remember { mutableStateOf<List<LocationCandidate>>(emptyList()) }
    var selectedCandidateIdx by remember { mutableIntStateOf(-1) }
    var locating by remember { mutableStateOf(false) }
    var geocoding by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var isDraggingMap by remember { mutableStateOf(false) }
    var statusHint by remember { mutableStateOf<String?>(null) }

    var mapBitmap by remember { mutableStateOf<Bitmap?>(null) }

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun triggerLocateMe() {
        scope.launch {
            locating = true
            statusHint = "正在获取当前位置..."
            val loc = acquireCurrentLocation(context)
            locating = false
            if (loc != null) {
                latitude = loc.latitude
                longitude = loc.longitude
                hasLocatedFix = true
                userEditedTitle = false
                selectedCandidateIdx = -1
                statusHint = null
            } else {
                statusHint = "暂未获取到定位信号，可拖动地图、点搜索或手动填写地点名称"
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants.values.any { it }
        if (granted) {
            triggerLocateMe()
        } else {
            statusHint = "未开启定位权限，可直接搜索地点或手动填写位置名称"
        }
    }

    // Auto-locate on open unless editing an existing location card
    LaunchedEffect(Unit) {
        if (initialCard == null) {
            if (hasLocationPermission()) {
                triggerLocateMe()
            } else {
                permissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                )
            }
        }
    }

    // Fetch live map preview tiles whenever center or zoom settles
    LaunchedEffect(latitude, longitude, zoom, isDraggingMap) {
        if (isDraggingMap) return@LaunchedEffect
        delay(220L)
        val bmp = OrbisLocationTileFetcher.fetchCenteredMapBitmap(
            latitude = latitude,
            longitude = longitude,
            zoom = zoom,
            outputWidth = 640,
            outputHeight = 360,
        )
        if (bmp != null) {
            mapBitmap = bmp
        }
    }

    // Debounced reverse geocode when center settles
    LaunchedEffect(latitude, longitude, isDraggingMap) {
        if (isDraggingMap) return@LaunchedEffect
        delay(420L)
        geocoding = true
        val results = reverseGeocodeCandidates(context, latitude, longitude)
        geocoding = false
        if (results.isNotEmpty()) {
            candidates = results
            if (!userEditedTitle) {
                placeTitle = results.first().title
                placeAddress = results.first().address
                selectedCandidateIdx = 0
            } else if (placeAddress.isBlank()) {
                placeAddress = results.first().address
            }
        } else if (!userEditedTitle && placeTitle.isBlank()) {
            placeTitle = "当前标记位置"
            placeAddress = formatOrbisLatLng(latitude, longitude)
        }
    }

    fun performSearch() {
        val q = searchQuery.trim()
        if (q.isEmpty()) return
        scope.launch {
            searching = true
            statusHint = null
            val found = forwardGeocodeSearch(context, q)
            searching = false
            if (found.isNotEmpty()) {
                candidates = found
                val first = found.first()
                latitude = first.latitude
                longitude = first.longitude
                hasLocatedFix = true
                placeTitle = first.title
                placeAddress = first.address
                userEditedTitle = true
                selectedCandidateIdx = 0
            } else {
                statusHint = "未搜到「$q」，可换更具体的地名或直接把名称填在下方发送"
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .heightIn(max = 680.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("取消")
                    }
                    Text(
                        text = "选择位置",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    Button(
                        enabled = !saving && (placeTitle.isNotBlank() || hasLocatedFix),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        onClick = {
                            scope.launch {
                                saving = true
                                val snapBmp = mapBitmap
                                    ?: OrbisLocationTileFetcher.fetchCenteredMapBitmap(
                                        latitude = latitude,
                                        longitude = longitude,
                                        zoom = zoom,
                                        outputWidth = 600,
                                        outputHeight = 300,
                                    )
                                val snapUrl = snapBmp?.let {
                                    OrbisLocationTileFetcher.saveSnapshotBitmap(
                                        context = context,
                                        bitmap = it,
                                        latitude = latitude,
                                        longitude = longitude,
                                        zoom = zoom,
                                    )
                                }
                                val finalTitle = placeTitle.trim().ifBlank {
                                    placeAddress.trim().ifBlank { "位置分享" }
                                }
                                val finalAddress = placeAddress.trim().ifBlank {
                                    formatOrbisLatLng(latitude, longitude)
                                }
                                saving = false
                                onConfirm(
                                    OrbisLocationCardData(
                                        title = finalTitle,
                                        address = finalAddress,
                                        latitude = latitude,
                                        longitude = longitude,
                                        snapshotUrl = snapUrl,
                                    )
                                )
                            }
                        },
                    ) {
                        if (saving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Text("添加位置")
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // Search bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        placeholder = { Text("搜索地点、商圈或街道名称", fontSize = 13.sp) },
                        leadingIcon = {
                            Icon(HugeIcons.Search01, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(HugeIcons.Cancel01, contentDescription = "清空", modifier = Modifier.size(16.dp))
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { performSearch() }),
                    )
                    Button(
                        onClick = { performSearch() },
                        enabled = !searching && searchQuery.isNotBlank(),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        if (searching) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Text("搜索", fontSize = 13.sp)
                        }
                    }
                }

                // Interactive map preview (draggable + zoom + locate me)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .height(210.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFFF3EFE6))
                        .pointerInput(zoom) {
                            detectDragGestures(
                                onDragStart = { isDraggingMap = true },
                                onDragEnd = { isDraggingMap = false },
                                onDragCancel = { isDraggingMap = false },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val pxScale = density.density.coerceAtLeast(1f)
                                    val (newLat, newLng) = panLatLngByPixels(
                                        latitude = latitude,
                                        longitude = longitude,
                                        zoom = zoom,
                                        dragDxPx = (dragAmount.x / pxScale).toDouble(),
                                        dragDyPx = (dragAmount.y / pxScale).toDouble(),
                                    )
                                    latitude = newLat
                                    longitude = newLng
                                    hasLocatedFix = true
                                    userEditedTitle = false
                                    selectedCandidateIdx = -1
                                },
                            )
                        },
                ) {
                    OrbisVectorMiniMap(
                        latitude = latitude,
                        longitude = longitude,
                        modifier = Modifier.fillMaxSize(),
                    )
                    mapBitmap?.takeUnless { it.isRecycled }?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "地图预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    // Center drop pin
                    OrbisMapPinMarker(
                        modifier = Modifier.align(Alignment.Center),
                        lifted = isDraggingMap,
                        pinSize = 34.dp,
                    )

                    // Coordinate pill bottom-left
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(8.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = Color.Black.copy(alpha = 0.58f),
                    ) {
                        Text(
                            text = if (isDraggingMap) "松手更新选点地址..."
                            else "拖动地图微调 · ${formatOrbisLatLng(latitude, longitude)}",
                            color = Color.White,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }

                    // Floating zoom & GPS controls on right
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            onClick = { zoom = (zoom + 1).coerceAtMost(18) },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                            shadowElevation = 2.dp,
                            modifier = Modifier.size(34.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("+", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            }
                        }
                        Surface(
                            onClick = { zoom = (zoom - 1).coerceAtLeast(12) },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                            shadowElevation = 2.dp,
                            modifier = Modifier.size(34.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("−", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            }
                        }
                        Surface(
                            onClick = {
                                if (hasLocationPermission()) {
                                    triggerLocateMe()
                                } else {
                                    permissionLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.ACCESS_FINE_LOCATION,
                                            Manifest.permission.ACCESS_COARSE_LOCATION,
                                        )
                                    )
                                }
                            },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                            shadowElevation = 2.dp,
                            modifier = Modifier.size(34.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (locating) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(
                                        imageVector = HugeIcons.Gps01,
                                        contentDescription = "定位到当前位置",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                statusHint?.let { hint ->
                    Text(
                        text = hint,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                    )
                }

                // Editable title for the card
                OutlinedTextField(
                    value = placeTitle,
                    onValueChange = {
                        placeTitle = it
                        userEditedTitle = true
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("位置名称（可编辑）", fontSize = 12.sp) },
                    placeholder = { Text("例如：三里屯太古里 / 家里", fontSize = 13.sp) },
                    supportingText = if (placeAddress.isNotBlank()) {
                        {
                            Text(
                                text = placeAddress,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 11.sp,
                            )
                        }
                    } else null,
                )

                // Candidate list
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "附近 / 搜索结果",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    if (geocoding) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp)
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 90.dp, max = 180.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (candidates.isEmpty() && !geocoding) {
                        item {
                            Text(
                                text = "暂未解析到周边地名，可直接点击「添加位置」发送当前坐标与自定义名称。",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                            )
                        }
                    }
                    itemsIndexed(candidates) { index, candidate ->
                        val selected = index == selectedCandidateIdx
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    selectedCandidateIdx = index
                                    latitude = candidate.latitude
                                    longitude = candidate.longitude
                                    hasLocatedFix = true
                                    placeTitle = candidate.title
                                    placeAddress = candidate.address
                                    userEditedTitle = true
                                },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            border = if (selected) {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                            } else null,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Location01,
                                    contentDescription = null,
                                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = candidate.title,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (candidate.address.isNotBlank() && candidate.address != candidate.title) {
                                        Text(
                                            text = candidate.address,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (selected) {
                                    Icon(
                                        imageVector = HugeIcons.CheckmarkCircle02,
                                        contentDescription = "已选中",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@SuppressLint("MissingPermission")
private suspend fun acquireCurrentLocation(context: Context): Location? {
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    if (!fine && !coarse) return null

    val orderedProviders = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
        if (fine) add(LocationManager.GPS_PROVIDER)
    }.filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }

    val cachedBest = (orderedProviders + LocationManager.PASSIVE_PROVIDER).distinct().mapNotNull { provider ->
        runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
    }.maxByOrNull { it.time }

    // If a fresh fix (< 2 min) is already cached, use it right away for snappy UX
    if (cachedBest != null && System.currentTimeMillis() - cachedBest.time in 0L..120_000L) {
        return cachedBest
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && orderedProviders.isNotEmpty()) {
        for (provider in orderedProviders) {
            val fresh = withTimeoutOrNull(4_500L) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val signal = CancellationSignal()
                    cont.invokeOnCancellation { signal.cancel() }
                    runCatching {
                        manager.getCurrentLocation(
                            provider,
                            signal,
                            ContextCompat.getMainExecutor(context),
                        ) { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
            if (fresh != null) return fresh
        }
    }
    return cachedBest
}

private suspend fun reverseGeocodeCandidates(
    context: Context,
    latitude: Double,
    longitude: Double,
): List<LocationCandidate> = withContext(Dispatchers.IO) {
    val systemAddresses = queryAndroidReverseGeocode(context, latitude, longitude)
    if (systemAddresses.isNotEmpty()) {
        return@withContext systemAddresses.mapNotNull { it.toLocationCandidate(latitude, longitude) }
            .distinctBy { "${it.title}|${it.address}" }
    }
    queryNominatimReverse(latitude, longitude)?.let { listOf(it) }.orEmpty()
}

private suspend fun forwardGeocodeSearch(
    context: Context,
    query: String,
): List<LocationCandidate> = withContext(Dispatchers.IO) {
    val systemAddresses = queryAndroidForwardGeocode(context, query)
    if (systemAddresses.isNotEmpty()) {
        return@withContext systemAddresses.mapNotNull { addr ->
            if (!addr.hasLatitude() || !addr.hasLongitude()) return@mapNotNull null
            addr.toLocationCandidate(addr.latitude, addr.longitude)
        }.distinctBy { "${it.title}|${it.address}" }
    }
    queryNominatimSearch(query)
}

private suspend fun queryAndroidReverseGeocode(
    context: Context,
    latitude: Double,
    longitude: Double,
): List<Address> {
    if (!Geocoder.isPresent()) return emptyList()
    val geocoder = Geocoder(context, Locale.getDefault())
    return withTimeoutOrNull(3_500L) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    geocoder.getFromLocation(latitude, longitude, 6, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            if (cont.isActive) cont.resume(addresses)
                        }
                        override fun onError(errorMessage: String?) {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                    })
                }.onFailure {
                    if (cont.isActive) cont.resume(emptyList())
                }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { geocoder.getFromLocation(latitude, longitude, 6).orEmpty() }.getOrDefault(emptyList())
        }
    }.orEmpty()
}

private suspend fun queryAndroidForwardGeocode(
    context: Context,
    query: String,
): List<Address> {
    if (!Geocoder.isPresent()) return emptyList()
    val geocoder = Geocoder(context, Locale.getDefault())
    return withTimeoutOrNull(4_000L) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    geocoder.getFromLocationName(query, 8, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            if (cont.isActive) cont.resume(addresses)
                        }
                        override fun onError(errorMessage: String?) {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                    })
                }.onFailure {
                    if (cont.isActive) cont.resume(emptyList())
                }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { geocoder.getFromLocationName(query, 8).orEmpty() }.getOrDefault(emptyList())
        }
    }.orEmpty()
}

private fun Address.toLocationCandidate(fallbackLat: Double, fallbackLng: Double): LocationCandidate? {
    val line = runCatching { getAddressLine(0) }.getOrNull()?.trim().orEmpty()
    val feature = featureName?.trim().orEmpty()
    val thoroughfareText = thoroughfare?.trim().orEmpty()
    val subLocalityText = subLocality?.trim().orEmpty()
    val localityText = locality?.trim().orEmpty()
    val adminText = adminArea?.trim().orEmpty()

    val title = listOfNotNull(
        feature.takeIf { it.isNotBlank() && it != thoroughfareText && it.length <= 40 },
        listOf(thoroughfareText, subThoroughfare?.trim().orEmpty()).filter { it.isNotBlank() }.joinToString(""),
        subLocalityText,
        localityText,
        line,
    ).firstOrNull { it.isNotBlank() } ?: return null

    val address = line.ifBlank {
        listOf(adminText, localityText, subLocalityText, thoroughfareText, feature)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("")
    }
    return LocationCandidate(
        title = title,
        address = address.ifBlank { title },
        latitude = if (hasLatitude()) latitude else fallbackLat,
        longitude = if (hasLongitude()) longitude else fallbackLng,
    )
}

private fun queryNominatimReverse(latitude: Double, longitude: Double): LocationCandidate? {
    val url = String.format(
        Locale.US,
        "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=%.6f&lon=%.6f&accept-language=zh-CN",
        latitude,
        longitude,
    )
    val request = Request.Builder()
        .url(url)
        .header("User-Agent", "Orbis/3.0 (Android Location Picker)")
        .build()
    return runCatching {
        nominatimClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body.string()
            val obj = nominatimJson.parseToJsonElement(body) as? JsonObject ?: return@use null
            val displayName = obj["display_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val title = name.ifBlank { displayName.substringBefore(',').trim() }
            if (title.isBlank()) return@use null
            LocationCandidate(
                title = title,
                address = displayName.ifBlank { title },
                latitude = latitude,
                longitude = longitude,
            )
        }
    }.getOrNull()
}

private fun queryNominatimSearch(query: String): List<LocationCandidate> {
    val encoded = URLEncoder.encode(query, "UTF-8")
    val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=8&accept-language=zh-CN&q=$encoded"
    val request = Request.Builder()
        .url(url)
        .header("User-Agent", "Orbis/3.0 (Android Location Picker)")
        .build()
    return runCatching {
        nominatimClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val body = resp.body.string()
            val arr = nominatimJson.parseToJsonElement(body) as? JsonArray ?: return@use emptyList()
            arr.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val lat = obj["lat"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                    ?: obj["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                val lon = obj["lon"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                    ?: obj["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                val displayName = obj["display_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val title = name.ifBlank { displayName.substringBefore(',').trim() }
                if (title.isBlank()) return@mapNotNull null
                LocationCandidate(
                    title = title,
                    address = displayName.ifBlank { title },
                    latitude = lat,
                    longitude = lon,
                )
            }
        }
    }.getOrDefault(emptyList())
}
