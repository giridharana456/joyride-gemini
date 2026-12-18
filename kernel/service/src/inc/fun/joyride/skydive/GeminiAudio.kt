package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Base64
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bidirectional raw 16-bit PCM audio for Gemini Live API:
 * - Mic capture: 16 kHz mono PCM -> Base64 chunks
 * - Speaker playback: 24 kHz mono PCM with instant flush on barge-in
 */
internal class GeminiAudio(
    private val onMicChunk: (String) -> Unit,
    private val onError: (String) -> Unit,
) : AutoCloseable {
    companion object {
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        private const val INPUT_CHUNK_BYTES = 1600 // 50ms at 16 kHz mono 16-bit
    }

    @Volatile private var closed = false
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(256)
    private val trackLock = Any()
    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var track: AudioTrack? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (closed) return
        startPlayback()
        startCapture()
    }

    @SuppressLint("MissingPermission")
    private fun startCapture() {
        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuf, INPUT_CHUNK_BYTES * 4)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onError("Microphone initialization failed")
            return
        }
        recorder = record
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                    enabled = true
                    aec = this
                }
            }.onFailure { Log.w("Joyride", "AcousticEchoCanceler unavailable") }
        }
        record.startRecording()
        recordThread = Thread({
            val buf = ByteArray(INPUT_CHUNK_BYTES)
            while (!closed) {
                val read = record.read(buf, 0, buf.size)
                if (read > 0 && !closed) {
                    val encoded = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    onMicChunk(encoded)
                } else if (read < 0) {
                    if (!closed) onError("Microphone read failed")
                    break
                }
            }
        }, "Gemini-mic").apply { start() }
    }

    private fun startPlayback() {
        val minBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUTPUT_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, OUTPUT_SAMPLE_RATE / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            audioTrack.release()
            onError("Audio playback initialization failed")
            return
        }
        track = audioTrack
        audioTrack.play()
        playThread = Thread({
            while (!closed) {
                val chunk = try {
                    playbackQueue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                synchronized(trackLock) {
                    if (!closed && audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack.write(chunk, 0, chunk.size)
                    }
                }
            }
        }, "Gemini-speaker").apply { start() }
    }

    fun enqueuePcm(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        if (!playbackQueue.offer(pcm)) {
            playbackQueue.poll()
            playbackQueue.offer(pcm)
        }
    }

    /** Clears queued output audio immediately when the user interrupts Gemini. */
    fun interrupt() {
        playbackQueue.clear()
        synchronized(trackLock) {
            val audioTrack = track ?: return
            if (!closed && audioTrack.state == AudioTrack.STATE_INITIALIZED) {
                runCatching {
                    audioTrack.pause()
                    audioTrack.flush()
                    audioTrack.play()
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        playbackQueue.clear()
        recordThread?.interrupt()
        playThread?.interrupt()
        runCatching { recorder?.stop() }
        runCatching { aec?.release() }
        runCatching { recorder?.release() }
        synchronized(trackLock) {
            runCatching { track?.pause() }
            runCatching { track?.flush() }
            runCatching { track?.release() }
            track = null
        }
        recorder = null
        aec = null
    }
}
