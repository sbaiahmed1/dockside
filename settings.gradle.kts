plugins {
    // Lets Gradle download the JDK 25 toolchain the 2026.3 platform needs when none is installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "dockside"

include("core", "daemon", "plugin")
