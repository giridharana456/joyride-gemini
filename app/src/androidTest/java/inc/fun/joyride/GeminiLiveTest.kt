package inc.`fun`.joyride.skydive

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun toolCallsMapToSkydiveDispatchSupportIndexTargetingAndRespectSensitiveWindows() = runBlocking {
        val dispatched = mutableListOf<Pair<String, JSONObject>>()
        var stopped = false
        val snapshot = ScreenTreeReader.Snapshot(
            app = "com.android.settings",
            text = "app: com.android.settings\n[1] Button \"Network\" clickable (300,400)",
            elements = mapOf(
                1 to ScreenTreeReader.Element(1, 300, 400, label = "Network", editable = false, scrollable = false, line = "[1] Button"),
                2 to ScreenTreeReader.Element(2, 500, 800, label = "Pay now", editable = false, scrollable = false, line = "[2] Button"),
            ),
        )

        val tapByIndex = GeminiTools.execute(
            context = context,
            name = "tap",
            args = JSONObject().put("index", 1),
            frameWidth = 540,
            frameHeight = 1200,
            lastSnapshot = snapshot,
            generation = { 7L },
            dispatch = { method, params, done ->
                dispatched.add(method to params)
                done(true)
            },
            performGlobal = { false },
            stopSession = { stopped = true },
        )
        assertTrue(tapByIndex.ok)
        assertTrue(tapByIndex.mutatesUi)
        assertEquals("click", dispatched.last().first)
        assertEquals(162, dispatched.last().second.getInt("x"))
        assertEquals("left", dispatched.last().second.getString("mouse_button"))

        val pinch = GeminiTools.execute(
            context = context,
            name = "pinch",
            args = JSONObject().put("zoom", "in").put("x", 500).put("y", 500),
            frameWidth = 540,
            frameHeight = 1200,
            lastSnapshot = snapshot,
            generation = { 7L },
            dispatch = { method, params, done ->
                dispatched.add(method to params)
                done(true)
            },
            performGlobal = { false },
            stopSession = { stopped = true },
        )
        assertTrue(pinch.ok)
        assertEquals("pinch", dispatched.last().first)
        assertTrue(dispatched.last().second.getBoolean("zoom_in"))

        val riskyNeedsVoiceConfirm = GeminiTools.execute(
            context = context,
            name = "tap",
            args = JSONObject().put("index", 2),
            frameWidth = 540,
            frameHeight = 1200,
            lastSnapshot = snapshot,
            generation = { 7L },
            dispatch = { _, _, _ -> throw AssertionError("Risky action must require voice confirmation") },
            performGlobal = { false },
            stopSession = {},
        )
        assertFalse(riskyNeedsVoiceConfirm.ok)
        assertTrue(riskyNeedsVoiceConfirm.payload.getBoolean("confirmation_required"))

        val status = GeminiTools.execute(
            context = context,
            name = "device_status",
            args = JSONObject(),
            frameWidth = 540,
            frameHeight = 1200,
            lastSnapshot = snapshot,
            generation = { 7L },
            dispatch = { _, _, _ -> },
            performGlobal = { false },
            stopSession = {},
        )
        assertTrue(status.ok)
        assertTrue(status.payload.has("battery_pct"))

        val batch = GeminiTools.execute(
            context = context,
            name = "batch",
            args = JSONObject().put(
                "actions",
                JSONArray()
                    .put(JSONObject().put("tool", "tap").put("args", JSONObject().put("target", "Network")))
                    .put(JSONObject().put("tool", "press_key").put("args", JSONObject().put("key", "back"))),
            ),
            frameWidth = 540,
            frameHeight = 1200,
            lastSnapshot = snapshot,
            generation = { 7L },
            dispatch = { method, params, done ->
                dispatched.add(method to params)
                done(true)
            },
            performGlobal = { false },
            stopSession = {},
        )
        assertTrue(batch.ok)
        assertEquals(2, batch.payload.getInt("completed_steps"))

        val hidden = GeminiTools.execute(
            context = context,
            name = "tap",
            args = JSONObject().put("x", 500).put("y", 500),
            frameWidth = 540,
            frameHeight = 1200,
            lastSnapshot = snapshot,
            generation = { -1L },
            dispatch = { _, _, _ -> throw AssertionError("Must not dispatch on hidden/sensitive window") },
            performGlobal = { false },
            stopSession = {},
        )
        assertFalse(hidden.ok)
        assertEquals("screen_unavailable_or_sensitive", hidden.payload.getString("error"))

        val stop = GeminiTools.execute(
            context = context,
            name = "stop_session",
            args = JSONObject(),
            frameWidth = 540,
            frameHeight = 1200,
            lastSnapshot = snapshot,
            generation = { 7L },
            dispatch = { _, _, done -> done(true) },
            performGlobal = { false },
            stopSession = { stopped = true },
        )
        assertTrue(stop.ok)
        assertTrue(stopped)
    }
}
