# oziDesk

**Zero server. Zero domain. Zero port forwarding.**

**oziDesk** is a lightweight, ultra-low-latency remote desktop and remote control tool for **Android** devices — built as a simpler, faster, and completely private alternative to AnyDesk. Run it straight from your own PC (or any server you choose) and connect over the Internet in seconds via **Cloudflare Tunnel (`wss://`)** with full mouse, keyboard, and terminal support.

<p align="center">
  <img src="docs/dashboard.png" alt="oziDesk PC Control Dashboard" width="100%" />
</p>

## Why oziDesk?

- **No External Server or Domain Required:** Launch directly on your own PC and get an instant encrypted `wss://` Internet endpoint via Cloudflare Tunnel — no VPS to rent, no domain to buy, no router ports to open.
- **Private & Secure by Design:** Zero third-party accounts, zero central relay brokers, zero cloud telemetry. Traffic travels end-to-end over TLS (`wss://`) directly between your Android device and your own PC (or your own self-hosted server), with optional Device PIN protection.
- **Ultra-Low-Latency Hardware H.264 Streaming:** Captures directly from Android `MediaProjection` into hardware `MediaCodec` (`video/avc`), relays raw Annex-B NAL units with zero re-encoding, and decodes on your PC GPU via browser **WebCodecs (`VideoDecoder`)**.
- **Full Mouse & Universal Keyboard Control:**
  - Left click, drag, long press, mouse wheel scroll, right-click (`Back`), middle-click (`Home`).
  - Built-in **oziDesk PC Keyboard (`InputMethodService`)** + `AccessibilityService` fallback so typing, `Enter`, `Tab`, `Backspace`, arrow keys, `Ctrl+C`/`Ctrl+D`/`Ctrl+L`/`Ctrl+V`, and UTF-8 characters work everywhere — including **Termux**, terminals, browsers, and custom views.
- **Automatic & Unattended Access:** Starts automatically on boot (`BootReceiver`), reconnects automatically with exponential backoff, and begins streaming immediately when your PC connects.
- **Zero Google Play Services Dependency:** Pure standard Android APIs (Android 8.0+ / API 26+).

## Project Structure

```text
oziDesk/
├── server/                         # Node.js Relay & WebCodecs PC Dashboard
│   ├── server.js                   # Zero-copy binary H.264 & control WebSocket relay
│   ├── Dockerfile                  # Optional container for self-hosting on any VPS/server
│   └── public/                     # Hardware-accelerated WebCodecs PC dashboard
├── android/                        # Kotlin Android Agent APK (minSdk 26)
│   └── app/src/main/java/com/ozidesk/agent/
│       ├── MainActivity.kt         # Setup UI, Device ID & permission checklist
│       ├── OziDeskService.kt       # Persistent foreground service & WebSocket client
│       ├── ScreenEncoder.kt        # Hardware MediaCodec H.264 surface encoder
│       ├── RemoteControlService.kt # AccessibilityService for gestures & system actions
│       ├── OziDeskImeService.kt    # Remote PC Keyboard IME (Termux & universal input)
│       ├── BootReceiver.kt         # Auto-start on device boot
│       └── ConfigStore.kt          # Persistent Device ID, relay URL & PIN storage
├── scripts/
│   ├── start-internet-server.ps1   # One-click PC server + Cloudflare Tunnel (zero setup)
│   └── setup-usb-device.ps1        # One-command USB APK install & automatic permission setup
└── docs/
    └── dashboard.png               # PC control dashboard screenshot
```

## Quick Start (Zero Server, Zero Domain)

### 1. Launch Directly on Your PC via Cloudflare Tunnel

```powershell
cd server
npm install
cd ..
.\scripts\start-internet-server.ps1
```

- Opens your local PC dashboard at `http://localhost:8787` (Chrome / Edge).
- Automatically creates an encrypted Cloudflare Tunnel (`https://*.trycloudflare.com` / `wss://`) — no Cloudflare account, no domain, no port forwarding needed.

### 2. Build & Install the Android APK

```bash
cd android
./gradlew assembleDebug
```

Install `android/app/build/outputs/apk/debug/app-debug.apk` on your Android device, or provision automatically over USB (Windows):

```powershell
.\scripts\setup-usb-device.ps1 -ServerUrl "https://your-tunnel-url.trycloudflare.com"
```

Tap **Start Automatic Remote Access** once on your Android device — it appears online in your PC dashboard immediately and can be controlled over 4G/5G or any Wi-Fi network worldwide.

### 3. Optional: Run on Your Own Server (Docker)

If you prefer a permanent always-on relay on your own VPS/server instead of your PC:

```bash
cd server
docker build -t ozidesk-server .
docker run -d -p 8787:8787 --restart always --name ozidesk ozidesk-server
```

Connect your own Cloudflare Tunnel, Caddy, or Nginx in front of port `8787` for `wss://`.

## License

MIT
