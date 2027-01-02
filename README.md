# CamMonitor

> **Languages:** [English](README.md) | [繁體中文](README_TW.md) | [日本語](README_JA.md)  
> **Story:** [Why I Created This Project: A 40-Year Developer's Reflections on Building with AI](WhyCreateThisProject.md)

![CamMonitor Promo Banner](cammonitor_promo.jpg)

That spare Android phone in your drawer can be a home security camera — no account, no monthly fee, and no cloud storing your video. Connect two Android devices directly using peer-to-peer (P2P) encryption over Wi-Fi or cellular networks without cloud subscriptions, login accounts, or third-party servers storing your video.

---

## Follow Mode Demo

![CamMonitor Follow Mode Demo](docs/media/follow_mode_demo.gif)

*Optional **Follow Mode** runs on-device AI detection on the Android or Web Viewer (zero camera CPU AI load) to smoothly steer a **DJI Osmo Mobile 7** gimbal — tap a person or pet to follow, tap to unfollow & switch subjects, and auto-return **Home** after 15 s out of view. ([720p MP4](docs/media/follow_mode_demo.mp4))*

---

## Key Features

- **Zero-Account Setup:** No signups, passwords, or cloud accounts. Pairing is completed instantly via an encrypted one-time QR code.
- **Strict End-to-End Security (Protocol v2):** P2P media and signaling are encrypted with NIST P-256 ECDSA/ECDH keys, RFC 5869 HKDF directional AES-256-GCM keys, and daily-rotating opaque signaling topics so no device UUIDs or app prefixes appear on public brokers. QR pairing screens block screenshots (`FLAG_SECURE`) and pin the camera's public-key fingerprint (`pkHash`).
- **Dual Device Roles & Web Viewer:**
  - **Camera Mode:** Runs on an Android phone used as the camera (captures 720p HD video and audio).
  - **Viewer Mode (Android & Web Browser / iPhone):** Monitor the live feed from your daily Android phone, or directly from **iPhone/iPad Safari (PWA)**, **Desktop (Windows / macOS / Linux)**, or **Android browsers** via the static [**CamMonitor Web Viewer**](https://samlu.github.io/CamMonitor/viewer/) with zero cloud accounts or App Store install.
- **Multi-Device Support:**
  - 1 Camera can pair with up to **8 viewers** and stream to up to **2 viewers simultaneously**.
  - 1 Viewer can pair with up to **8 different cameras** (e.g., Living Room, Front Door, Baby Nursery).
- **Smart Battery & Screen Protection:**
  - **OLED Black Screen & Touch Guard:** Screen turns completely black after 60 seconds of inactivity (or tap the **Black Screen** button) to prevent OLED burn-in and save power. Releases keep-screen-on while locked, allowing display hardware to sleep and SoC to enter deep suspend. Touch input is locked to prevent stray taps; swipe to unlock.
  - **Auto-Standby Mode & Dynamic Wi-Fi:** If no viewers are watching for 15 seconds, the camera sensor shuts down and high-performance Wi-Fi lock is released to preserve battery. Both automatically wake when a viewer connects.
  - **Hardware Longevity & Anti-Overheating:** Deliberately avoids 24/7 continuous video recording and persistent AI object detection to prevent phone overheating, battery swelling, and camera sensor wear. (Users can use AI tools to add these functions if specifically needed).
- **Remote Controls from Viewer:**
  - **3-Way Night Mode:** Switch between `Auto` (activates via ambient light sensor), `Night` (forced low-light enhancement), and `Normal`.
  - **Remote Flashlight:** Toggle the camera phone's LED torch on and off remotely.
  - **Push-to-Talk (PTT) Intercom:** Hold the microphone button on the viewer to speak through the camera phone.
  - **Orientation & Fit Controls:** Rotate incoming video in 90° increments (0° → 90° → 180° → 270°) and toggle between Aspect Fit (full uncropped view) and Aspect Fill.
  - **Battery Monitoring:** View real-time battery percentages and charging statuses for both the camera and viewer devices.
  - **OM7 Gimbal Control (Optional):** Remotely pan, tilt, re-center (600 ms center-hold), and use **Set Home / Go Home** on a **DJI Osmo Mobile 7** mounted camera from Android or Web Viewer (`S`/`M`/`F` speed presets: Slow `15°/s`, Medium `40°/s`, Fast `80°/s`; Web Viewer desktop shortcuts: arrow keys to pan/tilt, `C` to re-center, `H` to go home). Enable under **Settings → Hardware → OM7 Gimbal** on the camera phone (optional **Keep Bluetooth connected** toggle, off by default to disconnect BLE when standby pauses the preview).
  - **Follow Mode (Android & Web Viewer, Optional):** When OM7 Gimbal is enabled, the Android or Web Viewer runs on-device object detection (MediaPipe `efficientdet_lite0_int8.tflite`, zero camera-side load; Web Viewer lazily downloads and caches the WASM/model on first use) to overlay detected people & pets (toggleable to **All** COCO objects). Tap a box to lock and automatically steer the OM7 to keep the subject centered; tap the active green box (or **Unfollow**) to release. Manual gimbal controls and Follow Mode are mutually exclusive. If a followed subject stays out of view for 15 seconds, the gimbal automatically returns to **Home** (or **Center** if no Home pose is saved).
- **Automatic Release Detection & Notifications:** Periodically checks GitHub Releases via WorkManager (every 24 hours) with zero Google Play dependencies. Sends a system status bar notification when a new version is released even when the app is closed, and renders a convenient update banner card on the Home Screen and About Screen.
- **Local Diagnostics:** Built-in rolling log viewer with instant share/export for troubleshooting.
- **Multi-Language:** English, Traditional Chinese (繁體中文), Simplified Chinese (简体中文), and Japanese (日本語).

---

## Requirements

### Android App (Camera & Viewer)
- **Operating System:** Android 9.0 (Pie / API 28) or higher.
- **Permissions:** Camera, Microphone, Notifications (Android 13+), and Nearby devices (Android 17+).
- **Network:** Active Wi-Fi or mobile data connection. Works on local Wi-Fi (LAN) and over the Internet (WAN).

### Browser-Based Web Viewer (Viewer Only)
- **Supported Platforms & Browsers:**
  - **iOS / iPadOS (15+):** Safari or Home Screen PWA *(recommended: **Share → Add to Home Screen** so paired cameras persist permanently rather than expiring after 7 days of Safari tab inactivity)*.
  - **Android (9+):** Chrome, Edge, or Firefox.
  - **Desktop (Windows / macOS / Linux):** Chrome, Edge, Safari, or Firefox.
- **Browser Capabilities:** Modern browser with **WebRTC**, **WebCrypto** (`crypto.subtle`), and **IndexedDB** enabled, loaded over **HTTPS** (e.g., `https://samlu.github.io/CamMonitor/viewer/`, or `http://localhost` for local testing).
- **Optional Permissions:**
  - **Camera:** Only needed if scanning QR codes inside the Web Viewer (not required when opening a shared `#pair=` link or scanning via the native phone camera).
  - **Microphone:** Only needed when using Push-to-Talk (PTT) intercom.
  - **Local Network Access (Same-LAN Wi-Fi):**
    - **Android 17+ (Chrome):** Enable **Android Settings → Apps → Chrome → Permissions → Nearby devices → Allow**, and allow **Site settings → Local network access** if prompted.
    - **Desktop (Chrome/Edge):** Allow **Site settings → Local network access** when watching cameras on the same Wi-Fi network.
- **Network:** Active Wi-Fi or mobile data connection allowing outbound MQTT over WSS (TLS port `8884`) and WebRTC (UDP/STUN). *(Viewer-only; the camera device must run the Android app.)*

---

## Installation

CamMonitor is distributed as a standalone APK via GitHub Releases with no Google Play account or cloud dependencies required.

1. **Download the APK**:
   - Open [**GitHub Releases**](https://github.com/samlu/CamMonitor/releases/latest) in your browser on both your Camera phone and your Viewer phone.
   - Download the latest `Camonitor-vX.Y.Z.apk` file from the **Assets** section.
2. **Install on Android**:
   - Open the downloaded `.apk` file from your browser's download manager or a file manager app.
   - If prompted with *"For your security, your phone is not allowed to install unknown apps from this source"*:
     1. Tap **Settings** in the dialog prompt.
     2. Toggle on **Allow from this source**.
     3. Return to the installer and tap **Install** (or **Update**).
3. **Grant Permissions**:
   - On first launch, grant **Camera** and **Microphone** permissions (required for video streaming and push-to-talk talkback).
   - On Android 13+, allow **Notifications** (required for the background streaming foreground service and release update alerts).
   - On Android 17+, allow **Nearby devices** (required on both Camera and Viewer phones for direct Wi-Fi P2P streaming on the same local network).

*(Developers can also install directly via ADB: `adb install -r Camonitor-vX.Y.Z.apk`)*

---

## Getting Started

> **Upgrading from v1.x to v2.0.0+:** CamMonitor v2.0.0 introduces a breaking security protocol upgrade (Protocol v2). Update both your Camera and Viewer devices to v2.0.0+ (and reload the Web Viewer). Upgrading automatically clears legacy v1 pairings and rotates device identity keys so you can re-pair once securely.

### 1. One-Time Pairing

Before first use, pair your two devices:

1. **On the Camera Phone:**
   - Open CamMonitor.
   - Tap **Start Camera Mode** (or tap **Pair Viewer** if prompted).
   - A pairing QR code will appear on screen.
2. **On the Viewer Device:**
   - **Android Viewer App:** Open CamMonitor, tap **Start Viewer Mode** (or **Pair Camera**), and scan the QR code on the camera phone.
   - **iPhone / iPad (Zero-Install Web Viewer):** Open the native iPhone Camera app, point it at the QR code, and tap the Safari banner to open `https://samlu.github.io/CamMonitor/viewer/` and pair automatically. *(Tip: On iPhone, tap **Share → Add to Home Screen** and pair once inside the Home Screen app so your paired cameras persist permanently.)*
   - **Laptop / Desktop Browser:** Tap **Share Link** or **Copy Link** below the QR code on the camera phone, send the link to your computer, and click it to pair automatically — or open the Web Viewer and use your webcam / paste the link.
3. Once confirmed, both devices remember the pairing permanently until manually removed. *(Because the one-time pairing secret lives in the `#pair=` URL fragment, it stays strictly in your browser and is never sent to GitHub Pages.)*
   - *Developers:* See [WEB_VIEWER_DEPLOY.md](WEB_VIEWER_DEPLOY.md) to host your own Web Viewer on GitHub Pages.

*(You only need to pair once. Paired devices are remembered permanently until manually removed.)*

---

### 2. Using Camera Mode (The Camera Phone)

1. Open CamMonitor and tap **Start Camera** (or tap **Stealth (Black)** to launch directly into the OLED blackout touch-guard without illuminating the room; the first time, a short dialog explains that the screen goes black and how to swipe to unlock). If the battery is 30% or lower and not charging, an amber hint above the buttons reminds you to plug in. If no viewer is paired yet, you'll be taken to the pairing QR first and the camera then starts in the mode you chose (Stealth stays Stealth).
2. Mount or position your phone facing the area you want to monitor.
3. Check the **Hardware Pre-Flight Bar** at the top of the Home Screen to confirm your charging status (`⚡ Charging`) and network before stepping away. It updates live when you plug/unplug or the network changes, and shows `No Internet` (amber) when the network is attached but has no working internet (e.g. captive portal), and `Ethernet Connected` for wired setups.
4. **Screen Behavior:**
   - **HUD Overlay:** The top bar shows streaming resolution/FPS (`720p 15fps`), active concurrent viewer count (`0/2` in portrait, `0/2 Active` in landscape), paired viewer count (`3/8` in portrait, `3/8 Paired` in landscape), Night mode status, and flashlight status.
   - **Screen Behavior & OLED Black Screen:** While previewing, the display is kept awake. After 60 seconds without touch (or by tapping the **Black Screen** button at the bottom left), the screen switches to black screen mode and releases keep-screen-on, allowing the panel to sleep and the SoC to enter deep suspend. **Swipe to unlock**; the system Back key is ignored while locked.
   - **Camera Standby & Dynamic Wi-Fi:** If no viewer connects within 15 seconds, the camera enters standby mode and releases high-performance Wi-Fi lock to save battery. It will wake up automatically as soon as a paired viewer connects.
5. **To Exit:** Tap **Exit Camera** (or press the Back button and confirm).

---

### 3. Using Viewer Mode (Your Everyday Phone)

1. Open CamMonitor and tap anywhere on a monitored camera tile (or its **Connect ▶** button) to start streaming instantly with zero popup dialogs. Long-press a tile to unpair that camera (a confirmation dialog follows).
2. If you want to add more cameras, tap **+ Pair Camera** (up to 8 cameras supported). On a phone that only watches (cameras paired, no viewers paired), the camera list is shown first and the Broadcaster section collapses into a compact row.
3. **Live Monitoring Controls:**
   - **Top Bar:**
     - Camera device name and live status badge.
     - Dual battery monitor: displays camera battery level (e.g., `Cam 85%⚡`) and viewer battery level (`Viewer 90%`).
     - **Night Mode Button:** Tap to cycle between `Auto`, `Night`, and `Normal` modes.
     - **Torch Button:** Tap to turn the camera phone's flashlight on or off.
   - **Bottom Bar:**
     - **Rotate (90°):** Rotates the video stream 90 degrees clockwise per tap to adjust for camera mounting angles.
     - **Aspect Ratio:** Toggle between full view (Aspect Fit) and full screen (Aspect Fill). You can also double-tap the video to toggle.
     - **Push-to-Talk (PTT):** Press and hold **Hold to Talk** to broadcast your voice to the camera phone. Release to stop speaking.
     - **Audio Mute/Unmute:** Toggle camera audio listening on or off.
3. **To Exit:** Tap the Back arrow at the top-left or use the system back gesture.

---

## Managing Paired Devices

- Tap the **Devices** icon (`Icons.Default.Devices`) on the top-right of the Home Screen to open **Paired Devices**.
- View all paired cameras and viewers along with their pairing dates and IDs.
- Tap the red trash icon next to any device to unpair and revoke its access immediately.

---

## Settings (Language, System Logs & About)

Tap the **Settings** gear icon on the top-right of the Home screen (both Android and Web Viewer) to access:

- **App Language:** Select between *System Default* (*Auto* on Web), *English*, *繁體中文*, *简体中文*, or *日本語*.
- **System Logs:** View connection and signaling diagnostic logs. On Android, tap the Share icon to export the log bundle; on Web Viewer, tap **Copy Logs**.
- **About:** View app version, update checker (Android), Web Viewer URL, open-source license, and contributors.

---

## Design Philosophy: Hardware Longevity & Heat Protection

To prevent spare phones from overheating, battery degradation/swelling, and shortened camera sensor lifespan, CamMonitor is deliberately built as an **on-demand live monitor** rather than a 24/7 continuous recorder:

- **No Continuous Video Recording:** Keeping the camera sensor and video encoder constantly running generates significant heat and degrades the device and battery quickly.
- **No 24/7 Camera-Side Object / Motion Detection:** Continuous computer vision models on the camera phone require holding the camera sensor and NPU/CPU at high utilization indefinitely. Optional Follow Mode runs strictly on the Viewer device during active live viewing.
- **Auto-Standby Power Conservation:** If no viewer is connected for 15 seconds, the camera hardware shuts down completely and enters low-power standby until a viewer connects.
- **Adding These Features:** If your specific use case requires continuous recording or object detection, you can use AI coding tools to extend this open-source codebase (e.g. adding CameraX `VideoCapture` or MLKit object detection onto the existing pipeline).

---

## Privacy & Security

- **No Video Relaying:** Media streams directly peer-to-peer between your phones via WebRTC.
- **End-to-End Encryption (Protocol v2):** Audio, video, and control signals are protected by DTLS-SRTP and directional AES-256-GCM + ECDSA P-256 signatures with canonical AAD and session IDs.
- **Opaque Public Signaling:** Signaling uses daily-rotating HMAC-derived opaque topics (`<2hex>/<30hex>`), random MQTT client IDs, and zero-UUID outer envelopes with automatic HiveMQ / EMQX TLS failover—preventing passive enumeration on public brokers.
- **Pairing & Storage Hardening:** QR pairing pins the camera's public-key hash (`pkHash`), disables screenshots (`FLAG_SECURE`), blocks cloud backup/device transfer of keys and logs, and fails closed to memory-only storage if secure storage is unavailable.
- **Zero Cloud Footprint:** No credentials, tokens, or recordings are sent to or stored on any server.

---

## Legal Notices & Disclaimers

### Trademark Disclaimer
**DJI**, **OSMO**, and **OSMO Mobile** are trademarks or registered trademarks of SZ DJI Technology Co., Ltd. and its affiliates. **CamMonitor** is an independent, community-developed project and is **not affiliated with, endorsed by, sponsored by, or officially connected with DJI** or any of its subsidiaries.

### Disclaimer of Liability
This software is provided **"AS IS"**, without warranty of any kind, express or implied, including but not limited to the warranties of merchantability, fitness for a particular purpose, and non-infringement.

**By using this software, you acknowledge and agree that:**
- If using optional OM7 gimbal control or Follow Mode, you assume full responsibility for verifying that your device is securely mounted, balanced, and unobstructed prior to issuing any motor commands.
- CamMonitor is **not** a certified security, alarm, medical, or life-safety system; you remain responsible for monitoring battery health, thermal conditions, and network reliability on spare devices.
- You use this software entirely at your own risk, and the authors and contributors accept **no liability** for any hardware damage, physical injury, property or data loss, missed alerts/outages, gimbal malfunction, or voiding of the manufacturer's warranty resulting from the use or misuse of this application.
- Unofficial Bluetooth LE / DUML protocol interoperability may change or break without notice following DJI firmware updates.

---

## License

This project is licensed under the Apache License 2.0 - see the [LICENSE](LICENSE) file for details.

