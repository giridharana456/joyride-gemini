package inc.`fun`.joyride.skydive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.view.KeyEvent
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Hands-free Android device utilities for voice-only control:
 * device status, media playback keys, stream volume, and camera flashlight.
 */
internal object VoiceDeviceTools {
    fun deviceStatus(context: Context): JSONObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) (level * 100f / scale).roundToInt() else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val network = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "connected"
        }

        val audio = context.getSystemService(AudioManager::class.java)
        val ringer = when (audio?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            AudioManager.RINGER_MODE_NORMAL -> "normal"
            else -> "unknown"
        }
        val mediaPct = if (audio != null) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
        } else -1

        return JSONObject()
            .put("ok", true)
            .put("battery_pct", batteryPct)
            .put("charging", charging)
            .put("network", network)
            .put("ringer_mode", ringer)
            .put("media_volume_pct", mediaPct)
            .put("music_active", audio?.isMusicActive == true)
    }

    fun setFlashlight(context: Context, on: Boolean): JSONObject {
        val manager = context.getSystemService(CameraManager::class.java)
            ?: return JSONObject().put("ok", false).put("error", "camera_service_unavailable")
        return try {
            var chosenId: String? = null
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (!hasFlash) continue
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    chosenId = id
                    break
                }
                if (chosenId == null) chosenId = id
            }
            if (chosenId == null) {
                JSONObject().put("ok", false).put("error", "no_flash_hardware")
            } else {
                manager.setTorchMode(chosenId, on)
                JSONObject().put("ok", true).put("flashlight_on", on)
            }
        } catch (_: Exception) {
            JSONObject().put("ok", false).put("error", "flashlight_busy_or_unavailable")
        }
    }

    fun setVolume(context: Context, streamName: String, percent: Int): JSONObject {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return JSONObject().put("ok", false).put("error", "audio_service_unavailable")
        val stream = when (streamName.lowercase()) {
            "media", "music" -> AudioManager.STREAM_MUSIC
            "ring", "ringer" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> return JSONObject().put("ok", false).put("error", "unknown_stream")
        }
        val clamped = percent.coerceIn(0, 100)
        val min = audio.getStreamMinVolume(stream)
        val max = audio.getStreamMaxVolume(stream)
        val target = min + ((max - min) * (clamped / 100f)).roundToInt()
        return try {
            audio.setStreamVolume(stream, target, 0)
            JSONObject().put("ok", true).put("stream", streamName.lowercase()).put("percent", clamped)
        } catch (_: SecurityException) {
            JSONObject().put("ok", false).put("error", "blocked_by_do_not_disturb")
        }
    }

    fun mediaControl(context: Context, action: String): JSONObject {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return JSONObject().put("ok", false).put("error", "audio_service_unavailable")
        val keyCode = when (action.lowercase()) {
            "play_pause", "play", "pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return JSONObject().put("ok", false).put("error", "unknown_media_action")
        }
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return JSONObject().put("ok", true).put("action", action.lowercase())
    }

    fun copyText(context: Context, text: String): JSONObject {
        if (text.isEmpty()) return JSONObject().put("ok", false).put("error", "empty_text")
        val cm = context.getSystemService(ClipboardManager::class.java)
            ?: return JSONObject().put("ok", false).put("error", "clipboard_unavailable")
        cm.setPrimaryClip(ClipData.newPlainText("Joyride", text))
        return JSONObject().put("ok", true).put("length", text.length)
    }

    fun setTimer(context: Context, seconds: Int, label: String?): JSONObject {
        if (seconds <= 0 || seconds > 86400) {
            return JSONObject().put("ok", false).put("error", "invalid_duration_seconds")
        }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
        return launchClockIntent(context, intent, JSONObject().put("ok", true).put("seconds", seconds))
    }

    fun setAlarm(context: Context, hour: Int, minute: Int, label: String?): JSONObject {
        if (hour !in 0..23 || minute !in 0..59) {
            return JSONObject().put("ok", false).put("error", "invalid_time")
        }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
        return launchClockIntent(context, intent, JSONObject().put("ok", true).put("hour", hour).put("minute", minute))
    }

    private fun launchClockIntent(context: Context, intent: Intent, successPayload: JSONObject): JSONObject {
        if (intent.resolveActivity(context.packageManager) == null) {
            return JSONObject().put("ok", false).put("error", "no_clock_app_installed")
        }
        val launcher = SkydiveWindows.instance ?: context
        return try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                launcher.startActivity(intent)
            } else {
                Handler(Looper.getMainLooper()).post { runCatching { launcher.startActivity(intent) } }
            }
            successPayload
        } catch (_: Exception) {
            JSONObject().put("ok", false).put("error", "could_not_open_clock")
        }
    }
}
