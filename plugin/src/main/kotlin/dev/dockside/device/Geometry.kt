package dev.dockside.device

/**
 * Converts a point given as a fraction of the displayed frame into a fraction of the device's
 * native (portrait, unrotated) display, when the displayed frame is the native one rotated
 * clockwise by [quarterTurns] quarter turns.
 */
fun displayedToNative(point: TouchPoint, quarterTurns: Int): TouchPoint {
    val u = point.x.coerceIn(0.0, 1.0)
    val v = point.y.coerceIn(0.0, 1.0)
    return when (Math.floorMod(quarterTurns, 4)) {
        0 -> TouchPoint(u, v)
        1 -> TouchPoint(v, 1 - u)
        2 -> TouchPoint(1 - u, 1 - v)
        else -> TouchPoint(1 - v, u)
    }
}

/** Inverse of [displayedToNative]. */
fun nativeToDisplayed(point: TouchPoint, quarterTurns: Int): TouchPoint {
    val x = point.x
    val y = point.y
    return when (Math.floorMod(quarterTurns, 4)) {
        0 -> TouchPoint(x, y)
        1 -> TouchPoint(1 - y, x)
        2 -> TouchPoint(1 - x, 1 - y)
        else -> TouchPoint(y, 1 - x)
    }
}
