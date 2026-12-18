package inc.`fun`.joyride

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.Key
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/**
 * Public-client Google OAuth 2.0 PKCE for Gemini API access.
 *
 * Supports:
 * - Android OAuth Client IDs (no client_secret, custom-scheme redirect `<package>:/oauth2redirect`).
 * - Desktop OAuth Client IDs (optional client_secret, ephemeral 127.0.0.1 loopback redirect).
 */
class GoogleLogin(context: Context) {
    companion object {
        private const val CALLBACK_TIMEOUT_MS = 170_000L
        const val RETURN_SCHEME = "inc.fun.joyride.signin"
        const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
        const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        const val REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke"
        const val SCOPE_GEMINI = "https://www.googleapis.com/auth/generative-language"
        const val SCOPE_CLOUD = "https://www.googleapis.com/auth/cloud-platform"

        internal fun androidRedirectUri(packageName: String) = "$packageName:/oauth2redirect"

        internal fun buildAuthorizeUri(
            clientId: String,
            redirectUri: String,
            state: String,
            codeChallenge: String,
            includeCloudScope: Boolean,
            switching: Boolean,
        ): Uri {
            val scopes = buildList {
                add("openid")
                add("profile")
                add("email")
                add(SCOPE_GEMINI)
                if (includeCloudScope) add(SCOPE_CLOUD)
            }.joinToString(" ")
            return Uri.parse(AUTH_ENDPOINT).buildUpon()
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("scope", scopes)
                .appendQueryParameter("state", state)
                .appendQueryParameter("code_challenge", codeChallenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("access_type", "offline")
                .appendQueryParameter("prompt", if (switching) "select_account consent" else "consent")
                .build()
        }

        internal fun parseEmailFromIdToken(idToken: String?): String? {
            if (idToken.isNullOrBlank()) return null
            val parts = idToken.split('.')
            if (parts.size < 2) return null
            return runCatching {
                val decoded = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                JSONObject(String(decoded, Charsets.UTF_8)).optString("email").takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        internal fun parseErrorCode(errorJson: String?): String? {
            if (errorJson.isNullOrBlank()) return null
            return runCatching {
                val root = JSONObject(errorJson)
                val errObj = root.optJSONObject("error")
                val raw = errObj?.optString("status")?.ifBlank { errObj.optString("code") }
                    ?: (root.opt("error") as? String)
                    ?: ""
                raw.filter { it.isLetterOrDigit() || it == '_' }.take(64).ifEmpty { null }
            }.getOrNull()
        }
    }

    private val packageName = context.packageName
    private val returnMessage = context.getString(R.string.return_to_finish)
    private val declinedMessage = context.getString(R.string.login_cancelled)
    private val store = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    private val config = GeminiConfig(context)
    private val alias = "joyride.login"
    private val refreshLock = Any()

    @Volatile private var pendingRedirect: PendingCustomRedirect? = null

    private data class PendingCustomRedirect(
        val state: String,
        val result: CompletableDeferred<String>,
    )

    val signedIn: Boolean get() = store.contains("session")

    val email: String?
        get() = runCatching { readSession()?.optString("email")?.takeIf { it.isNotBlank() } }.getOrNull()

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun signOut() {
        val token = runCatching {
            readSession()?.let { it.optString("refresh_token").ifBlank { it.optString("access_token") } }
        }.getOrNull()
        store.edit().clear().apply()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
        if (!token.isNullOrBlank()) {
            Thread { runCatching { revokeToken(token) } }.start()
        }
    }

    private fun revokeToken(token: String) {
        val request = URL(REVOKE_ENDPOINT).openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.connectTimeout = 5000
            request.readTimeout = 5000
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            request.outputStream.use { it.write("token=${Uri.encode(token)}".toByteArray(Charsets.UTF_8)) }
            request.responseCode
        } finally {
            request.disconnect()
        }
    }

    private fun encode(bytes: ByteArray) =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun random() = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })

