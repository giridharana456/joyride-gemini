package inc.`fun`.joyride.skydive

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.GeminiConfig
import inc.`fun`.joyride.GoogleLogin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Gemini Live API WebSocket client replacing OpenAI Skydive WebRTC signaling/transport.
 * Authenticates exclusively with the user's Google OAuth Bearer token.
 */
internal class GeminiLivePeer(
    private val owner: SkydiveForeground,
    private val task: String,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
) : AutoCloseable {
    companion object {
        const val LIVE_WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        internal fun buildSetupMessage(
            model: String,
            voiceName: String,
            voice: Boolean,
            liveCaptions: Boolean = true,
        ): JSONObject {
            val modalities = JSONArray().apply {
                put(if (voice) "AUDIO" else "TEXT")
            }
            val generationConfig = JSONObject().put("responseModalities", modalities)
            if (voice) {
                generationConfig.put(
                    "speechConfig",
                    JSONObject().put(
                        "voiceConfig",
                        JSONObject().put(
                            "prebuiltVoiceConfig",
                            JSONObject().put("voiceName", voiceName),
                        ),
                    ),
                )
            }
            val setup = JSONObject()
                .put("model", GeminiConfig.normalizeModel(model))
                .put("generationConfig", generationConfig)
                .put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", GeminiTools.systemInstruction())),
                    ),
                )
                .put(
                    "tools",
                    JSONArray().put(
                        JSONObject().put("functionDeclarations", GeminiTools.declarationsJson()),
                    ),
                )
            if (voice && liveCaptions) {
                setup.put("outputAudioTranscription", JSONObject())
            }
            return JSONObject().put("setup", setup)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Gemini-Live") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val login = GoogleLogin(owner)
    private val config = GeminiConfig(owner)
    private val voice = true

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var audio: GeminiAudio? = null
    @Volatile private var capturer: GeminiScreenCapturer? = null
    @Volatile private var closed = false
    @Volatile private var setupDone = false
    @Volatile private var frameWidth = size.first
    @Volatile private var frameHeight = size.second

    private val cancelledCalls = Collections.synchronizedSet(HashSet<String>())
    @Volatile private var lastSnapshot: ScreenTreeReader.Snapshot? = null
    private var lastActionSig: String? = null
    private var lastActionFingerprint: Int = 0
    private var repeatActionCount = 0
    private val captionBuffer = StringBuilder()
    @Volatile private var lastCaptionAt = 0L

    fun start() {
        scope.launch {
            try {
                connectWithRetry()
            } catch (e: GoogleLogin.ExchangeFailed) {
                Log.w("Joyride", "Google OAuth failed: HTTP ${e.status}")
                finish("Google sign-in expired. Please sign in again.", denied = e.status == 400 || e.status == 401)
            } catch (e: HttpStatusException) {
                if (e.code == 401 || e.code == 403) {
                    finish("Gemini access denied (HTTP ${e.code})", denied = true)
                } else {
                    finish("Gemini HTTP ${e.code}")
                }
            } catch (e: Exception) {
                Log.w("Joyride", "Gemini Live failed: ${e.javaClass.simpleName}")
                finish("Couldn't connect to Gemini Live")
            }
        }
    }

    private class HttpStatusException(val code: Int) : Exception()

    private suspend fun connectWithRetry() {
        var token = login.access(refresh = false)
        try {
            openSocketAndSetup(token)
        } catch (e: HttpStatusException) {
            if (e.code != 401 || closed) throw e
            token = login.access(refresh = true)
            openSocketAndSetup(token)
        }
    }

    private suspend fun openSocketAndSetup(accessToken: String) {
        val opened = CompletableDeferred<Unit>()
        val setupReady = CompletableDeferred<Unit>()
        val reqBuilder = Request.Builder()
            .url(LIVE_WS_URL)
            .header("Authorization", "Bearer $accessToken")
        if (config.projectId.isNotBlank()) {
            reqBuilder.header("x-goog-user-project", config.projectId)
        }

        val ws = http.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
                val setup = buildSetupMessage(config.model, config.voiceName, voice, config.liveCaptions)
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerPayload(text, setupReady)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerPayload(bytes.utf8(), setupReady)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!setupReady.isCompleted) {
                    setupReady.completeExceptionally(IllegalStateException("WebSocket closed ($code)"))
                } else if (!closed) {
                    finish(if (code == 1000) null else "Gemini session closed ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                val err = if (httpCode != null) HttpStatusException(httpCode) else t
                if (!opened.isCompleted) opened.completeExceptionally(err)
                if (!setupReady.isCompleted) setupReady.completeExceptionally(err)
                else if (!closed) finish(if (httpCode != null) "Gemini HTTP $httpCode" else "Connection lost")
            }
        })
        socket = ws
        withTimeout(owner.handshake.toLong()) {
            opened.await()
            setupReady.await()
        }
    }

    private fun handleServerPayload(raw: String, setupReady: CompletableDeferred<Unit>) {
        if (closed) return
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        json.optJSONObject("error")?.let { err ->
            val code = err.optInt("code", 500)
            val exc = HttpStatusException(code)
            if (!setupReady.isCompleted) setupReady.completeExceptionally(exc)
            else finish("Gemini error (HTTP $code)", denied = code == 403)
            return
        }
        if (json.has("setupComplete")) {
            if (!setupDone) {
                setupDone = true
                setupReady.complete(Unit)
                activateMedia()
            }
            return
        }
        json.optJSONObject("serverContent")?.let { content ->
            if (content.optBoolean("interrupted", false)) {
                audio?.interrupt()
                captionBuffer.setLength(0)
            }
            val turn = content.optJSONObject("modelTurn")
            val parts = turn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType")
                    val data = inline.optString("data")
                    if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                        val pcm = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: continue
                        audio?.enqueuePcm(pcm)
                    }
                }
            }
            if (config.liveCaptions) {
                val tx = content.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                if (tx.isNotEmpty()) {
                    captionBuffer.append(tx)
                    val text = captionBuffer.toString().trim()
                    val now = android.os.SystemClock.uptimeMillis()
                    if (text.isNotEmpty() && (now - lastCaptionAt >= 280L || content.optBoolean("turnComplete", false))) {
                        lastCaptionAt = now
                        val display = if (text.length > 160) "…" + text.takeLast(159) else text
                        main.post { if (!closed) owner.announceCaption(display) }
                    }
                }
                if (content.optBoolean("turnComplete", false) && captionBuffer.isNotEmpty()) {
                    val finalText = captionBuffer.toString().trim()
                    captionBuffer.setLength(0)
                    if (finalText.isNotEmpty()) {
                        val display = if (finalText.length > 160) "…" + finalText.takeLast(159) else finalText
                        main.post { if (!closed) owner.announceCaption(display) }
                    }
                }
            }
        }
        if (json.has("goAway")) {
            main.post { if (!closed) owner.announceCaption("Session wrapping up…") }
        }
        json.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            for (i in 0 until ids.length()) {
                val id = ids.optString(i)
                if (id.isNotEmpty()) cancelledCalls.add(id)
            }
        }
        json.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            scope.launch { handleToolCalls(calls) }
        }
    }

    private fun activateMedia() {
        if (closed) return
        val screenCapturer = GeminiScreenCapturer(
            context = owner,
            permission = permission,
            size = size,
            generation = { owner.generation },
            onScreenResize = { owner.observe() },
            onFrameReady = { epoch, stamp, w, h, jpegBase64 ->
                if (closed) return@GeminiScreenCapturer
                main.post {
                    if (closed) return@post
                    val accepted = owner.frame(epoch, stamp, w, h)
                    if (accepted && jpegBase64 != null) {
                        frameWidth = w
                        frameHeight = h
                        sendRealtimeChunk("image/jpeg", jpegBase64)
                    }
                }
            },
            onStopped = { finish(null) },
        )
        capturer = screenCapturer
        try {
            screenCapturer.start()
        } catch (e: Exception) {
            Log.w("Joyride", "Screen capture start failed: ${e.javaClass.simpleName}")
            finish("Screen capture failed")
            return
        }

        val geminiAudio = GeminiAudio(
            onMicChunk = { base64Pcm -> sendRealtimeChunk("audio/pcm;rate=16000", base64Pcm) },
            onError = { msg -> finish(msg) },
        )
        audio = geminiAudio
        geminiAudio.start()

        main.post { if (!closed) owner.connected(true) }
    }

    private suspend fun handleToolCalls(calls: JSONArray) {
        val responses = JSONArray()
        var anyMutated = false
        var anyIncludeScreen = false
        var anyAppLaunch = false
        var lastMutatingSig: String? = null
        val preFingerprint = lastSnapshot?.fingerprint ?: 0
        for (i in 0 until calls.length()) {
            if (closed) return
            val call = calls.optJSONObject(i) ?: continue
            val id = call.optString("id")
            val name = call.optString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            if (id.isEmpty() || name.isEmpty()) continue
            if (cancelledCalls.remove(id)) {
                responses.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("response", JSONObject().put("output", JSONObject().put("ok", false).put("error", "cancelled"))),
                )
                continue
            }
            val result = GeminiTools.execute(
                context = owner,
                name = name,
                args = args,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                lastSnapshot = lastSnapshot,
                generation = { owner.generation },
                dispatch = { method, params, done -> main.post { owner.dispatch(method, params, done) } },
                performGlobal = { action -> SkydiveWindows.instance?.performGlobalAction(action) == true },
                stopSession = { finish(null) },
                settleUi = { isApp -> settleAfterUi(isApp) },
                captureSnapshot = { captureScreenSnapshot() },
            )
            if (result.mutatesUi) {
                anyMutated = true
                lastMutatingSig = "$name:${args}"
            }
            if (result.includeScreen) anyIncludeScreen = true
            if (result.isAppLaunch) anyAppLaunch = true
            responses.put(
                JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("response", JSONObject().put("output", result.payload)),
            )
        }
        if (closed || responses.length() == 0) return
        if (anyMutated) {
            settleAfterUi(anyAppLaunch)
            capturer?.requestImmediateFrame()
        }
        if (anyIncludeScreen && !closed) {
            val snap = captureScreenSnapshot()
            if (snap != null) {
                val loopWarn = if (lastMutatingSig != null && preFingerprint != 0 && snap.fingerprint == preFingerprint &&
                    lastMutatingSig == lastActionSig && preFingerprint == lastActionFingerprint
                ) {
                    ++repeatActionCount >= 2
                } else {
                    repeatActionCount = if (lastMutatingSig != null && snap.fingerprint == preFingerprint) 1 else 0
                    false
                }
                if (lastMutatingSig != null) {
                    lastActionSig = lastMutatingSig
                    lastActionFingerprint = snap.fingerprint
                }
                lastSnapshot = snap
                val lastResp = responses.optJSONObject(responses.length() - 1)
                    ?.optJSONObject("response")
                    ?.optJSONObject("output")
                if (lastResp != null) {
                    if (!snap.app.isNullOrBlank()) lastResp.put("app", snap.app)
                    if (snap.text.isNotBlank()) lastResp.put("screen", snap.text)
                    if (loopWarn) lastResp.put("loop_warning", "screen_unchanged_try_different_approach")
                }
            }
        }
        sendJson(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)))
    }

    /** Wait until Android accessibility events go quiet (up to cap) so Gemini sees the settled UI. */
    private suspend fun settleAfterUi(isAppLaunch: Boolean) {
        val capMs = if (isAppLaunch) 1500L else 900L
        val quietMs = 220L
        val initialDelayMs = if (isAppLaunch) 350L else 180L
        val deadline = android.os.SystemClock.uptimeMillis() + capMs
        delay(initialDelayMs)
        while (!closed) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now >= deadline) break
            val last = SkydiveWindows.instance?.lastEventAt ?: 0L
            if (now - last >= quietMs) break
            delay(60L)
        }
    }

    private suspend fun captureScreenSnapshot(): ScreenTreeReader.Snapshot? {
        val ax = SkydiveWindows.instance ?: return null
        val deferred = CompletableDeferred<ScreenTreeReader.Snapshot?>()
        main.post {
            deferred.complete(if (closed) null else runCatching { ScreenTreeReader.capture(ax) }.getOrNull())
        }
        return deferred.await()
    }

    private fun sendRealtimeChunk(mimeType: String, base64Data: String) {
        if (closed || !setupDone) return
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", mimeType)
                        .put("data", base64Data),
                ),
            ),
        )
        sendJson(payload)
    }

    private fun sendJson(obj: JSONObject) {
        if (closed) return
        val ok = socket?.send(obj.toString()) == true
        if (!ok && !closed) finish("Connection lost")
    }

    fun interrupt() {
        capturer?.requestImmediateFrame()
    }

    fun resize(next: Pair<Int, Int>) {
        if (closed || next == size) return
        size = next
        frameWidth = next.first
        frameHeight = next.second
        capturer?.resize(next)
    }

    private fun finish(reason: String?, denied: Boolean = false) {
        main.post { if (!closed) owner.end(reason, accessDenied = denied) }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { audio?.close() }
        runCatching { capturer?.close() }
        runCatching { socket?.close(1000, "Session ended") }
        audio = null
        capturer = null
        socket = null
        scope.launch {
            http.dispatcher.executorService.shutdown()
            worker.close()
        }
    }
}
