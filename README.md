# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Joyride (Gemini AI Edition)

An Android voice-and-screen AI assistant based on [fundotinc/joyride](https://github.com/fundotinc/joyride), adapted to run **without any ChatGPT subscription** using **Google OAuth login** and the **Google Gemini Live API**.

## How to use

1. Unpack the Joyride package.
2. Configure your **Google OAuth Client ID** (either at build time via `-PGOOGLE_OAUTH_CLIENT_ID=...` / `GOOGLE_OAUTH_CLIENT_ID` env var, or directly inside the app under **Google & Gemini settings**):
   - In [Google Cloud Console](https://console.cloud.google.com/), create or select a project and enable the **Generative Language API**.
   - Configure the **OAuth consent screen** (External, Testing mode) and add your Google account as a test user (requesting `https://www.googleapis.com/auth/generative-language`).
   - Under **Credentials → Create OAuth client ID**:
     - Choose **Android** with package name `inc.fun.joyride` (or `inc.fun.joyride.debug` for debug builds) and your signing key SHA-1 — no client secret is needed!
     - Or choose **Desktop app** and enter both the Client ID and Client Secret in **Google & Gemini settings** (uses a local `127.0.0.1` loopback redirect).
3. Tap **Sign in with Google** to authenticate via OAuth 2.0 PKCE.
4. Tap **Enable app access**, then turn on [**Joyride Controls**](docs/controls.jpg) in Android’s Accessibility settings.
5. Tap **Start**.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. Tap the Joyride tile to start a session. When it shows **Active**, tap it again to stop sharing.

To add a home screen widget, open the **•••** menu and choose [**Add Widget to Home**](docs/widget.png). Tap Joy in the widget to start a session. The widget stays empty until the session ends and Joy returns.

During a session, Joyride streams your screen (`MediaProjection` JPEG frames) and microphone audio (`16 kHz PCM`) to the Gemini Live WebSocket (`BidiGenerateContent`) and executes Gemini tool calls (`tap`, `swipe`, `scroll`, `type_text`, `press_key`, `show_banner`, `draw_hint`, `stop_session`) via Android Accessibility. Return to Joyride and tap **Stop** to end sharing. Sessions end automatically after 10 minutes.

## Develop

Use JDK 21, Android SDK 37, and Build Tools 37.0.0 or 36.0.0. Set `JAVA_HOME` and `ANDROID_HOME`.

For a debug build, run:

```sh
./gradlew assembleDebug
```

Optionally pass a default Google OAuth Client ID at build time:

```sh
./gradlew assembleDebug -PGOOGLE_OAUTH_CLIENT_ID=YOUR_CLIENT_ID.apps.googleusercontent.com
```

Run tests and lint:

```sh
./gradlew testDebugUnitTest lintRelease
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

---

[MIT License](LICENSE). Original Joyride by [fun.inc](https://fun.inc/). Adapted for Google Gemini Live + Google OAuth.
