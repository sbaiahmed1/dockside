package dev.dockside.device.android

import com.intellij.openapi.util.SystemInfo
import java.io.File

/** A running emulator as advertised in its `pid_<pid>.ini` discovery file. */
data class RunningEmulator(
    val pid: Long,
    val avdName: String,
    val grpcPort: Int?,
    val grpcToken: String?,
    val usesJwt: Boolean,
    val consolePort: Int?,
) {
    val serial: String? get() = consolePort?.let { "emulator-$it" }
}

/** Reads the emulator discovery directory (`.../avd/running`). */
object RunningEmulators {
    fun discoveryDir(env: Map<String, String> = System.getenv()): File {
        val home = System.getProperty("user.home")
        return when {
            SystemInfo.isMac -> File(home, "Library/Caches/TemporaryItems/avd/running")
            env["XDG_RUNTIME_DIR"] != null -> File(env["XDG_RUNTIME_DIR"], "avd/running")
            else -> File(System.getProperty("java.io.tmpdir"), "avd/running")
        }
    }

    fun list(dir: File = discoveryDir()): List<RunningEmulator> {
        val files = dir.listFiles { f -> f.name.startsWith("pid_") && f.name.endsWith(".ini") } ?: return emptyList()
        return files.mapNotNull { file ->
            val pid = file.name.removePrefix("pid_").removeSuffix(".ini").toLongOrNull() ?: return@mapNotNull null
            if (ProcessHandle.of(pid).map { it.isAlive }.orElse(false) != true) return@mapNotNull null
            parse(pid, AvdReader.parseIni(file))
        }
    }

    fun parse(pid: Long, ini: Map<String, String>): RunningEmulator? {
        // `avd.id` is the AVD's file name (what `-avd` takes); `avd.name` is its display name.
        val avd = ini["avd.id"] ?: ini["avd.name"] ?: return null
        return RunningEmulator(
            pid = pid,
            avdName = avd,
            grpcPort = ini["grpc.port"]?.toIntOrNull(),
            grpcToken = ini["grpc.token"]?.takeIf { it.isNotBlank() },
            usesJwt = ini.containsKey("grpc.jwks"),
            consolePort = ini["port.serial"]?.toIntOrNull(),
        )
    }
}
