# oziDesk

**Zero server. Zero domain. Zero port forwarding.**

**oziDesk** is a lightweight, ultra-low-latency remote desktop and remote control tool for **Android** devices — built as a simpler, faster, and completely private alternative to AnyDesk. Run it straight from your own PC (or any server you choose) and connect over the Internet in seconds via **Cloudflare Tunnel (`wss://`)** with full mouse, keyboard, and terminal support.

<p align="center">
  <img src="docs/dashboard.png" alt="oziDesk PC Control Dashboard" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/osmanaktas/ozidesk/releases/latest"><strong>⬇ Download Latest Android APK (Releases)</strong></a>
</p>

## Why oziDesk?

- **No External Server or Domain Required:** Launch directly on your own PC and get an instant encrypted `wss://` Internet endpoint via Cloudflare Tunnel — no VPS to rent, no domain to buy, no router ports to open.
- **Private & Secure by Design:** Zero third-party accounts, zero central relay brokers, zero cloud telemetry. Traffic travels end-to-end over TLS (`wss://`) directly between your Android device and your own PC (or your own self-hosted server), with optional Device PIN and server token protection.
- **Ultra-Low-Latency Hardware H.264 Streaming:** Captures directly from Android `MediaProjection` into hardware `MediaCodec` (`video/avc`), relays raw Annex-B NAL units with zero re-encoding, and decodes on your PC GPU via browser **WebCodecs (`VideoDecoder`)**.
- **Full Mouse & Universal Keyboard Control:**
  - Left click, drag, long press, mouse wheel scroll, right-click (`Back`), middle-click (`Home`).
  - Built-in **oziDesk PC Keyboard (`InputMethodService`)** + `AccessibilityService` fallback so typing, `Enter`, `Tab`, `Backspace`, arrow keys, `Ctrl+C`/`Ctrl+D`/`Ctrl+L`/`Ctrl+V`, and UTF-8 characters work everywhere — including **Termux**, terminals, browsers, and custom views.
- **Automatic & Unattended Access:** Starts automatically on boot (`BootReceiver`), reconnects automatically with exponential backoff, and begins streaming immediately when your PC connects.
- **Zero Google Play Services Dependency:** Pure standard Android APIs (Android 8.0+ / API 26+).

---

## How to Run the Server

### Prerequisites
- **Node.js 18+** (Node 22 recommended)
- Chrome or Edge on the PC (for hardware-accelerated **WebCodecs** H.264 decoding)

### Option 1: One-Command Start (PC + Instant Cloudflare Tunnel)

No VPS, no domain, and no Cloudflare account required (works on Windows, Linux, and macOS):

```bash
git clone https://github.com/osmanaktas/ozidesk.git
cd ozidesk
npm start
```

What `npm start` does automatically:
1. Installs `server/` dependencies on first run if needed.
2. Starts the oziDesk relay & PC dashboard on `http://localhost:8787`.
3. Opens an encrypted Cloudflare Tunnel (`https://<random>.trycloudflare.com`, auto-downloading `cloudflared.exe` on Windows if missing).
4. Copy that `https://...trycloudflare.com` URL into the Android app (it automatically upgrades to `wss://`).

To run **local-only** (without Cloudflare Tunnel):
```bash
npm run start:local
```

To use a custom port:
```powershell
$env:PORT=9000; npm start
```

### Option 2: Manual Start (Windows / Linux / macOS)

Start the Node.js server directly:

```bash
cd server
npm install
npm start
```

- Open the PC dashboard in Chrome/Edge at: **`http://localhost:8787`**
- To expose it securely over the Internet from your PC without port forwarding, run [Cloudflare Tunnel (`cloudflared`)](https://developers.cloudflare.com/cloudflare-one/connections/connect-apps/install-and-setup/installation/) in a second terminal:

```bash
cloudflared tunnel --url http://localhost:8787
```

### Option 3: Self-Host with Docker (VPS / Always-On Server)

```bash
cd server
docker build -t ozidesk-server .
docker run -d \
  --name ozidesk \
  --restart always \
  -p 8787:8787 \
  -e PORT=8787 \
  ozidesk-server
```

Put **Cloudflare Tunnel**, **Caddy**, or **Nginx** in front of port `8787` to enable TLS (`https://` / `wss://`).

### Server Configuration & Endpoints

| Environment Variable | Default | Description |
| --- | --- | --- |
| `PORT` | `8787` | HTTP & WebSocket listen port |
| `OZIDESK_TOKEN` | *(empty)* | Optional shared secret token (`?token=...` or `x-ozidesk-token` header) |

| Endpoint | Purpose |
| --- | --- |
| `GET /` | PC WebCodecs remote control dashboard |
| `GET /api/health` | Server health check, uptime, online device & viewer counts |
| `GET /api/devices` | JSON list of currently connected Android devices |
| `WS /ws/agent` | Outbound WebSocket endpoint for Android agents |
| `WS /ws/viewer` | WebSocket endpoint for PC browser viewers |

---

## Android App Setup

### Option A: Download Prebuilt APK (Fastest)
1. Download **`oziDesk-v1.0.0.apk`** from the [Releases](https://github.com/osmanaktas/ozidesk/releases/latest) page and install it on your Android device (Android 8.0+).
2. Open **oziDesk** and enter your server/tunnel URL (e.g. `https://xxxx.trycloudflare.com`).
3. Grant the one-time permissions shown on screen:
   - **Accessibility** (`oziDesk Remote Control`) — for remote mouse & touch control
   - **Battery Exemption** — keeps the agent alive in the background
   - **oziDesk PC Keyboard** *(optional, recommended for Termux/terminals)* — enable under *Android Settings → System → Languages & Input*
4. Tap **Start Automatic Remote Access** once to approve screen capture. Your device will immediately appear online in the PC dashboard.

> **Using Termux?** See the [Termux 24/7 Background & Remote Keyboard Guide](docs/TERMUX_SETUP.md) for full terminal shortcut support and uninterrupted background execution.

### Option B: Build from Source & Auto-Provision via USB (Windows)

```bash
cd android
./gradlew assembleDebug
```

Then install and auto-enable Accessibility, Battery exemption, MediaProjection, and oziDesk PC Keyboard in one command:

```powershell
.\scripts\setup-usb-device.ps1 -ServerUrl "https://your-tunnel-url.trycloudflare.com"
```

---

## Project Structure

```text
oziDesk/
├── server/                         # Node.js Relay & WebCodecs PC Dashboard
│   ├── server.js                   # Zero-copy binary H.264 & control WebSocket relay
│   ├── Dockerfile                  # Container image for self-hosting on any VPS/server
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
    ├── dashboard.png               # PC control dashboard screenshot
    └── TERMUX_SETUP.md             # Termux 24/7 background & keyboard setup guide
```

## License

MIT
