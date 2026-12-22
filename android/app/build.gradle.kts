plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.homeavpros.avacompanion"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.homeavpros.avacompanion"
        minSdk = 26
        targetSdk = 35
        // GitHub Actions passes the run number so every build can install over the last one
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = "1.0." + ((project.findProperty("versionCode") as String?) ?: "0")
    }

    signingConfigs {
        create("release") {
            // A fixed key so new builds install over old ones. It's public in this repo,
            // which is fine for a personal sideloaded tool but not for a store app.
            storeFile = file("companion.keystore")
            storePassword = "avacompanion"
            keyAlias = "companion"
            keyPassword = "avacompanion"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
    // WebSocket client for the relay ("away from home")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // QR encoding for the "Save your Installer" contact code (pure Java, no AndroidX)
    implementation("com.google.zxing:core:3.5.3")
}
