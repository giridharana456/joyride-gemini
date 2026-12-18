package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/** A continued stroke keeps one Android pointer down across separate commands. Main thread only. */
internal class SkydiveGesture(private val ax: SkydiveWindows, private val screen: Rect,
    private val overlay: SkydiveOverlays, private val holdLimitMs: Long) {
    private val main = Handler(Looper.getMainLooper())
    private var held: Touch? = null
    private var lastId = 0L

    private inner class Touch(val id: Long, var x: Float, var y: Float) {
        var stroke = StrokeDescription(at(x, y), 0, 16, true)
        var pending = false
        var cancelled = false
        val expiry = Runnable { if (held === this) cancel() }

        fun send(done: (Boolean) -> Unit) {
            pending = true
            dispatch(stroke) { ok ->
                pending = false
                if (!ok) clear()
                if (cancelled && ok) release {}
                done(ok && !cancelled)
            }
        }

        fun clear() {
            main.removeCallbacks(expiry)
            if (held === this) held = null
        }

        fun release(done: (Boolean) -> Unit) {
            clear()
            // Only continue the original pointer. Never retry a failed release as a new tap.
            dispatch(stroke.continueStroke(at(x, y), 0, 1, false), done)
        }
    }

    fun cancel(id: Long? = null) {
        // A cancel may arrive before its down, or after a later gesture has begun.
        if (id != null) {
            if (id < lastId) return
            lastId = id
        }
        val touch = held ?: return
        if (touch.cancelled) return
        touch.cancelled = true
        main.removeCallbacks(touch.expiry)
        if (!touch.pending) touch.release {}
    }

    private fun at(x: Float, y: Float) = Path().apply { moveTo(x, y) }

    fun apply(method: String, p: JSONObject, width: Int, height: Int, done: (Boolean) -> Unit) {
        val sx = screen.width().toFloat() / width
        val sy = screen.height().toFloat() / height
        val x = p.optInt("x", p.optInt("from_x", -1)) * sx
        val y = p.optInt("y", p.optInt("from_y", -1)) * sy
        if (!screen.contains(x.toInt(), y.toInt())) return done(false)
        val phase = p.optString("phase")
        val id = p.optLong("gesture_id", -1)
        val touch = held
        if (touch != null && (touch.pending || touch.cancelled || method != "drag" ||
                id != touch.id || id <= 0 || (phase != "move" && phase != "up"))) return done(false)
        if (phase == "down" && id <= lastId) return done(false)
        overlay.point(x, y, method == "click" || phase == "down" || (method == "drag" && phase.isEmpty()))
        when (method) {
            "skydive_cursor" -> done(true)
            "click" -> dispatch(StrokeDescription(at(x, y), 0,
                if (p.optString("mouse_button") == "right") 600 else 45), done)
            "drag" -> when (phase) {
                "down" -> {
                    lastId = id
                    val next = Touch(id, x, y)
                    held = next
                    main.postDelayed(next.expiry, holdLimitMs)
                    next.send(done)
                }
                "move" -> {
                    if (touch == null) return done(false)
                    // Android rejects an empty continuation. Keep the existing pointer instead.
                    if (x == touch.x && y == touch.y) return done(true)
                    val path = at(touch.x, touch.y).apply { lineTo(x, y) }
                    touch.stroke = touch.stroke.continueStroke(path, 0, 32, true)
                    touch.x = x
                    touch.y = y
                    touch.send(done)
                }
                "up" -> if (touch != null && touch.x == x && touch.y == y) touch.release(done) else done(false)
                "" -> {
                    val density = ax.resources.displayMetrics.density
                    val rawEndX = p.getInt("to_x") * sx
                    val rawEndY = p.getInt("to_y") * sy
                    val guarded = EdgeGuard.keepOff(
                        EdgeGuard.Stroke(x.toInt(), y.toInt(), rawEndX.toInt(), rawEndY.toInt()),
                        screen.width(),
                        screen.height(),
                        side = (40 * density).toInt(),
                        top = (48 * density).toInt(),
                        bottom = (56 * density).toInt(),
                    )
                    val path = at(guarded.x1.toFloat(), guarded.y1.toFloat())
                        .apply { lineTo(guarded.x2.toFloat(), guarded.y2.toFloat()) }
                    overlay.point(guarded.x2.toFloat(), guarded.y2.toFloat(), false, 200)
                    dispatch(StrokeDescription(path, 0, 200), done)
                }
                else -> done(false)
            }
            "pinch" -> {
                overlay.point(x, y, true)
                val density = ax.resources.displayMetrics.density
                val (s1, s2) = EdgeGuard.pinch(
                    x.toInt(),
                    y.toInt(),
                    p.optBoolean("zoom_in", true),
                    screen.width(),
                    screen.height(),
                    side = (40 * density).toInt(),
                    top = (48 * density).toInt(),
                    bottom = (56 * density).toInt(),
                )
                val p1 = at(s1.x1.toFloat(), s1.y1.toFloat()).apply { lineTo(s1.x2.toFloat(), s1.y2.toFloat()) }
                val p2 = at(s2.x1.toFloat(), s2.y1.toFloat()).apply { lineTo(s2.x2.toFloat(), s2.y2.toFloat()) }
                val gesture = GestureDescription.Builder()
                    .addStroke(StrokeDescription(p1, 0, 260))
                    .addStroke(StrokeDescription(p2, 0, 260))
                    .build()
                dispatchGesture(gesture, done)
            }
            else -> done(false)
        }
    }

    private fun dispatch(stroke: StrokeDescription, done: (Boolean) -> Unit) {
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), done)
    }

    private fun dispatchGesture(gesture: GestureDescription, done: (Boolean) -> Unit) {
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription) = done(true)
            override fun onCancelled(description: GestureDescription) = done(false)
        }
        val accepted = try { ax.dispatchGesture(gesture, callback, main) }
        catch (e: RuntimeException) {
            Log.w("Joyride", "Touch dispatch failed", e)
            false
        }
        if (!accepted) done(false)
    }
}
