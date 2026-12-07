plugins {
    id("com.android.application")
}

android {
    namespace = "app.dsh.notify"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.dsh.notify"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            // Side-loadable release build: signed with the debug key, no keystore secrets required.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}
