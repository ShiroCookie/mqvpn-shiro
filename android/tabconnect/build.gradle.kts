plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Same version as the phone app: read from its one shiroVersion line (as the
// release workflow does), so there is no second line to raise.
val shiroVersion = providers.fileContents(rootProject.layout.projectDirectory.file("app/build.gradle.kts"))
    .asText.get()
    .let { Regex("""(?m)^val shiroVersion = "(\d+\.\d+\.\d+)"""").find(it) }
    ?.groupValues?.get(1) ?: error("shiroVersion x.y.z not found in app/build.gradle.kts")

android {
    namespace = "org.mqvpn.tabconnect"
    // compileSdk, NDK, minSdk, targetSdk: keep in sync with :app
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    ndkVersion = "30.0.16248370"

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    defaultConfig {
        applicationId = "org.mqvpn.tabconnect"
        minSdk = 26
        targetSdk = 36
        val (major, minor, patch) = shiroVersion.split('.').map { it.toInt() }
        versionCode = major * 10_000 + minor * 100 + patch
        versionName = shiroVersion
        // cheap tablets still run 32-bit Android; the WireGuard library has both
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release { // what private-release.yml ships and signs
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    // WireGuard's own Android library (wireguard-go)
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    // QR scanner without Google Play services; core pinned to the version :app uses
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")

    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
}
