package me.rerere.rikkahub.data.orbis.workspace

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

internal enum class ApkPermissionRisk(val wireName: String, val labelZh: String) {
    HIGH("high", "高风险"),
    NORMAL("normal", "常规"),
    CUSTOM("custom", "自定义"),
}

internal data class ApkPermissionInfo(
    val name: String,
    val labelZh: String,
    val risk: ApkPermissionRisk,
)

internal data class ParsedBinaryManifest(
    val packageName: String,
    val versionCode: Int?,
    val versionName: String?,
    val appLabel: String?,
    val minSdkVersion: Int?,
    val targetSdkVersion: Int?,
    val permissions: List<String>,
    val activityCount: Int,
)

internal data class WorkspaceApkInspectionReport(
    val packageName: String,
    val appLabel: String,
    val versionName: String,
    val versionCode: Int?,
    val minSdkVersion: Int?,
    val targetSdkVersion: Int?,
    val sizeBytes: Long,
    val sha256: String,
    val hasClassesDex: Boolean,
    val hasV1Signature: Boolean,
    val hasV2Signature: Boolean,
    val hasV3Signature: Boolean,
    val permissions: List<ApkPermissionInfo>,
    val activityCount: Int,
    val blockers: List<String>,
) {
    val isSigned: Boolean get() = hasV1Signature || hasV2Signature || hasV3Signature
    val signatureSchemes: List<String>
        get() = buildList {
            if (hasV1Signature) add("v1")
            if (hasV2Signature) add("v2")
            if (hasV3Signature) add("v3")
        }
    val highRiskPermissionCount: Int get() = permissions.count { it.risk == ApkPermissionRisk.HIGH }
    val installEligible: Boolean get() = blockers.isEmpty()
}

internal object WorkspaceApkInspector {
    const val MAX_APK_BYTES: Long = 64L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES: Long = 2L * 1024L * 1024L
    private const val MAX_ZIP_ENTRIES: Int = 20_000

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(StandardCharsets.US_ASCII)

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val UTF8_FLAG = 1 shl 8
    private const val TYPE_STRING = 0x03

    private val RESERVED_EXACT_PACKAGES = setOf(
        "android",
        "org.orbis.agent",
        "me.rerere.rikkahub",
        "com.android.vending",
        "com.google.android.gms",
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.eg.android.AlipayGphone",
    )

    private val RESERVED_PREFIXES = listOf(
        "org.orbis.agent.",
        "me.rerere.rikkahub.",
        "com.android.",
        "com.google.android.gms.",
    )

    private val HIGH_RISK_PERMISSIONS: Map<String, String> = mapOf(
        "android.permission.CAMERA" to "相机拍照与录像",
        "android.permission.RECORD_AUDIO" to "麦克风录音",
        "android.permission.ACCESS_FINE_LOCATION" to "精确位置（GPS）",
        "android.permission.ACCESS_COARSE_LOCATION" to "大致位置",
        "android.permission.ACCESS_BACKGROUND_LOCATION" to "后台持续定位",
        "android.permission.READ_CONTACTS" to "读取通讯录",
        "android.permission.WRITE_CONTACTS" to "修改通讯录",
        "android.permission.READ_SMS" to "读取短信",
        "android.permission.SEND_SMS" to "发送短信（可能产生费用）",
        "android.permission.RECEIVE_SMS" to "监听接收短信",
        "android.permission.READ_CALL_LOG" to "读取通话记录",
        "android.permission.CALL_PHONE" to "直接拨打电话",
        "android.permission.READ_PHONE_STATE" to "读取电话与设备识别状态",
        "android.permission.READ_EXTERNAL_STORAGE" to "读取手机外部存储文件",
        "android.permission.WRITE_EXTERNAL_STORAGE" to "写入手机外部存储文件",
        "android.permission.MANAGE_EXTERNAL_STORAGE" to "管理手机全部文件",
        "android.permission.READ_MEDIA_IMAGES" to "读取相册图片",
        "android.permission.READ_MEDIA_VIDEO" to "读取相册视频",
        "android.permission.READ_MEDIA_AUDIO" to "读取本机音频文件",
        "android.permission.SYSTEM_ALERT_WINDOW" to "显示在其他应用上层（悬浮窗）",
        "android.permission.REQUEST_INSTALL_PACKAGES" to "请求安装其他应用",
        "android.permission.BIND_ACCESSIBILITY_SERVICE" to "无障碍服务控制",
        "android.permission.PACKAGE_USAGE_STATS" to "读取应用使用情况",
        "android.permission.QUERY_ALL_PACKAGES" to "读取已安装应用列表",
        "android.permission.BLUETOOTH_CONNECT" to "连接蓝牙设备",
        "android.permission.BLUETOOTH_SCAN" to "扫描附近蓝牙设备",
        "android.permission.BODY_SENSORS" to "读取身体传感器数据",
        "android.permission.ACTIVITY_RECOGNITION" to "识别运动健身状态",
        "android.permission.POST_NOTIFICATIONS" to "发送系统通知",
        "android.permission.READ_CALENDAR" to "读取系统日历",
        "android.permission.WRITE_CALENDAR" to "写入系统日历",
    )

