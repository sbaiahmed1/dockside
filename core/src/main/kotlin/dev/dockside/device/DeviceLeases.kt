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
    private val program: Program = Program.of(ProcessHandle.current()),
    private val alive: (Program) -> Boolean = { p -> ProcessHandle.of(p.pid).map { it.isAlive && Program.of(it) == p }.orElse(false) },
) {
    /** A running program: its number is given to another once it ends, so when it [started] is part of it. */
    @Serializable
    data class Program(val pid: Long, val started: Long) {
        companion object {
            fun of(process: ProcessHandle) = Program(process.pid(), process.info().startInstant().map { it.toEpochMilli() }.orElse(0))
        }
    }

    /** [session] holds the device under [name] until [until], and for as long as [running] of its tools run in [program]. */
    @Serializable
    data class Lease(val session: String, val name: String, val program: Program, val until: Long, val running: Int) {
        /** Seconds until it ends if its agent does nothing more; null while a tool runs. */
        fun secondsLeft(now: Long): Long? = if (running > 0) null else ((until - now + 999) / 1000).coerceAtLeast(1)
    }

    /** The device that another agent has, and its lease. */
    class Held(val device: String, val lease: Lease)

    /** Takes all of [devices] for a tool of [session], or none: null, or the first that another agent has. */
    fun begin(devices: List<String>, session: String, name: String): Held? = locked {
        val held = devices.associateWith(::read)
        held.forEach { (device, lease) -> if (lease != null && lease.session != session) return@locked Held(device, lease) }
        val written = mutableListOf<String>()
        try {
            held.forEach { (device, lease) ->
                write(device, Lease(session, name, program, now() + IDLE_MS, (if (lease?.program == program) lease.running else 0) + 1))
                written += device
            }
        } catch (e: java.io.IOException) {
            // All or none, also when the disk is full half way.
            for (device in written) runCatching { held[device]?.let { write(device, it) } ?: file(device).delete() }
            throw e
        }
        null
    }

    /** A tool of [session] on [device] has ended. Unless it is to [keep] it for its next one, the device is free once no other of its tools runs. */
    fun end(device: String, session: String, keep: Boolean = true) {
        locked {
            val held = read(device)?.takeIf { it.session == session && it.program == program } ?: return@locked null
            val running = (held.running - 1).coerceAtLeast(0)
            if (!keep && running == 0) file(device).delete()
            else write(device, held.copy(until = now() + IDLE_MS, running = running))
        }
    }

    /** The agent that has [device] now, unless it is [session]. */
    fun heldByOther(device: String, session: String): Lease? = locked { read(device)?.takeIf { it.session != session } }

    private fun file(device: String) = File(dir, device.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    private fun read(device: String): Lease? {
        val lease = file(device).takeIf { it.isFile }?.let { runCatching { json.decodeFromString<Lease>(it.readText()) }.getOrNull() } ?: return null
        return lease.takeIf { alive(it.program) && (it.running > 0 || it.until > now()) }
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
