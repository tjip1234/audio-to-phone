plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.audiolink"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.audiolink"
        minSdk = 29          // WifiAwareNetworkSpecifier.Builder / WifiAwareNetworkInfo
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
// No dependencies: platform APIs only.
