import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.intellij.platform")
    id("com.google.protobuf")
}

// gRPC and protobuf are provided by the IDE at runtime (platform modules `intellij.libraries.grpc*`
// and the boot-classpath protobuf). Code is generated against the same versions so nothing is bundled.
val protobufVersion = "3.25.5"
val grpcVersion = "1.73.0"

group = "dev.dockside"
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localIde = providers.gradleProperty("localIdePath").orNull
        if (localIde != null && file(localIde).exists()) {
            local(localIde)
        } else {
            webstorm(providers.gradleProperty("platformVersion").get())
        }
        bundledPlugin("JavaScript")
        bundledPlugin("com.intellij.modules.json")
        bundledPlugin("com.intellij.xml")
        bundledPlugin("JavaScriptDebugger")
        bundledPlugin("com.intellij.mcpServer")
        bundledModule("intellij.libraries.grpc")
        bundledModule("intellij.libraries.grpc.netty.shaded")
        testFramework(TestFrameworkType.Platform)
    }
    // The shared core, packaged as its own jar in the plugin's lib/.
    implementation(project(":core"))
    compileOnly("com.google.protobuf:protobuf-java:$protobufVersion")
    compileOnly("io.grpc:grpc-protobuf:$grpcVersion")
    compileOnly("io.grpc:grpc-stub:$grpcVersion")
    compileOnly("javax.annotation:javax.annotation-api:1.3.2")
    testImplementation("junit:junit:4.13.2")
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

// The iOS simulator helper (Swift), built universal and shipped in the plugin's `bin/` directory.
val simHelperDir = rootProject.layout.projectDirectory.dir("sim-helper")
val isMac = System.getProperty("os.name").startsWith("Mac")
val builtSimHelper = layout.buildDirectory.file("sim-helper/built/dockside-sim-helper")
val buildSimHelper = tasks.register<Exec>("buildSimHelper") {
    description = "Builds dockside-sim-helper (universal macOS binary)."
    enabled = isMac
    workingDir(simHelperDir)
    commandLine("swift", "build", "-c", "release", "--arch", "arm64", "--arch", "x86_64")
    inputs.dir(simHelperDir.dir("Sources"))
    inputs.file(simHelperDir.file("Package.swift"))
    // Where SwiftPM puts a universal build depends on Xcode: .build/out with Xcode 27, .build/apple
    // before (GitHub's runners). The newest one is copied to a fixed place.
    val candidates = listOf("out", "apple").map { simHelperDir.file(".build/$it/Products/Release/dockside-sim-helper").asFile }
    val built = builtSimHelper.get().asFile
    outputs.file(built)
    doLast {
        val binary = candidates.filter { it.isFile }.maxByOrNull { it.lastModified() }
            ?: throw GradleException("swift build made no dockside-sim-helper in ${candidates.joinToString { it.parentFile.path }}")
        built.parentFile.mkdirs()
        binary.copyTo(built, overwrite = true)
        built.setExecutable(true)
    }
}

// Signed with the hardened runtime: with a Developer ID (DOCKSIDE_SIGN_IDENTITY, e.g. "Developer ID
// Application: Name (TEAMID)") for release, ad hoc otherwise (fine on the machine that built it).
val signIdentity = providers.environmentVariable("DOCKSIDE_SIGN_IDENTITY").orElse("-")
val signedSimHelper = layout.buildDirectory.file("sim-helper/dockside-sim-helper")
val signSimHelper = tasks.register<Exec>("signSimHelper") {
    description = "Signs (a copy of) dockside-sim-helper with the hardened runtime."
    enabled = isMac
    val source = builtSimHelper.get().asFile
    inputs.files(buildSimHelper)
    inputs.property("identity", signIdentity)
    val entitlements = simHelperDir.file("dockside-sim-helper.entitlements").asFile
    inputs.file(entitlements)
    outputs.file(signedSimHelper)
    val target = signedSimHelper.get().asFile
    val identity = signIdentity.get()
    val timestamp = if (identity == "-") "--timestamp=none" else "--timestamp"
    doFirst {
        target.parentFile.mkdirs()
        source.copyTo(target, overwrite = true)
    }
    commandLine("codesign", "--force", "--options", "runtime", timestamp, "--entitlements", entitlements.path,
        "--identifier", "dev.dockside.sim-helper", "--sign", identity, target.path)
}

