import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Personal settings live in local.properties (never committed):
//   ghost.server=100.x.y.z:8080   your PC relay's Tailscale address and port
//   ghost.lan=192.168.x.y:8091    optional: the PC's home-network address, used when there's no internet
//   ghost.lan.token=...           the token in the PC's ~/.config/ghostshell/lan-token
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val ghostServer = (localProps.getProperty("ghost.server") ?: "").trim()
val ghostKeystore = rootProject.file("keystore/ghostshell.keystore")

android {
    androidResources { noCompress += "task" }
    namespace = "dev.ghost.launcher"
    compileSdk = 34
    defaultConfig {
        applicationId = "dev.ghost.launcher"
        minSdk = 28
        targetSdk = 34
        versionCode = 2
        versionName = "2.0"
        buildConfigField("String", "GHOST_SERVER", "\"$ghostServer\"")
        buildConfigField("String", "GHOST_LAN", "\"${(localProps.getProperty("ghost.lan") ?: "").trim()}\"")
        buildConfigField("String", "GHOST_LAN_TOKEN", "\"${(localProps.getProperty("ghost.lan.token") ?: "").trim()}\"")
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared")
            }
        }
    }
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildFeatures { buildConfig = true }
    // Optional fixed signing key: if keystore/ghostshell.keystore exists, every build is signed with
    // it, so updates install over the old version and keep its data. Back it up. Without it, the
    // standard debug key is used.
    signingConfigs {
        if (ghostKeystore.exists()) create("ghost") {
            storeFile = ghostKeystore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        debug { signingConfigs.findByName("ghost")?.let { signingConfig = it } }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("ghost") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    // Hand gestures at the front camera (open palm / closed fist), on-device.
    implementation("com.google.mediapipe:tasks-vision:1.5.0")
}
