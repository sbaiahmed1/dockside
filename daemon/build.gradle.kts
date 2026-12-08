// The standalone process that serves `core` to the VS Code extension
// (docs/vscode/foundations/daemon-protocol.md, daemon-packaging.md). Unlike the plugin, it bundles the
// libraries the JetBrains IDE would otherwise provide, at the versions core compiles against.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    application
}

group = "dev.dockside"
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
}

val serializationVersion = "1.11.0"
val coroutinesVersion = "1.11.0"
val protobufVersion = "3.25.5"
val grpcVersion = "1.73.0"

dependencies {
    implementation(project(":core"))
    implementation(kotlin("stdlib"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    // The emulator's gRPC API (core's device/android/EmulatorGrpcSession.kt).
    implementation("com.google.protobuf:protobuf-java:$protobufVersion")
    implementation("io.grpc:grpc-protobuf:$grpcVersion")
    implementation("io.grpc:grpc-stub:$grpcVersion")
    implementation("io.grpc:grpc-netty-shaded:$grpcVersion")
    implementation("javax.annotation:javax.annotation-api:1.3.2")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(25)
}

// The extension's copy of the protocol types (docs/vscode/foundations/daemon-protocol.md).
val protocolTypes = rootProject.layout.projectDirectory.file("vscode/src/protocol/generated.ts")

tasks.register<JavaExec>("generateProtocolTypes") {
    description = "Writes the protocol's TypeScript types for the VS Code extension."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.dockside.daemon.protocol.TypeScriptTypesKt"
    args(protocolTypes.asFile.path)
}

tasks.test {
    // ProtocolTypesTest fails when the generated file is stale.
    systemProperty("dockside.protocolTypes", protocolTypes.asFile.path)
    inputs.file(protocolTypes).withPropertyName("protocolTypes").optional()
}

tasks.jar {
    // Read back as Daemon.VERSION and answered in daemon.hello.
    manifest { attributes("Implementation-Version" to project.version) }
}

application {
    applicationName = "dockside-daemon"
    mainClass = "dev.dockside.daemon.MainKt"
    // Netty (inside grpc-netty-shaded) still uses sun.misc.Unsafe: allowed without the JDK's warnings on stderr.
    applicationDefaultJvmArgs = listOf("--sun-misc-unsafe-memory-access=allow")
}