// Notarization of the signed helper (Developer ID only): `xcrun notarytool store-credentials <profile>`
// once, then DOCKSIDE_NOTARY_PROFILE=<profile> ./gradlew :plugin:notarizeSimHelper. A bare executable
// cannot be stapled; Gatekeeper looks the ticket up online.
val notarizeSimHelper = tasks.register<Exec>("notarizeSimHelper") {
    description = "Sends the signed dockside-sim-helper to Apple's notary service and waits for the result."
    enabled = isMac
    dependsOn(signSimHelper)
    val binary = signedSimHelper.get().asFile
    val zip = layout.buildDirectory.file("notarize/dockside-sim-helper.zip").get().asFile
    val profile = providers.environmentVariable("DOCKSIDE_NOTARY_PROFILE")
    doFirst {
        require(signIdentity.get() != "-") { "Set DOCKSIDE_SIGN_IDENTITY to a Developer ID Application identity: ad hoc signatures cannot be notarized." }
        require(profile.isPresent) { "Set DOCKSIDE_NOTARY_PROFILE (xcrun notarytool store-credentials)." }
        zip.parentFile.mkdirs()
        ProcessBuilder("ditto", "-c", "-k", "--keepParent", binary.path, zip.path).inheritIO().start().waitFor().let { check(it == 0) }
    }
    commandLine("sh", "-c", "xcrun notarytool submit \"${zip.path}\" --keychain-profile \"\$DOCKSIDE_NOTARY_PROFILE\" --wait")
}

// The JavaScript injected into apps (runtime-js), bundled into the plugin's resources.
val runtimeJsDir = rootProject.layout.projectDirectory.dir("runtime-js")
val npmInstallRuntimeJs = tasks.register<Exec>("npmInstallRuntimeJs") {
    workingDir(runtimeJsDir)
    commandLine("npm", "ci", "--no-audit", "--no-fund")
    inputs.file(runtimeJsDir.file("package-lock.json"))
    outputs.dir(runtimeJsDir.dir("node_modules"))
}
val buildRuntimeJs = tasks.register<Exec>("buildRuntimeJs") {
    description = "Bundles runtime-js into a single script."
    dependsOn(npmInstallRuntimeJs)
    workingDir(runtimeJsDir)
    commandLine("npm", "run", "build")
    inputs.dir(runtimeJsDir.dir("src"))
    outputs.file(runtimeJsDir.file("dist/dockside-runtime.js"))
}
// Device tests are configured through DOCKSIDE_* variables. Read them through providers so the
// configuration cache tracks them (and as task inputs, so a run is never reused for other values).
tasks.test {
    for (name in listOf("DOCKSIDE_DEVICE_TESTS", "DOCKSIDE_TEST_PLATFORM", "DOCKSIDE_TEST_DEVICE", "DOCKSIDE_TEST_OUT", "DOCKSIDE_A11Y_ONLY", "DOCKSIDE_L10N_ROOT", "DOCKSIDE_FLAVOR_ROOT", "DOCKSIDE_FLAVOR_APP", "DOCKSIDE_FLAVOR")) {
        val value = providers.environmentVariable(name)
        inputs.property(name, value.orElse(""))
        if (value.isPresent) environment(name, value.get())
    }
    if (providers.environmentVariable("DOCKSIDE_DEVICE_TESTS").orNull == "1") outputs.upToDateWhen { false }
}

