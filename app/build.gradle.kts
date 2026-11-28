plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GeckoView version: set in gradle.properties-free form here so CI logs show it.
val geckoVersion = (findProperty("geckoVersion") as String?) ?: "+"

android {
    namespace = "app.vplusstudio.browser"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.vplusstudio.browser"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
        versionName = "0.1." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // Sideload signing key: created once by CI and kept in the Actions cache (never committed).
    val ks = System.getenv("KEYSTORE_PATH")
    signingConfigs {
        if (ks != null) create("sideload") {
            storeFile = file(ks)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "vplus"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (ks != null) signingConfigs.getByName("sideload") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    implementation("org.mozilla.geckoview:geckoview:$geckoVersion")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
