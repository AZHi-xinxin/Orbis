import com.android.build.api.dsl.Packaging
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "me.rerere.rikkahub"
    compileSdk = 37

    defaultConfig {
        // Independent sandbox. Never replace the user's existing RikkaHub installation.
        applicationId = "org.orbis.agent"
        minSdk = 26
        targetSdk = 37
        versionCode = 333
        versionName = "3.0.10"

        // Public and ordinary local builds keep consultation closed, including old saved settings.
        buildConfigField("boolean", "ORBIS_CONSULTATION_ENABLED", "false")
        buildConfigField("boolean", "ORBIS_ENABLED", "true")
        buildConfigField("boolean", "ORBIS_EMERGENCY_RESCUE_ENABLED", "false")
        buildConfigField("boolean", "ORBIS_BODY_PREVIEW", "false")

        // Explicit synthetic-test opt-in. Keep normal builds on the existing runner.
        // The Android plugin generates this instrumentation name and overrides the
        // androidTest manifest, so declaring a second runner there is insufficient.
        testInstrumentationRunner = if (
            providers.gradleProperty("orbisIsolatedTests").orNull == "true"
        ) {
            "me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner"
        } else {
            "androidx.test.runner.AndroidJUnitRunner"
        }

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    splits {
        abi {
            // AppBundle tasks usually contain "bundle" in their name
            //noinspection WrongGradleMethod
            val isBuildingBundle = gradle.startParameter.taskNames.any { it.lowercase().contains("bundle") }
            isEnable = !isBuildingBundle
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            val localProperties = Properties()
            val localPropertiesFile = rootProject.file("local.properties")

            if (localPropertiesFile.exists()) {
                localProperties.load(FileInputStream(localPropertiesFile))

                val storeFilePath = localProperties.getProperty("storeFile")
                val storePasswordValue = localProperties.getProperty("storePassword")
                val keyAliasValue = localProperties.getProperty("keyAlias")
                val keyPasswordValue = localProperties.getProperty("keyPassword")

                if (storeFilePath != null && storePasswordValue != null &&
                    keyAliasValue != null && keyPasswordValue != null
                ) {
                    storeFile = file(storeFilePath)
                    storePassword = storePasswordValue
                    keyAlias = keyAliasValue
                    keyPassword = keyPasswordValue
                }
            }
        }
    }

    buildTypes {
        release {
            // Opt-in acceptance builds retain the public package/signature but identify themselves.
            val candidateSuffix = providers.gradleProperty("orbisReleaseCandidateSuffix").orNull.orEmpty()
            require(candidateSuffix.isEmpty() || candidateSuffix.matches(Regex("-[a-z][a-z0-9.-]{0,47}"))) {
                "Invalid Orbis release candidate suffix"
            }
            versionNameSuffix = candidateSuffix
            buildConfigField("boolean", "ORBIS_CONSULTATION_ENABLED", "false")
            // A clean source checkout can build an unsigned release without personal keys.
            // When all four local signing fields are present, use the owner's release key.
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
            optimization {
                enable = true
                keepRules {
                    files.add(project.file("onnx-jni.pro"))
                }
            }
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}$candidateSuffix\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
        }
        debug {
            // Explicit private test build only; never persisted as a user setting.
            buildConfigField("boolean", "ORBIS_CONSULTATION_ENABLED",
                (providers.gradleProperty("orbisInternalConsultation").orNull == "true").toString())
            // Dedicated opt-in preview sandbox: never overwrite either public Orbis or Orbis Dev.
            val bodyPreview = providers.gradleProperty("orbisBodyPreview").orNull == "true"
            buildConfigField("boolean", "ORBIS_BODY_PREVIEW", bodyPreview.toString())
            applicationIdSuffix = if (bodyPreview) ".bodylab" else ".dev"
            manifestPlaceholders["orbisDebugLabel"] = if (bodyPreview) "Orbis BodyLab" else "Orbis Dev"
            val candidateSuffix = providers.gradleProperty("orbisDebugCandidateSuffix")
                .orElse("-orbis-dev.100").get()
            require(candidateSuffix.matches(Regex("-orbis-dev\\.[a-z0-9.-]{1,40}"))) {
                "Invalid Orbis debug candidate suffix"
            }
            versionNameSuffix = candidateSuffix
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}$versionNameSuffix\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
        }
        // The ordinary release has no rescue entry or crash-marker startup interception.
        // Rescue is a separately downloaded opt-in, never inferred from device brand.
        create("rescue") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            val diagnosticSuffix = providers.gradleProperty("orbisRescueCandidateSuffix").orNull.orEmpty()
            require(diagnosticSuffix.isEmpty() || diagnosticSuffix.matches(Regex("-[a-z][a-z0-9.-]{0,47}"))) {
                "Invalid Orbis rescue candidate suffix"
            }
            versionNameSuffix = "-rescue$diagnosticSuffix"
            buildConfigField("boolean", "ORBIS_EMERGENCY_RESCUE_ENABLED", "true")
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}$versionNameSuffix\"")
        }
    }
    testBuildType = providers.gradleProperty("orbisTestBuildType").orElse("debug").get().also {
        require(it in setOf("debug", "rescue")) { "Unsupported instrumentation build type" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }
    sourceSets {
        getByName("androidTest").assets.srcDirs("$projectDir/schemas")
    }
    androidResources {
        generateLocaleConfig = true
    }
    packaging {
        jniLibs {
            // The app supports arm64/x86_64 only. Sherpa's legacy x86 bundle also carries
            // an ORT shared library; exclude that unsupported ABI, keeping our pinned ORT intact.
            excludes += "lib/x86/**"
            useLegacyPackaging = true
            pickFirsts += "lib/*/libtermux.so"
        }
    }
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
        compilerOptions.optIn.add("androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalAnimationApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalSharedTransitionApi")
        compilerOptions.optIn.add("androidx.compose.foundation.ExperimentalFoundationApi")
        compilerOptions.optIn.add("androidx.compose.foundation.layout.ExperimentalLayoutApi")
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
        compilerOptions.optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
        compilerOptions.optIn.add("androidx.navigation3.runtime.ExperimentalNavigation3Api")
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(
        project.layout.projectDirectory.file("compose_compiler_config.conf")
    )
}

