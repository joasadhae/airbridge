plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseSigning = listOf(
    "AIRBRIDGE_KEYSTORE",
    "AIRBRIDGE_STORE_PASSWORD",
    "AIRBRIDGE_KEY_ALIAS",
    "AIRBRIDGE_KEY_PASSWORD"
).associateWith { providers.environmentVariable(it).orNull }

require(releaseSigning.values.none { !it.isNullOrBlank() } || releaseSigning.values.all { !it.isNullOrBlank() }) {
    "Set all four AIRBRIDGE signing variables, or leave them all unset for an unsigned release build."
}

android {
    if (releaseSigning.values.all { !it.isNullOrBlank() }) {
        signingConfigs.create("airbridgeRelease") {
            storeFile = file(releaseSigning.getValue("AIRBRIDGE_KEYSTORE")!!)
            storePassword = releaseSigning.getValue("AIRBRIDGE_STORE_PASSWORD")
            keyAlias = releaseSigning.getValue("AIRBRIDGE_KEY_ALIAS")
            keyPassword = releaseSigning.getValue("AIRBRIDGE_KEY_PASSWORD")
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("airbridgeRelease")
    }
    namespace = "app.airbridge"
    compileSdk = 36
    defaultConfig { applicationId = "app.airbridge"; minSdk = 26; targetSdk = 35; versionCode = 4; versionName = "0.2.2" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // The scanner transitively requests Fragment 1.0, which predates ActivityResult support.
    implementation("androidx.fragment:fragment:1.8.9")
    implementation(platform("androidx.compose:compose-bom:2025.03.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
}
