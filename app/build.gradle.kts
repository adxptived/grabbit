plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.detekt)
}

// ---------- Подпись релиза (S1) ----------
// Ключ — только из окружения: в CI из секретов KEYSTORE_BASE64 / KEYSTORE_PASSWORD (см. README.md),
// локально — из своих переменных окружения. Значений по умолчанию нет: без ключа release-сборка
// останавливается с понятной ошибкой, а не подписывается чем попало.
val releaseStoreFile = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { file(it) }
val releaseStorePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() }
val hasReleaseKey = releaseStoreFile?.isFile == true && releaseStorePassword != null

android {
    namespace = "com.ytloader.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ytloader.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 66
        versionName = "6.1"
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
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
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
        // A-10: всё, что уже есть, записано в lint-baseline.xml; любое НОВОЕ предупреждение валит сборку.
        // Обновить baseline осознанно: ./gradlew :app:updateLintBaseline
        baseline = file("lint-baseline.xml")
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = false
        checkDependencies = false
        // Dependabot и Renovate отслеживают обновления независимо от локального кэша lint.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion")
        // неиспользуемые строки/ресурсы — ошибка, а не тихий мусор (U-28)
        error += "UnusedResources"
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
    // версии — в gradle/libs.versions.toml (A-09)
    implementation(libs.ytdl.library)
    implementation(libs.ytdl.ffmpeg)
    implementation(libs.ytdl.aria2c)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.material)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.coordinatorlayout)
    implementation(libs.coil)
    implementation(libs.androidx.core.splashscreen)
    // готовые профили компиляции библиотек (RecyclerView, Material и др.) — быстрее первый запуск и прокрутка
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.documentfile)
    // A-03: очередь загрузок — Room вместо одного JSON
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // утечки активити и фрагментов в отладочной сборке (в release не попадает)
    debugImplementation(libs.leakcanary)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // настоящий org.json вместо заглушки из android.jar
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.espresso.core)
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
                "(в CI — секреты KEYSTORE_BASE64 и KEYSTORE_PASSWORD). Подробнее — README.md"
        )
    }
}

// A-10: detekt. Существующие замечания — в detekt-baseline.xml, новые валят CI.
// Обновить baseline осознанно: ./gradlew :app:detektBaseline
detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = file("detekt-baseline.xml")
    parallel = true
}
