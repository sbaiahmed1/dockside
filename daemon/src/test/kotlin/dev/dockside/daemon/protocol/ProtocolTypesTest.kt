package dev.dockside.daemon.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProtocolTypesTest {
    private val generated = TypeScriptTypes.generate()

    @Test
    fun `the types describe requests, reverse requests and events`() {
        assertTrue(generated, "export type Platform = \"ios\" | \"android\";" in generated)
        assertTrue(generated, "  \"device.select\": { params: DeviceId; result: Empty };" in generated)
        assertTrue(generated, "  \"editor.applyEdits\": { params: Edits; result: Applied };" in generated)
        assertTrue(generated, "  \"log/entries\": LogLine[];" in generated)
        assertTrue(generated, "  selected?: Device;" in generated)
        assertTrue(generated, "export type Button = \"home\" | \"back\" | \"appSwitch\"" in generated)
        assertTrue(generated, "export type BuildMode = \"auto\" | \"expo\" | \"reactNativeCli\" | \"custom\";" in generated)
        assertTrue(generated, "  default?: unknown;" in generated)
        assertTrue(generated, "  metroEnv?: Record<string, string>;" in generated)
    }

    @Test
    fun `the extension's copy is up to date`() {
        val path = System.getProperty("dockside.protocolTypes") ?: return
        val file = File(path)
        assertTrue("${file.path} is missing: run ./gradlew :daemon:generateProtocolTypes", file.isFile)
        assertEquals("${file.path} is stale: run ./gradlew :daemon:generateProtocolTypes", generated, file.readText())
    }
}
