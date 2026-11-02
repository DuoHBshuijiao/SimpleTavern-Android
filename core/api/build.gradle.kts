plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}
android {
    namespace = "com.simpletavern.core.api"
    compileSdk = 35
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    // Whole-backend tests against the fake model, with an AndroidKeyStore stand-in (FakeModelConversationTest).
    testImplementation(project(":testing:fakes"))
    // One real generation on a device (FakeModelDeviceTest): the foreground host service comes from runtime:host.
    androidTestImplementation(project(":testing:fakes"))
    androidTestImplementation(project(":runtime:host"))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("androidx.room:room-ktx:2.6.1")

    api(project(":core:model"))
    api(project(":core:data"))
    api(project(":core:import"))
    api(project(":core:conversation"))
    api(project(":core:memory"))
    api(project(":core:llm"))
    api(project(":core:tools"))
    api(project(":runtime:sandbox"))

}
