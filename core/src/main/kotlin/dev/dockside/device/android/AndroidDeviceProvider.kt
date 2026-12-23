package dev.dockside.device.android

import dev.dockside.core.host.docksideLog
import dev.dockside.device.BaseDeviceSession
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.device.DeviceProvider
import dev.dockside.device.DeviceSession
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.SessionCapabilities
import dev.dockside.device.TouchEvent
import dev.dockside.util.Cli
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class AndroidDeviceProvider internal constructor(private val locate: () -> AndroidSdk?) : DeviceProvider {
    constructor() : this({ AndroidSdk.locate() })

    companion object {
        /** Device ids of phones: "phone:" and the adb serial. */
        const val PHONE = "phone:"

        /** Tests: drive emulators like phones (adb screencap and input). */
        val FORCE_ADB: Boolean get() = System.getProperty("dockside.forceAdbSession") == "true"
    }

    override val platform = DevicePlatform.ANDROID

    @Volatile private var found: AndroidSdk? = null

    /** Looked for again until there is one: it may be installed while the editor is open. */
    private val sdk: AndroidSdk? get() = found ?: locate()?.also { found = it }

    override suspend fun unavailableReason(): String? {
        val sdk = sdk ?: return "Android SDK not found. Set ANDROID_HOME."
        if (!sdk.emulator.canExecute()) return "Android emulator is not installed in ${sdk.root}."
        return null
    }

    override suspend fun list(): List<DeviceDescriptor> {
        val sdk = sdk ?: return emptyList()
        val names = Cli.run(sdk.emulator.path, "-list-avds", timeout = 20.seconds).stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("INFO") && !it.contains(' ') }
        val running = RunningEmulators.list().map { it.avdName }.toSet()
        val avdHome = AndroidSdk.avdHome()
        return phones(sdk) + names.map { name ->
            val info = AvdReader.read(avdHome, name)
            DeviceDescriptor(
                id = name,
                name = info.displayName,
                platform = DevicePlatform.ANDROID,
                osVersion = info.apiLevel?.let { "API $it" } ?: "Android",
                running = name in running,
            )
        }.sortedWith(compareByDescending<DeviceDescriptor> { it.running }.thenBy { it.name })
    }

    /** Phones on USB or Wi-Fi (adb devices that are not emulators), ready to use. */
    private suspend fun phones(sdk: AndroidSdk): List<DeviceDescriptor> =
        Cli.run(listOf(sdk.adb.path, "devices", "-l"), 15.seconds, env = Adb.ENV).stdout.lines().drop(1).mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            val serial = parts.firstOrNull()?.takeIf { it.isNotEmpty() && !it.startsWith("emulator-") } ?: return@mapNotNull null
            if (parts.getOrNull(1) != "device" && !FORCE_ADB) return@mapNotNull null
            val model = parts.firstOrNull { it.startsWith("model:") }?.removePrefix("model:")?.replace('_', ' ') ?: serial
            DeviceDescriptor(id = PHONE + serial, name = model, platform = DevicePlatform.ANDROID, osVersion = "Android device", running = true)
        }

    override suspend fun boot(device: DeviceDescriptor): DeviceDescriptor {
        if (device.id.startsWith(PHONE)) return device
        val sdk = sdk ?: error("Android SDK not found")
        val emulator = RunningEmulators.list().firstOrNull { it.avdName == device.id } ?: launch(sdk, device.id)
        val serial = emulator.serial ?: error("Emulator for ${device.id} did not report its console port")
        val adb = Adb(sdk, serial)
        withTimeout(5.minutes) {
            while (!adb.isBootCompleted()) delay(1000)
        }
        return device.copy(running = true)
    }

    private suspend fun launch(sdk: AndroidSdk, avd: String): RunningEmulator = withContext(Dispatchers.IO) {
        val log = File(System.getProperty("java.io.tmpdir"), "dockside-emulator-$avd.log")
        ProcessBuilder(
            sdk.emulator.path, "-avd", avd,
            // Headless window, frames are pulled over gRPC; token auth so only we (and tools reading the
            // discovery file) can connect.
            "-qt-hide-window", "-grpc-use-token", "-no-boot-anim",
        )
            .redirectErrorStream(true)
            .redirectOutput(log)
            // The emulator runs adb itself and may start the adb server.
            .also { it.environment().putAll(Adb.ENV) }
            .start()
        docksideLog().info("Launched emulator $avd, log: $log")
        withTimeout(2.minutes) {
            var found: RunningEmulator? = null
            while (found == null) {
                found = RunningEmulators.list().firstOrNull { it.avdName == avd && it.grpcPort != null }
                if (found == null) delay(500)
            }
            found
        }
    }

    override suspend fun shutdown(device: DeviceDescriptor) {
        if (device.id.startsWith(PHONE)) return
        val sdk = sdk ?: return
        val emulator = RunningEmulators.list().firstOrNull { it.avdName == device.id } ?: return
        emulator.serial?.let { Adb(sdk, it).run("emu", "kill") }
        // `emu kill` returns before the emulator exits: wait, so a refresh right after lists it as stopped.
        withTimeoutOrNull(30.seconds) {
            while (ProcessHandle.of(emulator.pid).map { it.isAlive }.orElse(false)) delay(250)
        }
    }

    override fun openSession(device: DeviceDescriptor, scope: CoroutineScope): DeviceSession {
        val sdk = sdk
        if (sdk != null && device.id.startsWith(PHONE)) return AdbSession(device, scope, Adb(sdk, device.id.removePrefix(PHONE)))
        // For tests: an emulator through the phone path.
        if (sdk != null && FORCE_ADB) RunningEmulators.list().firstOrNull { it.avdName == device.id }?.serial?.let { return AdbSession(device, scope, Adb(sdk, it)) }
        val emulator = RunningEmulators.list().firstOrNull { it.avdName == device.id }
        if (sdk == null || emulator == null) return UnavailableSession(device, scope, "${device.name} is not running.")
        if (emulator.grpcToken == null && emulator.usesJwt) {
            return UnavailableSession(
                device, scope,
                "${device.name} was started by another tool with JWT-protected gRPC. Close it and start it from Dockside.",
            )
        }
        return EmulatorGrpcSession(device, scope, emulator, emulator.serial?.let { Adb(sdk, it) })
    }

    fun adbFor(device: DeviceDescriptor): Adb? {
        val sdk = sdk ?: return null
        if (device.id.startsWith(PHONE)) return Adb(sdk, device.id.removePrefix(PHONE))
        val serial = RunningEmulators.list().firstOrNull { it.avdName == device.id }?.serial ?: return null
        return Adb(sdk, serial)
    }
}

/** A session that only reports why it cannot stream. */
class UnavailableSession(device: DeviceDescriptor, scope: CoroutineScope, private val reason: String) :
    BaseDeviceSession(device, scope) {
    override val capabilities = SessionCapabilities(false, false, false, emptySet(), "unavailable")
    override suspend fun start() = fail(reason)
    override suspend fun touch(event: TouchEvent) {}
    override suspend fun key(input: KeyInput) {}
    override suspend fun button(button: HardwareButton) {}
    override suspend fun rotate(orientation: Orientation) {}
}
