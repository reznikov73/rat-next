import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// РџРѕРґРїРёСЃСЊ СЂРµР»РёР·Р° Р±РµСЂС‘С‚СЃСЏ РёР· РѕРєСЂСѓР¶РµРЅРёСЏ (RAT_KEYSTORE, RAT_STORE_PASSWORD,
// RAT_KEY_ALIAS, RAT_KEY_PASSWORD) РёР»Рё РёР· keystore.properties РІ РєРѕСЂРЅРµ android/
// (С„Р°Р№Р» РІ .gitignore). Р‘РµР· РєР»СЋС‡Р° release СЃРѕР±РёСЂР°РµС‚СЃСЏ РЅРµРїРѕРґРїРёСЃР°РЅРЅС‹Рј вЂ” СЂРµРїРѕР·РёС‚РѕСЂРёР№
// РѕСЃС‚Р°С‘С‚СЃСЏ С‡РёСЃС‚С‹Рј, Р° СЃР±РѕСЂРєР° РЅРµ РїР°РґР°РµС‚ Сѓ С‚РѕРіРѕ, Сѓ РєРѕРіРѕ РєР»СЋС‡Р° РЅРµС‚.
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

// РџСѓР±Р»РёС‡РЅС‹Р№ РєР»СЋС‡ РїСЂРѕРІРµСЂРєРё РјР°РЅРёС„РµСЃС‚Р° РѕР±РЅРѕРІР»РµРЅРёР№ (ECDSA P-256, base64 DER).
// Р¤Р°Р№Р» update-pubkey.txt Р»РµР¶РёС‚ СЂСЏРґРѕРј СЃ settings.gradle.kts Рё РєРѕРјРјРёС‚РёС‚СЃСЏ:
// Р±РµР· РЅРµРіРѕ СЃР±РѕСЂРєР° РїСЂРѕСЃС‚Рѕ РЅРµ СѓРјРµРµС‚ РїСЂРѕРІРµСЂСЏС‚СЊ РѕР±РЅРѕРІР»РµРЅРёСЏ.
val updatePubKey = rootProject.file("update-pubkey.txt")
    .let { if (it.exists()) it.readText().trim() else "" }

// РђРґСЂРµСЃ РїРѕРґРїРёСЃР°РЅРЅРѕРіРѕ РјР°РЅРёС„РµСЃС‚Р°. РњРѕР¶РЅРѕ РїРµСЂРµРѕРїСЂРµРґРµР»РёС‚СЊ РїСЂРё СЃР±РѕСЂРєРµ:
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
        versionCode = 5
        versionName = "0.1.4"

        buildConfigField("String", "UPDATE_PUBKEY", "\"$updatePubKey\"")
        buildConfigField("String", "UPDATE_MANIFEST_URL", "\"$updateManifestUrl\"")
    }

    // РЎРЅРёРјРѕРє СЌРєСЂР°РЅР° РїРµСЂРІРѕРіРѕ СЌРєСЂР°РЅР° Р·Р°РїСЂРµС‰С‘РЅ РІСЃРµРіРґР°, РєСЂРѕРјРµ debug-СЃР±РѕСЂРєРё:
    // РІ РЅРµР№ РјРѕР¶РЅРѕ СЂР°Р·СЂРµС€РёС‚СЊ -PallowScreenshots=true РґР»СЏ РѕС‚Р»Р°РґРєРё РІС‘СЂСЃС‚РєРё.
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
        // BuildConfig.VERSION_NAME / BUILD_TYPE РїРѕРєР°Р·С‹РІР°СЋС‚СЃСЏ РЅР° СЌРєСЂР°РЅРµ РїРѕРґРєР»СЋС‡РµРЅРёСЏ.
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
    // РўРѕР»СЊРєРѕ РїР»Р°С‚С„РѕСЂРјРµРЅРЅС‹Рµ API Android: AndroidX РЅРµ РёСЃРїРѕР»СЊР·СѓРµС‚СЃСЏ РЅР°РјРµСЂРµРЅРЅРѕ,
    // С‡С‚РѕР±С‹ СЃР±РѕСЂРєР° РЅРµ С‚СЏРЅСѓР»Р° Р»РёС€РЅРёРµ Р·Р°РІРёСЃРёРјРѕСЃС‚Рё (СЃРј. README).
}
