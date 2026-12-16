plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The signing key is never stored in this repo. GitHub Actions reads it from secrets;
// without it the build falls back to your own local debug key.
val keyFile = System.getenv("F1_KEYSTORE")?.takeIf { it.isNotBlank() && file(it).exists() }

android {
    namespace = "com.aswin.f1controller"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.aswin.f1controller"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    signingConfigs {
        if (keyFile != null) create("own") {
            storeFile = file(keyFile)
            storePassword = System.getenv("F1_KEY_PASSWORD")
            keyAlias = "f1controller"
            keyPassword = System.getenv("F1_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (keyFile != null) "own" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
