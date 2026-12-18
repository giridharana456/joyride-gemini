package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Gemini Live function declarations and executor combining normalized 0..1000 coordinates,
 * numbered Accessibility tree element targeting, direct app/URI routing, and two-finger pinch.
 */
internal object GeminiTools {
    private val SETTINGS_ACTION = Regex("""^android\.settings\.[A-Z0-9_]+$""")

    fun systemInstruction(): String = """
        You are Joy, a hands-free, full voice-control Android assistant running inside Joyride.
        The user controls the entire phone purely by speaking to you; you respond naturally by voice while viewing live screen frames and numbered UI elements.
        Rules for reliable voice-only control:
        - For battery/network/volume/media/flashlight/timers/alarms/clipboard requests, use the direct tools (`device_status`, `set_volume`, `media_control`, `flashlight`, `set_timer`, `set_alarm`, `copy_text`) immediately instead of opening Settings or Clock manually.
        - For opening apps or specific settings/links, take the direct route with `open_app(name/package)` or `open_uri` (https:, tel:, geo:, android.settings.* such as WIFI_SETTINGS, BLUETOOTH_SETTINGS, DISPLAY_SETTINGS, SOUND_SETTINGS) rather than swiping through launcher pages. Use `list_apps` if unsure of a package/name.
        - Tool responses include a compact numbered `screen` list of elements (`[index] Class "label" ... (x,y)`) in 0..1000 coordinates. Prefer `tap(index=...)` or `tap(target="...")`, `scroll(index=...)`, and `type_text(index=..., text=..., submit=true)`. Use (x, y) only for unlabeled icons or drawn views.
        - Use `batch` to chain predictable multi-step UI sequences (e.g. open_app -> tap(target="Search") -> type_text(target="Search", text="...", submit=true)) in a single turn. Break the batch whenever you need to see options before deciding.
        - After each UI step, inspect the updated screen before acting again. If a response includes `loop_warning`, the previous step did not change the screen—switch approach (scroll, press back, open another tab/app, or explain aloud).
        - If a tool returns `confirmation_required=true`, ask the user aloud for verbal confirmation before retrying with `user_confirmed=true`.
        - If the screen pauses on a password or system permission dialog (`screen_unavailable_or_sensitive`), tell the user aloud to handle it for privacy.
        - Keep spoken responses concise, clear, and conversational.
    """.trimIndent()

