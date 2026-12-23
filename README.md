# Shirabe Linker for Android

Open-source (Apache-2.0) Android companion app for **Shirabe / Kirika Mac Gateway Mode** — built with Kotlin, Jetpack Compose, and Material 3.

Styled to match Shirabe Desktop & iOS Shirabe Linker (`Graphite & Gold`, `Graphite Mono`, `Paper Mono`, `Graphite & Gold Light`) with full 6-locale parity (`en`, `zh`, `de`, `fr`, `es`, `ru`), 6 switchable neutral ECG launcher icons, and **100% open-source dependencies (zero Google Play Services, zero MLKit, zero biometrics)**.

---

## Zero-`VpnService`-Slot Architecture

Android allows only one active `VpnService` at a time. **Shirabe Linker NEVER declares or uses `VpnService`**, so it coexists cleanly with corporate VPNs, WireGuard, Tailscale, or any other Android VPN app.

Instead, it manages Android's native `Settings.Global.HTTP_PROXY` (`<mac-lan-ip>:<http-proxy-port>` when active; `:0` when disabled/self-healed) using two non-root privilege backends behind a unified `SystemProxyController`:

1. **Direct `WRITE_SECURE_SETTINGS` (Fastest — zero background IPC)**
   Grant once from any computer via ADB (survives reboots and app updates):
   ```bash
   adb shell pm grant network.shirabe.linker android.permission.WRITE_SECURE_SETTINGS
   ```
