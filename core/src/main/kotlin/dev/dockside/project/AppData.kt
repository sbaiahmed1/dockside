package dev.dockside.project

import dev.dockside.core.host.DocksideContext
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.ios.Devicectl
import dev.dockside.util.Cli
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Empties what an app stored on a device, as if it had just been installed. */
object AppData {
    class NotCleared(message: String) : Exception(message)

    /**
     * Quits [appId] and empties its data: files, preferences, databases, caches. On Android its permissions and keystore
     * keys go too. On a simulator what it keeps in the keychain stays, as it does when an app is deleted; [keychain]
     * empties that, which can be done for all apps of the simulator only. Answers why the keychain could not be emptied,
     * the data being gone by then; null when all went well.
     */
    suspend fun clear(ctx: DocksideContext, device: DeviceDescriptor, appId: String, keychain: Boolean): String? = withContext(Dispatchers.IO) {
        when {
            device.platform == DevicePlatform.ANDROID -> {
                val adb = DeviceManager.getInstance(ctx).android.adbFor(device) ?: throw NotCleared("${device.name} is not connected.")
                // Without a user it is the first one's data, whoever uses the device: the app is started for the current one.
                val user = adb.shell("am", "get-current-user").stdout.trim().takeIf { it.toIntOrNull() != null }
                val result = adb.shell("pm", "clear", *(user?.let { arrayOf("--user", it) } ?: emptyArray()), appId)
                if ("Success" !in result.stdout) throw NotCleared("${device.name} did not clear $appId: ${(result.stdout + result.stderr).trim().ifEmpty { "is it installed?" }}")
                null
            }
            Devicectl.isPhysical(device) -> throw NotCleared("The data of an app on an iPhone or iPad cannot be cleared from the Mac: delete the app there and run it again.")
            else -> clearSimulator(device, appId, keychain)
        }
    }

    private suspend fun clearSimulator(device: DeviceDescriptor, appId: String, keychain: Boolean): String? {
        val container = Cli.run("xcrun", "simctl", "get_app_container", device.id, appId, "data").stdout.trim()
        if (container.isEmpty()) throw NotCleared("$appId is not installed on ${device.name}.")
        val folder = Path.of(container)
        if (!isAppData(folder, device.id)) throw NotCleared("$container does not look like the data of an app, so nothing was deleted.")
        // Still running, it would write its data again.
        val quit = Cli.run("xcrun", "simctl", "terminate", device.id, appId)
        if (!done(quit, "found nothing to terminate")) throw NotCleared("$appId could not be stopped, so nothing was deleted: ${quit.stderr.trim()}")
        // The simulator's preferences service keeps a copy, and would write it back over the deleted file.
        val preferences = Cli.run("xcrun", "simctl", "spawn", device.id, "defaults", "delete", "$container/Library/Preferences/$appId")
        if (!done(preferences, "not found")) throw NotCleared("The preferences of $appId could not be cleared, so nothing else was: ${preferences.stderr.trim()}")
        empty(folder)
        if (!keychain) return null
        val reset = Cli.run("xcrun", "simctl", "keychain", device.id, "reset")
        return if (reset.ok) null else reset.stderr.trim().ifEmpty { "simctl failed" }
    }

    /** Whether it worked, or there was nothing to do, which [nothing] says. */
    internal fun done(result: Cli.Result, nothing: String) = result.ok || nothing in result.stderr + result.stdout

    private val SIMULATORS = Path.of(System.getProperty("user.home"), "Library/Developer/CoreSimulator/Devices")

    /** Whether it is the folder of an app of that simulator, among the [simulators] of this Mac (a folder that may be a link to another disk). */
    internal fun isAppData(folder: Path, udid: String, simulators: Path = SIMULATORS): Boolean = folder == folder.normalize() && !Files.isSymbolicLink(folder) &&
        listOfNotNull(simulators, runCatching { simulators.toRealPath() }.getOrNull()).any { folder.parent == it.resolve("$udid/data/Containers/Data/Application") }

    /** Deletes what is in the app's folders, not the folders that iOS makes for every app. A link is deleted, not followed. */
    internal fun empty(container: Path) {
        for (name in listOf("Documents", "Library", "tmp")) container.resolve(name).also(::unlink).let(::children).forEach { child ->
            if (name == "Library" && child.fileName.toString() in KEPT && Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) children(child).forEach(::delete) else delete(child)
        }
    }

    /** A link in place of one of the app's folders becomes an empty folder. */
    private fun unlink(folder: Path) {
        if (!Files.isSymbolicLink(folder)) return
        Files.delete(folder)
        Files.createDirectory(folder)
    }

    private val KEPT = setOf("Caches", "Preferences")

    private fun children(folder: Path): List<Path> =
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) emptyList() else Files.newDirectoryStream(folder).use { it.toList() }

    private fun delete(path: Path) {
        children(path).forEach(::delete)
        Files.deleteIfExists(path)
    }
}
