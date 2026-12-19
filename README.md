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

- **Wi-Fi departure guard (`ConnectivityManager.NetworkCallback`)**: The moment Android leaves Wi-Fi or switches away from your target SSID(s), the foreground `GatewayMonitorService` immediately resets `Settings.Global.HTTP_PROXY` to `:0`.
- **LAN TCP heartbeat & `SelfHealStateMachine`**: Probes `<mac-lan-ip>:<http-proxy-port>` off the main thread every 12 seconds. After *N* consecutive failures (default `2×`), it automatically clears `http_proxy` back to `:0` (`Self-Healed · Cleared`) so your phone stays online. When the Mac returns, it automatically restores the proxy and refreshes device registration.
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
  - SHA-256 DER certificate-pinned TLS trust manager
  - Paired P-256 private keys are encrypted at rest with a hardware-backed Android Keystore AES-256-GCM key (`setUserAuthenticationRequired(false)` — **zero biometrics**).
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
