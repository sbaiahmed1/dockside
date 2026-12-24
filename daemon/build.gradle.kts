import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.ZipFile
import javax.inject.Inject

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
    // The JVM's own warnings (for example about a class data archive) go to stderr too: stdout carries JSON-RPC.
    applicationDefaultJvmArgs = listOf("--sun-misc-unsafe-memory-access=allow", "-Xlog:disable", "-Xlog:all=warning:stderr")
}

// JAVA_HOME is how the extension gives the launcher the bundled runtime. What the daemon starts must not inherit it: a
// Gradle build would compile with a runtime that has no compiler. The extension passes the user's own along.
tasks.startScripts {
    doLast {
        val exec = "exec \"\$JAVACMD\" \"\$@\""
        val script = unixScript.readText()
        check(script.split(exec).size == 2) { "Gradle's start script changed: put the user's JAVA_HOME back in another place." }
        unixScript.writeText(script.replace(exec, """
            |if [ -n "${'$'}{DOCKSIDE_USER_JAVA_HOME+set}" ] ; then
            |    if [ -n "${'$'}DOCKSIDE_USER_JAVA_HOME" ] ; then JAVA_HOME=${'$'}DOCKSIDE_USER_JAVA_HOME ; export JAVA_HOME ; else unset JAVA_HOME ; fi
            |    unset DOCKSIDE_USER_JAVA_HOME
            |fi
            |
            |$exec
        """.trimMargin().trim()))
    }
}

// The daemon as the VS Code extension ships it (docs/vscode/foundations/daemon-packaging.md): the launcher and
// jars of installDist, a runtime made by jlink, and a class data archive (AppCDS) made by a training run.
// `./gradlew :daemon:bundle` writes build/bundle/<target>/daemon. Only the host's target can be built: the JDK
// links from its own runtime image (it has no jmods), so each target is built on a machine of its own.
val hostTarget = run {
    val os = System.getProperty("os.name").lowercase()
    val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"
    when {
        os.startsWith("mac") -> "darwin-$arch"
        os.startsWith("windows") -> "win32-$arch"
        else -> "linux-$arch"
    }
}
val bundleTarget: String = providers.gradleProperty("target").getOrElse(hostTarget)

// From `jdeps --print-module-deps` on the jars (checkRuntimeModules keeps it honest), plus the modules found
// through service lookup, which jdeps cannot see: the JNDI DNS provider Netty resolves names with, the EC
// provider for TLS, and the zip file system.
val runtimeModules = listOf(
    "java.base", "java.compiler", "java.desktop", "java.instrument", "java.naming", "java.net.http", "java.sql",
    "jdk.httpserver", "jdk.unsupported",
    "jdk.naming.dns", "jdk.crypto.ec", "jdk.zipfs",
)
// The Developer ID that signs the bundle on macOS (as for the plugin's sim-helper); unset: no signing.
val signIdentity: String = providers.environmentVariable("DOCKSIDE_SIGN_IDENTITY").getOrElse("")
val jdkHome = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
    .map { it.metadata.installationPath.asFile }
val installDir = layout.buildDirectory.dir("install/dockside-daemon")

/** The modification time of the bundled jars; the extension's JAR_TIME_MS (src/daemon/launch.ts) must match. */
val JAR_TIME_MS = 946684800000L // 2000-01-01T00:00:00Z

/** Fails when the jars need a JDK module the bundled runtime leaves out (`jdeps --print-module-deps`). */
abstract class CheckRuntimeModules @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputDirectory abstract val lib: DirectoryProperty
    @get:Input abstract val modules: ListProperty<String>
    @get:Internal abstract val jdk: Property<File>

    @TaskAction fun check() {
        val jars = lib.get().asFile.listFiles { f -> f.name.endsWith(".jar") }!!.sortedBy { it.name }
        val out = ByteArrayOutputStream()
        exec.exec {
            commandLine(listOf(File(jdk.get(), "bin/jdeps").path, "--ignore-missing-deps", "--multi-release", "25",
                "--print-module-deps", "--class-path", jars.joinToString(File.pathSeparator)) + jars.map { it.path })
            standardOutput = out
        }
        val needed = out.toString().lines().last { it.isNotBlank() }.trim().split(",").map { it.trim() }
        val missing = needed - modules.get().toSet()
        if (missing.isNotEmpty()) throw GradleException("The daemon needs ${missing.joinToString()}: add them to runtimeModules.")
    }
}

/**
 * A short run of the bundled daemon over stdio (hello on an empty folder, a few requests, shutdown) with
 * -XX:ArchiveClassesAtExit: the classes it loads go into dockside.jsa, which the extension passes with
 * -XX:SharedArchiveFile.
 */
