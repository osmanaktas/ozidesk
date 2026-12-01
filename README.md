# oziDesk

**oziDesk** is a lightweight, ultra-low-latency remote desktop and remote control solution for **Android** devices — designed as a simpler, faster alternative to AnyDesk with full mouse, keyboard, and terminal support over the Internet.

<p align="center">
  <img src="docs/dashboard.png" alt="oziDesk PC Control Dashboard" width="100%" />
</p>

## Features

- **Internet-Ready Relay Architecture:** Android agents connect outbound via WebSocket (`wss://`), working seamlessly behind NAT, 4G/5G, and separate Wi-Fi networks with zero port forwarding on the device.
- **Ultra-Low-Latency Hardware H.264 Streaming:** Captures the Android screen directly from `MediaProjection` into hardware `MediaCodec` (`video/avc`), relays raw Annex-B NAL units with zero re-encoding, and decodes on the PC GPU via browser **WebCodecs (`VideoDecoder`)**.
- **Full Mouse & Universal Keyboard Control:**
  - Left click, drag, long press, mouse wheel scroll, right-click (`Back`), middle-click (`Home`).
  - Built-in **oziDesk PC Keyboard (`InputMethodService`)** + `AccessibilityService` fallback so typing, `Enter`, `Tab`, `Backspace`, arrow keys, `Ctrl+C`/`Ctrl+D`/`Ctrl+L`/`Ctrl+V`, and UTF-8 characters work everywhere — including **Termux**, terminals, browsers, and custom views.
- **Automatic & Unattended Access:** Starts automatically on boot (`BootReceiver`), reconnects automatically with exponential backoff, and begins streaming immediately when a PC viewer connects.
- **Zero Google Play Services Dependency:** Built purely on standard Android APIs (Android 8.0+ / API 26+).

## Project Structure

```text
oziDesk/
├── server/                         # Node.js Internet Relay & WebCodecs PC Viewer
│   ├── server.js                   # Zero-copy binary H.264 & control WebSocket relay
│   ├── Dockerfile                  # Ready-to-deploy container for VPS / cloud hosting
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
│   ├── start-internet-server.ps1   # Launch relay server + instant Cloudflare HTTPS/WSS tunnel
│   └── setup-usb-device.ps1        # One-command USB APK install & automatic permission setup
└── docs/
    └── dashboard.png               # PC control dashboard screenshot
```

## Quick Start

### 1. Start the Relay Server & PC Dashboard

```bash
cd server
npm install
npm start
```

Open `http://localhost:8787` in Chrome or Edge.

For instant Internet access from anywhere without a VPS (Windows):

```powershell
.\scripts\start-internet-server.ps1
```

### 2. Build & Install the Android APK

```bash
cd android
./gradlew assembleDebug
```

Install the generated APK (`android/app/build/outputs/apk/debug/app-debug.apk`) on your Android device, or use the automated USB provisioning script (Windows):

```powershell
.\scripts\setup-usb-device.ps1 -ServerUrl "https://your-relay-url"
```

On the Android device, tap **Start Automatic Remote Access** once to grant screen capture permission. Your device will immediately appear online in the PC dashboard.

### 3. Self-Host with Docker (VPS / Cloud)

```bash
cd server
docker build -t ozidesk-server .
docker run -d -p 8787:8787 --restart always --name ozidesk ozidesk-server
```

Put Nginx, Caddy, or Cloudflare Tunnel in front of port `8787` for TLS (`wss://`).

## License

MIT
