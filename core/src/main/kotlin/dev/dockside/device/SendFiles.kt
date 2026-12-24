package dev.dockside.device

import dev.dockside.core.host.DocksideContext
import dev.dockside.device.android.Adb
import dev.dockside.device.android.AdbShell.Companion.quote
import dev.dockside.device.ios.Devicectl
import dev.dockside.util.Cli
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes

/** Puts files of this Mac on a device, where the app's photo and document pickers find them. */
object SendFiles {
    class NotSent(message: String) : Exception(message)

    /** One at a time: two that look for a free name at once would find the same one. */
    private val sending = Mutex()

    /** Answers with where they went, for people: "Added cat.png to Photos." */
    suspend fun send(ctx: DocksideContext, device: DeviceDescriptor, files: List<File>): String = withContext(Dispatchers.IO) {
        if (files.isEmpty()) throw NotSent("No files were given.")
        files.firstOrNull { !it.isFile }?.let { throw NotSent(if (it.isDirectory) "${it.name} is a folder: send the files in it." else "There is no file ${it.path}.") }
        if (Devicectl.isPhysical(device)) throw NotSent("Apple's tools can't add files to a physical iPhone: use AirDrop.")
        val sent = sending.withLock {
            if (device.platform == DevicePlatform.ANDROID) {
                toAndroid(DeviceManager.getInstance(ctx).android.adbFor(device) ?: throw NotSent("${device.name} is not connected."), files)
            } else {
                toSimulator(device.id, files)
            }
        }
        summary(sent)
    }

    /** Photos, videos and contacts go where iOS keeps them, the rest, and what it refuses, to On My iPhone in the Files app. */
    private suspend fun toSimulator(udid: String, files: List<File>): List<Pair<File, String>> {
        // One by one: at a broken picture simctl crashes, and leaves out what comes after it.
        val refused = together(files.filter { kind(it.name) != Kind.OTHER })
            .filterNot { Cli.run(listOf("xcrun", "simctl", "addmedia", udid) + it.map(File::getPath), 5.minutes).ok }.flatten()
        val others = files.filter { kind(it.name) == Kind.OTHER || it in refused }
        if (others.isNotEmpty()) {
            val groups = Cli.run("xcrun", "simctl", "get_app_container", udid, FILES_APP, "groups")
            val shared = groups.stdout.lineSequence().map { it.split('\t') }.firstOrNull { it.first() == LOCAL_FILES }?.getOrNull(1)
                ?: throw NotSent("This simulator has no Files app to put ${others.joinToString { it.name }} in.")
            val folder = Files.createDirectories(Path.of(shared.trim(), "File Provider Storage"))
            for (file in others) Files.copy(file.toPath(), folder.resolve(freeName(file.name) { Files.exists(folder.resolve(it)) }))
        }
        return files.map { file ->
            file to when {
                file in others -> "Files, On My iPhone"
                kind(file.name) == Kind.CONTACT -> "Contacts"
                else -> "Photos"
            }
        }
    }

    private suspend fun toAndroid(adb: Adb, files: List<File>): List<Pair<File, String>> {
        val index = (adb.sdkLevel() ?: 0) >= 30
        return files.map { file ->
            val folder = when (kind(file.name)) {
                Kind.PHOTO -> "Pictures"
                Kind.VIDEO -> "Movies"
                else -> "Download"
            }
            val there = adb.shell("ls", "-a", "/sdcard/$folder").stdout.lines().toSet()
            val path = "/sdcard/$folder/${freeName(file.name) { it in there }}"
            val pushed = adb.run("push", file.path, path, timeout = 10.minutes)
            if (!pushed.ok) throw NotSent("${file.name} could not be copied: ${(pushed.stderr + pushed.stdout).trim().take(500)}")
            // Android's pickers list what it has indexed.
            val indexed = if (index) isIndexed(adb.shell("content call --uri content://media/ --method scan_file --arg ${quote(path)}").stdout)
            else adb.shell("am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", quote(Path.of(path).toUri().toString())).ok
            file to if (indexed) folder else "$folder (Android did not index it: the app's pickers may show it only after the device restarts)"
        }
    }

    /** From what `scan_file` answers: the file's link in the index, or null. How the link is printed depends on the Android version. */
    internal fun isIndexed(answer: String) = "STREAM=" in answer && "STREAM=null" !in answer

    /** Each file alone, but the photo and the video of a live photo, which have one name. */
    internal fun together(files: List<File>): List<List<File>> = files.groupBy { it.nameWithoutExtension }.values.flatMap { named ->
        if (named.size == 2 && named.map { kind(it.name) }.toSet() == setOf(Kind.PHOTO, Kind.VIDEO)) listOf(named) else named.map(::listOf)
    }

    internal enum class Kind { PHOTO, VIDEO, CONTACT, OTHER }

    internal fun kind(name: String): Kind = when (name.substringAfterLast('.', "").lowercase()) {
        "png", "jpg", "jpeg", "heic", "heif", "gif", "webp", "tif", "tiff", "bmp", "dng", "avif" -> Kind.PHOTO
        "mov", "mp4", "m4v", "webm", "3gp", "mkv" -> Kind.VIDEO
        "vcf" -> Kind.CONTACT
        else -> Kind.OTHER
    }

    /** [name], or `name 2.pdf` and so on while that is [taken]: nothing on the device is overwritten. */
    internal fun freeName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return generateSequence(2) { it + 1 }.map { "${name.substring(0, dot)} $it${name.substring(dot)}" }.first { !taken(it) }
    }

    internal fun summary(sent: List<Pair<File, String>>): String = "Added " + sent.groupBy({ it.second }, { it.first.name })
        .map { (place, names) -> (if (names.size <= 3) names.joinToString() else "${names.size} files") + " to $place" }.joinToString("; ") + "."

    private const val FILES_APP = "com.apple.DocumentsApp"
    private const val LOCAL_FILES = "group.com.apple.FileProvider.LocalStorage"
}
