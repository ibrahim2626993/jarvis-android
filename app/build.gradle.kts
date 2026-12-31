plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    packagingOptions {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    namespace = "com.jarvis.assistant"
    compileSdk = 34

    defaultConfig {
        ndk {
            abiFilters += "arm64-v8a"
        }

        applicationId = "com.jarvis.assistant"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "4.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
