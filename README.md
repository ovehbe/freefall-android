# Freefall for Android

A standalone, unofficial Skydive client for Android 10 and later. Install the APK on the phone you want help with. The app runs on that phone without a PC, root access, ADB or a desktop Codex installation.

[Download the signed APK](https://github.com/ovehbe/freefall-android/releases/latest) · [Build from source](#build-and-test)

<p>
  <img src="docs/touch.png" width="238" alt="Freefall with Always allow selected under Touch control">
  <img src="docs/panel.png" width="238" alt="Floating panel with a six-dot drag grip and a red stop button">
  <img src="docs/folded.png" width="238" alt="Folded Freefall controls on a test page">
</p>

**0.1.1 is a preview.** The offline test exercises screen capture, a local WebRTC connection, replies and optional touch approval. Live use needs an account with Skydive access. The service protocol is undocumented and may change. A live account session and microphone capture still need testing on a physical device.

## First run

1. Open the signed APK on your phone. Start with **Try offline**. Allow notifications so you can reach **Stop**, then approve the Android screen sharing prompt.
2. Look for **Local test running** and the video dimensions. Both WebRTC peers run on the phone. A test message arrives after the second peer decodes a screen frame. No login or microphone is used.
3. Stop the test. To try a real swipe, turn on **Touch control**. Read the disclosure and enable **Freefall touch control** in Android Accessibility settings if you want to grant that access. Return to Freefall, choose **Ask each time** or **Always allow** and start another local test.
4. Open a harmless, scrollable page in another app. Tap the floating logo and **Try scroll**. With **Always allow**, this immediately swipes the page. With **Ask each time**, review the app package and yellow swipe path. **Skip** cancels the swipe. **Allow once** performs one gesture. The request expires after 15 seconds.
5. Stop with the red square, the notification or the in-app button. Turning the screen off also stops sharing. Reopen Freefall to start another session.

If Android restricts an accessibility or overlay permission on your device, leave that feature off. You can use the in-app replies in view-only mode.

## Live sessions

Open **Accounts**, choose a profile name and select **Sign in with ChatGPT**. Enter the code on the [official device sign-in page](https://auth.openai.com/codex/device) in your browser and return to Freefall. Keep the code private. Select **Use** to change profiles or **Remove** to delete a saved sign-in from this phone.

Type a request or enable **Microphone** for speech. Start a session and approve screen sharing. Open the app you want help with. Freefall hides its own live control window from capture. Live sessions send the entire shared display, prompts and optional microphone audio to Skydive and can consume account quota. Close sensitive content and notifications before you share.

- **Floating replies** shows captions, status messages and highlights over other apps. Drag the header, logo or six-dot grip to move the panel, even when folded. Tap the logo or title to fold or reopen it. Freefall remembers the position across sessions. The panel folds after ten seconds of inactivity. Return to Freefall to send a follow-up.
- **Touch control** is optional. **Ask each time** is the default. Select **Always allow** to run taps, swipes, text entry and supported key presses without individual prompts during sharing. Freefall remembers this choice for the next time you enable touch. The floating header shows **Auto** while automatic control is active. Stop before opening private content or changing the mode.
- App and window changes invalidate pending approvals. Freefall declines input on itself, detected password fields and common system settings and permission windows. This cannot identify every sensitive screen.
- **Microphone** and **Touch control** start off and reset after the session. Android permissions are separate. You can revoke them in Android settings. When enabled, the accessibility service checks the active window and focused field for each action. It saves no history of accessibility events.

## Implementation

- [SessionService](app/src/main/java/dev/freefall/android/SessionService.kt) owns the foreground session, consent, status, approvals and shutdown. A screen size change ends the session so old coordinates cannot be used after a rotation.
- [RtcLink](app/src/main/java/dev/freefall/android/RtcLink.kt) uses Android MediaProjection, an H.264 screen sender and optional microphone audio. The ordered command channel has an empty label and negotiated ID 0. The local test connects two peers without contacting the signaling service.
- [Protocol](app/src/main/java/dev/freefall/android/Protocol.kt) handles ready commands in order, deduplicates command IDs and emits integer monotonic timestamps. Text replies use ink. Typing commands require touch control and a focused editable field.
- [Accounts](app/src/main/java/dev/freefall/android/Accounts.kt) uses the browser device sign-in flow. Profile credentials are encrypted with AES-GCM using an Android Keystore key. Shared preferences are excluded from backup. Session video and audio are never written to disk by the client.

## Build and test

Use JDK 17 or 21, Android SDK Platform 36 and Build Tools 36.0.0. Set `ANDROID_HOME` or configure the SDK in Android Studio. The first build downloads the Gradle distribution and dependencies.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

The debug application ID ends in `.debug`. To exercise encrypted account storage with synthetic profiles, run `./gradlew :app:connectedDebugAndroidTest` with only a disposable Android emulator connected. Neither test suite starts a live session.

### Signed builds

The Linux packaging script also needs Python 3, OpenSSL, keytool and sha256sum. Generate a new signing identity only for a first installation.

```sh
./scripts/package.sh --init-key
```

For later builds, keep the same signing identity, increase the version code and run the following commands.

```sh
./scripts/package.sh
(cd dist && sha256sum -c Freefall-Android-*.apk.sha256)
```

The script signs one APK for ARM64, ARMv7, x86 and x86-64, verifies its signature and alignment, and writes the APK and SHA-256 file to `dist/`. Back up the private signing directory securely. The default path is `~/.local/share/freefall-android/signing/` on Linux. Set `FREEFALL_SIGNING_DIR` to use another directory. Keep both signing files out of Git and distribution packages.

## Credits

Based on [Freefall](https://github.com/ovehbe/freefall) and its Skydive protocol notes. The Freefall logo and original code are covered by the [MIT license](LICENSE). The APK includes [dependency notices](app/src/main/assets/licenses/). This independent client is unaffiliated with OpenAI.
