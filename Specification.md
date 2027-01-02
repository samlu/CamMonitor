# CamMonitor — System Specification

## 1. Overview
CamMonitor is a peer-to-peer camera monitoring Android application running across two device roles:
* **Camera Mode (PA - Sender):** Captures 720p video (using hardware-supported AE FPS range closest to soft constraint 20fps, e.g. 15–24fps) and audio via CameraX with dynamic Night extension (`ExtensionMode.NIGHT`) and Camera2 low-light fallback, ambient light sensor monitoring with debounced hysteresis, customizable device naming/renaming, remote flashlight control, 2-way talkback, battery-saving OLED black screen, and real-time battery status reporting.
* **Viewer Mode (PB - Receiver):** Streams real-time video/audio, displays PA's custom device name with real-time rename synchronization, monitors real-time battery percentages & charging statuses of both devices (PA camera & PB viewer), provides a 3-way Night mode toggle (`Auto` / `Night` / `Normal`), supports 90° rotation increments, remote flashlight toggle, and push-to-talk intercom.
* **Browser-Based Web Viewer (Static PWA in `docs/viewer/`):** Enables iPhone/iPad (Safari / Home Screen PWA), Desktop (Windows/macOS/Linux), and Android browsers to pair via `#pair=<base64url>` Universal Pairing Links or QR scan and stream live 720p video/audio, Torch, Night Mode, 90° Rotate, Fit/Fill, and PTT over MQTT-over-WSS + P2P WebRTC with bit-for-bit WebCrypto E2EE parity (`https://samlu.github.io/CamMonitor/viewer/`).
* **Diagnostics & Logging:** Integrated persistent file-based rolling logger. Logs connection states, WebRTC ICE steps, signaling envelopes, camera lifecycle, and security verifications to local files, complete with an in-app log viewer and export/share feature.
* **Testability & Quality Assurance:** Architected for 100% deterministic testability with interface-driven abstraction layers, fake implementations, Coroutine `TestDispatcher` time control, and comprehensive Unit, Integration, and Compose UI test suites.
* **Platform & SDK Targets:**
  * **Application ID / Package Name:** `com.a0soft.gphone.camonitor`
  * **Current App Version:** `2.0.3` (`versionCode = 200000399`, Protocol v2 — breaking upgrade from v1.x)
  * **Minimum SDK (`minSdk`):** `28` (Android 9 Pie)
  * **Target SDK (`targetSdk`):** `37` (Android 17)
  * **Compile SDK (`compileSdk`):** `37`
  * **Native Binary Compatibility:** 16 KB ELF page-size alignment verified for WebRTC native libraries (`libjingle_peerconnection_so.so`), ensuring compliance with Android 15+ (API 35+) memory paging requirements.
* **UI Architecture:** Built 100% with **Jetpack Compose** (Material 3) adhering strictly to modern Android and Compose best practices.
* **Security Model:** **Strict Zero-Trust Access Control.** Only explicitly paired viewers can establish signaling, negotiate WebRTC, or receive media. Unauthorized or unauthenticated connection attempts are dropped with zero data leakage.
* **Network & Infrastructure Scope:** 
  * **Zero-Account Setup:** Requires no cloud accounts, no API keys, and no custom hosted servers.
  * **Signaling:** Public TLS-encrypted MQTT broker (`broker.hivemq.com:8883` / `broker.emqx.io:8883`). All signaling payloads are authenticated and encrypted end-to-end.
  * **NAT Traversal Scope:** Uses Google Public STUN (`stun:stun.l.google.com:19302`) + LAN direct host candidates. Direct P2P connection works across LAN, port-restricted cone NATs, and WAN whenever at least one device has a non-symmetric NAT or a public IP. Symmetric-to-symmetric NAT across separate WAN networks is explicitly out of scope.

### 1.1 Project Architecture & Tech Stack
CamMonitor is a private, zero-account, peer-to-peer encrypted home surveillance monitor for Android devices (pairing a camera sender device with viewer receiver devices).

* **Language & Runtime:** Kotlin 2.5.0, Java 17, Android Min SDK 28 (Android 9.0 Pie), Target SDK 37 (Android 17), Compile SDK 37.1.
* **UI Framework:** Jetpack Compose with Material 3, Single-Activity architecture (`MainActivity.kt`).
* **Media & Streaming:**
  * **CameraX 1.4.0** (`androidx.camera:*`) for camera capture, sensor-space resolution mapping, and Night mode extensions.
  * **WebRTC Android 1.2.2** (`io.getstream:stream-webrtc-android`) for low-latency P2P video/audio streaming and DataChannel messaging.
* **Signaling:**
  * **HiveMQ MQTT Client 1.3.3** (`com.hivemq:hivemq-mqtt-client`) connecting via TLS (port 8883) to a public MQTT broker.
  * End-to-end payload encryption using AES-GCM-256 with pre-shared keys generated during QR code pairing.
* **Security & Storage:**
  * `androidx.security:security-crypto:1.1.0-alpha06` (`EncryptedSharedPreferences`).
  * Android Keystore (`AndroidKeyStore`) with hardware-backed ECDSA NIST P-256 keys.
* **Foreground Service:**
  * `CameraMonitorService.kt` keeps streaming active in the background with a partial `WakeLock`. `WifiLock` is managed dynamically: acquired in low-latency mode (`WIFI_MODE_FULL_LOW_LATENCY` / `WIFI_MODE_FULL_HIGH_PERF`) only during active WebRTC streaming with $\ge 1$ connected viewer, and released during standby/inactivity (0 viewers) so the Wi-Fi radio can enter standard power-saving DTIM sleep while receiving MQTT keepalive pings.
* **Background Tasks & Update Engine:**
  * **Android Jetpack WorkManager 2.10.0** (`androidx.work:work-runtime-ktx`) for resilient 24-hour periodic background tasks surviving app terminations and device reboots.
  * Direct GitHub Releases REST API check (`/repos/samlu/CamMonitor/releases/latest`) with pure Kotlin SemVer comparison.
  * Status bar system notifications when a new release is detected while the app is in the background or closed.

### 1.2 Directory & File Map

```text
CamMonitor/
├── AGENTS.md                                # Autonomous agent operational directives & working guide
├── Specification.md                         # Authoritative product & technical specification
├── README.md / README_TW.md / README_JA.md  # Multilingual public documentation
├── WEB_VIEWER_DEPLOY.md                     # Developer guide for self-hosting Web Viewer & config overrides
├── CONFIG.md                                # Parameter reference & Android/Web config generation flow
├── cammonitor.config.json                   # Single source of truth for Tier 1 + Tier 2 app/web config
├── cammonitor.local.json                    # (Optional, gitignored) Local deep-merge override (e.g. private broker/TURN)
├── scripts/
│   └── sync-web-config.mjs                  # Syncs cammonitor.config.json -> docs/viewer/src/config.js & CSP
├── docs/viewer/                             # Static PWA Browser Web Viewer (GitHub Pages)
├── app/
│   ├── build.gradle.kts                     # App module config, GenerateAppConfigTask codegen, dependencies
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml          # Permissions, foreground services, activity
│       │   ├── java/com/a0soft/gphone/camonitor/
│       │   │   ├── CamMonitorApp.kt         # Application singleton & notification channel init
│       │   │   ├── MainActivity.kt          # Compose host activity & navigation routing
│       │   │   ├── data/
│       │   │   │   ├── camera/
│       │   │   │   │   ├── CameraXVideoCapturer.kt # CameraX binding, sensor mapping, Night extension
│       │   │   │   │   └── TorchManager.kt  # Camera flashlight state & hardware control
│       │   │   │   ├── gimbal/
│       │   │   │   │   ├── Om7GimbalManager.kt  # OM7 BLE bridge, lease/deadman, status broadcast
│       │   │   │   │   └── Om7GimbalPrefs.kt    # Persisted OM7 pairing, axis invert, Home pose prefs
│       │   │   │   ├── model/Models.kt      # Domain data classes, signaling events, LogLevel
│       │   │   │   ├── update/
│       │   │   │   │   ├── ReleaseInfo.kt       # GitHub Release model & asset parser
│       │   │   │   │   ├── SemVer.kt            # Semantic Versioning comparator
│       │   │   │   │   ├── VersionCodeHelper.kt # Formula & validation for 32-bit positive versionCode
│       │   │   │   │   ├── ReleaseCheckResult.kt # Sealed class for update check outcomes
│       │   │   │   │   ├── ReleaseChecker.kt    # GitHub Releases REST API client
│       │   │   │   │   └── UpdatePreferenceManager.kt # Throttling, skipped versions, and cached updates
│       │   │   │   ├── security/
│       │   │   │   │   ├── CryptoUtils.kt   # ECDH, ECDSA, RFC 5869 HKDF-SHA256, AES-GCM-256 + AAD
│       │   │   │   │   ├── ProtocolV2.kt    # v2 constants, pkHash, canonical AAD/sig, opaque topics
│       │   │   │   │   ├── RateLimiter.kt   # Per-peer token bucket & auth-failure cooldown limiter
│       │   │   │   │   └── SecurityRepository.kt # KeyStore management, role-isolated cache, v2 migration
│       │   │   │   ├── signaling/
│       │   │   │   │   └── SignalingClient.kt # HiveMQ/EMQX TLS+SNI failover, opaque daily topics, workers
│       │   │   │   ├── tracking/
│       │   │   │   │   ├── ActiveTrackModels.kt         # NormalizedRect, TrackedObject, state/filter/command models
│       │   │   │   │   ├── ActiveTrackTracker.kt        # Pure-Kotlin IoU + velocity matcher & smallest-area hit test
│       │   │   │   │   ├── ActiveTrackServoController.kt # Damped PD servo, -userRot inverse rotation, om7lib curve comp
│       │   │   │   │   ├── ActiveTrackStateMachine.kt   # OFF/INIT/SELECT/TRACK/LOST/PAUSED + 15s GoHome/Recenter
│       │   │   │   │   ├── ActiveTrackYuvConverter.kt   # Pure-Kotlin BT.601 I420 -> rotated downscaled ARGB
│       │   │   │   │   ├── MediaPipeObjectDetector.kt   # MediaPipe tasks-vision ObjectDetector wrapper
│       │   │   │   │   └── ActiveTrackController.kt     # Lazy init, drop-oldest ~8 Hz sampler, tick loop, logging
│       │   │   │   └── webrtc/
│       │   │   │       └── WebRtcManager.kt # WebRTC PeerConnection, SDP offer/answer, DataChannel
│       │   │   ├── service/
│       │   │   │   └── CameraMonitorService.kt # Sticky foreground streaming service & 15s standby
│       │   │   ├── worker/
│       │   │   │   ├── ReleaseCheckWorker.kt    # CoroutineWorker querying GitHub releases
│       │   │   │   └── UpdateWorkScheduler.kt   # WorkManager periodic check enqueue & policy
│       │   │   ├── time/TimeProvider.kt     # Clock abstraction for deterministic coroutine tests
│       │   │   ├── log/
│       │   │   │   └── AppLogger.kt         # Ring-buffer UI logs, rolling disk files, zip export
│       │   │   └── ui/
│       │   │       ├── home/
│       │   │       │   ├── HomeScreen.kt        # Mode selection, pairing summaries, top bar
│       │   │       │   └── UpdateBannerCard.kt  # Non-blocking M3 update notification card
│       │   │       ├── camera/CameraModeScreen.kt   # Camera mode preview, OLED blackout saver
│       │   │       ├── viewer/ViewerModeScreen.kt   # WebRTC video surface, overlay controls
│       │   │       ├── gimbal/GimbalThumbstick.kt   # 2D Pan/Tilt thumbstick, center-hold & overlay card
│       │   │       ├── tracking/ActiveTrackOverlay.kt # Pixel-aligned box overlay, status pill & COCO label i18n
│       │   │       ├── pairing/
│       │   │       │   ├── CameraPairingScreen.kt   # Displays QR code (PA sender)
│       │   │       │   └── ViewerPairingScreen.kt   # ZXing QR code scanner (PB receiver)
│       │   │       ├── devices/ManageDevicesScreen.kt # Paired devices list & revocation
│       │   │       ├── settings/
│       │   │       │   ├── SettingsScreen.kt        # Grouped M3 Settings screen (Language, Hardware, Logs, About)
│       │   │       │   └── GimbalSettingsScreen.kt  # OM7 BLE scan/pair, invert, Home pose & test pad
│       │   │       ├── log/LogViewerScreen.kt       # In-app log viewer, filters, verbosity menu
│       │   │       ├── about/AboutScreen.kt         # App version, license, contributors card
│       │   │       ├── common/                      # AudioRouting, Battery, Locale, QR, Lifecycle, Notifications, TooltipIconButton
│       │   │       └── theme/                       # Material3 Color & Theme definitions
│       │   └── res/
│       │       ├── xml/data_extraction_rules.xml    # Blocks Android 12+ cloud backup & device transfer
│       │       ├── values/strings.xml               # English / Default strings
│       │       ├── values-b+zh+Hant/strings.xml     # Traditional Chinese (Taiwan)
│       │       ├── values-b+zh+Hans/strings.xml     # Simplified Chinese
│       │       └── values-ja/strings.xml            # Japanese
│       └── test/java/com/a0soft/gphone/camonitor/   # Comprehensive JUnit tests
```

### 1.3 Centralized Configuration (`cammonitor.config.json`)
To eliminate cross-platform drift between Android and the static Web Viewer (and make forking or self-hosting a single-file change), shared infrastructure and tuning parameters live in repo-root [`cammonitor.config.json`](cammonitor.config.json) (fully documented with flow diagram and parameter table in [`CONFIG.md`](CONFIG.md)), with an optional gitignored `cammonitor.local.json` deep-merged on top for private deployments (e.g., custom MQTT brokers or TURN credentials):

* **Tier 1 (Project & Infrastructure):**
  * `project`: `githubOwner`, `githubRepo`, `webViewerBaseUrl` (derives GitHub repo, releases, latest release API, and contributors URLs).
  * `signaling`: `topicPrefix`, `keepAliveSec`, `maxReconnectBackoffMs`, and `brokers[]` (`host`, `tlsPort`, `wssPort`, `wssPath`, `primary`).
  * `webrtc.iceServers[]`: STUN and optional TURN entries (`urls`, optional `username`, `credential`).
* **Tier 2 (Capacity, Media, Power, Updates & Logging):**
  * `webrtc.video`: `width`, `height`, `targetFps`, `minBitrateBps`, `maxBitrateBps`.
  * `limits`: `maxPairedCameras`, `maxPairedViewers`, `maxConcurrentViewers`.
  * `camera`: `noViewerPauseMs`, `oledAutoLockSec`, `maxRecoveryAttempts`, `nightMode` (`luxEnter`, `luxExit`, `debounceMs`), `battery` (`lowPercent`, `broadcastWarnPercent`).
  * `updates`: `checkIntervalHours`, `flexIntervalHours`, `httpTimeoutMs`.
  * `logging`: `maxFileSizeMb`, `maxBackupFiles`, `androidMemoryEntries`, `webMemoryEntries`.
* **Android Code Generation:** `GenerateAppConfigTask` in `app/build.gradle.kts` validates the merged JSON and emits compile-time `com.a0soft.gphone.camonitor.config.AppConfig` (`const val` primitives/strings + typed `BrokerConfig` / `IceServerConfig` lists) into each variant's generated Kotlin sources. Existing companion constants delegate to `AppConfig.*`.
* **Web Viewer Sync:** `node scripts/sync-web-config.mjs` validates the same merged JSON, writes `docs/viewer/src/config.js` (`APP_CONFIG`), and keeps `docs/viewer/index.html`'s CSP `connect-src` aligned with `signaling.brokers[]` (`--check` verifies zero drift).
* **Protocol Invariants Kept Hardcoded:** Cryptographic domain separation (`secp256r1`, Protocol v2 RFC 5869 HKDF salts/infos, 12B GCM IV / 128-bit tag, canonical `|` AAD/sig framing, opaque daily topic derivation), anti-replay windows (`±120s`, fail-closed 2,000 nonce cap), payload/ICE/DataChannel bounds (`64 KB` / `16 KB` / `4 KB` / `200` candidates), and storage/channel identifiers remain intentionally hardcoded to prevent silent wire incompatibilities or downgrade regressions.
* **Parity Tests:** `AppConfigParityTest.kt` (Android JVM) and `docs/viewer/test/config.test.js` (Node.js) verify Android, Web Viewer, and CSP match `cammonitor.config.json`.

---

## 2. Security Architecture & Access Control

