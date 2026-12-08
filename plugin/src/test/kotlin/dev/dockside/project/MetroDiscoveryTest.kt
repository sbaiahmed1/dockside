package dev.dockside.project

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import dev.dockside.host.getInstance
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files

/**
 * Several projects open in several IDE windows: each finds its own bundler wherever it runs and
 * never takes another project's. Uses fake bundlers that answer `/status` like Metro.
 */
class MetroDiscoveryTest : BasePlatformTestCase() {
    private val servers = mutableListOf<HttpServer>()

    override fun tearDown() {
        try {
            servers.forEach { it.stop(0) }
        } finally {
            super.tearDown()
        }
    }

    /** A fake bundler for [root] on 127.0.0.1 only, as `expo start --localhost` listens. */
    private fun fakeBundler(port: Int, root: File) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0)
        server.createContext("/status") { exchange ->
            exchange.responseHeaders.add("X-React-Native-Project-Root", root.path)
            val body = "packager-status:running".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        servers += server
    }

    private fun app(root: File) = RnProject(root, ProjectKind.EXPO, "0.88.1", "58.0.0", hasIosDir = false, hasAndroidDir = false)

    /** Free ports high in the range, away from bundlers a developer may be running. */
    private fun freePorts(count: Int): List<Int> = (8181 downTo 8120).filter { port ->
        runCatching { ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true } }.getOrDefault(false)
    }.take(count)

    fun testFindsEachProjectsOwnBundlerAndSkipsPortsOfOthers() {
        val rootA = Files.createTempDirectory("app-a").toFile()
        val rootB = Files.createTempDirectory("app-b").toFile()
        val (portA, portB) = freePorts(2)
        fakeBundler(portA, rootA)
        fakeBundler(portB, rootB)
        val metro = MetroService.getInstance(project)

        // Each project finds its own bundler, whatever port it runs on.
        assertEquals(portA, runBlocking { metro.discover(app(rootA), preferred = 0) })
        assertEquals(portB, runBlocking { metro.discover(app(rootB), preferred = portA) })
        // A project with no bundler running claims none of the others.
        val rootC = Files.createTempDirectory("app-c").toFile()
        assertNull(runBlocking { metro.discover(app(rootC), preferred = portA) })

        // The automatic port is not reused while another project's bundler holds it on 127.0.0.1.
        val chosen = metro.choosePort(preferred = portB)
        assertTrue("chose $chosen", chosen != portA && chosen != portB)
        // And it is kept while free.
        val free = freePorts(1).first()
        assertEquals(free, metro.choosePort(preferred = free))
    }
}
