package dev.dockside.overlay

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.preview.PreviewService
import dev.dockside.router.RouterService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.imageio.ImageIO

/**
 * The Design overlay: a design (an image file, a picture pasted from the clipboard — Figma's
 * "Copy as PNG" — or a Figma frame) laid over the device, semi-transparent or as the difference
 * between the two. Each design belongs to one screen (a route or a preview) or to every screen,
 * and is kept in .dockside/design so it is there next time.
 */
@Service(Service.Level.PROJECT)
class DesignOverlayService(private val project: Project, private val scope: CoroutineScope) {
    enum class Mode(val label: String) { OVERLAY("Overlay"), DIFFERENCE("Difference") }

    @Serializable
    data class Settings(
        /** Screen key (a route, "preview:<title>", or [EVERY_SCREEN]) → image file in the folder. */
        val designs: Map<String, String> = emptyMap(),
        val opacity: Float = 0.5f,
        val mode: String = "OVERLAY",
        val visible: Boolean = true,
    )

    /** The design shown now, with how to draw it. */
    data class Shown(val key: String, val image: BufferedImage, val opacity: Float, val mode: Mode)

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()
    private val _shown = MutableStateFlow<Shown?>(null)
    val shown: StateFlow<Shown?> = _shown.asStateFlow()
    private val images = HashMap<String, BufferedImage?>()

    init {
        load()
        scope.launch {
            combine(RouterService.getInstance(project).current, PreviewService.getInstance(project).open, _settings) { _, _, _ -> }.collect { update() }
        }
    }

    fun folder(): File? = project.basePath?.let { File(it, ".dockside/design") }

    /** Forgets loaded design images (memory running low); the one shown stays, others load again when needed. */
    fun dropCache() {
        val keep = _shown.value
        synchronized(images) { images.clear() }
        if (keep != null) _shown.value = keep
    }

    /** The screen on the device now: the open preview, else the route. */
    fun screenKey(): String? {
        PreviewService.getInstance(project).open.value?.let { return "preview:${it.title}" }
        return RouterService.getInstance(project).current.value?.display
    }

    private fun load() {
        val file = folder()?.let { File(it, INDEX) }?.takeIf { it.isFile } ?: return
        _settings.value = runCatching { json.decodeFromString<Settings>(file.readText()) }.getOrDefault(Settings())
    }

    private fun save(settings: Settings) {
        _settings.value = settings
        val dir = folder() ?: return
        dir.mkdirs()
        File(dir, INDEX).writeText(json.encodeToString(Settings.serializer(), settings))
    }

    private fun update() {
        val s = _settings.value
        val key = screenKey()
        val chosen = listOfNotNull(key, EVERY_SCREEN).firstOrNull { it in s.designs }
        val image = chosen?.let { k -> s.designs[k]?.let(::image) }
        _shown.value = if (image != null && s.visible) Shown(chosen, image, s.opacity, runCatching { Mode.valueOf(s.mode) }.getOrDefault(Mode.OVERLAY)) else null
    }

    private fun image(name: String): BufferedImage? = synchronized(images) {
        images.getOrPut(name) { folder()?.let { File(it, name) }?.takeIf { it.isFile }?.let { runCatching { ImageIO.read(it) }.getOrNull() } }
    }

    /** The design of this screen, or of every screen when [everyScreen]. */
    fun designFor(everyScreen: Boolean): String? = if (everyScreen) EVERY_SCREEN else screenKey()

    /** Keeps [image] as the design of [key] (a screen key or [EVERY_SCREEN]). */
    fun setDesign(key: String, image: BufferedImage) {
        val dir = folder() ?: return
        dir.mkdirs()
        val name = key.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifEmpty { "root" } + "-" + System.currentTimeMillis() + ".png"
        ImageIO.write(image, "png", File(dir, name))
        val old = _settings.value.designs[key]
        synchronized(images) { images[name] = image }
        save(_settings.value.copy(designs = _settings.value.designs + (key to name), visible = true))
        old?.let { File(dir, it).delete() }
    }

    fun remove(key: String) {
        val name = _settings.value.designs[key] ?: return
        save(_settings.value.copy(designs = _settings.value.designs - key))
        folder()?.let { File(it, name).delete() }
        synchronized(images) { images.remove(name) }
    }

    fun setOpacity(opacity: Float) = save(_settings.value.copy(opacity = opacity.coerceIn(0.05f, 1f)))
    fun setMode(mode: Mode) = save(_settings.value.copy(mode = mode.name))
    fun setVisible(visible: Boolean) = save(_settings.value.copy(visible = visible))

