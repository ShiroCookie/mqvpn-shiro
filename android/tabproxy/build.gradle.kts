// mqvpn Proxy – tablet app: the whole device through the phone's mqvpn SOCKS5 proxy.
// Native core: rust/ (tun2proxy), built by rust/build.sh into src/main/jniLibs.
plugins {
    id("com.android.application")
}

android {
    namespace = "org.mqvpn.tabproxy"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    defaultConfig {
        applicationId = "org.mqvpn.tabproxy"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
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

dependencies {
    testImplementation("junit:junit:4.13.2")
}
