# Architecture and security boundaries

## Components

- `MainActivity` owns setup, local public-key display, manual pairing fields, and explicit foreground-service start/stop controls.
- `RelayIdentityStore` keeps the phone's identity private key and paired configuration encrypted with an Android Keystore AES-GCM key.
- `RelayCrypto` implements signed, encrypted relay envelopes and validates peer identity, recipient, expiry, and message shape.
- `RelayHttpClient` communicates only over HTTPS, disables redirects, bounds response sizes/timeouts, and uses the configured device-scoped token for relay authentication.
- `RelayBridgeService` is a user-started foreground poller. It processes one bounded request at a time, keeps replay markers before invoking Muse, and retries encrypted pending replies without reissuing a consumed prompt.
- `MuseAccessibilityService` is package-scoped to Muse. It requires the expected foreground app and known UI controls, refuses ambiguous or non-empty composer state, and reads only the latest assistant response view.

## Data flow

1. The owner pairs a phone identity with the OpenClaw peer key and a scoped relay credential. The phone stores the configuration encrypted at rest.
2. The user enables Accessibility in Android Settings and starts the foreground relay service in Muse Bridge.
3. The phone polls the separately deployed HTTPS relay for opaque encrypted envelopes.
4. The client authenticates and validates an envelope before any Muse interaction. It records an at-most-once replay marker before submitting a prompt.
5. The Accessibility service proceeds only while Muse is foregrounded and the composer/send controls match the expected UI. It reads only the latest response view.
6. The answer is returned as an encrypted, signed envelope. The relay cannot read the prompt or answer.

## Process lifetime

The relay is a user-started foreground service (`dataSync`) with a persistent notification; it keeps polling while Muse Bridge is in the background or the screen is off. `onStartCommand` returns `START_STICKY`, so Android recreates the service after a low-memory kill, while the existing fail-closed start path (`stopSelf` without notification permission or with startup disallowed) is unchanged. A `BootReceiver` listens for `BOOT_COMPLETED` and starts the service only when the user enabled the auto-start switch in the app (default off); `LOCKED_BOOT_COMPLETED` is received but ignored because the encrypted relay configuration is not readable before the first unlock. Enabling auto-start also asks once for the battery-optimization exemption, since vendor power managers otherwise suspend background work.

## First-start choice

On first launch the app asks once whether the relay may keep running in the background; the dialog is not cancelable and its answer is stored in the `onboarding` preferences (`background_choice_done`). Choosing the background option sets the existing auto-start flag, asks for the battery-optimization exemption, and starts the foreground service only if a relay configuration is already saved. Choosing the foreground-only option writes `auto_start = false`; the switch in the main screen keeps mirroring that value.

## Accessibility precondition and status reporting

The relay is unusable without the Muse accessibility service, so the main screen owns that precondition instead of failing quietly: a banner appears whenever `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` does not list `MuseAccessibilityService`, re-evaluated on `onResume` and on every relay status broadcast, with a button that opens the system accessibility settings. `RelayBridgeService` reports the reason it stops through the existing `ACTION_STATUS` broadcast with a fixed English message (accessibility missing, start stage plus failure class) before calling `stopSelf`, so the status line in the app always explains a terminated start.

## Restart after the task is removed

`RelayBridgeService` overrides `onTaskRemoved`: when the auto-start preference is enabled it schedules a `JobScheduler` job with a ~3 s override deadline (`setPersisted(true)`, no constraints) and, as a fallback, an `AlarmManager` alarm (`setExactAndAllowWhileIdle` when exact alarms are permitted, otherwise `setAndAllowWhileIdle`). Both entry points only call `startForegroundService` after re-checking the preference, and both catch `ForegroundServiceStartNotAllowedException` on API 31+. The service is declared `stopWithTask="false"`; `onDestroy` stays cleanup-only and never restarts anything. This exists because MIUI and similar ROMs kill the process when the app is swiped from recents, so `START_STICKY` alone is not enough; on those ROMs the user still has to enable autostart and lock the app in the recents screen.

## Fail-closed behavior

The client rejects non-HTTPS relay URLs, embedded URL credentials/query values, invalid peer identities, expired or tampered envelopes, wrong peers, replayed requests, malformed requests, UI ambiguity, and unexpected Muse foreground state. Redirects are disabled. HTTP status diagnostics expose only status/error categories; they do not include headers, credentials, response bodies, prompts, or answers.

At-most-once prompt execution means a process failure after recording the replay marker can cause a timeout rather than a duplicate prompt. A pending encrypted reply may be retried using the same envelope identity.

## Current limitations

This is prototype source, not a supported release. Device-specific network policy can block the Android app UID before HTTPS requests reach the relay. The current end-to-end live flow is not verified across OpenClaw, relay, phone, and Muse. Do not configure production credentials or enable unattended polling until the whole path is verified on the target device.

Meta, Muse, Android, and OpenClaw are referenced only to identify compatibility targets; this project is not affiliated with or endorsed by Meta.
