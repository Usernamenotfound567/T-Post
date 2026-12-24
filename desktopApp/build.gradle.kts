import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

val releaseProps = Properties().apply {
    rootProject.file("version.properties").inputStream().use(::load)
}
val appVersionName = releaseProps.getProperty("versionName")?.trim() ?: "0.0.0"

// Select target Skiko native runtime:
//   -PdesktopArch=current     (default: host OS/arch for local dev & tests)
//   -PdesktopArch=linux-x64   (Debian amd64 .deb, Fedora x86_64 .rpm, Flatpak x86_64)
//   -PdesktopArch=linux-arm64 (Debian arm64 .deb, Fedora aarch64 .rpm, Flatpak aarch64)
val desktopArch = providers.gradleProperty("desktopArch").orElse("current").get()

version = appVersionName

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The JVM target for both Kotlin AND Java is fixed to 17 so desktop builds
// don't depend on whatever JDK happens to be on the build machine (CI uses 17,
// local dev may use 21 — without this, Java sources compile to 21 bytecode and
// Kotlin to 17, which fails the "Inconsistent JVM-target compatibility" check).
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

dependencies {
    implementation(project(":shared-core"))
    implementation(compose.material3)
    implementation(compose.foundation)
    implementation(compose.ui)
    implementation(compose.runtime)

    when (desktopArch) {
        "linux-x64" -> implementation(compose.desktop.linux_x64)
        "linux-arm64" -> implementation(compose.desktop.linux_arm64)
        "macos-arm64" -> implementation(compose.desktop.macos_arm64)
        "macos-x64" -> implementation(compose.desktop.macos_x64)
        "windows-x64" -> implementation(compose.desktop.windows_x64)
        else -> implementation(compose.desktop.currentOs)
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}

compose.desktop {
    application {
        mainClass = "social.tbone.desktop.DesktopMainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "T-Post"
            packageVersion = appVersionName
            description = "Privacy-first Nostr client with Blossom media, Social Bridges & Scheduled Notes"
            vendor = "T-Post Contributors"
            licenseFile.set(rootProject.file("LICENSE"))
            linux {
                packageName = "tpost"
                debMaintainer = "T-Post Contributors"
                menuGroup = "Network;InstantMessaging;"
                appCategory = "Network"
                iconFile.set(rootProject.file("docs/icon/tpost-icon-legacy-512.png"))
            }
        }
    }
}

// Stages all runtime JARs (including arch-specific Skiko native runtime) into
// build/linux-stage/<desktopArch>/lib so nFPM & Flatpak can package both x64 and arm64 cleanly.
tasks.named<Jar>("jar") {
    manifest {
        attributes(
            "Main-Class" to "social.tbone.desktop.DesktopMainKt",
            "Implementation-Title" to "T-Post Desktop",
            "Implementation-Version" to appVersionName,
        )
    }
}

tasks.register<Sync>("stageLinuxDist") {
    group = "distribution"
    description = "Stages T-Post Desktop runtime JARs for nFPM (.deb/.rpm) and Flatpak packaging."
    dependsOn("jar")
    into(layout.buildDirectory.dir("linux-stage/$desktopArch/lib"))
    from(tasks.named("jar"))
    from(configurations.runtimeClasspath)
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
