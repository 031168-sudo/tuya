plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Номер сборки GitHub Actions -> versionCode, чтобы новые APK ставились поверх старых
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "app.tuyacontrol.nartisreader"
    compileSdk = 35

    defaultConfig {
        // Отдельное приложение для старого телефона на даче.
        applicationId = "app.tuyacontrol.nartisreader"
        minSdk = 21 // Samsung J1: Android 5.1
        targetSdk = 35
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }

    signingConfigs {
        // Тот же debug-ключ, что у основного приложения: обновления ставятся поверх
        getByName("debug") {
            storeFile = rootProject.file("app/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        // DLMS-библиотека написана с Java 17 (switch-выражения, pattern matching),
        // поэтому исходники собираем как в основном приложении; D8 опускает байткод до API 21.
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // java.time в DLMS-библиотеке на Android 5.1 нужно десугирить
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // DLMS/COSEM для счётчика НАРТИС лежит в исходниках: com/pivotaccess/dlmscosem (MIT).
    implementation("org.slf4j:slf4j-api:2.0.9")
    implementation("org.slf4j:slf4j-nop:2.0.9")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    testImplementation("junit:junit:4.13.2")
    // Настоящий org.json для юнит-тестов (в android.jar — заглушки)
    testImplementation("org.json:json:20240303")
}
