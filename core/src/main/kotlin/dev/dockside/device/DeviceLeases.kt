package dev.dockside.device

import dev.dockside.core.host.docksideLog
import dev.dockside.core.mcp.McpInstanceFile
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Which agent is using a device, so that two of them do not tap on one screen. An agent holds the device it drives
 * while a tool runs and for [IDLE_MS] after its last one. The person at the editor is never held back.
 *
 * Kept in `~/.dockside/leases/<device>.json`, one lock for all, because WebStorm and VS Code can show the same
 * device. A lease whose program has ended is over.
 */
class DeviceLeases internal constructor(
    private val dir: File = File(System.getProperty("user.home"), ".dockside/leases"),
    private val now: () -> Long = System::currentTimeMillis,
    private val pid: Long = ProcessHandle.current().pid(),
    private val alive: (Long) -> Boolean = { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) },
) {
    /** [session] holds the device under [name] until [until], and for as long as [running] of its tools run in the program [pid]. */
    @Serializable
    data class Lease(val session: String, val name: String, val pid: Long, val until: Long, val running: Int) {
        /** Seconds until it ends if its agent does nothing more; null while a tool runs. */
        fun secondsLeft(now: Long): Long? = if (running > 0) null else ((until - now + 999) / 1000).coerceAtLeast(1)
    }

    /** Takes [device] for a tool of [session]. The lease of another agent that has it, or null when it was free and is now this one's. */
    fun begin(device: String, session: String, name: String): Lease? = locked {
        val held = read(device)
        if (held != null && held.session != session) return@locked held
        val running = if (held?.pid == pid) held.running else 0
        write(device, Lease(session, name, pid, now() + IDLE_MS, running + 1))
        null
    }

    /** A tool of [session] on [device] has ended. */
    fun end(device: String, session: String) {
        locked {
            val held = read(device)?.takeIf { it.session == session && it.pid == pid }
            if (held != null) write(device, held.copy(until = now() + IDLE_MS, running = (held.running - 1).coerceAtLeast(0)))
        }
    }

    /** [session] is done with [device], such as when it went on to another. */
    fun release(device: String, session: String) {
        locked { if (read(device)?.session == session) file(device).delete() }
    }

    /** The agent that has [device] now, unless it is [session]. */
    fun heldByOther(device: String, session: String): Lease? = locked { read(device)?.takeIf { it.session != session } }

    private fun file(device: String) = File(dir, device.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    private fun read(device: String): Lease? {
        val lease = file(device).takeIf { it.isFile }?.let { runCatching { json.decodeFromString<Lease>(it.readText()) }.getOrNull() } ?: return null
        return lease.takeIf { alive(it.pid) && (it.running > 0 || it.until > now()) }
    }

    private fun write(device: String, lease: Lease) = McpInstanceFile.writePrivately(file(device), json.encodeToString(Lease.serializer(), lease))

    /** One at a time, in this program and in others. Without the file (a full disk, a read-only home) no device is held. */
    private fun <T> locked(action: () -> T?): T? = synchronized(LOCK) {
        try {
            dir.mkdirs()
            RandomAccessFile(File(dir, ".lock"), "rw").use { file -> file.channel.lock().use { action() } }
        } catch (e: java.io.IOException) {
            docksideLog().info("Could not read or write a device's lease", e)
            null
        }
    }

    companion object {
        /** How long an agent keeps a device after its last tool: long enough to think, short enough for the next agent to wait. */
        const val IDLE_MS = 60_000L
        private val LOCK = Any()
        private val json = Json { ignoreUnknownKeys = true }
    }
}
