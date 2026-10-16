plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ytdlVersion = "0.18.1"

android {
    namespace = "com.ytloader.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ytloader.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 48
        versionName = "5.5.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Постоянный ключ подписи — чтобы новые версии ставились поверх старых
    signingConfigs {
        create("release") {
            // в CI ключ берётся из секрета KEYSTORE_BASE64 (см. build.yml), локально — из keystore/
            storeFile = System.getenv("KEYSTORE_FILE")?.ifEmpty { null }?.let { file(it) } ?: rootProject.file("keystore/ytloader.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD")?.ifEmpty { null } ?: "ytloader-sign"
            keyAlias = "ytloader"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")?.ifEmpty { null } ?: "ytloader-sign"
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
            // R8: меньше APK и быстрее запуск. Правила для движка — в proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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

    testOptions {
        // android.jar в JVM-тестах — заглушки; методы без реализации возвращают значения по умолчанию
        unitTests.isReturnDefaultValues = true
        // Robolectric: запуск экранов приложения в JVM (проверка старта без телефона)
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        // полный отчёт — для просмотра; критичные проверки (нет разрешения, API новее minSdk…)
        // CI выбирает из XML-отчёта и при них релиз не выпускает — см. .github/scripts/check_lint.py
        abortOnError = false
        checkReleaseBuilds = false
        xmlReport = true
        xmlOutput = file("build/reports/lint-results-release.xml")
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

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    // готовые профили компиляции библиотек (RecyclerView, Material и др.) — быстрее первый запуск и прокрутка
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.documentfile:documentfile:1.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    // настоящий org.json вместо заглушки из android.jar
    testImplementation("org.json:json:20240303")
}
