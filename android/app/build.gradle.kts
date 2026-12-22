plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
}

// mqvpn-shiro's own version: release tag, app version and versionCode all come from
// this line. Raise it for every release: 1.0.1 = fixes, 1.1.0 = new features. The
// upstream version (defaultConfig.versionName below) only says what it is based on.
val shiroVersion = "1.1.0"

android {
    namespace = "com.mqvpn.app"
    // Compose 1.13 (BOM 2026.11.01) requires compiling against API 37.1.
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    // AGP strips the native libraries this APK packages with this module's
    // NDK. Without a pin it looks for its bundled default, and where that is
    // not installed (CI installs only the pinned one) it packages them
    // unstripped. Keep in sync with sdk-native's ndkVersion.
    ndkVersion = "30.0.16248370"

    // AGP embeds a Google-signed "dependency metadata" block in the APK
    // signing block by default. It is not reproducible and F-Droid rejects
    // it (its APK scanner flags an extra signing block), so keep it out.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    defaultConfig {
        applicationId = "org.mqvpn.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 52
        versionName = "0.24.0"
        // arm64-v8a only: must match sdk-native's abiFilters. Adding ABIs here
        // without updating sdk-native produces APKs that crash with
        // UnsatisfiedLinkError on those ABIs (no .so packaged).
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Release signing config reads from env vars set by CI. When unset
    // (local `assembleRelease` without env), Gradle leaves the variant
    // unsigned and the build produces an unsigned APK that zipalign can
    // sign later — fine for local inspection.
    val ksPath = System.getenv("MQVPN_KEYSTORE_PATH")
    val ksPass = System.getenv("MQVPN_KEYSTORE_PASSWORD")
    val keyAlias = System.getenv("MQVPN_KEY_ALIAS")
    val keyPass = System.getenv("MQVPN_KEY_PASSWORD")
    val haveSigning = !ksPath.isNullOrBlank() && !ksPass.isNullOrBlank() &&
        !keyAlias.isNullOrBlank() && !keyPass.isNullOrBlank()
    if (haveSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(ksPath!!)
                storePassword = ksPass
                this.keyAlias = keyAlias
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        // Experimental test builds install next to the F-Droid app
        // (own id, own settings, own VPN profile).
        debug {
            applicationIdSuffix = ".exp"
            // mqvpn-shiro releases: CI signs the exp build with the fork's own key
            // (MQVPN_KEYSTORE_* env); local builds keep the Android debug key.
            if (haveSigning) signingConfig = signingConfigs.getByName("release")
        }
        release {
            isMinifyEnabled = false
            if (haveSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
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

// The fork's builds: versionName = shiroVersion, versionCode = 1.2.3 -> 10203. That is
// above every older "0.24.0-expNN" build (upstream code * 100 + NN, last 5237).
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val (major, minor, patch) = shiroVersion.split('.').map { it.toInt() }
        require(minor < 100 && patch < 100) { "shiroVersion $shiroVersion: parts must stay below 100" }
        variant.outputs.forEach {
            it.versionName.set(shiroVersion)
            it.versionCode.set(major * 10_000 + minor * 100 + patch)
        }
    }
}

dependencies {
    implementation(project(":sdk-core"))
    implementation(project(":sdk-network"))

    // Compose
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")

    // Hilt
    implementation("com.google.dagger:hilt-android:2.61")
    ksp("com.google.dagger:hilt-android-compiler:2.61")
    implementation("androidx.hilt:hilt-navigation-compose:1.4.0")
    implementation("androidx.navigation:navigation-compose:2.10.2")

    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    // QR codes for the WireGuard gateway's device setup
    implementation("com.google.zxing:core:3.5.4")

    // Test
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517") // android.jar's org.json is only a stub in JVM tests
    testImplementation("io.mockk:mockk:1.14.13")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
