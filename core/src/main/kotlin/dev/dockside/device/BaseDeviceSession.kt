package dev.dockside.device

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicLong

/** Common state handling for sessions; subclasses push frames with [publish]. */
abstract class BaseDeviceSession(
    final override val device: DeviceDescriptor,
    parentScope: CoroutineScope,
) : DeviceSession {
    protected val scope: CoroutineScope =
        CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext.job))

    private val _frames = MutableStateFlow<Frame?>(null)
    final override val frames: StateFlow<Frame?> = _frames.asStateFlow()

    protected val _status = MutableStateFlow<SessionStatus>(SessionStatus.Starting)
    final override val status: StateFlow<SessionStatus> = _status.asStateFlow()

    private val _touches = MutableSharedFlow<TouchEvent>(extraBufferCapacity = 256)
    final override val touches: Flow<TouchEvent> = _touches.asSharedFlow()

    /** Subclasses tell it each touch they send. */
    protected fun touched(event: TouchEvent) { _touches.tryEmit(event) }

    private val seq = AtomicLong()

    protected fun publish(image: BufferedImage, rotation: Int = 0, jpeg: ByteArray? = null) {
        _frames.value = Frame(image, seq.incrementAndGet(), System.nanoTime(), rotation, jpeg)
        if (_status.value != SessionStatus.Streaming) _status.value = SessionStatus.Streaming
    }

    /** A captured image as a frame (not shown), turned like the stream when it has the stream's raw shape. */
    protected fun captured(image: BufferedImage, likeStream: Boolean = false): Frame {
        val reference = frames.value
        val rotation = if (likeStream && reference != null && (image.width >= image.height) == (reference.width >= reference.height)) reference.rotation else 0
        return Frame(image, seq.incrementAndGet(), System.nanoTime(), rotation)
    }

    protected fun fail(message: String) {
        _status.value = SessionStatus.Failed(message)
    }

    override fun close() {
        _status.value = SessionStatus.Closed
        scope.cancel()
        onClose()
    }

    protected open fun onClose() {}
}

/** Reuses a small ring of images so streaming does not allocate a new buffer per frame. */
class ImageRing(private val size: Int = 3, private val type: Int = BufferedImage.TYPE_INT_RGB) {
    private val images = arrayOfNulls<BufferedImage>(size)
    private var index = 0

    fun next(width: Int, height: Int): BufferedImage {
        index = (index + 1) % size
        val current = images[index]
        if (current != null && current.width == width && current.height == height) return current
        return BufferedImage(width, height, type).also { images[index] = it }
    }
}
