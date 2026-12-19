# Muse Bridge

Muse Bridge is an Android companion that connects a user-started OpenClaw relay session to the Muse app installed on the same phone.

The app is an early prototype. It is not a production-ready or officially supported Meta integration. The relay service is deployed and configured separately; this repository contains only the Android client.

## What it does

- Creates a per-installation RSA identity and encrypts its private material and relay configuration at rest with Android Keystore-backed AES-GCM.
- Uses an HTTPS-only relay client with a device-scoped bearer credential. Relay messages are signed and end-to-end encrypted; the relay handles opaque envelopes.
- Runs only after the user starts the visible foreground service and opts into the app's Android Accessibility service.
- A one-shot local read targets a unique visible latest-answer view after Muse is foregrounded.
- Remote Muse submission and response forwarding are disabled until conversation identity and completion can be verified reliably.

The Android Accessibility service must be enabled manually in Android Settings. Android 13+ also requires notification permission for the foreground service. The user can stop relay polling from the app.

On the first app launch, Muse Bridge requests permission to pin its icon to the home screen. Android/the launcher asks the user to confirm; if declined or unsupported, use **Zum Startbildschirm hinzufügen** in the app or add Muse Bridge from the app drawer. Android does not allow an app to place a home-screen icon silently.

## Status and limitations

The source contains relay pairing, encrypted local configuration, signed/encrypted envelopes, replay protection, and status-only network diagnostics. Remote requests are currently acknowledged and discarded without sending a prompt or response. A complete live OpenClaw â phone â Muse â OpenClaw round trip is **not yet verified**. Android vendor network policies can block an app even when the device itself has internet access; the relay poller should remain stopped until the app's network path and authenticated polling are confirmed.

Do not put real relay tokens, private keys, production URLs, or phone identities in this repository. Configure pairing locally on the device. No relay endpoint or credential is built into the app.

Minimum Android version: 10 (API 29). The current build targets API 35.

## Build

With JDK 17 and Android SDK 35 installed:

```sh
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. A successful build does not prove a live relay connection or device-specific Accessibility compatibility.

## Privacy and safety boundaries

- No Meta API key is used; interaction is with the user-installed Muse app.
- Accessibility is scoped to the Muse package and requires explicit user opt-in.
- No background conversation-history scraping is intended; only the latest answer is read in response to an explicit bridge request.
- Prompts, answers, tokens, and private keys must not be written to logs or committed.
- Relay transport is not a production service or a substitute for end-to-end verification.

## License

PolyForm Noncommercial License 1.0.0; see [LICENSE](LICENSE).
