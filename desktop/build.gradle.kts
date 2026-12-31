import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

/**
 * usb4java ships its native libusb build as separate per-platform jars (classifiers), not inside the bindings jar,
 * and Maven/Gradle picks no classifier by itself — so the build host chooses its own. Cross-building for another OS
 * is not supported by usb4java 1.3.0 (no macOS arm64 natives at all, the rest are x86-64/arm/aarch64).
 */
val usb4javaNatives = run {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val arch = System.getProperty("os.arch").orEmpty().lowercase()
    when {
        os.contains("win") -> if (arch.contains("64")) "win32-x86-64" else "win32-x86"
        os.contains("mac") -> "darwin-x86-64"
        arch.contains("aarch64") -> "linux-aarch64"
        arch.contains("arm") -> "linux-arm"
        arch.contains("64") -> "linux-x86-64"
        else -> "linux-x86"
    }
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    // HackRF One transport: libusb 1.0 bindings plus this host's native libusb build.
    implementation("org.usb4java:usb4java:1.3.0")
    implementation("org.usb4java:libusb4java:1.3.0:$usb4javaNatives")
    // Same JUnit 4 the :core and :app tests use: plain assertions, no test framework beyond it.
    testImplementation("junit:junit:4.13.2")
}

compose.desktop {
    application {
        mainClass = "com.rocketgod.mayhem.desktop.MainKt"
        nativeDistributions {
            // The bundled font ships inside the app image; the runtime path is the compose.application.resources.dir property.
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            targetFormats(TargetFormat.Msi)
            packageName = "Mayhem Desktop"
            packageVersion = "0.9.109"
            description = "HackRF One receiver and spectrum analyzer for the Mayhem Mobile project"
            vendor = "Mayhem Mobile contributors"
            licenseFile.set(project.file("../LICENSE"))
            // A Start-menu entry; the uuid lets a later MSI upgrade the installed version instead of sitting beside it.
            windows {
                menu = true
                upgradeUuid = "af845c0f-65e6-447f-8175-9a2ed5a3982f"
            }
        }
    }
}
