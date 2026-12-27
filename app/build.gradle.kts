plugins {
    id("com.android.application")
}

android {
    namespace = "dev.zht.einkreader"
    compileSdk = 34
    buildToolsVersion = "34.0.0"

    defaultConfig {
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        applicationId = "dev.zht.einkreader"
        minSdk = 28
        targetSdk = 34
        versionCode = 28
        versionName = "2.5.0-tts"
    }

    signingConfigs {
        create("local") {
            storeFile = file("$rootDir/keystore.jks")
            storePassword = "android"
            keyAlias = "eink"
            keyPassword = "android"
            enableV3Signing = true
        }
    }

    androidResources {
        noCompress += listOf("onnx")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("local")
        }
        debug {
            signingConfig = signingConfigs.getByName("local")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}