    /* Figma ---------------------------------------------------------------------------------- */

    private val tokenKey = CredentialAttributes(generateServiceName("Dockside", "Figma personal access token"))

    var figmaToken: String?
        get() = PasswordSafe.instance.getPassword(tokenKey)
        set(value) = PasswordSafe.instance.setPassword(tokenKey, value?.ifBlank { null })

    /** Renders a Figma frame (its link, from "Copy link to selection") as a PNG through Figma's API. */
    suspend fun importFigma(link: String, token: String): BufferedImage = renderFigma(link, token)

    companion object {
        const val EVERY_SCREEN = "*"
        private const val INDEX = "designs.json"
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

        fun getInstance(project: Project): DesignOverlayService = project.service()

        /** Renders a Figma frame (its link) as a PNG through Figma's API (dockside.figmaApi overrides its address). */
        suspend fun renderFigma(link: String, token: String): BufferedImage = withContext(Dispatchers.IO) {
            val (file, node) = parseFigmaLink(link) ?: throw IllegalArgumentException("Not a link to a Figma frame: copy it with \"Copy link to selection\" in Figma.")
            val api = System.getProperty("dockside.figmaApi") ?: "https://api.figma.com"
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build()
            val ids = java.net.URLEncoder.encode(node, Charsets.UTF_8)
            val request = HttpRequest.newBuilder(URI("$api/v1/images/$file?ids=$ids&format=png&scale=2"))
                .header("X-Figma-Token", token).timeout(Duration.ofSeconds(60)).GET().build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            val body = runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            if (response.statusCode() == 403) throw IllegalStateException("Figma refused the token (403): check it and that it can read this file.")
            if (response.statusCode() == 404) throw IllegalStateException("Figma does not know this file or frame (404).")
            if (response.statusCode() != 200 || body == null) throw IllegalStateException("Figma answered ${response.statusCode()}: ${body?.get("err") ?: response.body().take(200)}")
            val url = (body["images"] as? JsonObject)?.get(node)?.jsonPrimitive?.content?.takeIf { it != "null" }
                ?: throw IllegalStateException("Figma rendered no image for frame $node.")
            val png = client.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
            ImageIO.read(png.body().inputStream()) ?: throw IllegalStateException("The image from Figma could not be read.")
        }

        /** A Figma link's file key and node id ("12-34" in links is "12:34" in the API). */
        fun parseFigmaLink(link: String): Pair<String, String>? {
            val uri = runCatching { URI(link.trim()) }.getOrNull() ?: return null
            if (uri.host?.endsWith("figma.com") != true) return null
            val parts = uri.path.trim('/').split('/')
            val at = parts.indexOfFirst { it == "file" || it == "design" || it == "proto" }
            if (at < 0 || at + 1 >= parts.size) return null
            // Branches: /design/<file>/branch/<branch key>/<name>.
            val key = if (parts.getOrNull(at + 2) == "branch") parts.getOrNull(at + 3) ?: return null else parts[at + 1]
            val node = uri.rawQuery?.split('&')?.map { it.split('=', limit = 2) }
                ?.firstOrNull { it[0] == "node-id" }?.getOrNull(1)?.let { URLDecoder.decode(it, Charsets.UTF_8) } ?: return null
            return key to node.replace('-', ':')
        }

        /**
         * The device picture and the design side by side as one picture of their differences: the
         * absolute difference of each color channel (black where they match), the design scaled to
         * the picture's width and drawn from the top.
         */
        fun difference(device: BufferedImage, design: BufferedImage): BufferedImage {
            val w = device.width
            val h = device.height
            val scaled = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            scaled.createGraphics().apply {
                setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                color = java.awt.Color.WHITE
                fillRect(0, 0, w, h)
                drawImage(design, 0, 0, w, (design.height.toDouble() * w / design.width).toInt(), null)
                dispose()
            }
            val a = device.getRGB(0, 0, w, h, null, 0, w)
            val b = scaled.getRGB(0, 0, w, h, null, 0, w)
            for (i in a.indices) {
                val x = a[i]
                val y = b[i]
                val r = Math.abs((x shr 16 and 0xFF) - (y shr 16 and 0xFF))
                val g = Math.abs((x shr 8 and 0xFF) - (y shr 8 and 0xFF))
                val bl = Math.abs((x and 0xFF) - (y and 0xFF))
                a[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, w, h, a, 0, w) }
        }
    }
}