    /** Delivers a custom-scheme redirect URI from AuthTabIntent or MainActivity intent-filter. */
    fun completeRedirect(uri: Uri?): Boolean {
        val pending = pendingRedirect ?: return false
        if (uri == null || uri.scheme != packageName || uri.path != "/oauth2redirect") return false
        if (uri.getQueryParameter("state") != pending.state) return false
        val code = uri.getQueryParameter("code")?.takeIf {
            it.isNotBlank() && uri.getQueryParameter("error") == null
        }
        if (code != null) pending.result.complete(code)
        else pending.result.completeExceptionally(Denied())
        pendingRedirect = null
        return true
    }

    fun cancelRedirect() {
        pendingRedirect?.let {
            pendingRedirect = null
            it.result.completeExceptionally(Denied())
        }
    }

    suspend fun login(
        switching: Boolean = false,
        openBrowser: suspend (url: Uri, returnScheme: String, cancel: () -> Unit) -> Boolean,
        awaitReturn: suspend () -> Unit,
    ) {
        val clientId = config.clientId.ifBlank { throw MissingClientId() }
        val clientSecret = config.clientSecret
        val state = random()
        val verifier = random()
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val useLoopback = config.usesLoopback

        val (redirectUri, code) = if (useLoopback) {
            receiveLoopbackCode(clientId, state, challenge, switching, openBrowser)
        } else {
            val redirect = androidRedirectUri(packageName)
            val uri = buildAuthorizeUri(
                clientId = clientId,
                redirectUri = redirect,
                state = state,
                codeChallenge = challenge,
                includeCloudScope = config.includeCloudScope,
                switching = switching,
            )
            val result = CompletableDeferred<String>()
            pendingRedirect = PendingCustomRedirect(state, result)
            try {
                openBrowser(uri, packageName) { cancelRedirect() }
                redirect to result.await()
            } finally {
                if (pendingRedirect?.state == state) pendingRedirect = null
            }
        }

        // Hold the one-time authorization code only in memory until the app returns to foreground.
        awaitReturn()
        val fields = buildMap {
            put("grant_type", "authorization_code")
            put("code", code)
            put("redirect_uri", redirectUri)
            put("code_verifier", verifier)
        }
        exchangeWithRetry(fields, clientId, clientSecret)
    }

    /** Retry transient socket errors briefly while Android restores network access after browser return. */
    private suspend fun exchangeWithRetry(
        fields: Map<String, String>,
        clientId: String,
        clientSecret: String,
    ): String {
        for (waitMs in listOf(500L, 1000L, 2000L)) {
            try {
                return exchange(fields, clientId, clientSecret)
            } catch (_: IOException) {
                delay(waitMs)
            }
        }
        return exchange(fields, clientId, clientSecret)
    }

