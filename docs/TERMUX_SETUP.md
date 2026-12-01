# Termux 24/7 Background & Remote Keyboard Guide

This guide explains how to configure **Termux** alongside **oziDesk** so you get full PC keyboard control (`Enter`, `Tab`, arrow keys, `Ctrl+C`, `Ctrl+D`, `Ctrl+L`, `Ctrl+V`) and keep Termux running indefinitely in the background without Android killing your sessions.

---

## 1. Full PC Keyboard Support in Termux

Termux uses a custom terminal view rather than a standard Android `EditText`, so it receives input through Android's **Input Method Service (IME)**.

1. On your Android device, open **Settings → System → Languages & input → Virtual keyboards** (or *Manage keyboards*).
2. Enable **oziDesk PC Keyboard**.
3. Select **oziDesk PC Keyboard** as the default keyboard while using oziDesk.

> **Tip (v1.0.1+):** When no PC session is actively streaming, **oziDesk PC Keyboard** automatically switches back to your device's normal on-screen keyboard. While connected, you can also tap **Switch Keyboard** on the bottom bar at any time.

### Supported Terminal Shortcuts
- Direct typing (including UTF-8 characters)
- `Enter`, `Backspace`, `Delete`, `Tab` (autocomplete), `Escape`
- Arrow keys (`↑`, `↓`, `←`, `→`), `Home`, `End`, `PageUp`, `PageDown`
- `Ctrl+C` (interrupt), `Ctrl+D` (EOF), `Ctrl+L` (clear), `Ctrl+Z` (suspend), `Ctrl+A` / `Ctrl+E` / `Ctrl+R`
- `Ctrl+V` (pastes your PC clipboard directly into Termux)

---

## 2. Keep Termux Running Indefinitely in the Background

Android aggressively restricts background apps to save battery. To keep Termux (and oziDesk) running 24/7 even when the screen turns off, apply the following settings once:

### A. Disable Battery Optimization
1. Open **Settings → Apps → Special access → Battery optimization**.
2. Change the filter to **All apps**.
3. Find **Termux** → select **Don't allow** (disable optimization) → **OK**.
4. Repeat for **oziDesk** if not already exempted.

### B. Allow Unrestricted Background Launch
On Android devices with an App Launch / Background Manager:
1. Open **Settings → Battery → App launch** (or *Battery → Background usage limits*).
2. Find **Termux**, disable **Manage automatically**, and turn **ON** all three options:
   - **Auto-launch**
   - **Secondary launch**
   - **Run in background**
3. Repeat the same manual settings for **oziDesk**.

### C. Keep Network Active While Sleeping
1. Open **Settings → Battery → More battery settings**.
2. Enable **Stay connected when device sleeps** so Wi-Fi/mobile data never drops when the screen locks.

### D. Acquire Termux Wake Lock Automatically
Run the following commands inside Termux so the CPU stays awake and automatically re-acquires the wake lock every time Termux opens:

```bash
termux-wake-lock
grep -qxF 'termux-wake-lock' ~/.bashrc || echo 'termux-wake-lock' >> ~/.bashrc
```

Verify it was added:
```bash
grep -n 'termux-wake-lock' ~/.bashrc
```

---

## 3. Optional (Android 12+): Disable Phantom Process Killer via ADB

On Android 12 and newer, the OS may terminate background child processes spawned inside Termux if more than 32 processes run simultaneously. If you run heavy servers or multiple services inside Termux, you can disable this limit once from your PC via USB ADB:

```bash
adb shell "/system/bin/device_config set_sync_disabled_for_tests persistent"
adb shell "/system/bin/device_config put activity_manager max_phantom_processes 2147483647"
adb shell settings put global settings_enable_monitor_phantom_procs false
```
