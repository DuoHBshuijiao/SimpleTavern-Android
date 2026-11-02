plugins {
    id("com.android.application") version "8.7.3" apply false
    id("com.android.library") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("com.google.devtools.ksp") version "2.0.21-1.0.28" apply false
}

tasks.register("assembleBackendRelease") {
    group = "build"
    description = "Builds all backend Release AARs and the unsigned diagnostic host."
    dependsOn(
        ":core:model:assembleRelease",
        ":core:data:assembleRelease",
        ":core:import:assembleRelease",
        ":core:conversation:assembleRelease",
        ":core:memory:assembleRelease",
        ":core:llm:assembleRelease",
        ":core:tools:assembleRelease",
        ":core:api:assembleRelease",
        ":runtime:sandbox:assembleRelease",
        ":runtime:host:assembleRelease",
        ":app:assembleRelease",
    )
}

// Every JVM test, the fake-model behaviour tests among them (M0). Run before each APK goes to the phone:
//   gradlew unitTests        (one real generation on a device: gradlew :core:api:connectedDebugAndroidTest)
tasks.register("unitTests") {
    group = "verification"
    description = "Runs the JVM tests of every module that has them."
    dependsOn(
        ":core:memory:testDebugUnitTest",
        ":core:llm:testDebugUnitTest",
        ":core:import:testDebugUnitTest",
        ":core:conversation:testDebugUnitTest",
        ":core:api:testDebugUnitTest",
        ":app:testDebugUnitTest",
    )
}
