// The code Dockside shares between IDEs: no IntelliJ reference (checked by `checkIntellijBoundary`).
// Inside the JetBrains IDE, the Kotlin standard library, kotlinx.coroutines and kotlinx.serialization come
// from the platform, so they are compileOnly here; the daemon brings its own copies
// (docs/vscode/foundations/core-extraction.md, "Dependencies the IDE gave for free").
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.protobuf")
}

group = "dev.dockside"
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
}

// The versions the target IDE (2026.3) ships; the daemon bundles the same ones.
val serializationVersion = "1.11.0"
val coroutinesVersion = "1.11.0"
// The emulator's gRPC API (device/android/EmulatorGrpcSession.kt): the IDE provides gRPC, Netty and
// protobuf inside the plugin; the daemon bundles them.
val protobufVersion = "3.25.5"
val grpcVersion = "1.73.0"

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    compileOnly("com.google.protobuf:protobuf-java:$protobufVersion")
    compileOnly("io.grpc:grpc-protobuf:$grpcVersion")
    compileOnly("io.grpc:grpc-stub:$grpcVersion")
    compileOnly("io.grpc:grpc-netty-shaded:$grpcVersion")
    compileOnly("javax.annotation:javax.annotation-api:1.3.2")
    testImplementation(kotlin("stdlib"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    testImplementation("junit:junit:4.13.2")
    // The device tests talk to a running emulator over gRPC.
    testRuntimeOnly("com.google.protobuf:protobuf-java:$protobufVersion")
    testRuntimeOnly("io.grpc:grpc-protobuf:$grpcVersion")
    testRuntimeOnly("io.grpc:grpc-stub:$grpcVersion")
    testRuntimeOnly("io.grpc:grpc-netty-shaded:$grpcVersion")
}

// Device tests run on real simulators and emulators when DOCKSIDE_DEVICE_TESTS=1, as in the plugin.
tasks.test {
    for (name in listOf("DOCKSIDE_DEVICE_TESTS", "DOCKSIDE_TEST_PLATFORM", "DOCKSIDE_TEST_DEVICE", "DOCKSIDE_TEST_OUT", "DOCKSIDE_SIM_HELPER")) {
        val value = providers.environmentVariable(name)
        inputs.property(name, value.orElse(""))
        if (value.isPresent) environment(name, value.get())
    }
    if (providers.environmentVariable("DOCKSIDE_DEVICE_TESTS").orNull == "1") outputs.upToDateWhen { false }
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:$protobufVersion" }
    plugins {
        create("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion" }
    }
    generateProtoTasks {
        all().configureEach {
            plugins { create("grpc") }
        }
    }
}

kotlin {
    jvmToolchain(25)
}
