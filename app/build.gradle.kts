plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.slayercjc.maivideo"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.slayercjc.maivideo"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        // libVLC 原生库仅打包手机主流 ARM ABI，避免 x86 版本让 APK 体积翻倍
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    packagingOptions {
        // libVLC 自带多套 .so，保留首个即可，避免重复打包
        pickFirst("lib/**/libc++_shared.so")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("commons-net:commons-net:3.10.0")
    // 视频预览：libVLC 内核 —— 内置 FFmpeg，可直接 demux 原始 TS 并支持进度拖动 + H.265 软解
    implementation("org.videolan.android:libvlc-all:3.6.5")
}
