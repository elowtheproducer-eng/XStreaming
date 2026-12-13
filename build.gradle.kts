import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.1.20"
    id("org.jetbrains.compose") version "1.8.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.20"
}

group = "com.stintpilot"
version = "1.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    // Desktop libwebrtc bindings (Windows x64 / macOS / Linux)
    implementation("dev.onvoid.webrtc:webrtc-java:0.10.0")
    // Gradle needs the native library jar named explicitly (only Windows is packaged)
    runtimeOnly("dev.onvoid.webrtc:webrtc-java:0.10.0:windows-x86_64")

    // JSON & MP3 playback for VoiceBank
    implementation("org.json:json:20240303")
    implementation("javazoom:jlayer:1.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

compose.desktop {
    application {
        mainClass = "com.stintpilot.ui.MainKt"
        // $APPDIR: where the DLL sits in the packaged app (expanded by the jpackage launcher).
        // The second entry is for `gradle run` from the source tree.
        val devNativeDir = project.file("native/build/Release").absolutePath
        jvmArgs += listOf("-Djava.library.path=\$APPDIR${File.pathSeparator}$devNativeDir")

        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "StintPilot"
            packageVersion = "1.0.0"
            description = "StintPilot Xbox Racing Telemetry, Strategy & True 4-Motor Trigger Rumble"
            vendor = "StintPilot"
            // The default trimmed Java runtime can lack classes the app only needs at run time
            includeAllModules = true

            windows {
                menuGroup = "StintPilot"
                upgradeUuid = "b8c4e1f0-7a2d-4c91-9b3e-6f1a2d3c4e50"
            }
        }
    }
}

tasks.test {
    useJUnit()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
        showStandardStreams = true
    }
}
