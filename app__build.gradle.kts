plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.ebrahim.roflash"
    compileSdk = 34
    defaultConfig { applicationId = "com.ebrahim.roflash"; minSdk = 26; targetSdk = 33; versionCode = 1; versionName = "1.0" }
    // One fixed signing key, so every new build installs over the old one and keeps your data
    signingConfigs {
        getByName("debug") {
            storeFile = file("romingo.keystore")
            storeType = "pkcs12"
            storePassword = "47d43bff829af2e3685e00e7"
            keyAlias = "romingo"
            keyPassword = "47d43bff829af2e3685e00e7"
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
