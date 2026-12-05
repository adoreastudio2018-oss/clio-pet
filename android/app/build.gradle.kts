plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.clio.petapp"
    // Week 1: compileSdk 34 (same as targetSdk) for build stability.
    // Moving to 36 later requires checking 16 KB page support for the native .so.
    compileSdk = 34

    defaultConfig {
        applicationId = "com.clio.petapp"
        minSdk = 26
        targetSdk = 34
        versionCode = 36
        versionName = "0.7.4"
    }

    // Release signing is left to the builder: create your own keystore and
    // configure it here before publishing an APK.

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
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
    // Framework APIs only — no AndroidX dependency (keeps the build risk low).
}
