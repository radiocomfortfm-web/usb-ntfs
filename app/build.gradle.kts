plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.usbntfs.bridge"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.usbntfs.bridge"
        minSdk = 23
        targetSdk = 35
        versionCode = 1
        versionName = "0.2"
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    sourceSets {
        getByName("main") {
            kotlin.srcDirs("src/main/res/xml/kotlin")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
