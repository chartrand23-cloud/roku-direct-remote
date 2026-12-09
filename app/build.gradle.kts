plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.rokudirect"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.rokudirect"
        minSdk = 26
        targetSdk = 34
                versionCode = 30
                versionName = "3.18"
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // v2 Play Movie: no new dependencies on purpose. The HTTP and
    // DLNA servers are pure Java/Kotlin stdlib, so nothing extra
    // needs to be downloaded from Maven Central at build time.
    // Cling / jUPnP was considered and rejected: heavy, many
    // transitive deps, unmaintained Android support.
}
