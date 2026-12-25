plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.louchart.directremote"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.louchart.directremote"
        minSdk = 26
        targetSdk = 36
                versionCode = 74
                versionName = "3.62"
    }
    signingConfigs {
        create("release") {
            // Release signing from env vars set by GitHub Actions
            // (KEYSTORE_PATH etc.). Only used when the release
            // keystore secrets exist; debug builds are unaffected.
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (ksPath != null) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (System.getenv("KEYSTORE_PATH") != null) {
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
