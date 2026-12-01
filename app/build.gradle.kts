// HeyTV app module. M1 = CinemaHQ accessibility driver + command router + MCP/HTTP control server.
// M2 will add the sherpa-onnx wake word + Silero VAD stack copied from GymCoach.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.shirazi.heytv"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "dev.shirazi.heytv"
        // Target box is "a slightly older phone": Android 10+ covers it.
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.nanohttpd)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}
