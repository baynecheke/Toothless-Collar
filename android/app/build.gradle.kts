import java.time.LocalDateTime
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

// Secrets and per-install settings come from android/local.properties (not committed).
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun localProp(name: String, default: String = ""): String =
    (localProps.getProperty(name) ?: default).trim()

android {
    namespace = "com.toothless.collar"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.toothless.collar"
        minSdk = 30          // Wear OS 3+
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"

        buildConfigField("String", "COLLAR_EMAIL", "\"${localProp("collar.email")}\"")
        buildConfigField("String", "COLLAR_PASSWORD", "\"${localProp("collar.password")}\"")
        buildConfigField("String", "MAP_URL", "\"${localProp("map.url")}\"")
        buildConfigField("String", "NTFY_TOPIC", "\"${localProp("ntfy.topic")}\"")
        // Shown in the map page's Debug box, so it's clear which build the watch runs.
        buildConfigField("String", "BUILD_TIME", "\"${LocalDateTime.now().withNano(0)}\"")
        buildConfigField("String", "CAT_NAME", "\"${localProp("cat.name", "Toothless")}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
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
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-auth")
    implementation("androidx.core:core-ktx:1.13.1")
}
