package dev.dockside.project

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.InMemoryKeyValueStore
import dev.dockside.core.host.InMemorySecretStore
import dev.dockside.core.host.NodeLocator
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NodeCommandsTest {
    /** npx is run by its path beside the interpreter, as the IDE's own PATH may have no Node (started from the Dock). */
    @Test
    fun testFindsNpxBesideTheInterpreter() {
        val bin = Files.createTempDirectory("node-bin").toFile()
        val node = File(bin, "node").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        val npx = File(bin, "npx").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        val root = Files.createTempDirectory("app").toFile()
        val locator = object : NodeLocator { override fun configuredNode(): String = node.path }
        DocksideContext("NodeCommandsTest", root, InMemoryKeyValueStore(), InMemorySecretStore(), node = locator).use { ctx ->
            val commands = NodeCommands(ctx, RnProject(root, ProjectKind.EXPO, "0.88.1", "58.0.0", hasIosDir = false, hasAndroidDir = false))
            assertEquals(npx.path, commands.bin("npx"))
            assertNull(commands.bin("no-such-dockside-tool"))
        }
        bin.deleteRecursively()
        root.deleteRecursively()
    }
}
