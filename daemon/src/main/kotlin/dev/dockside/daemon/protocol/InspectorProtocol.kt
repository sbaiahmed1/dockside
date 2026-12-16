package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** A rectangle as fractions (0..1) of the app's root view, as `NormalizedRect` in core. */
@Serializable
data class Rect(val x: Double, val y: Double, val width: Double, val height: Double) {
    companion object {
        fun of(r: dev.dockside.inspector.NormalizedRect) = Rect(r.x, r.y, r.width, r.height)
    }
}

/** A project source position: [line] 1-based, [column] 0-based, as the bundler reports them. */
@Serializable
data class SourceLocation(val file: String, val line: Int, val column: Int)

@Serializable
data class InspectedItem(val id: Int? = null, val name: String, val host: Boolean, val location: SourceLocation? = null)

/**
 * What is under a point: the element's outline and every component from the host view up to the screen.
 * [primary] is the index in [components] of the one to open (the closest user component with a location).
 * [native]: native UI is drawn there (an alert, a native menu): the first component is that native element, the
 * others what opened it, when known.
 */
@Serializable
data class InspectResult(val highlight: Rect? = null, val components: List<InspectedItem> = emptyList(), val primary: Int? = null, val native: Boolean = false)

@Serializable
data class InspectMode(val on: Boolean)

/** A point as fractions of the device screen. [select]: also select it in Styles and Components, as a click does. */
@Serializable
data class InspectPoint(val x: Double, val y: Double, val select: Boolean = false)

@Serializable
data class HoverPoint(val x: Double? = null, val y: Double? = null)

@Serializable
data class Highlight(val highlight: Rect? = null)

@Serializable
data class OpenSource(val name: String, val location: SourceLocation)

@Serializable
data class Opened(val opened: Boolean)

/** The JSX tag under the editor's cursor: [line] and [column] (of its `<`) 0-based. */
@Serializable
data class JsxTag(val file: String, val line: Int, val column: Int, val tagName: String)

@Serializable
data class Following(val on: Boolean)

@Serializable
data class Outline(val rect: Rect? = null)

@Serializable
data class FollowStatus(val text: String? = null)

object InspectorProtocol {
    val getState = Method("inspector.getState", EMPTY, InspectMode.serializer())

    /** Inspect mode: the pointer inspects instead of touching the device. Off clears the agent's outline. */
    val setMode = Method("inspector.setMode", InspectMode.serializer(), InspectMode.serializer())
    val inspectAt = Method("inspector.inspectAt", InspectPoint.serializer(), InspectResult.serializer())

    /** The cheap path while the pointer moves: only the outline (never symbolicates); also the Layout overlay's focus. */
    val hover = Method("inspector.hover", HoverPoint.serializer(), Highlight.serializer())

    /** Opens a component's source, and keeps that cursor move from changing the selection. */
    val open = Method("inspector.open", OpenSource.serializer(), Opened.serializer())

    /** The editor's cursor is in that tag: selects the element it created (debounced, status by event). */
    val locateJsx = Method("inspector.locateJsx", JsxTag.serializer(), EMPTY)

    /** Follow Editor Cursor, from the `dockside.inspector.followEditorCursor` setting. */
    val setFollow = Method("inspector.setFollow", Following.serializer(), EMPTY)

    val all = listOf(getState, setMode, inspectAt, hover, open, locateJsx, setFollow)

    val mode = Event("inspector/mode", InspectMode.serializer())

    /** The element an agent's rn_inspect_at found, outlined while Inspect is on. */
    val shown = Event("inspector/shown", Outline.serializer())

    /** The element selected from the editor or the Components tree, outlined while Inspect is off. */
    val highlight = Event("inspector/highlight", Outline.serializer())
    val followStatus = Event("inspector/followStatus", FollowStatus.serializer())

    val events = listOf(mode, shown, highlight, followStatus)
}
