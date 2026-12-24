package dev.dockside.project

import dev.dockside.core.process.ManagedProcess
import dev.dockside.core.process.CommandLine
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.settings.BuildMode
import dev.dockside.core.host.docksideLog
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.ios.Simctl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface RunState {
    data object Idle : RunState
    data class Working(val step: String) : RunState
    data class Launched(val device: DeviceDescriptor, val appId: String?) : RunState
    data class Failed(val message: String) : RunState
}

/** Builds (when native code changed), installs and launches the app on the selected device. */
class AppRunner(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    private val _state = MutableStateFlow<RunState>(RunState.Idle)
    val state: StateFlow<RunState> = _state.asStateFlow()

    /** The current (or last) native build process; the Build console attaches to it. */
    private val _buildProcess = MutableStateFlow<ManagedProcess?>(null)
    val buildProcess: StateFlow<ManagedProcess?> = _buildProcess.asStateFlow()

    private val _buildNote = MutableStateFlow<String?>(null)
    /** Why no build ran (native code unchanged since the installed build). */
    val buildNote: StateFlow<String?> = _buildNote.asStateFlow()

    @Volatile var app: RnProject? = null
        private set
    @Volatile var identity: AppIdentity? = null
        private set

    private var job: Job? = null

    /** The end of the last failed build's output, for diagnostics. */
    @Volatile var lastBuildOutput: String = ""
        private set

    val isRunning: Boolean get() = job?.isActive == true

    /** What the app was last started with; [relaunch] starts it with the same. */
    @Volatile private var arguments = LaunchArguments.NONE

    /** Whether the last run built the app with Expo's or React Native's CLI, which starts it too, without [arguments], and has no option not to. */
    @Volatile var startedByBuild = false
        private set

    /** One start at a time, so that [arguments] are those of the last. */
    private val starting = Mutex()

    fun run(forceRebuild: Boolean = false, arguments: LaunchArguments = LaunchArguments.NONE): Job {
        job?.cancel()
        _buildProcess.value?.stop()
        return scope.launch(Dispatchers.IO) {
            try {
                runPipeline(forceRebuild, arguments)
            } catch (e: CancellationException) {
                _state.value = RunState.Idle
                throw e
            } catch (e: Exception) {
                docksideLog().info("Run failed", e)
                _state.value = RunState.Failed(e.message ?: e.toString())
            }
        }.also { job = it }
    }

    fun cancel() {
        job?.cancel()
        _buildProcess.value?.stop()
        _state.value = RunState.Idle
    }

    private suspend fun runPipeline(forceRebuild: Boolean, arguments: LaunchArguments) {
        _state.value = RunState.Working("Looking for the React Native app…")
        val app = RnProjectDetector.detect(ctx)
            ?: throw IllegalStateException("No React Native app found in this project. Set its folder in Settings | Tools | Dockside.")
        this.app = app
        val flavors = FlavorService.getInstance(ctx)
        flavors.refresh()
        flavors.current()?.let { docksideLog().info("Running flavour ${it.name} (${it.env})") }
        val devices = DeviceManager.getInstance(ctx)
        if (devices.selected.value == null) throw IllegalStateException("Select a device first.")
        if (!devices.isStarted) _state.value = RunState.Working("Starting ${devices.selected.value?.name}…")
        val device = devices.startSelected()
            ?: throw IllegalStateException("Could not start ${devices.selected.value?.name ?: "the device"}. See the device panel.")

        val metro = MetroService.getInstance(ctx)
        _state.value = RunState.Working("Starting the bundler…")
        val port = metro.ensureRunning(app)

        _state.value = RunState.Working("Reading app configuration…")
        val identity = AppIdentityResolver.resolve(ctx, app)
        this.identity = identity
        var appId = identity.idFor(device.platform)

        val cache = BuildCache(ctx, app)
        _state.value = RunState.Working("Checking native fingerprint…")
        val fingerprint = cache.fingerprint(device.platform)
        val installed = appId != null && isInstalled(device, appId)
        // The native folder generated for another flavour gives that flavour's IDs: rebuild then.
        val nativeMatches = flavors.current().let { it == null || cache.prebuiltFlavor(device.platform) == it.name }
        val upToDate = !forceRebuild && installed && nativeMatches && fingerprint != null && cache.lastBuilt(device.platform, device.id) == fingerprint

        if (device.platform == DevicePlatform.ANDROID) {
            devices.android.adbFor(device)?.reverse(port)
        }

        val mode = metro.effectiveMode(app)
        startedByBuild = !upToDate && mode != BuildMode.CUSTOM
        if (!upToDate) {
            _state.value = RunState.Working("Building the ${device.platform.displayName} app… (see the Build output)")
            cache.invalidate(device.platform, device.id)
            val builtPath = build(app, mode, device, port, cache)
            // expo run / react-native run-* install the app themselves; custom builds print its path.
            if (builtPath != null) install(device, builtPath)
            fingerprint?.let { cache.record(device.platform, device.id, it) }
            // The native project was just generated for this flavour: its ID (an Android suffix) may differ.
            if (flavors.current() != null) {
                appId = AppIdentityResolver.resolve(ctx, app).also { this.identity = it }.idFor(device.platform) ?: appId
            }
            // Relaunch even when the CLI already did, so the app is pointed at our bundler's port.
            if (appId != null) {
                _state.value = RunState.Working("Launching $appId…")
                launch(device, appId, port, arguments)
            }
        } else {
            _buildNote.value = "${java.time.LocalTime.now().withNano(0)}  No native build needed: the app installed on ${device.name} " +
                "was built from the same native code (fingerprint ${fingerprint?.take(12)}). JavaScript changes load from the bundler.\n" +
                "Use Rebuild and Run to force a build."
            _state.value = RunState.Working("Launching ${appId}…")
            launch(device, appId!!, port, arguments)
        }
        _state.value = RunState.Launched(device, appId)
        if (device.platform == DevicePlatform.ANDROID) keepReverseTunnel(device, port)
    }

    private var tunnelJob: Job? = null

    /**
     * `adb reverse` rules live in the host adb server and vanish when it restarts (other tools often
     * restart it), which silently cuts the app off from the bundler. Re-apply them while running.
     */
    private fun keepReverseTunnel(device: DeviceDescriptor, port: Int) {
        tunnelJob?.cancel()
        tunnelJob = scope.launch(Dispatchers.IO) {
            val devices = DeviceManager.getInstance(ctx)
            while (true) {
                kotlinx.coroutines.delay(3000)
                if (devices.selected.value?.id != device.id) break
                val adb = devices.android.adbFor(device) ?: continue
                val rules = adb.run("reverse", "--list").stdout
                if (!rules.contains("tcp:$port")) {
                    docksideLog().info("Restoring adb reverse for port $port")
                    runCatching {
                        adb.reverse(port)
                        if (port != 8081) adb.reverse(8081, port)
                    }
                }
            }
        }
    }

    private suspend fun isInstalled(device: DeviceDescriptor, appId: String): Boolean = when (device.platform) {
        DevicePlatform.IOS -> if (dev.dockside.device.ios.Devicectl.isPhysical(device)) dev.dockside.device.ios.Devicectl.isInstalled(device, appId) else Simctl.isInstalled(device.id, appId)
        DevicePlatform.ANDROID -> DeviceManager.getInstance(ctx).android.adbFor(device)?.isInstalled(appId) == true
    }

    /** Runs the build; returns the built artifact path for custom builds, null when the CLI installed it. */
    private suspend fun build(app: RnProject, mode: BuildMode, device: DeviceDescriptor, port: Int, cache: BuildCache): String? {
        val commands = NodeCommands(ctx, app)
        val settings = ctx.settings.state
        val flavor = FlavorService.getInstance(ctx).current()
        val env = mapOf("CI" to "1", "RCT_METRO_PORT" to port.toString(), "EXPO_NO_TELEMETRY" to "1") +
            dev.dockside.device.android.Adb.ENV + flavor?.env.orEmpty()
        val ios = device.platform == DevicePlatform.IOS
        val serial = if (ios) null else DeviceManager.getInstance(ctx).android.adbFor(device)?.serial
        val expo = app.expoVersion != null && mode != BuildMode.REACT_NATIVE_CLI && mode != BuildMode.CUSTOM
        val prebuilt = expo && isGeneratedNativeDir(app, if (ios) "ios" else "android")
        if (prebuilt) {
            // `expo run` only generates a missing native folder; with an existing one it links new
            // modules but leaves app config changes (permissions, plugins, Info.plist) out. Native
            // code is being rebuilt anyway, so regenerate it from the config first.
            // Another flavour's native folder keeps its IDs and files (config plugins skip what is already
            // there): generate it from scratch, as `expo prebuild --clean` in the app's own scripts does.
            val clean = flavor != null && cache.prebuiltFlavor(device.platform) != flavor.name
            val prebuild = commands.script(commands.expoCli, *listOfNotNull("prebuild", "--platform", if (ios) "ios" else "android", "--no-install", "--clean".takeIf { clean }).toTypedArray(), env = env)
            val prebuildOutput = StringBuilder()
            if (runProcess(prebuild, prebuildOutput, RunLog.start(ctx, "build", prebuild.commandLineString)) != 0) {
                lastBuildOutput = synchronized(prebuildOutput) { prebuildOutput.takeLast(4000).toString() }
                throw IllegalStateException("expo prebuild failed for ${device.platform.displayName}. See the Build output or ${RunLog.fileFor(ctx, "build").path}.")
            }
        }
        val warning = if (ios) sceneWarning(app) else null
        val line: CommandLine = when (mode) {
            // Expo rejects --port with --no-bundler; RCT_METRO_PORT carries the port into the build, and
            // the launch step points the app at the bundler anyway.
            BuildMode.EXPO, BuildMode.AUTO -> if (ios) {
                commands.script(commands.expoCli, "run:ios", "--device", nativeId(device), "--no-bundler", env = env)
            } else {
                val adb = DeviceManager.getInstance(ctx).android.adbFor(device)
                // A suffix added in build.gradle (by a flavour's config plugin) is unknown to Expo CLI, which
                // would look for the app without it after installing: tell it the installed ID.
                val appIdArgs = AppIdentityResolver.androidSuffixedId(app.root)?.let { listOf("--app-id", it) }.orEmpty()
                commands.script(commands.expoCli, *(listOf("run:android", "--device", adb?.expoDeviceName() ?: serial ?: device.id, "--no-bundler") + appIdArgs).toTypedArray(), env = env)
            }
            BuildMode.REACT_NATIVE_CLI -> if (ios) {
                commands.script(commands.reactNativeCli, "run-ios", "--udid", nativeId(device), "--no-packager", "--port", port.toString(), env = env)
            } else {
                commands.script(commands.reactNativeCli, "run-android", "--deviceId", serial ?: device.id, "--no-packager", "--port", port.toString(), env = env)
            }
            BuildMode.CUSTOM -> {
                val custom = if (ios) settings.customIosBuild else settings.customAndroidBuild
                if (custom.isBlank()) throw IllegalStateException("No custom ${device.platform.displayName} build command is set.")
                commands.shell(custom, env + mapOf("DOCKSIDE_DEVICE_ID" to device.id))
            }
        }
        val output = StringBuilder()
        val log = if (prebuilt) RunLog.next(ctx, "build", line.commandLineString) else RunLog.start(ctx, "build", line.commandLineString)
        val exit = runProcess(line, output, log, warning)
        if (exit != 0) {
            val tail = synchronized(output) { output.takeLast(4000).toString() }
            docksideLog().warn("Build failed: ${line.commandLineString}\n$tail")
            lastBuildOutput = tail
            throw IllegalStateException("The ${device.platform.displayName} build failed (exit code $exit). See the Build output or ${log.file.path}.")
        }
        if (expo) cache.recordPrebuild(device.platform, flavor?.name.orEmpty())
        return if (mode == BuildMode.CUSTOM) {
            output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
                ?: throw IllegalStateException("The custom build command did not print the app path.")
        } else {
            null
        }
    }

    /** The warning an iOS build starts with: an app without the scene life cycle, built with Xcode 27 or later, won't launch. */
    private suspend fun sceneWarning(app: RnProject): String? {
        val files = dev.dockside.release.AppFiles(app.root)
        if (!files.hasIos || dev.dockside.release.SceneLifecycle.adoption(files) != null) return null
        val xcode = dev.dockside.release.SceneLifecycle.xcodeMajor() ?: return null
        if (xcode < dev.dockside.release.SceneLifecycle.REQUIRED_FROM_XCODE) return null
        val text = "Warning: this app doesn't use the UIScene life cycle, and apps built with Xcode $xcode " +
            "don't launch without it (it may close as soon as it opens). ${dev.dockside.release.SceneLifecycle.advice(files)}\n" +
            "See ${dev.dockside.release.SceneLifecycle.TECH_NOTE}"
        docksideLog().warn(text)
        return text
    }

    /**
     * Whether `ios`/`android` is generated by `expo prebuild` (Continuous Native Generation) rather
     * than maintained by hand: the folder is listed in the app's .gitignore.
     */
    private fun isGeneratedNativeDir(app: RnProject, dir: String): Boolean {
        if (!java.io.File(app.root, dir).isDirectory) return false
        val ignored = java.io.File(app.root, ".gitignore").takeIf { it.isFile }?.readLines().orEmpty()
            .map { it.trim().trimEnd('/') }
        return ignored.any { it == dir || it == "/$dir" }
    }

    /** Runs [line] in the Build tab; its whole output (stdout and stderr, after [preface]) also goes to [log]. */
    private suspend fun runProcess(line: CommandLine, stdout: StringBuilder, log: RunLog, preface: String? = null): Int {
        // Stopped softly (SIGINT to the tree), as IntelliJ's killable handlers stop a build.
        val handler = line.process(stopSoftly = true).also { it.preface = preface }
        val done = CompletableDeferred<Int>()
        handler.addListener(object : ManagedProcess.Listener {
            override fun onOutput(stream: ManagedProcess.Stream, text: String) {
                if (stream != ManagedProcess.Stream.SYSTEM) log.append(text)
                if (stream == ManagedProcess.Stream.STDOUT) synchronized(stdout) { stdout.append(text) }
            }

            override fun onExit(exitCode: Int) {
                log.close(exitCode)
                done.complete(exitCode)
            }
        })
        try {
            withContext(Dispatchers.IO) { handler.start() }
        } catch (e: Exception) {
            log.append("Could not start: ${e.message}\n")
            log.close(null)
            throw e
        }
        _buildProcess.value = handler
        try {
            return done.await()
        } catch (e: CancellationException) {
            handler.stop()
            throw e
        }
    }

    private suspend fun install(device: DeviceDescriptor, path: String) {
        _state.value = RunState.Working("Installing…")
        when (device.platform) {
            DevicePlatform.IOS -> if (dev.dockside.device.ios.Devicectl.isPhysical(device)) dev.dockside.device.ios.Devicectl.install(device, path) else Simctl.install(device.id, path)
            DevicePlatform.ANDROID -> DeviceManager.getInstance(ctx).android.adbFor(device)?.install(path)
        }
    }

    /** When Dockside last launched the app (wall clock, ms), for the startup timing; 0 before. */
    @Volatile var launchedAt: Long = 0
        private set

    private val launches = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** When Dockside last launched the app on the device [id], 0 before. */
    fun launchedAt(id: String): Long = launches[id] ?: 0

    /** Starts the app with [given], or with what it was last started with, once [before] is done. */
    private suspend fun launch(device: DeviceDescriptor, appId: String, port: Int, given: LaunchArguments?, before: suspend () -> Unit = {}) = starting.withLock {
        val arguments = given ?: arguments
        before()
        launchedAt = 0
        try {
            start(device, appId, port, arguments)
        } catch (e: dev.dockside.util.Cli.CliException) {
            // Its message is the whole command, with what may be a secret in the arguments.
            if (arguments.values.isEmpty()) throw e
            throw IllegalStateException("Could not start $appId on ${device.name} (exit code ${e.result.exitCode}).")
        }
        this.arguments = arguments
        if (launchedAt > 0) launches[device.id] = launchedAt
    }

    private suspend fun start(device: DeviceDescriptor, appId: String, port: Int, arguments: LaunchArguments) {
        when (device.platform) {
            DevicePlatform.IOS -> if (dev.dockside.device.ios.Devicectl.isPhysical(device)) {
                // A device reaches the bundler at this Mac's address on the network. The bundler was checked
                // there when it started; an address that changed since (another network) is checked again.
                val metro = MetroService.getInstance(ctx)
                val host = dev.dockside.device.ios.Devicectl.macAddress()
                    ?: throw IllegalStateException("This Mac has no local network address, so ${device.name} cannot reach the bundler. Connect the Mac to the same Wi-Fi as the device.")
                if (host != metro.deviceHost && metro.probe(port, host) == null) {
                    throw IllegalStateException("The bundler does not answer at $host:$port, where ${device.name} looks for it. Run the app again.")
                }
                launchedAt = System.currentTimeMillis()
                dev.dockside.device.ios.Devicectl.launch(device, appId, listOf("-RCT_jsLocation", "$host:$port", "-RCT_packager_scheme", scheme(port)) + arguments.ios(), devClientUrl(host, port))
            } else {
                // Point the app at our bundler even if it was built for another port: as a launch
                // argument (it takes precedence over stored preferences) and in the app's own
                // preferences, so relaunching it from the home screen keeps working.
                // The scheme is stored too, so a bundler that stopped using TLS is not looked for over HTTPS.
                runCatching {
                    Simctl.writeAppDefault(device.id, appId, "RCT_jsLocation", "-string", "127.0.0.1:$port")
                    Simctl.writeAppDefault(device.id, appId, "RCT_packager_scheme", "-string", scheme(port))
                }.onFailure { docksideLog().info("Could not store the bundler location", it) }
                dev.dockside.device.ios.SimHelper.setKeyboard(device.id)
                when (Simctl.exposeApps(device.id)) {
                    Simctl.Exposure.ON -> {}
                    Simctl.Exposure.TURNED_ON -> docksideLog().info("Turned on what lets the apps on ${device.name} tell what they show")
                    Simctl.Exposure.OFF -> docksideLog().warn("The apps on ${device.name} are kept from telling what they show, and it could not be turned on")
                }
                launchedAt = System.currentTimeMillis()
                Simctl.launch(device.id, appId, listOf("-RCT_jsLocation", "127.0.0.1:$port", "-RCT_packager_scheme", scheme(port)) + arguments.ios())
                devClientUrl("127.0.0.1", port)?.let { url -> runCatching { Simctl.openUrl(device.id, url) }.onFailure { docksideLog().info("Could not open $url", it) } }
            }
            DevicePlatform.ANDROID -> {
                // First, as it refuses what Android cannot take.
                val extras = arguments.android()
                val adb = DeviceManager.getInstance(ctx).android.adbFor(device) ?: return
                adb.reverse(port)
                // Builds made for the default port still reach our bundler.
                if (port != 8081) adb.reverse(8081, port)
                // Android 17+ asks before an app may reach the local network, which includes the dev
                // server; grant it to the debug build up front (fails harmlessly on older Android).
                adb.shell("pm", "grant", appId, "android.permission.ACCESS_LOCAL_NETWORK")
                // The app looks for the bundler at the computer's 10.0.2.2:<built-in port>; point it at
                // ours through the forwarded port instead.
                adb.shell("am", "force-stop", appId)
                dev.dockside.settings.AndroidFingerprint.unlock(adb)
                if (!adb.setDebugHttpHost(appId, "localhost:$port")) docksideLog().info("Could not set the bundler location of $appId")
                launchedAt = System.currentTimeMillis()
                // A development build opens on the bundler from its link; it must start from that link (a link
                // delivered to a launcher that is still starting is ignored), so no plain launch before it.
                val url = devClientUrl("localhost", port)
                // The exception's message is the whole command, with what may be a secret in the arguments.
                if (url == null || runCatching { adb.openUrl(url, appId, extras) }.onFailure { docksideLog().info("Could not open $url", it.takeIf { extras.isEmpty() }) }.isFailure) {
                    adb.launch(appId, extras)
                }
            }
        }
    }

    /**
     * A development build (expo-dev-client) opens on its launcher, which looks for bundlers on the
     * default ports only: its `exp+<slug>://expo-development-client/?url=` link opens the app on ours.
     */
    private fun devClientUrl(host: String, port: Int): String? {
        val app = app?.takeIf { it.devClient } ?: return null
        val slug = identity?.slug ?: return null
        return devClientUrl(slug, MetroHttp.base(port, host), expoMajor(app))
    }

    /** What React Native's `RCTBundleURLProvider` reads from `RCT_packager_scheme`: `https` for a bundler with TLS. */
    private fun scheme(port: Int): String = if (MetroHttp.isSecure(port)) "https" else "http"

    /**
     * Quits the launched app and starts it again, pointed at the running bundler (for settings the
     * app reads only when it starts, such as the layout direction), with the [arguments] it had unless
     * others are given. False when nothing is launched.
     */
    suspend fun relaunch(arguments: LaunchArguments? = null): Boolean {
        val launched = _state.value as? RunState.Launched ?: return false
        val appId = launched.appId ?: return false
        val port = MetroService.getInstance(ctx).port ?: return false
        withContext(Dispatchers.IO) {
            launch(launched.device, appId, port, arguments) {
                if (launched.device.platform == DevicePlatform.IOS && !dev.dockside.device.ios.Devicectl.isPhysical(launched.device)) runCatching { Simctl.terminate(launched.device.id, appId) }
            }
        }
        return true
    }

    /** The id the platform's tools know the device by (a physical iPhone's UDID, an Android phone's serial). */
    private fun nativeId(device: DeviceDescriptor): String = device.id.removePrefix(dev.dockside.device.ios.Devicectl.PREFIX).removePrefix(dev.dockside.device.android.AndroidDeviceProvider.PHONE)

    /** Reloads JavaScript in the running app. */
    fun reload(): Job = scope.launch(Dispatchers.IO) { MetroService.getInstance(ctx).broadcast("reload") }

    fun openDevMenu(): Job = scope.launch(Dispatchers.IO) { MetroService.getInstance(ctx).broadcast("devMenu") }

    companion object : ServiceKey<AppRunner>(::AppRunner) {
        /**
         * The link that opens a development build on the bundler at [hostPort]. The legacy form works on every
         * SDK. From SDK 58 the launcher also reads `__expo_*` parameters: skip the first-launch onboarding (which
         * marks it done), and, for this launch only, hide the floating Tools button and keep the dev menu closed
         * at start, so they stay out of screenshots, audits and taps. Opened from the home screen, the app
         * shows them again.
         * (Expo's docs: develop/development-builds/development-workflows, "Using launch URLs in automation".)
         */
        internal fun devClientUrl(slug: String, bundler: String, expoMajor: Int?): String {
            val url = "exp+$slug://expo-development-client/?url=" + java.net.URLEncoder.encode(bundler, Charsets.UTF_8)
            return if (expoMajor != null && expoMajor >= 58) "$url&__expo_disable_onboarding=1&__expo_disable_fab=1&__expo_disable_auto_launch=1" else url
        }

        /**
         * The installed Expo SDK's major version (the nearest `node_modules/expo`: the app's own, else one hoisted to
         * a folder above it, as in a monorepo), else the one package.json asks for when its range fixes one major.
         */
        internal fun expoMajor(app: RnProject): Int? {
            val installed = generateSequence(app.root) { it.parentFile }
                .map { java.io.File(it, "node_modules/expo/package.json") }.firstOrNull { it.isFile }
                ?.let { runCatching { Regex(""""version"\s*:\s*"(\d+)""").find(it.readText())?.groupValues?.get(1)?.toInt() }.getOrNull() }
            return installed ?: app.expoVersion?.let(::declaredMajor)
        }

        /**
         * The major of a version range that fixes one (`58.0.1`, `~58.0.26`, `^59.0.0-preview.3`, `58.x`), else null:
         * compound ranges (`>=57 <59`), open ones (`>=57`, `*`), tags, and git, file or link specs don't say which SDK
         * is installed.
         */
        internal fun declaredMajor(spec: String): Int? =
            Regex("""^\s*[~^]?=?\s*v?(\d+)(\.(\d+|[xX*])){0,2}(-[0-9A-Za-z.-]+)?\s*$""").find(spec)?.groupValues?.get(1)?.toIntOrNull()

    }
}