    private val NORMAL_PERMISSIONS: Map<String, String> = mapOf(
        "android.permission.INTERNET" to "访问网络",
        "android.permission.ACCESS_NETWORK_STATE" to "查看网络连接状态",
        "android.permission.ACCESS_WIFI_STATE" to "查看 Wi-Fi 状态",
        "android.permission.VIBRATE" to "控制手机震动",
        "android.permission.WAKE_LOCK" to "防止屏幕休眠",
        "android.permission.FOREGROUND_SERVICE" to "前台服务运行",
        "android.permission.RECEIVE_BOOT_COMPLETED" to "开机自启接收",
        "android.permission.SET_ALARM" to "设置系统闹钟",
        "android.permission.FLASHLIGHT" to "使用闪光灯",
        "android.permission.NFC" to "近场通信（NFC）",
    )

    fun normalizeApkRelativePath(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty() && '\u0000' !in trimmed && '\\' !in trimmed) { "apk_path_invalid" }
        val stripped = when {
            trimmed == "/workspace" -> ""
            trimmed.startsWith("/workspace/") -> trimmed.removePrefix("/workspace/")
            trimmed.startsWith("/") -> throw IllegalArgumentException("apk_path_invalid")
            else -> trimmed
        }.trim('/')
        require(stripped.isNotEmpty()) { "apk_path_invalid" }
        val segments = stripped.split('/')
        require(segments.all { it.isNotEmpty() && it != "." && it != ".." }) { "apk_path_invalid" }
        require(segments.last().lowercase(Locale.ROOT).endsWith(".apk")) { "apk_extension_required" }
        return segments.joinToString("/")
    }

    fun isReservedPackageName(packageName: String): Boolean {
        val normalized = packageName.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return true
        if (normalized in RESERVED_EXACT_PACKAGES.map { it.lowercase(Locale.ROOT) }) return true
        return RESERVED_PREFIXES.any { normalized.startsWith(it.lowercase(Locale.ROOT)) }
    }

    fun isValidPackageName(packageName: String): Boolean =
        packageName.length in 3..128 && PACKAGE_NAME_REGEX.matches(packageName)

    fun classifyPermission(name: String): ApkPermissionInfo {
        val clean = name.trim()
        HIGH_RISK_PERMISSIONS[clean]?.let { return ApkPermissionInfo(clean, it, ApkPermissionRisk.HIGH) }
        NORMAL_PERMISSIONS[clean]?.let { return ApkPermissionInfo(clean, it, ApkPermissionRisk.NORMAL) }
        val shortName = clean.substringAfterLast('.', clean)
        return ApkPermissionInfo(clean, "其他权限（$shortName）", ApkPermissionRisk.CUSTOM)
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun inspect(file: File): WorkspaceApkInspectionReport {
        require(file.exists() && file.isFile) { "apk_not_found" }
        val sizeBytes = file.length()
        require(sizeBytes > 0L) { "apk_empty" }
        require(sizeBytes <= MAX_APK_BYTES) { "apk_too_large" }

        val sha256 = computeSha256(file)
        var manifestBytes: ByteArray? = null
        var manifestEntryCount = 0
        var hasClassesDex = false
        var hasUnsafeZipEntry = false
        val sfNames = mutableSetOf<String>()
        val certSigNames = mutableSetOf<String>()

        ZipFile(file).use { zip ->
            val entries = zip.entries()
            var count = 0
            while (entries.hasMoreElements()) {
                count++
                require(count <= MAX_ZIP_ENTRIES) { "apk_zip_too_many_entries" }
                val entry = entries.nextElement()
                val name = entry.name
                if (name.startsWith("/") || '\\' in name || name.split('/').any { it == ".." }) {
                    hasUnsafeZipEntry = true
                }
                when {
                    name == "AndroidManifest.xml" -> {
                        manifestEntryCount++
                        if (manifestEntryCount == 1) {
                            require(entry.size <= MAX_MANIFEST_BYTES) { "apk_manifest_too_large" }
                            manifestBytes = zip.getInputStream(entry).use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buf = ByteArray(8192)
                                var total = 0L
                                while (true) {
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    total += r
                                    require(total <= MAX_MANIFEST_BYTES) { "apk_manifest_too_large" }
                                    out.write(buf, 0, r)
                                }
                                out.toByteArray()
                            }
                        }
                    }
                    name == "classes.dex" -> hasClassesDex = true
                    name.startsWith("META-INF/") && !entry.isDirectory -> {
                        val leaf = name.removePrefix("META-INF/")
                        if ('/' !in leaf) {
                            val upper = leaf.uppercase(Locale.ROOT)
                            when {
                                upper.endsWith(".SF") -> sfNames += upper.removeSuffix(".SF")
                                upper.endsWith(".RSA") -> certSigNames += upper.removeSuffix(".RSA")
                                upper.endsWith(".DSA") -> certSigNames += upper.removeSuffix(".DSA")
                                upper.endsWith(".EC") -> certSigNames += upper.removeSuffix(".EC")
                            }
                        }
                    }
                }
            }
        }

        val rawManifest = manifestBytes ?: throw IllegalArgumentException("apk_manifest_missing")
        val parsed = parseBinaryManifest(rawManifest)
        val hasV1 = sfNames.any { it in certSigNames }
        val (hasV2, hasV3) = detectApkSigningBlockSchemes(file)
        val permissions = parsed.permissions.map { it.trim() }.filter { it.isNotEmpty() }.distinct().map(::classifyPermission)
        val blockers = buildList {
            if (manifestEntryCount > 1) add("apk_duplicate_manifest")
            if (hasUnsafeZipEntry) add("apk_unsafe_zip_entry")
            if (!isValidPackageName(parsed.packageName)) add("apk_invalid_package_name")
            if (isReservedPackageName(parsed.packageName)) add("apk_reserved_package_blocked")
            if (!hasClassesDex) add("apk_missing_classes_dex")
            if (!(hasV1 || hasV2 || hasV3)) add("apk_unsigned")
        }

        return WorkspaceApkInspectionReport(
            packageName = parsed.packageName,
            appLabel = parsed.appLabel?.takeIf { it.isNotBlank() && !it.startsWith("@res/") }
                ?: file.nameWithoutExtension,
            versionName = parsed.versionName?.takeIf { it.isNotBlank() } ?: "1.0",
            versionCode = parsed.versionCode,
            minSdkVersion = parsed.minSdkVersion,
            targetSdkVersion = parsed.targetSdkVersion,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            hasClassesDex = hasClassesDex,
            hasV1Signature = hasV1,
            hasV2Signature = hasV2,
            hasV3Signature = hasV3,
            permissions = permissions,
            activityCount = parsed.activityCount,
            blockers = blockers,
        )
    }

    /**
     * Parses Android compiled binary XML (`AndroidManifest.xml`).
     * Supports both UTF-8 and UTF-16LE string pools and resource-ID mapped attributes.
     */
    internal fun parseBinaryManifest(bytes: ByteArray): ParsedBinaryManifest {
        require(bytes.size >= 8) { "apk_manifest_invalid" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rootType = buf.getShort(0).toInt() and 0xFFFF
        val rootHeaderSize = buf.getShort(2).toInt() and 0xFFFF
        val rootChunkSize = buf.getInt(4)
        require(rootType == RES_XML_TYPE && rootHeaderSize >= 8 && rootHeaderSize <= bytes.size) {
            "apk_manifest_not_binary_xml"
        }
        val limit = minOf(bytes.size, if (rootChunkSize > 0) rootChunkSize else bytes.size)

        var stringPool: List<String> = emptyList()
        var resourceMap: IntArray = IntArray(0)
        var packageName = ""
        var versionCode: Int? = null
        var versionName: String? = null
        var appLabel: String? = null
        var minSdk: Int? = null
        var targetSdk: Int? = null
        val permissions = mutableListOf<String>()
        var activityCount = 0

        var pos = rootHeaderSize
        while (pos + 8 <= limit) {
            val type = buf.getShort(pos).toInt() and 0xFFFF
            val headerSize = buf.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(pos + 4)
            if (chunkSize < 8 || headerSize < 8 || headerSize > chunkSize || pos + chunkSize > limit) {
                break
            }
            when (type) {
                RES_STRING_POOL_TYPE -> {
                    stringPool = parseStringPool(bytes, buf, pos, headerSize, chunkSize)
                }
                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = (chunkSize - headerSize) / 4
                    val map = IntArray(count)
                    var off = pos + headerSize
                    for (i in 0 until count) {
                        map[i] = buf.getInt(off)
                        off += 4
                    }
                    resourceMap = map
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    val extOff = pos + headerSize
                    if (extOff + 20 <= pos + chunkSize) {
                        val nameIdx = buf.getInt(extOff + 4)
                        val attrStart = buf.getShort(extOff + 8).toInt() and 0xFFFF
                        val attrSize = buf.getShort(extOff + 10).toInt() and 0xFFFF
                        val attrCount = buf.getShort(extOff + 12).toInt() and 0xFFFF
                        val tagName = stringPool.getOrNull(nameIdx).orEmpty()

                        if (tagName == "activity" || tagName == "activity-alias") {
                            activityCount++
                        }

                        if (attrSize >= 20) {
                            for (a in 0 until attrCount) {
                                val aOff = extOff + attrStart + a * attrSize
                                if (aOff + 20 > pos + chunkSize) break
                                val attrNameIdx = buf.getInt(aOff + 4)
                                val rawValueIdx = buf.getInt(aOff + 8)
                                val valueType = buf.get(aOff + 15).toInt() and 0xFF
                                val valueData = buf.getInt(aOff + 16)

                                val attrResId = if (attrNameIdx in resourceMap.indices) resourceMap[attrNameIdx] else 0
                                val attrName = canonicalAttrName(stringPool.getOrNull(attrNameIdx), attrResId)
                                val strVal = resolveAttrString(stringPool, rawValueIdx, valueType, valueData)
                                val intVal = resolveAttrInt(valueType, valueData, strVal)

                                when (tagName) {
                                    "manifest" -> when (attrName) {
                                        "package" -> if (!strVal.isNullOrBlank()) packageName = strVal
                                        "versionCode" -> if (intVal != null) versionCode = intVal
                                        "versionName" -> if (!strVal.isNullOrBlank()) versionName = strVal
                                    }
                                    "uses-sdk" -> when (attrName) {
                                        "minSdkVersion" -> if (intVal != null) minSdk = intVal
                                        "targetSdkVersion" -> if (intVal != null) targetSdk = intVal
                                    }
                                    "application" -> if (attrName == "label" && appLabel == null) {
                                        appLabel = strVal ?: if (valueType == 0x01) "@res/0x${valueData.toUInt().toString(16)}" else null
                                    }
                                    "uses-permission", "uses-permission-sdk-23" -> if (attrName == "name" && !strVal.isNullOrBlank()) {
                                        permissions += strVal
                                    }
                                }
                            }
                        }
                    }
                }
            }
            pos += chunkSize
        }

        require(packageName.isNotBlank()) { "apk_manifest_package_missing" }
        return ParsedBinaryManifest(
            packageName = packageName,
            versionCode = versionCode,
            versionName = versionName,
            appLabel = appLabel,
            minSdkVersion = minSdk,
            targetSdkVersion = targetSdk,
            permissions = permissions,
            activityCount = activityCount,
        )
    }

    private fun canonicalAttrName(rawName: String?, resId: Int): String = when (resId) {
        0x01010001 -> "label"
        0x01010003 -> "name"
        0x0101021b -> "versionCode"
        0x0101021c -> "versionName"
        0x0101020c -> "minSdkVersion"
        0x01010270 -> "targetSdkVersion"
        else -> rawName.orEmpty()
    }

    private fun resolveAttrString(pool: List<String>, rawValueIdx: Int, valueType: Int, valueData: Int): String? {
        if (valueType == TYPE_STRING) {
            pool.getOrNull(valueData)?.let { return it }
        }
        if (rawValueIdx >= 0) {
            pool.getOrNull(rawValueIdx)?.let { return it }
        }
        return null
    }

    private fun resolveAttrInt(valueType: Int, valueData: Int, strVal: String?): Int? =
        if (valueType in 0x10..0x1f) valueData else strVal?.toIntOrNull()

    private fun parseStringPool(
        bytes: ByteArray,
        buf: ByteBuffer,
        chunkPos: Int,
        headerSize: Int,
        chunkSize: Int,
    ): List<String> {
        if (chunkSize < 28) return emptyList()
        val stringCount = buf.getInt(chunkPos + 8)
        if (stringCount <= 0 || stringCount > 100_000) return emptyList()
        val flags = buf.getInt(chunkPos + 16)
        val stringsStart = buf.getInt(chunkPos + 20)
        val isUtf8 = (flags and UTF8_FLAG) != 0
        val offsetsStart = chunkPos + headerSize
        val dataBase = chunkPos + stringsStart
        val chunkEnd = chunkPos + chunkSize
        if (offsetsStart + stringCount * 4 > chunkEnd || dataBase < chunkPos || dataBase > chunkEnd) {
            return emptyList()
        }
        val result = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            val relOffset = buf.getInt(offsetsStart + i * 4)
            val strPos = dataBase + relOffset
            if (relOffset < 0 || strPos < dataBase || strPos >= chunkEnd) {
                result += ""
                continue
            }
            result += if (isUtf8) {
                readUtf8PoolString(bytes, strPos, chunkEnd)
            } else {
                readUtf16PoolString(bytes, buf, strPos, chunkEnd)
            }
        }
        return result
    }

    private fun readUtf8PoolString(bytes: ByteArray, start: Int, limit: Int): String {
        var off = start
        if (off >= limit) return ""
        val firstCharLen = bytes[off++].toInt() and 0xFF
        if ((firstCharLen and 0x80) != 0) {
            if (off >= limit) return ""
            off++
        }
        if (off >= limit) return ""
        val b0 = bytes[off++].toInt() and 0xFF
        val byteLen = if ((b0 and 0x80) != 0) {
            if (off >= limit) return ""
            val b1 = bytes[off++].toInt() and 0xFF
            ((b0 and 0x7F) shl 8) or b1
        } else {
            b0
        }
        if (byteLen < 0 || off + byteLen > limit) return ""
        return String(bytes, off, byteLen, StandardCharsets.UTF_8)
    }

    private fun readUtf16PoolString(bytes: ByteArray, buf: ByteBuffer, start: Int, limit: Int): String {
        var off = start
        if (off + 2 > limit) return ""
        val u0 = buf.getShort(off).toInt() and 0xFFFF
        off += 2
        val charLen = if ((u0 and 0x8000) != 0) {
            if (off + 2 > limit) return ""
            val u1 = buf.getShort(off).toInt() and 0xFFFF
            off += 2
            ((u0 and 0x7FFF) shl 16) or u1
        } else {
            u0
        }
        val byteLen = charLen * 2
        if (byteLen < 0 || off + byteLen > limit) return ""
        return String(bytes, off, byteLen, StandardCharsets.UTF_16LE)
    }

    internal fun detectApkSigningBlockSchemes(file: File): Pair<Boolean, Boolean> {
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 22L) return false to false
                val tailSize = minOf(fileLen, 65_557L).toInt()
                val tailStart = fileLen - tailSize
                val tail = ByteArray(tailSize)
                raf.seek(tailStart)
                raf.readFully(tail)

                val tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
                var eocdOffset = -1
                for (i in tailSize - 22 downTo 0) {
                    if (tailBuf.getInt(i) == 0x06054b50) {
                        val commentLen = tailBuf.getShort(i + 20).toInt() and 0xFFFF
                        if (i + 22 + commentLen == tailSize) {
                            eocdOffset = i
                            break
                        }
                    }
                }
                if (eocdOffset < 0) return false to false
                val cdOffset = tailBuf.getInt(eocdOffset + 16).toLong() and 0xFFFFFFFFL
                if (cdOffset < 32L || cdOffset > fileLen) return false to false

                val footer = ByteArray(24)
                raf.seek(cdOffset - 24L)
                raf.readFully(footer)
                for (i in 0 until 16) {
                    if (footer[8 + i] != APK_SIG_BLOCK_MAGIC[i]) return false to false
                }
                val footerBuf = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN)
                val sizeBottom = footerBuf.getLong(0)
                if (sizeBottom < 24L || sizeBottom > 4L * 1024L * 1024L) return false to false
                val blockStart = cdOffset - sizeBottom - 8L
                if (blockStart < 0L) return false to false

                val block = ByteArray((sizeBottom + 8L).toInt())
                raf.seek(blockStart)
                raf.readFully(block)
                val blockBuf = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
                if (blockBuf.getLong(0) != sizeBottom) return false to false

                var hasV2 = false
                var hasV3 = false
                var pos = 8
                val pairsEnd = block.size - 24
                while (pos + 12 <= pairsEnd) {
                    val pairLen = blockBuf.getLong(pos)
                    pos += 8
                    if (pairLen < 4L || pairLen > (pairsEnd - pos)) break
                    val id = blockBuf.getInt(pos)
                    when (id) {
                        0x7109871a -> hasV2 = true
                        0xf05368c0.toInt(), 0x1b93ad61 -> hasV3 = true
                    }
                    pos += pairLen.toInt()
                }
                hasV2 to hasV3
            }
        }.getOrDefault(false to false)
    }
}
