# CamMonitor Complete Code Review Report (`2026-12-13`)

- **Review Scope:** Full Repository Audit — Android (`app/`) + Static Web Viewer (`docs/viewer/`) + Config/Docs/Build
- **HEAD Commit:** `108f161` (`fix(webrtc,protocol): track active video output target and reject blank RENAME`) on `main`
- **Working Tree:** `M .gitignore` (adds `code_review_internal/`)
- **Spec Baseline:** [`Specification.md`](file:///E:/Antigravity/CamMonitor/Specification.md), [`AGENTS.md`](file:///E:/Antigravity/CamMonitor/AGENTS.md)
- **Checklist:** 32 items across 7 phases ([`.agents/skills/cammonitor-code-review/references/checklist.md`](file:///E:/Antigravity/CamMonitor/.agents/skills/cammonitor-code-review/references/checklist.md))

---

## Executive Summary & Consolidated Verdict

- **Overall Verdict:** **APPROVE WITH NOTES**
- **Checklist Scorecard (32 / 32 Checks):** **23 PASS** · **2 FAIL** (`C1`, `C4`) · **6 WARN** (`C3`, `C5`, `C6`, `S7`, `I4`, `T4`) · **1 N/A** (`T5`)
- **Severity Breakdown:** **0 P0 (Blocker)** · **0 P1 (High)** · **6 P2 (Medium)** · **5 P3 (Low / Nit)**
- **Verification Results:**
  - `node scripts/sync-web-config.mjs --check` → **OK**
  - `node --test docs/viewer/test/*.test.js` → **47/47 pass** (0 fail, 0 skipped)
  - `.\gradlew.bat testDebugUnitTest` → **206/206 pass** across **34 suites** (0 failures, 0 errors, 0 skipped)
  - `.\gradlew.bat assembleRelease` → **BUILD SUCCESSFUL** (`Camonitor-v2.0.1-20261213_125259.apk`, 49.17 MB, R8 + `lintVitalRelease` clean)

All security/Protocol v2 invariants (`S1`–`S9`), Android 17 `Nearby devices` & Chrome LNA handling (`P1`–`P3`), OLED Black Screen & dynamic `WifiLock` power gotchas (`P4`), CameraX/WebRTC media pipeline (`P5`, including Wave A `108f161` `VideoOutputTarget` & non-blank `RENAME`), and 4-locale parity (`I1`–`I3`) are solid. No `P0`/`P1` release blockers exist; the remaining findings are targeted `P2` edge-case concurrency/lifecycle hardening items and `Specification.md` version/test-count sync.

---

### Severity-Ranked Findings & Concrete Fixes

#### P0 (Blocker) — *None*
#### P1 (High) — *None*

#### P2 (Medium)

1. **[P2-1 | `C1`/`C6` FAIL] `ViewerPairingScreen` kills active `CameraMonitorService` MQTT on pairing failure or timeout**
   - **Location:** [`ViewerPairingScreen.kt:433,444`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/pairing/ViewerPairingScreen.kt#L430-L446)
   - **Failure Timeline:** Device runs `CameraMonitorService` in background (`isRunning == true`) → user enters `ViewerPairingScreen` → pairing fails or hits 20s timeout → `signalingClient.stopListening()` runs unconditionally, tearing down the live Camera FGS MQTT session (unlike `onDispose` at lines `85-94`, which checks `CameraMonitorService.isRunning`).
   - **Fix:** Guard both lines identically to `onDispose`:
     ```kotlin
     if (CameraMonitorService.isRunning) {
         signalingClient.refreshSubscriptions()
     } else {
         signalingClient.stopListeningAsync()
     }
     ```

2. **[P2-2 | `C4`/`C6` FAIL] `SignalingClient.awaitConnection()` TOCTOU clobbers live state & can resurrect MQTT after `stopListeningAsync()`**
   - **Location:** [`SignalingClient.kt:758-766`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/signaling/SignalingClient.kt#L758-L766) & [`SignalingClient.kt:157-165,634-654`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/signaling/SignalingClient.kt#L157-L165)
   - **Failure Timeline:** (a) Thread B checks `_isConnectedFlow.value` outside `connectMutex` right as Thread A finishes connecting, then executes `_isConnectedFlow.value = false` (`761`), causing `connectWithRetry` (`354`) to tear down the healthy socket. (b) An uncancelled outbound `sendPairedMessage` racing with `stopListeningAsync()` reaches line `762`, calls `startListening()`, and flips `lifecycleGate.isListeningWanted = true` after stop was requested. (c) `activeClient`, `clientGeneration`, `preferredBrokerHost`, `reconnectJob`, and `rolloverJob` lack `@Volatile`/`AtomicReference` across Main/IO/Netty/Binder threads; concurrent `triggerReconnectLoop()` calls can leak a duplicate reconnect loop.
   - **Fix:**
     - Make `activeClient`, `clientGeneration`, `preferredBrokerHost` `@Volatile` (or `AtomicLong` for `clientGeneration`) and wrap `reconnectJob` / `rolloverJob` in `AtomicReference<Job?>`.
     - In `awaitConnection()`: return `false` immediately if `!isListeningWanted` (or pass `allowReconnect = false` for non-pairing sends), remove the unguarded `_isConnectedFlow.value = false` write outside `connectMutex`, and delegate reconnect strictly through `connectWithRetry(forceNew = false, expectedEpoch = currentEpoch)`.

3. **[P2-3 | `C3`/`C6` WARN] Ungated native-thread `SdpObserver` callbacks & unconditional `offerDedupTracker.clearPeer()` on replaced `PeerConnection`**
   - **Location:** [`ViewerModeScreen.kt:539-568`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/viewer/ViewerModeScreen.kt#L539-L568), [`CameraMonitorService.kt:642-702`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/service/CameraMonitorService.kt#L642-L702), [`CameraMonitorService.kt:111-113`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/service/CameraMonitorService.kt#L111-L113)
   - **Failure Timeline:** Manual Retry (or fresh Viewer `Offer(sid2)`) replaces `pc1` with `pc2` right as `pc1`'s `SdpObserver` callback executes on libwebrtc's native thread. `pc1.onSetSuccess()` invokes `webRtcManager.drainRemoteIceCandidates(peerId)` (marking `remoteDescriptionSetPeers` prematurely for `pc2`) and mutates Compose `connectionState` off-main-thread; on PA, `pc1.onSetFailure()` calls `offerDedupTracker.clearPeer(senderId)` unconditionally, wiping `pc2`'s `ActiveOfferSession`.
   - **Fix:**
     - Pass expected `pcGen` to `drainRemoteIceCandidates(peerId, expectedGeneration)` and check `peerConnectionGenerations[peerId] == expectedGeneration`.
     - Gate `ViewerModeScreen` `SdpObserver.onSetSuccess()` on `webRtcManager.getPeerConnectionGeneration(targetCamera.deviceId) == attemptGen` and post `connectionState = StartingStream` via `effectScope.launch` (Main dispatcher).
     - Overload `OfferDeduplicationTracker.clearPeer(senderId, session)` using `sessions.remove(senderId, session)` (reference equality, matching `recordAnswer`).

4. **[P2-4 | `C5` WARN] `ViewerPairingScreen` overwrites broker connection failure status immediately (<1 ms)**
   - **Location:** [`ViewerPairingScreen.kt:341-354`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/pairing/ViewerPairingScreen.kt#L341-L354)
   - **Fix:** Only set `viewer_pairing_authenticating` when `connected == true` (or keep `viewer_pairing_broker_failed` visible until first `sendPairRequest` succeeds).

5. **[P2-5 | `I4` WARN] `Specification.md` metadata drift (`v2.0.0` → `v2.0.1`, `sw.js v7` → `v10`, test counts)**
   - **Location:** [`Specification.md:12,206,635,998,1006,1008-1009`](file:///E:/Antigravity/CamMonitor/Specification.md#L12)
   - **Fix:** Update version to `2.0.1` (`200000199`), SW cache name to `cammonitor-viewer-v10`, test counts to `47` Web / `206` Android JVM (`34` suites), and note blank-`RENAME` rejection at line `206`.

6. **[P2-6 | `T4` WARN] Regression test gaps for P2-1 through P2-3 & Web Viewer `RENAME` HUD**
   - **Fix:** Add targeted unit tests alongside the fixes in `SignalingStateTest.kt`, `OfferDeduplicationTest.kt`, `WebRtcIceCacheTest.kt`, and `docs/viewer/test/webrtc.test.js` / `signaling.test.js`.

#### P3 (Low / Nit)

1. **[P3-1 | `S7` WARN] Web Viewer `RENAME` live HUD overwrites sanitized name with raw `cmd.name`** — [`docs/viewer/src/app.js:517-520`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/app.js#L517-L520) sets `activeCamera.name = cmd.name` after `webrtc.js:388` already sanitized it and invoked `onCameraUpdate({ name: sanitized })`. Fix: remove the redundant `case "RENAME"` mutation in `app.js:517-520` (relying on `onCameraUpdate`) or call `sanitizeDeviceName(cmd.name, activeCamera.name)`.
2. **[P3-2 | `S4` Nit] Web Viewer `pairing:confirm` rate-limit bucket reset parity** — [`docs/viewer/src/signaling.js:262-269`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/signaling.js#L262-L269): reset `"pairing:confirm"` in `rateLimiter` when `setActivePairingContext()` is invoked (matching Android `SignalingClient.kt:567`).
3. **[P3-3 | `C2`/`C3` Nit] Dual-role `closePeer()` `_remoteStreamFps` reset & `FIRST_FRAME_FALLBACK_TIMEOUT_MS` generation check** — [`WebRtcManager.kt:922-961`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/webrtc/WebRtcManager.kt#L922-L961) & [`ViewerModeScreen.kt:672-680`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/viewer/ViewerModeScreen.kt#L672-L680).
4. **[P3-4 | `S8` Nit] `ReleaseChecker.checkLatestRelease()` explicit redirect policy** — [`ReleaseChecker.kt:128`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/update/ReleaseChecker.kt#L128) leaves `instanceFollowRedirects = true` (low risk since GitHub API endpoint is hardcoded HTTPS and `html_url` is strictly sanitized).
5. **[P3-5 | `P3`/`T3` Nit] Android < 17 Web Viewer `SYMMETRIC_NAT` copy & benign R8 BlockHound notice** — [`docs/viewer/src/app.js:264-266`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/app.js#L264-L266) & optional `META-INF/services/reactor.blockhound.integration.BlockHoundIntegration` exclude in [`app/build.gradle.kts:371-377`](file:///E:/Antigravity/CamMonitor/app/build.gradle.kts#L371-L377). Also 3 pre-existing Kotlin compiler warnings in `ViewerModeScreen.kt:603,675,682` (always-true null check / unnecessary safe call on `targetCamera`).

---

### Recommended Fix Order
1. **Batch 1 (Concurrency/Lifecycle `P2-1`, `P2-2`, `P2-3`, `P2-4` + `P2-6` unit tests):** `ViewerPairingScreen.kt`, `SignalingClient.kt`, `WebRtcManager.kt`, `ViewerModeScreen.kt`, `CameraMonitorService.kt`.
2. **Batch 2 (Web Viewer `P3-1`, `P3-2` + bump `sw.js` to `v11`):** `docs/viewer/src/app.js`, `docs/viewer/src/signaling.js`, `docs/viewer/sw.js`.
3. **Batch 3 (Docs `P2-5`):** Sync `Specification.md` version (`2.0.1`), SW cache version, non-blank `RENAME` validation, and verified test counts.

---

## Phase 0 — Scope, Spec Baseline & Automated Precheck

### Repository & Baseline Inventory
- **Recent Commits Audited:**
  - `108f161` — `fix(webrtc,protocol): track active video output target and reject blank RENAME`
  - `bfaeb2a` — `docs(web-viewer): update test counts, SRI/SW notes, ADB reverse tip, and LNA troubleshooting in WEB_VIEWER_DEPLOY.md`
  - `8df417a` — `bump: version to 2.0.1`
  - `574aaff` — `docs(readme): document Android 17 Chrome Nearby devices and LNA requirement for Web Viewer`
  - `aef63e8` — `fix(web-viewer): show Android 17 Chrome Nearby devices instructions on LNA/ICE failure`
- **Precheck Script (`precheck.ps1`) Summary:**
  - `[1/6]` Git diff: `.gitignore` (`+3/-0`, untracked `code_review_internal/` ignored).
  - `[2/6]` Concurrency targets flagged for Phase 1 inspection: `MainActivity.kt:302`, `CameraPairingScreen.kt:119`, `ViewerPairingScreen.kt:87,433,444`, `ViewerModeScreen.kt:246`, `SignalingClient.kt:65,146,913`, `CameraMonitorService.kt:142`.
  - `[3/6]` Singleton hot flows catalogued across `WebRtcManager.kt`, `SignalingClient.kt`, `CameraMonitorService.kt`, `TorchManager.kt`, `CameraXVideoCapturer.kt`.
  - `[4/6]` Power/Manifest flags located (`CameraMonitorService.kt` dynamic `WifiLock`, `CameraModeScreen.kt` `FLAG_KEEP_SCREEN_ON`, `CameraPairingScreen.kt` `FLAG_SECURE`, `AndroidManifest.xml` `ACCESS_LOCAL_NETWORK` & `allowBackup="false"`).
  - `[5/6]` `node scripts/sync-web-config.mjs --check` → **OK**.
  - `[6/6]` `node --test docs/viewer/test/*.test.js` → **47/47 pass** (0 fail, 0 skipped).

---

## Phase 1 — Concurrency, Lifecycle & State Machine (`C1`–`C7`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **C1** | Detached Coroutines & Async Cleanup Races | **FAIL (P2)** | `ViewerModeScreen.kt:254`, `CameraPairingScreen.kt:125`, `ViewerPairingScreen.kt:93`, `CameraMonitorService.kt:817` properly use synchronous `stopListeningAsync()`. However, `ViewerPairingScreen.kt:433,444` unconditionally call `signalingClient.stopListening()` on pairing failure/timeout without checking `CameraMonitorService.isRunning`, killing an active background Camera FGS MQTT session. |
| **C2** | Singleton & Hot Flow Replay Leaks | **PASS** | `WebRtcManager.kt:595-596,955-958,966-968` resets `_connectionState`, `_peerConnectionState`, and `_remoteStreamFps`; `stopCameraCapture()` resets `videoOutputTarget` & `_streamFps` (`449-450`); `MainActivity.kt:412` keys `ViewerModeScreen` by `selectedCameraDeviceId`. Minor nit (`P3`): `closePeer()` (`922-961`) does not reset `_remoteStreamFps` on dual-role camera switch. |
| **C3** | Peer, Generation & Session ID (`sid`) Isolation | **WARN (P2)** | `WebRtcManager.kt:487-571` gates all `PeerConnection.Observer` callbacks by `pcGen`, and `ViewerModeScreen.kt:486-652` gates signaling/DataChannel/state flows by `peerId` + `attemptSid`/`activePeerGeneration`. **Gap:** Native-thread `SdpObserver` callbacks in `ViewerModeScreen.kt:539-568` and `CameraMonitorService.kt:642-702` do not verify generation/active scope before calling `drainRemoteIceCandidates(peerId)`, mutating Compose `connectionState`, or calling `offerDedupTracker.clearPeer(senderId)` (unconditional remove, unlike `recordAnswer`'s `===` check). Also `ViewerModeScreen.kt:672-680` (`FIRST_FRAME_FALLBACK_TIMEOUT_MS`) omits generation check. |
| **C4** | Mutex TOCTOU & Uncancellable Blocking | **FAIL (P2)** | `connectMutex` + `inFlightConnectJob` cancellation (`SignalingClient.kt:275,295,377-400,887`) cleanly aborts superseded 8s TLS attempts. **Defects:** (1) `SignalingClient.kt:758-766` (`awaitConnection`) writes `_isConnectedFlow.value = false` outside `connectMutex` (can clobber a concurrent live connection) and calls `startListening()`, which calls `lifecycleGate.beginStart()` and can resurrect MQTT if an outbound publish races with `stopListeningAsync()`. (2) `SignalingClient.kt:157-165`: `activeClient`, `clientGeneration`, `preferredBrokerHost`, `reconnectJob`, `rolloverJob` lack `@Volatile`/`AtomicReference` despite cross-thread reads/writes (Main/IO/Netty/Binder); `triggerReconnectLoop()` (`637`) can race and launch duplicate loops. |
| **C5** | Swallowed Failure Returns & Retry Storms | **WARN (P2)** | `ViewerModeScreen.kt:319-334` and `docs/viewer/src/webrtc.js:540-555,818-828` properly handle `false` broker returns and duplicate `ANSWER`s without retry storms. **Gap:** `ViewerPairingScreen.kt:341-354` sets `viewer_pairing_broker_failed` when `startListening()` returns `false`, then immediately overwrites it at line `354` (`viewer_pairing_authenticating`), hiding the error from the user. `CameraPairingScreen.kt:146` ignores `startListening()` return value (`P3`). |
| **C6** | Adversarial Timing Walkthrough (3 Scenarios) | **WARN (P2)** | Verified all 3 mandatory scenarios below. Core rapid camera-switch race (`Cam A → Back → Cam B`) is fixed by `SignalingLifecycleGate` + `key(selectedCameraDeviceId)`, with residual races traced back to `C1` (`ViewerPairingScreen` stop), `C3` (stale `SdpObserver`), and `C4` (`awaitConnection` resurrection). |
| **C7** | Hardware & Native Resource Disposal | **PASS** | `ViewerModeScreen.kt:824-832,1358-1374`, `CameraModeScreen.kt:162-173,370-378`, `ViewerPairingScreen.kt:95-113`, `CameraMonitorService.kt:802-822`, and Web Viewer `webrtc.js:459-492,1003-1015` / `app.js:548-573` cleanly release `SurfaceViewRenderer`, CameraX, audio tracks, WakeLock/WifiLock, `RTCPeerConnection`, `RTCDataChannel`, mic tracks, and timers. |

### Phase 1 Mandatory Adversarial Timing Walkthrough (`C6`)
1. **Scenario (a) — Connect Cam A → tap Back mid-connect → tap Cam B (`<200ms`):**
   - `t=0ms`: `ViewerModeScreen(camA)` calls `startListening(camA.broker)` → `epoch=1, wanted=true`, enters `connectMutex`, assigns `inFlightConnectJob = job1`.
   - `t=80ms`: User taps Back → `exitViewer()` synchronously runs `webRtcManager.closeAll()` (resets `_peerConnectionState` to `NEW`) and `signalingClient.stopListeningAsync()` (`epoch=2, wanted=false`, cancels `job1`, enqueues `disconnectIfEpochCurrent(2)`).
   - `t=150ms`: User taps Cam B → `MainActivity.kt:412` `key(selectedCameraDeviceId)` mounts fresh `ViewerModeScreen(camB)` → `startListening(camB.broker)` bumps `epoch=3, wanted=true`. Stale `disconnectIfEpochCurrent(2)` checks `shouldExecuteDisconnect(2) == false` and is skipped.
   - **Residual race:** An uncancelled outbound `sendPairedMessage` coroutine from Cam A reaching `SignalingClient.kt:762` (`awaitConnection`) could call `startListening()` and flip `wanted=true` during the gap between `t=80ms` and `t=150ms` (see `C4`).
2. **Scenario (b) — Rapid manual Retry / double-tap / Wi-Fi drop & restore:**
   - Double-tap Retry increments `reconnectTrigger` twice → Compose cancels prior `LaunchedEffect` (`countdownJob`, `retryJob`), `closePeer()` bumps `pcGen`, and new attempt gets fresh `attemptSid`.
   - Wi-Fi drop sets `Disconnected` + 3s retry timer; if Wi-Fi returns at `t=1s`, `isConnectedFlow` triggers `reconnectTrigger++`, immediately setting `connectionState = Connecting`, so the 3s timer checks `connectionState is Disconnected == false` and exits without double-retry.
   - **Residual race:** Manual Retry coinciding with attempt #1's native `pc1.setRemoteDescription(Answer1).onSetSuccess()` can call `drainRemoteIceCandidates(cam)` on attempt #2's `pc2` before Answer #2 arrives (see `C3`).
3. **Scenario (c) — Activity recreate / backgrounding while `CameraMonitorService.isRunning == true`:**
   - `MainActivity.onDestroy()` (`123`) skips `AppLogger.markCleanShutdown()` when `CameraMonitorService.isRunning` or `!isFinishing`.
   - `CameraModeScreen.onDispose()` (`162-173`) unbinds and releases `SurfaceViewRenderer` without stopping `CameraMonitorService`. Re-binding calls `startStreaming()`, which respects `isStreamingActive` and `PAUSED_INACTIVITY` (`334-342`).
   - **Defect found:** If the user navigates to `ViewerPairingScreen` while `CameraMonitorService.isRunning == true` and pairing fails or times out, `ViewerPairingScreen.kt:433,444` calls `signalingClient.stopListening()` and kills the active Camera FGS MQTT session (see `C1`).

---

## Phase 2 — Security, Cryptography & Protocol v2 (`S1`–`S9`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **S1** | Protocol v2 Strictness & Metadata Privacy | **PASS** | `Models.kt:200`, `SecurityRepository.kt:805`, `signaling.js:120` strictly enforce `v == 2` with zero v1 fallback. Outer envelopes (`Models.kt:175-194`, `crypto.js:588-596`) omit `senderId`/`recipientId`. Opaque random clientIds (`c-<16hex>`, `SignalingClient.kt:429`, `signaling.js:755`) and daily-rotating HMAC-SHA256 topics (`ProtocolV2.kt:90-110`, `crypto.js:360-382`) hide all device UUIDs from public brokers. |
| **S2** | Key Custody, Non-Extractability & Log Hygiene | **PASS** | Android: `AndroidKeyStore` P-256 (`DIGEST_SHA256` only, `CryptoUtils.kt:126-132`) on API 31+, fail-closed `InMemorySharedPreferences` fallback on storage corruption (`SecurityRepository.kt:166-204`), `android:allowBackup="false"` (`AndroidManifest.xml:28`) + `data_extraction_rules.xml` excluding `sharedpref` & `logs/`. Web: non-extractable `CryptoKey` handles (`crypto.js:130-170`, zeroes PKCS#8 buffer) with fail-closed ephemeral fallback (`storage.js:251-260`). Log grep confirmed zero OTPs, keys, or SDP bodies logged. |
| **S3** | Directional ECDH, HKDF & AES-256-GCM AAD | **PASS** | Standard RFC 5869 HKDF-SHA256 (`CryptoUtils.kt:221-305`, `crypto.js:212-326`) with separate salts/infos (`OTP_REQ`, `OTP_CONFIRM`, `OTP_TOPIC`, `ECDH_TOPIC`, directional `CamMonitor-v2-E2EE|<sender>|<recipient>`). Fresh 12-byte IV, strict 12B IV / 16B tag checks (`CryptoUtils.kt:431`, `crypto.js:413`), canonical `|`-delimited AAD (`ProtocolV2.kt:114-154`), and constant-time `pkHash` compare (`ProtocolV2.kt:61-66`, `crypto.js:108-117`). |
| **S4** | Anti-Replay, Clock Skew & DoS Caps | **PASS** | `±120s` window (`SecurityRepository.kt:808-809`, `signaling.js:325,407`), fail-closed `2,000` nonce cap with rollback on GCM/ECDSA/parse failure (`SecurityRepository.kt:655-836`, `signaling.js:250-473`), per-peer `PeerRateLimiter` (`RateLimiter.kt`, `signaling.js`), `64 KB`/`16 KB`/`4 KB` caps, `Channel(128, DROP_OLDEST)` + 2 workers (`SignalingClient.kt:176-188`), `200` ICE cap, SDP structural validation (`ProtocolV2.kt:178-197`, `webrtc.js:180-202`), Offer HWM, and non-blank `RENAME` + numeric/enum bounds (`Models.kt:535-580`, `webrtc.js:97-146`). Minor nit (`P3`): Web `setActivePairingContext` (`signaling.js:262-269`) does not reset `rateLimiter` `"pairing:confirm"` bucket on fresh pairing start (unlike Android `SignalingClient.kt:567`). |
| **S5** | Pairing, QR Anti-Screenshot & Key Pinning | **PASS** | `FLAG_SECURE` enforced on `CameraPairingScreen.kt:91-96`; 5-min OTP TTL (`SecurityRepository.kt:144,437`); strict single-use `confirmedDeviceId` lock (`CameraPairingScreen.kt:160-169`); Public Key Immutability Guard (`ViewerPairingScreen.kt:379-385`, `pairing.js:172-180`); `pkHash` + ECDSA PoP verified (`SecurityRepository.kt:715-799`, `signaling.js:447-473`); `#pair=` scrubbed via `history.replaceState` (`app.js:919`, `pairing.js:78-91`). |
| **S6** | Transport & Broker Allowlist | **PASS** | TLS/WSS only (`8883`/`8884`), strict broker allowlist canonicalization (`SignalingClient.kt:195-205`, `signaling.js:68-91`), IPv4-first SNI hostname preservation + `HttpsURLConnection.getDefaultHostnameVerifier()` (`SignalingClient.kt:221-224,432-436`). Zero cleartext endpoints. |
| **S7** | Web Viewer Hardening (CSP, SRI, XSS) | **WARN (P3)** | `docs/viewer/index.html:10-12,177-178` enforces strict CSP (zero `'unsafe-inline'`, explicit WSS `connect-src`), `referrer="no-referrer"`, vendored `mqtt@5.16.1` & `jsQR@1.4.0` with SHA-384 SRI matching `vendor/VERSIONS.txt`. Zero `innerHTML` sinks in `docs/viewer/src/` (uses `createElement` + `textContent`). **Minor defect (`P3`):** `docs/viewer/src/app.js:517-520` assigns `activeCamera.name = cmd.name` (unsanitized) after `webrtc.js:388` already sanitized it and invoked `onCameraUpdate({ name: sanitized })`, letting control chars / >32-char strings bypass truncation in the live HUD until reload (no XSS since `textContent` is used). |
| **S8** | Android Manifest, IPC & Update Checker | **PASS** | `CameraMonitorService` and `FileProvider` are `android:exported="false"` (`AndroidManifest.xml:51,58`); `file_paths.xml:3` scoped strictly to `files-path` `logs/`; `MainActivity.onNewIntent` (`134-140`) safely checks only `ACTION_SHOW_UPDATE`; `ReleaseChecker.kt:24-50,99-115` enforces `https://github.com/<owner>/<repo>` + traversal rejection + `256 KB` cap. Minor nit (`P3`): `ReleaseChecker.kt:128` leaves default `instanceFollowRedirects = true` on `checkLatestRelease`. |
| **S9** | R8 / ProGuard & Release Integrity | **PASS** | `app/build.gradle.kts:348-358` enables `isMinifyEnabled = true` and `isShrinkResources = true`; `app/proguard-rules.pro` scopes keep rules to `org.webrtc.**`, `io.netty.**`, `org.jctools.**`, `com.hivemq.client.**`, `io.reactivex.**` volatile fields, and `ReleaseCheckWorker` without overly broad app wildcards. |

---

## Phase 3 — Platform, TargetSDK, Browser & Media/Power (`P1`–`P6`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **P1** | Android TargetSDK (37) & MinSDK (28) Compliance | **PASS** | `app/build.gradle.kts:320-325` (`compileSdk=37`, `targetSdk=37`, `minSdk=28`). `AndroidManifest.xml:17,20-23,52` declares `ACCESS_LOCAL_NETWORK`, `POST_NOTIFICATIONS`, and `camera|microphone` FGS types; `CameraMonitorService.kt:310-318` gates FGS types across API 28/29/30+; `MainActivity.kt:106` enables Edge-to-Edge (`safeDrawingPadding`); `SecurityRepository.kt:276` & `AudioRoutingManager.kt:18,50,104` properly gate API 31+ APIs with API 28–30 fallbacks. |
| **P2** | Permission UX & OS Label Accuracy | **PASS** | `MainActivity.kt:191-235,360-372,447-507` requests `ACCESS_LOCAL_NETWORK` for PA & PB and allows Viewer WAN fallback when permanently denied (`228,362`). `ViewerModeScreen.kt:1273-1320` detects denied `ACCESS_LOCAL_NETWORK` on `FAILED` with direct Settings recovery. All 4 Android `strings.xml` files (`lines 121,233`) and `docs/viewer/src/i18n.js` (`75,168,261,354`) use the real Android 17 OS permission labels (`Nearby devices` / `鄰近裝置` / `附近设备` / `付近のデバイス`). |
| **P3** | Browser Compatibility (Chrome LNA, iOS Safari, PWA) | **PASS** | Chrome 145+ LNA queried & private LAN candidates filtered when denied (`webrtc.js:204-225,530-537`); Android Chrome shows Nearby devices + Site Settings guidance (`app.js:258-267`). Muted autoplay fallback (`app.js:487-495`), iOS Safari 7-day storage banner (`ui.js:45-60`), `onMicAcquired` `video.play()` resume (`app.js:535-538`), and `docs/viewer/sw.js:1` bumped to `cammonitor-viewer-v10` with network-first code / cache-first vendor strategy. Minor nit (`P3`): `app.js:264-266` shows `viewer_lna_android_desc` for all `SYMMETRIC_NAT` failures on Android browsers (even Android < 17). |
| **P4** | Power, Thermal & WakeLock Gotchas | **PASS** | **Gotcha #1:** `BlackScreenUnlockPolicy.kt:36` & `CameraModeScreen.kt:218-232` hold `FLAG_KEEP_SCREEN_ON` only when `!isLocked` and clear it when `isLocked == true` and on dispose. **Gotcha #2:** `CameraMonitorService.kt:270-299,380,387,402,815` acquires `WifiLock` only when `activeViewersCount > 0` and releases at `0` / stop / destroy. Zero per-frame logs inside `CameraXVideoCapturer.kt:282-312`; `NO_VIEWER_PAUSE_MS` (`15s`) stops camera sensor during standby (`CameraMonitorService.kt:480-496`). |
| **P5** | CameraX Sensor & WebRTC Media Pipeline | **PASS** | `CameraXVideoCapturer.kt:379-393` maps resolutions in sensor landscape coordinates (`maxOf x minOf`, `CLOSEST_LOWER_THEN_HIGHER`, 16:9); OpenGL texture-matrix rotation (`282-308`); `WebRtcManager.kt:23-92,286-338` preserves active `VideoOutputTarget` across Day ↔ Night `onFpsDetermined` rebinds. Strict Unified Plan transceiver order (`video recvonly → audio sendrecv → DataChannel`) on Android (`ViewerModeScreen.kt:370-389`) and Web (`webrtc.js:579-582`). PTT ducks audio & restores in `finally` (`ViewerModeScreen.kt:1085-1107`, `webrtc.js:907-971`, `AudioRoutingManager.kt:92-114`). |
| **P6** | Upgrade & Data Migration Safety | **PASS** | `SecurityRepository.kt:293-344` cleanly migrates `v1 → v2` (wipes legacy pairings/HWMs/history, rotates UUID + keypair, preserves custom name); `storage.js:41-64` upgrades IndexedDB `DB_VERSION=2` wiping v1 identity/cameras while retaining settings; `app/build.gradle.kts:275-316` enforces monotonic `versionCode` (`2.0.1` → `200000199`). |

---

## Phase 4 — i18n, Config Parity & Documentation Sync (`I1`–`I5`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **I1** | Android 4-Locale String Parity | **PASS** | `values`, `values-b+zh+Hant`, `values-b+zh+Hans`, `values-ja` each contain exactly **220** `<string>` entries with 100% key and positional placeholder parity verified by `LocaleResourcesTest.kt`. Default `values/strings.xml` stays English. |
| **I2** | Web Viewer 4-Locale Parity | **PASS** | `docs/viewer/src/i18n.js` has 100% key and `{placeholder}` parity across `en`, `zh-Hant`, `zh-Hans`, `ja` (verified by `docs/viewer/test/ui-i18n.test.js`). |
| **I3** | Shared Config Parity | **PASS** | `node scripts/sync-web-config.mjs --check` returned OK (`docs/viewer/src/config.js` and `docs/viewer/index.html` CSP match `cammonitor.config.json`), and `AppConfigParityTest.kt` checks Android generated `AppConfig`. |
| **I4** | Spec & Multilingual README Sync | **WARN (P2)** | `README.md`, `README_TW.md`, `README_JA.md`, and `WEB_VIEWER_DEPLOY.md` are aligned on Protocol v2, Android 17 `Nearby devices`, and Chrome LNA. **Drift in `Specification.md`:** (1) lines `12,635` still list `2.0.0` (`200000099`) instead of `2.0.1` (`200000199`); (2) lines `998,1006` still list `cammonitor-viewer-v7` instead of `cammonitor-viewer-v10`; (3) lines `1008-1009` list `45` Web / `195` JVM tests (`33` suites) instead of `47` / `206` (`34` suites); (4) line `206` does not yet note non-blank `RENAME` rejection from `108f161`. |
| **I5** | Version, Service Worker & Contributor Metadata | **PASS** | `app/build.gradle.kts:275` is `2.0.1` (`200000199`); `docs/viewer/sw.js:1` is `cammonitor-viewer-v10`; `AboutScreen.kt:81-100` `CONTRIBUTORS` (`samlu`, `OWWhale`, `Ikko Eltociear Ashimine`) matches `git log --format='%aN <%aE>' | sort -u`. |

---

## Phase 5 — Automated Tests, R8 Release Build & Coverage Audit (`T1`–`T5`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **T1** | Android JVM Unit Tests | **PASS** | `.\gradlew.bat testDebugUnitTest` (executed with `--rerun-tasks` on HEAD `108f161` and re-verified here): **206/206 pass** across **34 suites** (`0` failures, `0` errors, `0` skipped). |
| **T2** | Web Viewer Tests & Config Sync | **PASS** | `node scripts/sync-web-config.mjs --check` → OK; `node --test docs/viewer/test/*.test.js` → **47/47 pass** (`0` fail, `0` skipped, `1.12s`). |
| **T3** | Release R8 Build & Lint | **PASS** | `.\gradlew.bat assembleRelease` → **BUILD SUCCESSFUL** (`minifyReleaseWithR8` + `lintVitalRelease` clean; `Camonitor-v2.0.1-20261213_125259.apk`, `49.17 MB`). One benign R8 note for optional Netty `META-INF/services/reactor.blockhound.integration.BlockHoundIntegration` (`packaging.resources.excludes` can silence if desired). |
| **T4** | Regression Test Gap Audit | **WARN (P2)** | Wave A (`108f161`) has direct unit tests (`VideoOutputTargetTest.kt`, `ModelSerializationTest.kt`, `webrtc.test.js`). **Uncovered edge cases identified by this audit:** (1) `ViewerPairingScreen` failure/timeout preserving active `CameraMonitorService` MQTT (`C1`); (2) `SignalingClient.awaitConnection()` racing with `stopListeningAsync()` or concurrent connect (`C4`); (3) `OfferDeduplicationTracker` session-scoped `clearPeer` on stale `SdpObserver` failure (`C3`); (4) Web Viewer `RENAME` live HUD sanitization (`S7`) & `pairing:confirm` rate-limit reset (`S4`). |
| **T5** | Live Device Verification | **N/A** | Read-only code review pass (`adb devices` detected `192.168.100.107:5555`; no APK install or device state mutation executed). |

---

## Remediation Status (`2026-12-13` Post-Review Fixes)

All `P2` findings (`P2-1`–`P2-6`) and targeted `P3` items (`P3-1`–`P3-5`) have been implemented and verified:

- **`P2-1` / `P2-4`:** [`ViewerPairingScreen.kt`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/pairing/ViewerPairingScreen.kt) — preserves active `CameraMonitorService` MQTT via `refreshSubscriptions()` on failure/timeout (`stopListeningAsync()` otherwise) and keeps `viewer_pairing_broker_failed` visible until a `sendPairRequest()` succeeds.
- **`P2-2`:** [`SignalingClient.kt`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/signaling/SignalingClient.kt) — hardened `awaitConnection()` & `publishEnvelope()` to check `lifecycleGate` without clobbering `_isConnectedFlow` outside `connectMutex` or resurrecting MQTT after `stopListeningAsync()`; added `@Volatile` / `AtomicLong` / `AtomicReference` + `jobLock` on cross-thread fields and reconnect/rollover jobs.
- **`P2-3` / `P3-3` / `P3-5`:** [`WebRtcManager.kt`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/webrtc/WebRtcManager.kt), [`ViewerModeScreen.kt`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/viewer/ViewerModeScreen.kt), [`CameraMonitorService.kt`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/service/CameraMonitorService.kt) — generation-gated `drainRemoteIceCandidates()` and native-thread `SdpObserver` callbacks, dispatched `connectionState` update to Main scope, added session-scoped `OfferDeduplicationTracker.clearPeer(senderId, session)`, reset `_remoteStreamFps` in `closePeer()`, generation-gated `FIRST_FRAME_FALLBACK_TIMEOUT_MS`, and eliminated all 3 Kotlin compiler warnings in `ViewerModeScreen.kt`.
- **`P3-1` / `P3-2`:** [`webrtc.js`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/webrtc.js), [`app.js`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/app.js), [`signaling.js`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/signaling.js), [`sw.js`](file:///E:/Antigravity/CamMonitor/docs/viewer/sw.js) — passed sanitized `RENAME` name to `onCommand`, removed raw overwrite in `app.js`, added `rateLimiter.remove("pairing:confirm")` in `setActivePairingContext()`, bumped `sw.js` to `cammonitor-viewer-v11`.
- **`P3-4` / `P3-5`:** [`ReleaseChecker.kt`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/update/ReleaseChecker.kt) (`instanceFollowRedirects = false` + HTTPS `api.github.com` redirect allowlist) and [`app/build.gradle.kts`](file:///E:/Antigravity/CamMonitor/app/build.gradle.kts) (excluded optional BlockHound service metadata).
- **`P2-5` / `P2-6`:** Synced [`Specification.md`](file:///E:/Antigravity/CamMonitor/Specification.md) and added regression tests in `OfferDeduplicationTest.kt`, `SignalingStateTest.kt`, `ReleaseCheckerTest.kt`, `webrtc.test.js`, and `signaling.test.js`.
- **Post-Fix Verification:** `sync-web-config` OK · Web Viewer **48/48 pass** · Android JVM **208/208 pass** (34 suites) · `assembleRelease` **BUILD SUCCESSFUL** (`Camonitor-v2.0.1-20261213_130333.apk`, `49.17 MB`).
