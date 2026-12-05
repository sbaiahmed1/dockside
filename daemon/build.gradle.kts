// The standalone process that serves `core` to the VS Code extension
// (docs/vscode/foundations/daemon-protocol.md, daemon-packaging.md). Unlike the plugin, it bundles the
// libraries the JetBrains IDE would otherwise provide.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

group = "dev.dockside"
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":core"))
    implementation(kotlin("stdlib"))
}

kotlin {
    jvmToolchain(25)
}

application {
    applicationName = "dockside-daemon"
    mainClass = "dev.dockside.daemon.MainKt"
}
