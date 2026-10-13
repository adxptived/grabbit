plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ytdlVersion = "0.18.1"

android {
    namespace = "com.ytloader.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ytloader.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 14
        versionName = "3.2"
    }

    // Постоянный ключ подписи — чтобы новые версии ставились поверх старых
    signingConfigs {
        create("release") {
            storeFile = rootProject.file("keystore/ytloader.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "ytloader-sign"
            keyAlias = "ytloader"
            keyPassword = System.getenv("KEYSTORE_PASSWORD") ?: "ytloader-sign"
        }
    }

    // Отдельные APK под каждый процессор + один универсальный
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("io.github.junkfood02.youtubedl-android:library:$ytdlVersion")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$ytdlVersion")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:$ytdlVersion")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
}
