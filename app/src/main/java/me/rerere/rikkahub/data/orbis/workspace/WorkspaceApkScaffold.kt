package me.rerere.rikkahub.data.orbis.workspace

import java.util.Locale

internal enum class WorkspaceApkTemplate(val wireName: String) {
    WEBAPP("webapp"),
    NATIVE_JAVA("native_java");

    companion object {
        fun fromWire(raw: String?): WorkspaceApkTemplate? =
            entries.firstOrNull { it.wireName == raw?.trim()?.lowercase(Locale.ROOT) }
    }
}

internal data class WorkspaceApkScaffoldSpec(
    val slug: String,
    val appName: String,
    val packageName: String,
    val template: WorkspaceApkTemplate,
    val permissions: List<String>,
)

internal data class GeneratedWorkspaceApkProject(
    val projectRelDir: String,
    val expectedApkRelPath: String,
    val buildScriptRelPath: String,
    val files: Map<String, String>,
)

/**
 * Generates lightweight pure-phone Android APK projects under `/workspace/apps/<slug>/`
 * built via `aapt2 + javac + d8 + zipalign + apksigner` (no heavy Gradle daemon OOM on phone).
 */
internal object WorkspaceApkScaffold {
    private val SLUG_REGEX = Regex("^[a-z0-9][a-z0-9_-]{1,31}$")
    private val PERMISSION_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private const val MAX_PERMISSIONS = 16
    private val JAVA_RESERVED_WORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
        "class", "const", "continue", "default", "do", "double", "else", "enum",
        "extends", "final", "finally", "float", "for", "goto", "if", "implements",
        "import", "instanceof", "int", "interface", "long", "native", "new",
        "package", "private", "protected", "public", "return", "short", "static",
        "strictfp", "super", "switch", "synchronized", "this", "throw", "throws",
        "transient", "try", "void", "volatile", "while",
        "true", "false", "null", "_",
    )

    internal fun isJavaCompilablePackageName(packageName: String): Boolean =
        WorkspaceApkInspector.isValidPackageName(packageName) &&
            packageName.split('.').all { segment -> segment !in JAVA_RESERVED_WORDS }

    /**
     * Collision-free, javac-safe default package mapping for any valid [slug]:
     * - Slugs containing `-` use injective `_ -> _u`, `- -> _h` encoding under `org.orbis.miniapp.h.*`,
     *   so `habit-timer`, `habit_timer`, `a-b_c`, and `a_b-c` never collide.
     * - Slugs without `-` that start with a digit or match a Java reserved word (e.g. `class`, `new`)
     *   are placed under `org.orbis.miniapp.k.app_<slug>` so they compile cleanly and never collide with `app_<slug>`.
     */
    internal fun defaultPackageNameForSlug(slug: String): String {
        if ('-' in slug) {
            val encoded = buildString(slug.length + 8) {
                for (ch in slug) {
                    when (ch) {
                        '_' -> append("_u")
                        '-' -> append("_h")
                        else -> append(ch)
                    }
                }
            }
            val safeSegment = if (encoded.first().isDigit() || encoded in JAVA_RESERVED_WORDS) {
                "a_$encoded"
            } else {
                encoded
            }
            return "org.orbis.miniapp.h.$safeSegment"
        }
        return if (slug.first().isDigit() || slug in JAVA_RESERVED_WORDS) {
            "org.orbis.miniapp.k.app_$slug"
        } else {
            "org.orbis.miniapp.$slug"
        }
    }

    fun validateAndBuild(
        rawSlug: String,
        rawAppName: String,
        rawPackageName: String?,
        template: WorkspaceApkTemplate,
        rawPermissions: List<String>,
    ): Pair<WorkspaceApkScaffoldSpec, GeneratedWorkspaceApkProject> {
        val slug = rawSlug.trim().lowercase(Locale.ROOT)
        require(SLUG_REGEX.matches(slug)) { "apk_invalid_slug" }

        val appName = rawAppName.trim()
        require(appName.length in 1..40 && '\n' !in appName && '\r' !in appName) { "apk_invalid_app_name" }

        val packageName = rawPackageName?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultPackageNameForSlug(slug)
        require(isJavaCompilablePackageName(packageName)) { "apk_invalid_package_name" }
        require(!WorkspaceApkInspector.isReservedPackageName(packageName)) { "apk_reserved_package_blocked" }

        val permissions = rawPermissions.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(permissions.size <= MAX_PERMISSIONS) { "apk_too_many_permissions" }
        require(permissions.all { PERMISSION_REGEX.matches(it) && it.length <= 128 }) { "apk_invalid_permission" }

        val spec = WorkspaceApkScaffoldSpec(
            slug = slug,
            appName = appName,
            packageName = packageName,
            template = template,
            permissions = permissions,
        )
        return spec to generateFiles(spec)
    }

    private fun generateFiles(spec: WorkspaceApkScaffoldSpec): GeneratedWorkspaceApkProject {
        val projectDir = "apps/${spec.slug}"
        val pkgPath = spec.packageName.replace('.', '/')
        val manifestPath = "$projectDir/AndroidManifest.xml"
        val stringsPath = "$projectDir/res/values/strings.xml"
        val iconXmlPath = "$projectDir/res/mipmap-anydpi-v26/ic_launcher.xml"
        val iconFgPath = "$projectDir/res/drawable/ic_launcher_fg.xml"
        val mainJavaPath = "$projectDir/src/$pkgPath/MainActivity.java"
        val buildScriptPath = "$projectDir/build_apk.sh"
        val readmePath = "$projectDir/README.md"
        val expectedApkPath = "$projectDir/dist/${spec.slug}-signed.apk"

        val files = linkedMapOf<String, String>()
        files[manifestPath] = renderManifest(spec)
        files[stringsPath] = renderStringsXml(spec.appName)
        files[iconXmlPath] = RENDER_ADAPTIVE_ICON_XML
        files[iconFgPath] = RENDER_ICON_FOREGROUND_XML
        files[mainJavaPath] = when (spec.template) {
            WorkspaceApkTemplate.WEBAPP -> renderWebAppActivity(spec)
            WorkspaceApkTemplate.NATIVE_JAVA -> renderNativeJavaActivity(spec)
        }
        if (spec.template == WorkspaceApkTemplate.WEBAPP) {
            files["$projectDir/assets/index.html"] = renderStarterHtml(spec.appName)
        }
        files[buildScriptPath] = renderBuildScript(spec)
        files[readmePath] = renderReadme(spec, expectedApkPath)

        return GeneratedWorkspaceApkProject(
            projectRelDir = projectDir,
            expectedApkRelPath = expectedApkPath,
            buildScriptRelPath = buildScriptPath,
            files = files,
        )
    }

    private fun xmlEscape(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("\\'")
                else -> append(ch)
            }
        }
    }

    private fun htmlEscape(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun javaStringEscape(text: String): String =
        text.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun renderManifest(spec: WorkspaceApkScaffoldSpec): String {
        val permLines = if (spec.permissions.isEmpty()) {
            ""
        } else {
            spec.permissions.joinToString("\n") {
                "    <uses-permission android:name=\"$it\" />"
            } + "\n"
        }
        return """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="${spec.packageName}"
    android:versionCode="1"
    android:versionName="1.0.0">

    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34" />
$permLines
    <application
        android:label="${xmlEscape(spec.appName)}"
        android:icon="@mipmap/ic_launcher"
        android:allowBackup="false">
        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
"""
    }

    private fun renderStringsXml(appName: String): String = """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">${xmlEscape(appName)}</string>
</resources>
"""

    private fun renderWebAppActivity(spec: WorkspaceApkScaffoldSpec): String = """package ${spec.packageName};

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class MainActivity extends Activity {
    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        webView.setWebViewClient(new WebViewClient());
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
"""

    private fun renderNativeJavaActivity(spec: WorkspaceApkScaffoldSpec): String {
        val escapedTitle = javaStringEscape(spec.appName)
        return """package ${spec.packageName};

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    private int count = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#FFF8F2"));
        root.setPadding(64, 96, 64, 96);

        TextView title = new TextView(this);
        title.setText("$escapedTitle");
        title.setTextSize(24f);
        title.setTextColor(Color.parseColor("#2B2623"));
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        final TextView counter = new TextView(this);
        counter.setText("已点击 0 次");
        counter.setTextSize(16f);
        counter.setTextColor(Color.parseColor("#6D635B"));
        counter.setPadding(0, 32, 0, 40);
        counter.setGravity(Gravity.CENTER);
        root.addView(counter);

        Button btn = new Button(this);
        btn.setText("点一下试试");
        btn.setOnClickListener(v -> {
            count++;
            counter.setText("已点击 " + count + " 次");
        });
        root.addView(btn);

        setContentView(root);
    }
}
"""
    }

    private fun renderStarterHtml(appName: String): String {
        val safeTitle = htmlEscape(appName)
        return """<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
  <title>$safeTitle</title>
  <style>
    :root { color-scheme: light dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
      background: linear-gradient(160deg, #fff8f3, #f3ecff);
      color: #2b2430;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: calc(env(safe-area-inset-top) + 20px) 20px calc(env(safe-area-inset-bottom) + 20px);
    }
    .card {
      width: 100%;
      max-width: 420px;
      background: rgba(255, 255, 255, 0.88);
      border-radius: 22px;
      padding: 24px;
      box-shadow: 0 12px 32px rgba(43, 36, 48, 0.10);
      text-align: center;
    }
    h1 { margin: 0 0 10px; font-size: 22px; }
    p { margin: 0 0 20px; font-size: 14px; color: #675e70; line-height: 1.6; }
    button {
      border: none;
      border-radius: 999px;
      background: #6c5ce7;
      color: #fff;
      font-size: 15px;
      font-weight: 600;
      padding: 12px 24px;
      cursor: pointer;
    }
    button:active { transform: scale(0.97); }
    .count { margin-top: 14px; font-size: 13px; color: #544b5e; }
  </style>
</head>
<body>
  <main class="card">
    <h1>$safeTitle</h1>
    <p>这是在 Orbis 手机工作区生成的轻量独立 Android 应用骨架，可直接改写 <code>assets/index.html</code> 定制任意界面与本地功能。</p>
    <button id="tapBtn">点一下记录</button>
    <div class="count" id="countText">已点击 0 次</div>
  </main>
  <script>
    const key = 'orbis_miniapp_count';
    let count = Number(localStorage.getItem(key) || '0');
    const textEl = document.getElementById('countText');
    const render = () => { textEl.textContent = '已点击 ' + count + ' 次'; };
    render();
    document.getElementById('tapBtn').addEventListener('click', () => {
      count += 1;
      localStorage.setItem(key, String(count));
      render();
    });
  </script>
</body>
</html>
"""
    }

    private fun renderBuildScript(spec: WorkspaceApkScaffoldSpec): String {
        val includeAssets = spec.template == WorkspaceApkTemplate.WEBAPP
        val assetsFlag = if (includeAssets) "-A \"\$PROJECT_DIR/assets\"" else ""
        return """#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SLUG="${spec.slug}"
BUILD_DIR="${'$'}PROJECT_DIR/build"
DIST_DIR="${'$'}PROJECT_DIR/dist"
if [ -n "${'$'}{ORBIS_APK_KEYSTORE:-}" ]; then
  KEYSTORE="${'$'}ORBIS_APK_KEYSTORE"
elif [ -d /workspace ] && [ -w /workspace ]; then
  KEYSTORE="/workspace/.orbis-apk-keystore.p12"
else
  KEYSTORE="${'$'}PROJECT_DIR/.orbis-apk-keystore.p12"
fi
KEYSTORE_PASS="${'$'}{ORBIS_APK_KEYSTORE_PASS:-orbis-local-dev}"
KEY_ALIAS="${'$'}{ORBIS_APK_KEY_ALIAS:-orbisminiapp}"

find_tool() {
  local name="${'$'}1"
  if command -v "${'$'}name" >/dev/null 2>&1; then
    command -v "${'$'}name"
    return 0
  fi
  for base in "${'$'}{ANDROID_HOME:-}" "${'$'}{ANDROID_SDK_ROOT:-}" "${'$'}HOME/Android/Sdk" /usr/lib/android-sdk /opt/android-sdk "${'$'}HOME/android-sdk"; do
    [ -z "${'$'}base" ] && continue
    local hit
    hit=$(find "${'$'}base/build-tools" -maxdepth 2 -type f -name "${'$'}name" 2>/dev/null | sort -V | tail -n 1 || true)
    if [ -n "${'$'}hit" ] && [ -x "${'$'}hit" ]; then
      echo "${'$'}hit"
      return 0
    fi
  done
  return 1
}

find_android_jar() {
  if [ -n "${'$'}{ANDROID_JAR:-}" ] && [ -f "${'$'}ANDROID_JAR" ]; then
    echo "${'$'}ANDROID_JAR"
    return 0
  fi
  for candidate in \
    "${'$'}{ANDROID_HOME:-}/platforms"/android-*/android.jar \
    "${'$'}{ANDROID_SDK_ROOT:-}/platforms"/android-*/android.jar \
    "${'$'}HOME/Android/Sdk/platforms"/android-*/android.jar \
    /usr/lib/android-sdk/platforms/android-*/android.jar \
    /opt/android-sdk/platforms/android-*/android.jar \
    "${'$'}HOME/android-sdk/platforms"/android-*/android.jar \
    /usr/share/android-framework-res/android.jar; do
    if [ -f "${'$'}candidate" ]; then
      echo "${'$'}candidate"
      return 0
    fi
  done
  return 1
}

MISSING=()
AAPT2="$(find_tool aapt2 || true)"; [ -z "${'$'}AAPT2" ] && MISSING+=(aapt2)
JAVAC="$(command -v javac || true)"; [ -z "${'$'}JAVAC" ] && MISSING+=(javac)
D8="$(find_tool d8 || true)"; [ -z "${'$'}D8" ] && MISSING+=(d8)
ZIPALIGN="$(find_tool zipalign || true)"; [ -z "${'$'}ZIPALIGN" ] && MISSING+=(zipalign)
APKSIGNER="$(find_tool apksigner || true)"; [ -z "${'$'}APKSIGNER" ] && MISSING+=(apksigner)
KEYTOOL="$(command -v keytool || true)"; [ -z "${'$'}KEYTOOL" ] && MISSING+=(keytool)
ANDROID_JAR="$(find_android_jar || true)"; [ -z "${'$'}ANDROID_JAR" ] && MISSING+=(android.jar)
if ! command -v zip >/dev/null 2>&1 && ! command -v python3 >/dev/null 2>&1; then
  MISSING+=(zip)
fi

if [ "${'$'}{#MISSING[@]}" -gt 0 ]; then
  echo "MISSING_TOOLS=${'$'}{MISSING[*]}" >&2
  echo "提示：纯手机轻量构建无需重型 Gradle，只需安装以上轻量构建工具。" >&2
  echo "Debian/Ubuntu Rootfs 参考安装：" >&2
  echo "  apt-get update && apt-get install -y openjdk-17-jdk-headless aapt2 d8 zipalign apksigner zip" >&2
  echo "并放置任一 android.jar（如 platforms/android-34/android.jar）或设置 ANDROID_JAR 环境变量。" >&2
  exit 2
fi

rm -rf "${'$'}BUILD_DIR"
mkdir -p "${'$'}BUILD_DIR/res_compiled" "${'$'}BUILD_DIR/gen" "${'$'}BUILD_DIR/classes" "${'$'}BUILD_DIR/dex" "${'$'}DIST_DIR"

if [ ! -f "${'$'}KEYSTORE" ]; then
  "${'$'}KEYTOOL" -genkeypair -noprompt \
    -storetype PKCS12 \
    -keystore "${'$'}KEYSTORE" \
    -storepass "${'$'}KEYSTORE_PASS" \
    -alias "${'$'}KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Orbis Workspace App, O=Orbis Local, C=CN"
fi

"${'$'}AAPT2" compile --dir "${'$'}PROJECT_DIR/res" -o "${'$'}BUILD_DIR/res_compiled/resources.zip"
"${'$'}AAPT2" link \
  -I "${'$'}ANDROID_JAR" \
  --manifest "${'$'}PROJECT_DIR/AndroidManifest.xml" \
  --java "${'$'}BUILD_DIR/gen" \
  $assetsFlag \
  -o "${'$'}BUILD_DIR/base.apk" \
  "${'$'}BUILD_DIR/res_compiled/resources.zip"

JAVA_SOURCES=()
while IFS= read -r -d '' f; do JAVA_SOURCES+=("${'$'}f"); done < <(find "${'$'}PROJECT_DIR/src" "${'$'}BUILD_DIR/gen" -name "*.java" -print0)
"${'$'}JAVAC" --release 8 -classpath "${'$'}ANDROID_JAR" -d "${'$'}BUILD_DIR/classes" "${'$'}{JAVA_SOURCES[@]}"

CLASS_FILES=()
while IFS= read -r -d '' f; do CLASS_FILES+=("${'$'}f"); done < <(find "${'$'}BUILD_DIR/classes" -name "*.class" -print0)
"${'$'}D8" --min-api 26 --lib "${'$'}ANDROID_JAR" --output "${'$'}BUILD_DIR/dex" "${'$'}{CLASS_FILES[@]}"

cp "${'$'}BUILD_DIR/base.apk" "${'$'}BUILD_DIR/unaligned.apk"
if command -v zip >/dev/null 2>&1; then
  (cd "${'$'}BUILD_DIR/dex" && zip -q -u "${'$'}BUILD_DIR/unaligned.apk" classes*.dex)
else
  python3 -B -c '
import glob, os, sys, zipfile
apk_path, dex_dir = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, "a", compression=zipfile.ZIP_DEFLATED) as zf:
    for p in sorted(glob.glob(os.path.join(dex_dir, "classes*.dex"))):
        zf.write(p, os.path.basename(p))
' "${'$'}BUILD_DIR/unaligned.apk" "${'$'}BUILD_DIR/dex"
fi

"${'$'}ZIPALIGN" -f -p 4 "${'$'}BUILD_DIR/unaligned.apk" "${'$'}BUILD_DIR/aligned.apk"
"${'$'}APKSIGNER" sign \
  --ks "${'$'}KEYSTORE" \
  --ks-type PKCS12 \
  --ks-pass "pass:${'$'}KEYSTORE_PASS" \
  --ks-key-alias "${'$'}KEY_ALIAS" \
  --out "${'$'}DIST_DIR/${'$'}SLUG-signed.apk" \
  "${'$'}BUILD_DIR/aligned.apk"

echo "BUILD_OK=${'$'}DIST_DIR/${'$'}SLUG-signed.apk"
"""
    }

    private fun renderReadme(spec: WorkspaceApkScaffoldSpec, expectedApkPath: String): String = """# ${spec.appName}

- 包名：`${spec.packageName}`
- 模板：`${spec.template.wireName}`
- 声明权限：${if (spec.permissions.isEmpty()) "无（纯离线本地应用）" else spec.permissions.joinToString(", ")}

## 在手机工作区打包流程

1. 按需修改代码（`webapp` 模板改 `assets/index.html`；`native_java` 模板改 `src/.../MainActivity.java`）。
2. 在 `workspace_shell` 运行：
   ```bash
   bash /workspace/apps/${spec.slug}/build_apk.sh
   ```
3. 打包完成后，调用 `orbis_workspace_apk(action="inspect", apk_path="$expectedApkPath")` 核验签名与权限。
4. 确认无误后，调用 `orbis_workspace_apk(action="offer_install", apk_path="$expectedApkPath")` 向聊天发送「APK 人工审查安装卡」，由人类核对权限后亲手点击交由系统安装器安装。
"""

    private const val RENDER_ADAPTIVE_ICON_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@android:color/holo_purple" />
    <foreground android:drawable="@drawable/ic_launcher_fg" />
</adaptive-icon>
"""

    private const val RENDER_ICON_FOREGROUND_XML = """<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#FFFFFFFF"
        android:pathData="M54,24 L61.5,45.5 L84,54 L61.5,62.5 L54,84 L46.5,62.5 L24,54 L46.5,45.5 Z" />
</vector>
"""
}