abstract class TrainClassArchive @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles abstract val bundle: ConfigurableFileCollection
    @get:Internal abstract val daemonDir: DirectoryProperty
    @get:Internal abstract val workDir: DirectoryProperty
    @get:OutputFile abstract val archive: RegularFileProperty
    @get:Input abstract val windows: Property<Boolean>
    @get:Input abstract val jarTime: Property<Long>

    @TaskAction fun train() {
        val dir = daemonDir.get().asFile
        val work = workDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val root = File(work, "app").apply { mkdirs() }
        val jsa = archive.get().asFile.apply { delete() }
        // The archive records each jar's modification time and refuses jars whose time changed. Unpacking the VSIX
        // changes them, so the jars carry a fixed time, which the extension puts back before it starts the daemon.
        File(dir, "lib").listFiles { f -> f.name.endsWith(".jar") }!!.forEach { it.setLastModified(jarTime.get()) }
        fun frame(json: String) = "Content-Length: ${json.toByteArray().size}\r\n\r\n$json"
        val rootJson = root.path.replace("\\", "\\\\").replace("\"", "\\\"")
        val input = listOf(
            """{"jsonrpc":"2.0","id":1,"method":"daemon.hello","params":{"protocol":1,"client":{"name":"training"},"root":"$rootJson"}}""",
            """{"jsonrpc":"2.0","id":2,"method":"device.list","params":{}}""",
            """{"jsonrpc":"2.0","id":3,"method":"mcp.info","params":{}}""",
            """{"jsonrpc":"2.0","id":4,"method":"daemon.shutdown"}""",
        ).joinToString("") { frame(it) }
        val log = ByteArrayOutputStream()
        exec.exec {
            executable = File(dir, if (windows.get()) "bin/dockside-daemon.bat" else "bin/dockside-daemon").path
            args("--stdio", "--data-dir", File(work, "data").path, "--log-dir", File(work, "logs").path,
                "--instances-dir", File(work, "instances").path)
            environment("JAVA_HOME", File(dir, "runtime").path)
            environment("DOCKSIDE_DAEMON_OPTS", "-XX:ArchiveClassesAtExit=${jsa.path}")
            standardInput = input.byteInputStream()
            standardOutput = OutputStream.nullOutputStream()
            errorOutput = log
        }
        if (!jsa.isFile) throw GradleException("The training run made no class archive:\n$log")
    }
}

val notices = layout.projectDirectory.file("THIRD_PARTY_NOTICES")
val checkNotices = tasks.register("checkNotices") {
    description = "Fails when a bundled jar is not named in THIRD_PARTY_NOTICES."
    dependsOn(tasks.installDist)
    val lib = installDir.map { it.dir("lib").asFile }
    val file = notices.asFile
    inputs.dir(lib)
    inputs.file(file)
    doLast {
        val text = file.readText()
        val missing = lib.get().list()!!.filter { it.endsWith(".jar") }
            .map { it.removeSuffix(".jar").replace(Regex("-[0-9].*$"), "") }
            .filter { it !in setOf("core", "daemon") && !Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(text) }
        if (missing.isNotEmpty()) throw GradleException("Add ${missing.joinToString()} to daemon/THIRD_PARTY_NOTICES.")
    }
}

val checkRuntimeModules = tasks.register<CheckRuntimeModules>("checkRuntimeModules") {
    description = "Fails when the jars need a JDK module the bundled runtime leaves out."
    dependsOn(tasks.installDist)
    lib = installDir.map { it.dir("lib") }
    modules = runtimeModules
    jdk = jdkHome
}

val runtimeDir = layout.buildDirectory.dir("bundle/runtime-$bundleTarget")
val jlinkRuntime = tasks.register<Exec>("jlinkRuntime") {
    description = "Makes the trimmed Java runtime the extension bundles."
    dependsOn(checkRuntimeModules)
    inputs.property("modules", runtimeModules)
    inputs.property("target", bundleTarget)
    outputs.dir(runtimeDir)
    val home = jdkHome
    val out = runtimeDir.map { it.asFile }
    val host = hostTarget
    val target = bundleTarget
    doFirst {
        if (target != host) {
            throw GradleException("This machine builds $host only, not $target: build that target on a machine of its own.")
        }
        out.get().deleteRecursively()
        executable = File(home.get(), "bin/jlink").path
    }
    // --generate-cds-archive: the runtime's base class archive, which the daemon's dynamic archive builds on.
    args("--add-modules", runtimeModules.joinToString(","), "--strip-debug", "--no-man-pages", "--no-header-files",
        "--compress", "zip-6", "--generate-cds-archive", "--output", out.get().path)
}

