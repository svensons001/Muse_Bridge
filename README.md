# Muse Bridge

Muse Bridge is an Android companion that connects a user-started OpenClaw relay session to the Muse app installed on the same phone.

The app is an early prototype. It is not a production-ready or officially supported Meta integration. The relay service is deployed and configured separately; this repository contains only the Android client.

## Choose the OpenClaw route

For background model queries, use OpenClaw’s native `muse_spark_ask` tool. It does not need this APK or the phone relay and cannot access the Muse app session. Use `muse_phone_ask` only when explicitly targeting the paired phone app. Do not silently fall back to the phone if the model API fails.

## What it does

- Creates a per-installation RSA identity and encrypts its private material and relay configuration at rest with Android Keystore-backed AES-GCM.
- Uses an HTTPS-only relay client with a device-scoped bearer credential. Relay messages are signed and end-to-end encrypted; the relay handles opaque envelopes.
- Runs only after the user starts the visible foreground service and opts into the app's Android Accessibility service.
- Targets the Muse app package only. It submits a request only when Muse is foregrounded and the expected composer/send controls are unambiguous; otherwise it fails closed.
- Reads only the latest assistant-answer view, then encrypts and returns the response through the paired relay.

The Android Accessibility service must be enabled manually in Android Settings. Android 13+ also requires notification permission for the foreground service. The user can stop relay polling from the app.

On the first app launch, Muse Bridge requests permission to pin its icon to the home screen. Android/the launcher asks the user to confirm; if declined or unsupported, use **Zum Startbildschirm hinzufügen** in the app or add Muse Bridge from the app drawer. Android does not allow an app to place a home-screen icon silently.

## Status and limitations

The source contains relay pairing, encrypted local configuration, signed/encrypted envelopes, replay protection, and status-only network diagnostics. A complete live OpenClaw → phone → Muse → OpenClaw round trip is **not yet verified**. Android vendor network policies can block an app even when the device itself has internet access; the relay poller should remain stopped until the app's network path and authenticated polling are confirmed.

Do not put real relay tokens, private keys, production URLs, or phone identities in this repository. Configure pairing locally on the device. No relay endpoint or credential is built into the app.

Minimum Android version: 10 (API 29). The current build targets API 35.

The relay runs as a foreground service with a persistent notification and is restarted by the system after a low-memory kill (`START_STICKY`). After a reboot the service only comes back if the user enabled **"Im Hintergrund weiterlaufen (Autostart)"** in the app; the boot receiver reads that switch and starts nothing by default. Turning the switch on also opens the Android battery-optimization dialog once, because vendor power management otherwise suspends background polling. Both the auto-start switch and the battery exemption are explicit user decisions, not defaults. On first launch a one-time dialog asks whether the app may run in the background or only while it is open; the answer is stored locally (`onboarding/background_choice_done`) and mirrored by the switch in the main screen. If background mode is chosen the app requests the battery exemption and starts the relay only when a relay configuration already exists. Some vendors (Xiaomi, Samsung, Huawei) additionally require enabling auto-start in their own system settings.

If the app is swiped away from the recents screen, the relay schedules its own restart (JobScheduler plus an AlarmManager fallback, both gated by the auto-start switch), because `START_STICKY` does not survive that kill. The service is declared `stopWithTask="false"` and never restarts itself from `onDestroy`. On Xiaomi/MIUI you still need to enable autostart and lock the app in the recents screen, otherwise the system stops the relay for good.

The app UI is English-only. If the Muse accessibility service is disabled, the main screen shows a warning banner with a shortcut to the Android accessibility settings; the state is re-checked on every resume and after each relay status update. The relay service does not fail silently: it broadcasts an explicit English status line (for example "Relay stopped: the Muse accessibility service is not enabled") before it stops.

## Installation

See [INSTALL.md](INSTALL.md) for the full device installation guide (APK, accessibility service, relay pairing, auto-start).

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

MIT License - Copyright (c) 2026 Sven Hotzkow

See [LICENSE](LICENSE) for the full text.

