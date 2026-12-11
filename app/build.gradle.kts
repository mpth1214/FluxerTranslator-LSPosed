plugins {
    id("com.android.application")
}

android {
    namespace = "com.fluxer.translator"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.fluxer.translator"
        // Fluxer itself requires API 24+ (Flutter 3.x). Keep min low enough to inject.
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0-injection"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    buildFeatures {
        prefab = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    // Xposed / LSPosed API - compiled only, provided by the framework at runtime.
    compileOnly("de.robv.android.xposed:api:82")

    // Inline hook engine used to patch libflutter.so's SSL_read/SSL_write.
    implementation("com.bytedance.android:shadowhook:1.0.9")
}
