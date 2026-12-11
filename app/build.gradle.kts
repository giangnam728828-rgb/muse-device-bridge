plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.muse.devicebridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.muse.devicebridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 6
        versionName = "0.1.5"
    }

    // The debug APK is signed with a COMMITTED debug keystore
    // (keystore/debug.keystore, standard debug credentials) instead of the
    // ephemeral one CI generates per runner. Shizuku and Magisk/KernelSU
    // grant per (package + signature), so a fresh keystore on every build
    // made grants vanish after each update. This keystore is debug-only
    // (well-known credentials, not a release key) and keeps the signature
    // stable across builds. Its SHA-256 fingerprint is in the README.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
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
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // Tiny local HTTP server (control API + web UI).
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    // QR code generation (core only; bitmap is built manually).
    implementation("com.google.zxing:core:3.5.2")
    // Shizuku: OPTIONAL at runtime. The app builds and runs without the
    // Shizuku app installed; all Shizuku calls are guarded by pingBinder().
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
