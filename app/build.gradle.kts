val BASE_VERSION_CODE = 17

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.rocketgod.mayhem"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.rocketgod.mayhem"
        minSdk = 26
        targetSdk = 37
        // Both CI workflows set VERSION_CODE from one clock (minutes since 2026-01-01 UTC), so the newer of a
        // sideload APK and a Play build always has the higher code; Play's is also kept above anything it
        // already has. BASE_VERSION_CODE only applies to local builds.
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: BASE_VERSION_CODE
        versionName = "0.9.104"
        vectorDrawables { useSupportLibrary = true }
        // Short commit hash stamped by CI (GITHUB_SHA) so the APK and the web app can prove they are the same build.
        buildConfigField("String", "GIT_SHA", "\"${System.getenv("GITHUB_SHA")?.take(7) ?: "local"}\"")
        // Every build is a full build (owner, 2026-12-12): the Troll app and ADS-B transmit ship in the Play build
        // and the sideload APK alike. -PincludeTroll=false still builds one without them.
        buildConfigField("boolean", "INCLUDE_TROLL", (project.findProperty("includeTroll") ?: "true").toString())
    }

    signingConfigs {
        create("release") {
            // Release signing comes ONLY from the environment (CI secrets → env vars). Nothing is committed:
            //   ANDROID_KEYSTORE_PATH      path to the keystore materialized from the ANDROID_KEYSTORE_B64 secret
            //   ANDROID_KEYSTORE_PASSWORD  store password
            //   ANDROID_KEY_ALIAS          key alias (default "mayhem")
            //   ANDROID_KEY_PASSWORD       key password (defaults to the store password)
            // GitHub Actions passes unset secrets as EMPTY strings, hence isNotBlank() rather than a null check.
            fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
            val ksPath = env("ANDROID_KEYSTORE_PATH")
            if (ksPath != null) {
                storeFile = file(ksPath)
                storePassword = env("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = env("ANDROID_KEY_ALIAS") ?: "mayhem"
                keyPassword = env("ANDROID_KEY_PASSWORD") ?: env("ANDROID_KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            // R8 shrinks and obfuscates; the mapping rides inside the bundle, so Play de-obfuscates crash traces.
            isMinifyEnabled = true
            isShrinkResources = true
            // Native libraries come from dependencies; their symbol tables go into the bundle for Play's crash reports.
            ndk { debugSymbolLevel = "FULL" }
            // Signed with the release keystore when the env vars above are present (the release workflow);
            // otherwise fall back to the debug key so `assembleRelease` still yields an installable APK.
            signingConfig = if (System.getenv("ANDROID_KEYSTORE_PATH").isNullOrBlank())
                signingConfigs.getByName("debug") else signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // A side-by-side test build ("Mayhem Test", package com.rocketgod.mayhem.test): release-optimized so its
        // performance matches what ships, signed with the local debug key, installed over adb next to the Play app.
        create("qa") {
            initWith(getByName("release"))
            applicationIdSuffix = ".test"
            versionNameSuffix = "-test"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    // Android framework calls answer with defaults under the JVM tests, so the singletons can be initialised there.
    testOptions { unitTests.isReturnDefaultValues = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

// --- Build-time manufacturer-key blob -------------------------------------------------------------------------
// Generates the gitignored app/build/generated/ppkeys/.../PPKeysGen.kt from the PP_KEYS secret (or a local gh
// fetch, or nothing) via tools/pp_keys_gen.py. The script holds no keys; the blob is obfuscated at rest. Release
// builds pass PP_KEYS_REQUIRE=1 so a keyless store build fails; local/dev builds fall back to an empty key set.
// The blob lands in the normal main source tree (so Kotlin compiles it) but the one file is gitignored, so keys
// are never committed. The task regenerates it before every Kotlin compile.
val generatePpKeys by tasks.registering(Exec::class) {
    val outFile = file("src/main/java/com/rocketgod/mayhem/core/apps/ism/pirate/PPKeysGen.kt")
    outputs.file(outFile)
    outputs.upToDateWhen { false }   // PP_KEYS lives in the environment; always regenerate
    doFirst { outFile.parentFile.mkdirs() }
    val py = if (System.getProperty("os.name").lowercase().contains("win")) "python" else "python3"
    commandLine(py, "${rootProject.projectDir}/tools/pp_keys_gen.py", "--android", outFile.absolutePath)
}
tasks.matching { it.name.startsWith("compile") && it.name.endsWith("Kotlin") }.configureEach {
    dependsOn(generatePpKeys)
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    // Chat sign-in: Google through Credential Manager, Apple in a Custom Tab (REST to Firebase, no Firebase SDK)
    implementation("androidx.credentials:credentials:1.6.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")
    // credentials -> biometric puts fragment 1.2.5 on the compile classpath; registerForActivityResult needs 1.3.0+ (the APK already ships 1.5.7)
    constraints { implementation("androidx.fragment:fragment:1.5.7") }
    implementation("androidx.browser:browser:1.10.0")
    // Foldables: the fold's position, orientation and state for the window (book and tabletop layouts)
    implementation("androidx.window:window:1.5.0")

    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}