val bundleDir = layout.buildDirectory.dir("bundle/$bundleTarget/daemon")
val stageBundle = tasks.register<Sync>("stageBundle") {
    description = "Copies the launcher, the jars and the runtime into the bundle folder."
    dependsOn(checkNotices)
    from(installDir) { include("bin/**", "lib/**") }
    from(jlinkRuntime) { into("runtime") }
    from(notices) { rename { "NOTICES.txt" } }
    into(bundleDir)
    // jlink writes some files read-only (legal/): writable copies can be replaced by the next build and signed.
    eachFile {
        val mode = permissions.toUnixNumeric()
        if (mode and 0b010_000_000 == 0) permissions { unix(mode or 0b010_000_000) }
    }
    // The archive is made afterwards by trainClassArchive; Sync must not delete it on the next run.
    preserve { include("dockside.jsa") }
    // With DOCKSIDE_SIGN_IDENTITY on a Mac, every native file the bundle holds is signed for notarization: the
    // runtime's (Temurin's own signatures are replaced), the macOS libraries inside the jars (Netty's TLS library in
    // grpc-netty-shaded) and core's program for the simulator, which the notary service finds there too. Without it,
    // Temurin's signatures stay and the jars are left as they are: enough on the machine that built them.
    val identity = signIdentity
    val mac = hostTarget.startsWith("darwin")
    val entitlements = layout.projectDirectory.file("runtime.entitlements").asFile
    val dir = bundleDir.map { it.asFile }
    val scratch = layout.buildDirectory.dir("bundle/signing").map { it.asFile }
    inputs.property("signIdentity", identity)
    inputs.file(entitlements)
    val simClipboard = "ios/dockside-sim-clipboard"
    val simClipboardEntitlements = rootProject.file("sim-clipboard/dockside-sim-clipboard.entitlements")
    inputs.file(simClipboardEntitlements)
    doLast {
        if (!mac || identity.isBlank()) return@doLast
        fun run(cwd: File?, vararg command: String) {
            val process = ProcessBuilder(*command).directory(cwd).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            if (process.waitFor() != 0) throw GradleException("${command.joinToString(" ")} failed:\n$out")
        }
        fun sign(file: File, entitlements: File?) = run(null, "codesign", "--force", "--options", "runtime",
            "--timestamp", *(if (entitlements != null) arrayOf("--entitlements", entitlements.path) else emptyArray()),
            "--sign", identity, file.path)
        fun isMachO(file: File): Boolean {
            if (!file.isFile || file.length() < 4) return false
            val magic = file.inputStream().use { it.readNBytes(4) }.joinToString("") { "%02x".format(it) }
            return magic in setOf("cffaedfe", "cefaedfe", "feedfacf", "feedface", "cafebabe")
        }
        val root = dir.get()
        File(root, "runtime").walkTopDown().filter(::isMachO).forEach { sign(it, entitlements.takeIf { _ -> it.canExecute() }) }
        val work = scratch.get()
        File(root, "lib").listFiles { f -> f.name.endsWith(".jar") }!!.forEach { jar ->
            val natives = ZipFile(jar).use { zip ->
                zip.entries().asSequence().map { it.name }.filter { it.endsWith(".jnilib") || it.endsWith(".dylib") || it == simClipboard }.toList()
            }
            if (natives.isEmpty()) return@forEach
            work.deleteRecursively()
            run(null, "unzip", "-q", "-o", jar.path, *natives.toTypedArray(), "-d", work.path)
            natives.forEach { sign(File(work, it), if (it == simClipboard) simClipboardEntitlements else null) }
            run(work, "zip", "-q", jar.path, *natives.toTypedArray())
        }
    }
}

val trainClassArchive = tasks.register<TrainClassArchive>("trainClassArchive") {
    description = "Makes the daemon's class data archive (AppCDS) with a training run of the bundled daemon."
    dependsOn(stageBundle)
    bundle.from(stageBundle)
    daemonDir = bundleDir
    workDir = layout.buildDirectory.dir("bundle/training")
    archive = bundleDir.map { it.file("dockside.jsa") }
    windows = hostTarget.startsWith("win32")
    jarTime = JAR_TIME_MS
}

tasks.register("bundle") {
    group = "distribution"
    description = "The daemon as the VS Code extension ships it, in build/bundle/<target>/daemon (-Ptarget, host only)."
    dependsOn(stageBundle, trainClassArchive)
}
