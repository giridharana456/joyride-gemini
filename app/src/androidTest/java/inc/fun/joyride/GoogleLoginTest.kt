package inc.`fun`.joyride

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.Socket

class GoogleLoginTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val config = GeminiConfig(context)

    private class StopBeforeExchange : Exception()

    private fun withTempConfig(clientId: String, secret: String, block: () -> Unit) {
        val oldId = config.clientId
        val oldSecret = config.clientSecret
        val oldProject = config.projectId
        val oldModel = config.model
        val oldVoice = config.voiceName
        val oldCloud = config.includeCloudScope
        try {
            config.save(clientId, secret, oldProject, oldModel, oldVoice, oldCloud)
            block()
        } finally {
            config.save(oldId, oldSecret, oldProject, oldModel, oldVoice, oldCloud)
        }
    }

    @Test fun customSchemeRedirectCompletesAndRejectsWrongState() = withTempConfig(
        "123456-test.apps.googleusercontent.com",
        "",
    ) {
        runBlocking {
            val login = GoogleLogin(context)
            val authUri = CompletableDeferred<Uri>()
            val attempt = async(Dispatchers.IO) {
                runCatching {
                    login.login(
                        openBrowser = { uri, scheme, _ ->
                            assertEquals(context.packageName, scheme)
                            authUri.complete(uri)
                            true
                        },
                        awaitReturn = { throw StopBeforeExchange() },
                    )
                }.exceptionOrNull()
            }
            val uri = withTimeout(5000) { authUri.await() }
            assertEquals("accounts.google.com", uri.host)
            assertTrue(uri.getQueryParameter("scope").orEmpty().contains(GoogleLogin.SCOPE_GEMINI))
            val expectedState = requireNotNull(uri.getQueryParameter("state"))
            // Wrong state must be ignored.
            assertFalse(login.completeRedirect(Uri.parse("${context.packageName}:/oauth2redirect?state=wrong&code=abc")))
            assertTrue(login.completeRedirect(Uri.parse("${context.packageName}:/oauth2redirect?state=$expectedState&code=sample")))
            assertTrue(withTimeout(5000) { attempt.await() } is StopBeforeExchange)
        }
    }

    @Test fun loopbackCallbackReceivesAuthTabRedirectAndRejectsDenial() = withTempConfig(
        "123456-desktop.apps.googleusercontent.com",
        "desktop-secret",
    ) {
        runBlocking {
            val login = GoogleLogin(context)
            val authUri = CompletableDeferred<Uri>()
            val resume = CompletableDeferred<Unit>()
            val attempt = async(Dispatchers.IO) {
                runCatching {
                    login.login(
                        openBrowser = { uri, scheme, _ ->
                            assertEquals(GoogleLogin.RETURN_SCHEME, scheme)
                            authUri.complete(uri)
                            true
                        },
                        awaitReturn = {
                            resume.await()
                            throw StopBeforeExchange()
                        },
                    )
                }.exceptionOrNull()
            }
            try {
                val uri = withTimeout(5000) { authUri.await() }
                val redirect = Uri.parse(requireNotNull(uri.getQueryParameter("redirect_uri")))
                val state = requireNotNull(uri.getQueryParameter("state"))
                val response = Socket("127.0.0.1", redirect.port).use { socket ->
                    socket.soTimeout = 3000
                    val line = "GET /auth/callback?state=$state&code=sample HTTP/1.1\r\nHost: 127.0.0.1:${redirect.port}\r\n\r\n"
                    socket.getOutputStream().write(line.toByteArray())
                    socket.getInputStream().bufferedReader().readText()
                }
                assertTrue(response.startsWith("HTTP/1.1 302 Found\r\n"))
                assertTrue(response.contains("\r\nLocation: ${GoogleLogin.RETURN_SCHEME}://complete\r\n"))
                resume.complete(Unit)
                assertTrue(withTimeout(5000) { attempt.await() } is StopBeforeExchange)
            } finally {
                resume.complete(Unit)
            }
        }
    }

    @Test fun missingClientIdFailsCleanly() = withTempConfig("", "") {
        runBlocking {
            val err = runCatching {
                GoogleLogin(context).login(
                    openBrowser = { _, _, _ -> fail("Must not open browser without Client ID"); true },
                    awaitReturn = { fail("Must not await return") },
                )
            }.exceptionOrNull()
            assertTrue(err is GoogleLogin.MissingClientId)
        }
    }
}
