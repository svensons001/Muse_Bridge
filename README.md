# Muse Bridge

Muse Bridge is an Android companion that connects a user-started OpenClaw relay session to the Muse app installed on the same phone.

The app is an early prototype. It is not a production-ready or officially supported Meta integration. The relay service is deployed and configured separately; this repository contains only the Android client.

## Prerequisites (required components)

The APK alone does nothing — it needs a paired OpenClaw host and a reachable
relay. For the full step-by-step setup (server, plugin, pairing, APK, live
test), see **[INSTALL.md](INSTALL.md)**. Required pieces, in order:

1. **Relay server** — [OC_CHAT_RELAY](https://github.com/svensons001/OC_CHAT_RELAY).
   Minimal Node.js 20+ service that forwards only opaque, already encrypted
   envelopes. Run it behind a TLS reverse proxy so the phone can reach it over
   HTTPS (your own relay hostname; see [INSTALL.md](INSTALL.md)). The admin bearer
   token (`OC_RELAY_AUTH_TOKEN`) stays on the server; generate independent
   per-device tokens and never embed them in this repository or the APK.
2. **OpenClaw host with the ClawMuse plugin** —
   [ClawMuse_MCP](https://github.com/svensons001/ClawMuse_MCP). The native
   OpenClaw plugin provides `muse_phone_pairing_info`, `muse_phone_ask`,
   `muse_phone_inbox` and the inbox listener that wakes the agent when the
   phone forwards a "sag mal Clowy" instruction. Build with `npm run build`
   and configure `relayUrl` plus the device `relayToken` as a SecretRef.
   The same repo also offers the direct Model API route (`muse_spark_ask`,
   needs a Meta Model API key) — that route is optional and **not** required
   for the phone/bridge path.
3. **Muse app from Meta on the phone** — see
   [Muse app compatibility and download](#muse-app-compatibility-and-download)
   below for the tested version and download source.
4. **This APK, paired on the device** — build/install it (see
   [Build](#build)), call `muse_phone_pairing_info` on the host, enter the
   relay URL, device token and key material in the app's pairing screen, then
   enable the Muse Bridge Accessibility service in Android Settings. For the
   reverse channel ("sag mal Clowy …") only the stored pairing configuration
   is needed; the foreground relay service can stay stopped.

Related: [muse_to_clowy](https://github.com/svensons001/muse_to_clowy)
(private) holds the Clowy app variant; it is not required for this bridge.

## What it does

- Creates a per-installation RSA identity and encrypts its private material and relay configuration at rest with Android Keystore-backed AES-GCM.
- Uses an HTTPS-only relay client with a device-scoped bearer credential. Relay messages are signed and end-to-end encrypted; the relay handles opaque envelopes.
- Runs only after the user starts the visible foreground service and opts into the app's Android Accessibility service.
- A one-shot local read targets a unique visible latest-answer view after Muse is foregrounded.
- Submits a remote Muse prompt and reads the correlated answer only while Muse is foregrounded with a closed keyboard and an empty composer; every ambiguous UI state fails closed (diagnostics such as `SEND_NOT_UNIQUE`, `DRAFT_PRESENT`, `WRONG_WINDOW`).

The Android Accessibility service must be enabled manually in Android Settings. Android 13+ also requires notification permission for the foreground service. The user can stop relay polling from the app. An optional **Relay-Verbindung automatisch starten (Haken)** switch persists auto-start: with the hook set the relay service starts on every app launch; clearing it or tapping stop ends polling and disables auto-start.

## Natural "sag mal Clowy" relay (reverse channel)

With the Accessibility service enabled, the bridge watches the Muse conversation.
When your latest message explicitly addresses Clowy with a relay intent — e.g.
**"sag mal Clowy, die soll das Backup prüfen"** — the instruction is forwarded to
the paired OpenClaw host through the encrypted relay as a `user_message`
envelope. The host's inbox listener wakes the agent automatically; no chat
input or app switching is needed.

- Fail-closed: only messages containing "Clowy" plus a relay verb (sag, richte
  aus, frag, Bescheid, ...) are forwarded; casual mentions stay private.
- At-most-once delivery per instruction (SHA-256 dedupe); send failures can retry.
- Works without the foreground relay service; only the stored pairing
  configuration is required.
- Muse itself does not send anything — the bridge translates your instruction.
  This path is independent of the (disabled) remote prompt automation.

### Muse app compatibility and download

- Tested with **Muse from Meta (Meta AI), version 21.0.0.12.138**, package
  `com.facebook.aura`, on a **Redmi Note 9 Pro** (device codename `miatoll`)
  running **LineageOS 22.2** (Android 15 / API 35) with **root** (Magisk).
  Live-verified end to end on 2026-12-20.
- Download the original app from APKPure (the source of the tested build):
  <https://apkpure.com/muse-from-meta/com.facebook.aura>
  (package `com.facebook.aura`, publisher Meta Platforms, Inc.). The app is
  not listed on the Google Play Store in all regions; the tested build was
  sideloaded from APKPure. Verify the package name before installing —
  unrelated apps share the "Muse" name.
- Tested APK: `Muse+from+Meta_21.0.0.12.138_APKPure.apk` (66,170,191 bytes),
  SHA-256 `83d119f14aebab587b5340faec6a2c42785e97d088e6529eb82c0faf22420657`.
  The app is proprietary software of Meta; it is not part of this repository
  and is not modified by the bridge.
- The bridge reads the Muse UI through Android Accessibility (view IDs such as
  `hatch-message-user`). Future Meta app updates may change these IDs; if the
  forwarding stops after an update, the selectors need to be re-verified.

## Status and limitations

The source contains relay pairing, encrypted local configuration, signed/encrypted envelopes, expiry-bounded replay protection, cancellable relay polling, and status-only network diagnostics. Both directions were live-verified on 2026-12-20: the reverse channel ("sag mal Clowy …") and the forward round trip OpenClaw → phone → Muse → OpenClaw. The forward path requires Muse in the foreground with the soft keyboard closed; an open keyboard or a leftover user draft makes the bridge fail closed. Android vendor network policies can block an app even when the device itself has internet access; the relay poller should remain stopped until the app's network path and authenticated polling are confirmed.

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

## Licensing

Noncommercial use is permitted under the [PolyForm Noncommercial License 1.0.0](LICENSE). Commercial use requires a separate written license from Sven Hotzkow. See [LICENSE-COMMERCIAL.md](LICENSE-COMMERCIAL.md) for how to request one; commercial use is not authorized until approval is confirmed in writing.
