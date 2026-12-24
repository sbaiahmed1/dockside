package dev.dockside.storage

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.android.Adb
import dev.dockside.device.android.AdbShell.Companion.quote
import dev.dockside.device.ios.Devicectl
import dev.dockside.project.AppData
import dev.dockside.project.AppIdentity
import dev.dockside.project.AppIdentityResolver
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.util.Cli
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The files the app keeps on the device: its documents, caches and temporary files. A simulator's are on this Mac; those
 * of an Android device are read with `run-as`, which debug builds allow. The app need not run. Nothing is changed there.
 */
class AppFiles(private val ctx: DocksideContext) : AutoCloseable {
    /** [path] is relative to the app's data folder, with `/` between names. */
    data class Entry(val path: String, val folder: Boolean, val size: Long, val modifiedMillis: Long) {
        val name: String get() = path.substringAfterLast('/')
    }

    /** The [entries] of a folder. [source] tells whose they are: the device and the app, for [copy] to take a file from the same. */
    class Listing(val source: String, val entries: List<Entry>)

    class Unreadable(message: String) : Exception(message)

    /** Read from the project, which takes a second or two: kept until the top folder is listed again. */
    @Volatile private var identity: AppIdentity? = null

    /** Where files are copied to be looked at. */
    private val opened = lazy { Files.createTempDirectory("dockside-files") }

    /** What is in the folder [path] ("" for the app's data folder): folders first, by name. */
    suspend fun list(path: String = ""): List<Entry> = listing(path).entries

