plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.simpletavern.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.simpletavern.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.14.0-classic"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
        // Same package and signature as debug, so it installs over it and keeps the data,
        // but not debuggable: this is the build to judge frame rate with.
        create("profile") {
            initWith(getByName("debug"))
            isDebuggable = false
            isJniDebuggable = false
            matchingFallbacks += listOf("release")
        }
    }

    lint { checkReleaseBuilds = false }


    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("roborazzi.test.record", "true")
            it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
            it.maxHeapSize = "2g"
        }
    }

    packaging {
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += setOf("**/libstproot.so", "**/libstprootloader.so", "**/libtalloc.so", "**/libandroid-shmem.so")
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

// Debug and profile builds install over each other on the phone. HyperOS's installer offers only "open", not
// "update", for an APK whose version code matches the installed one, so each of these builds gets a fresh
// version code: minutes since 2026-01-01 (UTC). Release keeps defaultConfig's.
androidComponents {
    onVariants { variant ->
        if (variant.buildType == "debug" || variant.buildType == "profile") {
            val minutes = ((System.currentTimeMillis() - 1_767_225_600_000L) / 60_000L).toInt()
            variant.outputs.forEach { it.versionCode.set(1000 + minutes) }
        }
    }
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":runtime:host"))
    // The test bench's fake model (dev/DevTools.kt); only debug and profile builds start it.
    implementation(project(":testing:fakes"))
    // Snapshots write the backend's open database with VACUUM INTO (dev/DevSnapshots.kt).
    implementation("androidx.room:room-runtime:2.6.1")
    // AppSettings and the other backend models carry JsonObject fields; copying them needs the type.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.runtime:runtime")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Chat Markdown
    implementation("org.commonmark:commonmark:0.22.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.22.0")

    // Screenshot checks on the JVM: ./gradlew :app:testDebugUnitTest, images land in app/build/outputs/roborazzi.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.32.2")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.32.2")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")


    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
