package dev.dockside.device

import dev.dockside.core.host.docksideLog
import dev.dockside.core.mcp.McpInstanceFile
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Which agent is using a device, so that two of them do not tap on one screen. An agent holds the device it drives
 * while a tool runs and for [IDLE_MS] after its last one. The person at the editor is never held back.
 *
 * What this program's own agents hold is kept in memory. `~/.dockside/leases/<device>.json`, with one lock for all,
 * tells the other programs, because WebStorm and VS Code can show the same device; each has its own [Claim] there, and
 * one whose program has ended is over. A file that cannot be written is tried again, and holds nobody back meanwhile.
 */
class DeviceLeases internal constructor(
    private val dir: File = File(System.getProperty("user.home"), ".dockside/leases"),
    private val now: () -> Long = System::currentTimeMillis,
    private val program: Program = Program.of(ProcessHandle.current()),
    private val alive: (Program) -> Boolean = { p -> ProcessHandle.of(p.pid).map { it.isAlive && Program.of(it) == p }.orElse(false) },
    private val retryMs: Long = 5_000,
) {
    /** A running program: its number is given to another once it ends, so when it [started] is part of it. */
    @Serializable
    data class Program(val pid: Long, val started: Long) {
        companion object {
            fun of(process: ProcessHandle) = Program(process.pid(), process.info().startInstant().map { it.toEpochMilli() }.orElse(0))
        }
    }

    /** What the agent does from one [program]: it has the device until [until], and for as long as [running] of its tools run. */
    @Serializable
    data class Claim(val program: Program, val until: Long, val running: Int)

    /** [session] holds the device under [name], from each program that has one of the [claims]. */
    @Serializable
    data class Lease(val session: String, val name: String, val claims: List<Claim>) {
        val running: Int get() = claims.sumOf { it.running }

        /** Seconds until it ends if its agent does nothing more; null while a tool runs. */
        fun secondsLeft(now: Long): Long? = if (running > 0) null else ((claims.maxOf { it.until } - now + 999) / 1000).coerceAtLeast(1)
    }

    /** Another agent has [device]. */
    class InUse(val device: String, val lease: Lease) : Exception()

    /** What this program's agent [session] has of a device. */
    private class Mine(val session: String, val name: String, var until: Long, var running: Int)

    private val mine = HashMap<String, Mine>()
    /** The devices whose file does not say yet what [mine] does. */
    private val unsaved = LinkedHashSet<String>()
    private var tries = 0

    /** A running tool's hold on its devices, in its coroutine so that a tool that runs others can go on to another device with them. */
    inner class Hold internal constructor(private val session: String, private val name: String, devices: List<String>) : AbstractCoroutineContextElement(Key) {
        private val held = LinkedHashSet(devices)

        /** The tool has ended. Its agent keeps the devices for its next one, except those [free], if no other of its tools runs there. */
        fun end(free: Set<String> = emptySet()) = locked { files ->
            for (device in held) leave(device, session, keep = device !in free, files)
            held.clear()
        }

        /** The tool goes on with [device], which its agent has, and no longer with the others. */
        fun moveTo(device: String) = locked { files ->
            if (device !in held) take(device, session, name, files)
            for (other in held) if (other != device) leave(other, session, keep = false, files)
            held.clear()
            held += device
        }
    }

    /** Takes all of [devices] for a tool of [session], or none: throws [InUse] with the first that another agent has. */
    fun begin(devices: List<String>, session: String, name: String): Hold = locked { files ->
        for (device in devices) read(device, files)?.let { if (it.session != session) throw InUse(device, it) }
        for (device in devices) take(device, session, name, files)
        Hold(session, name, devices)
    }

    /** The agent that has [device] now, unless it is [session]. */
    fun heldByOther(device: String, session: String): Lease? = locked { files -> read(device, files)?.takeIf { it.session != session } }

    private fun take(device: String, session: String, name: String, files: Boolean) {
        val running = mine[device]?.takeIf { it.session == session }?.running ?: 0
        mine[device] = Mine(session, name, now() + IDLE_MS, running + 1)
        save(device, files)
    }

    private fun leave(device: String, session: String, keep: Boolean, files: Boolean) {
        val own = mine[device]?.takeIf { it.session == session } ?: return
        own.running = (own.running - 1).coerceAtLeast(0)
        own.until = if (keep || own.running > 0) now() + IDLE_MS else 0
        save(device, files)
    }

    /** Every byte of the id that a file's name may not have is escaped, so that two devices never share a file. */
    private fun file(device: String) = File(dir, URLEncoder.encode(device, Charsets.UTF_8) + ".json")

    /** Who has [device]: what this program knows of its own, and what the file says of the others. */
    private fun read(device: String, files: Boolean): Lease? {
        val saved = file(device).takeIf { files && it.isFile }?.let { runCatching { json.decodeFromString<Lease>(it.readText()) }.getOrNull() }
        val others = saved?.claims.orEmpty().filter { it.program != program && (it.running > 0 || it.until > now()) && alive(it.program) }
        val own = mine[device]?.takeIf { it.running > 0 || it.until > now() }
        // Another agent has it although this one's was not over: its file could not be written in time.
        if (own == null || (others.isNotEmpty() && saved!!.session != own.session)) {
            mine.remove(device)
            return if (others.isEmpty()) null else saved!!.copy(claims = others)
        }
        return Lease(own.session, own.name, others + Claim(program, own.until, own.running))
    }

    private fun save(device: String, files: Boolean) {
        try {
            if (!files) throw IOException("no lock")
            val lease = read(device, files = true)
            if (lease != null) McpInstanceFile.writePrivately(file(device), json.encodeToString(Lease.serializer(), lease))
            else if (file(device).exists() && !file(device).delete()) throw IOException("could not delete ${file(device)}")
            unsaved -= device
        } catch (e: IOException) {
            docksideLog().info("Could not write a device's lease", e)
            unsaved += device
        }
    }

    /** One at a time, in this program and in others. [action] is told whether the files can be used. */
    private fun <T> locked(action: (files: Boolean) -> T): T = synchronized(LOCK) {
        val lock = try {
            dir.mkdirs()
            RandomAccessFile(File(dir, ".lock"), "rw").also { file -> try { file.channel.lock() } catch (e: IOException) { file.close(); throw e } }
        } catch (e: IOException) {
            docksideLog().info("Could not lock the devices' leases", e)
            null
        }
        // Closing the file gives the lock back.
        lock.use {
            if (lock != null) for (device in unsaved.toList()) save(device, files = true)
            action(lock != null)
        }.also { if (unsaved.isEmpty()) tries = 0 else retrySoon() }
    }

    /** Tries again by itself for a while, since the next tool may be long in coming; after that, with the next tool. */
    private fun retrySoon() {
        if (tries >= MAX_TRIES || retrying) return
        tries++
        retrying = true
        CompletableFuture.delayedExecutor(retryMs, TimeUnit.MILLISECONDS).execute { synchronized(LOCK) { retrying = false; locked {} } }
    }
    private var retrying = false

    companion object Key : CoroutineContext.Key<Hold> {
        /** How long an agent keeps a device after its last tool: long enough to think, short enough for the next agent to wait. */
        const val IDLE_MS = 60_000L
        private const val MAX_TRIES = 60
        private val LOCK = Any()
        private val json = Json { ignoreUnknownKeys = true }
    }
}
