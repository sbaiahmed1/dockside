package dev.dockside.device.android

import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.emulator.control.KeyboardEvent
import com.android.emulator.control.ParameterValue
import com.android.emulator.control.PhoneCall
import com.android.emulator.control.PhoneResponse
import com.android.emulator.control.PhysicalModelValue
import com.android.emulator.control.SmsMessage
import com.android.emulator.control.Touch
import com.google.protobuf.Empty
import dev.dockside.core.host.docksideLog
import dev.dockside.device.BaseDeviceSession
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.HardwareButton
import dev.dockside.device.ImageRing
import dev.dockside.device.EditKey
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.PhoneEvent
import dev.dockside.device.SessionCapabilities
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.displayedToNative
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ClientInterceptors
import io.grpc.ForwardingClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.stub.StreamObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Streams and controls an Android emulator through its gRPC endpoint (`emulator_controller.proto`).
 */
class EmulatorGrpcSession(
    device: DeviceDescriptor,
    parent: CoroutineScope,
    private val emulator: RunningEmulator,
    private val adb: Adb?,
) : BaseDeviceSession(device, parent) {
    override val capabilities = SessionCapabilities(
        interactive = true,
        multiTouch = true,
        rotation = true,
        buttons = setOf(
            HardwareButton.HOME, HardwareButton.BACK, HardwareButton.APP_SWITCH,
            HardwareButton.LOCK, HardwareButton.VOLUME_UP, HardwareButton.VOLUME_DOWN,
        ),
        backend = "emulator gRPC",
    )

    private lateinit var channel: ManagedChannel
    private lateinit var stub: EmulatorControllerGrpc.EmulatorControllerStub
    private lateinit var blocking: EmulatorControllerGrpc.EmulatorControllerBlockingStub

    /** Native (portrait) display size in pixels; touches are sent in this space. */
    @Volatile private var nativeSize: Pair<Int, Int> = 1080 to 2400
    @Volatile private var quarterTurns = 0
    @Volatile private var requestedSize: Pair<Int, Int>? = null
    private val currentStream = AtomicReference<io.grpc.Context.CancellableContext?>(null)
    private val ring = ImageRing()
    /** The frame's bytes, copied out of the message into one reused array rather than a new one per frame. */
    private var frameBytes = ByteArray(0)
    private val gate = dev.dockside.device.StreamDemand.Gate()

    override suspend fun start() {
        val port = emulator.grpcPort ?: run {
            fail("The emulator was started without a gRPC port. Restart it from Dockside.")
            return
        }
        channel = NettyChannelBuilder.forAddress("localhost", port)
            .usePlaintext()
            .maxInboundMessageSize(64 * 1024 * 1024) // a 4K frame is 25 MB
            .build()
        val intercepted: Channel = ClientInterceptors.intercept(channel, authInterceptor(emulator.grpcToken))
        stub = EmulatorControllerGrpc.newStub(intercepted)
        blocking = EmulatorControllerGrpc.newBlockingStub(intercepted)

        withContext(Dispatchers.IO) {
            nativeSize = resolveNativeSize()
        }
        restartStream()
    }

    private suspend fun resolveNativeSize(): Pair<Int, Int> {
        try {
            val status = blocking.withDeadlineAfter(5, TimeUnit.SECONDS).getStatus(Empty.getDefaultInstance())
            val config = status.hardwareConfig.entryList.associate { it.key to it.value }
            val w = config["hw.lcd.width"]?.toIntOrNull()
            val h = config["hw.lcd.height"]?.toIntOrNull()
            if (w != null && h != null) return w to h
        } catch (e: Exception) {
            docksideLog().info("getStatus failed; falling back to adb for display size", e)
        }
        return adb?.displaySize() ?: nativeSize
    }

    override suspend fun captureFull(): dev.dockside.device.Frame? = withContext(Dispatchers.IO) {
        if (!::blocking.isInitialized) return@withContext null
        runCatching {
            val format = ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.RGB888).build()
            val value = blocking.withDeadlineAfter(15, java.util.concurrent.TimeUnit.SECONDS).getScreenshot(format)
            val width = value.format.width
            val height = value.format.height
            val bytes = value.image.toByteArray()
            if (width <= 0 || height <= 0 || bytes.size < width * height * 3) return@runCatching null
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val pixels = (image.raster.dataBuffer as DataBufferInt).data
            var s = 0
            for (i in 0 until width * height) {
                pixels[i] = ((bytes[s].toInt() and 0xFF) shl 16) or ((bytes[s + 1].toInt() and 0xFF) shl 8) or (bytes[s + 2].toInt() and 0xFF)
                s += 3
            }
            captured(image)
        }.onFailure { docksideLog().info("Emulator screenshot failed", it) }.getOrNull()
    }

    override fun setViewportSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        // The emulator fits frames into the requested box in the current orientation, keeping the
        // aspect ratio, so the viewport box is passed as-is (capped at native resolution).
        val longest = maxOf(nativeSize.first, nativeSize.second)
        val target = width.coerceIn(64, longest) to height.coerceIn(64, longest)
        val previous = requestedSize
        if (previous != null && kotlin.math.abs(previous.first - target.first) < 16 &&
            kotlin.math.abs(previous.second - target.second) < 16
        ) return
        requestedSize = target
        if (::stub.isInitialized) restartStream()
    }

    private fun restartStream() {
        val (w, h) = requestedSize ?: (nativeSize.first / 2 to nativeSize.second / 2)
        // A box in the displayed orientation; the emulator fits the frame inside it.
        val format = ImageFormat.newBuilder()
            .setFormat(ImageFormat.ImgFormat.RGB888)
            .setWidth(w)
            .setHeight(h)
            .build()
        val context = io.grpc.Context.current().withCancellation()
        currentStream.getAndSet(context)?.cancel(null)
        context.run {
            stub.streamScreenshot(format, object : StreamObserver<Image> {
                override fun onNext(value: Image) = onFrame(value)
                override fun onError(t: Throwable) {
                    if (context.isCancelled) return
                    docksideLog().info("Emulator screen stream ended", t)
                    fail("Lost connection to the emulator: ${t.message}")
                    scope.launch { delay(2000); if (status.value !is dev.dockside.device.SessionStatus.Closed) restartStream() }
                }
                override fun onCompleted() {}
            })
        }
    }

    private fun onFrame(value: Image) {
        // A message is immutable: one kept for later needs no copy.
        gate.offer(now = { convert(value) }, later = { { convert(value) } })
    }

    private fun convert(value: Image) {
        val format = value.format
        val width = format.width
        val height = format.height
        val bytes = value.image
        if (width <= 0 || height <= 0 || bytes.size() < width * height * 3) return
        quarterTurns = format.rotation.rotation.number
        val image = ring.next(width, height)
        val pixels = (image.raster.dataBuffer as DataBufferInt).data
        val size = width * height * 3
        if (frameBytes.size < size) frameBytes = ByteArray(size)
        val src = frameBytes
        bytes.copyTo(src, 0, 0, size)
        var s = 0
        for (i in 0 until width * height) {
            pixels[i] = ((src[s].toInt() and 0xFF) shl 16) or ((src[s + 1].toInt() and 0xFF) shl 8) or (src[s + 2].toInt() and 0xFF)
            s += 3
        }
        publish(image)
    }

    override suspend fun touch(event: TouchEvent) = withContext(Dispatchers.IO) {
        val (nw, nh) = nativeSize
        val builder = com.android.emulator.control.TouchEvent.newBuilder()
        event.points.forEachIndexed { index, point ->
            val native = displayedToNative(point, quarterTurns)
            builder.addTouches(
                Touch.newBuilder()
                    .setX((native.x * (nw - 1)).toInt())
                    .setY((native.y * (nh - 1)).toInt())
                    .setIdentifier(index)
                    .setPressure(if (event.phase == TouchPhase.UP) 0 else 1)
                    .setExpiration(Touch.EventExpiration.NEVER_EXPIRE)
                    .build(),
            )
        }
        blocking.sendTouch(builder.build())
        touched(event)
    }

    /** One key or text at a time: another key must not land between two pieces of a long text. */
    private val typing = Mutex()

    override suspend fun key(input: KeyInput) = withContext(Dispatchers.IO) {
        typing.withLock {
            when (input) {
                is KeyInput.Special -> blocking.sendKey(KeyboardEvent.newBuilder().setEventType(KeyboardEvent.KeyEventType.keypress).setKey(input.key.domKey).build())
                is KeyInput.Text -> typePieces(input.text) { blocking.sendKey(KeyboardEvent.newBuilder().setText(it).build()) }
            }
        }
        Unit
    }

    /** Over adb: the emulator's own API has no way to hold Control. */
    override suspend fun edit(key: EditKey) = withContext(Dispatchers.IO) {
        val adb = adb ?: return@withContext super.edit(key)
        typing.withLock {
            val result = adb.shell(editCommand(adb, key))
            check(result.ok) { "${device.name} refused the key: ${result.stderr.trim()}" }
        }
    }

    override suspend fun clearField(text: String): Int? = withContext(Dispatchers.IO) {
        val adb = adb ?: return@withContext super.clearField(text)
        typing.withLock {
            val result = adb.shell(CLEAR_FIELD)
            check(result.ok) { "The device refused to clear the field: ${result.stderr.trim()}" }
            typePieces(text) { blocking.sendKey(KeyboardEvent.newBuilder().setText(it).build()) }
        }
        clearedAtMost(adb)
    }

    override suspend fun phone(event: PhoneEvent) = withContext(Dispatchers.IO) {
        // The emulator takes a text then, and loses it.
        if (event !is PhoneEvent.HangUp) {
            val airplane = adb?.shell("settings", "get", "global", "airplane_mode_on")
            if (airplane?.ok != true) throw IllegalArgumentException("Could not reach ${device.name} over adb to see whether it is in airplane mode, where it would lose this. Nothing was sent.")
            if (airplane.stdout.trim() == "1") throw IllegalArgumentException("${device.name} is in airplane mode.")
        }
        if (event is PhoneEvent.Answer) {
            val adb = adb ?: return@withContext super.phone(event)
            suspend fun state() = callState(adb.shell("dumpsys", "telephony.registry").stdout)
            // Without a call the key opens the dialer, which may call the last number again.
            if (state() != RINGING) throw IllegalArgumentException("No call is ringing.")
            check(adb.shell("input", "keyevent", "KEYCODE_CALL").ok) { "${device.name} did not answer the call." }
            // The key is taken whether or not the call is answered.
            var now = state()
            withTimeoutOrNull(3_000) { while (now == RINGING) { delay(100); now = state() } }
            if (now != ANSWERED) throw IllegalArgumentException(if (now == RINGING) "${device.name} did not answer the call: it still rings." else "The call ended before it was answered.")
            return@withContext
        }
        fun emulator() = blocking.withDeadlineAfter(5, TimeUnit.SECONDS)
        fun call(operation: PhoneCall.Operation) = emulator().sendPhone(PhoneCall.newBuilder().setOperation(operation).setNumber(event.from).build())
        val answer = try {
            when (event) {
                is PhoneEvent.Text -> emulator().sendSms(SmsMessage.newBuilder().setSrcAddress(event.from).setText(event.text).build())
                is PhoneEvent.Call -> call(PhoneCall.Operation.InitCall)
                else -> call(PhoneCall.Operation.DisconnectCall)
            }.response
        } catch (e: io.grpc.StatusRuntimeException) {
            if (e.status.code != io.grpc.Status.Code.DEADLINE_EXCEEDED) throw e
            throw IllegalArgumentException("${device.name} did not reply within 5 seconds, so it may or may not have taken it.")
        }
        when (answer) {
            PhoneResponse.Response.OK -> {}
            PhoneResponse.Response.BadNumber -> throw IllegalArgumentException("${event.from} is no phone number that the emulator takes.")
            PhoneResponse.Response.InvalidAction -> throw IllegalArgumentException("There is no call with ${event.from}.")
            PhoneResponse.Response.RadioOff -> throw IllegalArgumentException("${device.name} is in airplane mode.")
            else -> throw IllegalArgumentException("${device.name} did not take it ($answer).")
        }
    }

    override suspend fun button(button: HardwareButton) = withContext(Dispatchers.IO) {
        val key = when (button) {
            HardwareButton.HOME -> "GoHome"
            HardwareButton.BACK -> "GoBack"
            HardwareButton.APP_SWITCH -> "AppSwitch"
            HardwareButton.LOCK -> "Power"
            HardwareButton.VOLUME_UP -> "AudioVolumeUp"
            HardwareButton.VOLUME_DOWN -> "AudioVolumeDown"
        }
        blocking.sendKey(KeyboardEvent.newBuilder().setEventType(KeyboardEvent.KeyEventType.keypress).setKey(key).build())
        Unit
    }

    override suspend fun rotate(orientation: Orientation) = withContext(Dispatchers.IO) {
        // The emulator's rotation sensor uses the z axis; positive angles turn the device counter-clockwise.
        val z = when (orientation) {
            Orientation.PORTRAIT -> 0f
            Orientation.LANDSCAPE_LEFT -> 90f
            Orientation.PORTRAIT_UPSIDE_DOWN -> 180f
            Orientation.LANDSCAPE_RIGHT -> -90f
        }
        blocking.setPhysicalModel(
            PhysicalModelValue.newBuilder()
                .setTarget(PhysicalModelValue.PhysicalType.ROTATION)
                .setValue(ParameterValue.newBuilder().addData(0f).addData(0f).addData(z))
                .build(),
        )
        Unit
    }

    /**
     * Sets the emulated GPS position. Recent emulators no longer pass the console's `geo fix` on to
     * the GPS, but take a position through this API.
     */
    suspend fun setGps(latitude: Double, longitude: Double) = withContext(Dispatchers.IO) {
        blocking.setGps(
            com.android.emulator.control.GpsState.newBuilder()
                .setPassiveUpdate(false)
                .setLatitude(latitude)
                .setLongitude(longitude)
                .setAltitude(0.0)
                .setSatellites(8)
                .build(),
        )
        Unit
    }

    /** The emulator's clipboard: the guest's primary clip, as text. */
    suspend fun getClipboard(): String = withContext(Dispatchers.IO) {
        blocking.withDeadlineAfter(5, TimeUnit.SECONDS).getClipboard(Empty.getDefaultInstance()).text
    }

    /** Sets the guest's primary clip, without typing it. */
    suspend fun setClipboard(text: String) = withContext(Dispatchers.IO) {
        blocking.withDeadlineAfter(5, TimeUnit.SECONDS).setClipboard(com.android.emulator.control.ClipData.newBuilder().setText(text).build())
        Unit
    }

    override fun onClose() {
        currentStream.getAndSet(null)?.cancel(null)
        if (::channel.isInitialized) channel.shutdownNow()
    }

    private fun authInterceptor(token: String?): ClientInterceptor = object : ClientInterceptor {
        override fun <Req, Resp> interceptCall(
            method: MethodDescriptor<Req, Resp>,
            options: CallOptions,
            next: Channel,
        ): ClientCall<Req, Resp> = object : ForwardingClientCall.SimpleForwardingClientCall<Req, Resp>(next.newCall(method, options)) {
            override fun start(listener: Listener<Resp>, headers: Metadata) {
                if (token != null) {
                    headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer $token")
                }
                super.start(listener, headers)
            }
        }
    }
}

