plugins {
    id("com.android.application") version "9.5.0"
    // LiteRT 2.3.0 publishes Kotlin 2.4 metadata.
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
}

android {
    namespace = "com.taocrypt.micmask.mtkprobe"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.taocrypt.micmask.mtkprobe"
        minSdk = 31
        targetSdk = 34
        versionCode = 1
        versionName = "1.0-litert2.3"
        ndk { abiFilters += "arm64-v8a" }
    }
    packaging.jniLibs.useLegacyPackaging = true
}

apply(from = "litert.gradle")
