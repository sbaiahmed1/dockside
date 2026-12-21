package dev.dockside.project

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager

/**
 * How to reach Metro: over plain HTTP, or over HTTPS and WSS when the project sets `server.tls` in its Metro
 * configuration (Metro 0.83+, Expo CLI 58+). The scheme is learnt per port by [MetroService.probe]: plain HTTP
 * first, then HTTPS when a server answered but not in plain HTTP.
 *
 * A development server's certificate is usually self-signed or signed by a local CA (mkcert) that the JDK does
 * not know. [clientFor] trusts any certificate, but only for an address of this Mac (loopback or one of its own
 * interfaces), where Metro runs; every other address goes through the JDK's normal checks.
 */
object MetroHttp {
    private val securePorts: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** For plain HTTP and for TLS to addresses other than this Mac's. */
    val plain: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()

    /** For TLS to this Mac's own Metro, whose certificate the JDK cannot check. */
    private val local: HttpClient by lazy {
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustLocal), null) }
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).sslContext(context).build()
    }

    fun clientFor(uri: URI): HttpClient =
        if (uri.scheme?.lowercase() in setOf("https", "wss") && isThisMac(uri.host)) local else plain

    fun isSecure(port: Int): Boolean = port in securePorts

    internal fun remember(port: Int, secure: Boolean) {
        if (secure) securePorts.add(port) else securePorts.remove(port)
    }

    /** `http://host:port` or `https://host:port`, as the bundler on [port] speaks. */
    fun base(port: Int, host: String = "127.0.0.1"): String = "${if (isSecure(port)) "https" else "http"}://$host:$port"

    /** `ws://host:port` or `wss://host:port`. */
    fun socketBase(port: Int, host: String = "127.0.0.1"): String = "${if (isSecure(port)) "wss" else "ws"}://$host:$port"

    /**
     * Whether a failed plain-HTTP request means a server that may speak TLS: it took the connection and then
     * closed it or answered garbage. No server, or none in time, is not worth a second try.
     */
    internal fun mayBeTls(error: Throwable): Boolean =
        error is IOException && error !is ConnectException && error !is HttpConnectTimeoutException && error !is HttpTimeoutException

    internal fun isThisMac(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val name = host.removePrefix("[").removeSuffix("]")
        if (name.equals("localhost", ignoreCase = true)) return true
        // Only literal addresses: a name (`a.de` is one, for all its hex letters) would need a lookup that someone
        // else could answer. getByName reads these two forms without one.
        if (!isIpv4(name) && !IPV6.matches(name)) return false
        return runCatching {
            val address = InetAddress.getByName(name)
            address.isLoopbackAddress || NetworkInterface.getByInetAddress(address) != null
        }.getOrDefault(false)
    }

    private fun isIpv4(text: String): Boolean =
        text.split('.').let { parts -> parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all { it in '0'..'9' } && p.toInt() <= 255 } }

    /** Has a colon, which no host name has. */
    private val IPV6 = Regex("""(?=.*:)[0-9A-Fa-f:.]+""")

    /** Accepts any certificate; [clientFor] uses it only for this Mac's own addresses. */
    private object TrustLocal : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
