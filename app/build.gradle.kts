plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kostya.coloros16island"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kostya.coloros16island"
        minSdk = 33
        targetSdk = 35
        versionCode = 8
        versionName = "6.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("com.airbnb.android:lottie:6.6.2")
}