    suspend fun listing(path: String = ""): Listing = withContext(Dispatchers.IO) {
        val folder = clean(path)
        if (folder.isEmpty()) identity = null
        val app = app()
        val found = when (app) {
            is OnMac -> onMac(app.container, folder)
            is OnAndroid -> {
                app.contain(folder)
                val result = app.runAs("find ${quote("./$folder")} -maxdepth 1 -mindepth 1 -exec stat -c ${quote(STAT)} {} +")
                // What the app may not read is left out, as long as something is found.
                if (!result.ok && result.stdout.isBlank()) throw Unreadable(app.why(result, folder))
                parse(result.stdout)
            }
        }
        Listing(app.source, found.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() })))
    }

    /** A place of its own for a copy of the file [path], which nothing else is given. */
    fun place(path: String): File = Files.createTempDirectory(opened.value, "copy").resolve(path.substringAfterLast('/')).toFile()

    /**
     * Copies the file [path] to [target], or to a folder of Dockside's own to look at. Answers with the copy. With [from],
     * the source of the listing it was chosen in, not when another device or app has taken its place.
     */
    suspend fun copy(path: String, target: File? = null, from: String? = null): File = withContext(Dispatchers.IO) {
        val file = clean(path).ifEmpty { throw Unreadable("Name a file.") }
        val app = app()
        if (from != null && from != app.source) throw Unreadable("$file was listed for another device or app. Refresh to see the files of this one.")
        val to = target?.toPath()?.toAbsolutePath() ?: opened.value.resolve(folderOf(app.source)).resolve(file).also { Files.createDirectories(it.parent) }
        // Beside its place first: one that fails halfway leaves what was there.
        val part = to.resolveSibling(".${to.fileName}.${System.nanoTime()}.part")
        try {
            when (app) {
                is OnMac -> inside(app.container, file).let {
                    if (Files.isDirectory(it)) throw Unreadable("$file is a folder.")
                    // Reading a pipe would wait for its writer.
                    if (!Files.isRegularFile(it)) throw Unreadable("$file is no ordinary file.")
                    Files.copy(it, part)
                }
                is OnAndroid -> {
                    app.contain(file)
                    app.checkFile(file)
                    app.cat(file, part)
                }
            }
            Files.move(part, to, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(part)
        }
        // What is changed in the copy does not reach the app.
        if (target == null) to.toFile().setReadOnly()
        to.toFile()
    }

    private sealed interface App {
        val id: String
        val device: DeviceDescriptor
        val source get() = "${device.id}/$id"
    }
    private class OnMac(override val id: String, override val device: DeviceDescriptor, val container: Path) : App
    private class OnAndroid(override val id: String, val adb: Adb, override val device: DeviceDescriptor) : App {
        private fun command(line: String) = "run-as $id $line"
        suspend fun runAs(line: String) = adb.shell(command(line))

        /** A link that leads out of the app's folder is not followed. */
        suspend fun contain(path: String) {
            if (path.isEmpty()) return
            val root = runAs("readlink -f .").stdout.trim()
            // Nothing there: the command after this one says so.
            val real = runAs("readlink -f ${quote("./$path")}").stdout.trimEnd('\n').ifEmpty { return }
            if (!within(root, real)) throw Unreadable("$path is a link to a file that is not the app's.")
        }

        /** Reading a pipe would wait for its writer. */
        suspend fun checkFile(path: String) {
            val kind = runAs("stat -L -c %F ${quote("./$path")}")
            // Nothing there: the command after this one says so.
            if (!kind.ok) return
            if (kind.stdout.trim() == "directory") throw Unreadable("$path is a folder.")
            if (!kind.stdout.startsWith("regular")) throw Unreadable("$path is no ordinary file.")
        }

        /** Straight into the file: it may be larger than the memory there is. */
        suspend fun cat(file: String, to: Path) {
            val errors = Files.createTempFile("dockside", ".err")
            try {
                val process = ProcessBuilder(adb.command("shell", command("cat ${quote("./$file")}")))
                    .redirectOutput(to.toFile()).redirectError(errors.toFile()).apply { environment().putAll(Adb.ENV) }.start()
                try {
                    process.outputStream.close()
                    val exit = runInterruptible { exitOf(process, to.toFile()) } ?: throw Unreadable("${device.name} stopped sending $file.")
                    if (exit != 0) throw Unreadable(why(Cli.Result(exit, ByteArray(0), Files.readString(errors)), file))
                } finally {
                    process.destroyForcibly()
                }
            } finally {
                Files.deleteIfExists(errors)
            }
        }

        fun why(result: Cli.Result, path: String): String {
            val said = (result.stderr + result.stdout).trim()
            return when {
                "not debuggable" in said -> "$id is not a debug build, and Android shows the files of those only."
                "unknown package" in said || "not an application" in said -> "$id is not installed on ${device.name}."
                "No such file" in said -> "The app has no ${path.ifEmpty { "files" }}."
                else -> "Could not read ${path.ifEmpty { "the app's files" }}: ${said.ifEmpty { "adb failed" }}"
            }
        }
    }

    private suspend fun app(): App {
        val devices = DeviceManager.getInstance(ctx)
        val device = devices.selected.value ?: throw Unreadable("No device is selected.")
        // Installed earlier, it has files before Dockside has run it.
        val id = (AppRunner.getInstance(ctx).identity ?: identity ?: RnProjectDetector.detect(ctx)?.let { AppIdentityResolver.resolve(ctx, it) }?.also { identity = it })
            ?.idFor(device.platform) ?: throw Unreadable("Run the app first so its identifier is known.")
        if (device.platform == DevicePlatform.ANDROID) {
            // It comes from the project's files, and goes into commands of the device's shell.
            if (!isPackage(id)) throw Unreadable("$id is no Android package.")
            val adb = devices.android.adbFor(device) ?: throw Unreadable("${device.name} is not connected.")
            return OnAndroid(installed(id, adb.shell("pm", "list", "packages", id).stdout), adb, device)
        }
        if (Devicectl.isPhysical(device)) throw Unreadable("Dockside shows the files of an app on a simulator or on Android, not on a physical iPhone.")
        val container = Cli.run("xcrun", "simctl", "get_app_container", device.id, id, "data").stdout.trim()
        if (container.isEmpty()) throw Unreadable("$id is not installed on ${device.name}.")
        val folder = Path.of(container)
        if (!AppData.isAppData(folder, device.id)) throw Unreadable("$container does not look like the data of an app.")
        return OnMac(id, device, folder)
    }

    override fun close() {
        if (opened.isInitialized()) opened.value.toFile().deleteRecursively()
    }

    companion object : ServiceKey<AppFiles>(::AppFiles) {
        /** Kind, size, time in seconds, path: the path last, as it may hold anything, a new line too; so each starts with [RECORD]. */
        private const val RECORD = '\u001e'
        private const val STAT = "$RECORD%F|%s|%Y|%n"

        /** The name of a folder for [source] alone: no other has it, and it leads nowhere else. */
        internal fun folderOf(source: String) = "of-" + java.net.URLEncoder.encode(source, Charsets.UTF_8)

        internal fun isPackage(id: String) = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*").matches(id)

        /** The package that is there: [id], or the only one with a suffix, as a debug build may have (`.debug`). */
        internal fun installed(id: String, packages: String): String {
            val found = packages.lineSequence().map { it.trim().removePrefix("package:") }.filter { it == id || it.startsWith("$id.") && !it.endsWith(".test") }.toList()
            return if (id in found) id else found.singleOrNull() ?: id
        }

        /** How [process] exits, which writes [output]; null once that has not grown for [still]. */
        internal fun exitOf(process: Process, output: File, still: Duration = 30.seconds): Int? {
            var size = -1L
            while (!process.waitFor(still.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                val now = output.length()
                if (now == size) return null
                size = now
            }
            return process.exitValue()
        }

        internal fun within(root: String, path: String) = root.isNotEmpty() && (path == root || path.startsWith("$root/"))

        /** [path] without a leading or a double slash. One that would leave the app's folder is refused. */
        internal fun clean(path: String): String {
            val names = path.split('/').filter { it.isNotEmpty() && it != "." }
            if (".." in names || '\u0000' in path) throw Unreadable("$path is not a path in the app's folder.")
            return names.joinToString("/")
        }

        internal fun parse(stat: String): List<Entry> = stat.split(RECORD).drop(1).mapNotNull { line ->
            val (kind, size, time, path) = line.removeSuffix("\n").split('|', limit = 4).takeIf { it.size == 4 } ?: return@mapNotNull null
            Entry(clean(path), folder = kind == "directory", size.toLongOrNull() ?: 0, (time.toLongOrNull() ?: 0) * 1000)
        }

        internal fun onMac(container: Path, folder: String): List<Entry> {
            val at = inside(container, folder)
            if (!Files.isDirectory(at)) throw Unreadable("$folder is not a folder.")
            return Files.newDirectoryStream(at).use { children ->
                children.mapNotNull { child ->
                    // iOS keeps its own notes beside the app's folders.
                    if (folder.isEmpty() && (child.fileName.toString().startsWith(".") || child.fileName.toString() == "SystemData")) return@mapNotNull null
                    val at = runCatching { Files.readAttributes(child, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: return@mapNotNull null
                    Entry((if (folder.isEmpty()) "" else "$folder/") + child.fileName, at.isDirectory, at.size(), at.lastModifiedTime().toMillis())
                }
            }
        }

        /** The file on this Mac. A link that leads out of the app's folder is not followed. */
        internal fun inside(container: Path, path: String): Path {
            val root = container.toRealPath()
            val file = runCatching { root.resolve(path).toRealPath() }.getOrNull() ?: throw Unreadable("The app has no $path.")
            if (!file.startsWith(root)) throw Unreadable("$path is a link to a file that is not the app's.")
            return file
        }
    }
}