// The tests are compiled against the plugin's classes, and Gradle decides whether to compile them
// again from Kotlin's fingerprint of those classes' API. That fingerprint misses a function moving to
// a superclass (RuntimeBridge.call to AppBridge.call): the API looks the same, but the compiled call
// sites are not (RuntimeBridge.call${'$'}default no longer exists), so the test compile counted as up to
// date and the tests failed with NoSuchMethodError. The plugin's classes, byte for byte, are an input
// too: any change to them compiles the tests again, in full, never from the build cache. The plugin's
// own code is unchanged (one module: incremental compilation sees such moves).
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    inputs.files(sourceSets.main.map { it.output.classesDirs })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("pluginClassesExactly")
    incremental = false
    outputs.cacheIf("Test classes must match the plugin classes they were compiled against") { false }
}

tasks.processResources {
    from(buildRuntimeJs) { into("runtime") }
}

tasks.runIde {
    // Open the Expo example by default: `./gradlew runIde -PopenProject=/path` to override.
    val project = providers.gradleProperty("openProject")
        .orElse(rootProject.layout.projectDirectory.dir("examples/expo-app").asFile.path)
    argumentProviders.add(CommandLineArgumentProvider { listOf(project.get()) })
    jvmArgs("-Didea.trust.all.projects=true")
}

// The command-line accessibility audit in a headless IDE of its own (its own sandbox):
// `./gradlew runA11yAudit -PauditArgs="/path/to/app --platform ios --out /tmp/report"`.
val runA11yAudit by intellijPlatformTesting.runIde.registering {
    task {
        val auditArgs = providers.gradleProperty("auditArgs")
            .orElse(rootProject.layout.projectDirectory.dir("examples/expo-app").asFile.path)
        argumentProviders.add(CommandLineArgumentProvider { listOf("dockside-a11y") + auditArgs.get().split(" ").filter { it.isNotBlank() } })
        jvmArgs("-Didea.trust.all.projects=true", "-Djava.awt.headless=true")
        // A fresh sandbox has no license: use the one of the runIde sandbox (or -PlicenseKey=<file>).
        val sandboxes = rootProject.layout.projectDirectory.dir(".intellijPlatform/sandbox/plugin").asFile
        val licenseKey = providers.gradleProperty("licenseKey")
        doFirst {
            val key = licenseKey.orNull?.let(::File)
                ?: sandboxes.walkTopDown().maxDepth(3).firstOrNull { it.name == "webstorm.key" && it.parentFile.name == "config_runIde" }
            val config = sandboxes.walkTopDown().maxDepth(2).firstOrNull { it.isDirectory && it.name == "config_runA11yAudit" }
            if (key != null && key.isFile && config != null && !File(config, key.name).isFile) key.copyTo(File(config, key.name))
        }
    }
}

// Applies to every sandbox (prepareSandbox, prepareSandbox_runIde, test sandboxes...).
tasks.withType<org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask>().configureEach {
    if (isMac) {
        from(signSimHelper) {
            into(intellijPlatform.projectName.map { "$it/bin" })
            filePermissions { unix("rwxr-xr-x") }
        }
        from(simHelperDir.file("THIRD_PARTY_NOTICES")) {
            into(intellijPlatform.projectName.map { "$it/bin" })
            rename { "sim-helper-NOTICES.txt" }
        }
    }
}

intellijPlatform {
    projectName = "dockside"
    pluginConfiguration {
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "263"
            untilBuild = provider { null }
        }
    }
    // Marketplace signing and upload, from the environment (never in the repository):
    // CERTIFICATE_CHAIN, PRIVATE_KEY, PRIVATE_KEY_PASSWORD and PUBLISH_TOKEN.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // 1.2.0-beta.1 goes to the "beta" channel, 1.2.0 to the default one.
        channels = providers.provider { listOf(project.version.toString().substringAfter('-', "").substringBefore('.').ifEmpty { "default" }) }
    }
    pluginVerification {
        ides {
            // The installed IDE when present (fast, offline); otherwise JetBrains' recommended set.
            val localIde = providers.gradleProperty("localIdePath").orNull?.let(::file)?.takeIf { it.exists() }
            if (localIde != null) local(localIde) else recommended()
        }
    }
}

// The IDE layer / core boundary is part of `check` (see the root build.gradle.kts).
tasks.named("check") { dependsOn(":checkIntellijBoundary") }