2. **Shizuku (Zero PC needed)**
   Install & start [Shizuku](https://shizuku.rikka.app/) via Wireless Debugging, then tap **Authorize Shizuku** inside Shirabe Linker. Once authorized, you can also tap **Self-Grant via Shizuku** to grant `WRITE_SECURE_SETTINGS` directly on-device so future switches require zero Shizuku IPC.

---

## Offline Self-Healing Guarantees

Because Android's `Settings.Global.HTTP_PROXY` applies globally across networks, leaving your home Wi-Fi or putting your Mac to sleep could blackhole traffic if left unmanaged. Shirabe Linker protects against this at multiple layers:

- **LAN departure guard** — A process-wide default-network callback watches Wi-Fi, SSID, IPv4 and prefix changes. The coordinator clears the proxy and stops using the relay before verifying a new link. The relay token stays in the vault, see below. It retains the user's switch setting. A failed identity check blocks background requests on that link. Older paired profiles acquire a Wi-Fi CIDR on their next verified registration.
- **Gateway pause** — A signed SSE `gateway_going_offline` with `keep_stream: true` pauses forwarding on the open stream. No TCP or health polling runs during this pause. An online, relay-ready status triggers fresh device registration. A missing flag means a hard stop, and revocation also removes pairing.
- **LAN wakeup** — Android NSD watches `_shirabe-gw._tcp.` for paired certificate prefixes. Android 14+ receives live TXT updates, while earlier releases serialize service resolution. A matching boot, generation or readiness change can trigger verification. The client always uses the stored HTTPS origin and the full certificate pin. Discovery never supplies a trusted endpoint. A signed health probe every 60 seconds covers missed broadcasts during hard standby.
- **Self-healing** — During normal operation the service probes the HTTP proxy port every 12 seconds. Paired hosts must complete `SelfRegisterCompanionDevice` before restoring the system proxy. Unpaired, manually configured proxies retain TCP-based recovery.
- **Always-accessible Emergency Reset**: A dedicated **Clear / Reset System Proxy Now (`:0`)** button is available on the Gateway screen, Settings screen, and directly on the ongoing foreground notification shade.
- **Quick Settings Tile**: Toggle the system proxy on/off straight from Android's Quick Settings panel.

---

## Native Kirika Pairing, Auto-Registration & Gateway CA

- **100% Open-Source QR Scanner**: Uses AndroidX **CameraX** + Apache-2.0 **ZXing `core`** (works on AOSP, GrapheneOS, LineageOS, and China ROMs without Google Play Services). Parses:
  - Live Shirabe WebUI pairing links (`https://<lan-ip>:<port>/pair#v=1&cid=...&wid=...&code=...&scope=...&fp=...`)
  - Dedicated bootstrap URIs (`shirabe-linker://v1?host=...&port=...&proxy_port=...&ssid=...`)
  - Plain gateway URLs (`https://<lan-ip>:<port>`)
- **Cryptographic Parity with Kirika Core & iOS**:
  - 3-step pairing (`SubmitPairingRequest` → reveal & 6-digit SAS verification → `ClaimPairingResult` poll)
  - P-256 ECDSA + ECDH signed session handshake (`CreateAuthChallenge` → `VerifyAuthChallenge`) with RAM-only `Kirika-HMAC-v1` session keys
  - `NetworkService/SelfRegisterCompanionDevice` for zero-manual-MAC LAN registration
- **Relay token reuse** — Core retires the previous relay token whenever it issues one. A registration therefore sends `requestRelayBootstrap: true` only without a usable token: none stored, a day or less left, a 401 or 403, a new configuration generation, a gateway shutdown, a new pairing, or an answer from Core that it no longer holds the token. An older Core does not say so, and the token is then replaced once. Registrations of one pairing run one at a time and start at least three seconds apart. An issued token is stored even if the network changes while Core answers.
  - TLS pinned to the gateway CA from the QR code (full SHA-256). The server certificate must be issued by that CA and made out for the host. A copied CA certificate in the chain is refused, and system trust does not count (`PinnedGatewayTls.kt`).
  - Paired P-256 private keys are encrypted at rest with a hardware-backed Android Keystore AES-256-GCM key (`setUserAuthenticationRequired(false)` — **zero biometrics**).
- **One pairing per phone**: every pairing gets a new key and a new client id. When the phone pairs with the same Mac again, or the host is deleted on its own LAN, the app asks Core to end its previous pairing (`AccessService/RevokeClient` for its own client id), so the Mac does not collect duplicates. Older Core versions refuse, and the entry must be removed on the Mac.
- **Pairing turns the proxy on**: otherwise a paired phone looks connected while its traffic bypasses the Mac. If the user turned the proxy off (switch, Quick Settings tile or emergency reset), pairing again leaves it off until the user turns it on. Without `WRITE_SECURE_SETTINGS` or Shizuku the proxy goes on once the permission is there. The sync message shows whether the proxy runs, not only that the Mac knows the device.
- **Gateway CA `.crt` & LAN WebUI**: One-tap download over pinned TLS + `KeyChain.createInstallIntent()` with Android 11+ step-by-step installation guidance, plus Custom Tabs / browser shortcut to the Mac LAN WebUI.

---

## Switchable App Icons (6 Neutral ECG Variants)

Switch icons directly from **Settings › App Icon** (`PackageManager.setComponentEnabledSetting(..., DONT_KILL_APP)`):

| Variant | Style |
|---|---|
| **Pulse Dark** *(default)* | Warm charcoal + Red → Gold ECG |
| **Pulse Light** | Warm ivory + Red → Gold ECG |
| **Graphite Mono** | Deep graphite + Warm white ECG |
| **Paper Mono** | Warm ivory + Deep charcoal ECG |
| **Amber Gold** | Warm charcoal + Amber gold ECG |
| **Adaptive Mono** | Material You / Android 13+ monochrome-ready ECG |

---

## Building & Testing from Source

Requires **JDK 17+** and Android SDK Platform 35 (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`).

```bash
# Run all JUnit unit tests (KirikaCrypto golden vectors, QR parser, SelfHealStateMachine,
# ProxySpec shell-safety, 4 themes, 6 icons, 6-locale parity & zero-biometrics audit)
./gradlew testDebugUnitTest

# Run Android Lint
./gradlew lintDebug

# Build Debug and Release (unsigned) APKs
./gradlew assembleDebug assembleRelease
```

APKs are produced at:
- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release-unsigned.apk`

---

## License

Licensed under the **Apache License, Version 2.0**. See [LICENSE](LICENSE) for full details.
