plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.homeavpros.avasetup"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.homeavpros.avasetup"
        minSdk = 26
        targetSdk = 35
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = "1.0." + ((project.findProperty("versionCode") as String?) ?: "0")
    }

    signingConfigs {
        create("release") {
            storeFile = file("../app/companion.keystore")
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
