package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.util.Base64
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** User and build configuration for Google OAuth and Gemini Live API. */
class GeminiConfig(context: Context) {
    companion object {
        const val DEFAULT_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_VOICE = "Puck"

        val MODEL_PRESETS = listOf(
            "models/gemini-2.5-flash-native-audio-preview-12-2025",
            "models/gemini-live-2.5-flash-native-audio",
            "models/gemini-live-1",
            "models/gemini-2.0-flash-live-001",
        )

        val VOICE_PRESETS = listOf("Puck", "Charon", "Kore", "Fenrir", "Aoede")

        private const val KEY_ALIAS = "joyride.gemini.config"
        private const val PREF_CLIENT_ID = "client_id"
        private const val PREF_CLIENT_SECRET_ENC = "client_secret_enc"
        private const val PREF_PROJECT_ID = "project_id"
        private const val PREF_MODEL = "model"
        private const val PREF_VOICE = "voice"
        private const val PREF_CLOUD_SCOPE = "cloud_scope"
        private const val PREF_LIVE_CAPTIONS = "live_captions"

        fun normalizeModel(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return DEFAULT_MODEL
            return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
        }

        fun looksLikeClientId(raw: String): Boolean {
            val trimmed = raw.trim()
            return trimmed.endsWith(".apps.googleusercontent.com") && !trimmed.contains(' ')
        }
    }

    private val prefs = context.getSharedPreferences("gemini_config", Context.MODE_PRIVATE)
    private val buildClientId = BuildConfig.GOOGLE_OAUTH_CLIENT_ID.trim()

    val clientId: String
        get() = prefs.getString(PREF_CLIENT_ID, null)?.trim()?.ifEmpty { null } ?: buildClientId

    val clientSecret: String
        get() = decryptSecret(prefs.getString(PREF_CLIENT_SECRET_ENC, null))

    val projectId: String
        get() = prefs.getString(PREF_PROJECT_ID, null)?.trim().orEmpty()

    val model: String
        get() = normalizeModel(prefs.getString(PREF_MODEL, null).orEmpty())

    val voiceName: String
        get() = prefs.getString(PREF_VOICE, null)?.trim()?.ifEmpty { null } ?: DEFAULT_VOICE

    val includeCloudScope: Boolean
        get() = prefs.getBoolean(PREF_CLOUD_SCOPE, false) || projectId.isNotEmpty()

    val liveCaptions: Boolean
        get() = prefs.getBoolean(PREF_LIVE_CAPTIONS, true)

    val isConfigured: Boolean
        get() = clientId.isNotBlank()

    val usesLoopback: Boolean
        get() = clientSecret.isNotBlank()

    fun save(
        clientId: String,
        clientSecret: String = "",
        projectId: String = "",
        model: String = DEFAULT_MODEL,
        voiceName: String = DEFAULT_VOICE,
        includeCloudScope: Boolean = false,
        liveCaptions: Boolean = this.liveCaptions,
    ) {
        val cleanId = clientId.trim()
        val cleanSecret = clientSecret.trim()
        val editor = prefs.edit()
        if (cleanId.isEmpty()) editor.remove(PREF_CLIENT_ID) else editor.putString(PREF_CLIENT_ID, cleanId)
        if (cleanSecret.isEmpty()) editor.remove(PREF_CLIENT_SECRET_ENC)
        else editor.putString(PREF_CLIENT_SECRET_ENC, encryptSecret(cleanSecret))
        val cleanProject = projectId.trim()
        if (cleanProject.isEmpty()) editor.remove(PREF_PROJECT_ID) else editor.putString(PREF_PROJECT_ID, cleanProject)
        editor.putString(PREF_MODEL, normalizeModel(model))
        editor.putString(PREF_VOICE, voiceName.trim().ifEmpty { DEFAULT_VOICE })
        editor.putBoolean(PREF_CLOUD_SCOPE, includeCloudScope)
        editor.putBoolean(PREF_LIVE_CAPTIONS, liveCaptions)
        editor.apply()
    }

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(KEY_ALIAS, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    private fun encryptSecret(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun decryptSecret(encoded: String?): String {
        if (encoded.isNullOrBlank()) return ""
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
        }.getOrDefault("")
    }
}