/**
 * The most key presses the emulator takes from one message, Shift included. It drops a text that needs more whole and
 * reports no error: 15 were typed, 16 were not.
 */
private const val MAX_PRESSES = 12

/**
 * About how long the emulator takes to type a piece (some 100 characters a second). Sent at once, a text of 200
 * characters lost some of them; paced, what is done next hardly overtakes the end of it.
 */
private const val PIECE_GAP_MS = 110L

/** Sends [text] in [pieces], with time in between to type each. One that no key types takes none. */
internal suspend fun typePieces(text: String, pause: suspend (Long) -> Unit = { delay(it) }, send: suspend (String) -> Unit) {
    var busy = false
    for (piece in pieces(text)) {
        if (busy) pause(PIECE_GAP_MS)
        send(piece)
        busy = piece.codePointAt(0) <= LAST_KEY
    }
}

/** The last character that a key of the emulator types; those after it, such as é, it ignores. */
private const val LAST_KEY = 0x7E

/** [text] in pieces that the emulator types, in order. What no key types is on its own: it would take its neighbours with it. */
internal fun pieces(text: String): List<String> {
    val pieces = mutableListOf<StringBuilder>()
    var left = 0
    for (code in text.codePoints()) {
        val presses = when {
            code > LAST_KEY -> MAX_PRESSES
            code.toChar().isUpperCase() || code.toChar() in "~!@#$%^&*()_+{}|:\"<>?" -> 2
            else -> 1
        }
        if (presses > left) {
            pieces += StringBuilder()
            left = MAX_PRESSES
        }
        pieces.last().appendCodePoint(code)
        left -= presses
    }
    return pieces.map { it.toString() }
}

private const val RINGING = 1
private const val ANSWERED = 2

/** What `dumpsys telephony.registry` tells of the calls, which it lists for each SIM: [RINGING] when one does, else [ANSWERED] when one is, else 0. */
internal fun callState(registry: String): Int {
    val states = Regex("mCallState=(\\d+)").findAll(registry).map { it.groupValues[1].toInt() }.toSet()
    return listOf(RINGING, ANSWERED).firstOrNull { it in states } ?: 0
}
