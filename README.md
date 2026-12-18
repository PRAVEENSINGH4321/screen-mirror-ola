# LanMirror (Offline Screen Mirror for Ola S1 Air & Android)

A lightweight (~1.2 MB), 100% offline Android screen-mirroring & remote-touch app built in Kotlin. Designed to mirror a smartphone screen to an **Ola S1 Air (MoveOS / Android dashboard)** or any secondary Android device over a **Personal Wi-Fi Hotspot**—with **zero internet, zero cloud servers, and zero third-party SDKs**.

---

## Screenshots
<img width="1080" height="2400" alt="Screenshot_2026-12-18-15-20-00-481_com local lanmirror" src="https://github.com/user-attachments/assets/78936e47-6ef7-4287-9272-e6491fd25f42" />
<img width="1080" height="2400" alt="Screenshot_2026-12-18-15-20-49-495_com local lanmirror" src="https://github.com/user-attachments/assets/b7ec1521-380a-441a-91c8-140e4d8d319a" />
<img width="1080" height="2400" alt="Screenshot_2026-12-18-15-15-41-998_com local lanmirror" src="https://github.com/user-attachments/assets/18dd99cd-6fea-4959-8270-cf1ca9cd4b5e" />
<img width="1080" height="2400" alt="Screenshot_2026-12-18-15-15-36-364_com local lanmirror" src="https://github.com/user-attachments/assets/340ec73f-8210-456e-ab6c-a1ba0839898d" />

##Features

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
  - Viewer floating toolbar (`☰`, auto-hides after 4s) with **Zoom (`1.0x–4.0x`)**, **Pinch-to-Zoom & Pan**, **Fill Width**, **`Notif`** (pull down Notification Shade), **`Apps`** (open App Drawer), **Back**, **Home**, and **Recents**.
- **Host Rider Controls:**
  - **Fixed or Random 4-Digit PIN** authentication.
  - **Quality Presets:** Smooth (`540p · 1.5 Mbps`), Balanced (`720p · 3 Mbps`), Crisp (`720p · 5 Mbps`).
  - **Orientation Manager:** Force Landscape across apps (`SYSTEM_ALERT_WINDOW`).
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

## Binary Framing Protocol (Port `8888`)

Frame layout: `[1-byte packetType][4-byte big-endian payloadLength][payloadBytes]`

| Type | Name | Payload |
| :--- | :--- | :--- |
| `0x01` | Auth / Handshake | 4-digit PIN string (`OK` / `DENIED` response) |
| `0x02` | Video Config | `width (4B)` + `height (4B)` + H.264 SPS/PPS bytes |
| `0x03` | Video Frame | H.264 NAL unit bytes |
| `0x04` | Touch Event | `action (1B: 0=DOWN, 1=MOVE, 2=UP)` + `normX (4B float)` + `normY (4B float)` |
| `0x05` | Global Action | `action (1B: 1=BACK, 2=HOME, 3=RECENTS, 4=NOTIF, 5=APP_DRAWER)` |
| `0x06` | Heartbeat | Empty keepalive (`0B`) |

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
