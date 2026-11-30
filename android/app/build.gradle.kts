plugins {
    id("com.android.application") version "8.2.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.22" apply false
}

android {
    namespace = "com.opencchat.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.opencchat.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
    implementation("androidx.activity:activity-ktx:1.7.2")
    implementation("androidx.compose.ui:ui:1.6.0")
    implementation("androidx.compose.material3:material3:1.2.0")
    // Okhttp WebSocket
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // JavaScript serialization (built-in equivalent)
    implementation("com.squareup.jshell:jshell:15.0.2") // actually need JavaScript engine
    // For JSON without external library
    implementation("com.google.code.gson:gson:2.10.1")
}