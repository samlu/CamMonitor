# CamMonitor Complete Code Review Checklist (32 Items)

Every item below MUST be evaluated and recorded with `[PASS | FAIL | WARN | N/A]` plus exact `file:line` or command evidence in `code_review/CodeReview_<YYYYMMDD>.md`.

---

## Phase 1: Concurrency, Lifecycle & State Machine (`C1`–`C7`)

| ID | Check | What to Inspect & Red Flags |
|---|---|---|
| **C1** | **Detached Coroutines & Async Cleanup Races** | Grep `CoroutineScope(`, `GlobalScope`, `onDispose`, `onDestroy`. Any async teardown touching a singleton (`SignalingClient`, `WebRtcManager`, `CameraMonitorService`) MUST bump an epoch/generation synchronously on the caller thread (e.g. `stopListeningAsync()`) before navigating away. Red flag: `CoroutineScope(Dispatchers.IO).launch { signalingClient.stopListening() }`. |
| **C2** | **Singleton & Hot Flow Replay Leaks** | Inspect every `MutableStateFlow` / `MutableSharedFlow` on `WebRtcManager`, `MqttSignalingClient`, `CameraMonitorService`, `TorchManager`. Verify: (a) state resets to neutral (`NEW` / default) in `closePeer()`, `closeAll()`, and `createPeerConnection()`, (b) Compose screens switching targets use `key(selectedDeviceId)`. |
| **C3** | **Peer, Generation & Session ID (`sid`) Isolation** | Every `incomingMessages`, `dataChannelCommands`, `peerConnectionState`, and `PeerConnection.Observer` callback MUST verify `peerId == expectedPeerId` AND `generation == activeGeneration` (or `msg.sid == attemptSid`). Stale callbacks from a previous camera or replaced `PeerConnection` MUST be dropped. |
| **C4** | **Mutex TOCTOU & Uncancellable Blocking** | Check every `Mutex` / `synchronized` / `@Volatile` flag (`connectMutex`, `subscriptionMutex`, `lifecycleGate`). Red flags: fast-path checks outside the mutex racing with cleanup inside the mutex; long socket/TLS awaits (`8s`) holding a mutex without being cancelled when `stop` or `forceReconnect` fires. |
| **C5** | **Swallowed Failure Returns & Retry Storms** | Check all `Boolean` / nullable returns (`startListening`, `forceReconnect`, `sendPairedMessage`, `createPeerConnection`). Verify callers handle `false` cleanly instead of continuing into a broken state. Verify duplicate `Answer` messages for the same `sid` are ignored and multiple `LaunchedEffect`s cannot trigger competing `reconnectTrigger++` loops. |
| **C6** | **Adversarial Timing Walkthrough (Mandatory)** | Explicitly trace step-by-step: **(a)** Connect Cam A → tap Back mid-connect → tap Cam B within `<200ms`; **(b)** Double-tap / rapid manual Retry / Wi-Fi drop & restore; **(c)** Activity recreate / backgrounding while `CameraMonitorService.isRunning == true`. |
| **C7** | **Hardware & Native Resource Disposal** | Verify balanced lifecycle cleanup on both normal exit and abnormal disposal: `SurfaceViewRenderer.release()`, `detachRemoteRenderer()`, CameraX `unbindAll()`, `stopViewerAudioCapture()`, `AudioRoutingManager.restoreNormalMode()`, Web Viewer `pc.close()`, `dc.close()`, `micTrack.stop()`, and timer/interval cleanup. |

---

## Phase 2: Security, Cryptography & Protocol v2 (`S1`–`S9`)

