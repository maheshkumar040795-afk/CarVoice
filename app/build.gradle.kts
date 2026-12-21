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
        versionCode = 10
        versionName = "2.0"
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
    // Free, offline wake word (Vosk). The model is downloaded at build time by the workflow.
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
}
