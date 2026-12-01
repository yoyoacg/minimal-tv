// 应用模块构建配置（v3.1 成都电信单播直连 + 600ms 低延迟秒切 + 内置 DLNA 投屏）
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.minimal.tvlauncher"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.minimal.tvlauncher"
        minSdk = 21
        targetSdk = 30
        versionCode = 13
        versionName = "3.10"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // 引入 Google Media3 ExoPlayer（支持 HLS 与成都电信 RTSP 单播流）
    val media3Version = "1.4.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-datasource:$media3Version")
}
