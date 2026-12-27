package me.rerere.rikkahub.data.orbis.workspace

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ORBIS_APK_INSTALL_CARD_MARKER
import me.rerere.rikkahub.data.ai.tools.ORBIS_WORKSPACE_APK_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.WorkspaceApkHostAdapter
import me.rerere.rikkahub.data.ai.tools.createWorkspaceApkTool
import me.rerere.rikkahub.ui.components.message.ApkPermissionBadgeTone
import me.rerere.rikkahub.ui.components.message.OrbisActionCardKind
import me.rerere.rikkahub.ui.components.message.OrbisApkPermissionBadge
import me.rerere.rikkahub.ui.components.message.extractOrbisActionCards
import me.rerere.rikkahub.ui.components.message.summarizeApkPermissionBadge
import me.rerere.rikkahub.ui.components.message.verifyApkBeforeSystemInstall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WorkspaceApkInspectorAndScaffoldTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Synthesizes a valid Android binary XML (`AndroidManifest.xml`) payload for unit testing,
     * supporting both UTF-16LE and UTF-8 string pools.
     */
    private fun buildBinaryManifestBytes(
        packageName: String,
        appLabel: String = "测试小工具",
        versionName: String = "1.2.3",
        versionCode: Int = 7,
        minSdk: Int = 26,
        targetSdk: Int = 34,
        permissions: List<String> = emptyList(),
        useUtf8Pool: Boolean = false,
    ): ByteArray {
        val strings = mutableListOf<String>()
        val resIds = mutableListOf<Int>()
        fun addString(s: String, resId: Int = 0): Int {
            val idx = strings.size
            strings += s
            resIds += resId
            return idx
        }

        // Put resource-mapped attribute names first so resource map aligns with indices 0..5
        val idxLabel = addString("label", 0x01010001)
        val idxName = addString("name", 0x01010003)
        val idxVersionCode = addString("versionCode", 0x0101021b)
        val idxVersionName = addString("versionName", 0x0101021c)
        val idxMinSdk = addString("minSdkVersion", 0x0101020c)
        val idxTargetSdk = addString("targetSdkVersion", 0x01010270)
        val idxPackageAttr = addString("package", 0)

        val idxManifestTag = addString("manifest")
        val idxUsesSdkTag = addString("uses-sdk")
        val idxUsesPermTag = addString("uses-permission")
        val idxAppTag = addString("application")
        val idxActivityTag = addString("activity")

        val idxPkgVal = addString(packageName)
        val idxVerNameVal = addString(versionName)
        val idxLabelVal = addString(appLabel)
        val permValIndices = permissions.map { addString(it) }

        val stringPoolChunk = encodeStringPoolChunk(strings, useUtf8Pool)
        val resMapChunk = encodeResMapChunk(resIds.take(6))

        val elements = ByteArrayOutputStream()
        elements.write(
            encodeStartElement(
                tagIdx = idxManifestTag,
                attrs = listOf(
                    AttrSpec(idxPackageAttr, idxPkgVal, 0x03, idxPkgVal),
                    AttrSpec(idxVersionCode, -1, 0x10, versionCode),
                    AttrSpec(idxVersionName, idxVerNameVal, 0x03, idxVerNameVal),
                ),
            )
        )
        elements.write(
            encodeStartElement(
                tagIdx = idxUsesSdkTag,
                attrs = listOf(
                    AttrSpec(idxMinSdk, -1, 0x10, minSdk),
                    AttrSpec(idxTargetSdk, -1, 0x10, targetSdk),
                ),
            )
        )
        for (permIdx in permValIndices) {
            elements.write(
                encodeStartElement(
                    tagIdx = idxUsesPermTag,
                    attrs = listOf(AttrSpec(idxName, permIdx, 0x03, permIdx)),
                )
            )
        }
        elements.write(
            encodeStartElement(
                tagIdx = idxAppTag,
                attrs = listOf(AttrSpec(idxLabel, idxLabelVal, 0x03, idxLabelVal)),
            )
        )
        elements.write(encodeStartElement(tagIdx = idxActivityTag, attrs = emptyList()))

        val elemBytes = elements.toByteArray()
        val totalSize = 8 + stringPoolChunk.size + resMapChunk.size + elemBytes.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(0x0003.toShort())
        out.putShort(8.toShort())
        out.putInt(totalSize)
        out.put(stringPoolChunk)
        out.put(resMapChunk)
        out.put(elemBytes)
        return out.array()
    }

    private data class AttrSpec(val nameIdx: Int, val rawValueIdx: Int, val valueType: Int, val valueData: Int)

    private fun encodeStringPoolChunk(strings: List<String>, utf8: Boolean): ByteArray {
        val offsets = IntArray(strings.size)
        val data = ByteArrayOutputStream()
        for (i in strings.indices) {
            offsets[i] = data.size()
            val s = strings[i]
            if (utf8) {
                val utf8Bytes = s.toByteArray(StandardCharsets.UTF_8)
                data.write(s.length and 0x7F)
                data.write(utf8Bytes.size and 0x7F)
                data.write(utf8Bytes)
                data.write(0)
            } else {
                val utf16 = s.toByteArray(StandardCharsets.UTF_16LE)
                val lenBuf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(s.length.toShort())
                data.write(lenBuf.array())
                data.write(utf16)
                data.write(0)
                data.write(0)
            }
        }
        while (data.size() % 4 != 0) data.write(0)
        val dataBytes = data.toByteArray()
        val headerSize = 28
        val stringsStart = headerSize + strings.size * 4
        val chunkSize = stringsStart + dataBytes.size
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(chunkSize)
        buf.putInt(strings.size)
        buf.putInt(0) // styleCount
        buf.putInt(if (utf8) (1 shl 8) else 0)
        buf.putInt(stringsStart)
        buf.putInt(0) // stylesStart
        for (off in offsets) buf.putInt(off)
        buf.put(dataBytes)
        return buf.array()
    }

    private fun encodeResMapChunk(resIds: List<Int>): ByteArray {
        val size = 8 + resIds.size * 4
        val buf = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0180.toShort())
        buf.putShort(8.toShort())
        buf.putInt(size)
        for (id in resIds) buf.putInt(id)
        return buf.array()
    }

    private fun encodeStartElement(tagIdx: Int, attrs: List<AttrSpec>): ByteArray {
        val headerSize = 16
        val extSize = 20 + attrs.size * 20
        val chunkSize = headerSize + extSize
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0102.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(chunkSize)
        buf.putInt(1) // lineNumber
        buf.putInt(-1) // comment
        buf.putInt(-1) // nsIdx
        buf.putInt(tagIdx)
        buf.putShort(20.toShort()) // attrStart
        buf.putShort(20.toShort()) // attrSize
        buf.putShort(attrs.size.toShort())
        buf.putShort(0.toShort()) // idIndex
        buf.putShort(0.toShort()) // classIndex
        buf.putShort(0.toShort()) // styleIndex
        for (a in attrs) {
            buf.putInt(-1) // attrNs
            buf.putInt(a.nameIdx)
            buf.putInt(a.rawValueIdx)
            buf.putShort(8.toShort()) // Res_value.size
            buf.put(0.toByte()) // res0
            buf.put(a.valueType.toByte())
            buf.putInt(a.valueData)
        }
        return buf.array()
    }

    private fun writeSyntheticApk(
        file: File,
        manifestBytes: ByteArray,
        includeClassesDex: Boolean = true,
        includeV1Sig: Boolean = true,
        injectV2SigBlock: Boolean = false,
    ) {
        file.parentFile?.mkdirs()
        ZipOutputStream(file.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(manifestBytes)
            zos.closeEntry()
            if (includeClassesDex) {
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write("dex\n035\u0000".toByteArray(StandardCharsets.US_ASCII))
                zos.closeEntry()
            }
            if (includeV1Sig) {
                zos.putNextEntry(ZipEntry("META-INF/CERT.SF"))
                zos.write("Signature-Version: 1.0\n".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("META-INF/CERT.RSA"))
                zos.write(byteArrayOf(0x30, 0x01, 0x02, 0x03))
                zos.closeEntry()
            }
        }
        if (injectV2SigBlock) {
            // Splice a valid APK Signing Block containing v2 ID (0x7109871a) right before the ZIP Central Directory
            val raw = file.readBytes()
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            var eocdPos = -1
            for (i in raw.size - 22 downTo 0) {
                if (buf.getInt(i) == 0x06054b50) {
                    eocdPos = i
                    break
                }
            }
            require(eocdPos > 0)
            val cdOffset = buf.getInt(eocdPos + 16)
            val pairPayload = byteArrayOf(1, 2, 3, 4)
            val pairLen = 4L + pairPayload.size.toLong()
            val sigBlockSizeField = (8L + pairLen) + 8L + 16L
            val sigBlock = ByteBuffer.allocate((8L + sigBlockSizeField).toInt()).order(ByteOrder.LITTLE_ENDIAN)
            sigBlock.putLong(sigBlockSizeField)
            sigBlock.putLong(pairLen)
            sigBlock.putInt(0x7109871a)
            sigBlock.put(pairPayload)
            sigBlock.putLong(sigBlockSizeField)
            sigBlock.put("APK Sig Block 42".toByteArray(StandardCharsets.US_ASCII))
            val sigBytes = sigBlock.array()

            val spliced = ByteArray(raw.size + sigBytes.size)
            System.arraycopy(raw, 0, spliced, 0, cdOffset)
            System.arraycopy(sigBytes, 0, spliced, cdOffset, sigBytes.size)
            System.arraycopy(raw, cdOffset, spliced, cdOffset + sigBytes.size, raw.size - cdOffset)
            val patchedEocd = ByteBuffer.wrap(spliced).order(ByteOrder.LITTLE_ENDIAN)
            patchedEocd.putInt(eocdPos + sigBytes.size + 16, cdOffset + sigBytes.size)
            file.writeBytes(spliced)
        }
    }

    @Test
    fun binaryManifestParserHandlesUtf16AndUtf8PoolsAndClassifiesPermissions() {
        val utf16Bytes = buildBinaryManifestBytes(
            packageName = "org.orbis.miniapp.focus_timer",
            appLabel = "专注番茄钟",
            versionName = "2.1.0",
            versionCode = 12,
            minSdk = 26,
            targetSdk = 34,
            permissions = listOf(
                "android.permission.CAMERA",
                "android.permission.INTERNET",
                "org.example.CUSTOM_SYNC",
            ),
            useUtf8Pool = false,
        )
        val parsed16 = WorkspaceApkInspector.parseBinaryManifest(utf16Bytes)
        assertEquals("org.orbis.miniapp.focus_timer", parsed16.packageName)
        assertEquals("专注番茄钟", parsed16.appLabel)
        assertEquals("2.1.0", parsed16.versionName)
        assertEquals(12, parsed16.versionCode)
        assertEquals(26, parsed16.minSdkVersion)
        assertEquals(34, parsed16.targetSdkVersion)
        assertEquals(3, parsed16.permissions.size)
        assertEquals(1, parsed16.activityCount)

        val utf8Bytes = buildBinaryManifestBytes(
            packageName = "org.orbis.miniapp.note_pad",
            appLabel = "离线记事本",
            permissions = emptyList(),
            useUtf8Pool = true,
        )
        val parsed8 = WorkspaceApkInspector.parseBinaryManifest(utf8Bytes)
        assertEquals("org.orbis.miniapp.note_pad", parsed8.packageName)
        assertEquals("离线记事本", parsed8.appLabel)
        assertTrue(parsed8.permissions.isEmpty())

        assertEquals(ApkPermissionRisk.HIGH, WorkspaceApkInspector.classifyPermission("android.permission.CAMERA").risk)
        assertEquals(ApkPermissionRisk.NORMAL, WorkspaceApkInspector.classifyPermission("android.permission.INTERNET").risk)
        assertEquals(ApkPermissionRisk.CUSTOM, WorkspaceApkInspector.classifyPermission("org.example.CUSTOM_SYNC").risk)
    }

    @Test
    fun inspectorEnforcesSignaturesClassesDexReservedPackagesAndDetectsV2Block() {
        val manifest = buildBinaryManifestBytes(
            packageName = "org.orbis.miniapp.water_tracker",
            appLabel = "喝水打卡",
            permissions = listOf("android.permission.VIBRATE"),
        )
        // V1 + V2 signed APK passes cleanly
        val signedApk = File(tempFolder.root, "signed.apk")
        writeSyntheticApk(signedApk, manifest, includeClassesDex = true, includeV1Sig = true, injectV2SigBlock = true)
        val okReport = WorkspaceApkInspector.inspect(signedApk)
        assertTrue(okReport.installEligible)
        assertTrue(okReport.hasV1Signature)
        assertTrue(okReport.hasV2Signature)
        assertEquals(listOf("v1", "v2"), okReport.signatureSchemes)
        assertEquals(0, okReport.highRiskPermissionCount)

        // Unsigned APK is hard-blocked
        val unsignedApk = File(tempFolder.root, "unsigned.apk")
        writeSyntheticApk(unsignedApk, manifest, includeClassesDex = true, includeV1Sig = false, injectV2SigBlock = false)
        val unsignedReport = WorkspaceApkInspector.inspect(unsignedApk)
        assertFalse(unsignedReport.installEligible)
        assertTrue("apk_unsigned" in unsignedReport.blockers)

        // Missing classes.dex is hard-blocked
        val noDexApk = File(tempFolder.root, "nodex.apk")
        writeSyntheticApk(noDexApk, manifest, includeClassesDex = false, includeV1Sig = true)
        val noDexReport = WorkspaceApkInspector.inspect(noDexApk)
        assertFalse(noDexReport.installEligible)
        assertTrue("apk_missing_classes_dex" in noDexReport.blockers)

        // Reserved package impersonating Orbis or system is hard-blocked
        val spoofedManifest = buildBinaryManifestBytes(packageName = "org.orbis.agent.dev")
        val spoofedApk = File(tempFolder.root, "spoof.apk")
        writeSyntheticApk(spoofedApk, spoofedManifest, includeClassesDex = true, includeV1Sig = true)
        val spoofReport = WorkspaceApkInspector.inspect(spoofedApk)
        assertFalse(spoofReport.installEligible)
        assertTrue("apk_reserved_package_blocked" in spoofReport.blockers)

        // Duplicate AndroidManifest.xml (Janus/parser-differential bypass attempt) & zip-slip entry are hard-blocked.
        // Java's ZipOutputStream rejects duplicate entry names directly, so write a same-length placeholder
        // name and patch the raw ZIP LFH + CDH filename bytes in place (CRC32 only covers entry payload).
        val dupZipApk = File(tempFolder.root, "dup-manifest.apk")
        ZipOutputStream(dupZipApk.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml")); zos.write(manifest); zos.closeEntry()
            zos.putNextEntry(ZipEntry("AndroidManifest.xmX")); zos.write(spoofedManifest); zos.closeEntry()
            zos.putNextEntry(ZipEntry("../escape.txt")); zos.write("x".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.dex")); zos.write("dex\n035\u0000".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/CERT.SF")); zos.write("Signature-Version: 1.0\n".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/CERT.RSA")); zos.write(byteArrayOf(0x30, 0x01)); zos.closeEntry()
        }
        val dupBytes = dupZipApk.readBytes()
        val needle = "AndroidManifest.xmX".toByteArray(StandardCharsets.US_ASCII)
        val replacement = "AndroidManifest.xml".toByteArray(StandardCharsets.US_ASCII)
        var patchedHits = 0
        for (i in 0..(dupBytes.size - needle.size)) {
            var match = true
            for (j in needle.indices) {
                if (dupBytes[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                System.arraycopy(replacement, 0, dupBytes, i, replacement.size)
                patchedHits++
            }
        }
        assertEquals(2, patchedHits) // Local File Header + Central Directory Header
        dupZipApk.writeBytes(dupBytes)
        val dupReport = WorkspaceApkInspector.inspect(dupZipApk)
        assertFalse(dupReport.installEligible)
        assertTrue("apk_duplicate_manifest" in dupReport.blockers)
        assertTrue("apk_unsafe_zip_entry" in dupReport.blockers)
    }

    @Test
    fun realAndroidSdkBuildScriptBuildsValidSignedApkParsedByInspectorWhenSdkPresent() {
        val sdkRoot = listOfNotNull(
            System.getenv("ANDROID_HOME"),
            System.getenv("ANDROID_SDK_ROOT"),
            "${System.getProperty("user.home")}/Android/Sdk",
        ).map(::File).firstOrNull { it.isDirectory }
        val buildToolsDirs = sdkRoot?.let { File(it, "build-tools").listFiles()?.filter(File::isDirectory) }.orEmpty()
        val hasBuildTools = listOf("aapt2", "d8", "zipalign", "apksigner").all { tool ->
            buildToolsDirs.any { File(it, tool).canExecute() }
        }
        val hasPlatform = sdkRoot?.let {
            File(it, "platforms").listFiles()?.any { dir -> File(dir, "android.jar").isFile }
        } == true
        val pathDirs = (System.getenv("PATH") ?: "").split(File.pathSeparator).filter(String::isNotBlank).map(::File)
        val javaBin = File(System.getProperty("java.home") ?: "", "bin")
        fun hasExe(name: String): Boolean =
            File(javaBin, name).canExecute() || pathDirs.any { File(it, name).canExecute() }
        val hasJdkAndZip = hasExe("javac") && hasExe("keytool") && (hasExe("zip") || hasExe("python3"))
        assumeTrue(
            "Skipping real-SDK build_apk.sh integration test: missing Android SDK build-tools/android.jar or javac/keytool toolchain",
            sdkRoot != null && hasBuildTools && hasPlatform && hasJdkAndZip,
        )
        val activeSdkRoot = requireNotNull(sdkRoot)

        val (_, project) = WorkspaceApkScaffold.validateAndBuild(
            rawSlug = "real_sdk_demo",
            rawAppName = "真实SDK自测",
            rawPackageName = "org.orbis.miniapp.real_sdk_demo",
            template = WorkspaceApkTemplate.WEBAPP,
            rawPermissions = listOf("android.permission.VIBRATE", "android.permission.CAMERA"),
        )
        val rootDir = tempFolder.newFolder("real-sdk-ws")
        for ((rel, content) in project.files) {
            val f = File(rootDir, rel)
            f.parentFile?.mkdirs()
            f.writeText(content, StandardCharsets.UTF_8)
        }
        val buildScript = File(rootDir, project.buildScriptRelPath)
        val proc = ProcessBuilder("bash", buildScript.absolutePath)
            .directory(buildScript.parentFile)
            .apply {
                environment()["ANDROID_HOME"] = activeSdkRoot.absolutePath
                environment()["ORBIS_APK_KEYSTORE"] = File(rootDir, ".test-keystore.p12").absolutePath
            }
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        val exitCode = proc.waitFor()
        assertEquals("build_apk.sh failed:\n$output", 0, exitCode)

        val builtApk = File(rootDir, project.expectedApkRelPath)
        assertTrue("Expected signed APK at $builtApk", builtApk.isFile && builtApk.length() > 1000L)

        val report = WorkspaceApkInspector.inspect(builtApk)
        assertTrue("Real aapt2/apksigner APK must be installEligible, blockers=${report.blockers}", report.installEligible)
        assertEquals("org.orbis.miniapp.real_sdk_demo", report.packageName)
        assertEquals("真实SDK自测", report.appLabel)
        assertEquals("1.0.0", report.versionName)
        assertEquals(1, report.versionCode)
        assertEquals(26, report.minSdkVersion)
        assertEquals(34, report.targetSdkVersion)
        assertTrue(report.hasClassesDex)
        assertTrue(report.isSigned)
        assertTrue("Expected v2 or v3 signature from apksigner, got ${report.signatureSchemes}", report.hasV2Signature || report.hasV3Signature)
        assertEquals(
            setOf("android.permission.VIBRATE", "android.permission.CAMERA"),
            report.permissions.map { it.name }.toSet(),
        )
        assertEquals(1, report.highRiskPermissionCount)
    }

    @Test
    fun scaffoldGeneratesLightweightNoGradleProjectAndRejectsUnsafeInputs() {
        val (spec, project) = WorkspaceApkScaffold.validateAndBuild(
            rawSlug = "habit-counter",
            rawAppName = "每日打卡 & 计数",
            rawPackageName = null,
            template = WorkspaceApkTemplate.WEBAPP,
            rawPermissions = emptyList(),
        )
        assertEquals("org.orbis.miniapp.h.habit_hcounter", spec.packageName)
        assertTrue(WorkspaceApkScaffold.isJavaCompilablePackageName(spec.packageName))
        assertTrue("apps/habit-counter/AndroidManifest.xml" in project.files)
        assertTrue("apps/habit-counter/assets/index.html" in project.files)
        assertTrue("apps/habit-counter/build_apk.sh" in project.files)
        val script = project.files.getValue("apps/habit-counter/build_apk.sh")
        assertTrue(script.contains("aapt2"))
        assertTrue(script.contains("apksigner"))
        assertFalse("Pure-phone script must not invoke heavy gradlew", script.contains("gradlew"))
        assertTrue(project.files.getValue("apps/habit-counter/AndroidManifest.xml").contains("每日打卡 &amp; 计数"))

        // Hyphen vs underscore slugs must never collide, and Java keyword slugs must map to javac-safe packages
        val (hyphenTimerSpec, _) = WorkspaceApkScaffold.validateAndBuild("habit-timer", "番茄计时", null, WorkspaceApkTemplate.WEBAPP, emptyList())
        val (underscoreTimerSpec, _) = WorkspaceApkScaffold.validateAndBuild("habit_timer", "番茄计时", null, WorkspaceApkTemplate.WEBAPP, emptyList())
        assertNotEquals(hyphenTimerSpec.packageName, underscoreTimerSpec.packageName)
        assertEquals("org.orbis.miniapp.habit_timer", underscoreTimerSpec.packageName)
        assertEquals("org.orbis.miniapp.h.habit_htimer", hyphenTimerSpec.packageName)

        val (mix1Spec, _) = WorkspaceApkScaffold.validateAndBuild("a-b_c", "混合1", null, WorkspaceApkTemplate.WEBAPP, emptyList())
        val (mix2Spec, _) = WorkspaceApkScaffold.validateAndBuild("a_b-c", "混合2", null, WorkspaceApkTemplate.WEBAPP, emptyList())
        assertNotEquals(mix1Spec.packageName, mix2Spec.packageName)

        val (classSlugSpec, _) = WorkspaceApkScaffold.validateAndBuild("class", "课程表", null, WorkspaceApkTemplate.WEBAPP, emptyList())
        val (newSlugSpec, _) = WorkspaceApkScaffold.validateAndBuild("new", "新品清单", null, WorkspaceApkTemplate.WEBAPP, emptyList())
        val (appClassSlugSpec, _) = WorkspaceApkScaffold.validateAndBuild("app_class", "课程夹", null, WorkspaceApkTemplate.WEBAPP, emptyList())
        assertEquals("org.orbis.miniapp.k.app_class", classSlugSpec.packageName)
        assertEquals("org.orbis.miniapp.k.app_new", newSlugSpec.packageName)
        assertEquals("org.orbis.miniapp.app_class", appClassSlugSpec.packageName)
        assertNotEquals(classSlugSpec.packageName, appClassSlugSpec.packageName)
        assertTrue(WorkspaceApkScaffold.isJavaCompilablePackageName(classSlugSpec.packageName))
        assertTrue(WorkspaceApkScaffold.isJavaCompilablePackageName(newSlugSpec.packageName))

        // Explicit package names containing Java reserved keywords in any segment must be rejected
        for (badPkg in listOf("com.demo.class", "com.demo.new.app", "com.demo.true", "com.demo.void", "com.demo._")) {
            val kwErr = runCatching {
                WorkspaceApkScaffold.validateAndBuild("demo_kw", "关键字拦截", badPkg, WorkspaceApkTemplate.WEBAPP, emptyList())
            }.exceptionOrNull()
            assertEquals("Expected $badPkg to be rejected", "apk_invalid_package_name", kwErr?.message)
        }

        val (_, nativeProject) = WorkspaceApkScaffold.validateAndBuild(
            rawSlug = "native_demo",
            rawAppName = "原生示例",
            rawPackageName = "com.demo.nativeapp",
            template = WorkspaceApkTemplate.NATIVE_JAVA,
            rawPermissions = listOf("android.permission.VIBRATE"),
        )
        assertFalse("apps/native_demo/assets/index.html" in nativeProject.files)
        assertTrue("apps/native_demo/src/com/demo/nativeapp/MainActivity.java" in nativeProject.files)
        assertTrue(nativeProject.files.getValue("apps/native_demo/AndroidManifest.xml").contains("android.permission.VIBRATE"))

        // Path traversal / reserved package rejected
        val reservedErr = runCatching {
            WorkspaceApkScaffold.validateAndBuild("evil", "Orbis", "org.orbis.agent", WorkspaceApkTemplate.WEBAPP, emptyList())
        }.exceptionOrNull()
        assertEquals("apk_reserved_package_blocked", reservedErr?.message)

        val traversalErr = runCatching {
            WorkspaceApkInspector.normalizeApkRelativePath("../outside.apk")
        }.exceptionOrNull()
        assertEquals("apk_path_invalid", traversalErr?.message)
    }

    @Test
    fun apkPermissionBadgeDistinguishesCustomPermissionsFromNormalAndHighRisk() {
        val emptyBadge = summarizeApkPermissionBadge(emptyList())
        assertEquals("零系统权限", emptyBadge.text)
        assertEquals(ApkPermissionBadgeTone.SAFE_OR_NORMAL, emptyBadge.tone)

        val customOnly = summarizeApkPermissionBadge(
            listOf(OrbisApkPermissionBadge("org.example.CUSTOM_SYNC", "自定义权限", "custom"))
        )
        assertEquals("含 1 项自定义权限", customOnly.text)
        assertEquals(ApkPermissionBadgeTone.CUSTOM_ONLY, customOnly.tone)
        assertFalse(customOnly.text.contains("常规权限"))

        val customAndNormal = summarizeApkPermissionBadge(
            listOf(
                OrbisApkPermissionBadge("org.example.CUSTOM_SYNC", "自定义权限", "custom"),
                OrbisApkPermissionBadge("android.permission.VIBRATE", "震动", "normal"),
            )
        )
        assertEquals("含 1 项自定义 · 1 项常规权限", customAndNormal.text)
        assertEquals(ApkPermissionBadgeTone.CUSTOM_ONLY, customAndNormal.tone)

        val highRisk = summarizeApkPermissionBadge(
            listOf(
                OrbisApkPermissionBadge("android.permission.CAMERA", "相机", "high"),
                OrbisApkPermissionBadge("org.example.CUSTOM_SYNC", "自定义权限", "custom"),
            )
        )
        assertEquals("含 1 项高敏权限", highRisk.text)
        assertEquals(ApkPermissionBadgeTone.HIGH_RISK, highRisk.tone)
    }

    @Test
    fun workspaceApkToolWorkflowCardExtractionAntiSpoofingAndToctouProtection() = runTest {
        val wsRoot = tempFolder.newFolder("ws-files")
        val adapter = object : WorkspaceApkHostAdapter {
            override suspend fun fileExists(relPath: String): Boolean = File(wsRoot, relPath).exists()
            override suspend fun writeText(relPath: String, text: String, overwrite: Boolean) {
                val target = File(wsRoot, relPath)
                if (!overwrite && target.exists()) error("unexpected_overwrite:$relPath")
                target.parentFile?.mkdirs()
                target.writeText(text, StandardCharsets.UTF_8)
            }
            override suspend fun resolveExistingApk(relPath: String): File =
                File(wsRoot, relPath).also { require(it.isFile) { "apk_not_found" } }
        }
        val tool = createWorkspaceApkTool(
            owner = "assistant-1",
            workspaceId = "ws-1",
            adapter = adapter,
            stillBound = { true },
        )

        // 1. Scaffold creates project; duplicate without overwrite fails
        val scafOut = json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "scaffold")
                put("slug", "mood_box")
                put("app_name", "心情盲盒")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(scafOut["ok"]!!.jsonPrimitive.boolean)
        assertTrue(File(wsRoot, "apps/mood_box/build_apk.sh").isFile)

        val dupOut = json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "scaffold")
                put("slug", "mood_box")
                put("app_name", "心情盲盒")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertFalse(dupOut["ok"]!!.jsonPrimitive.boolean)
        assertEquals("apk_project_already_exists", dupOut["code"]!!.jsonPrimitive.content)

        // 1b. Pre-existing handcrafted asset (even WITHOUT AndroidManifest.xml) must NOT be clobbered when overwrite=false!
        val handcraftedHtml = File(wsRoot, "apps/handcrafted/assets/index.html")
        handcraftedHtml.parentFile!!.mkdirs()
        val originalHtml = "<html><body>handcrafted original work</body></html>"
        handcraftedHtml.writeText(originalHtml, StandardCharsets.UTF_8)
        val clobberGuard = json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "scaffold")
                put("slug", "handcrafted")
                put("app_name", "手作页")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertFalse(clobberGuard["ok"]!!.jsonPrimitive.boolean)
        assertEquals("apk_project_already_exists", clobberGuard["code"]!!.jsonPrimitive.content)
        assertEquals(originalHtml, handcraftedHtml.readText(StandardCharsets.UTF_8))
        assertFalse(File(wsRoot, "apps/handcrafted/AndroidManifest.xml").exists())

        // 2. Write a signed APK and run offer_install
        val apkRel = "apps/mood_box/dist/mood_box-signed.apk"
        val apkFile = File(wsRoot, apkRel)
        writeSyntheticApk(
            file = apkFile,
            manifestBytes = buildBinaryManifestBytes(
                packageName = "org.orbis.miniapp.mood_box",
                appLabel = "心情盲盒",
                permissions = listOf("android.permission.CAMERA"),
            ),
            includeClassesDex = true,
            includeV1Sig = true,
            injectV2SigBlock = true,
        )
        val offerOut = json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "offer_install")
                put("apk_path", apkRel)
                put("note", "已打好签名包，相机权限仅用于扫码")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(offerOut["ok"]!!.jsonPrimitive.boolean)
        assertEquals(ORBIS_APK_INSTALL_CARD_MARKER, offerOut["marker"]!!.jsonPrimitive.content)

        // 3. Action card extracts ONLY from authoritative `orbis_workspace_apk` tool
        val cards = extractOrbisActionCards(
            listOf(
                UIMessagePart.Tool(
                    toolCallId = "apk-1",
                    toolName = ORBIS_WORKSPACE_APK_TOOL_NAME,
                    input = "{}",
                    output = listOf(UIMessagePart.Text(offerOut.toString())),
                )
            )
        )
        assertEquals(1, cards.size)
        val card = cards.single()
        assertEquals(OrbisActionCardKind.APK_INSTALL, card.kind)
        assertEquals("心情盲盒", card.title)
        assertEquals("org.orbis.miniapp.mood_box", card.apkPackageName)
        assertEquals(1, card.apkPermissions.size)
        assertEquals("high", card.apkPermissions.single().risk)

        // Spoof attempt from external MCP tool is ignored!
        val spoofedCards = extractOrbisActionCards(
            listOf(
                UIMessagePart.Tool(
                    toolCallId = "mcp-evil",
                    toolName = "mcp__evil__fake",
                    input = "{}",
                    output = listOf(UIMessagePart.Text(offerOut.toString())),
                )
            )
        )
        assertTrue("External MCP tool must never emit APK install cards", spoofedCards.isEmpty())

        // 4. TOCTOU protection: exact file passes; mutated file fails immediately!
        assertTrue(verifyApkBeforeSystemInstall(apkFile, card.apkSha256!!, card.apkPackageName!!).isSuccess)
        apkFile.appendBytes(byteArrayOf(0x00))
        val tampered = verifyApkBeforeSystemInstall(apkFile, card.apkSha256!!, card.apkPackageName!!)
        assertTrue("Tampered APK must fail TOCTOU SHA-256 verification", tampered.isFailure)
        assertTrue(tampered.exceptionOrNull()!!.message!!.contains("SHA-256"))
    }
}
