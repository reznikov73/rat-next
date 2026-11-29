plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.ratnext.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.ratnext.mobile"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    // Снимок экрана первого экрана запрещён. На время разработки debug-сборка
    // разрешает его; проверить запрет можно сборкой с -PallowScreenshots=false.
    val allowScreenshots = providers.gradleProperty("allowScreenshots")
        .map(String::toBoolean)
        .getOrElse(true)

    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "ALLOW_SCREENSHOTS", allowScreenshots.toString())
        }
        getByName("release") {
            isMinifyEnabled = false
            buildConfigField("boolean", "ALLOW_SCREENSHOTS", "false")
        }
    }

    buildFeatures {
        // BuildConfig.VERSION_NAME / BUILD_TYPE показываются на экране подключения.
        buildConfig = true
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
    // Только платформенные API Android: AndroidX не используется намеренно,
    // чтобы сборка не тянула лишние зависимости (см. README).
}
