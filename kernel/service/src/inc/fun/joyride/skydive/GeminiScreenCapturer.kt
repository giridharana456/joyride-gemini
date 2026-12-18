package inc.`fun`.joyride.skydive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import java.io.ByteArrayOutputStream

/** Captures the Android screen via MediaProjection into throttled JPEG frames for Gemini Live. */
internal class GeminiScreenCapturer(
    private val context: Context,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
    private val generation: () -> Long,
    private val onScreenResize: () -> Unit,
    private val onFrameReady: (epoch: Long, stamp: Long, width: Int, height: Int, jpegBase64: String?) -> Unit,
    private val onStopped: () -> Unit,
) : AutoCloseable {
    companion object {
        private const val FRAME_INTERVAL_MS = 1000L
        private const val MIN_BURST_INTERVAL_MS = 150L
        private const val JPEG_QUALITY = 70

        // Keep the same pixel budget in both orientations and even dimensions.
        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val longEdge = 270 * maxOf(width, height) / minOf(width, height) * 2
            return if (width > height) longEdge to 540 else 540 to longEdge
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Gemini-screen").apply { start() }
    private val handler = Handler(thread.looper)
    private val densityDpi = context.resources.displayMetrics.densityDpi

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null

    @Volatile private var closed = false
    @Volatile private var lastSentAt = 0L
    @Volatile private var lastSentEpoch = -1L
    @Volatile private var forceNext = true

    fun start() {
        val manager = context.getSystemService(MediaProjectionManager::class.java)!!
        val mediaProjection = manager.getMediaProjection(Activity.RESULT_OK, permission)
            ?: error("MediaProjection unavailable")
        projection = mediaProjection
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (!closed) main.post { onStopped() }
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (!closed) main.post { onScreenResize() }
            }
        }, main)

        val imageReader = createReader(size.first, size.second)
        reader = imageReader
        display = mediaProjection.createVirtualDisplay(
            "Joyride-Gemini",
            size.first,
            size.second,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface,
            null,
            handler,
        )
    }

    fun requestImmediateFrame() {
        forceNext = true
    }

    fun resize(next: Pair<Int, Int>) {
        if (closed || next == size) return
        handler.post {
            if (closed || next == size) return@post
            size = next
            val oldReader = reader
            val nextReader = createReader(next.first, next.second)
            reader = nextReader
            display?.resize(next.first, next.second, densityDpi)
            display?.surface = nextReader.surface
            oldReader?.close()
            forceNext = true
        }
    }

    private fun createReader(width: Int, height: Int): ImageReader {
        return ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ r -> processLatestImage(r) }, handler)
        }
    }

    private fun processLatestImage(r: ImageReader) {
        if (closed) return
        val image = r.acquireLatestImage() ?: return
        try {
            val epoch = generation()
            if (epoch < 0) return
            val w = image.width
            val h = image.height
            if (w <= 0 || h <= 0) return

            val now = SystemClock.elapsedRealtime()
            val epochChanged = epoch != lastSentEpoch
            val shouldSendImage = when {
                forceNext && (now - lastSentAt) >= MIN_BURST_INTERVAL_MS -> true
                epochChanged && (now - lastSentAt) >= MIN_BURST_INTERVAL_MS -> true
                (now - lastSentAt) >= FRAME_INTERVAL_MS -> true
                else -> false
            }

            if (!shouldSendImage) {
                onFrameReady(epoch, now, w, h, null)
                return
            }

            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * w
            val rawBitmap = Bitmap.createBitmap(
                w + rowPadding / pixelStride,
                h,
                Bitmap.Config.ARGB_8888,
            )
            rawBitmap.copyPixelsFromBuffer(plane.buffer)
            val cropped = if (rowPadding == 0) rawBitmap else Bitmap.createBitmap(rawBitmap, 0, 0, w, h)
            val jpegBytes = ByteArrayOutputStream(32768).use { out ->
                cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                out.toByteArray()
            }
            if (cropped !== rawBitmap) cropped.recycle()
            rawBitmap.recycle()

            lastSentAt = now
            lastSentEpoch = epoch
            forceNext = false
            val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            onFrameReady(epoch, now, w, h, base64)
        } finally {
            image.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.post {
            runCatching { display?.release() }
            runCatching { reader?.close() }
            runCatching { projection?.stop() }
            display = null
            reader = null
            projection = null
            thread.quitSafely()
        }
    }
}
