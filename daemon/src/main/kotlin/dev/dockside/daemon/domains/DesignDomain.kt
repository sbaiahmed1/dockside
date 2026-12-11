package dev.dockside.daemon.domains

import dev.dockside.daemon.events.changesFrom
import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.DesignProtocol
import dev.dockside.daemon.protocol.DesignSet
import dev.dockside.daemon.protocol.DesignSettings
import dev.dockside.daemon.protocol.DesignShown
import dev.dockside.daemon.protocol.DesignState
import dev.dockside.daemon.protocol.DesignImageData
import dev.dockside.daemon.rpc.Empty
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.RpcException
import dev.dockside.overlay.DesignOverlayService
import dev.dockside.preview.PreviewService
import dev.dockside.router.RouterService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO

/** The Design overlay (requests `design.…`, event `design/changed`); the page draws the design over the frames. */
class DesignDomain(private val context: () -> DocksideContext) : Domain {
    private fun design() = DesignOverlayService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(DesignProtocol.state) { stateOf(design()) }
        connection.handle(DesignProtocol.setImage) { p ->
            val service = design()
            val key = target(service, p.everyScreen)
            val image = withContext(Dispatchers.IO) {
                when {
                    p.path != null -> {
                        val file = File(p.path)
                        if (!file.isFile) throw RpcException(RpcErrors.INVALID_PARAMS, "${file.name} is not a file.")
                        runCatching { ImageIO.read(file) }.getOrNull() ?: throw RpcException(RpcErrors.INVALID_PARAMS, "${file.name} could not be read as an image.")
                    }
                    p.imageBase64 != null -> {
                        val bytes = runCatching { Base64.getDecoder().decode(p.imageBase64) }.getOrNull()
                        bytes?.let { runCatching { ImageIO.read(ByteArrayInputStream(it)) }.getOrNull() }
                            ?: throw RpcException(RpcErrors.INVALID_PARAMS, "The pasted picture could not be read as an image.")
                    }
                    else -> throw RpcException(RpcErrors.INVALID_PARAMS, "Give a file or a picture.")
                }
            }
            keep(service, key, image)
        }
        connection.handle(DesignProtocol.importFigma) { p ->
            val service = design()
            val key = target(service, p.everyScreen)
            if (DesignOverlayService.parseFigmaLink(p.link) == null) throw RpcException(RpcErrors.INVALID_PARAMS, "Not a link to a Figma frame: it needs a node-id.")
            if (p.token.isBlank()) throw RpcException(RpcErrors.INVALID_PARAMS, "A Figma personal access token is needed.")
            val image = try {
                service.importFigma(p.link, p.token)
            } catch (e: Exception) {
                throw RpcException(RpcErrors.NOT_AVAILABLE, e.message ?: "Figma could not render the frame.")
            }
            keep(service, key, image)
        }
        connection.handle(DesignProtocol.remove) { p ->
            design().remove(p.key)
            Empty
        }
        connection.handle(DesignProtocol.setOpacity) { p ->
            design().setOpacity(p.opacity)
            Empty
        }
        connection.handle(DesignProtocol.setMode) { p ->
            val mode = DesignOverlayService.Mode.entries.firstOrNull { it.name == p.mode }
                ?: throw RpcException(RpcErrors.INVALID_PARAMS, "The mode is OVERLAY or DIFFERENCE.")
            design().setMode(mode)
            Empty
        }
        connection.handle(DesignProtocol.setVisible) { p ->
            design().setVisible(p.visible)
            Empty
        }
        connection.handle(DesignProtocol.image) { p ->
            val folder = design().folder() ?: throw RpcException(RpcErrors.INVALID_REQUEST, "No project.")
            val file = File(folder, p.file)
            // Only the folder's own files: no path out of it.
            if (p.file.contains('/') || p.file.contains('\\') || p.file.startsWith(".") || !file.isFile) {
                throw RpcException(RpcErrors.INVALID_PARAMS, "No design file ${p.file}.")
            }
            DesignImageData(withContext(Dispatchers.IO) { Base64.getEncoder().encodeToString(file.readBytes()) })
        }
    }

    /** The key the design goes to; while the app is not connected only Every screen has one. */
    private fun target(service: DesignOverlayService, everyScreen: Boolean): String =
        service.designFor(everyScreen) ?: throw RpcException(RpcErrors.APP_NOT_CONNECTED, "Run the app first: the design belongs to the screen it shows.")

    private suspend fun keep(service: DesignOverlayService, key: String, image: BufferedImage): DesignSet {
        withContext(Dispatchers.IO) { service.setDesign(key, image) }
        val file = service.settings.value.designs[key] ?: throw RpcException(RpcErrors.INTERNAL_ERROR, "The design could not be saved.")
        return DesignSet(key, file, image.width, image.height)
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        val service = DesignOverlayService.getInstance(ctx)
        combine(service.settings, service.shown, RouterService.getInstance(ctx).current, PreviewService.getInstance(ctx).open) { _, _, _, _ -> stateOf(service) }
            .changesFrom(stateOf(service))
            .onEach { events.send(DesignProtocol.changed, it) }.launchIn(ctx.scope)
    }

    companion object {
        fun stateOf(service: DesignOverlayService): DesignState {
            val s = service.settings.value
            val shown = service.shown.value?.let { d -> s.designs[d.key]?.let { DesignShown(d.key, it, d.opacity, d.mode.name) } }
            return DesignState(DesignSettings(s.designs, s.opacity, s.mode, s.visible), service.screenKey(), shown)
        }
    }
}
