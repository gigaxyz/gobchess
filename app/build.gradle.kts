plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gob.chess"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.gob.chess"
        minSdk = 30
        targetSdk = 34
        versionCode = 4
        versionName = "3.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { buildConfig = true }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libstockfish.so"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += "onnx" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("com.github.bhlangonijr:chesslib:1.3.3")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.30.0")
}
