package dev.dockside.daemon.protocol

import dev.dockside.daemon.Daemon
import dev.dockside.daemon.DaemonOptions
import dev.dockside.daemon.rpc.MessageReader
import dev.dockside.daemon.rpc.MessageWriter
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.device.HardwareButton
import dev.dockside.device.Orientation
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class RegistryTest {
    private val methodName = Regex("^[a-z][A-Za-z0-9]*\\.[a-z][A-Za-z]*$")
    private val eventName = Regex("^[a-z][A-Za-z0-9]*/[a-z][A-Za-z]*$")

    @Test
    fun `names follow domain dot verb and domain slash event, once each`() {
        (Registry.methods + Registry.reverse).forEach { assertTrue(it.name, methodName.matches(it.name)) }
        Registry.reverse.forEach { assertTrue(it.name, it.name.startsWith("editor.")) }
        Registry.events.forEach { assertTrue(it.name, eventName.matches(it.name)) }
        val all = Registry.methods + Registry.reverse
        assertEquals(all.size, all.map { it.name }.toSet().size)
        assertEquals(Registry.events.size, Registry.events.map { it.name }.toSet().size)
    }

    @Test
    fun `the daemon answers every method of the registry and no other`() {
        val connection = RpcConnection(
            MessageReader(ByteArrayInputStream(ByteArray(0))),
            MessageWriter(ByteArrayOutputStream()),
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        Daemon(connection, DaemonOptions(), CoroutineScope(SupervisorJob())) {}
        assertEquals(Registry.methods.map { it.name }.toSortedSet(), connection.handledMethods.toSortedSet())
    }

    @Test
    fun `the protocol's enums have core's constants`() {
        assertEquals(HardwareButton.entries.map { it.name }, Button.entries.map { it.name })
        assertEquals(Orientation.entries.map { it.name }, Rotation.entries.map { it.name })
        assertEquals(SpecialKey.entries.map { it.name }, Key.entries.map { it.name })
        assertEquals(TouchPhase.entries.map { it.name }, Phase.entries.map { it.name })
        assertEquals(dev.dockside.device.DevicePlatform.entries.map { it.name }, Platform.entries.map { it.name })
        assertEquals(dev.dockside.logs.LogLevel.entries.map { it.name }, LogLevel.entries.map { it.name })
    }
}
