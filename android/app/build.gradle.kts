import java.util.Base64

plugins {
    id("com.android.application")
}

apply(plugin = "org.jetbrains.kotlin.plugin.compose")

val keystoreBase64: String? = System.getenv("DSH_KEYSTORE_BASE64")?.trim()?.takeIf { it.isNotEmpty() }
val keystorePath: String? = System.getenv("DSH_KEYSTORE_FILE")?.trim()?.takeIf { it.isNotEmpty() }
val storePasswordValue: String? = System.getenv("DSH_KEYSTORE_PASSWORD")
val keyAliasValue: String? = System.getenv("DSH_KEY_ALIAS")
val keyPasswordValue: String? = System.getenv("DSH_KEY_PASSWORD")

val releaseKeystore: File? = when {
    keystoreBase64 != null -> layout.buildDirectory.file("signing/release.jks").get().asFile.also { file ->
        file.parentFile.mkdirs()
        file.writeBytes(Base64.getDecoder().decode(keystoreBase64))
    }
    keystorePath != null -> File(keystorePath).takeIf { it.isFile }
    else -> null
}

val signingReady = releaseKeystore != null
    && !storePasswordValue.isNullOrBlank()
    && !keyAliasValue.isNullOrBlank()
    && !keyPasswordValue.isNullOrBlank()

if (!signingReady && System.getenv("DSH_REQUIRE_SIGNING") == "true") {
    throw GradleException(
        "release signing is required but incomplete: set DSH_KEYSTORE_BASE64 (or DSH_KEYSTORE_FILE), " +
            "DSH_KEYSTORE_PASSWORD, DSH_KEY_ALIAS and DSH_KEY_PASSWORD",
    )
}

android {
    namespace = "app.dsh.notify"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "app.dsh.notify"
        minSdk = 26
        targetSdk = 37
        versionCode = 12
        versionName = "1.4.3"
    }

    signingConfigs {
        if (signingReady) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")

            ndk {
                abiFilters += "arm64-v8a"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += setOf(

                "/kotlin/**",
                "DebugProbesKt.bin",
                "META-INF/version-control-info.textproto",
                "META-INF/*.version",
            )
        }
    }

    dependenciesInfo {
        includeInApk = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
