# LanMirror (Offline Screen Mirror for Ola S1 & Android)

A lightweight (~1.2 MB), 100% offline Android screen-mirroring & remote-touch app built in Kotlin. Designed to mirror a smartphone screen to an **Ola S1 (MoveOS / Android dashboard)** or any secondary Android device over a **Personal Wi-Fi Hotspot**—with **zero internet, zero cloud servers, and zero third-party SDKs**.

---

## Features

- **Single Unified APK:** Install the same APK on both your phone (**Host**) and scooter dashboard/tablet (**Viewer**).
- **100% Offline & Direct LAN:** Streams directly over TCP port `8888` using your phone's Personal Wi-Fi Hotspot.
- **Low-Latency Hardware Pipeline:** Hardware H.264 (`video/avc`) encoding via `MediaCodec` + `MediaProjection` + zero-copy `VirtualDisplay` surface, decoded directly onto a hardware `TextureView` surface.
- **Smart Discovery & 1-Tap Reconnect:**
  - Auto-detects Hotspot gateway IP (e.g. `192.168.43.1`) and LAN hosts via `NsdManager` (`_lanmirror._tcp.`).
  - **Saved Host IP History:** Remembers up to 5 past Host IPs as 1-tap connect chips.
  - **Auto-Connect:** Optional one-tap auto-connect on Viewer launch.
- **Remote Touch & Navigation (`AccessibilityService`):**
  - Isolated in a dedicated `:input` process for stability.
  - Tap-vs-drag classification for crisp single-tap clicks, swipes, and long-presses.
  - **Viewer floating toolbar (`☰`, auto-hides after 4s)** with **Zoom (`1.0x–4.0x`)**, **Pinch-to-Zoom & Pan**, **Fill Width**, **`Notif`** (pull down Notification Shade), **`Apps`** (open App Drawer), **Back**, **Home**, and **Recents**.
  - **Volume-Button Ride Controls (Rapido / Multi-Order Popups):** Optional Viewer setting maps **Volume Up → Accept** and **Volume Down → Skip / Cancel (`−`)**, always targeting the **topmost (first) ride card** appearing on screen first (with a brief `Accept sent ▲` / `Skip / Reject sent ▼` confirmation pill on the dashboard).
  - **Show Touches While Mirroring:** Instant green touch dots, ripple rings, and fading drag trails on the Viewer dashboard (switches to blue during Pan / pinch-zoom; toggleable, ON by default). Optional **Remote Touch Pointer** on the Host phone screen (OFF by default to avoid double dots; requires *Display over other apps*). *(To show physical finger taps on the Host phone itself, use Android Developer Options → Show taps.)*
  - **Phone Sound Sharing (Android 10+):** Streams internal phone audio (Google Maps voice, media, navigation) over the same Wi-Fi connection (`AudioPlaybackCapture`, 24 kHz PCM) to the scooter dashboard.
  - **Ride Alert Chime:** Plays a crisp alert beep on the Ola S1 whenever a new `Accept` order popup appears on the phone.
- **Host Rider Controls:**
  - **Fixed or Random 4-Digit PIN** authentication.
  - **Quality Presets:** Smooth (`540p · 1.5 Mbps`), Balanced (`720p · 3 Mbps`), Crisp (`720p · 5 Mbps`).
  - **Orientation Manager:** Force Landscape across apps (`SYSTEM_ALERT_WINDOW`).
  - **Floating Bubble Icon:** RustDesk-style draggable circular bubble stays on screen while sharing (amber when waiting, green when streaming); tap anytime to reopen Host Mode.
  - **Pocket Screen Dimmer:** Lowers physical phone backlight while keeping the mirrored stream bright.
  - **Call & Idle Resilience:** `WakeLock`, `WifiLock`, 3s TCP heartbeat (`0x06`), and automatic silent reconnect on the Viewer.

---

## Quick Setup Guide

