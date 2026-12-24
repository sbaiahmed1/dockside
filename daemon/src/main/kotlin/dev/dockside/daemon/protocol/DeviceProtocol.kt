package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceSession
import dev.dockside.device.SessionStatus
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The protocol's own enums, with the constants of core's (DeviceProtocolTest checks they stay the same), so a
// renamed constant in core does not change the protocol silently.

@Serializable
enum class Platform { @SerialName("ios") IOS, @SerialName("android") ANDROID }

@Serializable
enum class Button { @SerialName("home") HOME, @SerialName("back") BACK, @SerialName("appSwitch") APP_SWITCH, @SerialName("lock") LOCK, @SerialName("volumeUp") VOLUME_UP, @SerialName("volumeDown") VOLUME_DOWN }

@Serializable
enum class Rotation { @SerialName("portrait") PORTRAIT, @SerialName("landscapeLeft") LANDSCAPE_LEFT, @SerialName("portraitUpsideDown") PORTRAIT_UPSIDE_DOWN, @SerialName("landscapeRight") LANDSCAPE_RIGHT }

@Serializable
enum class Key { @SerialName("enter") ENTER, @SerialName("escape") ESCAPE, @SerialName("backspace") BACKSPACE, @SerialName("tab") TAB, @SerialName("delete") DELETE, @SerialName("arrowRight") ARROW_RIGHT, @SerialName("arrowLeft") ARROW_LEFT, @SerialName("arrowDown") ARROW_DOWN, @SerialName("arrowUp") ARROW_UP }

@Serializable
enum class Phase { @SerialName("down") DOWN, @SerialName("move") MOVE, @SerialName("up") UP }

@Serializable
enum class SessionState { @SerialName("starting") STARTING, @SerialName("streaming") STREAMING, @SerialName("failed") FAILED, @SerialName("closed") CLOSED }

@Serializable
data class Device(val id: String, val name: String, val platform: Platform, val osVersion: String, val running: Boolean) {
    companion object {
        fun of(d: DeviceDescriptor) = Device(d.id, d.name, Platform.valueOf(d.platform.name), d.osVersion, d.running)
    }
}

@Serializable
data class SessionCapabilities(
    val interactive: Boolean,
    val multiTouch: Boolean,
    val rotation: Boolean,
    val buttons: List<Button>,
    val backend: String,
)

@Serializable
data class Session(
    val device: Device,
    val state: SessionState,
    /** Why it failed. */
    val message: String? = null,
    val capabilities: SessionCapabilities,
    /** Whether a foldable shows its inner screen; missing for a device that does not fold. */
    val unfolded: Boolean? = null,
) {
    companion object {
        fun of(session: DeviceSession, status: SessionStatus) = Session(
            device = Device.of(session.device),
            state = when (status) {
                SessionStatus.Starting -> SessionState.STARTING
                SessionStatus.Streaming -> SessionState.STREAMING
                is SessionStatus.Failed -> SessionState.FAILED
                SessionStatus.Closed -> SessionState.CLOSED
            },
            message = (status as? SessionStatus.Failed)?.message,
            capabilities = session.capabilities.let { c ->
                SessionCapabilities(c.interactive, c.multiTouch, c.rotation, c.buttons.map { Button.valueOf(it.name) }.sorted(), c.backend)
            },
            unfolded = session.unfolded.value,
        )
    }
}

@Serializable
data class DeviceList(val devices: List<Device>, val problems: List<String>)

@Serializable
data class DeviceState(
    val selected: Device? = null,
    val session: Session? = null,
    /** A long-running operation ("Booting iPhone 18 Pro…"). */
    val activity: String? = null,
    /** The second device shown next to the selected one, with input mirrored to it. */
    val mirror: Session? = null,
    /** Whether the screen streams at full rate: a device view shows it, or a recording needs it (else 2 fps). */
    val fullRate: Boolean = true,
)

@Serializable
data class DeviceId(val id: String)

@Serializable
data class SelectedDevice(val device: Device? = null)

@Serializable
data class SessionChanged(val session: Session? = null)

@Serializable
data class Activity(val text: String? = null)

@Serializable
data class Point(val x: Double, val y: Double)

/** A touch in fractions of the screen (0 to 1), as the device panel sends it. */
@Serializable
data class Touch(val phase: Phase, val points: List<Point>)

/** One of [key] or [text]. */
@Serializable
data class KeyPress(val key: Key? = null, val text: String? = null)

@Serializable
data class ButtonPress(val button: Button)

/** One of [orientation], or [turns]: quarter turns from the current orientation, clockwise when positive. */
@Serializable
data class Rotate(val orientation: Rotation? = null, val turns: Int? = null)

/** The angle of a foldable's hinge, from 0 (closed) to 180 (open). With [device], refused when another one is shown by now. */
@Serializable
data class Fold(val angle: Int, val device: String? = null)

/** Whether the Dockside panel is shown (the extension knows it from its view, whatever the page can tell). */
@Serializable
data class PanelVisible(val visible: Boolean)

/** Where the device is painted, in device pixels: the stream is sized to it. */
@Serializable
data class Viewport(val width: Int, val height: Int)

object DeviceProtocol {
    val list = Method("device.list", EMPTY, DeviceList.serializer())
    val refresh = Method("device.refresh", EMPTY, DeviceList.serializer())
    val getState = Method("device.getState", EMPTY, DeviceState.serializer())
    val select = Method("device.select", DeviceId.serializer(), EMPTY)
    val shutdown = Method("device.shutdown", EMPTY, EMPTY)
    val touch = Method("device.touch", Touch.serializer(), EMPTY)
    val key = Method("device.key", KeyPress.serializer(), EMPTY)
    val button = Method("device.button", ButtonPress.serializer(), EMPTY)
    val rotate = Method("device.rotate", Rotate.serializer(), EMPTY)
    /** Answers once the device shows the screen that belongs to the angle. */
    val fold = Method("device.fold", Fold.serializer(), EMPTY)
    val setViewport = Method("device.setViewport", Viewport.serializer(), EMPTY)
    /**
     * The panel shown or hidden. A frame socket counts as showing the device only while the panel is shown and its
     * page says it is visible: a hidden page may be too throttled to say so itself.
     */
    val setPanelVisible = Method("device.setPanelVisible", PanelVisible.serializer(), EMPTY)
    /** Shows a second device next to the selected one (booted first if needed), with input mirrored to it. */
    val startMirror = Method("device.startMirror", DeviceId.serializer(), EMPTY)
    val stopMirror = Method("device.stopMirror", EMPTY, EMPTY)

    val listChanged = Event("device/list", DeviceList.serializer())
    val selected = Event("device/selected", SelectedDevice.serializer())
    val session = Event("device/session", SessionChanged.serializer())
    val activity = Event("device/activity", Activity.serializer())
    val mirror = Event("device/mirror", SessionChanged.serializer())
}
