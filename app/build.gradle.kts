plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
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
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            // 12-19 起主目标换到真机（arm64-v8a）；x86_64 的 jniLibs 还在仓库里，切回去只要改这一行 + geckoview 依赖。
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }

    packaging {
        jniLibs {
            // proot 是一个 ELF 可执行文件，伪装成 libproot.so：Android 10+ 只允许
            // 从 nativeLibraryDir 执行，所以它必须被解压出来，不能留在 APK 里。
            useLegacyPackaging = true
        }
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
}
