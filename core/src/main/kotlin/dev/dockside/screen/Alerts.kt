package dev.dockside.screen

import dev.dockside.a11y.NativeAccessibility
import dev.dockside.a11y.NativeElement
import dev.dockside.a11y.NativeScreen
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.docksideLog
import dev.dockside.device.DeviceManager
import dev.dockside.device.TouchPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs

/** An alert in front of everything else: the system's (a permission question) or the app's own (`Alert.alert`). */
class DeviceAlert(val texts: List<String>, val buttons: List<NativeElement>) {
    val title: String get() = texts.firstOrNull().orEmpty()
    val labels: List<String> get() = buttons.map { it.label }

    fun sameAs(other: DeviceAlert?) = other != null && texts == other.texts && labels == other.labels

    /** The button called [label]: by its whole name, else by a part that only one of them has. */
    fun button(label: String): NativeElement? {
        val wanted = plain(label)
        if (wanted.isEmpty()) return null
        return (buttons.filter { plain(it.label) == wanted }.ifEmpty { buttons.filter { wanted in plain(it.label) } }).singleOrNull()
    }

    /** The one that says yes, or no, when the platform tells which that is: a label may be in any language. */
    fun button(accept: Boolean): NativeElement? = buttons.singleOrNull()
        ?: (if (accept) ACCEPT else DISMISS).firstNotNullOfOrNull { id -> buttons.singleOrNull { id.matches(it.identifier) } }
        // Of three, React Native makes the first the neutral one, which is often Cancel, so the other two say nothing.
        ?: buttons.takeIf { it.size == 2 }?.singleOrNull { it.identifier == if (accept) "button1" else "button2" }

    override fun toString() = "\"${title.ifEmpty { "(no text)" }}\"" + texts.drop(1).joinToString("") { "\n$it" } + "\nButtons: ${labels.joinToString(", ") { "\"$it\"" }}"

    companion object {
        /** iOS's permission questions, and Android's: the wider permission first. */
        private val ACCEPT = listOf("kTCCService.*-allow-button", "permission_allow_button", "permission_allow_foreground_only_button", "permission_allow_one_time_button").map(::Regex)
        private val DISMISS = listOf("kTCCService.*-deny-button", "permission_deny_button", "permission_deny_and_dont_ask_again_button").map(::Regex)

        /** "Don't allow" also when the alert has "DON’T ALLOW". */
        private fun plain(text: String) = text.trim().replace('’', '\'').replace('‘', '\'').replace('“', '"').replace('”', '"').replace(Regex("\\s+"), " ").lowercase()

        /** The alert [screen] shows, or null. */
        fun of(screen: NativeScreen): DeviceAlert? {
            if (screen.dialog == false) return null
            val elements = ScreenText.visible(screen.elements)
            // A disabled one counts too: without it, the button next to it would pass for the only one.
            val buttons = elements.filter { it.label.isNotBlank() && isButton(it) }
            if (buttons.isEmpty()) return null
            if (!(if (screen.dialog == true) buttonsLast(elements, buttons) else laidOutAsAlert(elements, buttons))) return null
            return DeviceAlert(elements.filter { it !in buttons && !it.interactive && it.label.isNotBlank() }.map { it.label.trim() }, buttons)
        }

        private fun isButton(e: NativeElement) = ScreenText.role(e.role).let { role -> (e.interactive || "button" in role) && NOT_BUTTONS.none { it in role } }

        private val NOT_BUTTONS = listOf("radio", "check", "switch", "toggle", "text", "field")

        /** An app in a window of its own (Android's freeform mode) is smaller than the screen too, but goes on beside and below its first buttons. */
        private fun buttonsLast(elements: List<NativeElement>, buttons: List<NativeElement>): Boolean {
            val first = buttons.minOf { it.frame.y }
            return buttons.size <= MAX_BUTTONS && elements.all { it in buttons || it.frame.y + it.frame.height / 2 <= first }
        }

        /**
         * iOS does not say that something is an alert, but while one is open its elements are all there is, and it always
         * has the same shape: texts, then buttons in a column or a row in the middle of the screen's width, both of a
         * width that depends only on the iOS version and on whether its text size is an accessibility one.
         */
        private fun laidOutAsAlert(elements: List<NativeElement>, buttons: List<NativeElement>): Boolean {
            val first = buttons.first()
            // Points to a fraction of the screen's width.
            val point = first.frame.width / first.widthPt.coerceAtLeast(1.0)
            fun same(a: Double, b: Double) = abs(a - b) <= 1.5 * point
            val column = buttons.all { same(it.frame.x, first.frame.x) && same(it.frame.width, first.frame.width) }
            val row = buttons.size == 2 && buttons.all { abs(it.frame.y - first.frame.y) < 0.002 && same(it.frame.width, first.frame.width) }
            if (!column && !row) return false
            val left = buttons.minOf { it.frame.x }
            val right = buttons.maxOf { it.frame.x + it.frame.width }
            if (!same(left, 1 - right) || WIDTHS.none { same(right - left, it * point) }) return false
            val texts = elements.filter { it !in buttons && !it.interactive && it.label.isNotBlank() }
            return texts.isNotEmpty() && texts.all { TEXT_INSETS.any { inset -> same(it.frame.x, left + inset * point) && same(it.frame.x + it.frame.width, right - inset * point) } } &&
                elements.all { it in buttons || it.frame.y < buttons.minOf { b -> b.frame.y } }
        }

        /** Of the buttons together, in points: iOS 26 and later, the same with an accessibility text size, and before. */
        private val WIDTHS = listOf(288.0, 334.0, 270.0)
        private val TEXT_INSETS = listOf(14.0, 16.0)
        private const val MAX_BUTTONS = 4
    }
}

