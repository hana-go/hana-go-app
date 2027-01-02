import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 固定发布签名（2027-01-01）：壳自更新要求每次发布的 APK 签名一致，所以 debug 构建类型
// 也改由固定 keystore 签，不再用 AGP 默认 debug 签名（本机一份、CI 每次运行新建一份）。
// 凭据来源优先级：环境变量（CI 用）→ 仓库根 keystore.properties（本机用，已 gitignore）。
// 两边都没有就回退 AGP 默认 debug 签名并警告：这样的包不能覆盖安装正式包。
val signingProps = Properties()
rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use { signingProps.load(it) }

fun signingValue(envName: String, key: String): String? =
    (System.getenv(envName) ?: signingProps.getProperty(key))?.trim()?.takeIf { it.isNotEmpty() }

val releaseKeystorePath = signingValue("HANAGO_KEYSTORE_PATH", "storeFile")
val releaseStorePassword = signingValue("HANAGO_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("HANAGO_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("HANAGO_KEY_PASSWORD", "keyPassword")
val releaseStoreType = signingValue("HANAGO_KEYSTORE_TYPE", "storeType") ?: "PKCS12"
val hasReleaseSigning = releaseKeystorePath != null && file(releaseKeystorePath).isFile &&
    releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null

if (!hasReleaseSigning) {
    logger.warn("hana-go: 未配置发布签名（环境变量 HANAGO_KEYSTORE_PATH 等，或仓库根 keystore.properties），回退 AGP 默认 debug 签名")
}

android {
    namespace = "com.hanago.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hanago.app"
        minSdk = 26
        // targetSdk 28 是故意的（dsh-go 同款选择）：Android 10+ 对 targetSdk >= 29
        // 的 app 施加更严的 seccomp 策略，ptrace 会被 EPERM，PRoot 直接起不来。
        targetSdk = 28
        versionCode = 12
        // 版本号语义见 hana-go-core docs/03-decisions.md ADR-0014：<自己 x.y.z>-<代号>-<HanaAgent 适配版本>
        versionName = "0.7.3-alpha-1.5.118-beta"

        ndk {
            // 12-19 起主目标换到真机（arm64-v8a）；x86_64 的 jniLibs 还在仓库里，切回去只要改这一行 + geckoview 依赖。
            abiFilters += "arm64-v8a"
        }
    }

    // v2 两种包（同一 applicationId，装哪个就是哪个）：
    //   offline —— 内置 payload（app/src/offline/assets/runtime/rootfs.payload），首次启动直接本地解压；
    //   online  —— 不带 payload，下载确认后联网下载（见 EngineDownloader）。
    flavorDimensions += "dist"
    productFlavors {
        create("offline") { dimension = "dist" }
        create("online") { dimension = "dist" }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storeType = releaseStoreType
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    packaging {
        jniLibs {
            // proot 是一个 ELF 可执行文件，伪装成 libproot.so：Android 10+ 只允许
            // 从 nativeLibraryDir 执行，所以它必须被解压出来，不能留在 APK 里。
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // 161 依赖 androidx.media3 1.11.x，后者要求 compileSdk 36；当前 SDK 只到 35。
    // 143 仍走 exoplayer2，compileSdk 35 足够，且内核标准远超 PWA 需要。
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:143.0.20250908174027")

    // Compose 版本组合是 2026-12-19 实测过的天花板（docs/06-surfaces.md 第 8 节）：
    // ui 1.12+ / material3 1.5 要 compileSdk 37 + AGP 9.1；activity-compose 1.11+ 要 compileSdk 36。
    // 要升就得 compileSdk / AGP 一起升，别单独抬其中一件。
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    // HanaUi 的 animateDpAsState / animateColorAsState 来自 animation（原先靠传递依赖，显式声明）
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")

    // 会话数据层：REST + WebSocket（Android 没有内置 WS 客户端）。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    // 单测的 android.jar 里 org.json 是抛异常的桩，用真实现顶掉。
    testImplementation("org.json:json:20231013")
}
