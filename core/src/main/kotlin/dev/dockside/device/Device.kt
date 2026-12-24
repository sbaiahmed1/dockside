package dev.dockside.device

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import java.awt.image.BufferedImage

enum class DevicePlatform(val displayName: String) { IOS("iOS"), ANDROID("Android") }

data class DeviceDescriptor(
    /** Simulator UDID or AVD name. */
    val id: String,
    val name: String,
    val platform: DevicePlatform,
    val osVersion: String,
    val running: Boolean,
) {
    val label: String get() = "$name ($osVersion)"
}

enum class TouchPhase { DOWN, MOVE, UP }

/** A finger position as a fraction (0..1) of the frame as currently displayed (i.e. after rotation). */
data class TouchPoint(val x: Double, val y: Double)

/** [held], on the last event of a press: how long it lasted was asked for, and must be kept even when short. */
data class TouchEvent(val phase: TouchPhase, val points: List<TouchPoint>, val held: Boolean = false)

enum class HardwareButton(val label: String) {
    HOME("Home"),
    BACK("Back"),
    APP_SWITCH("Recent apps"),
    LOCK("Lock"),
    VOLUME_UP("Volume up"),
    VOLUME_DOWN("Volume down"),
}

/** Device orientation, with the clockwise rotation of the displayed image relative to portrait. */
enum class Orientation(val quarterTurns: Int) {
    PORTRAIT(0),
    LANDSCAPE_LEFT(1),
    PORTRAIT_UPSIDE_DOWN(2),
    LANDSCAPE_RIGHT(3);

    fun next(): Orientation = entries[(ordinal + 1) % entries.size]
}

/** A named key press (Enter, Backspace, arrows...) or a plain character. */
sealed interface KeyInput {
    data class Special(val key: SpecialKey) : KeyInput
    data class Text(val text: String) : KeyInput
}

/** The shortcuts of a text field: ⌘ and [letter] on iOS, a key of its own or Ctrl on Android. */
enum class EditKey(val letter: Char) { SELECT_ALL('a'), COPY('c'), CUT('x'), PASTE('v') }

enum class SpecialKey(val domKey: String, val hidUsage: Int) {
    ENTER("Enter", 0x28),
    ESCAPE("Escape", 0x29),
    BACKSPACE("Backspace", 0x2A),
    TAB("Tab", 0x2B),
    DELETE("Delete", 0x4C),
    ARROW_RIGHT("ArrowRight", 0x4F),
    ARROW_LEFT("ArrowLeft", 0x50),
    ARROW_DOWN("ArrowDown", 0x51),
    ARROW_UP("ArrowUp", 0x52),
}

/**
 * One screen image. [rotation] is the number of clockwise quarter turns the viewer must apply to
 * show it upright (iOS framebuffers stay portrait when the device rotates; emulator frames arrive
 * already rotated, so theirs is 0).
 */
class Frame(
    val image: BufferedImage,
    val seq: Long,
    val timestampNanos: Long,
    val rotation: Int = 0,
    /**
     * The JPEG [image] was decoded from, when the session received one and the host asked to keep it
     * ([JpegFrames.keepEncoded]): the daemon sends it on as it came instead of encoding [image] again.
     */
    val jpeg: ByteArray? = null,
) {
    val width: Int get() = image.width
    val height: Int get() = image.height
}

data class SessionCapabilities(
    val interactive: Boolean,
    val multiTouch: Boolean,
    val rotation: Boolean,
    val buttons: Set<HardwareButton>,
    /** Short description of the streaming backend, shown in the UI. */
    val backend: String,
)

sealed interface SessionStatus {
    data object Starting : SessionStatus
    data object Streaming : SessionStatus
    data class Failed(val message: String) : SessionStatus
    data object Closed : SessionStatus
}

/** What comes from the phone network, from the number [from]. */
sealed interface PhoneEvent {
    val from: String

    data class Text(override val from: String, val text: String) : PhoneEvent
    data class Call(override val from: String) : PhoneEvent
    /** The call that rings is answered on the device. */
    data class Answer(override val from: String) : PhoneEvent
    data class HangUp(override val from: String) : PhoneEvent
}

private val RIGID: StateFlow<Boolean?> = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(null).asStateFlow()

/** A live connection to one running device: frames out, input in. */
interface DeviceSession : AutoCloseable {
    val device: DeviceDescriptor
    val capabilities: SessionCapabilities
    val frames: StateFlow<Frame?>
    val status: StateFlow<SessionStatus>
    /** Every touch sent to the device, whoever sent it, as fractions of the upright screen. */
    val touches: Flow<TouchEvent> get() = emptyFlow()
    /** Whether a foldable shows its inner screen, false while it shows the outer one; null for a device that does not fold, or while it is not known. */
    val unfolded: StateFlow<Boolean?> get() = RIGID

    /** Starts streaming. Returns once the first connection attempt completed (frames may follow). */
    suspend fun start()

    suspend fun touch(event: TouchEvent)
    suspend fun key(input: KeyInput)

    /**
     * Empties the text field that has the focus, wherever its cursor is, then types [text], with no other key in between.
     * Does nothing to a field that is empty. Returns how many characters it deletes at most on each side of the cursor, null for all.
     */
    suspend fun clearField(text: String = ""): Int? { throw UnsupportedOperationException("Dockside cannot clear a field on this device.") }

    /** Presses a shortcut of the text field that has the focus. */
    suspend fun edit(key: EditKey) { throw UnsupportedOperationException("Dockside cannot use the clipboard shortcuts on ${device.name}.") }

    /** Has the device do as the phone network would: receive a text, or have a call begin or end. */
    suspend fun phone(event: PhoneEvent) { throw UnsupportedOperationException("Only an Android emulator can be sent calls and texts: ${device.name} is none that Dockside can.") }
    suspend fun button(button: HardwareButton)
    suspend fun rotate(orientation: Orientation)

    /** Whether it folds, also when it is not known yet which screen it shows ([unfolded]). */
    val foldable: Boolean get() = unfolded.value != null

    /** Moves the hinge of a foldable to [angle], 0 (closed) to 180 (open), and returns once it shows the screen for it. */
    suspend fun fold(angle: Int) { throw UnsupportedOperationException("${device.name} does not fold.") }

    /** Hint about how large the frames will be painted, in device pixels, so streams can be scaled. */
    fun setViewportSize(width: Int, height: Int) {}

    /**
     * The screen at the device's own resolution, captured now, with the [Frame.rotation] that shows it
     * upright; null when the device has no such capture (the streamed [frames] are all there is).
     * Streamed frames are only as large as the panel showing them, small or tiny when it is hidden.
     */
    suspend fun captureFull(): Frame? = null
}

interface DeviceProvider {
    val platform: DevicePlatform

    /** Returns null when the tooling is available, or a human-readable reason it is not. */
    suspend fun unavailableReason(): String?
    suspend fun list(): List<DeviceDescriptor>

    /** Boots the device if needed and waits until it is usable. */
    suspend fun boot(device: DeviceDescriptor): DeviceDescriptor
    suspend fun shutdown(device: DeviceDescriptor)
    fun openSession(device: DeviceDescriptor, scope: CoroutineScope): DeviceSession
}
