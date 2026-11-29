plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val resolvedVersionCode = (project.findProperty("versionCode") as? String)?.toIntOrNull() ?: 2
val resolvedVersionName = (project.findProperty("versionName") as? String)?.takeIf { it.isNotBlank() } ?: "1.1.0"

android {
    namespace = "com.caststream.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.caststream.tv"
        minSdk = 21
        targetSdk = 35
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        getByName("debug") {
            val keystoreFile = rootProject.file("debug.keystore")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }

        create("release") {
            val envKeystorePath = System.getenv("KEYSTORE_PATH")
            val envStorePassword = System.getenv("KEYSTORE_PASSWORD")
            val envKeyAlias = System.getenv("KEY_ALIAS")
            val envKeyPassword = System.getenv("KEY_PASSWORD")

            if (!envKeystorePath.isNullOrBlank() && file(envKeystorePath).exists()) {
                storeFile = file(envKeystorePath)
                storePassword = envStorePassword ?: ""
                keyAlias = envKeyAlias ?: ""
                keyPassword = envKeyPassword ?: envStorePassword ?: ""
            } else {
                val fallbackDebug = rootProject.file("debug.keystore")
                if (fallbackDebug.exists()) {
                    storeFile = fallbackDebug
                    storePassword = "android"
                    keyAlias = "androiddebugkey"
                    keyPassword = "android"
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val envKeystorePath = System.getenv("KEYSTORE_PATH")
            signingConfig = if (!envKeystorePath.isNullOrBlank() && file(envKeystorePath).exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            signingConfig = signingConfigs.getByName("debug")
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
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.webkit:webkit:1.12.1")
}
