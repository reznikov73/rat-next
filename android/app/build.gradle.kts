import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Подпись релиза берётся из окружения (RAT_KEYSTORE, RAT_STORE_PASSWORD,
// RAT_KEY_ALIAS, RAT_KEY_PASSWORD) или из keystore.properties в корне android/
// (файл в .gitignore). Без ключа release собирается неподписанным — репозиторий
// остаётся чистым, а сборка не падает у того, у кого ключа нет.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) FileInputStream(f).use { load(it) }
}

fun signingValue(env: String, key: String): String? =
    System.getenv(env) ?: keystoreProps.getProperty(key)

val storePathValue = signingValue("RAT_KEYSTORE", "storeFile")
val storePassValue = signingValue("RAT_STORE_PASSWORD", "storePassword")
val keyAliasValue = signingValue("RAT_KEY_ALIAS", "keyAlias")
val keyPassValue = signingValue("RAT_KEY_PASSWORD", "keyPassword")
val hasSigning = storePathValue != null && storePassValue != null &&
    keyAliasValue != null && keyPassValue != null && file(storePathValue).exists()

// Публичный ключ проверки манифеста обновлений (ECDSA P-256, base64 DER).
// Файл update-pubkey.txt лежит рядом с settings.gradle.kts и коммитится:
// без него сборка просто не умеет проверять обновления.
val updatePubKey = rootProject.file("update-pubkey.txt")
    .let { if (it.exists()) it.readText().trim() else "" }

// Адрес подписанного манифеста. Можно переопределить при сборке:
//   .\gradlew.bat assembleRelease -PupdateManifestUrl=https://...
val updateManifestUrl = providers.gradleProperty("updateManifestUrl").getOrElse(
    "https://raw.githubusercontent.com/reznikov73/rat-next/main/updates/android/latest.json",
)

android {
    namespace = "ru.ratnext.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.ratnext.mobile"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.1.3"

        buildConfigField("String", "UPDATE_PUBKEY", "\"$updatePubKey\"")
        buildConfigField("String", "UPDATE_MANIFEST_URL", "\"$updateManifestUrl\"")
    }

    // Снимок экрана первого экрана запрещён всегда, кроме debug-сборки:
    // в ней можно разрешить -PallowScreenshots=true для отладки вёрстки.
    val allowScreenshots = providers.gradleProperty("allowScreenshots")
        .map(String::toBoolean)
        .getOrElse(true)

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(storePathValue!!)
                storePassword = storePassValue
                keyAlias = keyAliasValue
                keyPassword = keyPassValue
            }
        }
    }

    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "ALLOW_SCREENSHOTS", allowScreenshots.toString())
        }
        getByName("release") {
            isMinifyEnabled = false
            buildConfigField("boolean", "ALLOW_SCREENSHOTS", "false")
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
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
