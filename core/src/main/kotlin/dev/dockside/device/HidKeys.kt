package dev.dockside.device

/** USB HID keyboard usages (page 0x07) for a US layout. */
object HidKeys {
    data class Stroke(val usage: Int, val shift: Boolean)

    private val unshifted = buildMap {
        ('a'..'z').forEachIndexed { i, c -> put(c, 0x04 + i) }
        ('1'..'9').forEachIndexed { i, c -> put(c, 0x1E + i) }
        put('0', 0x27)
        put('\n', 0x28)
        put('\t', 0x2B)
        put(' ', 0x2C)
        put('-', 0x2D); put('=', 0x2E); put('[', 0x2F); put(']', 0x30); put('\\', 0x31)
        put(';', 0x33); put('\'', 0x34); put('`', 0x35); put(',', 0x36); put('.', 0x37); put('/', 0x38)
    }

    private val shifted = buildMap {
        ('A'..'Z').forEachIndexed { i, c -> put(c, 0x04 + i) }
        "!@#$%^&*(".forEachIndexed { i, c -> put(c, 0x1E + i) }
        put(')', 0x27)
        put('_', 0x2D); put('+', 0x2E); put('{', 0x2F); put('}', 0x30); put('|', 0x31)
        put(':', 0x33); put('"', 0x34); put('~', 0x35); put('<', 0x36); put('>', 0x37); put('?', 0x38)
    }

    /** The key stroke that types [c], or null when the US layout has no key for it. */
    fun strokeFor(c: Char): Stroke? =
        unshifted[c]?.let { Stroke(it, false) } ?: shifted[c]?.let { Stroke(it, true) }
}