tasks.register("buildAll") {
    dependsOn("assembleRelease", "bundleRelease")
    description = "Build both APK and AAB"
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.github.topjohnwu.libsu:service:6.0.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.2.aar"))
    implementation(files("libs/pinyin4j-2.5.1.jar"))
    implementation("de.sciss:jump3r:1.0.5") // Offline MP3 export of existing voice attachments.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.browser)
    implementation("androidx.webkit:webkit:1.15.0")
    implementation(libs.androidx.profileinstaller)
    implementation(libs.termux.terminal.view)
    implementation(libs.guava.listenablefuture)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.adaptive)
    implementation(libs.androidx.material3.adaptive.layout)

    // Navigation 3
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.material3.adaptive.navigation3)

    // The private development host has no Firebase account or telemetry dependency.

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Image metadata extractor
    // https://github.com/drewnoakes/metadata-extractor
    implementation(libs.metadata.extractor)

    // Haze (background blur)
    implementation(libs.haze)
    implementation(libs.haze.blur)
    implementation(libs.haze.glass)
    implementation(libs.haze.blur.material3)

    // koin
    implementation(platform(libs.koin.bom))
    implementation(libs.koin.android)
    implementation(libs.koin.compose)
    implementation(libs.koin.androidx.workmanager)

    // jetbrains markdown parser
    implementation(libs.jetbrains.markdown)

    // okhttp
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.retrofit)
    implementation(libs.retrofit.serialization.json)

    // ktor client
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // ucrop
    implementation(libs.ucrop)

    // pebble (template engine)
    implementation(libs.pebble)

    // java-diff-utils (unified diff)
    implementation(libs.diffutils)

    // coil
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.okhttp)
    implementation(libs.coil.svg)
    implementation(libs.coil.cache.control)

    // serialization
    implementation(libs.kotlinx.serialization.json)
    // Offline semantic recall: pinned CPU runtime, no external embedding service.
    // 1.20.0's JNI wrapper is only 4 KB aligned; keep Java and native libraries
    // together from the same official AAR, including the upstream 16 KB fix.
    // 1.23.2 can select SME2 kernels unsupported by Snapdragon 8 Elite / Android 16.
    // The Android AAR 1.24.3 contains the corrected CPU capability detection.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.24.3")

    // YAML front matter
    implementation(libs.snakeyaml)

    // zxing
    implementation(libs.zxing.core)

    // quickie (qrcode scanner)
    implementation(libs.quickie.bundled)
    implementation(libs.barcode.scanning)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    baselineProfile(project(":app:baselineprofile"))
    ksp(libs.androidx.room.compiler)

    // Paging3
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // Apache Commons Text
    implementation(libs.commons.text)

    // Toast (Sonner)
    implementation(libs.sonner)

    // Reorderable (https://github.com/Calvin-LL/Reorderable/)
    implementation(libs.reorderable)

    // lucide icons
    implementation(libs.lucide.icons)
    implementation(libs.huge.icons)

    // image viewer
    implementation(libs.image.viewer)

    // JLatexMath
    // https://github.com/rikkahub/jlatexmath-android
    implementation(libs.jlatexmath)
    implementation(libs.jlatexmath.font.greek)
    implementation(libs.jlatexmath.font.cyrillic)

    // mcp
    implementation(libs.modelcontextprotocol.kotlin.sdk)
    // SDK 0.15 transport base exposes KLogger; match its existing runtime dependency.
    implementation("io.github.oshai:kotlin-logging:8.0.4")

    // jmDNS (mDNS/Bonjour for .local hostname)
    implementation(libs.jmdns)

    // SLF4J Android binding — routes Ktor/SLF4J logs to logcat
    implementation(libs.slf4j.api)
    implementation(libs.slf4j.android)

    // sqlite-android (requery SQLite for Android)
    implementation(libs.sqlite.android)

    // modules
    implementation(project(":ai"))
    implementation(project(":web"))
    implementation(project(":document"))
    implementation(project(":highlight"))
    implementation(project(":search"))
    implementation(project(":speech"))
    implementation(project(":videogen"))
    implementation(project(":common"))
    implementation(project(":material3"))
    implementation(project(":workspace"))
    implementation(project(":oauth"))
    implementation(project(":lcbridge"))
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
    implementation(kotlin("reflect"))
    // Bundled on-device OCR for explicit human-health screenshot import; no cloud vision call.
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    // Leak Canary
    // debugImplementation(libs.leakcanary.android)

    // tests
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // The native LC bridge shares Android org.json; JVM tests need its real implementation.
    testImplementation("org.json:json:20240303")
    // Exercise the native read-only crash flag parser without Android preference caches.
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
