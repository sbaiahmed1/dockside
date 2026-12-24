package dev.dockside.device

import dev.dockside.core.host.DocksideContext
import dev.dockside.device.android.Adb
import dev.dockside.device.android.AdbShell.Companion.quote
import dev.dockside.device.ios.Devicectl
import dev.dockside.util.Cli
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Puts files of this Mac on a device, where the app's photo and document pickers find them. */
object SendFiles {
    class NotSent(message: String) : Exception(message)

    /** One at a time: simctl adds one after the other anyway. */
    private val sending = Mutex()

    /** What is on the device now: its [name] there, and the [place] it is in. Or [failed], why it is not. */
    internal class Sent(val name: String, val place: String, val failed: String? = null)

    /** Answers with where they went, for people: "Added cat.png to Photos." When some could not be sent, the others are, and [NotSent] says which. */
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
        if (sent.any { it.failed != null }) throw NotSent(summary(sent))
        summary(sent)
    }

    /** What [action] answers, or that [file] could not be sent, so that the next one still is. */
    private suspend fun each(file: File, action: suspend () -> Sent): Sent = try {
        if (!file.canRead()) throw NotSent("${file.name} cannot be read.")
        action()
    } catch (e: NotSent) {
        Sent(file.name, "", e.message)
    } catch (e: IOException) {
        Sent(file.name, "", "${file.name} could not be copied: ${e.message ?: e.javaClass.simpleName}")
    }

    /** Photos, videos and contacts go where iOS keeps them, the rest, and what it refuses, to On My iPhone (or iPad) in the Files app. */
    private suspend fun toSimulator(udid: String, files: List<File>): List<Sent> {
        // One by one: at a broken picture simctl crashes, and leaves out what comes after it.
        val refused = together(files.filter { kind(it.name) != Kind.OTHER })
            .filterNot { Cli.run(listOf("xcrun", "simctl", "addmedia", udid) + it.map(File::getPath), 5.minutes).ok }.flatten()
        val others = files.filter { kind(it.name) == Kind.OTHER || it in refused }
        val copied = HashMap<File, Sent>()
        if (others.isNotEmpty()) try {
            val groups = Cli.run("xcrun", "simctl", "get_app_container", udid, FILES_APP, "groups")
            val shared = groups.stdout.lineSequence().map { it.split('\t') }.firstOrNull { it.first() == LOCAL_FILES }?.getOrNull(1)
                ?: throw NotSent("this simulator has no Files app to put it in.")
            val folder = Files.createDirectories(Path.of(shared.trim(), "File Provider Storage"))
            for (file in others) copied[file] = each(file) { Sent(copyBeside(file, folder), "Files") }
        } catch (e: NotSent) {
            for (file in others) copied[file] = Sent(file.name, "", "${file.name} could not be copied: ${e.message}")
        }
        return files.map { file ->
            copied[file] ?: Sent(file.name, if (kind(file.name) == Kind.CONTACT) "Contacts" else "Photos")
        }
    }

    /** Copies [file] into [folder] under the first name that is free as it is copied, which it answers with. */
    internal fun copyBeside(file: File, folder: Path): String = names(file.name).first {
        try {
            Files.copy(file.toPath(), folder.resolve(it))
            true
        } catch (_: FileAlreadyExistsException) {
            false
        }
    }

    private suspend fun toAndroid(adb: Adb, files: List<File>): List<Sent> {
        val index = (adb.sdkLevel() ?: 0) >= 30
        return files.map { file -> each(file) {
            val folder = when (kind(file.name)) {
                Kind.PHOTO -> "Pictures"
                Kind.VIDEO -> "Movies"
                else -> "Download"
            }
            val name = reserve(adb, folder, file.name)
            val path = "/sdcard/$folder/$name"
            var arrived = false
            try {
                val pushed = adb.run("push", file.path, path, timeout = 10.minutes)
                if (!pushed.ok) throw NotSent("${file.name} could not be copied: ${(pushed.stderr + pushed.stdout).trim().take(500)}")
                arrived = true
            } finally {
                // Its place, or a part of it.
                if (!arrived) withContext(NonCancellable) { adb.shell("rm -f ${quote(path)}") }
            }
            // Android's pickers list what it has indexed.
            val indexed = if (index) isIndexed(adb.shell("content call --uri content://media/ --method scan_file --arg ${quote(path)}").stdout)
            else scanned(adb, path)
            Sent(name, if (indexed) folder else "$folder (Android did not index it: the app's pickers may show it only after the device restarts)")
        } }
    }

    /**
     * Makes an empty file in [folder] under the first name that is free, and answers with that name. The device does it in
     * one step, so nothing there is overwritten: not what another program sends meanwhile, nor a file whose name differs
     * in capitals only, which on /sdcard is the same.
     */
    private suspend fun reserve(adb: Adb, folder: String, name: String): String {
        // Known again when adb had lost the answer and asked twice.
        val mark = "Dockside ${UUID.randomUUID()}"
        for (free in names(name)) {
            val path = quote("/sdcard/$folder/$free")
            val said = adb.shell("mkdir -p /sdcard/$folder; if (set -C; echo '$mark' > $path); then echo made; elif [ \"\$(head -c ${mark.length} $path 2>/dev/null)\" = '$mark' ]; then echo made; elif [ -e $path ]; then echo taken; fi")
            when (said.stdout.trim()) {
                "made" -> return free
                "taken" -> continue
                else -> throw NotSent("$name could not be copied to $folder: ${(said.stderr + said.stdout).trim().take(500).ifEmpty { "adb failed" }}")
            }
        }
        error("there is always another name")
    }

    /** Before Android 11 a file is indexed some time after it was asked for, if at all. */
    private suspend fun scanned(adb: Adb, path: String): Boolean {
        adb.shell("am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", quote(Path.of(path).toUri().toString()))
        val real = adb.shell("readlink -f ${quote(path)}").stdout.trim()
        val query = "content query --uri content://media/external/file --projection _id --where ${quote("_data='${real.replace("'", "''")}'")}"
        return withTimeoutOrNull(5.seconds) {
            while ("_id=" !in adb.shell(query).stdout) delay(300)
            true
        } == true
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

    /** [name], then `name 2.pdf` and so on. */
    internal fun names(name: String): Sequence<String> {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return sequenceOf(name) + generateSequence(2) { it + 1 }.map { "${name.substring(0, dot)} $it${name.substring(dot)}" }
    }

    internal fun summary(sent: List<Sent>): String {
        val (there, failed) = sent.partition { it.failed == null }
        val added = there.groupBy({ it.place }, { it.name })
            .map { (place, names) -> (if (names.size <= 3) names.joinToString() else "${names.size} files") + " to $place" }.joinToString("; ")
        return (listOfNotNull(if (there.isEmpty()) null else "Added $added.") + failed.map { it.failed!!.trimEnd('.') + "." }).joinToString(" ")
    }

    private const val FILES_APP = "com.apple.DocumentsApp"
    private const val LOCAL_FILES = "group.com.apple.FileProvider.LocalStorage"
}