    private suspend fun receiveLoopbackCode(
        clientId: String,
        state: String,
        challenge: String,
        switching: Boolean,
        openBrowser: suspend (url: Uri, returnScheme: String, cancel: () -> Unit) -> Boolean,
    ): Pair<String, String> {
        ServerSocket().use { server ->
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            val redirect = "http://127.0.0.1:${server.localPort}/auth/callback"
            val url = buildAuthorizeUri(
                clientId = clientId,
                redirectUri = redirect,
                state = state,
                codeChallenge = challenge,
                includeCloudScope = config.includeCloudScope,
                switching = switching,
            )
            val autoReturn = openBrowser(url, RETURN_SCHEME, server::close)
            val until = android.os.SystemClock.elapsedRealtime() + CALLBACK_TIMEOUT_MS
            while (android.os.SystemClock.elapsedRealtime() < until) {
                val connection = try {
                    server.soTimeout = (until - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
                    server.accept()
                } catch (failure: SocketException) {
                    if (server.isClosed) throw Denied()
                    throw failure
                }
                connection.use client@{ socket ->
                    socket.soTimeout = 3000
                    val line = runCatching {
                        val input = socket.getInputStream().buffered()
                        buildString {
                            while (length < 16384 && android.os.SystemClock.elapsedRealtime() < until) {
                                val c = input.read()
                                if (c < 0 || c == 10) break
                                append(c.toChar())
                            }
                        }
                    }.getOrNull() ?: return@client
                    if (!line.startsWith("GET /auth/callback?")) return@client
                    val uri = Uri.parse(line.split(" ")[1])
                    if (uri.getQueryParameter("state") != state) return@client
                    val code = uri.getQueryParameter("code")?.takeIf {
                        it.isNotBlank() && uri.getQueryParameter("error") == null
                    }
                    val body = (if (code != null) returnMessage else declinedMessage).toByteArray(Charsets.UTF_8)
                    runCatching {
                        val output = socket.getOutputStream()
                        val status = if (autoReturn) "302 Found\r\nLocation: $RETURN_SCHEME://complete" else "200 OK"
                        output.write(
                            ("HTTP/1.1 $status\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                                "Content-Type: text/plain; charset=utf-8\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n")
                                .toByteArray()
                        )
                        output.write(body)
                    }
                    return redirect to (code ?: throw Denied())
                }
            }
            throw SocketTimeoutException("Sign-in expired")
        }
    }

    class MissingClientId : Exception()
    class Denied : Exception()
    class ExchangeFailed(val status: Int, val code: String? = null) : Exception()

    private fun readSession(): JSONObject? {
        val encoded = store.getString("session", null) ?: return null
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
        return JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
    }

    fun access(refresh: Boolean): String = synchronized(refreshLock) {
        val auth = readSession() ?: throw ExchangeFailed(401, "not_signed_in")
        if (!refresh && auth.getLong("expires") > System.currentTimeMillis() + 60_000) {
            return auth.getString("access_token")
        }
        val refreshToken = auth.optString("refresh_token")
        if (refreshToken.isBlank()) {
            store.edit().clear().apply()
            throw ExchangeFailed(401, "missing_refresh_token")
        }
        val clientId = auth.optString("client_id").ifBlank { config.clientId }
        val clientSecret = config.clientSecret
        try {
            return exchange(
                fields = mapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken),
                clientId = clientId,
                clientSecret = clientSecret,
                existingEmail = auth.optString("email").ifBlank { null },
            )
        } catch (e: ExchangeFailed) {
            if (e.status == 400 || e.status == 401) {
                store.edit().clear().apply()
            }
            throw e
        }
    }

    private fun exchange(
        fields: Map<String, String>,
        clientId: String,
        clientSecret: String,
        existingEmail: String? = null,
    ): String {
        val request = URL(TOKEN_ENDPOINT).openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.connectTimeout = 10000
            request.readTimeout = 15000
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            request.setRequestProperty("Accept", "application/json")
            val allFields = buildMap {
                putAll(fields)
                put("client_id", clientId)
                if (clientSecret.isNotBlank()) put("client_secret", clientSecret)
            }
            val body = allFields.entries.joinToString("&") { (k, v) -> "$k=${Uri.encode(v)}" }
            request.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = request.responseCode
            if (status != 200) {
                val errorText = runCatching {
                    request.errorStream?.use { String(it.readNBytes(16384), Charsets.UTF_8) }
                }.getOrNull()
                throw ExchangeFailed(status, parseErrorCode(errorText))
            }
            val result = request.inputStream.use { JSONObject(String(it.readNBytes(131072), Charsets.UTF_8)) }
            val access = result.getString("access_token")
            val email = parseEmailFromIdToken(result.optString("id_token")) ?: existingEmail
            val auth = JSONObject()
                .put("access_token", access)
                .put("refresh_token", result.optString("refresh_token").ifEmpty { fields["refresh_token"].orEmpty() })
                .put("expires", System.currentTimeMillis() + result.optLong("expires_in", 3600) * 1000)
                .put("client_id", clientId)
            if (!email.isNullOrBlank()) auth.put("email", email)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val bytes = cipher.iv + cipher.doFinal(auth.toString().toByteArray(Charsets.UTF_8))
            check(store.edit().putString("session", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
            return access
        } finally {
            request.disconnect()
        }
    }
}
