package dev.dockside.crash

import dev.dockside.cdp.CdpClient
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.NoticeAction
import dev.dockside.core.host.NoticeLevel
import dev.dockside.core.host.ServiceKey
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * The app's crashes on the device: iOS crash reports (written on the Mac for simulators) and Android's
 * Java and native crashes (the system's dropbox). Each crash keeps the crashing thread, with frames
 * that point into the project linked to their file. When the app stops answering after a launch, a
 * new crash is announced.
 */
class CrashService(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    data class Frame(val text: String, val file: String? = null, val line: Int? = null, val ours: Boolean = false)

    data class Crash(
        val id: String,
        val time: ZonedDateTime,
        val platform: DevicePlatform,
        /** "SIGSEGV", "java.lang.IllegalStateException"… */
        val title: String,
        /** Why: the exception's message, the abort message, or who sent the signal. */
        val reason: String?,
        val frames: List<Frame>,
        val raw: String,
    )

    private val _crashes = MutableStateFlow<List<Crash>>(emptyList())
    val crashes: StateFlow<List<Crash>> = _crashes.asStateFlow()

    private val seen = mutableSetOf<String>()

    /** Crashes already announced, so a crash is announced once. */
    private val announced = mutableSetOf<String>()

    init {
        // The app stopped answering while it was running: look for a crash.
        scope.launch {
            var wasConnected = false
            RuntimeBridge.getInstance(ctx).state.collect { state ->
                val connected = state is BridgeState.Connected
                if (wasConnected && !connected && AppRunner.getInstance(ctx).state.value is RunState.Launched) scope.launch { lookForCrash() }
                wasConnected = connected
            }
        }
    }

    /**
     * Reads the device a few times after the app stopped answering: iOS writes its report some seconds after the crash
     * (more when the Mac is busy), Android's dropbox at once. Announces the first crash since the launch, if any.
     */
    private suspend fun lookForCrash() {
        val since = AppRunner.getInstance(ctx).launchedAt - 1000
        delay(FIRST_LOOK_MS)
        repeat(LOOKS) { i ->
            if (i > 0) delay(LOOK_EVERY_MS)
            runCatching { refresh() }
            val crash = crashes.value.firstOrNull { it.time.toInstant().toEpochMilli() >= since && synchronized(announced) { it.id !in announced } }
            if (crash != null) {
                if (synchronized(announced) { announced.add(crash.id) }) announce(crash)
                return
            }
        }
    }

    /** Reads the device's crashes of the app again; returns the ones not seen before, newest first. */
    suspend fun refresh(): List<Crash> = withContext(Dispatchers.IO) {
        val device = DeviceManager.getInstance(ctx).selected.value ?: return@withContext emptyList()
        val identity = AppRunner.getInstance(ctx).identity
        val root = ctx.root?.path?.let(::File)
        val list = when (device.platform) {
            DevicePlatform.IOS -> iosCrashes(device, identity?.iosBundleId ?: return@withContext emptyList(), root)
            DevicePlatform.ANDROID -> androidCrashes(device, identity?.androidPackage ?: return@withContext emptyList())
        }.sortedByDescending { it.time }
        val fresh = list.filter { seen.add(it.id) }
        _crashes.value = list
        fresh
    }

    private fun iosCrashes(device: DeviceDescriptor, bundleId: String, root: File?): List<Crash> {
        val dir = File(System.getProperty("user.home"), "Library/Logs/DiagnosticReports")
        return dir.listFiles { f -> f.extension == "ips" }.orEmpty()
            .sortedByDescending { it.lastModified() }.take(200)
            .mapNotNull { f -> runCatching { parseIps(f.readText(), bundleId, device.id, root, f.name) }.getOrNull() }
    }

    private suspend fun androidCrashes(device: DeviceDescriptor, pkg: String): List<Crash> {
        val adb = DeviceManager.getInstance(ctx).android.adbFor(device) ?: return emptyList()
        // One tag per call: dumpsys dropbox prints nothing when given several.
        val text = buildString {
            for (tag in listOf("data_app_crash", "data_app_native_crash")) appendLine(adb.shell("dumpsys", "dropbox", "--print", tag).stdout)
        }
        return parseDropbox(text, pkg).map { crash -> crash.copy(frames = crash.frames.map(::linkJava)) }
    }

    /** A Java frame "at com.x.Y.m(Y.kt:12)" linked to that file in the project (by name and package). */
    private fun linkJava(frame: Frame): Frame {
        val m = JAVA_FRAME.find(frame.text) ?: return frame
        val (qualified, fileName, line) = m.destructured
        val packagePath = qualified.substringBeforeLast('.').substringBeforeLast('.').replace('.', '/')
        val match = nativeSources()[fileName]?.firstOrNull { it.contains("/$packagePath/") } ?: return frame
        return frame.copy(file = match, line = line.toIntOrNull(), ours = "/node_modules/" !in match)
    }

    private var sources: Pair<File, Map<String, List<String>>>? = null

    /** The app's Java and Kotlin sources by file name: its android folder and its native modules', read once. */
    private fun nativeSources(): Map<String, List<String>> {
        val root = (AppRunner.getInstance(ctx).app ?: dev.dockside.project.RnProjectDetector.detect(ctx))?.root ?: return emptyMap()
        sources?.takeIf { it.first == root }?.let { return it.second }
        val modules = File(root, "node_modules").listFiles().orEmpty().flatMap { if (it.name.startsWith("@")) it.listFiles().orEmpty().toList() else listOf(it) }
        val folders = listOf(File(root, "android")) + modules.map { File(it, "android") }
        val found = folders.filter { it.isDirectory }.asSequence()
            .flatMap { dir -> dir.walkTopDown().onEnter { it.name != "build" && !it.name.startsWith(".") } }
            .filter { it.isFile && (it.extension == "java" || it.extension == "kt") }
            .groupBy({ it.name }, { it.path })
        sources = root to found
        return found
    }

    private fun announce(crash: Crash) {
        val name = AppRunner.getInstance(ctx).app?.name ?: "The app"
        ctx.notifier.notify(
            "$name crashed",
            "${crash.title}${crash.reason?.let { ": ${it.take(160)}" }.orEmpty()}",
            NoticeLevel.ERROR,
            listOf(NoticeAction("Show Crash") { ctx.ui.showTab("Crashes") }),
        )
    }

    companion object : ServiceKey<CrashService>(::CrashService) {
        /** A crash is looked for 2 s after the app stopped answering, then every 2 s, for about 30 s. */
        private const val FIRST_LOOK_MS = 2000L
        private const val LOOK_EVERY_MS = 2000L
        private const val LOOKS = 15


        private val JAVA_FRAME = Regex("""at ([\w$.]+)\(([\w$]+\.(?:java|kt)):(\d+)\)""")
        private val IPS_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss[.SSSS][.SS][.SSS] Z")

        /** An iOS crash report (.ips: a JSON header line, then the JSON report) of [bundleId] on simulator [deviceId], or null. */
        fun parseIps(text: String, bundleId: String, deviceId: String?, projectRoot: File?, name: String): Crash? {
            val header = CdpClient.json.parseToJsonElement(text.substringBefore('\n')).jsonObject
            if (header.str("bundleID") != bundleId) return null
            val body = CdpClient.json.parseToJsonElement(text.substringAfter('\n')).jsonObject
            // Simulator apps run from CoreSimulator/Devices/<udid>/…
            if (deviceId != null && body.str("procPath")?.contains("/Devices/$deviceId/") == false) return null
            val time = runCatching { ZonedDateTime.parse(body.str("captureTime") ?: header.str("timestamp"), IPS_TIME) }.getOrElse { ZonedDateTime.now() }
            val exception = body["exception"] as? JsonObject
            val termination = body["termination"] as? JsonObject
            val signal = exception?.str("signal")
            val type = exception?.str("type")
            val images = (body["usedImages"] as? JsonArray).orEmpty().map { (it as? JsonObject)?.str("name") }
            val process = body.str("procName") ?: header.str("name")
            // An Objective-C exception (RCTFatal for a JS error in release builds) or an abort message.
            val asi = (body["asi"] as? JsonObject)?.values?.flatMap { (it as? JsonArray).orEmpty() }?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val exceptionReason = (body["exceptionReason"] as? JsonObject)?.let { it.str("composed_message") ?: it.str("reason") }
            val byProc = termination?.str("byProc")
            val reason = exceptionReason ?: asi.firstOrNull()
                ?: termination?.str("indicator")?.let { indicator -> if (byProc != null) "$indicator (sent by $byProc)" else indicator }
            fun frames(list: JsonArray?): List<Frame> = list.orEmpty().mapNotNull { e ->
                val f = e as? JsonObject ?: return@mapNotNull null
                val image = f["imageIndex"]?.let { (it as? JsonPrimitive)?.intOrNull }?.let { images.getOrNull(it) } ?: "?"
                val symbol = f.str("symbol") ?: "0x" + ((f["imageOffset"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.toString(16) ?: "?")
                val file = f.str("sourceFile")?.takeIf { path -> projectRoot != null && path.startsWith(projectRoot.path) && File(path).isFile }
                val line = (f["sourceLine"] as? JsonPrimitive)?.intOrNull
                Frame("$image  $symbol" + (f.str("sourceFile")?.let { " (${File(it).name}${line?.let { ":$it" }.orEmpty()})" }.orEmpty()), file, line, ours = file != null || image == process)
            }
            val crashed = (body["threads"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.firstOrNull { (it["triggered"] as? JsonPrimitive)?.contentOrNull == "true" }
            // For an exception, where it was thrown matters more than where it ended.
            val frames = frames(body["lastExceptionBacktrace"] as? JsonArray).ifEmpty { frames(crashed?.get("frames") as? JsonArray) }
            val title = listOfNotNull(
                (body["exceptionReason"] as? JsonObject)?.str("name"),
                signal,
                type?.takeIf { signal == null },
            ).firstOrNull() ?: "Crash"
            return Crash(name, time, DevicePlatform.IOS, title, reason, frames, text)
        }

        /** Android's dropbox entries (data_app_crash, data_app_native_crash) of package [pkg]. */
        fun parseDropbox(text: String, pkg: String): List<Crash> {
            val entry = Regex("""^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (data_app_(?:native_)?crash) \(text, \d+ bytes\)$""", RegexOption.MULTILINE)
            val heads = entry.findAll(text).toList()
            return heads.mapIndexedNotNull { i, head ->
                val bodyText = text.substring(head.range.last + 1, heads.getOrNull(i + 1)?.range?.first ?: text.length).trim('\n')
                val (stamp, tag) = head.destructured
                val native = tag == "data_app_native_crash"
                val ours = if (native) ">>> $pkg <<<" in bodyText else Regex("""^Process: ${Regex.escape(pkg)}$""", RegexOption.MULTILINE).containsMatchIn(bodyText)
                if (!ours) return@mapIndexedNotNull null
                val time = LocalDateTime.parse(stamp, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).atZone(ZoneId.systemDefault())
                if (native) {
                    val signal = Regex("""signal \d+ \((\w+)\), code [^\n]*""").find(bodyText)
                    val abort = Regex("""Abort message: '([^']*)'""").find(bodyText)?.groupValues?.get(1)
                    val sender = signal?.value?.let { Regex("""SI_USER from pid (\d+)""").find(it) }?.groupValues?.get(1)
                    // The crashing thread's backtrace comes first.
                    val frames = bodyText.substringAfter("backtrace:", "").lineSequence().drop(1)
                        .takeWhile { it.trimStart().startsWith("#") }
                        .map { Frame(it.trim().replace(Regex("""\s*\(BuildId: \w+\)"""), "")) }.toList()
                    Crash("$stamp $tag", time, DevicePlatform.ANDROID, signal?.groupValues?.get(1) ?: "Native crash",
                        abort ?: sender?.let { "sent by process $it" }, frames, bodyText)
                } else {
                    // Headers, a blank line, then the stack trace.
                    val trace = bodyText.substringAfter("\n\n", bodyText).trim()
                    val first = trace.lineSequence().firstOrNull().orEmpty()
                    // The cause is the most useful part: "Caused by: …" last in the trace.
                    val cause = trace.lineSequence().lastOrNull { it.startsWith("Caused by: ") }?.removePrefix("Caused by: ")
                    val headline = cause ?: first
                    val frames = trace.lineSequence().drop(1).filter { it.trimStart().startsWith("at ") || it.startsWith("Caused by: ") }
                        .map { Frame(it.trim()) }.toList()
                    Crash("$stamp $tag", time, DevicePlatform.ANDROID, headline.substringBefore(':').trim(), headline.substringAfter(':', "").trim().ifEmpty { null }, frames, bodyText)
                }
            }
        }

        private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
        private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this?.toList() ?: emptyList()
    }
}