```mermaid
sequenceDiagram
    autonumber
    participant PA as Camera (PA)
    participant PB as Viewer (PB)
    participant MQTT as Public MQTT Broker

    Note over PA: User configures Camera Name<br/>Generate ephemeral OTP<br/>Show QR Code
    PB->>PA: Scan QR (Reads PA ID, PA Name, PA PubKey, Ephemeral OTP)
    Note over PB: Store PA Name & ID<br/>Generate PB ECDSA KeyPair
    PB->>MQTT: Publish PAIR_REQUEST (Signed by PB PrivKey, Encrypted with HKDF(OTP))
    MQTT->>PA: Forward PAIR_REQUEST
    Note over PA: Verify OTP & PB Signature.<br/>Add PB PubKey to Whitelist.<br/>Invalidate OTP immediately.
    PA->>MQTT: Publish PAIR_CONFIRM (Signed by PA PrivKey)
    MQTT->>PB: Forward PAIR_CONFIRM
    Note over PB: Pairing Complete. Store PA PubKey.
```

### 2.1 Cryptographic Primitives & Storage (Protocol v2)
1. **Device Identity Keys:**
   * Each device generates an asymmetric **NIST P-256 (`secp256r1`)** EC keypair stored in **Android Keystore** (`AndroidKeyStore`, `PURPOSE_SIGN | PURPOSE_VERIFY | PURPOSE_AGREE_KEY`, `DIGEST_SHA256` only — `DIGEST_NONE` disabled) on API 31+, or encrypted software EC keys on API 28–30.
   * KeyStore initialization retries transient failures up to 2 times without sticky downgrade to software keys. Private keys are hardware-backed (TEE/StrongBox) and never exportable in plaintext.
   * **Breaking v2.0.0 Upgrade Migration:** On first launch after upgrading from v1.x (`protocol_schema_version < 2`), `DefaultSecurityRepository` cleanly wipes legacy v1 pairings, Offer HWMs, connect durations, and connection history, and rotates the device UUID + KeyStore keypair (preserving only the user's custom `device_name`) so legacy UUIDs previously exposed on public `cammonitor/+/rx` topics are permanently retired.
2. **Key Storage, Role Isolation & Whitelisting:**
   * **Camera (PA):** Maintains an **Authorized Viewer Whitelist** (`MAX_PAIRED_VIEWERS = 8`, `MAX_CONCURRENT_VIEWERS = 2`) with `deviceId`, `publicKeyBase64`, `name`, `pairedTimestamp`, `role = "VIEWER"`, and last-working `broker`.
   * **Viewer (PB):** Maintains up to **8 Camera devices** (`MAX_PAIRED_CAMERAS = 8`) with `role = "CAMERA"` and last-working `broker`.
   * **Role-Isolated In-Memory Cache (`"$deviceId:$role"`):** `DefaultSecurityRepository` caches parsed `PairedDevice` entries keyed by `deviceId:role` so mutual Camera+Viewer pairings between the same two phones never overwrite each other and incoming lookups execute in $O(1)$ memory without touching `EncryptedSharedPreferences`.
   * **Backup & Device-Transfer Blocking:** `AndroidManifest.xml` specifies `android:allowBackup="false"` and `android:dataExtractionRules="@xml/data_extraction_rules"` excluding `sharedpref` and `files/logs/` from both `<cloud-backup>` and `<device-transfer>` on Android 12+.
   * **Secure storage failure model (fail closed, never plaintext on disk):** opening the store is retried once; if corrupt, store + master key are wiped and recreated; if still unrecoverable, falls back to in-memory only (`InMemorySharedPreferences`) and logs ERROR. Non-security UI preferences live in `"cammonitor_ui_prefs"`.
3. **Standard RFC 5869 HKDF-SHA256 & Directional Key Separation:**
   * **OTP Keys (Pairing):** `otpReqKey`, `otpConfirmKey`, and `pairTopicKey` are derived via standard RFC 5869 HKDF-SHA256 (Extract with salt `"CamMonitor-v2-OTP-Salt"`, Expand with distinct info labels `"CamMonitor-v2-OTP-Req"`, `"CamMonitor-v2-OTP-Confirm"`, `"CamMonitor-v2-Pair-Topic"`).
   * **Paired E2EE & Mailbox Keys:** ECDH shared secret is extracted with salt `"CamMonitor-v2-ECDH-Salt"` (cached by SHA-256 hash of key identifiers, never raw private key strings, evicted on peer revocation) and expanded into directional AES-256-GCM keys (`"CamMonitor-v2-E2EE|<senderId>|<recipientId>"` so `PA→PB ≠ PB→PA`) and per-pair mailbox topic key (`"CamMonitor-v2-Topic-Key"`).

### 2.2 Pairing Security Lifecycle, QR Fingerprinting & Device Naming
* **Device Name Configuration on PA:**
  * Default name `"CamMonitor-" + last 4 chars of UUID`, customizable 1–32 Unicode code points, sanitized via `sanitizeDeviceName()` (trims whitespace, strips ISO control characters, preserves CJK & punctuation).
* **Ephemeral One-Time Token (OTP) & Public Key Pinning (`pkHash`):**
  * QR payload (`ver = 2`) includes 256-bit `secret` (min 32 chars), camera's active `broker`, and `pkHash = base64url(SHA-256(paSpki)[0..15])` (22 chars, 128-bit collision resistance).
  * **Screenshot Protection:** `CameraPairingScreen` sets `WindowManager.LayoutParams.FLAG_SECURE` while displayed to prevent screenshots and screen recordings of the pairing QR/OTP.
  * **Strict Single-Use Lock:** OTP expires after 5 minutes or locks strictly to the first confirmed `pbDeviceId` (`confirmedDeviceId`) during the 4-second `PAIR_CONFIRM` retransmission window, rejecting any second device attempting to hijack the same OTP.
  * **Mutual Authentication Handshake & Public Key Immutability Guard:** PB encrypts `PAIR_REQUEST` with `otpReqKey` to PA's ephemeral opaque topic (`HMAC(pairTopicKey, "pa-rx|" + paId)`). PA replies with `PAIR_CONFIRM` encrypted with `otpConfirmKey` to PB's ephemeral opaque topic (`HMAC(pairTopicKey, "pb-rx|" + paId + "|" + pbId)`). PB verifies `constantTimeEquals(SHA256_16(paPub), qr.pkHash)` (defeating shared-link MitM), verifies ECDSA PoP, and enforces the Public Key Immutability Guard before saving. Legacy v1 QR codes fail fast with explicit `VersionMismatch` UI feedback.

### 2.3 Protocol v2 Zero-Metadata Envelopes, Opaque Topics & Anti-Replay
Every v2 signaling envelope published on the public MQTT broker carries **zero plaintext device UUIDs**:

```json
{
  "v": 2,
  "ts": 1764000000000,
  "n": "32-char-lowercase-hex-16-bytes",
  "iv": "base64-12-bytes-iv",
  "ct": "base64-aes-256-gcm-ciphertext",
  "tag": "base64-16-bytes-gcm-tag",
  "sig": "base64-ecdsa-der-signature"
}
```

* **Opaque Daily-Rotating Topics & Anonymous Client IDs:**
  * Clients connect with ephemeral random MQTT client IDs (`c-<16hex>`).
  * Each paired peer receives its own daily-rotating opaque inbox topic (`<2hex>/<30hex>` = first 16 bytes of `HMAC-SHA256(pairMailboxKey, "rx|<recipientId>|<dayBucket>")`, subscribed for `dayBucket - 1..+1` with a 15-minute UTC rollover watcher). No `cammonitor/` prefix or device UUID ever appears on MQTT topics.
* **Verification Protocol (AES-GCM Before ECDSA):**
  1. **Bounded Queue, Size Cap & Per-Peer Rate Limiter:** Frames flow through a bounded `Channel(128, DROP_OLDEST)` with 2 workers. Payloads $> 64\text{ KB}$ (paired) or $> 16\text{ KB}$ (pairing) are dropped before JSON parsing. `PeerRateLimiter` enforces a token bucket (`60` burst / `30/s` refill) and a `5s` cooldown after `10` auth failures within `10s`.
  2. **Topic-Bound Sender Resolution & Replay Window:** Sender is determined by the subscribed opaque topic binding. `v == 2`, `n` matches `^[0-9a-f]{32}$`, `ts` is within `now ± 120s` (overflow-safe), and `seenNonces` is capped fail-closed at `2,000` unexpired entries (expired entries are swept on throttle; unexpired nonces are never evicted).
  3. **AES-256-GCM Decrypt FIRST (with Canonical AAD):** Strictly enforces `iv.size == 12` and `tag.size == 16` with canonical `|`-delimited AAD (`cm2|e2ee|<sender>|<recipient>|<ts>|<n>`, `cm2|pair-req|<paId>|<ts>|<n>`, or `cm2|pair-confirm|<paId>|<pbId>|<ts>|<n>`). Failed auth rolls back the reserved nonce and emits a throttled `WARN` (no stack trace).
  4. **ECDSA P-256 Verify SECOND:** Verifies ASN.1 DER signature over canonical `|`-delimited input covering `iv`, `ct`, and `tag`.
  5. **Offer HWM, Session ID (`sid`) & SDP/ICE Guards:** `Offer` timestamps are checked against the persisted per-sender High-Water Mark (`OfferReplayGuard`). All session messages (`Offer`, `Answer`, `IceCandidate`, `Reject`, `CameraWaking`) require a 64-bit hex `sid`; stale/mismatched `sid` frames are ignored. Remote `Offer`/`Answer` SDPs undergo structural validation (`v=0`, `≤ 32 KB`, `≤ 512` lines, no control chars, `1..3` allowlisted `m=` sections in `{video, audio, application}`) prior to `setRemoteDescription()`. Loopback and unspecified ICE candidates (`127.x.x.x`, `::1`, `0.0.0.0`, `::`, expanded IPv6 forms, and IPv4-mapped IPv6 forms such as `::ffff:127.0.0.1` / `::ffff:0.0.0.0`) are filtered bidirectionally on both Android and Web Viewer. Remote/local ICE candidate caches are capped at `200` per peer. DataChannel control frames are capped at `4 KB` with strict numeric/enum validation (`pct 0..100`, `fps 0..240`, `mode ∈ {AUTO, NIGHT, NORMAL}`, non-blank `name ≤ 256`). Pairing rate-limit buckets (`pairing:req`, `pairing:confirm`) are reset whenever a fresh pairing inbox topic is subscribed.

### 2.4 Dynamic Device Renaming Synchronization
* When a user renames PA (either in Home Screen or while streaming):
  1. PA updates local persistent storage.
  2. If viewers are actively connected, PA broadcasts an authenticated control command over all active WebRTC DataChannels:
     ```json
     {"cmd": "RENAME", "name": "Baby Nursery Cam"}
     ```
  3. Active PB viewers instantly update their top HUD title and local persistent database record for this PA.
  4. If PB is disconnected (or hasn't connected yet) when PA is renamed:
     * **Signaling Handshake Sync:** PA includes its current device name inside the encrypted WebRTC `ANSWER` signaling message (`{"type": "ANSWER", "sdp": "...", "cameraName": "..."}`). PB updates its local persistent store and HUD title immediately upon applying the Answer.
     * **DataChannel Open Sync:** As soon as the WebRTC DataChannel transitions to `OPEN`, PA automatically dispatches a `RENAME` command carrying the latest camera name.
     * **Query Status Sync:** Any incoming `QUERY_BATTERY` command from PB elicits both the latest battery status and a `RENAME` command with the latest camera name.

### 2.5 Media Stream & WebRTC Security
* **DTLS-SRTP Fingerprint Verification:**
  * WebRTC media is encrypted end-to-end via DTLS-SRTP.
  * The DTLS certificate fingerprint is embedded within the authenticated and signed SDP offer/answer.
* **Role-Based Access Control & Whitelist Filtering:**
  * **Camera (PA):** Verifies that incoming signaling messages originate exclusively from devices in `getPairedViewers()`.
  * **Viewer (PB):** Resolves target cameras exclusively from `getPairedCameras()`.
* **Gated Remote Intercom Audio:**
  * Incoming viewer `AudioTrack`s on Camera (PA) are initialized in the **disabled** state (`track.setEnabled(false)`).
  * Audio is enabled dynamically only upon verified receipt of `ControlCommand.PttStart` and routed to speaker.
  * Multi-viewer PTT states are tracked per peer (`activePttPeers = ConcurrentHashMap.newKeySet<String>()`), ensuring one viewer's release does not clobber another viewer's active intercom session. PTT state is purged on peer disconnection or close.
* **DataChannel Command Authentication & State Synchronization:**
  * Remote commands (`TORCH`, `TORCH_REPORT`, `PTT`, `RENAME`, `BATTERY`, `QUERY_BATTERY`, `SET_NIGHT_MODE`, `NIGHT_MODE_REPORT`, `FPS_REPORT`) are only accepted on DataChannels belonging to authenticated WebRTC PeerConnections established via the verified signaling handshake.
  * Flashlight status is bidirectionally synchronized: PA dispatches `TORCH_REPORT` on DataChannel open, in response to `QUERY_BATTERY`, and immediately upon local or remote torch toggles.

### 2.6 Revocation & Unpairing
* Both devices provide device unpairing options:
  * Via the dedicated **"Manage Paired Devices"** screen.
  * PB also allows quick unpairing directly within the **Camera Selection Dialog**.
* When a user removes a paired device:
  1. The target device's key and metadata are wiped from persistent storage.
  2. Any active WebRTC `PeerConnection` with that device is immediately terminated.
  3. Subsequent signaling messages from that device fail authentication/whitelist checks and are dropped.

---

## 3. Persistent Diagnostics & File Logging System

### 3.1 Architecture & Storage
* **Location:** Written exclusively to application-specific sandboxed internal storage:
  `context.filesDir/logs/cammonitor.log`
  *(Protected from world/MTP access on Android 9+; accessible through the in-app log viewer and system share sheet).*
  * Any legacy external logs under `context.getExternalFilesDir("logs")` are automatically purged on startup.
* **Thread-Safe StateFlow:** In-memory diagnostic logs are buffered in a bounded circular buffer (max 500 entries) and published throttled (every 300 ms) to `_logsFlow` to prevent GC churn during heavy logging bursts. On process startup, the tail (up to 200 lines / 64 KB) of the previous on-disk log is preloaded into the buffer, preserving cross-session diagnostic history directly in the in-app Log Viewer after process restarts, kills, or crashes.
* **Rolling Policy:**
  * Max file size: **8 MB** per file.
  * File rotation: Keeps up to **5 rolling backups** (`cammonitor.log`, `cammonitor.1.log` … `cammonitor.5.log`).
  * Total disk budget: Capped at **~48 MB** maximum. The previous 2 MB × 4 policy held roughly eleven hours, so an overnight failure overwrote its own evidence.
  * Log Bundle Export: Exports a consolidated zip archive (`cammonitor-logs.zip`) containing the active log and all available rolling backup files via Android Share Sheet (`application/zip`), automatically redacting full RFC-4122 device UUIDs into short correlation tags (`abcd…1234`) during export.
* **Write Path:**
  * Entries are funnelled through a bounded `Channel` (capacity 4096) into a single writer coroutine holding a long-lived `BufferedWriter`, flushed every **32 lines** or after **1 s** idle. The previous implementation opened, wrote and closed the file once per line.
  * `minLevel` filters what reaches the file (toggleable between `DEBUG` and `INFO` in the Log Viewer); mandatory entries (session markers, crash traces) bypass the filter.
* **Log Entry Format:**
  `[2026-10-12 17:20:01.432 +12.3s] [INFO] [WebRtcManager] {webrtc-signaling} ICE connection state changed: CONNECTED`
  * The elapsed offset (`+12.3s`) is monotonic time relative to process start, immune to NTP jumps and timezone shifts, making stalls or gaps immediately visible.
  * The thread name is recorded per entry (`{thread}`) to distinguish interleaved audio, signaling, camera, and UI threads.
* **Session Boundaries:**
  * `===== SESSION START pid=... =====` / `===== SESSION END (reason) =====` bracket each run.
  * On startup, the previous run's tail (last 4 KB) is inspected for clean termination. If missing, a warning is logged indicating ungraceful termination (system kill, force stop, or crash).
  * An `UncaughtExceptionHandler` synchronously writes fatal crash stack traces directly to disk (`appendSync`), bypassing coroutine queues to ensure persistence before process death.

### 3.2 Key Events Logged
1. **Signaling & MQTT:**
   * MQTT connection state (`CONNECTING`, `CONNECTED`, `TLS_ESTABLISHED`, `DISCONNECTED`).
   * Topic subscriptions and publications (sanitized, excluding raw encryption keys).
   * Handshake drop events with reason codes (`REJECT_UNAUTHORIZED_SENDER`, `REJECT_REPLAY_DETECTED`, `REJECT_MAX_CAPACITY`).
2. **WebRTC & Media Pipeline:**
   * Local & Remote SDP generation and set state (`OfferCreated`, `AnswerApplied`).
   * ICE gathering state, candidate counts (Host, Srflx/STUN), and pair selection.
   * `IceConnectionState` & `PeerConnectionState` transitions (`CHECKING`, `CONNECTED`, `FAILED`, `DISCONNECTED`).
   * Camera lifecycle events: Camera open, frame encoder initialization, sensor errors, torch toggles, ambient light sensor readings, and dynamic Night Extension rebinds (`ExtensionMode.NIGHT`).
3. **Power & App Lifecycle:**
   * Foreground Service startup, shutdown, and notification bindings.
   * OLED Black Screen activations, swipe-to-unlock events (including gestures rejected inside the 300 ms lock gate), and 60-second idle countdown triggers.
   * 15s viewer absence camera release triggers.
4. **DataChannel Messages:**
   * Inbound and outbound control messages (`TORCH`, `PTT_START`, `PTT_STOP`, `RENAME`, `BATTERY`, `QUERY_BATTERY`, `SET_NIGHT_MODE`, `NIGHT_MODE_REPORT`).

---

## 4. UI Architecture & Jetpack Compose Standards

### 4.1 Design Guidelines & Theme
* **Toolkit:** Jetpack Compose with Material 3 (`androidx.compose.material3`).
* **Design Philosophy:** Dark-first UI (OLED power conservation, minimal distraction for monitor usage).
* **Color Palette (Dark Theme Tokens):**
  * `Primary`: Cyan / Teal Accent (`#00E5FF` / `#00B4D8`) — high visibility for status indicators.
  * `Surface`: Deep Charcoal (`#121212`), `SurfaceContainer`: (`#1E1E1E`), `SurfaceContainerHigh`: (`#2A2A2A`).
  * `StatusLive`: Emerald Green (`#00E676`).
  * `StatusWarning`: Amber (`#FFD600`).
  * `StatusError`: Sunset Red (`#FF5252`).
* **Typography:** Material 3 Type Scale with monospace formatting for technical metrics (FPS, resolution, timers, logs).
* **Adaptive App Launcher Icon:**
  * Canvas dimension: $108 \times 108\text{ dp}$.
  * Safe Zone Compliance: All critical visual elements (camera body, lens, pupil, monitor status dot) are strictly centered inside the Material Design circular safe zone of diameter $66\text{ dp}$ (centered at coordinates $(54, 54)$ with radius $33\text{ dp}$), preventing clipping across all OEM adaptive masking geometries (circle, squircle, rounded square).
  * Layering: Features dedicated foreground (`ic_launcher_foreground.xml`), dark background (`ic_launcher_background.xml`), and tinted monochrome (`ic_launcher_monochrome.xml`) layers for full Material You dynamic theming on Android 13+.

### 4.2 State Architecture & Recomposition Best Practices
* **Unidirectional Data Flow (UDF):**
  * State flows down via immutable `@Immutable` data classes exposed by `StateFlow<UiState>`.
  * Events flow up via ViewModel function invocations or UI event lambdas.
  * UI state collected via `collectAsStateWithLifecycle()` in composable functions.
* **Stateful vs. Stateless Pattern:**
  * Every screen is structured as:
    * `XxxRoute` (Stateful): Injects `ViewModel`, handles navigation events.
    * `XxxScreen` (Stateless): Takes `uiState` and callback lambdas (`onEvent: () -> Unit`). Enables Compose Previews and isolated unit testing.
* **Lifecycle Awareness & Foreground Return:**
  * Screen-level data refreshing on returning to foreground (e.g., returning from child Activities, pairing flows, or system settings) MUST use `LifecycleResumeEffect` rather than `LaunchedEffect(Unit)`, ensuring data reloads on both initial composition and subsequent Activity `ON_RESUME` events.
* **Hybrid View Interop (`AndroidView`):**
  * WebRTC's `SurfaceViewRenderer` and Camera preview are wrapped via `AndroidView` with explicit `DisposableEffect` cleanups:
    * `SurfaceViewRenderer.release()` called on disposal.
    * Camera2 / CameraX providers unbound on disposal.

---

## 5. Detailed UI Screen Specifications

### 5.1 Screen 1: Operational Command Center (Home Screen)
* **Top App Bar:**
  * Title: `"CamMonitor"` (HeadlineMedium, bold).
  * Actions:
    * `IconButton(Icons.Default.Devices)` $\to$ Opens **Paired Devices Management** (`AppScreen.MANAGE_DEVICES`).
    * `IconButton(Icons.Default.Settings)` $\to$ Opens **Settings Screen** (`AppScreen.SETTINGS`), which consolidates **App Language**, **System Logs**, and **About**.
* **Hardware Pre-Flight Telemetry Bar (`HardwarePreflightBar`):**
  * Integrated directly below the top bar, providing instantaneous hardware status before deployment.
  * Real-time reactive updates via registered `ACTION_BATTERY_CHANGED` receiver and `ConnectivityManager.NetworkCallback`.
  * **Battery Status:** Displays percentage and charging state:
    * Charging: `"<pct>% ⚡ Charging"` (`Icons.Default.BatteryChargingFull`, Primary tint).
    * Low Battery ($\le 20\%$ and not charging): `"<pct>% ⚠️ Low Battery"` (`Icons.Default.BatteryStd`, Error tint).
    * Normal: `"<pct>% Battery"` (`Icons.Default.BatteryStd`).
  * **Network Transport Status** (pure mapping in `classifyNetwork()`, `HomeLogic.kt`; reads `NET_CAPABILITY_INTERNET` / `NET_CAPABILITY_VALIDATED`):
    * Wi-Fi (validated): `"Wi-Fi Ready"` (`Icons.Default.Wifi`).
    * Ethernet (validated): `"Ethernet Connected"` (`Icons.Default.SettingsEthernet`) — wired dock setups are never reported as disconnected.
    * Cellular (validated): `"Cellular Data"` (`Icons.Default.SignalCellularAlt`).
    * Network attached but not validated (captive portal / dead uplink): `"No Internet"` (`Icons.Default.WifiOff`, `StatusWarning` amber tint). Never shown as "Wi-Fi Ready".
    * Disconnected: `"No Network"` (`Icons.Default.WifiOff`, Error tint).
  * Battery uses `isBatteryLow(percentage, isCharging)` (≤ 20% and not charging).
  * Battery is observed through `BroadcastReceiver` (`ContextCompat.RECEIVER_NOT_EXPORTED`) and network through `registerDefaultNetworkCallback` via `AndroidTelemetryDataSource`, with `WhileSubscribed(5_000)` automatically unregistering hardware callbacks when `HomeRoute` leaves composition.
  * **Architecture & State Management:**
    * Implemented via the `HomeRoute` (stateful) and `HomeScreen` (stateless) pattern (§4.2).
    * `HomeViewModel` exposes `uiState: StateFlow<HomeUiState>` (with `isLoaded` preventing initial layout pop and premature dialog triggers).
    * Screen refresh and notification dismissals are bound via `LifecycleResumeEffect(Unit)` in `HomeRoute`, ensuring state re-synchronizes when returning to foreground from pairing flows, system settings, or backgrounding.
    * Storage and telemetry abstracted via `HomePreferencesDataSource`, `TelemetryDataSource`, and `UpdateRepository`, making `HomeViewModel` 100% testable on the JVM without Robolectric.
    * Storage read failures preserve last-known good state (`getOrDefault`) to prevent transient Keystore errors from wiping paired devices into empty lists, while surfacing a localized error card banner (`home_storage_load_error`) with an explicit retry action (`onRetry`).
    * Background update check in `HomeViewModel` is serialized by `activationMutex` and rate-limited via `UpdateRepository.shouldCheck()`.
    * `HomeScreen` has zero Android Context or Singleton dependencies and is fully `@Preview`-compatible.
* **Release Update Banner (`UpdateBannerCard`):**
  * Rendered conditionally above operational cards when a newer GitHub release is detected and not skipped.
  * Styling: Material 3 `OutlinedCard` using `SurfaceContainerHigh` color and `Icons.Default.SystemUpdate`.
  * Text: Displays localized version announcement (`"Version vX.Y.Z Available"`) with changelog / release notes preview.
  * Actions:
    * `"View & Update"` (`Button`): Launches external browser via `Intent.ACTION_VIEW` targeting GitHub release URL.
    * `"Skip This Version"` (`TextButton`): Persists skipped version to `UpdatePreferenceManager`; suppresses subsequent notifications for this version.
    * Close icon (`"X"`): Dismisses card for current app session without skipping permanently.
* **Body Layout & Adaptive Orientation:**
  * Enabled with vertical scroll (`Modifier.verticalScroll(rememberScrollState())`) to guarantee complete access across all screen densities and font scales.
  * **Portrait Mode:** Sections are arranged vertically with 16dp spacing (`HardwarePreflightBar` $\to$ `UpdateBannerCard` $\to$ first console $\to$ second console). Order is role-adaptive (see below).
  * **Landscape Mode:** The two consoles sit side by side in a `Row` with 16dp spacing, first console in the left column (`weight(1f)`) and second in the right (`weight(1f)`), both constrained to `height(IntrinsicSize.Max)` and `fillMaxHeight()`.
  * **Role-adaptive ordering (`homeLayoutFor()` in `HomeLogic.kt`):** default `BROADCASTER_FIRST` = Broadcaster Console, then Monitored Cameras. When `pairedCameras > 0 && pairedViewers == 0` (a viewer-only device) the layout becomes `CAMERAS_FIRST`: Monitored Cameras first and the Broadcaster collapses into `CompactBroadcasterRow`. Because the camera cannot be launched until a viewer is paired, the row offers exactly one action — a `FilledTonalButton("Pair Viewer")` (with `PersonAdd`) that opens the pairing QR (and clears any stealth intent) — plus a one-line hint ("Pair a viewer to use this phone as a camera"). The title + camera-name area is tappable (pencil icon) and opens the Rename dialog so the camera can be renamed before it is ever started. Stealth/Start appear on the full Broadcaster card as soon as one viewer is paired. Any other combination keeps the default order so the screen does not reshuffle. Each section composable is declared once and placed per orientation, so portrait and landscape cannot diverge.
* **Consoles & Interactive Sections:**
  1. **Broadcaster Console Card (`BroadcasterConsoleCard`):**
      * Styling: Material 3 `OutlinedCard` (`RoundedCornerShape(20.dp)`). To keep "this phone as camera" visually distinct from the remote-camera tiles below, the card has a faint cyan wash (`primary` alpha 0.08 composited over `surfaceContainerHigh`) and a `primary` alpha 0.45 1dp border (also applied to `CompactBroadcasterRow`). Camera tiles stay neutral (`surfaceContainerHigh`, `outlineVariant` border).
     * Header:
       * Squircle Icon: `Icons.Default.Videocam` (40dp squircle with `primaryContainer` alpha 0.4, Primary cyan tint).
       * Title: `"BROADCASTER (THIS DEVICE)"` (labelSmall, bold, primary tint).
       * Subtitle: Dynamic authorized viewer status (`"<count>/8 Viewers Authorized"` vs `"No viewers paired yet"`).
       * Action: `IconButton(Icons.Default.PersonAdd)` (visible if viewer count $< 8$) $\to$ Launches QR code display.
     * Camera Name Chip:
       * Encapsulated in a rounded tonal surface (`RoundedCornerShape(10.dp)`) displaying `"Camera Name: <Name>"` with `Icons.AutoMirrored.Filled.Label` and edit pencil.
       * Tapping opens **Camera Name Edit Dialog**.
      * Low-battery hint (`shouldWarnLowBatteryBeforeBroadcast()`): when battery is ≤ 30% and not charging, an inline amber `BatteryAlert` row (`"Battery at N% and not charging. Plug in before leaving the camera running."`) is shown directly above the launch buttons. Threshold is deliberately earlier than the red pre-flight-bar threshold (≤ 20%). Shown on the full Broadcaster card (not on the compact viewer-only row).
     * Dual Launch Action Buttons:
       * `[🌙 Stealth (Black)]` (`FilledTonalButton`): Directly launches Camera Mode into the OLED Black Screen touch-guard (`initialLocked = true`, 0.01 brightness, `FLAG_KEEP_SCREEN_ON` released) without blinding the room with a bright viewfinder first.
        * **First-run explanation (once):** the very first Stealth launch shows an `AlertDialog` ("Going dark": screen turns fully black and locks, swipe in any direction after a moment to unlock, camera keeps streaming) with `[Go dark]` / `[Cancel]`. Confirming sets `stealth_intro_seen = true` in the non-security `"cammonitor_ui_prefs"` store and launches; later launches go straight through. Cancel leaves the flag unset.
       * `[▶ Start Camera]` (`Button`, Primary Cyan): Standard live camera launch with live local viewfinder active.
       * If 0 viewers are paired, tapping either button routes to Camera Pairing QR Display first (`broadcasterLaunchRoute()` → `PAIR_VIEWER_FIRST`). The Stealth choice is preserved across the pairing detour (`StealthLaunchIntent`), so after a successful pairing the camera still starts in the mode the user picked. The intent is cleared whenever the user leaves Camera Pairing or Camera Mode (including via system Back) and by the explicit `PersonAdd` / Manage Devices pairing entry points, so it can never leak into a later normal launch.
  2. **Monitored Cameras Section (`MonitoredCamerasSection`):**
     * Header: `"MONITORED CAMERAS (<count>/8)"` (labelMedium, bold) with `TextButton("+ Pair Camera")` (visible if count $< 8$).
     * Camera List: Each paired camera renders as a first-class `DirectCameraTile`:
        * Spacing: in portrait the two consoles are separated by 28dp (16dp column spacing + 12dp spacer) — larger than the 16dp used between other Home elements.
        * Squircle Icon: `Icons.Default.Visibility` (42dp, `secondaryContainer` alpha 0.35) — deliberately different from the Broadcaster card's `Videocam` so "watch" and "be the camera" are never the same glyph.
       * Name & Metadata: Camera name (titleMedium, bold) and last-connected status (e.g., `"Connected just now"`, `"Connected 2 hr ago"`, `"Connected 3 d ago"`, or `"Not connected yet"` if never viewed). Managed via `CameraConnectionHistory` in non-security UI preferences and calculated via pure `calculateLastConnectedTime()`. The device-ID snippet and pairing timestamp are intentionally not shown on the tile (kept in Manage Devices for audit).
       * Whole-tile tap: The entire tile is clickable (`combinedClickable`, clipped to the 16dp shape) and connects immediately — large touch target.
       * Direct Launch CTA: `FilledTonalButton("Connect ▶")` $\to$ Immediately initiates WebRTC connection and launches Viewer Mode targeting that camera with **zero modal dialogs**.
       * Unpair shortcut: **Long-press** the tile (accessibility long-click label `"Remove Camera"`) $\to$ opens **Unpair Camera Confirmation Dialog**. There is no always-visible trash button on the tile (a mis-tap next to `Connect` is costly); the regular entry point remains Manage Devices.
     * Empty State: When 0 cameras are paired, renders an inviting dashed/outlined card with `Icons.Default.QrCodeScanner`, `"Pair a New Camera"`, and `"Tap to scan QR code from another CamMonitor device"`.
* **Unpair Camera Confirmation Dialog (Compose AlertDialog):**
  * Trigger: Long-pressing a `DirectCameraTile`.
  * Icon: `Icons.Default.Warning` (Error tint).
  * Title: `"Unpair Camera"`.
  * Message: `"Are you sure you want to unpair \"<Camera Name>\"? You will need to scan its QR code again to reconnect."`.
  * Buttons: `[Cancel]` and `[Unpair]` (Button in `MaterialTheme.colorScheme.error`).
* **Camera Name Edit Dialog (Compose AlertDialog):**
  * Trigger: Tapping the camera name chip on the Broadcaster card or inside Camera Mode settings.
  * Title: `"Rename Camera"`.
  * Input: `OutlinedTextField` with character counter (`0/32`) and single-line restriction.
  * Buttons: `[Cancel]` and `[Save]`.

---

### 5.2 Screen 2: Pairing Flows

#### 5.2.1 PA — Camera Pairing QR Display Screen
* **Top Bar:** Title `"Pair New Viewer"`, navigation back/cancel button.
* **Center Box:**
  * White card container (`Surface(color = Color.White, shape = RoundedCornerShape(16.dp))`) with 16dp padding to render the QR Code bitmap with high contrast.
  * QR Code size: 260dp $\times$ 260dp (280dp card).
  * **Universal Pairing Link QR Payload (`PairingPayload.toPairingUrl()`):** Encodes `https://samlu.github.io/CamMonitor/viewer/#pair=<base64url-no-padding(JSON)>` using ZXing `ErrorCorrectionLevel.M`, `MARGIN = 1`, `CHARACTER_SET = "UTF-8"`, reactive to 5-minute OTP rotation. Because the secret lives solely in the URL `#fragment`, browsers never send it to GitHub Pages.
* **Below QR Code (Vertically Scrollable):**
  * **Device Name Header:** Shows current name (e.g. `"Broadcasting as: Living Room Cam"`).
  * **Expiration Timer Pill:** Countdown timer showing remaining OTP validity (`Expires in 04:59`). Uses `StatusWarning` color if $< 60$s.
  * **Slot Indicator:** `"Slot 1 of 8 Available"`.
  * **Helper Instructions:** `"Scan with CamMonitor on Android, or scan with your iPhone Camera to open the Web Viewer."`.
  * **Share / Copy Pairing Link Actions:**
    * `Share Link` (`FilledTonalButton`): Launches Android `Intent.ACTION_SEND` share chooser with the `#pair=` link.
    * `Copy Link` (`OutlinedButton`): Copies the `#pair=` link to `ClipboardManager` (marking `ClipDescription.EXTRA_IS_SENSITIVE = true` on Android 13+ / API 33+ to mask the OTP in OS clipboard previews).
    * Security note: `"Single-use link expires in 5 minutes"`.
* **Bottom Action:**
  * `OutlinedButton`: `"Cancel Pairing"` $\to$ Invalidates OTP, returns to Home Screen.

#### 5.2.2 PB — Viewer Pairing Scanner Screen
* **Parsing Backward Compatibility:** Uses `PairingPayload.fromQrContent()` to accept both new `#pair=<base64url>` Universal Pairing Links and legacy raw JSON QR codes.
* **Viewfinder:** Full-screen CameraX preview rendered via `AndroidView`.
* **Overlay:**
  * Semi-transparent dark mask with a central transparent cutout (260dp $\times$ 260dp) and rounded corners.
  * Cyan scanning reticle / animated line moving vertically inside the cutout.
* **Top Bar:** Back button and Flashlight toggle button (to illuminate paper or dark screens).
* **Bottom Prompt:** Pill card with `"Align QR code within the frame to pair"`.
* **Error State:** If camera permission denied, displays standard M3 permission rationale card with a `"Grant Camera Permission"` button.
* **Lifecycle & Resource Coexistence:**
  * CameraX `ProcessCameraProvider` and analyzer executor are explicitly unbound and shut down upon QR code detection, `AndroidView.onRelease`, and `DisposableEffect.onDispose` to release physical camera hardware immediately and prevent OS `CameraService` eviction conflicts when navigating to WebRTC Camera Mode.
  * `WebRtcManager.startCameraCapture()` proactively unbinds any dangling CameraX session prior to initializing WebRTC's `Camera2Capturer`, tracks active frame generation (`isCameraCapturing`), and registers an automatic 1-second recovery restart via `onCameraUnexpectedClosed` if the camera hardware is closed or evicted.

---

### 5.3 Screen 3: Camera Mode (PA - Sender)

#### 5.3.1 Active Streaming View
* **Background:** Live camera preview via CameraX (`CameraXVideoCapturer` delivering to WebRTC `SurfaceTextureHelper`).
* **Top Status HUD (Semi-transparent dark pill overlays):**
  * **Live Stream Badge:** Emerald green pulsating dot + text `"720p <fps>fps"` (reflecting actual negotiated hardware FPS, omitting redundant "Live" text to ensure clean display on compact screens).
  * **Active & Paired Viewer Count Pills:** Two orientation-adaptive pills in the Top HUD Bar (and also displayed on the Standby view):
    * **Active Viewers (Concurrent Streams, Eye icon `Icons.Default.Visibility`, tinted `StatusLive` when $> 0$):**
      * **Landscape Mode:** `"<active>/2 Active"` (e.g. `"0/2 Active"`, `"1/2 Active"`).
      * **Portrait Mode:** Compact `"<active>/2"` (e.g. `"0/2"`, `"1/2"`).
    * **Paired Viewers (Whitelist Slots, Group icon `Icons.Default.Group`):**
      * **Landscape Mode:** `"<paired>/8 Paired"` (e.g. `"3/8 Paired"`).
      * **Portrait Mode:** Compact `"<paired>/8"` (e.g. `"3/8"`).
  * **Flashlight Status:** Torch icon (lit primary color if active, gray if inactive).
  * **Night Mode Indicator:** Displays when CameraX `ExtensionMode.NIGHT` or low-light fallback is dynamically active.
  * **Intercom Live Banner:** Prominent primary color pill badge with `VolumeUp` icon and text `"Intercom Live (Viewer Speaking)"` displayed automatically with smooth fade-in/out whenever a connected viewer holds the PTT intercom button.
* **Center Overlay:** Current camera name text (e.g., `"4F"`) with interactive `"Rename Camera"` button to update device name dynamically.
* **Bottom Control Bar (SurfaceContainer semi-transparent overlay):**
  * `FilledTonalButton`: `"Black Screen"` $\to$ Manually triggers black screen mode.
  * `Button(colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error))`: `"Exit Camera"` $\to$ Confirms and terminates stream.

#### 5.3.2 Power-Saving OLED Black Screen View
* **Visual:** Full-screen pure black `#000000` `Box(Modifier.fillMaxSize().background(Color.Black))`.
* **Hardware State:**
  * Window brightness set to `0.01f`.
  * Status bars and navigation bars completely hidden via `WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`.
* **Touch Interaction (Locked, Not Merely Dimmed):**
  * Entering the black screen arms a touch guard: stray taps are consumed instead of waking the display or hitting whatever control sits under the finger. This is the difference between "the panel went dark" and "the phone is locked".
  * Unlocking requires a deliberate swipe of at least `max(30% of screen width, 120 px)` on either axis, performed at least **300 ms** after locking, so the gesture that locked the screen cannot immediately undo it.
  * A dim `Swipe to unlock` hint appears on lock or tap and fades out after **1.5 s** (restarting the 1.5 s timer on each tap).
  * The system back key is swallowed while locked.
* **Brightness:** `0.01f` while locked, `BRIGHTNESS_OVERRIDE_NONE` (system brightness) while unlocked or on exit.
* **Screen Awake & Power Conservation:**
  * `FLAG_KEEP_SCREEN_ON` is held while actively viewing the unlocked camera screen (`!isLocked`).
  * When the user locks the black screen (`isLocked == true`), `FLAG_KEEP_SCREEN_ON` is released, allowing Android's display subsystem and display controller to power off completely and the SoC to enter deep suspend while Partial WakeLock and MQTT keepalive sustain background signaling readiness. Upon user touch and deliberate swipe to unlock (`isLocked == false`), `FLAG_KEEP_SCREEN_ON` is immediately restored so the camera monitor preview remains continuously awake.
  > [!IMPORTANT]
  > **Display Power Architecture Gotcha (Fix 1)**:
  > Never hold `FLAG_KEEP_SCREEN_ON` while locked. On modern OLED panels, even with 100% black pixels (`#000000`) at `0.01` brightness, keeping `FLAG_KEEP_SCREEN_ON` sets `mHoldingDisplaySuspendBlocker = true` in Android's `PowerManagerService`. This forces the display subsystem, hardware display controller, and SurfaceFlinger to remain continuously energized, drawing ~180-240 mA and preventing the device SoC from entering deep sleep. The Touch Guard (swallowing stray taps and requiring a deliberate swipe to unlock) is enforced entirely by Compose `pointerInput` (`BlackScreenUnlockPolicy`) and does NOT depend on keeping the display awake.
  >
  > **Dynamic WifiLock Architecture Gotcha (Fix 2)**:
  > Never hold `WifiLock` continuously during 0-viewer standby. Holding `WIFI_MODE_FULL_LOW_LATENCY` or `HIGH_PERF` disables 802.11 DTIM power save polling, forcing the Wi-Fi physical radio to remain awake 100% of the time (~60-80 mA continuous drain, consuming 629 mAh overnight). `WifiLock` MUST be acquired dynamically ONLY when `activeViewersCount > 0` (active WebRTC RTP video/audio streaming), and released when `activeViewersCount == 0`. MQTT TLS signaling keepalive (30s) functions reliably over standard 802.11 DTIM sleep without packet loss.
* **Burn-in Protection:** No static persistent text is rendered.

#### 5.3.3 Inactivity / Standby View (After 15 s of 0 Viewers)
* **Background:** Dark `#121212` background (Camera hardware completely closed and released).
* **Center Card:**
  * Icon: `Icons.Default.PauseCircleOutline` (64dp, Warning Amber).
  * Title: `"Camera Paused"` (HeadlineSmall).
  * Description: `"No viewers connected for 15 seconds. Camera sensor stopped to preserve battery."` (BodyMedium).
  * Spacing: 24dp vertical gap.
* **Actions (Vertical column):**
  * `Button`: `"Start Camera Mode"` $\to$ Re-opens camera, restarts listener, resets the 15 s timer.
  * `OutlinedButton`: `"Exit Camera Mode"` $\to$ Terminates service, returns to Home.

---

### 5.4 Screen 4: Viewer Mode (PB - Receiver)

#### 5.4.1 Video Player Surface
* **Viewport:** Responsive `BoxWithConstraints` container hosting WebRTC `SurfaceViewRenderer` wrapped in `AndroidView`.
* **Dynamic Aspect-Ratio Fitting (No Cropping):**
  * Incoming frame dimensions and orientation are observed dynamically via WebRTC `RendererCommon.RendererEvents.onFrameResolutionChanged(width, height, rotation)`.
  * **Aspect Fit (Default):** The surface view layout dimensions are constrained to match the incoming video's exact aspect ratio inside the screen bounds. If orientation mismatches occur (PA in landscape and PB in portrait, or PA in portrait and PB in landscape), the video is letterboxed or pillarboxed with clean black borders so that 100% of the camera field of view is visible without cropping.
  * **Aspect Fill Toggle:** Tapping the Fit/Fill toggle button or double-tapping the video surface toggles between Aspect Fit (full uncropped frame) and Aspect Fill (zoomed to fill entire screen).
* **Rotation Handling:** WebRTC incoming frames are dynamically rotated in hardware via a proxy `VideoSink` (`(frame.rotation + userRotation) % 360`) delivering into `SurfaceViewRenderer` / `SurfaceEglRenderer`. The OpenGL texture matrix natively rotates each frame (0° → 90° → 180° → 270°) without 2D Compose transforms, automatically firing `onFrameResolutionChanged` to update the layout aspect ratio and guarantee that the rotated frame fits seamlessly within the screen viewport without clipping or distortion.
* **Touch to Toggle Controls:** Single tap on video toggles overlay HUD visibility (auto-hides after 5s of inactivity).
* **Double Tap Gesture:** Double tapping the video viewport toggles between Aspect Fit and Aspect Fill modes.

#### 5.4.2 Top Overlay HUD
* **Left:** `IconButton(Icons.Default.ArrowBack)` $\to$ `"Exit Viewer Mode"`.
* **Center:**
  * **Title:** Camera device name (e.g. `"Living Room Cam"`). Dynamically updates if PA is renamed.
  * **Subtitle badge:** Status indicator (`"720p <fps>fps"` when streaming live, `"Connecting to camera..."`, `"Disconnected"`, `"Connection Failed"`). Redundant "Live" prefix is omitted for compact readability on small screens.
  * **Inline Retry Action:** When status is neither streaming live nor `"Connecting"`, a compact `"Retry"` button (`FilledTonalButton`) is displayed adjacent to the status badge to allow immediate manual re-triggering.
  * **Battery Status Row:** Dual device battery indicators:
    * **Camera Battery:** `Icons.Default.Videocam` + text (e.g., `"Cam 85%⚡"`).
    * **Viewer Battery:** `Icons.Default.Smartphone` + text (e.g., `"Viewer 92%"`).
    * **Color-Coded Alert:** Warning color (`#FF6E6E`) when battery $\le 15\%$ and discharging; appends `⚡` when charging.
* **Right:**
  * **Night Mode 3-Way Toggle Button:** Compact capsule button cycling through `Auto` $\to$ `Night` $\to$ `Normal` $\to$ `Auto`.
    * **Auto (Default):** Uses ambient light sensor (`< 10 lux` activates Night mode, `> 25 lux` returns to Normal). Container: `SecondaryContainer`, Icon: `Icons.Default.BrightnessAuto`.
    * **Night:** Forces Night mode (CameraX `ExtensionMode.NIGHT` or Camera2 low-light fallback) regardless of ambient light. Container: `PrimaryContainer`, Icon: `Icons.Default.Nightlight`.
    * **Normal:** Forces standard camera capture mode (Night Extension and low-light fallback disabled). Container: `SurfaceContainerHighest`, Icon: `Icons.Default.WbSunny`.
    * **Protocol:** Tapping dispatches `SET_NIGHT_MODE` command via WebRTC DataChannel; camera rebinds session dynamically and replies with `NIGHT_MODE_REPORT` indicating mode and whether low-light enhancement is actively engaged.
  * **Torch Toggle Button:** Lightbulb/Flash icon. Yellow when PA flashlight is on, outline when off. Tapping sends `TORCH` command via DataChannel.

#### 5.4.3 Persistent Floating Battery Badge
* **Auto-Hide State Badge:** When controls auto-hide after 5 seconds, an unobtrusive floating semi-transparent pill (`Color.Black.copy(alpha = 0.55f)`) remains visible at top-right: `📷 <camPct>% • 📱 <viewerPct>%`.
* Allows uninterrupted monitoring of remote camera battery without obstructing the video stream.

#### 5.4.4 Bottom Overlay HUD
* **Row of Floating Action Controls:**
  1. **Rotate 90° Button (`FilledTonalIconButton`):**
     * Icon: `Icons.Default.Rotate90DegreesCw`.
     * Tapping increments rotation: 0° → 90° → 180° → 270° → 0°.
  2. **Aspect Ratio Toggle Button (`FilledTonalIconButton`):**
     * Icon: `Icons.Default.Fullscreen` (when in Fit mode) / `Icons.Default.FitScreen` (when in Fill mode).
     * Toggles between **Aspect Fit** (entire uncropped camera frame visible with letterboxing/pillarboxing) and **Aspect Fill** (zooms to fill entire screen).
  3. **Push-to-Talk (PTT) Intercom Button (Center, Prominent Pill):**
     * Design: Large capsule button (`Button` with `shape = CircleShape`).
     * Normal state: Mic icon + `"Hold to Talk"`. Container color: `SecondaryContainer`.
     * Pressed state: Active soundwave animation + `"Transmitting..."`. Container color: `Primary` (pulsing).
     * Gesture: Managed via `Modifier.pointerInput` with `detectTapGestures(onPress = { ... awaitRelease() ... })`.
     * Voice Transmission & Feedback Prevention:
       * When held: Unmutes viewer's local WebRTC audio track (`viewerAudioTrack.setEnabled(true)`), temporarily ducks remote PA speaker playback on PB to prevent local howling/feedback, sends `PTT_START` over DataChannel, and routes camera audio to loud speakerphone.
       * When released: Instantly mutes viewer's audio track (`viewerAudioTrack.setEnabled(false)`), sends `PTT_STOP` over DataChannel, and restores previous audio playback state.
  4. **Audio Playback Button (`FilledTonalIconToggleButton`):**
     * Icon: `VolumeUp` (active / playing) / `VolumeOff` (inactive / muted). Toggles incoming PA audio playback.
     * Default State: **OFF (Muted)** upon initial launch to prevent acoustic feedback / howling when devices are co-located in the same room.
     * Persistence: The audio playback state is persistently saved in secure preferences (`viewer_audio_playback_enabled`) and restored automatically across app sessions. WebRTC incoming audio track enabled state is synchronized immediately on connection.

#### 5.4.5 Connection & Error State Overlays
* **Center 4-Step Live Connection Progress Card (`ViewerConnectionProgressCard`):**
  * Rendered in the center of the Viewer screen while connecting (`Connecting`, `WaitingResponse`, `StartingStream`), replacing generic spinners or artificial percentage jumps with real-time, human-readable protocol telemetry:
    * **Header:** `"Connecting to <Camera Name>"` + optional rolling-average historical duration subtitle (`"Usually connects in ~1.2s"`, computed from the last 3 successful connections per camera stored via `SecurityRepository.recordConnectDurationMs()`).
    * **4-Step Real-Time Checklist (`ViewerConnectionStep`):**
      1. **Step 1 (`CONNECTING_NETWORK`):** `"Connecting to network..."` $\to$ `[✓] Connected to network (<duration>s)` upon `SignalingClient.startListening()` completion.
      2. **Step 2 (`REACHING_CAMERA`):** `"Reaching camera..."` (or `"Waking up camera..."` when PA sends an immediate `CAMERA_WAKING` fast ACK while resuming from `PAUSED_INACTIVITY` standby) $\to$ `[✓] Camera responded (<duration>s)` upon receiving `SignalingMessage.Answer`.
         * **Bounded 15-Second Countdown & Retry Bar:** Capped at `5` attempts (`3s` interval = `15s` timeout). After `2s` elapsed (or on attempt $\ge 2$), reveals `"Attempt <n>/5 · <remaining>s left"` with a depleting `LinearProgressIndicator`. If elapsed time reaches `5s` without a `CAMERA_WAKING` ACK, displays helper hint: `"Taking longer than usual — check if the camera phone is online."`
      3. **Step 3 (`ESTABLISHING_LINK`):** `"Establishing secure link..."` $\to$ `[✓] Secure link established (<duration>s)` upon `PeerConnectionState.CONNECTED`.
      4. **Step 4 (`STARTING_VIDEO`):** `"Starting live video..."` $\to$ `[✓] Live video ready` and transitions to `Live` immediately upon `SurfaceViewRenderer.onFirstFrameRendered()` (with a `1500ms` safety fallback after `PeerConnectionState.CONNECTED`).
* **Camera Timeout State (`ViewerConnectionState.CameraTimeout`):**
  * If the 15-second countdown expires without receiving an Answer from PA, transitions to `CameraTimeout(15)`:
    * Displays center card with `Icons.Default.TimerOff`, title `"Camera did not respond (15s)"`, description `"Check that the camera phone is powered on, connected to the internet, and in Camera Mode."`, and a `"Reconnect Now"` button (plus automatic background retry after 10s).
* **Automatic Disconnect Recovery:**
  * When `PeerConnectionState.DISCONNECTED` occurs, an automatic reconnection attempt is scheduled after 3 seconds (if user hasn't explicitly navigated back).
  * When MQTT signaling client restores broker connection (`isConnectedFlow` becomes `true`) while in `Disconnected`, `Connection Failed`, or `CameraTimeout` state, viewer instantly triggers an automated camera reconnection handshake.
* **Center Disconnection / Connection Failed Card:**
  * Elevated centered card surface (`SurfaceContainerHigh` at 92% opacity) rendered when connection is dropped or failed:
    * `Icons.Default.CloudOff` icon in sunset red.
    * Status title (`"Disconnected"` / `"Connection Failed"`).
    * Subtitle: `"Camera connection lost. Auto-reconnecting or tap to retry now."`.
    * Action: Prominent `"Reconnect Now"` button with refresh icon.
* **Symmetric NAT Traversal Error Banner:**
  * Dialog:
    * Title: `"Connection Failed"`.
    * Message: `"Direct P2P traversal failed due to Carrier Symmetric NAT. Please connect devices to Wi-Fi or the same local network."`.
    * Actions: `[Retry]` (re-attempts handshake) and `[Exit]` (terminates viewer).

---

### 5.5 Screen 5: Manage Paired Devices Screen
* **Top Bar:** Title `"Paired Devices"`, Back button.
* **Device List:**
  * Displays paired cards (up to 8 cameras and up to 8 viewers, styled with `ElevatedCard` using `surfaceContainerHigh` `#2A2A2A`):
    * Device alias and ID snippet (e.g., `Living Room Cam • Paired Oct 14 • ID: 7fc9ef3e...`).
    * Trailing `IconButton(Icons.Default.Delete)` with red tint.
* **Delete Confirmation Dialog:**
  * Dialog: `"Revoke Device Access?"`
  * Text: `"Are you sure you want to revoke '<name>'? It will immediately lose connection access."`
  * Confirm button: `"Revoke"` (destructive red).
* **Pair New Device Floating Action Button (FAB):**
  * Visible when paired count is under limit ($< 8$ cameras or $< 8$ viewers).
  * If both pairing modes available, displays a selection dialog:
    * `"Pair Camera (as Viewer)"` $\to$ Launches QR Scanner (PB flow, up to 8 cameras).
    * `"Pair Viewer (as Camera)"` $\to$ Launches QR Code Display (PA flow, up to 8 viewers).
  * If only one mode is under limit, directly launches that pairing flow.

---

### 5.6 Screen 6: In-App Diagnostics & Log Viewer Screen
* **Top Bar:**
  * Title: `"System Logs"` (HeadlineSmall).
  * Navigation icon: Back arrow.
  * Action 1: `IconButton(Icons.Default.Share)` $\to$ Triggers Android Share Sheet exporting `cammonitor-logs.zip` (active and rolling backup files) via `FileProvider` (`application/zip`).
  * Action 2: `IconButton(Icons.Default.BugReport)` $\to$ Opens a `DropdownMenu` log verbosity selector allowing users to choose between `Verbose (DEBUG)` (full diagnostic details) and `Standard (INFO)` (filters out debug logs to reduce thermal load and disk usage).
  * Action 3: `IconButton(Icons.Default.DeleteSweep)` $\to$ Clears current in-memory buffer and on-disk log files.
* **Filter Row:**
  * Filter chips: `[ALL]`, `[INFO]`, `[WARN]`, `[ERROR]`, `[WebRTC]`, `[MQTT]`.
* **Log List:**
  * LazyColumn rendering monospaced log rows (`FontFamily.Monospace`, 11sp).
  * Color coding:
    * `ERROR`: Sunset Red (`#FF5252`).
    * `WARN`: Amber (`#FFD600`).
    * `INFO`: White / Light Gray (`#E0E0E0`).
    * `DEBUG`: Dim Gray (`#757575`).
* **Auto-Scroll Behavior:** Floating "Scroll to Bottom" button appears when the user scrolls up.

---

### 5.7 Screen 7: About Screen
* **Top Bar:**
  * Title: `"About"` (HeadlineSmall).
  * Navigation icon: Back arrow (`IconButton(Icons.AutoMirrored.Filled.ArrowBack)`).
* **Header Branding:**
  * App Icon: Layered vector squircle (96dp, dark background `#121212` with cyan/emerald foreground).
  * App Title: `"CamMonitor"` (HeadlineMedium, bold).
  * Version String: `"Version 2.0.3"` (`BuildConfig.VERSION_NAME`, BodyLarge, muted outline color).
  * **Check for Updates Action (`FilledTonalButton`):**
    * Allows users to manually query GitHub Releases on demand.
    * Icon: `Icons.Default.Refresh` or a 16dp `CircularProgressIndicator` while checking.
    * Inline Feedback: Text status indicating `"Checking for updates..."`, `"You're on the latest version"`, or network error.
    * Update Found: Dynamically reveals `UpdateBannerCard` with update details and browser navigation button.
* **Browser Web Viewer Card (`ElevatedCard`, `surfaceContainerHigh` `#2A2A2A`):**
  * Displays the hosted Web Viewer URL (`PairingPayload.DEFAULT_WEB_VIEWER_BASE_URL`, `https://samlu.github.io/CamMonitor/viewer/`) inside a selectable monospace pill so paired users can easily retrieve or bookmark it.
  * Actions: **`Copy URL`** (copies to `ClipboardManager` with 2.5s confirmation), **`Open`** (`Intent.ACTION_VIEW`), and **`Share`** (`Intent.ACTION_SEND`).
* **Application Summary Card (`ElevatedCard`, `surfaceContainerHigh` `#2A2A2A`):**
  * Short Description: Multi-line overview emphasizing zero-account, P2P encryption, OLED power management, and 2-way talkback.
  * Open Source Notice: License declaration (Apache License 2.0).
  * External GitHub Link Button:
    * Label: `"View on GitHub"` (`Button` with `Icons.Default.OpenInNew`).
    * Triggers external `Intent.ACTION_VIEW` targeting `https://github.com/samlu/CamMonitor`.
  * Plaintext Repository URL display (`BodySmall`, muted outline color).
* **Contributors Card (`ElevatedCard`, `surfaceContainerHigh` `#2A2A2A`):**
  * Bundled static list of repository contributors with localized contribution domains:
    * `samlu` (`@samlu`): Creator & Core Maintainer (`about_contributor_samlu_role`).
    * `OWWhale` (`@OWWhale`): Logging Pipeline, Camera Engine & i18n (`about_contributor_owwhale_role`).
    * `Ikko Eltociear Ashimine` (`@eltociear`): Japanese Localization (`about_contributor_eltociear_role`).
  * Each contributor row displays an initial avatar, GitHub handle, localized contribution description, and external link icon directing to their GitHub profile.
  * External Link Button: `"View All Contributors on GitHub"` targeting `https://github.com/samlu/CamMonitor/graphs/contributors`.

---

### 5.8 Screen 8: Settings Screen (`SettingsScreen.kt`)
* **Top Bar:**
  * Title: `"Settings"` (`settings_title`).
  * Navigation icon: Back arrow (`IconButton(Icons.AutoMirrored.Filled.ArrowBack)`).
* **Modern Material 3 Grouped-Card Layout** (dark OLED theme with `surfaceContainerHigh` cards, `20dp` outer / `4dp` inner corner radii, and `2dp` inter-item spacing):
  * **Section — General (`settings_section_general`):**
    * **App Language (`language_picker_title`):** Displays the currently selected language label as subtitle (`languageLabelResId()`). Tapping opens the **Language Picker Dialog** (`"System Default"`, `"简体中文"`, `"繁體中文（台灣）"`, `"English"`, `"日本語"`, plus `"System Language Settings"` on Android 13+). Switching language preserves the `HOME → SETTINGS` back stack across Activity recreation via `rememberSaveable` (`MainActivity.saveSafeBackStack` / `restoreSafeBackStack`).
    * **System Logs (`system_logs`):** Displays `settings_logs_desc` subtitle with trailing chevron; tapping navigates to `AppScreen.LOGS`.
  * **Section — Hardware (`settings_section_hardware`):**
    * **OM7 Gimbal (`gimbal_settings_title`):** Shows dynamic subtitle (`Off`, `Not paired`, `<deviceName> · Connected`, `<deviceName> · Connecting…`, or `<deviceName> offline` when paired & offline) and opens `AppScreen.GIMBAL_SETTINGS` (`GimbalSettingsScreen.kt`) to enable, scan & pair (OM7/Osmo BLE devices only, with leading radio buttons per row), invert Pan/Tilt (both default **ON** for rear-camera mounting), toggle **Keep Bluetooth connected** (default **OFF**; when OFF, BLE disconnects whenever camera preview turns off during `PAUSED_INACTIVITY` standby and reconnects when preview resumes, without bouncing on rotation), manage saved **Home** pose, and test via the inline Pan/Tilt thumbstick (live `Pan X.X° · Tilt Y.Y°` readout directly above the pad; `150 ms` keepalive; hold center `600 ms` to Re-center). Steering speed (`S / M / F` — `15 / 40 / 80 °/s`, default `Medium 40 °/s`) is configured solely on the Viewer joystick panel to avoid split-brain Settings confusion.
  * **Section — About (`settings_section_about`):**
    * **About (`about_title`):** Displays `Version <VERSION_NAME>` subtitle with trailing chevron; tapping navigates to `AppScreen.ABOUT`.
* **Architecture:** Implements `SettingsRoute` (stateful) + `SettingsScreen` (stateless, `@Preview`-enabled).

### 5.9 DJI Osmo Mobile 7 (OM7) Remote Gimbal Control (`Om7Ctl`)
* **Library & Manifest:** Integrates `io.github.samlu:om7lib:1.0.1` (with `testFixtures` `FakeGimbal`). Overrides `android.hardware.bluetooth_le` to `android:required="false"` (`tools:replace="android:required"`) so Viewer-only / non-BLE devices remain installable.
* **Lifecycle:** Owned by `Om7GimbalManager` on `CamMonitorApp` and bound to `CameraMonitorService`. Stays connected across OLED Black Screen (while actively streaming to a viewer) and device rotation (`configChanges` + `isChangingConfigurations` guard). During 15 s `PAUSED_INACTIVITY` standby when camera preview turns off, BLE disconnects by default (`keepBtConnected = false`) and auto-reconnects when preview resumes; enabling **Keep Bluetooth connected** keeps idle BLE connected throughout standby. Disconnects cleanly on service stop.
* **Supported Actions (No Roll / No `04/3A` Orientation):** Pan, Tilt, `600 ms` center-hold Re-center (no standalone Re-center icon button), **Set Home / Go Home** (mount-safe: substitutes current `mountState` / level roll so `moveToPose` never fires `04/3A`), and Viewer-selectable `S / M / F` speed chips (`15 / 40 / 80 °/s`).
* **Safety & Multi-Viewer Control:** Single-controller lease, `450 ms` Camera deadman timer (+ `150 ms` Viewer hold keepalive + `om7lib` `0.2 s` BLE watchdog), `30 Hz` burst guard, physical handle stick priority (`handleActive`), and additive Protocol v2 DataChannel commands (`GIMBAL_MOVE`, `GIMBAL_STOP`, `GIMBAL_RECENTER`, `GIMBAL_SET_HOME`, `GIMBAL_GO_HOME`, `GIMBAL_CANCEL`, `GIMBAL_STATUS`).
* **Viewer Parity:** Both Android Viewer (`ViewerModeScreen.kt` + `GimbalThumbstick.kt`) and Web Viewer (`docs/viewer/`, Pointer Events + `Arrow`/`C`/`H` keyboard shortcuts) hide the Gimbal button when `available == false` and render it dimmed when `state != "CONNECTED"`. Both display live Pan/Tilt readout on the joystick overlay and switch to a compact side-by-side layout in landscape (Android `316dp` wide / `128dp` stick; Web Viewer `@media (orientation: landscape) and (max-height: 520px)`). Full spec: [`code_review/OM7Ctrl_20270101.md`](code_review/OM7Ctrl_20270101.md).

---

## 6. Architecture & Zero-Config Networking

```mermaid
flowchart LR
    PA["Device PA (Camera Mode)"] <-->|E2EE & Signed MQTT| MQTT["Public MQTT Broker (HiveMQ / EMQX TLS)"]
    PB["Device PB (Viewer Mode)"] <-->|E2EE & Signed MQTT| MQTT
    PA <-->|Public STUN| STUN["Google Public STUN (Port Discovery)"]
    PB <-->|Public STUN| STUN
    PA ===|Direct WebRTC P2P (DTLS-SRTP Media + DataChannel)| PB
```

### 6.1 Media Engine & Transport
* **Video Pipeline:** CameraX (`CameraXVideoCapturer`) $\to$ `Preview` Use Case $\to$ WebRTC `SurfaceTextureHelper` $\to$ Hardware H.264 / VP8 encoder.
  * Default resolution: 1280x720 (720p).
  * **Sensor-space resolution selection:** CameraX `Size` values are always landscape (sensor coordinates), independent of how the device is held. The request is normalised to `max(w,h) x min(w,h)` and screen orientation is applied through `targetRotation`; swapping for portrait produces `Size(720,1280)`, which matches no 16:9 candidate and silently degrades to a much lower resolution. `FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER` avoids selecting the sensor maximum (e.g. 3264x1840) for a stream capped at 720p.
  * Target frame rate: 20 FPS.
  * Target bitrate: ~1.5 Mbps, dynamic down to 500 Kbps on packet loss.
  * **Dynamic Night Mode Extension (`ExtensionMode.NIGHT`):**
    * Integrates Jetpack CameraX `ExtensionsManager` to detect vendor hardware night-sight capabilities (`extensionsManager.isExtensionAvailable(cameraSelector, ExtensionMode.NIGHT)`).
    * Supports dynamic session rebinding between Standard `CameraSelector` and Night `CameraSelector` on the fly without tearing down or renegotiating the WebRTC peer connection.
  * **Camera2 Low-Light Fallback (When Extension Unavailable):**
    * When hardware Night extension is not available (`isNightExtensionSupported == false`), CameraX binds the standard `CameraSelector` and applies Camera2 low-light ISP optimizations via `Camera2Interop`:
      1. **Night Scene Mode:** Activates `CaptureRequest.CONTROL_MODE_USE_SCENE_MODE` + `CaptureRequest.CONTROL_SCENE_MODE_NIGHT` if supported in `CONTROL_AVAILABLE_SCENE_MODES`.
      2. **Auto-Exposure Priority:** Sets `CONTROL_AE_MODE_ON` with `CONTROL_AE_LOCK = false`.
      3. **Lowest Supported AE Target FPS Range:** Inspects `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` with upper bound $\le 20$ and applies the lowest available floor (e.g., `[7, 20]`), allowing the sensor's physical integration shutter time to extend up to 142ms.
      4. **Optical Image Stabilization (OIS):** Engages `LENS_OPTICAL_STABILIZATION_MODE_ON` if supported to prevent motion blur from longer exposures.
      5. **3D Noise Reduction:** Engages `NOISE_REDUCTION_MODE_FAST` or `NOISE_REDUCTION_MODE_HIGH_QUALITY` to suppress high ISO chroma and luma grain before encoding.
    * **Active State Reporting:** Reports `isNightActive = true` when either hardware `ExtensionMode.NIGHT` or the Camera2 low-light fallback is actively engaged, notifying `_isNightModeActiveFlow`, broadcasting `NIGHT_MODE_REPORT` via DataChannel, and illuminating active night indicators on both camera and viewer UIs.
  * **Ambient Light Sensor & Hysteresis Switching:**
    * When in `AUTO` mode, device continuously monitors ambient illuminance using `Sensor.TYPE_LIGHT` (`SensorManager`).
    * Implements strict debounced hysteresis thresholds:
      * **Lux $< 10$ lux:** Activates Night mode (`ExtensionMode.NIGHT`).
      * **Lux $> 25$ lux:** Exits Night mode (restores standard camera selector).
      * **Debounce Window:** 1,500 ms to eliminate jitter or rapid cycling under fluctuating lighting.
  * **Orientation & Rotation Normalization:**
    * Maps physical device rotation dynamically:
      * `Surface.ROTATION_0` (Portrait): Texture rotation -90°, Frame rotation 90°.
      * `Surface.ROTATION_90` (Landscape): Texture rotation 0°, Frame rotation 0°.
      * `Surface.ROTATION_270` (Reverse Landscape): Texture rotation 180°, Frame rotation 180°.
    * Guarantees incoming frames are displayed 100% upright in both landscape and portrait device orientations.
* **Audio Pipeline:** 16 kHz mono Opus codec. Hardware Acoustic Echo Cancellation (AEC) and Noise Suppression (NS) enabled.
  * **Bidirectional Audio Intercom:** Viewer device (PB) captures microphone audio and streams it to Camera device (PA) via a dedicated WebRTC `SEND_RECV` audio transceiver.
  * **Audio Routing & Intercom Loudspeaker:** On Android, WebRTC audio streams via `STREAM_VOICE_CALL`. Devices route intercom audio to `AudioDeviceInfo.TYPE_BUILTIN_SPEAKER` (API 31+ `setCommunicationDevice` or legacy `isSpeakerphoneOn`) under `AudioManager.MODE_IN_COMMUNICATION` with volume boosted to $\ge 85\%$ to ensure loud and clear intercom audio from the camera unit.
  * **Push-to-Talk (PTT) Protocol:** PB holds microphone audio track in muted state (`enabled = false`) until the PTT button is held. When held, PB enables the track, transmits audio, and signals `PTT_START` via DataChannel. Releasing PTT immediately mutes the track and signals `PTT_STOP`. PB automatically ducks local speaker playback while transmitting to prevent acoustic feedback.
  * **Camera Intercom UI Notification:** Camera device (PA) displays a live visual banner (`"Intercom Live (Viewer Speaking)"`) when receiving active viewer intercom audio.
* **Data Channel:** WebRTC `RTCDataChannel` (label: `"control"`, ordered, reliable). Created by PB on the Offer SDP so SCTP negotiation succeeds without renegotiation. Exchanges bidirectional low-latency commands (`TORCH`, `PTT_START`, `PTT_STOP`, `RENAME`, `BATTERY`, `QUERY_BATTERY`, `SET_NIGHT_MODE`, `NIGHT_MODE_REPORT`). PA broadcasts battery and night mode status immediately upon DataChannel `OPEN` and on changes; PB queries status on connection.

### 6.2 NAT Traversal Scope & Limitations
* **STUN Server:** `stun:stun.l.google.com:19302`
* **Supported Scenarios:**
  * LAN / Same Wi-Fi network (Direct P2P via local host candidate).
  * One phone on public IP / port-forwarded, other phone behind any NAT (including Symmetric NAT).
  * Both phones behind Cone / Port-Restricted NAT.
* **Out-of-Scope Scenario:** Both phones behind Carrier-Grade Symmetric NAT simultaneously across WAN.

### 6.3 Signaling Resiliency, Dual-Broker Failover & TLS SNI Preservation
* **IPv4-First DNS Resolution with Preserved TLS SNI:**
  * Dual-stack cellular (LTE / 5G) interfaces prioritize IPv6, yet some public brokers reject port 8883 on IPv6 endpoints.
  * `MqttSignalingClient` orders resolved `Inet4Address` candidates ahead of `Inet6Address` while constructing each `InetSocketAddress` via `InetAddress.getByAddress(canonicalHost, addr.address)` (`buildSniSocketAddress`) + `HttpsURLConnection.getDefaultHostnameVerifier()`, preserving the exact TLS SNI hostname and X.509 SAN verification against both `broker.hivemq.com` and `broker.emqx.io`.
* **Automatic Dual-Broker Failover (`broker.hivemq.com` ↔ `broker.emqx.io`):**
  * `resolveBrokerOrder(preferredHost)` prioritizes the allowlisted preferred broker (e.g. `PairedDevice.broker` or `PairingPayload.broker`) and automatically fails over to the secondary broker on connect timeout/error. On `CameraTimeout`, viewers alternate to the secondary broker (`alternateBrokerHost`) and persist the working broker host once `Answer` arrives.
* **Generation-Guarded Lifecycle, Daily Topic Rollover & Publish Recovery:**
  * Disconnect callbacks are guarded by `clientGeneration` and `hasEverConnected`; reconnect backoff is `2s → 4s → 8s → 15s`.
  * Subscriptions use per-pair daily-rotating opaque topics (`dayBucket - 1..+1`) refreshed automatically by a 15-minute rollover watcher and on pair/unpair events (`refreshSubscriptions()`).
  * Outbound QoS-1 publishes enforce a `5s` timeout (`PUBLISH_TIMEOUT_MS`) with single-shot force-reconnect + retry on zombie sockets.

### 6.4 WebRTC ICE Candidate Buffering, Deduplication & Sink Lifecycle
* **Pre-SDP ICE Candidate Buffering:**
  * Remote ICE candidates arriving from MQTT signaling before the remote SDP description is applied are safely staged in a thread-safe synchronized queue (`pendingRemoteIceCandidates`).
  * Once `setRemoteDescription` completes successfully, pending candidates are sequentially drained and added to the `PeerConnection`.
* **Candidate Deduplication:**
  * ICE candidates are tracked via a composite fingerprint (`sdpMid:sdpMLineIndex:sdp`) in `addedRemoteIceCandidates`, preventing duplicate evaluations or candidate churn.
* **Video Sink Lifecycle & Recomposition Resilience:**
  * `SurfaceViewRenderer` attachment is maintained across Compose recompositions via `AndroidView.update`.
  * Detaches from `remoteVideoTrack` explicitly on view disposal and `closeAll()` to prevent black frames or dead sinks upon reconnection.

---

## 7. Android Platform & OS Compatibility (minSdk 28, targetSdk 37)

### 7.1 SDK Constraints & Platform Requirements
* **`minSdk = 28` (Android 9 Pie):**
  * Wide compatibility spanning legacy Android 9 (API 28) through modern devices.
  * Hardware KeyStore ECDH key agreement (`KeyProperties.PURPOSE_AGREE_KEY`) is utilized on API 31+; devices on API 28-30 seamlessly fall back to encrypted software EC keys (`secp256r1`) stored in encrypted preferences (`cammonitor_secure_prefs`).
  * Foreground Service launch handles API 28 foreground service startup and adapts `foregroundServiceType="camera"` dynamically for API 29+.
* **`compileSdk = 37` & `targetSdk = 37` (Android 17):**
  * **Mandatory Foreground Service Types (API 34+):** Service declared with `android:foregroundServiceType="camera|microphone"` (requires `CAMERA`, `RECORD_AUDIO`, `FOREGROUND_SERVICE_CAMERA`, and `FOREGROUND_SERVICE_MICROPHONE` permissions).
  * **Runtime Notification Permission (API 33+):** `POST_NOTIFICATIONS` requested prior to launching PA Camera Service.
  * **Runtime Local Network Protection (API 37+ / Android 17):** `ACCESS_LOCAL_NETWORK` (shown to users under the **Nearby devices** / **鄰近裝置** permission group) is declared in `AndroidManifest.xml` and requested at runtime on both PA (Camera) and PB (Viewer) devices. Without this permission on API 37+, Android's kernel BPF firewall drops all private-subnet LAN (`192.168.x.x`, `10.x.x.x`, `172.16.x.x`) WebRTC ICE packets, breaking same-Wi-Fi P2P connections. If permanently denied on a WAN-only Viewer, `ViewerModeScreen` allows WAN entry and surfaces a targeted Nearby devices Settings dialog if ICE fails.
  * **16 KB Memory Page Size Support (API 35+):** Native `.so` libraries must be built with `-Wl,-z,max-page-size=16384` to prevent crashes on modern 16KB page size devices.
  * **Edge-to-Edge & Cutout Inset Handling (API 35+):** Enforced full edge-to-edge layout via `enableEdgeToEdge()` in Jetpack Compose activities. Fullscreen video viewports draw edge-to-edge behind system bars, while interactive HUD overlays and `Scaffold` screens strictly consume `WindowInsets.safeDrawing` / `.safeDrawingPadding()` to eliminate overlap with status bars, navigation bars, and camera display cutouts.

### 7.2 Required Android Permissions & Manifest Configuration

| Permission | Device PA | Device PB | Minimum API | Purpose |
|---|:---:|:---:|:---:|---|
| `android.permission.CAMERA` | Yes | Yes (Pairing) | 28 | Video capture & QR code scanner |
| `android.permission.RECORD_AUDIO` | Yes | Yes (PTT) | 28 | Audio streaming & Push-to-Talk intercom |
| `android.permission.INTERNET` | Yes | Yes | 28 | WebRTC & MQTT signaling |
| `android.permission.ACCESS_NETWORK_STATE` | Yes | Yes | 28 | Network type detection & ICE restart |
| `android.permission.ACCESS_LOCAL_NETWORK` | Yes | Yes | 37 | Android 17 Local Network Protection runtime permission (under **Nearby devices**) required for same-LAN WebRTC P2P ICE connectivity |
| `android.permission.CHANGE_NETWORK_STATE` | Yes | No | 28 | Wi-Fi socket routing optimization |
| `android.permission.POST_NOTIFICATIONS` | Yes | No | 33 | Sticky Foreground Service notification |
| `android.permission.FOREGROUND_SERVICE` | Yes | No | 28 | Background service persistence |
| `android.permission.FOREGROUND_SERVICE_CAMERA` | Yes | No | 34 | Background camera capture permission |
| `android.permission.WAKE_LOCK` | Yes | No | 28 | Partial WakeLock & dynamic Low-Latency/High-Perf WifiLock (acquired only during active streaming) to sustain CPU and Wi-Fi throughput without draining battery during standby |
| `android.permission.MODIFY_AUDIO_SETTINGS` | Yes | Yes | 28 | Speakerphone & Hardware AEC routing |

### 7.3 FileProvider Configuration (Log Export)
* Manifest includes `androidx.core.content.FileProvider` to safely share `cammonitor.log` via Android's share sheet without requiring legacy external storage permissions:
  * Authority: `${applicationId}.fileprovider`
  * Path definition: `<files-path name="logs" path="logs/" />` and `<external-files-path name="ext_logs" path="logs/" />`.

### 7.4 Per-App Language Preferences & Internationalization (i18n)
* **Supported Languages:**
  * **English (`en`):** Default resources in `res/values/strings.xml`.
  * **Simplified Chinese (`zh-CN` / `zh-Hans`):** Script-qualified resources in `res/values-b+zh+Hans/strings.xml`.
  * **Traditional Chinese (`zh-TW` / `zh-Hant`):** Script-qualified resources in `res/values-b+zh+Hant/strings.xml`.
  * **Japanese (`ja`):** `res/values-ja/strings.xml`.
  * The default resource set must stay English. Chinese in `values/` makes every unmatched locale fall back to Chinese, which is worse than an untranslated string.
* **Resource Qualifier Architecture:**
  * Uses BCP-47 script qualifiers (`values-b+zh+Hans/`, `values-b+zh+Hant/`) instead of regional ones (`values-zh-rTW/`). On Android 9+ (`minSdk = 28`), BCP-47 matching resolves the correct script for `zh-CN`, `zh-SG`, `zh-Hans`, `zh-TW`, `zh-HK` and `zh-MO` without duplicating XML files.
* **Chinese Tag Normalisation (`LocaleHelper.normalizeChineseTag`):**
  * Every Chinese tag maps to exactly one script variant: a `hant` subtag, or a `-TW` / `-HK` / `-MO` region, resolves to Traditional; everything else (`zh`, `zh-CN`, `zh-SG`, `zh-Hans`) resolves to Simplified.
  * Collapsing all `zh*` tags to `zh-TW` — the previous behaviour — makes Simplified unreachable on mainland devices even when the resources are present.
* **Language Configuration Surfaces:**
  1. **System "App languages" Setting (Android 13+ / API 33+):** Configured via `android:localeConfig="@xml/locales_config"`. `<locale-config>` must list all four tags (`en`, `zh-CN`, `zh-TW`, `ja`); a missing entry hides the language from the system picker even though the strings exist.
  2. **In-App Language Picker:** Inside **Settings → App Language** (`SettingsScreen.kt`), offering `"System Default"`, `"简体中文"`, `"繁體中文（台灣）"`, `"English"` and `"日本語"`.
* **Dynamic Application & Service Locale Propagation (`LocaleHelper`):**
  * Android's standard `AppCompatDelegate.setApplicationLocales()` and `LocaleManager.setApplicationLocales()` recreate UI activities, but do not automatically refresh the process-level `Application` singleton or background Services.
  * To guarantee that string resource lookups through `CamMonitorApp.instance.getString(...)` and `CameraMonitorService` foreground notifications resolve immediately to the selected language:
    * `LocaleHelper.applyLocaleToResources()` dynamically updates `Configuration.setLocales()` on `CamMonitorApp.instance` and its resources upon language selection.
    * `CamMonitorApp.attachBaseContext()` and `CameraMonitorService.attachBaseContext()` wrap the base context via `LocaleHelper.wrapContext()`.
    * `onConfigurationChanged()` in both `CamMonitorApp` and `CameraMonitorService` re-applies the user's chosen locale to prevent OS configuration overwrites.

---

## 8. Testability Architecture & Test Suites

### 8.1 Design for Testability (Inversion of Control)
To achieve fast, reliable, and deterministic test execution without reliance on physical Android hardware:
1. **Clock & Time Abstraction (`TimeProvider`):**
   * Interface `TimeProvider` providing `currentTimeMillis()` and `delay()`.
   * Replaced by `TestCoroutineScheduler` in unit tests, allowing 60-second timeouts, 5-minute OTP expirations, and 120-second replay windows to advance virtually in **< 5 milliseconds**.
2. **Hardware & Network Decoupling via Interfaces:**
   * `SignalingClient`: Abstracts MQTT broker communication (faked with in-memory Channel in tests).
   * `PeerConnectionClient`: Abstracts WebRTC factory, SDP exchange, and DataChannel events.
   * `CameraCaptureManager`: Abstracts Camera2/CameraX hardware preview and torch control.
   * `SecurityRepository`: Abstracts KeyStore, encryption, and whitelist storage.
3. **StateFlow & Turbine Testing:**
   * ViewModels expose purely immutable `StateFlow<UiState>`, verified deterministically with Cash App **Turbine** to test every emission without race conditions.

### 8.2 Test Suites Matrix

```mermaid
flowchart TD
    TS["Test Strategy"] --> UT["Unit Tests (JVM / Coroutines)"]
    TS --> IT["Integration Tests (Robolectric / Fake Network)"]
    TS --> CT["Compose UI Tests (createComposeRule)"]
```

#### 8.2.1 Security & Cryptography Unit Tests (`test/security/`)
* `testQrPayloadSerializationAndDeserialization()`: Verifies schema versioning, base64 key decoding, and JSON format.
* `testEcdsaSignatureValidation_ValidSignature_Passes()`: Verifies message envelope authentication passes with valid sender key.
* `testEcdsaSignatureValidation_TamperedCiphertext_Fails()`: Verifies that changing 1 bit in ciphertext fails signature verification and discards envelope.
* `testAntiReplay_TimestampOlderThan120Seconds_Discards()`: Verifies expired envelopes are silently dropped.
* `testAntiReplay_DuplicateNonce_Discards()`: Verifies duplicate nonce within window is rejected.
* `OfferReplayGuardTest`: Verifies the persisted per-sender Offer high-water mark rejects a replayed Offer after a simulated process restart.
* `SecureStorageRecoveryTest`: Verifies retry-without-wipe, wipe-and-recreate, fail-closed (no plaintext fallback), and legacy plaintext migration rules.
* `DeviceRevocationTest`: Verifies every unpair path removes the record and closes the live WebRTC peer.
* `testWhitelistEnforcement_UnknownSender_Discards()`: Verifies unauthenticated sender is dropped without decoding SDP.
* `testOtpExpiration_After5Minutes_InvalidatesHandshake()`: Verifies OTP cannot be reused after expiry.

#### 8.2.2 State Machine & Signaling Unit Tests (`test/signaling/`)
* `testCameraMode_PairingCountZero_TransitionsToQrDisplay()`: Verifies initial launch starts in QR pairing state.
* `testCameraMode_PairingCountGreaterThanZero_TransitionsToCameraActive()`: Verifies paired device opens camera immediately.
* `testCameraMode_ViewerConnects_StreamsAndResetsInactivityTimer()`: Verifies connection resets 15s timer.
* `testCameraMode_ZeroViewersFor15Seconds_TransitionsToPausedState()`: Advances virtual time by 15s $\to$ asserts camera sensor is closed.
* `testCameraMode_MaxViewersReached_RejectsThirdConnection()`: Connects 2 viewers $\to$ verifies 3rd connection receives `REJECT_MAX_CAPACITY`.
* `testCameraMode_Rename_BroadcastsDataChannelCommand()`: Renames camera $\to$ verifies JSON `{"cmd":"RENAME"}` sent to all active viewers.

#### 8.2.3 DataChannel, Connection Progress, & Control Unit Tests (`test/viewer/`, `test/camera/`, & `test/model/`)
* `testDataChannelCommandParser_ValidTorchCommand_ParsesCorrectly()`: Verifies `TORCH` true/false parsing.
* `testDataChannelCommandParser_ValidPttCommands_TogglesAudioTrack()`: Verifies `PTT_START` and `PTT_STOP` parse to correct audio states.
* `testBatteryCommandSerialization()`: Verifies `BATTERY` JSON serialization/deserialization (percentage and charging boolean) and `QUERY_BATTERY`.
* `testSetNightModeAndReportSerialization()`: Verifies `SET_NIGHT_MODE` (mode string) and `NIGHT_MODE_REPORT` (mode string and active boolean) JSON serialization and deserialization.
* `testCameraWakingSignalingSerialization()`: Verifies `CAMERA_WAKING` fast ACK signaling message JSON serialization and deserialization.
* `testFourStepPipelineProgressionAndCompletionStates()`: Verifies `ViewerConnectionStep` transitions (`CONNECTING_NETWORK` $\to$ `REACHING_CAMERA` $\to$ `ESTABLISHING_LINK` $\to$ `STARTING_VIDEO`) and per-step elapsed duration formatting.
* `testCountdownAndSlowHintVisibilityThresholds()`: Verifies countdown bar reveals at $\ge 2$s elapsed and slow-connection hint reveals at $\ge 5$s (and is suppressed when `isCameraWakingUp` is true).
* `testRollingConnectDurationAverageCalculation()`: Verifies 3-sample rolling average calculation and `[100ms, 30_000ms]` clamping in `DefaultSecurityRepository.updateConnectDurationSamples()`.
* `testBounded15SecondCountdownAndMax5AttemptsLifecycle()`: Verifies virtual time progression across 5 retry attempts (`3s` intervals) and deterministic timeout transition at `15s`.
* `testNightModeThreshold_HysteresisAndDebounce()`: Verifies ambient light sensor triggers Night mode when illuminance drops strictly below 10 lux and exits when rising above 25 lux, with 1500ms debounce preventing jitter.
* `testBatteryHelperFormatPercentage()`: Verifies battery text formatting with charging indicator (e.g., `"85%⚡"`, `"42%"`, `"--%"`).
* `testRotationState_TapRotateButton_IncrementsBy90Degrees()`: Verifies sequence 0° → 90° → 180° → 270° → 0°.

#### 8.2.4 Jetpack Compose UI Tests (`androidTest/ui/`)
* `homeScreen_displaysModeSelectionCards()`: Asserts "Start Camera Mode" and "Start Viewer Mode" cards are visible and clickable.
* `cameraMode_inactivity60Seconds_rendersBlackScreen()`: Simulates 60s idle $\to$ verifies full-screen black overlay is rendered.
* `cameraMode_tapBlackScreen_restoresControlsAndResetsTimer()`: Clicks black screen $\to$ verifies controls re-appear.
* `viewerMode_pttButton_pressAndRelease_triggersCallbacks()`: Uses Compose `performTouchInput` (down $\to$ up) to verify PTT start and stop callback events.
* `logViewerScreen_filterChipSelection_filtersDisplayedLogs()`: Taps `[ERROR]` filter chip $\to$ asserts only error rows are displayed.

#### 8.2.5 Localization & App Languages Test Suites
* **Resource Parity & Formatting Unit Tests (`test/i18n/LocaleResourcesTest.kt`):**
  * `testLocalesConfigXmlExistsAndValid()`: Verifies `res/xml/locales_config.xml` exists, conforms to `<locale-config>` schema, and declares both `en` and `zh-TW` locales.
  * `testStringsKeyParityBetweenEnglishAndTraditionalChinese()`: Guarantees 100% key parity between `values/strings.xml` and `values-b+zh+Hant/strings.xml` (detects missing or extraneous keys).
  * `testPlaceholderConsistency()`: Verifies all format specifiers (`%1$s`, `%1$d`, `%1$02d:%2$02d`, etc.) match between default and translated strings.
  * `testLocaleHelperConstants()`: Validates language tag constants (`""` for follow system, `"en"`, and `"zh-TW"`).
* **On-Device Dynamic Locale Switching Instrumented Tests (`androidTest/LocaleHelperInstrumentedTest.kt`):**
  * `testSwitchToTraditionalChineseUpdatesApplicationStrings()`: Dynamically switches language to Traditional Chinese on UI thread and asserts `CamMonitorApp.instance.getString()` returns translated strings (`"系統記錄"`, `"啟動鏡頭模式"`, etc.).
  * `testSwitchToEnglishUpdatesApplicationStrings()`: Dynamically switches language to English and asserts `CamMonitorApp.instance.getString()` immediately updates to English (`"System Logs"`, `"Start Camera Mode"`, etc.).
  * `testTargetLocaleResolution()`: Verifies `LocaleHelper.getTargetLocale()` correctly resolves corresponding `Locale` instances across language states.

#### 8.2.6 Real-Device Hardware & Inter-Device Instrumented Test Suites (`androidTest/`)
* **Live MQTT TLS Signaling Tests (`SignalingClientInstrumentedTest.kt`):**
  * `testSignalingClientConnectsAndDisconnectsOverTls()`: Connects to public HiveMQ MQTT broker over TLS (`broker.hivemq.com:8883`), verifies state transition to connected, and executes clean graceful disconnect.
  * `testSignalingClientSendEncryptedOffer()`: Generates software EC P-256 keypair, derives ECDH shared key, encrypts WebRTC Offer in authenticated AES-GCM envelope, publishes to broker, and verifies TLS dispatch.
* **WebRTC Native Hardware & Loopback Tests (`WebRtcManagerInstrumentedTest.kt`):**
  * `testWebRtcInitializationAndHardwareCapture()`: Verifies native WebRTC JNI initialization (`EglBase`, `PeerConnectionFactory`), camera capture startup via CameraX, viewer microphone audio track creation, and clean teardown.
  * `testWebRtcPeerConnectionAndDataChannelLoopback()`: Executes a dual-peer connection on the physical device hardware, exchanges local Offer/Answer, verifies transition to `CONNECTED`, opens DataChannel `"cmd"`, and transfers JSON `ControlCommand.TorchReport`.
* **CameraX Video Capture & Hardware Sensor Tests (`CameraXVideoCapturerTest.kt`):**
  * `testCameraXVideoCapturerStartsAndCapturesFrames()`: Verifies real video sensor capture delivering non-null frames with positive width/height, verifies frame rotation calculations, and asserts hardware torch toggling.
  * `testCameraXVideoCapturerDynamicRotation()`: Tests display orientation transformations and relative rotation compensation.
* **End-to-End Live Inter-Device Connection Tests (`DeviceConnectionInstrumentedTest.kt`):**
  * `testLiveDeviceHardwareAndBatteryReporting()`: Validates device battery status reporting and hardware flashlight capabilities.
  * `testLiveEndToEndDeviceWebRtcAndDataChannel()`: When running across paired devices (Viewer on Pixel 8 <-> Camera on Pixel 6):
    * Dispatches Unified Plan SDP Offer over MQTT with periodic re-transmission until remote camera Answer is received.
    * Verifies WebRTC connection transitions to `CONNECTED`.
    * Validates bidirectional DataChannel message exchange:
      - Sends `ControlCommand.QueryBattery` $\to$ asserts received `ControlCommand.Battery` with valid percentage (`0..100`).
      - Sends `ControlCommand.Torch(true)` $\to$ asserts received `ControlCommand.TorchReport(true)`.
      - Sends `ControlCommand.Torch(false)` $\to$ asserts received `ControlCommand.TorchReport(false)`.
      - Tests Push-to-Talk `PttStart` and `PttStop`.
    * Cleans up all peer and signaling resources upon completion.

---

#### 8.2.7 Update Engine & SemVer Unit Tests (`test/update/`)
* **Semantic Versioning Tests (`SemVerTest.kt`):**
  * `testSemVerParsingBasic()`: Verifies standard `major.minor.patch` parsing (`1.0.8`).
  * `testSemVerParsingWithPrefixV()`: Verifies tag stripping (`v1.0.8` $\to$ `1.0.8`).
  * `testSemVerComparisonGreaterMinor()`, `testSemVerComparisonGreaterPatch()`: Verifies ordering rules (`1.1.0 > 1.0.8`, `1.0.9 > 1.0.8`).
  * `testSemVerComparisonEquality()`: Verifies `v1.0.8 == 1.0.8`.
  * `testSemVerPreReleaseOrdering()`: Verifies `1.0.8 > 1.0.8-alpha`.
  * `testSemVerTwoPartVersion()`: Verifies normalization of 2-part version tags (`1.2` $\to$ `1.2.0`).
* **Release Checker REST API Tests (`ReleaseCheckerTest.kt`):**
  * `testParseValidGitHubReleaseJson()`: Verifies parsing tag name, release notes, published timestamp, and APK download URLs from GitHub Releases REST payload.
  * `testSemVerComparisonMatchesLatestTag()`: Validates detection of update availability vs up-to-date state.
  * `testParseEmptyAssetsList()`: Handles releases without pre-compiled APK assets safely without NPE.
* **Update Preferences Tests (`UpdatePreferenceManagerTest.kt`):**
  * `testShouldCheckWhenFirstTime()`: Verifies first launch triggers release check immediately.
  * `testShouldCheckRespectsCooldown()`: Verifies 24-hour throttling cooldown prevents spamming GitHub API.
  * `testSkippedVersionPersistence()`: Verifies user skip preference suppresses notifications for the skipped version while allowing higher versions.
  * `testCachedUpdatePersistence()`: Verifies cached release info is saved and retrievable offline.
* **Version Code Generator & Guardrail Tests (`VersionCodeHelperTest.kt`):**
  * `testFinalReleaseBasic()`: Verifies standard release encoding (`1.0.8` $\to$ `100000899`, `1.0.9` $\to$ `100000999`, `1.1.0` $\to$ `100100099`).
  * `testPreReleaseBetaAndRc()`: Verifies pre-release encoding (`1.0.8-beta01` $\to$ `100000801`, `1.0.8-beta03` $\to$ `100000803`, `1.0.8-rc02` $\to$ `100000802`).
  * `testStrictMonotonicOrdering()`: Asserts `1.0.8-beta01 < 1.0.8-beta03 < 1.0.8 < 1.0.9-beta01`.
  * `testIllegalMinorExceedsThreeDigits()`, `testIllegalPatchExceedsThreeDigits()`: Asserts builds reject inputs like `1.1234.4567`.
  * `testIllegalMajorExceedsLimit()`: Asserts majors $> 21$ are rejected to prevent 32-bit positive integer overflow.
  * `testIllegalPreReleaseNum99()`: Enforces `99` is strictly reserved for final release.
  * `testMalformedStrings()`: Rejects `1.0`, `1.0.8.4`, non-numeric strings, and empty strings.

---

## 8.3 Automated Multi-Device Test Runner (`scripts/run_real_device_tests.py`)
To validate regression-free operation between physical devices, an automated test runner script orchestrates testing over ADB:
1. **Device Discovery:** Identifies attached devices (`Pixel 6 Pro: 192.168.100.107:5555` as Camera, `Pixel 8 Pro: 192.168.100.136:5555` as Viewer).
2. **Setup:** Wakes both devices and launches Pixel 6 into Camera Mode (listening on MQTT).
3. **Instrumented Test Execution:** Executes `am instrument` across both devices running all 11 instrumented test suites.
4. **Live Functional E2E Verification:**
   - Launches Pixel 8 into Viewer Mode and establishes WebRTC media streaming with Pixel 6.
   - Verifies remote video track reception and frame rendering.
   - Verifies real-time battery reporting over DataChannel.
   - Toggles torch from Viewer and verifies Camera flashlight state synchronization.
   - Triggers Push-to-Talk intercom from Viewer and verifies Camera speaker talkback routing.
5. **Report Generation:** Summarizes test results with pass/fail metrics.

---

## 9. Automatic Release Detection & Update Notification

### 9.1 Overview & Constraints
CamMonitor is distributed as a standalone APK via GitHub Releases. To keep users informed without reliance on Google Play services or intrusive permissions:
* Uses Android Jetpack **WorkManager** (`androidx.work:work-runtime-ktx`) to schedule a 24-hour periodic check (`PeriodicWorkRequestBuilder<ReleaseCheckWorker>`).
* Network constraint: `NetworkType.CONNECTED` ensures tasks run only when network connectivity is present.
* Battery constraint: `setRequiresBatteryNotLow(true)` ensures background checks do not run when device battery is critically low.
* Background vs Foreground policy:
  * When app is in background or closed (`!AppLifecycleObserver.isAppInForeground`), posts a high-priority Android **System Status Bar Notification** targeting notification channel `cammonitor_update_channel`. Tapping the notification brings CamMonitor to the foreground on the Home Screen with the update banner highlighted.
  * When app is active in foreground, suppresses the status bar notification and displays the non-blocking `UpdateBannerCard` on the Home Screen.
  * Allows background checks and notifications to run normally during active Camera Mode (`CameraMonitorService`).

### 9.2 Semantic Versioning (`SemVer`)
* Pure Kotlin JVM implementation parsing `major.minor.patch[-prerelease][+build]`.
* Normalizes leading tag prefixes (e.g., `v1.0.8` $\to$ `1.0.8`).
* Implements `Comparable<SemVer>`:
  * Compares numerical `major`, `minor`, `patch` components in order.
  * Pre-release versions (`1.0.8-alpha`) have lower precedence than normal releases (`1.0.8`).

### 9.3 Release Checker, URL Allowlist & Release R8 Hardening
* Endpoint: `https://api.github.com/repos/samlu/CamMonitor/releases/latest`
* Headers: `Accept: application/vnd.github+json`, `User-Agent: CamMonitor-Android/<version>`.
* Enforces a 256 KB HTTP body cap (`readBoundedUtf8`), disables blind cross-host HTTP redirects (`instanceFollowRedirects = false`, allowing at most 2 HTTPS redirects strictly to `api.github.com`), and validates `html_url` via `ReleaseChecker.sanitizeReleaseUrl()` strictly against `https://github.com/<owner>/<repo>/` before launching an external browser (falling back to `AppConfig.GITHUB_RELEASES_URL` on any untrusted host/scheme/path).
* Release APKs enable R8 code minification (`isMinifyEnabled = true`) and resource shrinking (`isShrinkResources = true`) with scoped keep rules in `app/proguard-rules.pro`.
* Evaluates result against `BuildConfig.VERSION_NAME`:
  * Returns `ReleaseCheckResult.UpdateAvailable(release)` if remote > local.
  * Returns `ReleaseCheckResult.UpToDate` if remote $\le$ local.
  * Returns `ReleaseCheckResult.Error(throwable)` on network timeout, 404, or parsing failure.

### 9.4 Preferences & Throttling (`UpdatePreferenceManager`)
* Cooldown interval: 24 hours between automated checks to respect GitHub API rate limits (60 req/hr unauthenticated).
* Skipped Version: Allows user to skip a specific version (`setSkippedVersion(version)`). `ReleaseCheckWorker` checks skipped version and suppresses alerts if `remote <= skipped`.
* Cached Update: Caches `ReleaseInfo` locally so the Home Screen and About Screen can render update availability instantly without requiring redundant network queries.

### 9.5 VersionCode Generation & Pre-Release Ordering (`VersionCodeHelper`)
To guarantee that every pre-release and final release provides a strictly monotonic upgrade path and prevents downgrade/duplicate installation errors on Android:
* **Positional Slot Encoding Formula**:
  $$\text{versionCode} = \text{major} \times 100,000,000 + \text{minor} \times 100,000 + \text{patch} \times 100 + \text{stage}$$
* **Slot Allocation**:
  * `major`: $0\text{--}21$ (maximum limit ensures total value remains strictly within Android 32-bit signed positive integer range $\le 2,147,483,647$).
  * `minor`: $0\text{--}999$ (3 decimal digits).
  * `patch`: $0\text{--}999$ (3 decimal digits).
  * `stage`:
    * Pre-releases (`-beta01` $\dots$ `-beta98`, `-rc01` $\dots$ `-rc98`): $01\text{--}98$.
    * Final release (no suffix): `99`.
* **Ordering Invariant**:
  $$\text{beta01} (100000801) < \text{beta03} (100000803) < \text{final } 1.0.8 (100000899) < 1.0.9\text{-beta01} (100000901)$$
* **Build-Time Guardrails**:
  * Implemented directly in `app/build.gradle.kts` and shared in `VersionCodeHelper.kt`.
  * Throws immediate `GradleException` / `IllegalArgumentException` during project evaluation if `versionName` contains minor/patch $> 999$ (e.g. `1.1234.4567`), major $> 21$, illegal pre-release numbers, or malformed version patterns.

---

## 10. Browser-Based Web Viewer (Static PWA in `docs/viewer/`, Protocol v2)

* **Hosting, Hardened CSP, SRI & Referrer Policy:** Served statically from `main / docs` on GitHub Pages at `https://samlu.github.io/CamMonitor/viewer/` (with `docs/.nojekyll`, `<meta name="referrer" content="no-referrer">` on both `docs/index.html` and `docs/viewer/index.html`).
  * **Strict CSP (Zero `'unsafe-inline'` / Zero `'unsafe-eval'`):** `default-src 'self'; base-uri 'self'; form-action 'self'; object-src 'none'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self' blob:; style-src 'self'; img-src 'self' data: blob:; connect-src 'self' wss://broker.hivemq.com:8884 wss://broker.emqx.io:8884; media-src 'self' mediastream: blob:;` (`'wasm-unsafe-eval'` enables WebAssembly compilation and `connect-src 'self'` allows same-origin MediaPipe WASM/model `fetch()` without allowing JS `eval`).
  * **Zero-Build ES Modules & SRI-Pinned Vendor Scripts:** Uses vendored `mqtt@5.16.1` (`./vendor/mqtt.min.js?v=5.16.1`) and `jsqr@1.4.0` (`./vendor/jsQR.js?v=1.4.0`) protected with SHA-384 Subresource Integrity (`integrity="sha384-..." crossorigin="anonymous"`) and precached in Service Worker `CACHE_NAME = "cammonitor-viewer-v22"`. Lazy ActiveTrack assets under `./vendor/mediapipe/` (`@mediapipe/tasks-vision@0.10.35` + `efficientdet_lite0_int8.tflite`) are excluded from `APP_SHELL_URLS` and stored in a dedicated `MEDIAPIPE_CACHE_NAME = "cammonitor-mediapipe-0.10.35"` cache so routine app-shell bumps never force a re-download.
  * **Header & Settings View (`#settings-view`):** The Home header exposes a single Settings gear icon button (`#open-settings-btn`) that opens the grouped M3-style Settings view containing **App Language** (`#language-modal`), **System Logs** (`#logs-modal`), and **About** (`#about-modal` with Apache 2.0 notice, GitHub link, and contributor links).
* **WebCrypto Protocol v2 Parity & Fail-Closed Storage (`crypto.js`, `storage.js`, `signaling.js`):**
  * Generates non-extractable EC P-256 `ECDSA` + `ECDH` `CryptoKey` handles stored in `IndexedDB` (`cammonitor_web_db`, `DB_VERSION = 2`). Upgrading from v1 wipes legacy `identity` and `paired_cameras` while keeping `settings`. If structured-cloning `CryptoKey` fails (`DataCloneError`), storage fails closed to ephemeral in-memory storage (`isEphemeral() === true`, surfacing `#ephemeral-storage-banner`) and **never** writes raw PKCS#8 keys to IndexedDB.
  * Maintains an in-memory `camerasCache` `Map` for $O(1)$ paired lookup and evicts cached peer keys on `deleteCamera()`.
  * Uses native WebCrypto RFC 5869 `HKDF-SHA256`, directional ECDH keys, `pairMailboxKey`, daily-rotating opaque topics (`dayBucket - 1..+1` + 15-minute rollover timer), zero-UUID v2 envelopes, AES-GCM-before-ECDSA with canonical AAD, `pkHash` verification on `PAIR_CONFIRM`, fail-closed `2,000` nonce cap, `64 KB` / `16 KB` payload caps, and `createPeerRateLimiter()`.
  * `resolveBrokerUrl()` always returns a canonical allowlisted `wss://` URL (never echoing user-supplied ports/paths/userinfo) and supports automatic dual-broker failover (`resolveBrokerOrder` / `getAlternateBrokerUrl`).
* **Signaling, WebRTC & DOM Hardening (`webrtc.js`, `app.js`, `sw.js`):**
  * Enforces per-attempt `sid`, caps remote/local ICE candidates at `200`, caps DataChannel payloads at `4 KB` with numeric/enum bounds validation, renders diagnostic logs exclusively via safe DOM `textContent`, and redacts full RFC-4122 UUIDs in `logger.exportText()` (matching Android `AppLogger.redactLogTextForExport()`).
  * Service Worker (`docs/viewer/sw.js`, `cammonitor-viewer-v22`) uses **network-first** with `{ cache: "no-cache" }` ETag revalidation for HTML/CSS/`src/*.js` (bypassing GitHub Pages' 10-min HTTP `max-age`), `updateViaCache: "none"` registration, and `controllerchange` auto-reload when idle (deferred until `exitViewer()` if a live stream is active); **cache-first** for version-pinned `vendor/*` and `icons/*`, plus a separate lazy `cammonitor-mediapipe-0.10.35` cache for `./vendor/mediapipe/`.
* **Automated Verification Suites:**
  * `node --test docs/viewer/test/*.test.js` (`config.test.js`, `crypto.test.js`, `pairing.test.js`, `signaling.test.js`, `storage.test.js`, `tracker.test.js`, `ui-i18n.test.js`, `webrtc.test.js` — 71 tests).
  * `.\gradlew.bat testDebugUnitTest` (263 JVM tests across 42 suites, including crypto/interop, signaling, gimbal, `ActiveTrackControllerTest`, `ActiveTrackTrackerTest`, `ActiveTrackServoControllerTest`, `ActiveTrackStateMachineTest`, `ActiveTrackYuvConverterTest`, and 4-locale `LocaleResourcesTest`).

---

## 11. ActiveTrack — Viewer-Side On-Device Subject Tracking (Phase 1: Android & Phase 2: Web Viewer)

* **Scope & Zero Camera-Side Load:** Runs strictly on the Android Viewer (`PB`) when the paired camera reports `gimbalStatus.available == true`. Reuses existing Protocol v2 DataChannel commands (`GIMBAL_MOVE`, `GIMBAL_STOP`, `GIMBAL_GO_HOME`, `GIMBAL_RECENTER`) with zero Camera (`PA`) APK or wire-protocol changes.
* **ML Stack & Provenance:**
  * Library: `com.google.mediapipe:tasks-vision:0.10.35` (Apache 2.0, zero Google Play Services, 16 KB page-size aligned).
  * **Why `0.10.35` instead of `1.5.0`:** Although `tasks-core:1.5.0` shrinks itself slightly (`18.0 MB` vs `20.4 MB` AAR), it adds two new runtime dependencies (`litert:2.4.2` `7.74 MB` + `litert-gpu:2.4.2` `4.73 MB` AARs = `+12.47 MB` raw AAR overhead) and `datatransport` telemetry runtime (`transport-backend-cct:3.1.0` + `transport-runtime:3.1.0`, vs `transport-api:3.0.0` only in `0.10.35`), while still depending on `flogger:0.6` and `protobuf-javalite:4.26.1`. Because ActiveTrack uses its own tuned tracker/servo and only needs `ObjectDetector`, staying on `0.10.35` is leaner and avoids re-verifying R8/telemetry.
  * Native ABIs: `ndk.abiFilters = ["arm64-v8a", "armeabi-v7a"]` trims emulator-only `x86`/`x86_64` MediaPipe & WebRTC `.so` binaries.
  * R8 Keep Rules: `tasks-vision:0.10.35` omits consumer `proguard.txt`, so `app/proguard-rules.pro` preserves `com.google.mediapipe.{framework,gpu,tasks.core}.**`, `com.google.common.flogger.**`, and `GeneratedMessageLite` fields/builders to prevent protobuf field-lookup and Flogger stack-caller crashes in release builds.
  * Bundled Model Asset: `app/src/main/assets/models/efficientdet_lite0_int8.tflite` (`noCompress += "tflite"`), `4,602,795` bytes, magic `TFL3`, SHA-256 `0720BF247BD76E6594EA28FA9C6F7C5242BE774818997DBBEFFC4DA460C723BB`.
  * Source: `https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/latest/efficientdet_lite0.tflite`.
* **Runtime Pipeline:**
  * `WebRtcManager.remoteFrameSampler` is `null` when ActiveTrack is OFF (zero overhead) and invoked with `(frame, effectiveRotation)` when ON.
  * Drop-oldest sampling at `~8 Hz` (`125 ms` minimum interval); `frame.buffer.toI420()` executes synchronously on the EGL thread so decoder textures are never held, followed by BT.601 YUV→ARGB rotation/downscaling (`<= 320 px`) and MediaPipe inference on `Dispatchers.Default.limitedParallelism(1)`.
  * Pure-Kotlin `ActiveTrackTracker` maintains persistent `trackId`s with IoU (`0.65`) + centroid distance (`0.35`), velocity prediction, EMA smoothing (`0.50`), score hysteresis (`0.42` new / `0.30` locked), `400 ms` unselected persistence, and smallest-area overlapping hit-testing (`+12 dp` slop).
  * Default class filter `SUBJECTS_ONLY` (`person`, `dog`, `cat`, `bird`, `horse`, `sheep`, `cow`, `elephant`, `bear`, `zebra`, `giraffe`) with live toggle chip to `ALL_OBJECTS`.
  * Pure-Kotlin `ActiveTrackServoController` frames `person` at the **nose tip** (`26%` from box top, smoothly blended to `<= 15%` for `box.top < 0.10` so standing up with a clipped head tilts back up; other classes `50%`), inverse-rotates display error by `-userRotationDeg` (`0° -> (ex, ey)`, `90° CW -> (-ey, ex)`, `180° -> (-ex, -ey)`, `270° CW -> (ey, -ex)`), applies per-axis hysteresis deadband (`engage 0.10` / `settle 0.055`), non-reversing damped PD (`Kp=1.25, Kd=0.20`, error EMA `0.55`, clamped to `MEDIUM 40°/s` linear cap `0.58` / `~23°/s`), exact `om7lib` deadzone-quadratic pre-compensation (`0.08 + 0.92*sqrt(|u|)`, cap `0.78`), `220 ms` post-stop braking cooldown (`override > 0.20`), and emits a single `GIMBAL_STOP` on settle.
* **Mutual Exclusion & Lost-Target Auto-Return:**
  * **Viewer HUD & Overlay Layout:** Bottom controls keep the original **1-row** layout (`Rotate`, `Fit/Fill`, `Hold to Talk`, `Audio`) when `!gimbalStatus.available`, and switch to **2 rows** (Row 1: `Rotate`, `Fit/Fill`, `Gimbal`, `ActiveTrack`, `Audio`; Row 2: centered `Hold to Talk`) when `gimbalStatus.available`. Shared `TooltipIconButton` (`ui/common/TooltipIconButton.kt`) wraps `TooltipBox` + `PlainTooltip` on all 5 Viewer bottom icon buttons (`Above`), Viewer top `Back` / `Torch` (`Below`), and Home top toolbar `Paired Devices` / `Settings` (`Below`) so long-pressing reveals localized labels (Push-to-Talk keeps its visible text label and press-to-talk gesture). `ActiveTrackStatusPill` dynamically offsets `8 dp` below the measured top HUD card (controls visible) or compact `TopEnd` battery badge (controls hidden). `TRACKING` mode renders a green head/center aiming reticle dot at `framingPoint(box, label)`.
  * Manual OM7 joystick panel and ActiveTrack are strictly mutually exclusive: enabling ActiveTrack disables the Gimbal button and keeps the panel closed; opening the Gimbal panel disables the ActiveTrack button.
  * Brief target loss enters `LOST_GRACE` (`300 ms` → `GIMBAL_STOP`, `3.0 s` → auto-untrack to `SELECTING`). If no new subject is tapped within `15.0 s` from target loss and OM7 is `CONNECTED && !asleep && !handleActive && !busy`, emits one-shot `GIMBAL_GO_HOME` (`hasHome == true`) or `GIMBAL_RECENTER` (`hasHome == false`). Manual untrack never arms auto-return.
* **Phase 2 (Web Viewer, `docs/viewer/src/tracker.js`, `app.js`, `index.html`, `styles.css`, `sw.js`, `i18n.js`):**
  * Pure-JS `tracker.js` mirrors Phase 1 1:1 (IoU + velocity tracker, `26%` nose-tip framing with smooth top-clip blend, `-userRotationDeg` inverse rotation, damped non-reversing PD + exact `om7lib` curve pre-compensation, `300 ms` stop / `3 s` auto-untrack / `15 s` `GO_HOME`/`RECENTER` state machine, plus stale-track expiration filtering in `transitionToLostSelecting`).
  * Vendored `@mediapipe/tasks-vision@0.10.35` (`vision_bundle.mjs`, SIMD/non-SIMD WASM) + `efficientdet_lite0_int8.tflite` under `docs/viewer/vendor/mediapipe/` (SHA-256 recorded in `docs/viewer/vendor/VERSIONS.txt`), lazy-imported on first tap of **Track** (`RunningMode: "IMAGE"`, `delegate: "CPU"`, `<= 320 px` rotated offscreen `<canvas>`, `~8 Hz` / `125 ms` cadence), cached separately in `cammonitor-mediapipe-0.10.35`.
  * `#active-track-canvas` sizes to the post-rotation visual dimensions of `#remote-video` (`transform: none`, DPR-capped at `2x`), keeping boxes/reticles aligned across Fit/Fill and `0°/90°/180°/270°` rotations; `#active-track-pill` dynamically clears `.hud-bar` or `#floating-battery` by `8 px`; `Escape` turns off ActiveTrack before exiting Viewer; `visibilitychange` / `pagehide` / `!available` stop and dispose cleanly.
  * Zero `innerHTML`/`outerHTML`; 4-locale parity across all `25` Web `active_track_*` keys (`active_track_btn` + `24` mirroring Android). Verified by `tracker.test.js` and `config.test.js` (`71/71` passing).