/** Reads and answers the alert on the selected device's screen. */
class Alerts(
    private val tap: suspend (TouchPoint) -> Unit,
    private val source: suspend () -> NativeScreen?,
) {
    constructor(ctx: DocksideContext, tap: suspend (TouchPoint) -> Unit) : this(tap, {
        val devices = DeviceManager.getInstance(ctx)
        devices.session.value?.device?.let { NativeAccessibility.readScreen(it, devices.android.adbFor(it)) }
    })

    /** Which button to press. */
    sealed interface Answer {
        data class Button(val label: String) : Answer
        data class Accept(val yes: Boolean) : Answer
    }

    class Unanswered(message: String) : Exception(message)

    private suspend fun read(): NativeScreen? = try {
        source()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        docksideLog().info("Could not read the screen for an alert", e)
        null
    }

    /** The alert that is open now, or null; fails when the screen cannot be read. */
    suspend fun open(): DeviceAlert? = DeviceAlert.of(read() ?: throw Unanswered(UNREADABLE))

    /** Waits up to [timeoutMs] for an alert, presses the button, and says what came of it. */
    suspend fun answer(answer: Answer, timeoutMs: Long): String {
        val alert = settled(timeoutMs)
        val button = when (answer) {
            is Answer.Button -> alert.button(answer.label) ?: throw Unanswered("No single button of the alert is called \"${answer.label}\". Nothing was pressed. The alert: $alert")
            is Answer.Accept -> alert.button(answer.yes) ?: throw Unanswered("The device does not tell which button of this alert ${if (answer.yes) "accepts" else "dismisses"} it. Nothing was pressed: call this again with button. The alert: $alert")
        }
        if (!button.enabled) throw Unanswered("\"${button.label}\" is disabled. Nothing was pressed. The alert: $alert")
        tap(ScreenText.middle(button))
        val pressed = "Pressed \"${button.label}\" of the alert \"${alert.title}\"."
        val end = System.nanoTime() + CLOSE_MS * 1_000_000
        do {
            delay(BETWEEN_READS_MS)
            val now = read()
            if (now != null && !alert.sameAs(DeviceAlert.of(now))) return pressed
        } while (System.nanoTime() < end)
        return "$pressed It is still open."
    }

    /** The alert once two reads in a row have it in one place: it slides or grows in, and a tap must not miss. */
    private suspend fun settled(timeoutMs: Long): DeviceAlert {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        var last: DeviceAlert? = null
        var readOnce = false
        while (true) {
            val screen = read()
            readOnce = readOnce || screen != null
            val now = screen?.let(DeviceAlert::of)
            if (now != null && last != null && now.sameAs(last) && now.buttons == last.buttons) return now
            last = now
            if (now == null && System.nanoTime() >= end) throw Unanswered(if (readOnce) "No alert is open." else UNREADABLE)
            // One that never stands still is given up on, too.
            if (System.nanoTime() >= end + CLOSE_MS * 1_000_000) throw Unanswered("The alert keeps moving. Nothing was pressed.")
            delay(BETWEEN_READS_MS)
        }
    }

    private companion object {
        const val CLOSE_MS = 2_000L
        const val BETWEEN_READS_MS = 80L
        const val UNREADABLE = "The screen could not be read, so whether an alert is open is not known."
    }
}
