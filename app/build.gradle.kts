plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ytdlVersion = "0.18.1"

// ---------- Подпись релиза (S1) ----------
// Ключ — только из окружения: в CI из секретов KEYSTORE_BASE64 / KEYSTORE_PASSWORD (см. SIGNING.md),
// локально — из своих переменных окружения. Значений по умолчанию нет: без ключа release-сборка
// останавливается с понятной ошибкой, а не подписывается чем попало.
val releaseStoreFile = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { file(it) }
val releaseStorePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() }
val hasReleaseKey = releaseStoreFile?.isFile == true && releaseStorePassword != null

android {
    namespace = "com.ytloader.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ytloader.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 60
        versionName = "5.15"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Постоянный ключ подписи — чтобы новые версии ставились поверх старых.
    // Секрет не задан → конфигурации нет → release не собирается (проверка ниже, в taskGraph).
    signingConfigs {
        if (hasReleaseKey) create("release") {
            storeFile = releaseStoreFile
            storePassword = releaseStorePassword
            keyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "ytloader"
            keyPassword = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotEmpty() } ?: releaseStorePassword
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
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
            // отладочная сборка ставится рядом с релизной и подписывается своим debug-ключом
            // Android SDK (~/.android/debug.keystore), а не релизным
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // R8: меньше APK и быстрее запуск. Правила для движка — в proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else null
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
        // снимки экранов (Robolectric, настоящая отрисовка) — 20+ экранов в одном процессе: 512 МБ мало
        unitTests.all { it.maxHeapSize = "1536m" }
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

    // утечки активити и фрагментов в отладочной сборке (в release не попадает)
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")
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

// Release без ключа подписи не собирается: иначе получился бы неподписанный APK или APK,
// подписанный случайным ключом, который нельзя поставить поверх установленной версии.
// Тесты, lint и debug-сборки ключа не требуют. CI отдельно проверяет, что эта защита работает.
gradle.taskGraph.whenReady {
    val releasePackaging = setOf("packageRelease", "packageReleaseBundle", "signReleaseBundle", "packageReleaseUniversalApk")
    val wantsRelease = allTasks.any { it.project == project && it.name in releasePackaging }
    if (wantsRelease && !hasReleaseKey) {
        throw GradleException(
            "[NO_RELEASE_KEY] Нет ключа подписи релиза: задайте KEYSTORE_FILE (путь к .jks) и KEYSTORE_PASSWORD " +
                "(в CI — секреты KEYSTORE_BASE64 и KEYSTORE_PASSWORD). Подробнее — SIGNING.md"
        )
    }
}
