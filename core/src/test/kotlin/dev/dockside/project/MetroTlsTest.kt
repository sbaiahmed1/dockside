package dev.dockside.project

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import dev.dockside.bundle.BundleAnalyzer
import dev.dockside.cdp.InspectorTargets
import dev.dockside.core.testContext
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A bundler with `server.tls` in its Metro configuration answers only HTTPS, with a certificate the JDK does not
 * know (self-signed here, as mkcert's or `openssl req -x509` make). Dockside finds it, learns the scheme and uses it.
 */
class MetroTlsTest {
    private val ctx = testContext("MetroTlsTest")
    private var server: HttpServer? = null

    @After
    fun tearDown() {
        try {
            server?.stop(0)
        } finally {
            ctx.close()
        }
    }

    /** A self-signed key for 127.0.0.1, made with the JDK's own keytool. */
    private fun selfSigned(): SSLContext {
        val dir = Files.createTempDirectory("metro-tls").toFile()
        val store = File(dir, "metro.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "metro", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1,dns:localhost",
            "-keystore", store.path, "-storetype", "PKCS12", "-storepass", "secret", "-keypass", "secret",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "keytool failed: $output" }
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "secret".toCharArray()) } }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "secret".toCharArray()) }
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    private fun freePort(): Int = (8181 downTo 8120).first { port ->
        runCatching { ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true } }.getOrDefault(false)
    }

    private fun tlsBundler(port: Int, root: File) {
        val https = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0)
        https.httpsConfigurator = HttpsConfigurator(selfSigned())
        https.createContext("/status") { exchange ->
            exchange.responseHeaders.add("X-React-Native-Project-Root", root.path)
            val body = "packager-status:running".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        https.createContext("/json/list") { exchange ->
            val body = """[{"id":"1-1","title":"app","description":"dev.example","appId":"dev.example",
                "webSocketDebuggerUrl":"wss://127.0.0.1:$port/inspector/debug?device=1&page=1",
                "reactNative":{"logicalDeviceId":"d1","capabilities":{"nativePageReloads":true}}}]""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        https.start()
        server = https
    }

    private fun plainBundler(port: Int, root: File): HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0).apply {
        createContext("/status") { exchange ->
            exchange.responseHeaders.add("X-React-Native-Project-Root", root.path)
            val body = "packager-status:running".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    @Test
    fun testFindsABundlerThatSpeaksOnlyHttpsAndUsesHttpsAfterwards() {
        val root = Files.createTempDirectory("app-tls").toFile()
        val port = freePort()
        tlsBundler(port, root)
        val metro = MetroService.getInstance(ctx)
        val app = RnProject(root, ProjectKind.EXPO, "0.88.1", "58.0.0", hasIosDir = false, hasAndroidDir = false)

        assertEquals(port, runBlocking { metro.discover(app, preferred = port) })
        assertTrue(MetroHttp.isSecure(port))
        assertEquals("https://127.0.0.1:$port", MetroHttp.base(port))
        assertEquals("wss://127.0.0.1:$port", MetroHttp.socketBase(port))

        val targets = runBlocking { InspectorTargets.list(port) }
        assertEquals(listOf("wss://127.0.0.1:$port/inspector/debug?device=1&page=1"), targets.map { it.webSocketUrl })

        // Bundle analysis reaches it too, however the scheme is written.
        assertEquals("packager-status:running", runBlocking { BundleAnalyzer.fetch("HTTPS://127.0.0.1:$port/status") })

        // Once it stops and a plain bundler answers there, the port is not secure any more.
        server?.stop(0)
        server = plainBundler(port, root)
        assertEquals(port, runBlocking { metro.discover(app, preferred = port) })
        assertFalse(MetroHttp.isSecure(port))
        assertEquals("http://127.0.0.1:$port", MetroHttp.base(port))
    }

    @Test
    fun testTrustsUnknownCertificatesOnlyOnThisMac() {
        assertTrue(MetroHttp.isThisMac("127.0.0.1"))
        assertTrue(MetroHttp.isThisMac("localhost"))
        assertTrue(MetroHttp.isThisMac("[::1]"))
        assertFalse(MetroHttp.isThisMac("8.8.8.8"))
        // A name other than localhost is never looked up, so no DNS answer can make it count as this Mac.
        assertFalse(MetroHttp.isThisMac("metro.example.com"))
        // Names too, though made of digits, hex letters and dots only; and numbers that are no address.
        for (name in listOf("a.de", "cafe.de", "fade", "beef.cc", "127.1", "1.2.3", "256.0.0.1", "127.0.0.1.de", "")) {
            assertFalse(name, MetroHttp.isThisMac(name))
        }
        assertFalse(MetroHttp.isThisMac("[2001:db8::1]"))
        assertFalse(MetroHttp.isThisMac(null))
        assertSame(MetroHttp.clientFor(URI("https://127.0.0.1/")), MetroHttp.clientFor(URI("WSS://localhost/")))
        assertSame(MetroHttp.plain, MetroHttp.clientFor(URI("https://a.de/")))
    }

    @Test
    fun testAsksAgainOverHttpsOnlyWhenAServerTookTheConnection() {
        assertTrue(MetroHttp.mayBeTls(IOException("HTTP/1.1 header parser received no bytes")))
        assertFalse(MetroHttp.mayBeTls(ConnectException("Connection refused")))
        assertFalse(MetroHttp.mayBeTls(java.net.http.HttpTimeoutException("request timed out")))
        assertFalse(MetroHttp.mayBeTls(IllegalStateException()))
    }
}
