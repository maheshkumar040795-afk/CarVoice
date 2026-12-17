plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mahi.carvoice"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mahi.carvoice"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    // Fixed key, so every new build installs as an update over the old one
    signingConfigs {
        create("carvoice") {
            storeFile = file("carvoice.keystore")
            storePassword = "carvoice"
            keyAlias = "carvoice"
            keyPassword = "carvoice"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("carvoice")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("carvoice")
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Offline wake word ("Jarvis" built-in, or your own "Hey Mahi" .ppn)
    implementation("ai.picovoice:porcupine-android:3.0.3")
}
