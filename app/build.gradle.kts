plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ciVersionCode = (project.findProperty("appVersionCode") ?: project.findProperty("versionCode"))
    ?.toString()
    ?.toIntOrNull()
    ?: 1
val ciVersionName = (project.findProperty("appVersionName") ?: project.findProperty("versionName"))
    ?.toString()
    ?.trim()
    ?.removePrefix("v")
    ?.removePrefix("V")
    ?.takeIf { it.isNotBlank() }
    ?: "1.0.0"

val keystoreFilePath = System.getenv("KEYSTORE_FILE")?.trim().orEmpty()
val envStorePassword = System.getenv("STORE_PASSWORD")?.trim().orEmpty()
val envKeyAlias = System.getenv("KEY_ALIAS")?.trim().orEmpty()
val envKeyPassword = System.getenv("KEY_PASSWORD")?.trim().orEmpty()
val hasReleaseSigning = keystoreFilePath.isNotEmpty() &&
    envStorePassword.isNotEmpty() &&
    envKeyAlias.isNotEmpty() &&
    envKeyPassword.isNotEmpty()

android {
    namespace = "com.tkpverse.cast"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tkpverse.cast"
        minSdk = 29
        targetSdk = 35
        versionCode = ciVersionCode
        versionName = ciVersionName
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystoreFilePath)
                storePassword = envStorePassword
                keyAlias = envKeyAlias
                keyPassword = envKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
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
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.livekit:livekit-android:2.32.0")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
}
