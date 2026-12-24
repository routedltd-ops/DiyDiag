plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.diydiag.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.diydiag.app"
        minSdk = 21
        targetSdk = 34
        // Each cloud build gets a higher number so the app can tell when an update exists
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "0.1." + versionCode
    }
    // One fixed key, so every new build installs over the old one
    signingConfigs {
        create("shared") {
            storeFile = file("diydiag.keystore")
            storePassword = "diydiag"
            keyAlias = "diydiag"
            keyPassword = "diydiag"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("shared") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // USB serial drivers for CH340, FTDI, CP210x, PL2303 cables
    implementation("com.github.mik3y:usb-serial-for-android:3.8.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
