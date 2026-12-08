// The code Dockside shares between IDEs: no IntelliJ reference (checked by `checkIntellijBoundary`).
// Inside the JetBrains IDE, the Kotlin standard library, kotlinx.coroutines and kotlinx.serialization come
// from the platform, so they are compileOnly here; the daemon brings its own copies
// (docs/vscode/foundations/core-extraction.md, "Dependencies the IDE gave for free").
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

group = "dev.dockside"
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
}

// The versions the target IDE (2026.3) ships; the daemon bundles the same ones.
val serializationVersion = "1.11.0"
val coroutinesVersion = "1.11.0"

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    testImplementation(kotlin("stdlib"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(25)
}
