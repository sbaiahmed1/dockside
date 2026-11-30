package dev.dockside.device.android

import com.intellij.openapi.util.SystemInfo
import java.io.File

/** Locates the Android SDK and the AVD home. */
class AndroidSdk(val root: File) {
    val adb: File get() = File(root, "platform-tools/adb")
    val emulator: File get() = File(root, "emulator/emulator")

    companion object {
        fun locate(env: Map<String, String> = System.getenv()): AndroidSdk? {
            val home = System.getProperty("user.home")
            val candidates = listOfNotNull(
                env["ANDROID_HOME"],
                env["ANDROID_SDK_ROOT"],
                if (SystemInfo.isMac) "$home/Library/Android/sdk" else null,
                if (SystemInfo.isLinux) "$home/Android/Sdk" else null,
            )
            return candidates.map(::File).firstOrNull { File(it, "platform-tools").isDirectory }?.let(::AndroidSdk)
        }

        fun avdHome(env: Map<String, String> = System.getenv()): File {
            env["ANDROID_AVD_HOME"]?.let { return File(it) }
            val userHome = env["ANDROID_USER_HOME"] ?: env["ANDROID_SDK_HOME"]?.let { "$it/.android" }
            return File(userHome ?: "${System.getProperty("user.home")}/.android", "avd")
        }
    }
}

/** Static AVD metadata read from `<avd>/<name>.ini` and its `config.ini`. */
data class AvdInfo(val name: String, val displayName: String, val apiLevel: String?)

object AvdReader {
    fun read(avdHome: File, name: String): AvdInfo {
        val top = parseIni(File(avdHome, "$name.ini"))
        val dir = top["path"]?.let(::File)?.takeIf { it.isDirectory } ?: File(avdHome, "$name.avd")
        val config = parseIni(File(dir, "config.ini"))
        val api = top["target"]?.substringAfter("android-", "")?.takeIf { it.isNotEmpty() }
            ?: config["image.sysdir.1"]?.let { Regex("""android-([\w.]+)""").find(it)?.groupValues?.get(1) }
        return AvdInfo(name, config["avd.ini.displayname"] ?: name.replace('_', ' '), api)
    }

    fun parseIni(file: File): Map<String, String> {
        if (!file.isFile) return emptyMap()
        return parseIni(file.readText())
    }

    fun parseIni(text: String): Map<String, String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
}
