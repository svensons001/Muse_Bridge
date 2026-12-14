# Architecture and security boundaries

## Components

- `MainActivity` owns setup, local public-key display, manual pairing fields, and explicit foreground-service start/stop controls.
- `RelayIdentityStore` keeps the phone's identity private key and paired configuration encrypted with an Android Keystore AES-GCM key.
- `RelayCrypto` implements signed, encrypted relay envelopes and validates peer identity, recipient, expiry, and message shape.
- `RelayHttpClient` communicates only over HTTPS, disables redirects, bounds response sizes/timeouts, and uses the configured device-scoped token for relay authentication.
- `RelayBridgeService` is a user-started foreground poller. It processes one bounded request at a time, keeps replay markers before invoking Muse, and retries encrypted pending replies without reissuing a consumed prompt.
- `MuseAccessibilityService` is package-scoped to Muse. A user-initiated local read requires Muse in the foreground and exactly one visible latest-answer view. Remote automation is disabled because conversation identity and response completion cannot be verified.

## Data flow

1. The owner pairs a phone identity with the OpenClaw peer key and a scoped relay credential. The phone stores the configuration encrypted at rest.
2. The user enables Accessibility in Android Settings and starts the foreground relay service in Muse Bridge.
3. The phone polls the separately deployed HTTPS relay for opaque encrypted envelopes.
4. The client authenticates and validates an envelope before any Muse interaction. It records an at-most-once replay marker before submitting a prompt.
5. On a valid remote request, the poller stops without acknowledging it or submitting a prompt. No answer is read.
6. Encrypted reply delivery remains available for previously journaled replies; expired replies are discarded after acknowledgement.

## Fail-closed behavior

The client rejects non-HTTPS relay URLs, embedded URL credentials/query values, invalid peer identities, expired or tampered envelopes, wrong peers, replayed requests, malformed requests, UI ambiguity, and unexpected Muse foreground state. Remote automation must remain disabled until a trustworthy conversation and completion signal is verified. Redirects are disabled. HTTP status diagnostics expose only status/error categories; they do not include headers, credentials, response bodies, prompts, or answers.

At-most-once prompt execution means a process failure after recording the replay marker can cause a timeout rather than a duplicate prompt. A pending encrypted reply may be retried using the same envelope identity.

## Current limitations

This is prototype source, not a supported release. Device-specific network policy can block the Android app UID before HTTPS requests reach the relay. The current end-to-end live flow is not verified across OpenClaw, relay, phone, and Muse. Do not configure production credentials or enable unattended polling until the whole path is verified on the target device.

Meta, Muse, Android, and OpenClaw are referenced only to identify compatibility targets; this project is not affiliated with or endorsed by Meta.
