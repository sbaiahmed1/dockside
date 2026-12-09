package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** The element whose style the Styles tab shows; [reason] says why it was just cleared. */
@Serializable
data class StyleTarget(val id: Int? = null, val reason: String? = null)

@Serializable
data class SelectStyle(val id: Int? = null)

/**
 * A host element's style: [style] as the app sets it, [overrides] changed on the device (both property → value),
 * [owner] the component that renders it, [location] where the JSX is in the project (absent outside it).
 */
@Serializable
data class Styles(
    val hostId: Int,
    val element: String,
    val style: Map<String, JsonElement> = emptyMap(),
    val overrides: Map<String, JsonElement> = emptyMap(),
    val owner: String? = null,
    val location: SourceLocation? = null,
)

/** [styles] is absent when the element is gone (the screen changed) or the app is not connected. */
@Serializable
data class MaybeStyles(val styles: Styles? = null)

/** [value]: as typed (`24`, `red`, `{…}`); absent puts back the app's own value. */
@Serializable
data class SetStyle(val id: Int, val prop: String, val value: String? = null)

/** A view's four sides in points; an absent side is set to something without a length (`auto`). */
@Serializable
data class Sides(val top: Double? = null, val right: Double? = null, val bottom: Double? = null, val left: Double? = null) {
    companion object {
        fun of(e: dev.dockside.overlay.Edges) = Sides(e.top, e.right, e.bottom, e.left)
    }
}

/** [mainGap]: the gap between children along the main axis. */
@Serializable
data class Flex(val direction: String, val justify: String, val align: String, val wrap: String, val mainGap: Double? = null)

/** One view's box model: [frame] and [children] as fractions of the root view, [width]/[height] and sides in points. */
@Serializable
data class BoxModel(
    val id: Int,
    val name: String,
    val element: String,
    val frame: Rect,
    val width: Double,
    val height: Double,
    val margin: Sides,
    val border: Sides,
    val padding: Sides,
    val flex: Flex? = null,
    val children: List<Rect> = emptyList(),
    /** The root view's size in points, to turn sides into fractions. */
    val rootWidth: Double,
    val rootHeight: Double,
) {
    companion object {
        fun of(m: dev.dockside.overlay.BoxModel) = BoxModel(
            m.id, m.name, m.element, Rect.of(m.frame), m.width, m.height, Sides.of(m.margin), Sides.of(m.border), Sides.of(m.padding),
            m.flex?.let { Flex(it.direction, it.justify, it.align, it.wrap, it.mainGap) }, m.children.map(Rect::of), m.rootWidth, m.rootHeight,
        )
    }
}

@Serializable
data class MaybeBoxModel(val box: BoxModel? = null)

@Serializable
data class LayoutBox(val id: Int, val rect: Rect, val depth: Int)

/** The Layout overlay: every view's outline and the focus's box model; [overlay] absent when it is off or the app is gone. */
@Serializable
data class LayoutOverlay(val boxes: List<LayoutBox> = emptyList(), val focus: BoxModel? = null)

@Serializable
data class LayoutState(val on: Boolean, val overlay: LayoutOverlay? = null)

object StyleProtocol {
    val getTarget = Method("style.getTarget", EMPTY, StyleTarget.serializer())

    /** Selects the element to show (also the Layout overlay's focus); null clears it. */
    val select = Method("style.select", SelectStyle.serializer(), EMPTY)
    val get = Method("style.get", ComponentId.serializer(), MaybeStyles.serializer())

    /** Changes one property on the device, or puts back the app's value. */
    val set = Method("style.set", SetStyle.serializer(), Applied.serializer())

    /** Puts back the app's own value of every property changed on the device. */
    val reset = Method("style.reset", ComponentId.serializer(), Applied.serializer())

    val all = listOf(getTarget, select, get, set, reset)

    /** The selection changed: picked on the device, chosen in a tree, from the editor, or dropped because the screen changed. */
    val target = Event("style/target", StyleTarget.serializer())

    val events = listOf(target)
}

object LayoutProtocol {
    val getState = Method("layout.getState", EMPTY, LayoutState.serializer())

    /** The Layout overlay on the device: outlines every view, follows the app while on. */
    val setEnabled = Method("layout.setEnabled", Following.serializer(), LayoutState.serializer())

    /** One element's box model (the Styles tab's diagram), whether the overlay is on or not. */
    val boxModel = Method("layout.boxModel", ComponentId.serializer(), MaybeBoxModel.serializer())

    val all = listOf(getState, setEnabled, boxModel)

    /** While on: the overlay after each poll (about 2.5 a second) that changed it. */
    val overlay = Event("layout/overlay", LayoutState.serializer())

    val events = listOf(overlay)
}
