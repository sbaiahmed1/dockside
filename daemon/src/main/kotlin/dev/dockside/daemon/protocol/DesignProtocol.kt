package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/**
 * The Design tab's settings, as `.dockside/design/designs.json` keeps them: [designs] maps a screen key (a route,
 * `preview:<title>`, or `*` for every screen) to an image file in that folder; [mode] is `OVERLAY` or `DIFFERENCE`.
 */
@Serializable
data class DesignSettings(val designs: Map<String, String>, val opacity: Float, val mode: String, val visible: Boolean)

/** The design drawn over the device now: [file] is read with `design.image`. */
@Serializable
data class DesignShown(val key: String, val file: String, val opacity: Float, val mode: String)

/** [screenKey] is the screen on the device (null while the app is not connected); [shown] is null when nothing is drawn. */
@Serializable
data class DesignState(val settings: DesignSettings, val screenKey: String? = null, val shown: DesignShown? = null)

/** A chosen file ([path]) or a pasted picture ([imageBase64]: PNG, JPEG, GIF or BMP bytes). */
@Serializable
data class DesignImage(val everyScreen: Boolean, val path: String? = null, val imageBase64: String? = null)

/** A Figma frame's link ("Copy link to selection") and a personal access token. */
@Serializable
data class DesignFigma(val everyScreen: Boolean, val link: String, val token: String)

/** The key the design was kept for, its file, and the image's size in pixels. */
@Serializable
data class DesignSet(val key: String, val file: String, val width: Int, val height: Int)

@Serializable
data class DesignKey(val key: String)

@Serializable
data class DesignOpacity(val opacity: Float)

@Serializable
data class DesignMode(val mode: String)

@Serializable
data class DesignVisible(val visible: Boolean)

@Serializable
data class DesignFile(val file: String)

@Serializable
data class DesignImageData(val imageBase64: String)

object DesignProtocol {
    val state = Method("design.state", EMPTY, DesignState.serializer())

    /** Keeps the image as the design of this screen, or of every screen; refused while no screen is known. */
    val setImage = Method("design.setImage", DesignImage.serializer(), DesignSet.serializer())

    /** Renders the frame through Figma's API; Figma's refusals (403, 404) come back as the error's message. */
    val importFigma = Method("design.importFigma", DesignFigma.serializer(), DesignSet.serializer())
    val remove = Method("design.remove", DesignKey.serializer(), EMPTY)
    val setOpacity = Method("design.setOpacity", DesignOpacity.serializer(), EMPTY)
    val setMode = Method("design.setMode", DesignMode.serializer(), EMPTY)
    val setVisible = Method("design.setVisible", DesignVisible.serializer(), EMPTY)

    /** A design file's bytes (PNG), for the page to draw: only files of `.dockside/design/`. */
    val image = Method("design.image", DesignFile.serializer(), DesignImageData.serializer())

    val all = listOf(state, setImage, importFigma, remove, setOpacity, setMode, setVisible, image)

    /** The settings, the screen or the design shown changed. */
    val changed = Event("design/changed", DesignState.serializer())

    val events = listOf(changed)
}