| ID | Check | What to Inspect & Red Flags |
|---|---|---|
| **S1** | **Protocol v2 Strictness & Metadata Privacy** | Verify `v == 2` is strictly required (zero v1 fallback). MQTT topics MUST use daily-rotating opaque hashes (`derivePairedRxTopic` / `derivePair*Topic`), `clientId` MUST be opaque random, and outer envelopes MUST omit plaintext `senderId` / `recipientId`. |
| **S2** | **Key Custody, Non-Extractability & Log Hygiene** | Android: KeyStore hardware keys (API 31+) or `EncryptedSharedPreferences` fallback (API 28–30); `android:allowBackup="false"` and `data_extraction_rules.xml` exclude sensitive prefs. Web Viewer: non-extractable `CryptoKey` in IndexedDB with fail-closed ephemeral memory fallback (never persist `privateKeyPkcs8`). Verify **zero** secrets (private keys, OTPs, shared keys, plaintext SDP, tokens) are logged via `AppLogger` / `logger`. |
| **S3** | **Directional ECDH, HKDF & AES-256-GCM AAD** | Verify directional ECDH encryption keys differ for `A→B` vs `B→A`, OTP keys separate `req` / `confirm` / `topic`, AES-256-GCM uses fresh 12-byte CSPRNG IV + 128-bit tag, AAD binds `v|type|topic|ts|nonce`, and MAC/hash checks use constant-time comparison. |
| **S4** | **Anti-Replay, Clock Skew & DoS Caps** | Verify `±120s` timestamp window, fail-closed nonce dedup cap (`2000`), nonce rollback on decryption/auth failure (prevents unauthenticated cache poisoning), per-peer `PeerRateLimiter`, MQTT max payload size check, ICE candidate cap (`200`), DataChannel `4 KB` cap, and strict JSON schema/range validation (`pct 0..100`, `fps 0..240`, enum allowlists). |
| **S5** | **Pairing, QR Anti-Screenshot & Key Pinning** | Verify `FLAG_SECURE` on `CameraPairingScreen`, single-use OTP expiry (`5 min`), public key immutability guard (`PUBKEY_MISMATCH` blocks silent MITM overwrite), Proof-of-Possession signature verification on `PairRequest`/`PairConfirm`, and immediate `#pair=` fragment scrub via `history.replaceState` in Web Viewer. |
| **S6** | **Transport & Broker Allowlist** | TLS/WSS only (`8883` / `8884`), broker hosts strictly canonicalized against allowlist (`resolveBrokerOrder` / `resolveBrokerUrl`), TLS SNI + `HostnameVerifier` preserved on IPv4-first socket resolution, zero cleartext HTTP endpoints. |
| **S7** | **Web Viewer Hardening (CSP, SRI, XSS)** | Verify `docs/viewer/index.html` has strict CSP (`default-src 'self'`, `object-src 'none'`, explicit `connect-src` WSS brokers only), `referrer="no-referrer"`, vendored dependencies tracked in `vendor/VERSIONS.txt` (no unpinned external CDN scripts), `escapeHtml()` on all dynamic innerHTML, and `sanitizeDeviceName()` on untrusted camera/viewer names. |
| **S8** | **Android Manifest, IPC & Update Checker** | `CameraMonitorService` and `FileProvider` MUST be `android:exported="false"`. `FileProvider` paths scoped strictly to `logs/`. `MainActivity` intent handling validates actions/extras safely. `ReleaseChecker` enforces HTTPS GitHub API/release URLs and safe version parsing. |
| **S9** | **R8 / ProGuard & Release Integrity** | Verify `isMinifyEnabled = true` and `isShrinkResources = true` in `release` buildType, and `proguard-rules.pro` retains Netty (`io.netty.**`), JCTools (`org.jctools.**`), HiveMQ (`com.hivemq.client.**`), WebRTC (`org.webrtc.**`), and JSON/reflection targets without overly broad wildcard leaks. |

---

## Phase 3: Platform, TargetSDK, Browser & Media/Power (`P1`–`P6`)

| ID | Check | What to Inspect & Red Flags |
|---|---|---|
| **P1** | **Android TargetSDK (37) & MinSDK (28) Compliance** | Verify API 37 `ACCESS_LOCAL_NETWORK` declared & requested for PA and PB; API 35 16KB page size & Edge-to-Edge (`enableEdgeToEdge()` + `safeDrawingPadding()`); API 34 `foregroundServiceType="camera|microphone"`; API 33 `POST_NOTIFICATIONS`; API 28–30 crypto & FGS compatibility. |
| **P2** | **Permission UX & OS Label Accuracy** | Verify runtime rationale dialogs, permanent-denial Settings recovery, non-blocking WAN fallback for Viewer if `ACCESS_LOCAL_NETWORK` is permanently denied, and that user-facing copy matches real OS permission names (**Nearby devices** / **鄰近裝置** / **附近设备** / **付近のデバイス**, never raw internal constant names). |
| **P3** | **Browser Compatibility (Chrome LNA, iOS Safari, PWA)** | Verify Chrome 145+ LNA `local-network` handling & user guidance, muted autoplay fallback on `<video>`, iOS Safari 7-day storage banner & `onMicAcquired` video resume, and `docs/viewer/sw.js` cache version bump whenever static assets change. |
| **P4** | **Power, Thermal & WakeLock Gotchas** | **Gotcha #1**: `FLAG_KEEP_SCREEN_ON` MUST be cleared when `isLocked == true` (OLED Black Screen). **Gotcha #2**: `WifiLock` MUST be acquired ONLY while `activeViewersCount > 0` and released at `0`. Hot frame logs MUST be gated by `AppLogger.minLevel`. Inactivity timer pauses camera after `NO_VIEWER_PAUSE_MS`. |
| **P5** | **CameraX Sensor & WebRTC Media Pipeline** | Verify CameraX resolution selection respects sensor natural orientation (never collapses to `192x108`), OpenGL hardware rotation works, Unified Plan transceiver order is strictly `video(mid=0, recvonly) → audio(mid=1, sendrecv) → DataChannel`, and PTT ducks remote audio & routes speaker/AEC cleanly. |
| **P6** | **Upgrade & Data Migration Safety** | Verify clean upgrade path from prior versions (`v1 → v2` wipes legacy pairings & rotates identity without crashing on Android & Web IndexedDB), `versionCode` / `versionName` monotonicity, and null-safe deserialization of persisted preferences. |

