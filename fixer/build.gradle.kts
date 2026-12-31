
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// 「车机热点修复」独立小工具：把 OpenHC 里那套 hostapd 启动链修复（su / 本机网络 ADB + hotspot_fix.sh）
// 单独做成一个装上就能点的 APK，车机没装 OpenHC 也能修热点。不参与 OpenHC 的版本号和发布流程。
android {
    namespace = "io.github.gcbond.openhc.hotspotfix"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.gcbond.openhc.hotspotfix"
        // 修复只针对安卓 8/9 的旧车机；targetSdk 保持 26，和车机同期系统一致，免得踩到新系统的后台限制。
        minSdk = 23
        targetSdk = 26
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            // 小工具不做混淆：车主导日志回来时能直接对代码。
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        // 这个工具不上应用商店，targetSdk 刻意停在与车机同期的 26，lint 的「目标版本过期」不是问题。
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // 只用协议里的本机 ADB 客户端（核手里握、发命令），不带 OpenHC 的其它东西。
    implementation(project(":core:common"))
}