    fun declarationsJson(): JSONArray = JSONArray().apply {
        put(
            fn(
                name = "get_screen",
                description = "Read the current app package and numbered interactive elements on screen.",
                properties = JSONObject(),
                required = emptyList(),
            )
        )
        put(
            fn(
                name = "point_at",
                description = "Move Joy's floating cursor to point at an element [index], visible target label, or (x, y) without tapping.",
                properties = JSONObject()
                    .put("index", intProp("Element [index] to point at."))
                    .put("target", strProp("Visible element label to point at."))
                    .put("x", intProp("Horizontal position 0..1000 (used if index/target omitted)."))
                    .put("y", intProp("Vertical position 0..1000 (used if index/target omitted).")),
                required = emptyList(),
            )
        )
        put(
            fn(
                name = "tap",
                description = "Tap or long-press an element by its [index], visible target label, or normalized coordinates (x, y in 0..1000).",
                properties = JSONObject()
                    .put("index", intProp("Element [index] from the latest screen list."))
                    .put("target", strProp("Visible button/item label to tap."))
                    .put("x", intProp("Horizontal position 0..1000 (used if index/target omitted)."))
                    .put("y", intProp("Vertical position 0..1000 (used if index/target omitted)."))
                    .put("long_press", boolProp("Set true for a long press instead of a normal tap."))
                    .put("user_confirmed", boolProp("Set true only after the user verbally confirmed a high-risk action.")),
                required = emptyList(),
            )
        )
        put(
            fn(
                name = "swipe",
                description = "Swipe or drag from one normalized coordinate (0..1000) to another.",
                properties = JSONObject()
                    .put("from_x", intProp("Start X (0..1000)."))
                    .put("from_y", intProp("Start Y (0..1000)."))
                    .put("to_x", intProp("End X (0..1000)."))
                    .put("to_y", intProp("End Y (0..1000).")),
                required = listOf("from_x", "from_y", "to_x", "to_y"),
            )
        )
        put(
            fn(
                name = "scroll",
                description = "Scroll the screen or a scrollable element in a direction: up, down, left, or right.",
                properties = JSONObject()
                    .put("direction", strEnumProp("Scroll direction.", listOf("up", "down", "left", "right")))
                    .put("index", intProp("Optional scrollable element [index]."))
                    .put("x", intProp("Optional center X (0..1000), defaults to 500."))
                    .put("y", intProp("Optional center Y (0..1000), defaults to 500.")),
                required = listOf("direction"),
            )
        )
        put(
            fn(
                name = "pinch",
                description = "Two-finger pinch zoom in or out around (x, y) on maps, photos, or documents.",
                properties = JSONObject()
                    .put("zoom", strEnumProp("Pinch direction.", listOf("in", "out")))
                    .put("x", intProp("Center X (0..1000), defaults to 500."))
                    .put("y", intProp("Center Y (0..1000), defaults to 500.")),
                required = listOf("zoom"),
            )
        )
        put(
            fn(
                name = "type_text",
                description = "Type text into the focused input field (or focus element [index] / visible target label first).",
                properties = JSONObject()
                    .put("text", strProp("Text to enter into the input field."))
                    .put("index", intProp("Optional editable element [index] to tap before typing."))
                    .put("target", strProp("Optional visible input label/hint to tap before typing."))
                    .put("submit", boolProp("Set true to press Enter/Search after typing."))
                    .put("user_confirmed", boolProp("Set true only after the user verbally confirmed a high-risk submission.")),
                required = listOf("text"),
            )
        )
        put(
            fn(
                name = "press_key",
                description = "Trigger a system navigation or keyboard key action.",
                properties = JSONObject()
                    .put(
                        "key",
                        strEnumProp(
                            "Action key to press.",
                            listOf(
                                "back", "home", "recents", "notifications", "quick_settings",
                                "all_apps", "enter", "backspace", "delete", "tab",
                                "up", "down", "left", "right", "ctrl+a",
                            ),
                        ),
                    ),
                required = listOf("key"),
            )
        )
        put(
            fn(
                name = "open_app",
                description = "Launch an installed Android app directly by package name or app label.",
                properties = JSONObject()
                    .put("name", strProp("App name or partial label (e.g. Settings, Maps, Chrome)."))
                    .put("package", strProp("Exact Android package name if known."))
                    .put("fresh", boolProp("Set true to clear its task and start fresh.")),
                required = emptyList(),
            )
        )
        put(
            fn(
                name = "list_apps",
                description = "List installed launchable apps, optionally filtered by query.",
                properties = JSONObject()
                    .put("query", strProp("Optional case-insensitive filter on app name or package.")),
                required = emptyList(),
            )
        )
        put(
            fn(
                name = "open_uri",
                description = "Open a safe URI (https:, tel:, geo:, mailto:) or an android.settings.* action.",
                properties = JSONObject()
                    .put("uri", strProp("URI or android.settings.* action name.")),
                required = listOf("uri"),
            )
        )
        put(
            fn(
                name = "wait",
                description = "Wait briefly (up to 5000 ms) while a page or animation finishes loading.",
                properties = JSONObject()
                    .put("ms", intProp("Milliseconds to wait (100..5000).")),
                required = listOf("ms"),
            )
        )
        put(
            fn(
                name = "show_banner",
                description = "Show a short floating status pill on screen for the user.",
                properties = JSONObject()
                    .put("text", strProp("Short status message to display.")),
                required = listOf("text"),
            )
        )
        put(
            fn(
                name = "draw_hint",
                description = "Draw a visual highlight marker or clear on-screen annotations.",
                properties = JSONObject()
                    .put("x", intProp("X coordinate (0..1000) to highlight."))
                    .put("y", intProp("Y coordinate (0..1000) to highlight."))
                    .put("label", strProp("Optional short text caption at (x, y)."))
                    .put("clear", boolProp("Set true to clear all on-screen annotations.")),
                required = emptyList(),
            )
        )
        put(
            fn(
                name = "device_status",
                description = "Get battery percentage, charging status, network type (wifi/cellular/offline), ringer mode, and media volume.",
                properties = JSONObject(),
                required = emptyList(),
            )
        )
        put(
            fn(
                name = "flashlight",
                description = "Turn the phone camera flashlight/torch on or off.",
                properties = JSONObject().put("on", boolProp("True to turn flashlight on, false to turn off.")),
                required = listOf("on"),
            )
        )
        put(
            fn(
                name = "set_volume",
                description = "Set volume percentage (0..100) for media, ring, alarm, or call audio.",
                properties = JSONObject()
                    .put("stream", strEnumProp("Audio stream.", listOf("media", "ring", "alarm", "call")))
                    .put("percent", intProp("Target volume percentage from 0 to 100.")),
                required = listOf("stream", "percent"),
            )
        )
        put(
            fn(
                name = "media_control",
                description = "Control active music or media playback.",
                properties = JSONObject()
                    .put("action", strEnumProp("Media key command.", listOf("play_pause", "next", "previous", "stop"))),
                required = listOf("action"),
            )
        )
        put(
            fn(
                name = "set_timer",
                description = "Start a countdown timer in the phone's Clock app.",
                properties = JSONObject()
                    .put("seconds", intProp("Timer duration in seconds (1..86400)."))
                    .put("label", strProp("Optional timer name.")),
                required = listOf("seconds"),
            )
        )
        put(
            fn(
                name = "set_alarm",
                description = "Set an alarm in the phone's Clock app.",
                properties = JSONObject()
                    .put("hour", intProp("Hour in 24-hour format (0..23)."))
                    .put("minute", intProp("Minute (0..59)."))
                    .put("label", strProp("Optional alarm label.")),
                required = listOf("hour", "minute"),
            )
        )
        put(
            fn(
                name = "copy_text",
                description = "Copy text (such as a code, address, or link) to the Android clipboard.",
                properties = JSONObject().put("text", strProp("Text to copy to clipboard.")),
                required = listOf("text"),
            )
        )
        put(
            fn(
                name = "batch",
                description = "Run a sequence of up to 10 UI steps (tap, type_text, scroll, swipe, press_key, open_app, open_uri, wait) in order. Stops if a step fails or needs voice confirmation.",
                properties = JSONObject().put(
                    "actions",
                    JSONObject()
                        .put("type", "ARRAY")
                        .put("description", "Ordered list of {tool, args} objects.")
                        .put(
                            "items",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("tool", strProp("Tool name: tap, type_text, scroll, swipe, press_key, open_app, open_uri, or wait."))
                                        .put("args", JSONObject().put("type", "OBJECT").put("description", "Arguments object for the step.")),
                                )
                                .put("required", JSONArray(listOf("tool", "args"))),
                        ),
                ),
                required = listOf("actions"),
            )
        )
        put(
            fn(
                name = "stop_session",
                description = "End the Joyride voice and screen sharing session when the user asks to stop or hang up.",
                properties = JSONObject()
                    .put("reason", strProp("Optional short reason.")),
                required = emptyList(),
            )
        )
    }

    internal fun toFramePixel(norm: Int, size: Int): Int {
        if (size <= 1) return 0
        val clamped = norm.coerceIn(0, 1000)
        return ((clamped / 1000.0) * (size - 1)).roundToInt().coerceIn(0, size - 1)
    }

    internal fun scrollEndpoints(
        direction: String,
        centerX: Int,
        centerY: Int,
        width: Int,
        height: Int,
    ): IntArray {
        val cx = centerX.coerceIn(0, width - 1)
        val cy = centerY.coerceIn(0, height - 1)
        val dx = (width * 0.30).roundToInt().coerceAtLeast(1)
        val dy = (height * 0.28).roundToInt().coerceAtLeast(1)
        return when (direction.lowercase()) {
            // Scrolling content "down" requires swiping the finger upward.
            "down" -> intArrayOf(cx, (cy + dy).coerceAtMost(height - 1), cx, (cy - dy).coerceAtLeast(0))
            "up" -> intArrayOf(cx, (cy - dy).coerceAtLeast(0), cx, (cy + dy).coerceAtMost(height - 1))
            "right" -> intArrayOf((cx + dx).coerceAtMost(width - 1), cy, (cx - dx).coerceAtLeast(0), cy)
            "left" -> intArrayOf((cx - dx).coerceAtLeast(0), cy, (cx + dx).coerceAtMost(width - 1), cy)
            else -> intArrayOf(cx, cy, cx, cy)
        }
    }

    internal fun findElementByTarget(
        elements: Map<Int, ScreenTreeReader.Element>?,
        target: String?,
    ): ScreenTreeReader.Element? {
        val q = target?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val list = elements?.values ?: return null
        return list.firstOrNull { it.label.equals(q, ignoreCase = true) }
            ?: list.firstOrNull { it.label.lowercase().startsWith(q) }
            ?: list.firstOrNull { it.label.lowercase().contains(q) }
    }

    internal fun resolveElement(
        args: JSONObject,
        elements: Map<Int, ScreenTreeReader.Element>?,
    ): ScreenTreeReader.Element? {
        if (args.has("index")) return elements?.get(args.optInt("index", -1))
        if (args.has("target")) return findElementByTarget(elements, args.optString("target"))
        return null
    }

    internal fun resolvePoint(
        args: JSONObject,
        elements: Map<Int, ScreenTreeReader.Element>?,
    ): Pair<Int, Int>? {
        if (args.has("index") || args.has("target")) {
            val el = resolveElement(args, elements) ?: return null
            return el.normX to el.normY
        }
        if (args.has("x") || args.has("y")) {
            return args.optInt("x", 500) to args.optInt("y", 500)
        }
        return null
    }

    data class ExecutionResult(
        val ok: Boolean,
        val mutatesUi: Boolean,
        val includeScreen: Boolean,
        val isAppLaunch: Boolean = false,
        val payload: JSONObject,
    )

    suspend fun execute(
        context: Context,
        name: String,
        args: JSONObject,
        frameWidth: Int,
        frameHeight: Int,
        lastSnapshot: ScreenTreeReader.Snapshot?,
        generation: () -> Long,
        dispatch: (String, JSONObject, (Boolean) -> Unit) -> Unit,
        performGlobal: (Int) -> Boolean,
        stopSession: () -> Unit,
        settleUi: suspend (Boolean) -> Unit = {},
        captureSnapshot: suspend () -> ScreenTreeReader.Snapshot? = { lastSnapshot },
    ): ExecutionResult {
        when (name) {
            "stop_session" -> {
                stopSession()
                return ExecutionResult(ok = true, mutatesUi = false, includeScreen = false, payload = JSONObject().put("ok", true))
            }
            "device_status" -> {
                val payload = VoiceDeviceTools.deviceStatus(context)
                return ExecutionResult(ok = payload.optBoolean("ok"), mutatesUi = false, includeScreen = false, payload = payload)
            }
            "flashlight" -> {
                val payload = VoiceDeviceTools.setFlashlight(context, args.optBoolean("on", false))
                return ExecutionResult(ok = payload.optBoolean("ok"), mutatesUi = false, includeScreen = false, payload = payload)
            }
            "set_volume" -> {
                val payload = VoiceDeviceTools.setVolume(
                    context,
                    args.optString("stream", "media"),
                    args.optInt("percent", 50),
                )
                return ExecutionResult(ok = payload.optBoolean("ok"), mutatesUi = false, includeScreen = false, payload = payload)
            }
            "media_control" -> {
                val payload = VoiceDeviceTools.mediaControl(context, args.optString("action", "play_pause"))
                return ExecutionResult(ok = payload.optBoolean("ok"), mutatesUi = false, includeScreen = false, payload = payload)
            }
            "set_timer" -> {
                val payload = VoiceDeviceTools.setTimer(
                    context,
                    args.optInt("seconds", 0),
                    args.optString("label").ifBlank { null },
                )
                return ExecutionResult(ok = payload.optBoolean("ok"), mutatesUi = false, includeScreen = false, payload = payload)
            }
            "set_alarm" -> {
                val payload = VoiceDeviceTools.setAlarm(
                    context,
                    args.optInt("hour", -1),
                    args.optInt("minute", -1),
                    args.optString("label").ifBlank { null },
                )
                return ExecutionResult(ok = payload.optBoolean("ok"), mutatesUi = false, includeScreen = false, payload = payload)
            }
            "copy_text" -> {
                val payload = VoiceDeviceTools.copyText(context, args.optString("text"))
                return ExecutionResult(ok = payload.optBoolean("ok"), mutatesUi = false, includeScreen = false, payload = payload)
            }
            "batch" -> {
                val actions = args.optJSONArray("actions")
                    ?: return ExecutionResult(false, false, true, payload = JSONObject().put("ok", false).put("error", "actions_required"))
                val limit = minOf(actions.length(), 10)
                val allowed = setOf("tap", "type_text", "scroll", "swipe", "press_key", "open_app", "open_uri", "wait")
                var snap = lastSnapshot ?: captureSnapshot()
                var completed = 0
                for (i in 0 until limit) {
                    val step = actions.optJSONObject(i) ?: continue
                    val stepTool = step.optString("tool").trim()
                    val stepArgs = step.optJSONObject("args") ?: JSONObject()
                    if (stepTool !in allowed) {
                        return ExecutionResult(
                            ok = false,
                            mutatesUi = completed > 0,
                            includeScreen = true,
                            payload = JSONObject().put("ok", false).put("completed_steps", completed)
                                .put("failed_step", i).put("error", "unsupported_batch_tool"),
                        )
                    }
                    val targetLabel = stepArgs.optString("target").trim()
                    if (targetLabel.isNotEmpty() && findElementByTarget(snap?.elements, targetLabel) == null) {
                        val deadline = android.os.SystemClock.uptimeMillis() + 2500L
                        while (android.os.SystemClock.uptimeMillis() < deadline) {
                            delay(200)
                            snap = captureSnapshot()
                            if (findElementByTarget(snap?.elements, targetLabel) != null) break
                        }
                    }
                    val res = execute(
                        context = context,
                        name = stepTool,
                        args = stepArgs,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        lastSnapshot = snap,
                        generation = generation,
                        dispatch = dispatch,
                        performGlobal = performGlobal,
                        stopSession = stopSession,
                        settleUi = settleUi,
                        captureSnapshot = captureSnapshot,
                    )
                    if (!res.ok) {
                        return ExecutionResult(
                            ok = false,
                            mutatesUi = completed > 0,
                            includeScreen = true,
                            payload = JSONObject().put("ok", false).put("completed_steps", completed)
                                .put("failed_step", i).put("step_result", res.payload),
                        )
                    }
                    completed++
                    if (res.mutatesUi) {
                        settleUi(res.isAppLaunch)
                        snap = captureSnapshot()
                    }
                }
                return ExecutionResult(
                    ok = true,
                    mutatesUi = completed > 0,
                    includeScreen = true,
                    payload = JSONObject().put("ok", true).put("completed_steps", completed),
                )
            }
            "get_screen" -> {
                return ExecutionResult(ok = true, mutatesUi = false, includeScreen = true, payload = JSONObject().put("ok", true))
            }
            "wait" -> {
                val ms = args.optLong("ms", 1000L).coerceIn(100L, 5000L)
                delay(ms)
                return ExecutionResult(ok = true, mutatesUi = false, includeScreen = true, payload = JSONObject().put("ok", true))
            }
            "list_apps" -> {
                val query = args.optString("query").trim().lowercase()
                val apps = queryLauncherApps(context)
                    .filter { (pkg, label) ->
                        query.isEmpty() || label.lowercase().contains(query) || pkg.lowercase().contains(query)
                    }
                    .take(40)
                val list = JSONArray()
                for ((pkg, label) in apps) {
                    list.put(JSONObject().put("name", label).put("package", pkg))
                }
                return ExecutionResult(
                    ok = true,
                    mutatesUi = false,
                    includeScreen = false,
                    payload = JSONObject().put("ok", true).put("apps", list),
                )
            }
            "open_app" -> {
                val pkgArg = args.optString("package").trim()
                val nameArg = args.optString("name").trim()
                val fresh = args.optBoolean("fresh", false)
                val apps = queryLauncherApps(context)
                val chosenPkg = when {
                    pkgArg.isNotEmpty() -> pkgArg
                    nameArg.isNotEmpty() -> findBestAppMatch(apps, nameArg)
                    else -> null
                }
                if (chosenPkg.isNullOrBlank()) {
                    return ExecutionResult(
                        ok = false,
                        mutatesUi = false,
                        includeScreen = true,
                        payload = JSONObject().put("ok", false).put("error", "app_not_found"),
                    )
                }
                val launch = context.packageManager.getLaunchIntentForPackage(chosenPkg)
                    ?: return ExecutionResult(
                        ok = false,
                        mutatesUi = false,
                        includeScreen = true,
                        payload = JSONObject().put("ok", false).put("error", "app_not_launchable"),
                    )
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (fresh) launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
                val started = startActivitySafe(context, launch)
                return ExecutionResult(
                    ok = started,
                    mutatesUi = started,
                    includeScreen = true,
                    isAppLaunch = started,
                    payload = JSONObject().put("ok", started).put("package", chosenPkg),
                )
            }
            "open_uri" -> {
                val uri = args.optString("uri").trim()
                val refusal = OpenUriPolicy.refusal(uri, context.packageName)
                if (refusal != null) {
                    return ExecutionResult(
                        ok = false,
                        mutatesUi = false,
                        includeScreen = false,
                        payload = JSONObject().put("ok", false).put("error", refusal),
                    )
                }
                val intent = runCatching {
                    when {
                        uri.startsWith("intent:") -> Intent.parseUri(uri, Intent.URI_INTENT_SCHEME).apply {
                            selector = null
                            clipData = null
                        }
                        SETTINGS_ACTION.matches(uri) -> Intent(uri)
                        else -> Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                    }
                }.getOrNull() ?: return ExecutionResult(
                    ok = false,
                    mutatesUi = false,
                    includeScreen = false,
                    payload = JSONObject().put("ok", false).put("error", "invalid_uri"),
                )
                if (intent.component?.packageName == context.packageName ||
                    intent.`package` == context.packageName ||
                    intent.data?.authority?.startsWith(context.packageName) == true
                ) {
                    return ExecutionResult(
                        ok = false,
                        mutatesUi = false,
                        includeScreen = false,
                        payload = JSONObject().put("ok", false).put("error", "blocked_own_package"),
                    )
                }
                intent.flags = OpenUriPolicy.launchFlags(intent.action)
                val started = startActivitySafe(context, intent)
                return ExecutionResult(
                    ok = started,
                    mutatesUi = started,
                    includeScreen = true,
                    isAppLaunch = started,
                    payload = JSONObject().put("ok", started),
                )
            }
            "press_key" -> {
                val key = args.optString("key").lowercase()
                val global = when (key) {
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                    else -> null
                }
                if (global != null) {
                    val ok = performGlobal(global)
                    return ExecutionResult(ok = ok, mutatesUi = ok, includeScreen = true, payload = JSONObject().put("ok", ok))
                }
            }
        }

        val epoch = generation()
        if (epoch < 0 || frameWidth <= 0 || frameHeight <= 0) {
            return ExecutionResult(
                ok = false,
                mutatesUi = false,
                includeScreen = false,
                payload = JSONObject().put("ok", false).put("error", "screen_unavailable_or_sensitive"),
            )
        }

        val elements = lastSnapshot?.elements
        if (name == "type_text") {
            val text = args.optString("text")
            if (text.isEmpty()) {
                return ExecutionResult(false, false, false, payload = JSONObject().put("ok", false).put("error", "empty_text"))
            }
            if (args.has("index") || args.has("target")) {
                val targetEl = resolveElement(args, elements)
                if (args.optBoolean("submit", false) &&
                    VoiceRiskGuard.requiresVoiceConfirmation(targetEl?.label) &&
                    !args.optBoolean("user_confirmed", false)
                ) {
                    return ExecutionResult(
                        ok = false,
                        mutatesUi = false,
                        includeScreen = false,
                        payload = JSONObject()
                            .put("ok", false)
                            .put("confirmation_required", true)
                            .put("target_label", targetEl!!.label)
                            .put("instruction", "Ask the user aloud to confirm before calling again with user_confirmed=true."),
                    )
                }
                val targetPt = resolvePoint(args, elements) ?: return ExecutionResult(
                    false, false, true, payload = JSONObject().put("ok", false).put("error", "element_not_found")
                )
                val fx = toFramePixel(targetPt.first, frameWidth)
                val fy = toFramePixel(targetPt.second, frameHeight)
                val tapped = awaitDispatch(
                    dispatch,
                    "click",
                    JSONObject().put("x", fx).put("y", fy).put("mouse_button", "left").put("input_window", epoch),
                )
                if (!tapped) {
                    return ExecutionResult(false, false, true, payload = JSONObject().put("ok", false).put("error", "focus_tap_failed"))
                }
                delay(220)
            }
            val currentEpoch = generation()
            if (currentEpoch < 0) {
                return ExecutionResult(false, false, false, payload = JSONObject().put("ok", false).put("error", "screen_unavailable_or_sensitive"))
            }
            val typed = awaitDispatch(
                dispatch,
                "type_text",
                JSONObject().put("text", text).put("input_window", currentEpoch),
            )
            if (typed && args.optBoolean("submit", false)) {
                delay(100)
                awaitDispatch(dispatch, "press_key", JSONObject().put("key", "enter").put("input_window", generation()))
            }
            return ExecutionResult(
                ok = typed,
                mutatesUi = typed,
                includeScreen = true,
                payload = JSONObject().put("ok", typed),
            )
        }

        val (method, params, mutatesUi) = when (name) {
            "point_at" -> {
                val pt = resolvePoint(args, elements) ?: return ExecutionResult(
                    false, false, true, payload = JSONObject().put("ok", false).put("error", "element_index_or_xy_required")
                )
                val x = toFramePixel(pt.first, frameWidth)
                val y = toFramePixel(pt.second, frameHeight)
                Triple("skydive_cursor", JSONObject().put("x", x).put("y", y).put("input_window", epoch), false)
            }
            "tap" -> {
                if (args.has("index") || args.has("target")) {
                    val targetEl = resolveElement(args, elements)
                    if (VoiceRiskGuard.requiresVoiceConfirmation(targetEl?.label) &&
                        !args.optBoolean("user_confirmed", false)
                    ) {
                        return ExecutionResult(
                            ok = false,
                            mutatesUi = false,
                            includeScreen = false,
                            payload = JSONObject()
                                .put("ok", false)
                                .put("confirmation_required", true)
                                .put("target_label", targetEl!!.label)
                                .put("instruction", "Ask the user aloud to confirm before calling again with user_confirmed=true."),
                        )
                    }
                }
                val pt = resolvePoint(args, elements) ?: return ExecutionResult(
                    false, false, true, payload = JSONObject().put("ok", false).put("error", "element_index_or_xy_required")
                )
                val x = toFramePixel(pt.first, frameWidth)
                val y = toFramePixel(pt.second, frameHeight)
                val button = if (args.optBoolean("long_press", false)) "right" else "left"
                Triple(
                    "click",
                    JSONObject().put("x", x).put("y", y).put("mouse_button", button).put("input_window", epoch),
                    true,
                )
            }
            "swipe" -> {
                val fx = toFramePixel(args.optInt("from_x", 500), frameWidth)
                val fy = toFramePixel(args.optInt("from_y", 500), frameHeight)
                val tx = toFramePixel(args.optInt("to_x", 500), frameWidth)
                val ty = toFramePixel(args.optInt("to_y", 500), frameHeight)
                Triple(
                    "drag",
                    JSONObject().put("from_x", fx).put("from_y", fy).put("to_x", tx).put("to_y", ty)
                        .put("input_window", epoch),
                    true,
                )
            }
            "scroll" -> {
                val dir = args.optString("direction", "down")
                val pt = resolvePoint(args, elements) ?: (500 to 500)
                val cx = toFramePixel(pt.first, frameWidth)
                val cy = toFramePixel(pt.second, frameHeight)
                val pts = scrollEndpoints(dir, cx, cy, frameWidth, frameHeight)
                Triple(
                    "drag",
                    JSONObject().put("from_x", pts[0]).put("from_y", pts[1])
                        .put("to_x", pts[2]).put("to_y", pts[3]).put("input_window", epoch),
                    true,
                )
            }
            "pinch" -> {
                val cx = toFramePixel(args.optInt("x", 500), frameWidth)
                val cy = toFramePixel(args.optInt("y", 500), frameHeight)
                val zoomIn = !args.optString("zoom", "in").equals("out", ignoreCase = true)
                Triple(
                    "pinch",
                    JSONObject().put("x", cx).put("y", cy).put("zoom_in", zoomIn).put("input_window", epoch),
                    true,
                )
            }
            "press_key" -> {
                val raw = args.optString("key").lowercase()
                val mapped = if (raw == "all_apps") "spotlight" else raw
                Triple("press_key", JSONObject().put("key", mapped).put("input_window", epoch), true)
            }
            "show_banner" -> {
                val text = args.optString("text").trim()
                if (text.isEmpty()) {
                    return ExecutionResult(false, false, false, payload = JSONObject().put("ok", false).put("error", "empty_banner"))
                }
                Triple("skydive_label", JSONObject().put("text", text).put("input_window", epoch), false)
            }
            "draw_hint" -> {
                val p = JSONObject().put("input_window", epoch)
                if (args.optBoolean("clear", false)) {
                    p.put("clear", true)
                } else {
                    val x = toFramePixel(args.optInt("x", 500), frameWidth)
                    val y = toFramePixel(args.optInt("y", 500), frameHeight)
                    val label = args.optString("label").trim()
                    if (label.isNotEmpty()) {
                        p.put("xy", JSONArray().put(x).put(y))
                            .put("text", label)
                            .put("color", "white")
                            .put("size", 24)
                    } else {
                        val r = 24
                        val pts = JSONArray()
                            .put((x - r).coerceAtLeast(0)).put(y)
                            .put(x).put((y - r).coerceAtLeast(0))
                            .put((x + r).coerceAtMost(frameWidth - 1)).put(y)
                            .put(x).put((y + r).coerceAtMost(frameHeight - 1))
                            .put((x - r).coerceAtLeast(0)).put(y)
                        p.put("xy", pts).put("color", "blue").put("size", 6)
                    }
                }
                Triple("skydive_ink", p, false)
            }
            else -> return ExecutionResult(
                ok = false,
                mutatesUi = false,
                includeScreen = false,
                payload = JSONObject().put("ok", false).put("error", "unknown_tool"),
            )
        }

        val ok = awaitDispatch(dispatch, method, params)
        return ExecutionResult(
            ok = ok,
            mutatesUi = mutatesUi && ok,
            includeScreen = mutatesUi,
            payload = JSONObject().put("ok", ok),
        )
    }

    private suspend fun awaitDispatch(
        dispatch: (String, JSONObject, (Boolean) -> Unit) -> Unit,
        method: String,
        params: JSONObject,
    ): Boolean = suspendCancellableCoroutine { cont ->
        dispatch(method, params) { accepted ->
            if (cont.isActive) cont.resume(accepted)
        }
    }

    private fun queryLauncherApps(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .distinctBy { it.activityInfo.packageName }
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .sortedBy { it.second.lowercase() }
    }

    internal fun findBestAppMatch(apps: List<Pair<String, String>>, query: String): String? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        return apps.firstOrNull { (pkg, label) -> label.equals(q, ignoreCase = true) || pkg.equals(q, ignoreCase = true) }?.first
            ?: apps.firstOrNull { (_, label) -> label.lowercase().startsWith(q) }?.first
            ?: apps.firstOrNull { (pkg, label) -> label.lowercase().contains(q) || pkg.lowercase().contains(q) }?.first
    }

    private fun startActivitySafe(context: Context, intent: Intent): Boolean {
        val launcher = SkydiveWindows.instance ?: context
        return try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                launcher.startActivity(intent)
            } else {
                Handler(Looper.getMainLooper()).post { runCatching { launcher.startActivity(intent) } }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun fn(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>,
    ): JSONObject = JSONObject()
        .put("name", name)
        .put("description", description)
        .put(
            "parameters",
            JSONObject()
                .put("type", "OBJECT")
                .put("properties", properties)
                .put("required", JSONArray(required)),
        )

    private fun intProp(description: String) = JSONObject().put("type", "INTEGER").put("description", description)
    private fun boolProp(description: String) = JSONObject().put("type", "BOOLEAN").put("description", description)
    private fun strProp(description: String) = JSONObject().put("type", "STRING").put("description", description)
    private fun strEnumProp(description: String, values: List<String>) = JSONObject()
        .put("type", "STRING")
        .put("description", description)
        .put("enum", JSONArray(values))
}