---

## Phase 4: i18n, Config Parity & Documentation Sync (`I1`–`I5`)

| ID | Check | What to Inspect & Red Flags |
|---|---|---|
| **I1** | **Android 4-Locale String Parity** | `values`, `values-b+zh+Hant`, `values-b+zh+Hans`, `values-ja` MUST have 100% identical keys and matching positional format specifiers (`%1$s`, `%1$d`). Default `values/strings.xml` MUST stay English. |
| **I2** | **Web Viewer 4-Locale Parity** | `docs/viewer/src/i18n.js` MUST have 100% key and `{placeholder}` parity across `en`, `zh-Hant`, `zh-Hans`, `ja`. |
| **I3** | **Shared Config Parity** | `cammonitor.config.json` MUST be in sync with Android generated `AppConfig`, `docs/viewer/src/config.js`, and `docs/viewer/index.html` CSP (`node scripts/sync-web-config.mjs --check`). |
| **I4** | **Spec & Multilingual README Sync** | Any architecture, protocol, UI, or permission change MUST be reflected in `Specification.md`, `README.md`, `README_TW.md`, and `README_JA.md`. |
| **I5** | **Version, Service Worker & Contributor Metadata** | Verify `app/build.gradle.kts` version fields, `docs/viewer/sw.js` cache version, and `AboutScreen.kt` `CONTRIBUTORS` (if new contributors) are up to date. |

---

## Phase 5: Automated Tests, R8 Release Build & Coverage Audit (`T1`–`T5`)

| ID | Check | Command / Verification Criteria |
|---|---|---|
| **T1** | **Android JVM Unit Tests** | `.\gradlew.bat testDebugUnitTest` (or `--rerun-tasks` for `LocaleResourcesTest` if XMLs changed). Must report exact total/failed/skipped (`0` failed, `0` skipped). |
| **T2** | **Web Viewer Tests & Config Sync** | `node scripts/sync-web-config.mjs --check` AND `node --test docs/viewer/test/*.test.js`. Must pass 100% (`0` failed, `0` skipped). |
| **T3** | **Release R8 Build & Lint** | `.\gradlew.bat assembleRelease` (includes `minifyReleaseWithR8` + `lintVitalRelease`). Verify clean build and check any new R8 warnings. |
| **T4** | **Regression Test Gap Audit** | Every modified logic file or bugfix MUST have unit test coverage (especially concurrency races, crypto/protocol bounds, permission matrices, migrations). Flag uncovered edge cases explicitly. |
| **T5** | **Live Device Verification (When Connected)** | If ADB devices are attached and scope warrants live verification, check `adb devices`, preserve existing pairings (`install -r`), and note whether instrumented tests (`am instrument`) or live R8 launch were run (or mark `N/A` if no devices / read-only review). |

---

## Severity Rubric (For Phase 6 Report)

- **P0 (Blocker)**: Security bypass, data/key leak, crash on launch/R8, broken core pairing or streaming, or guaranteed deadlock. Must fix before release.
- **P1 (High)**: Reproducible race condition (like `1F → Back → 4F`), OS/browser permission breakage, severe battery drain (WakeLock/WifiLock leak), or missing protocol bound.
- **P2 (Medium)**: Edge-case UX failure, missing error recovery, partial i18n/doc drift, or missing regression test for critical logic.
- **P3 (Low / Nit)**: Minor cleanup, redundant code, compiler warning, or non-urgent hardening.