1. **Download & Install:** Grab the latest **`LanMirror-v*.apk`** from the [**Releases**](https://github.com/PRAVEENSINGH4321/screen-mirror-ola/releases) page and install it on both your phone and scooter dashboard.
2. **Enable Phone Hotspot:** Turn on your phone's Personal Wi-Fi Hotspot (mobile data can be OFF) and connect the dashboard to it.
3. **Start Host (Phone):**
   - Open **LanMirror → Share Screen (Host / Phone)**.
   - Set a **Fixed PIN** (or keep Random), choose your **Quality Preset**, and optionally enable **Force Landscape** / **Pocket Screen Dimmer** (*requires "Display over other apps"*).
   - *(Optional, for touch control from the dashboard)* Tap **Enable / Fix Remote Touch** and enable **LanMirror Remote Touch** in Accessibility Settings.
   - Tap **Start Screen Share** and choose **Share entire screen**.
4. **Start Viewer (Scooter Dashboard):**
   - Open **LanMirror → View Screen (Viewer / Dashboard)**.
   - Enter the 4-digit PIN and tap **Connect to Hotspot Host** (or any saved IP chip).

### Note for POCO / Xiaomi / MIUI / HyperOS Phones
To stop MIUI from killing the Accessibility touch service after a session:
1. Open **App info → LanMirror**:
   - Enable **Autostart / Background autostart**.
   - Set **Battery saver → No restrictions**.
2. Toggle **LanMirror Remote Touch** OFF and ON once in Accessibility Settings.

---

## Troubleshooting & Common Problems

### Before Installing (Download & Install Issues)

1. **Which file should I download?**
   - On the [**Releases**](https://github.com/PRAVEENSINGH4321/screen-mirror-ola/releases) page, download **`LanMirror-v*.apk`** (do **not** download `Source code (zip)` or `-debug.apk` unless debugging).
2. **"Install unknown apps" / Installation blocked:**
   - Enable **Install unknown apps** for your browser or File Manager when prompted by Android (and allow APK installation on your Android/MoveOS head unit).
3. **"App not installed as package conflicts with an existing package":**
   - This happens if you have an older version signed with a different key.
   - **Fix:** Uninstall the old **LanMirror** app from both devices first, then install the new `LanMirror-v*.apk`.
4. **Google Play Protect warning (*"Unsafe app blocked"*):**
   - Shown because the APK is sideloaded from GitHub rather than Play Store.
   - **Fix:** Tap **More details → Install anyway**, or temporarily **turn OFF / pause Play Protect**: open **Google Play Store → Profile icon (top-right) → Play Protect → ⚙️ Settings → turn OFF "Scan apps with Play Protect"** (you can turn it back ON after installing).
5. **Compatibility check:**
   - Both devices must run **Android 7.0 (API 24) or higher**.

---

### After Installing (Permissions, Connection, Touch, & Stability)

1. **Android 13–15 *"Restricted settings"* blocks Remote Touch or Display Over Apps:**
   - Sideloaded APKs have Accessibility / Overlay permissions locked by default on Android 13+.
   - **Fix:** Open **Settings → Apps → LanMirror (App info)** → tap **`⋮` (top-right corner)** → **Allow restricted settings** → then enable **LanMirror Remote Touch** and **Display over other apps**.
2. **Remote Touch stops working or shows *"This service is malfunctioning"* (POCO / Xiaomi / OnePlus / Oppo):**
   - **Quick fix:** Sometimes Android/MIUI requires you to toggle **Settings → Accessibility → Downloaded apps → LanMirror Remote Touch** **OFF and back ON** before starting remote control (also required once after updating to `v2.9.0+` so the new `canRetrieveWindowContent` capability activates for Volume-button Accept/Skip).
   - **To prevent it from stopping between rides:**
     1. In **App info → LanMirror**, turn **Autostart → ON** and **Battery saver → No restrictions** (or tap **Allow Background Battery** in LanMirror Host Mode).
     2. *(MIUI)* Open Recents → long-press **LanMirror** → tap the **Lock (🔒)** icon.
     3. Toggle **LanMirror Remote Touch** **OFF and back ON** once in Accessibility Settings.
3. **Viewer says *"Hotspot gateway not detected"* or won't connect:**
   - Make sure the dashboard is connected to the Host phone's **Personal Wi-Fi Hotspot** (mobile data is not needed and can stay OFF).
   - Tap **Start Screen Share** on the Host *before* tapping **Connect** on the Viewer (Host must show *"Waiting for viewer on port 8888…"*).
   - If auto-discovery doesn't appear, type the IP shown on the Host screen manually (usually `192.168.43.1` or `192.168.x.x`) or tap a saved IP chip.
   - If using a Wi-Fi router instead of a Hotspot, ensure **AP Isolation / Client Isolation** is turned OFF on the router.
4. **Incorrect PIN / Having to re-type PIN every ride:**
   - On Host Mode, select **"Always keep same PIN (Fixed)"**, enter your own 4-digit PIN, and tap **Save**. Viewer automatically remembers your last working PIN and saved Host IPs.
5. **Force Landscape or Pocket Screen Dimmer not working:**
   - Both require **Display over other apps** permission. Enable **Force Landscape Screen** or **Pocket Screen Dimmer** in Host Mode and tap **Allow Display Over Apps** to grant it.
6. **Screen goes black during calls or when locking the phone:**
   - When starting screen share, always choose **"Share entire screen"** (not *"A single app"*, which turns black when switching apps or answering calls).
   - Do **not** press the physical power button to turn the screen off—Android pauses `VirtualDisplay` frames when the display sleeps. Enable **Pocket Screen Dimmer** instead to dim the backlight and save battery in your pocket.
   - If a call or Wi-Fi hiccup briefly interrupts the stream, wait a few seconds—the Viewer displays *"Connection interrupted — reconnecting…"* and reconnects automatically.
7. **Mirrored screen looks narrow or Notification Bar / App Drawer is hard to open on the dashboard:**
   - Enable **Force Landscape Screen** on the Host phone for a true full-width horizontal display, or tap **`Fill`** / pinch-to-zoom (`1.0x–4.0x`) in the Viewer toolbar (`☰`).
   - Tap **`Notif`** in the Viewer toolbar to pull down your phone's Notification Shade, and **`Apps`** to open your App Drawer.
8. **Lag or phone heating up during long rides:**
   - Lower the Host **Stream Quality Preset** from **Crisp (5 Mbps)** / **Balanced (3 Mbps)** to **Smooth (540p · 1.5 Mbps)** and enable **Pocket Screen Dimmer**.

---

## Binary Framing Protocol (Port `8888`)

Frame layout: `[1-byte packetType][4-byte big-endian payloadLength][payloadBytes]`

| Type | Name | Payload |
| :--- | :--- | :--- |
| `0x01` | Auth / Handshake | 4-digit PIN string (`OK` / `DENIED` response) |
| `0x02` | Video Config | `width (4B)` + `height (4B)` + H.264 SPS/PPS bytes |
| `0x03` | Video Frame | H.264 NAL unit bytes |
| `0x04` | Touch Event | `action (1B: 0=DOWN, 1=MOVE, 2=UP)` + `normX (4B float)` + `normY (4B float)` |
| `0x05` | Global Action | `action (1B: 1=BACK, 2=HOME, 3=RECENTS, 4=NOTIF, 5=APP_DRAWER, 6=RIDE_ACCEPT, 7=RIDE_REJECT)` |
| `0x06` | Heartbeat | Empty keepalive (`0B`) |
| `0x07` | Audio Frame | 24 kHz 16-bit mono PCM audio chunk |
| `0x08` | Ride Alert | Empty (`0B`) — triggers alert beep on Viewer |

---

## Tech Stack & Build

- **Language:** Kotlin (`minSdk = 24`, `targetSdk = 35`)
- **UI:** Android XML Views + ViewBinding (no Compose/Material bloat)
- **Concurrency:** Kotlin Coroutines + Java Sockets + `MediaCodec`
- **CI:** Automated R8-shrunk APK builds via [GitHub Actions](https://github.com/PRAVEENSINGH4321/screen-mirror-ola/actions)

```bash
cd LanMirror
./gradlew assembleRelease
```

---

## License

This project is licensed under the MIT License — see [LICENSE](LICENSE) for details.
