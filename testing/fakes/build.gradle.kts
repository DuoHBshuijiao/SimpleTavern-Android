plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Fakes shared by debug/profile builds and tests (M0): the in-app fake model (a loopback OpenAI-compatible
// endpoint) and an AndroidKeyStore stand-in for Robolectric.
android {
    namespace = "com.simpletavern.testing.fakes"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
