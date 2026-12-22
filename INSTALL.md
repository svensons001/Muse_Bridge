# Muse Bridge — Complete Installation Guide

This guide installs the full phone ↔ relay ↔ OpenClaw path end to end:
the relay server, the OpenClaw host plugin, the Muse app from Meta, and the
Muse Bridge APK, followed by pairing and a live test.

```
Muse app (Meta)  ──Accessibility──▶  Muse Bridge APK (phone)
                                          │  signed + encrypted envelopes (HTTPS)
                                          ▼
                                   OC_CHAT_RELAY server
                                          ▲
                                          │  inbox long-poll / ask
                              OpenClaw host + ClawMuse plugin
```

## Components and repositories

| Component | Repository | Role |
| --- | --- | --- |
| Relay server | [OC_CHAT_RELAY](https://github.com/svensons001/OC_CHAT_RELAY) | Content-blind HTTPS relay; forwards opaque encrypted envelopes only |
| OpenClaw plugin | [ClawMuse_MCP](https://github.com/svensons001/ClawMuse_MCP) | Native plugin `clawmuse-mcp`: `muse_phone_pairing_info`, `muse_phone_ask`, `muse_phone_inbox`, inbox listener |
| Android client | [Muse_Bridge](https://github.com/svensons001/Muse_Bridge) (this repo) | Accessibility bridge + reverse channel ("sag mal Clowy …") |
| Muse app | Meta Platforms, Inc. (proprietary) | The agent app on the phone; see [compatibility and download](README.md#muse-app-compatibility-and-download) |
| Clowy app variant | [muse_to_clowy](https://github.com/svensons001/muse_to_clowy) (private) | Optional; **not** required for this bridge |

The direct Model API route (`muse_spark_ask`, needs a Meta Model API key) lives
in the same plugin repo but is independent of the phone path and not required
here.

## 0. Requirements

**Server / host machine**

- Node.js 20+ (relay and plugin)
- OpenClaw 2026.11.5+ (native plugin support)
- A publicly reachable HTTPS endpoint for the relay (TLS reverse proxy, e.g.
  nginx; use your own relay hostname)
- OpenSSL and a way to store secrets in OpenClaw's Secret Store

**Phone**

- Android 10+ (API 29); tested on Android 15 (API 35)
- Tested device: Redmi Note 9 Pro (`miatoll`), LineageOS 22.2, rooted (Magisk).
  Root is **not** required by the bridge; it was simply the test environment.
- Muse from Meta **21.0.0.12.138** (`com.facebook.aura`) — see step 3
- USB debugging (adb) or another way to sideload the APK

**Build machine (can be the host)**

- JDK 17, Android SDK 35

**Security rules (apply to every step)**

- Never commit relay tokens, private keys, production URLs, or phone identities.
- The relay's admin bearer token stays on the server. Phones and the host use
  the credential issued for their endpoint; where the deployment supports
  device-scoped tokens, never put the admin token on a phone.
- Secrets enter OpenClaw only through its protected secret flow (SecretRef),
  never through ordinary chat or logs.

## 1. Install the relay server (OC_CHAT_RELAY)

```sh
git clone https://github.com/svensons001/OC_CHAT_RELAY.git
cd OC_CHAT_RELAY
```

> The repository's default branch is the MVP branch
> (`feat/oc-chat-relay-mvp-20261106`); a plain clone checks it out.

The relay has no dependencies beyond Node.js 20+ (standard library only).
Generate a strong bearer token **outside** the repository:

```sh
openssl rand -hex 32   # use the output as OC_RELAY_AUTH_TOKEN
```

Run it (binds to `127.0.0.1:15340` by default; `PORT` overrides):

```sh
OC_RELAY_AUTH_TOKEN='<the-generated-token>' npm start
```

Keep it running as a service, e.g. systemd with the token in a root-only
environment file:

```ini
# /etc/systemd/system/oc-chat-relay.service
[Unit]
Description=OC_CHAT relay
After=network.target

[Service]
WorkingDirectory=/opt/OC_CHAT_RELAY
EnvironmentFile=/etc/oc-chat-relay/env   # contains OC_RELAY_AUTH_TOKEN=...
ExecStart=/usr/bin/node src/server.js
Restart=on-failure
User=ocrelay

[Install]
WantedBy=multi-user.target
```

Put it behind TLS so the phone can reach it over HTTPS. Minimal nginx shape:

```nginx
server {
    listen 443 ssl;
    server_name relay.example.com;
    # ssl_certificate / ssl_certificate_key ... (e.g. Let's Encrypt)

    location / {
        proxy_pass http://127.0.0.1:15340;
        proxy_set_header Host $host;
        proxy_read_timeout 120s;   # inbox long-polling
    }
}
```

Verify from the outside:

```sh
curl https://relay.example.com/healthz          # {"status":"ok"}
curl -H "Authorization: Bearer <token>" \
     https://relay.example.com/v1/inbox/test    # 200 with empty envelope list
```

Notes: the relay keeps queues **in memory only** — a restart drops queued
envelopes by design. Limits: 64 KiB payload, 7-day envelope TTL, 1,000
envelopes per recipient.

## 2. Install the OpenClaw plugin (ClawMuse_MCP)

### 2.1 Build and install

```sh
git clone https://github.com/svensons001/ClawMuse_MCP.git
cd ClawMuse_MCP
npm ci
npm run build
npm test          # optional; uses test keys and mock relay I/O only
openclaw plugins install --link --no-enable /absolute/path/to/ClawMuse_MCP
```

### 2.2 Generate the host identity (RSA-3072)

The E2E contract uses RSA-3072 keys; an endpoint ID is the first 24 hex
characters of SHA-256 over the SPKI DER public key.

```sh
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 \
  -out openclaw-private.pem            # PKCS#8 — treat as a secret
openssl pkey -in openclaw-private.pem -pubout -out openclaw-public.pem

node -e "const c=require('crypto'),f=require('fs');
const k=c.createPublicKey(f.readFileSync('openclaw-public.pem'));
console.log(c.createHash('sha256').update(k.export({format:'der',type:'spki'})).digest('hex').slice(0,24))"
```

Store `openclaw-private.pem` and the relay credential for this host in
OpenClaw's Secret Store through the protected secret flow, then delete the
local plaintext copies. Do not paste them into chat or commit them.

### 2.3 Configure the phone bridge

`plugins.entries.clawmuse-mcp.config.phoneBridge` needs five values. The phone
identity (`phonePeerId`, `phonePublicKey`) comes from the app in step 5.1 —
install the APK first if you do not have it yet, then finish this config.

```json5
plugins: {
  entries: {
    "clawmuse-mcp": {
      enabled: true,
      config: {
        // Only needed for the optional direct Model API route (muse_spark_ask):
        // apiKey: { source: "store", provider: "default", id: "META_MODEL_API_KEY" },
        phoneBridge: {
          relayUrl: "https://relay.example.com",
          relayToken: { source: "store", provider: "default", id: "MUSE_RELAY_TOKEN_HOST" },
          openclawPrivateKey: { source: "store", provider: "default", id: "MUSE_OPENCLAW_PRIVATE_KEY" },
          phonePeerId: "<24-hex phone endpoint ID from the app>",
          phonePublicKey: "<phone public key PEM from the app>",
        },
      },
    },
  },
}
```

The SecretRef IDs above are examples — use the IDs you actually created in the
Secret Store. Apply the configuration through OpenClaw's normal config flow
and restart the gateway if prompted. The inbox listener starts automatically
once the phone bridge configuration resolves; no manual polling setup.

## 3. Install the Muse app on the phone

- Tested build: **Muse from Meta (Meta AI) 21.0.0.12.138**, package
  `com.facebook.aura`, publisher Meta Platforms, Inc.
- Download source of the tested build (APKPure):
  <https://apkpure.com/muse-from-meta/com.facebook.aura>
  The app is not listed on Google Play in all regions.
- Tested APK file (sideload): `Muse+from+Meta_21.0.0.12.138_APKPure.apk`.
- Verify the package name before installing — unrelated apps share the "Muse"
  name. The APK is proprietary Meta software; it is not part of this repository
  and is not modified by the bridge.
- Sign in to the Muse app normally and keep it able to answer in the foreground.

Future Meta updates may change the UI view IDs the bridge relies on (e.g.
`hatch-message-user`); if forwarding stops after an update, the selectors need
re-verification.

## 4. Build and install the Muse Bridge APK

With JDK 17 and Android SDK 35:

```sh
git clone https://github.com/svensons001/Muse_Bridge.git
cd Muse_Bridge
./gradlew assembleDebug
./gradlew testDebugUnitTest    # optional
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Package: `org.openclaw.musebridge`, minSdk 29, targetSdk 35. A successful build
does not prove a live relay connection — continue with pairing and the test.

## 5. Pair phone ↔ host

### 5.1 Phone identity → host config

1. Open Muse Bridge on the phone.
2. Tap **Handy-Identität erzeugen / anzeigen**. The app generates an RSA-3072
   identity, encrypted at rest with Android Keystore-backed AES-GCM, and shows
   the device ID (24 hex chars) and the public key PEM.
3. Copy both (button **Öffentlichen Schlüssel kopieren**) into the host config
   from step 2.3: `phonePeerId` and `phonePublicKey`. Apply/restart so the
   plugin resolves the pairing.

### 5.2 Host identity → phone config

1. On the host, call the `muse_phone_pairing_info` tool (e.g. ask your OpenClaw
   agent to run it). It returns `openclawPeerId` and the **public** key PEM —
   never the private key or token, and it makes no network request.
2. In the app's **Relay-Pairing** section enter:
   - **Relay HTTPS-URL** — the public relay URL (step 1)
   - **Geräte-spezifisches Relay-Token** — the relay credential issued for this
     phone endpoint (not the server admin token where device-scoped tokens are
     supported)
   - **Öffentlicher OpenClaw-Schlüssel** — the PEM from `muse_phone_pairing_info`
3. Tap **Pairing-Konfiguration verschlüsselt speichern**. The configuration is
   stored encrypted on the device.
4. Optional: enable the **Relay-Verbindung automatisch starten (Haken)** switch.
   With the hook set, the relay service starts immediately and again on every
   app launch; clearing it (or tapping stop) stops the service and disables
   auto-start. The choice is persisted on the device.

## 6. Enable Accessibility and permissions

1. In the app tap **Muse-Zugriff einrichten** and enable the Muse Bridge
   Accessibility service in Android Settings (manual opt-in; scoped to the
   Muse package only).
2. On Android 13+ grant the notification permission when asked (needed only
   for the optional foreground relay service).
3. The reverse channel ("sag mal Clowy …") needs **only the saved pairing
   configuration** — the foreground relay service can stay stopped.
4. Note: Android disables an app's Accessibility service after a force-stop or
   some updates — re-enable it in Settings if the bridge reports
   `ACCESSIBILITY / PROCESSING`. With the auto-start hook set, the relay service
   comes back on the next app launch once Accessibility is enabled again.

## 7. Verify the installation (live test)

**Reverse channel (phone → host), verified end to end:**

1. Open the Muse app on the phone and send a message that explicitly addresses
   Clowy with a relay intent, e.g.
   **"sag mal Clowy, sag kurz Hallo zurück"**.
2. The bridge forwards it as an encrypted `user_message` envelope; the host's
   inbox listener verifies the sender, deduplicates, acks, and wakes the agent
   automatically — no chat input on the host needed.
3. The agent can drain queued messages with `muse_phone_inbox`.
4. Alternatively use the app's **Nachricht an Clowy (Rückkanal)** composer and
   tap **An Clowy senden**.

Only messages containing "Clowy" plus a relay verb (sag, richte aus, frag,
Bescheid, …) are forwarded; casual mentions stay private. Delivery is
at-most-once per instruction (SHA-256 dedupe).

**Forward channel (host → phone):** `muse_phone_ask` submits the prompt into the
foregrounded Muse app and returns the correlated answer. Keep the soft keyboard
**closed** and the composer empty before calling; an open keyboard can expose
duplicate send controls and a user draft is never overwritten — both fail closed
with a status diagnostic. Both directions were live-verified on 2026-12-20.

**Forward channel (host → phone Muse prompt):** verified live on 2026-12-20 with
the keyboard closed. If it fails closed, read the app status line
(`SEND_NOT_UNIQUE`, `DRAFT_PRESENT`, `WRONG_WINDOW`, `UI_TIMEOUT`) and fix the
UI state (close keyboard, clear your own draft, foreground Muse) before retrying.

**Quick relay checks:**

```sh
curl https://relay.example.com/healthz
# 401 on inbox/envelopes → wrong or missing bearer token
```

## 8. Troubleshooting

| Symptom | Likely cause / fix |
| --- | --- |
| `401 unauthorized` from relay | Token mismatch between server (`OC_RELAY_AUTH_TOKEN` / issued device token) and client config |
| Phone cannot reach relay | Vendor network policy can block an app even when the device has internet; verify the app's network path before starting the relay poller |
| "sag mal Clowy" not forwarded | Accessibility service not enabled, message lacks "Clowy" + relay verb, or pairing config not saved |
| Host does not wake | Plugin not enabled / `phoneBridge` config unresolved; check gateway logs and that the inbox listener started |
| Envelope rejected | Wrong sender identity, tampered payload, or expired envelope (7-day TTL); re-check `phonePeerId`/`phonePublicKey` and host key pairing |
| Forwarding stopped after a Meta app update | UI view IDs changed; re-verify the Accessibility selectors |
| Queued messages gone after relay restart | By design: in-memory queues, no persistence |

## 9. Stopping / uninstalling

- Stop relay polling from the app (**Relay-Verbindung stoppen**); disable the
  Accessibility service in Android Settings to stop all Muse UI access.
- Uninstall the APK to remove the encrypted identity and pairing config.
- Disable the plugin (`enabled: false`) or stop the relay service to shut down
  the host side. Revoking/rotating the relay token invalidates old clients.

## License

PolyForm Noncommercial License 1.0.0; commercial use requires a separate
written license. See [LICENSE](LICENSE) and
[LICENSE-COMMERCIAL.md](LICENSE-COMMERCIAL.md).
