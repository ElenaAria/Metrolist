plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Wear OS remote for the phone app. The Wearable Data Layer only connects apps with the same application ID
// and signing certificate, so IDs, suffixes and keystores must match :androidApp.
android {
    namespace = "com.asteri.wear"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.asteri.music"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    val keystorePath = System.getenv("KEYSTORE_PATH") ?: ""
    val storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
    val keyAliasName = System.getenv("KEY_ALIAS") ?: ""
    val keyPasswordVal = System.getenv("KEY_PASSWORD") ?: ""
    val hasReleaseSigning = listOf(keystorePath, storePassword, keyAliasName, keyPasswordVal).all(String::isNotBlank)

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = File(keystorePath)
                this.storePassword = storePassword
                keyAlias = keyAliasName
                keyPassword = keyPasswordVal
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = if (hasReleaseSigning) signingConfigs["release"] else null
        }
        // Pairs with the phone's debug build (same ID suffix and debug key), but runs optimized: a debuggable,
        // unshrunk Compose app stutters on watch hardware.
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":wearProtocol"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.activity)
    implementation(libs.wear.compose.material3)
    implementation(libs.wear.compose.navigation)
    implementation(libs.wear.ongoing)
    implementation(libs.wear.ambient)
    implementation(libs.play.services.wearable)
    implementation(libs.kotlinx.coroutines.play.services)
}
