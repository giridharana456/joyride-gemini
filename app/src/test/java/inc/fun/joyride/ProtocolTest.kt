package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.GeminiConfig
import inc.`fun`.joyride.GoogleLogin
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test fun rotationPreservesCaptureBudgetAndEvenDimensions() {
        assertEquals(540 to 1212, GeminiScreenCapturer.captureSize(1080, 2426))
        assertEquals(1212 to 540, GeminiScreenCapturer.captureSize(2426, 1080))
        assertEquals(540 to 540, GeminiScreenCapturer.captureSize(1080, 1080))
    }

    @Test fun normalizedCoordinatesMapSafelyToFramePixels() {
        assertEquals(0, GeminiTools.toFramePixel(-10, 540))
        assertEquals(0, GeminiTools.toFramePixel(0, 540))
        assertEquals(270, GeminiTools.toFramePixel(500, 540))
        assertEquals(539, GeminiTools.toFramePixel(1000, 540))
        assertEquals(539, GeminiTools.toFramePixel(1500, 540))
    }

    @Test fun scrollDirectionComputesInBoundsSwipeEndpoints() {
        val down = GeminiTools.scrollEndpoints("down", 270, 600, 540, 1212)
        assertTrue(down[1] > down[3]) // Swiping finger up scrolls content down.
        assertTrue(down.all { it >= 0 })
        val right = GeminiTools.scrollEndpoints("right", 270, 600, 540, 1212)
        assertTrue(right[0] > right[2])
    }

    @Test fun setupMessageIncludesAudioModalityVoiceAndPhoneUseTools() {
        val msg = GeminiLivePeer.buildSetupMessage("gemini-2.5-flash-native-audio-preview-12-2025", "Puck", voice = true, liveCaptions = true)
        val setup = msg.getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", setup.getString("model"))
        assertTrue(setup.has("outputAudioTranscription"))
        val gen = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals("Puck", gen.getJSONObject("speechConfig").getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }
        assertTrue(
            listOf(
                "get_screen", "point_at", "tap", "swipe", "scroll", "pinch", "type_text",
                "press_key", "open_app", "list_apps", "open_uri", "wait",
                "device_status", "flashlight", "set_volume", "media_control",
                "set_timer", "set_alarm", "copy_text", "batch",
                "show_banner", "draw_hint", "stop_session",
            ).all { it in names }
        )
    }

    @Test fun voiceRiskGuardFlagsIrreversibleLabels() {
        assertTrue(VoiceRiskGuard.requiresVoiceConfirmation("Pay now"))
        assertTrue(VoiceRiskGuard.requiresVoiceConfirmation("Delete account"))
        assertTrue(VoiceRiskGuard.requiresVoiceConfirmation("Confirm order"))
        assertFalse(VoiceRiskGuard.requiresVoiceConfirmation("Next"))
        assertFalse(VoiceRiskGuard.requiresVoiceConfirmation("Search settings"))
    }

    @Test fun edgeGuardKeepsSwipesAndPinchesOffSystemStrips() {
        val stroke = EdgeGuard.keepOff(EdgeGuard.Stroke(5, 1980, 300, 400), 1080, 2000, side = 80, top = 96, bottom = 112)
        assertTrue(stroke.x1 >= 80)
        assertTrue(stroke.y1 <= 2000 - 1 - 112)
        val (s1, s2) = EdgeGuard.pinch(50, 50, zoomIn = true, width = 1080, height = 2000, side = 80, top = 96, bottom = 112)
        assertTrue(s1.x1 >= 80 && s2.x2 <= 1080 - 1 - 80)
        assertTrue(s1.y1 >= 96)
        assertTrue(s1.x2 < s1.x1 && s2.x2 > s2.x1)
    }

    @Test fun openUriPolicyBlocksOwnPackageAndClearsSettingsTask() {
        assertNull(OpenUriPolicy.refusal("https://example.com", "inc.fun.joyride"))
        assertNull(OpenUriPolicy.refusal("android.settings.WIFI_SETTINGS", "inc.fun.joyride"))
        assertNotNull(OpenUriPolicy.refusal("content://inc.fun.joyride.files/secret", "inc.fun.joyride"))
        assertNotNull(OpenUriPolicy.refusal("intent://open#Intent;package=inc.fun.joyride;end", "inc.fun.joyride"))
        assertNotNull(OpenUriPolicy.refusal("intent://open#Intent;component=inc.fun.joyride/.MainActivity;end", "inc.fun.joyride"))
        assertEquals(
            OpenUriPolicy.FLAG_NEW_TASK or OpenUriPolicy.FLAG_CLEAR_TASK,
            OpenUriPolicy.launchFlags("android.settings.DISPLAY_SETTINGS"),
        )
        assertEquals(OpenUriPolicy.FLAG_NEW_TASK, OpenUriPolicy.launchFlags("android.intent.action.VIEW"))
    }

    @Test fun resolvePointAndAppMatchingWorkCleanly() {
        val elements = mapOf(
            3 to ScreenTreeReader.Element(3, 420, 610, label = "Save", editable = false, scrollable = false, line = "[3] Button"),
        )
        assertEquals(420 to 610, GeminiTools.resolvePoint(JSONObject().put("index", 3), elements))
        assertEquals(420 to 610, GeminiTools.resolvePoint(JSONObject().put("target", "save"), elements))
        assertNull(GeminiTools.resolvePoint(JSONObject().put("index", 99), elements))
        assertEquals(120 to 340, GeminiTools.resolvePoint(JSONObject().put("x", 120).put("y", 340), elements))

        val apps = listOf("com.android.settings" to "Settings", "com.android.chrome" to "Chrome")
        assertEquals("com.android.settings", GeminiTools.findBestAppMatch(apps, "settings"))
        assertEquals("com.android.chrome", GeminiTools.findBestAppMatch(apps, "chr"))
        assertNull(GeminiTools.findBestAppMatch(apps, "nonexistent"))
    }

    @Test fun configNormalizationAndClientIdValidation() {
        assertEquals(GeminiConfig.DEFAULT_MODEL, GeminiConfig.normalizeModel(""))
        assertEquals("models/gemini-live-1", GeminiConfig.normalizeModel("gemini-live-1"))
        assertEquals("models/gemini-live-1", GeminiConfig.normalizeModel("models/gemini-live-1"))
        assertTrue(GeminiConfig.looksLikeClientId("123456-abcdef.apps.googleusercontent.com"))
        assertFalse(GeminiConfig.looksLikeClientId("bad client id"))
        assertFalse(GeminiConfig.looksLikeClientId("not-google-client"))
    }

    @Test fun googleTokenErrorCodeParsingAvoidsLeakingDetails() {
        assertEquals("invalid_grant", GoogleLogin.parseErrorCode("""{"error":"invalid_grant","error_description":"sensitive"}"""))
        assertEquals("PERMISSION_DENIED", GoogleLogin.parseErrorCode("""{"error":{"status":"PERMISSION_DENIED"}}"""))
        assertEquals(null, GoogleLogin.parseErrorCode("not json"))
    }
}
