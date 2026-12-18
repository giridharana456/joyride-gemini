package inc.`fun`.joyride.skydive

/**
 * Keeps injected swipes and two-finger pinches away from Android system gesture strips
 * (side back strips, top notification shade, bottom home bar).
 */
internal object EdgeGuard {
    data class Stroke(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    fun keepOff(s: Stroke, width: Int, height: Int, side: Int, top: Int, bottom: Int): Stroke {
        val maxX = maxOf(side, width - 1 - side)
        val maxY = maxOf(top, height - 1 - bottom)
        val x1 = s.x1.coerceIn(side, maxX)
        val y1 = s.y1.coerceIn(top, maxY)
        val dx = x1 - s.x1
        val dy = y1 - s.y1
        return Stroke(
            x1,
            y1,
            (s.x2 + dx).coerceIn(0, maxOf(0, width - 1)),
            (s.y2 + dy).coerceIn(0, maxOf(0, height - 1)),
        )
    }

    fun pinch(
        x: Int,
        y: Int,
        zoomIn: Boolean,
        width: Int,
        height: Int,
        side: Int,
        top: Int,
        bottom: Int,
    ): Pair<Stroke, Stroke> {
        val far = minOf((width * 0.30).toInt(), maxOf(0, (width - 1 - 2 * side) / 2))
        val near = minOf((width * 0.05).toInt(), far)
        val cx = x.coerceIn(side + far, maxOf(side + far, width - 1 - side - far))
        val cy = y.coerceIn(top, maxOf(top, height - 1 - bottom))
        val (from, to) = if (zoomIn) near to far else far to near
        return Stroke(cx - from, cy, cx - to, cy) to Stroke(cx + from, cy, cx + to, cy)
    }
}
