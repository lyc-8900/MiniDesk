plugins {
    id("com.android.application")
}

android {
    namespace = "com.minidesk.remote"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.minidesk.remote"
        minSdk = 24
        targetSdk = 35
        versionCode = 7
        versionName = "1.6.0"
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
}



