# CamMonitor Code Review Report — 2027-01-02

## Executive Summary & Verdict

- **Overall Verdict:** **RESOLVED — PASS** *(originally `CHANGES REQUESTED` at `8fa5725`; all `P1`, `P2` except release version bump `P2-5`, and `P3` findings fixed in `e2deb05` and renamed to `FollowMode` in `114f42c`)*
- **Scope:** Full 7-phase `AGENTS.md` audit of all **67 files / 9 commits (`2.0.3..HEAD` @ `8fa5725`)**, focusing on **FollowMode (Android Phase 1 + Web Viewer Phase 2)** alongside Settings, OM7 Gimbal control, Web SW auto-update, and README disclaimers.
- **Automated Baseline:** Android JVM **`257/257` PASS** (`41` suites, `--rerun-tasks`), Web Viewer **`71/71` PASS**, `sync-web-config --check` **OK**, R8 Release APK (`47.87 MB`) **BUILD SUCCESSFUL**.
- **Security & Protocol v2 Posture:** Zero `P0` issues and zero security/crypto/power regressions across `2.0.3..HEAD`.
- **Blocking Reason for `CHANGES REQUESTED`:** **2× `P1` concurrency & native-resource bugs** in Android `FollowModeController.kt` (native WebRTC `I420Buffer` leak on `dispose()` cancelling `scope` mid-frame, and a superseded `initJob` cancelling a newer epoch's `tickJob`), neither caught because `FollowModeController` currently has no JVM tests.

### 32-Check Scorecard

| Phase | Domain | Checks | PASS | FAIL | WARN | N/A |
|---|---|---:|---:|---:|---:|---:|
| **Phase 1** | Concurrency, Lifecycle & State Machine (`C1`–`C7`) | 7 | 2 | 4 | 1 | 0 |
| **Phase 2** | Security, Cryptography & Protocol v2 (`S1`–`S9`) | 9 | 8 | 0 | 1 | 0 |
| **Phase 3** | Platform, TargetSDK, Browser & Media/Power (`P1`–`P6`) | 6 | 4 | 0 | 2 | 0 |
| **Phase 4** | i18n, Config Parity & Documentation Sync (`I1`–`I5`) | 5 | 3 | 0 | 2 | 0 |
| **Phase 5** | Automated Tests, R8 Release Build & Coverage (`T1`–`T5`) | 5 | 3 | 0 | 1 | 1 |
| **Total** | **All Checklist Items** | **32** | **20** | **4** | **7** | **1** |

*(All 4 `FAIL` rows in Phase 1 trace directly to the 2× `P1` defects in `FollowModeController.kt`.)*

---

## Severity-Ranked Findings & Concrete Fixes

### P0 — Blocker
*None.*

### P1 — High (Fix Before Release)

1. **[P1-1] Native `I420Buffer` leak when `FollowModeController.dispose()` cancels `scope` mid-frame** (`C1`, `C6`, `C7`)
   - **Location:** `app/src/main/java/com/a0soft/gphone/camonitor/data/tracking/FollowModeController.kt:185-205, 261-269`
   - **Root Cause:** `onVideoFrame()` calls `frame.buffer.toI420()` on the EGL thread and relies on `scope.launch { ... finally { i420.release(); isProcessing.set(false) } }`. If `dispose()` runs `scope.cancel()` on `workerDispatcher` between `L191` and `L202`, `scope.launch` returns an immediately cancelled `Job` without ever entering `try`/`finally`, leaking the native `I420Buffer`.
   - **Concrete Fix:**
     ```kotlin
     val released = AtomicBoolean(false)
     fun releaseOnce() {
         if (released.compareAndSet(false, true)) {
             runCatching { i420.release() }
             isProcessing.set(false)
         }
     }
     val job = scope.launch {
         try {
             // existing YUV -> ARGB -> detect logic
         } catch (t: Throwable) {
             AppLogger.w(TAG, "FollowMode frame processing error: ${t.message}")
         } finally {
             releaseOnce()
         }
     }
     job.invokeOnCompletion { releaseOnce() }
     ```

2. **[P1-2] Superseded `initJob` cancels a newer epoch's `tickJob`** (`C4`, `C6`)
   - **Location:** `app/src/main/java/com/a0soft/gphone/camonitor/data/tracking/FollowModeController.kt:98-115`
   - **Root Cause:** After `synchronized(stateLock)`, `if (loaded != null && epoch == sessionEpoch) { ... } else { stopTickLoop() }` runs `stopTickLoop()` whenever `epoch != sessionEpoch`. Rapidly toggling FollowMode ON → OFF → ON during `INITIALIZING` lets epoch 1's finishing `initJob` cancel epoch 3's active 250 ms tick loop, permanently disabling `300 ms` lost-stop, `3 s` auto-untrack, and `15 s` GoHome/Recenter ticks for the session.
   - **Concrete Fix:** Guard `initJob`/`tickJob` inside `synchronized(stateLock)` and stop the tick loop **only** when the *current* epoch failed initialization:
     ```kotlin
     var shouldStopTicks = false
     val postInitCommands = synchronized(stateLock) {
         if (epoch != sessionEpoch || stateMachine.uiState.phase != FollowModePhase.INITIALIZING) {
             emptyList()
         } else if (loaded != null) {
             isSamplingActive = true
             stateMachine.onDetectorReady(clockMs())
         } else {
             isSamplingActive = false
             shouldStopTicks = true
             stateMachine.onDetectorFailed(clockMs())
         }.also { publishStateLocked() }
     }
     if (shouldStopTicks) {
         synchronized(stateLock) {
             if (epoch == sessionEpoch) stopTickLoopLocked()
         }
     }
     ```

### P2 — Medium

3. **[P2-1] Unsynchronized `stateMachine.uiState` reads outside `stateLock` & uncancelled `initJob` on `!available`** (`C4`)
   - **Location:** `app/src/main/java/com/a0soft/gphone/camonitor/data/tracking/FollowModeController.kt:75, 132-145`
   - **Fix:** Capture `val shouldStart` / `val turnedOff` inside `synchronized(stateLock)` (don't re-read `stateMachine.uiState.phase` after exiting the lock), and cancel `initJob` when `onGimbalStatus` transitions to `OFF` (also only bump `sessionEpoch++` when `wasActive`).

4. **[P2-2] Missing `FollowModeControllerTest` JVM unit tests & Android `FollowModeStateMachineTest` edge cases** (`T4`)
   - **Location:** `app/src/test/java/com/a0soft/gphone/camonitor/tracking/`
   - **Fix:** Add `FollowModeControllerTest.kt` (using injectable `detectorFactory` and `clockMs`) covering: (a) rapid `turnOn` → `turnOff` → `turnOn` during slow detector init verifies `tickJob` stays alive for the new epoch; (b) `onVideoFrame` + concurrent `dispose()` guarantees `I420Buffer.release()` is called; (c) `!available` during `INITIALIZING` cancels cleanly. Mirror Web's `onDetectorFailed` and `PAUSED` expiry tests into `FollowModeStateMachineTest.kt`.

5. **[P2-3] Web Viewer missing `<video>` `resize` listener misaligns FollowMode canvas on mid-stream orientation/resolution changes** (`P3`)
   - **Location:** `docs/viewer/src/app.js:1747-1750`
   - **Fix:** Add `video.addEventListener("resize", syncVideoLayout);` next to `loadedmetadata`.

6. **[P2-4] Web Viewer `startFollowMode()` downloads ~15 MB MediaPipe even when OM7 is offline or asleep** (`C5`)
   - **Location:** `docs/viewer/src/app.js:625-635, 840-845`
   - **Fix:** Match Android (`ViewerModeScreen.kt:1388-1402`): dim `#ctrl-follow-mode-btn` when `s.state !== "CONNECTED" || s.asleep`, and on click show a transient `gimbal_status_offline` / `gimbal_status_asleep` pill instead of fetching MediaPipe WASM.

7. **[P2-5] `appVersionName` still `"2.0.3"` (`versionCode = 200000399`) ahead of next release** (`P6`, `I5`)
   - **Location:** `app/build.gradle.kts:275`, `Specification.md:12`
   - **Fix:** Bump `appVersionName` (e.g., `"2.1.0"`) and update `Specification.md` before tagging/releasing.

### P3 — Low / Nit

8. **[P3-1] Missing `.gitattributes` LF pin for `docs/viewer/vendor/**` causes Windows CRLF SHA-256 drift** (`S7`, `T4`)
   - **Location:** `.gitattributes` (missing), `docs/viewer/vendor/VERSIONS.txt`, `docs/viewer/test/config.test.js`
   - **Fix:** Add `docs/viewer/vendor/** -text` to `.gitattributes` and assert the binary `.tflite`/`.wasm` SHA-256 hashes from `VERSIONS.txt` in `config.test.js`.
9. **[P3-2] Kotlin compiler warnings in new FollowMode files** (`T3`)
   - **Location:** `FollowModeController.kt:270, 306` (unused `runCatching` return value); `FollowModeStateMachine.kt:264` (redundant `else` in exhaustive `when`).
10. **[P3-3] Main-thread `disconnectSync(500 ms)` on `CameraMonitorService` stop** (`C4`)
    - **Location:** `Om7GimbalManager.kt:480`, `CameraMonitorService.kt:436, 874`. Bounded to 500 ms (safe vs 5 s ANR), but moving to a bounded IO helper avoids a stop-time UI hitch if BLE stalls.
11. **[P3-4] Uncapped 8 Hz error logging if Web `followModeDetector.detect()` throws repeatedly** (`C5`)
    - **Location:** `docs/viewer/src/app.js:833`. Throttle repeated errors or turn off FollowMode after N consecutive failures.
12. **[P3-5] Duplicate `.ctrl-btn.dimmed` CSS selector** (`P3`)
    - **Location:** `docs/viewer/styles.css:898-900, 1201-1203`. Remove duplicate at `L1201-1203`.
13. **[P3-6] Minor docs/disposal nits** (`C7`, `I4`)
    - `Specification.md:65-120`: add `data/gimbal/*`, `ui/gimbal/GimbalThumbstick.kt`, `ui/settings/GimbalSettingsScreen.kt`, `ui/common/TooltipIconButton.kt` to Section 1.2 tree.
    - `ViewerModeScreen.kt:1710`: prefer `DisposableEffect(followModeController)` over `DisposableEffect(Unit)`.
    - `README*.md`: clarify "No On-Device Object / Motion Detection" under *Design Philosophy* applies to 24/7 Camera-side (`PA`) detection.

---

## Recommended Fix Order
1. **Fix `P1-1`, `P1-2`, `P2-1`, and `P3-2`** in `FollowModeController.kt` + `FollowModeStateMachine.kt`, then add **`P2-2`** (`FollowModeControllerTest.kt` + extra `FollowModeStateMachineTest.kt` cases) and run `.\gradlew.bat testDebugUnitTest`.
2. **Fix `P2-3`, `P2-4`, `P3-4`, `P3-5`** in `docs/viewer/src/app.js` + `styles.css` (+ bump `sw.js` to `v22`), add **`P3-1`** (`.gitattributes` + binary hash test in `config.test.js`), and run `node --test docs/viewer/test/*.test.js`.
3. **Sync `P3-6`** (`Specification.md` tree + README wording) and **`P2-5`** (`appVersionName` bump when ready to cut release `2.1.0`), followed by `.\gradlew.bat assembleRelease`.

---

## Phase 0 — Scope, Spec Baseline & Automated Precheck

### Review Scope
- **Baseline Tag:** `2.0.3`
- **Target Ref:** `HEAD` (`8fa5725`, branch `main`, clean working tree)
- **Focus:** FollowMode (Android Phase 1 + Web Viewer Phase 2) plus all source, resource, config, build, and doc changes since tag `2.0.3` (Settings screen, OM7 Gimbal control, Web SW auto-update, FollowMode, README disclaimers).
- **Authoritative Spec Reviewed:** `Specification.md` (Sections 1, 10, 11) and `AGENTS.md`.

### Commit Inventory (`2.0.3..HEAD` — 9 commits, 67 files, +30,448 / -266)
1. `80d71b6` — docs: lead README with spare-phone, no-fee, no-cloud opening line (EN/TW/JA)
2. `7b29a66` — feat(settings): add Settings screen for Android and Web Viewer
3. `bda689f` — feat(om7): add DJI Osmo Mobile 7 remote gimbal control
4. `d178556` — fix(web): auto-update Service Worker and bypass stale HTTP cache
5. `ec66dd8` — fix(gimbal): strengthen center-hold haptic feedback and add visual pulse
6. `c357ac3` — feat(follow-mode): add viewer-side MediaPipe FollowMode (Android + Web)
7. `8eeaf9b` — fix(web): allow 'self' in CSP connect-src for MediaPipe FollowMode
8. `3b1b07d` — test(web): expand FollowMode edge-case unit tests
9. `8fa5725` — docs: add Legal Notices and Disclaimer of Liability to READMEs

### Changed Files Inventory (Grouped)
- **Android FollowMode (New/Modified):** `FollowModeModels.kt`, `FollowModeTracker.kt`, `FollowModeServoController.kt`, `FollowModeStateMachine.kt`, `FollowModeYuvConverter.kt`, `MediaPipeObjectDetector.kt`, `FollowModeController.kt`, `FollowModeOverlay.kt`, `TooltipIconButton.kt`, `assets/models/efficientdet_lite0_int8.tflite`.
- **Android OM7 Gimbal & Settings (New/Modified):** `Om7GimbalManager.kt`, `Om7GimbalPrefs.kt`, `GimbalThumbstick.kt`, `GimbalSettingsScreen.kt`, `SettingsScreen.kt`, `LocaleHelper.kt`, `CamMonitorApp.kt`, `MainActivity.kt`, `HomeScreen.kt`, `CameraModeScreen.kt`, `ViewerModeScreen.kt`, `CameraMonitorService.kt`, `WebRtcManager.kt`, `Models.kt`.
- **Android Build, Manifest, ProGuard & Resources:** `app/build.gradle.kts`, `gradle/libs.versions.toml`, `app/proguard-rules.pro`, `app/src/main/AndroidManifest.xml`, 4× `strings.xml`.
- **Android Tests:** `FollowModeTrackerTest.kt`, `FollowModeServoControllerTest.kt`, `FollowModeStateMachineTest.kt`, `FollowModeYuvConverterTest.kt`, `ControlCommandGimbalTest.kt`, `Om7GimbalManagerTest.kt`, `SettingsLogicTest.kt`.
- **Web Viewer & Config Sync:** `docs/viewer/index.html`, `styles.css`, `sw.js`, `src/{app,i18n,tracker,ui,webrtc}.js`, `vendor/VERSIONS.txt`, `vendor/mediapipe/*`, `scripts/sync-web-config.mjs`, `docs/viewer/test/{config,tracker,ui-i18n,webrtc}.test.js`.
- **Docs:** `AGENTS.md`, `Specification.md`, `README.md`, `README_TW.md`, `README_JA.md`, `code_review/{OM7Ctrl_20270101,CodeReview_20270101,FollowMode_20270102}.md`.

### Automated Precheck Scan Summary (`precheck.ps1`)
- **Working Tree:** Clean (`git status --short` empty).
- **Detached Coroutine / Scope Hits Flagged for Phase 1 Audit:**
  - `MainActivity.kt:346` (`CoroutineScope(Dispatchers.IO).launch`)
  - `ViewerModeScreen.kt:340` (`CoroutineScope(SupervisorJob() + Dispatchers.IO).launch`)
  - `FollowModeController.kt:40` (`CoroutineScope(SupervisorJob() + workerDispatcher)`)
  - `Om7GimbalManager.kt:78` (`CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`)
  - `CameraPairingScreen.kt:119`, `ViewerPairingScreen.kt:87` (pre-existing, unchanged since `2.0.3`)
- **Singleton / StateFlow Hits Flagged for Phase 1 Audit:** `FollowModeController._uiState`, `Om7GimbalManager.{_uiState, _attitude, _statusBroadcastSignal}`, `WebRtcManager.{_connectionState, _peerConnectionState, _remoteStreamFps, _dataChannelCommands}`.
- **Power & Manifest Hits:** `FLAG_KEEP_SCREEN_ON` cleared on lock (`CameraModeScreen.kt:225-233`), dynamic `WifiLock` (`CameraMonitorService.kt:397-419, 883`), `allowBackup="false"`, `ACCESS_LOCAL_NETWORK` declared (`AndroidManifest.xml:22`).
- **Web Config Sync:** `[sync-web-config] OK`.
- **Web Viewer Tests:** `71/71` passing (`0` fail).

---

## Phase 1 — Concurrency, Lifecycle & State Machine (`C1`–`C7`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **C1** | **Detached Coroutines & Async Cleanup Races** | **FAIL (P1)** | `ViewerModeScreen.kt:338-348` properly calls `signalingClient.stopListeningAsync()` synchronously when `!CameraMonitorService.isRunning` (only detaching `refreshSubscriptions()` when FGS is running). `MainActivity.kt:346` only detaches `refreshSubscriptions()` on unpair. **Defect (`P1`):** `FollowModeController.kt:190-204` allocates native `i420 = frame.buffer.toI420()` on the EGL thread, then calls `scope.launch { ... finally { i420.release(); isProcessing.set(false) } }`. If `dispose()` (`L261-269`) cancels `scope` between `L191` and `L202`, `scope.launch` silently drops the coroutine without running `finally`, leaking the native `I420Buffer`. |
| **C2** | **Singleton & Hot Flow Replay Leaks** | **PASS** | `MainActivity.kt:455` wraps `ViewerModeScreen` in `key(selectedCameraDeviceId)`. `WebRtcManager.kt:602-603, 991-998, 1009-1035` resets `_connectionState`, `_peerConnectionState`, `_remoteStreamFps`, and `remoteFrameSampler = null` in `createPeerConnection()`, `closePeer()`, and `closeAll()`. `Om7GimbalManager.kt:212, 430, 487, 795` resets `_attitude` to `null` on disconnect/stop/close. `FollowModeController` is screen-scoped via `remember(targetCamera?.deviceId)`. Web `openViewer()` (`app.js:1362`) resets `followModeMachine` and `gimbalState` synchronously. |
| **C3** | **Peer, Generation & Session ID (`sid`) Isolation** | **PASS** | `ViewerModeScreen.kt` gates `incomingMessages` by `senderId + attemptSid` (`L576-662`), `dataChannelCommands` by `expectedPeerId` (`L686`), and `peerConnectionState` by `peerId + activePeerGeneration` (`L749-755`). `FollowModeController` gates frame/init/tick completions by `sessionEpoch`. Web `app.js:840-875` gates lazy MediaPipe load by `followModeRunToken` and closes the detector if `!activeCamera \|\| !gimbalState.status.available`. |
| **C4** | **Mutex TOCTOU & Uncancellable Blocking** | **FAIL (P1)** | `Om7GimbalManager.kt:502-620` executes state validation + `om7lib` calls inside `synchronized(lock)` (no move/stop TOCTOU). **Defect 1 (`P1`):** `FollowModeController.kt:110-114` — in `initJob`, the `else { stopTickLoop() }` branch runs whenever `epoch != sessionEpoch`, so a superseded epoch's `initJob` cancels a **newer** epoch's active `tickJob` (breaking 300 ms lost-stop, 3 s auto-untrack, and 15 s auto-return ticks). **Defect 2 (`P2`):** `FollowModeController.kt:75, 142` read `stateMachine.uiState.phase` outside `synchronized(stateLock)`, and `initJob`/`tickJob` are read/written across Main & worker threads without holding `stateLock`. **Note (`P3`):** `Om7GimbalManager.kt:480` calls blocking `om7.disconnectSync(timeoutMs = 500L)` on the Main thread from `CameraMonitorService.stopStreaming()`/`onDestroy()` (`CameraMonitorService.kt:436, 874`). |
| **C5** | **Swallowed Failure Returns & Retry Storms** | **WARN (P2)** | `ViewerModeScreen.kt:421-432` handles `startListening() == false` with one `forceReconnect` fallback; duplicate `Answer`s are dropped (`L589`); `toI420() == null` clears `isProcessing` (`FollowModeController.kt:195-198`). **Gap (`P2`):** Web `app.js:840` (`startFollowMode`) does not gate on `gimbalState.status.state === "CONNECTED" && !gimbalState.status.asleep` (unlike Android `ViewerModeScreen.kt:1388-1402`), so tapping **Track** while OM7 is offline/asleep triggers a ~15 MB download and enters `SELECTING` unnecessarily. **Gap (`P3`):** `app.js:833` logs `detect()` exceptions at 8 Hz without throttling or disabling FollowMode on persistent WASM failure. |
| **C6** | **Adversarial Timing Walkthrough (Mandatory)** | **FAIL (P1)** | **(a) Cam A → Back → Cam B (<200 ms):** Android `exitViewer()` (`ViewerModeScreen.kt:352`) runs synchronous `stopListeningAsync()`, `closeAll()`, and `followModeController.turnOff()`; `key(selectedCameraDeviceId)` mounts fresh Cam B state; Web `exitViewer()` (`app.js:1456`) awaits `stopListening()` before revealing Home. *Caveat:* Android triggers `C1` native `I420Buffer` leak if a frame is mid-`toI420()` when `dispose()` cancels `scope`. **(b) Rapid Toggle / Retry / Wi-Fi Drop:** Rapid FollowMode ON → OFF → ON during `INITIALIZING` hits `C4` (`FollowModeController.kt:113` kills the new epoch's `tickJob`). Manual Retry (`reconnectTrigger++`) and Wi-Fi drop/restore reset gimbal/FollowMode cleanly on both Android & Web. **(c) Background / Recreate while FGS Running:** `CameraMonitorService.isRunning` preserves capture, peers, and BLE across Activity recreation (`GimbalSettingsScreen.kt:113` checks `isChangingConfigurations`); `ViewerModeScreen.kt:283` turns off FollowMode on `ON_PAUSE` and skips `closeAll()`/`stopListeningAsync()` when `CameraMonitorService.isRunning == true`. |
| **C7** | **Hardware & Native Resource Disposal** | **FAIL (P1)** | `SurfaceViewRenderer.release()`, `detachRemoteRenderer()`, `stopViewerAudioCapture()`, `AudioRoutingManager.restoreNormalMode()`, `MediaPipeObjectDetector.close()`, reusable `Bitmap.recycle()`, Web `pc.close()`/`micTrack.stop()`/`clearInterval`, and `closeFollowModeDetector()` are wired on exit/`pagehide`/`!available`. **Defect (`P1`):** Same `FollowModeController.kt:190-204` native `I420Buffer` leak when `dispose()` cancels `scope` before `scope.launch` executes `finally { i420.release() }`. **Nit (`P3`):** `ViewerModeScreen.kt:1710` uses `DisposableEffect(Unit)` instead of `DisposableEffect(followModeController)` (safe today only because `MainActivity.kt:455` wraps `ViewerModeScreen` in `key(selectedCameraDeviceId)`). |

### Phase 1 Concrete Findings
1. **[P1] Native `I420Buffer` leak when `FollowModeController.dispose()` races with `onVideoFrame()`** — `app/src/main/java/com/a0soft/gphone/camonitor/data/tracking/FollowModeController.kt:185-205, 261-269`
   - **Timeline:** EGL thread passes `!isDisposed` (`L186`) and allocates `val i420 = frame.buffer.toI420()` (`L191`) → Main thread calls `dispose()` (`L261`) → worker runs `scope.cancel()` (`L267`) → EGL thread calls `scope.launch { ... finally { i420.release(); isProcessing.set(false) } }` (`L202`) on the cancelled scope → coroutine body never starts, so `i420.release()` never runs.
   - **Fix:** Use a `released = AtomicBoolean(false)` guard + `job.invokeOnCompletion { releaseOnce() }` (or check `if (!scope.isActive)` / `CoroutineStart.ATOMIC`), guaranteeing `i420.release()` and `isProcessing.set(false)` execute even if `scope` is already cancelled.
2. **[P1] Superseded `initJob` cancels newer epoch's `tickJob`** — `app/src/main/java/com/a0soft/gphone/camonitor/data/tracking/FollowModeController.kt:98-115`
   - **Timeline:** `turnOn()` (epoch 1) launches `initJob` → user toggles OFF (epoch 2) then ON (epoch 3, starting `tickJob` for epoch 3) → epoch 1's `initJob` completes `detectorFactory()`, passes `L91` before epoch 3 or enters `L98` after epoch 3, sees `epoch (1) != sessionEpoch (3)` at `L110`, enters `else { stopTickLoop() }` (`L113`), and cancels epoch 3's `tickJob`.
   - **Fix:** Manage `initJob`/`tickJob` inside `synchronized(stateLock)` and only stop the tick loop when `epoch == sessionEpoch && loaded == null`.
3. **[P2] Unsynchronized `stateMachine.uiState` reads outside `stateLock` & uncancelled `initJob` on `!available`** — `app/src/main/java/com/a0soft/gphone/camonitor/data/tracking/FollowModeController.kt:75, 132-145`
   - **Fix:** Capture `val shouldStart` / `val turnedOff` inside `synchronized(stateLock)`, and cancel `initJob` when `onGimbalStatus` transitions to `OFF`.
4. **[P2] Web Viewer `startFollowMode()` downloads/starts MediaPipe even when OM7 is offline or asleep** — `docs/viewer/src/app.js:625-635, 840-845`
   - **Fix:** Mirror Android (`ViewerModeScreen.kt:1388-1402`): dim `#ctrl-follow-mode-btn` when `state !== "CONNECTED" || asleep`, and show a brief status hint (`gimbal_status_offline` / `gimbal_status_asleep`) instead of triggering the 15 MB MediaPipe download.
5. **[P3] Main-thread `disconnectSync(500 ms)` in `CameraMonitorService` stop & uncapped 8 Hz Web detection error logs** — `Om7GimbalManager.kt:480`, `docs/viewer/src/app.js:833`, `ViewerModeScreen.kt:1710`.

---

## Phase 2 — Security, Cryptography & Protocol v2 (`S1`–`S9`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **S1** | **Protocol v2 Strictness & Metadata Privacy** | **PASS** | `git diff 2.0.3..HEAD` confirms zero modifications to `data/security/`, `data/signaling/`, `crypto.js`, `signaling.js`, or `pairing.js`. FollowMode adds zero new wire message types, reusing existing E2EE DataChannel commands (`GIMBAL_MOVE`, `GIMBAL_STOP`, `GIMBAL_GO_HOME`, `GIMBAL_RECENTER`, `GIMBAL_STATUS`). |
| **S2** | **Key Custody, Non-Extractability & Log Hygiene** | **PASS** | `AndroidManifest.xml:34` keeps `android:allowBackup="false"`, and `data_extraction_rules.xml:1-11` excludes all `sharedpref` (including `cammonitor_ui_prefs` holding `om7_mac_address`/`om7_home_*`) and `logs/`. `Om7GimbalManager.kt:834-846` (`redactMacForLog`/`redactMacsInText`) masks BLE MAC addresses in both `AppLogger` and `CamMonitorOm7Logger`. `FollowModeController.kt` logs only phases, track IDs, normalized labels, and servo vectors (no secrets/PII). Web storage untouched. |
| **S3** | **Directional ECDH, HKDF & AES-256-GCM AAD** | **PASS** | Unchanged since `2.0.3`; verified intact by Web crypto/signaling unit tests (`precheck.ps1`) and Android JVM suite (Phase 5). |
| **S4** | **Anti-Replay, Clock Skew & DoS Caps** | **PASS** | Both `Models.kt:638-725` and `docs/viewer/src/webrtc.js:140-260` enforce the `4 KB` DataChannel cap, finite numeric range validation (`yaw/pitch ∈ [-1, 1]`, angles `[-180, 180]`, `bat ∈ [0, 100]`), and strict enum allowlists (`VALID_STATES`, `VALID_AUTO_OPS`, `VALID_GIMBAL_SPEEDS`, `VALID_ERRORS`). `Om7GimbalManager.kt:502-546` enforces single-controller lease, `33 ms` (~30 Hz) burst cap, and `450 ms` deadman timeout. `webrtc.js:1166` drops congested `moveGimbal` frames (`> 16 KB`). |
| **S5** | **Pairing, QR Anti-Screenshot & Key Pinning** | **PASS** | `ui/pairing/` and `pairing.js` unchanged since `2.0.3`; `CameraPairingScreen.kt:92` keeps `FLAG_SECURE`; Web `#pair=` fragment scrub remains first statement in `bootstrap()` (`app.js:2150`). |
| **S6** | **Transport & Broker Allowlist** | **PASS** | TLS/WSS allowlist unchanged; `scripts/sync-web-config.mjs:204-207` keeps allowlisted `wss://` broker origins canonicalized in CSP. |
| **S7** | **Web Viewer Hardening (CSP, SRI, XSS)** | **WARN (P3)** | `docs/viewer/index.html:12` preserves zero `'unsafe-inline'`, zero `'unsafe-eval'`, adds `'wasm-unsafe-eval'` (WASM compilation only) and `connect-src 'self'` (same-origin MediaPipe `fetch()`), keeps `no-referrer`, and SHA-384 SRI on `mqtt.min.js`/`jsQR.js`. Zero `innerHTML`/`outerHTML` across `docs/viewer/src/*.js`. All 6 MediaPipe assets are locally vendored and Git blobs (`git show HEAD:...`) match `docs/viewer/vendor/VERSIONS.txt` SHA-256 bit-for-bit. **Warn (`P3`):** No `.gitattributes` pins `docs/viewer/vendor/**` to `eol=lf`, so Windows checkouts (`core.autocrlf=true`) convert the 3 vendored MediaPipe JS files to CRLF, breaking local SHA-256 verification against `VERSIONS.txt`. |
| **S8** | **Android Manifest, IPC & Update Checker** | **PASS** | `CameraMonitorService` (`AndroidManifest.xml:57`) and `FileProvider` (`L65`) remain `android:exported="false"`; `file_paths.xml:1-4` stays scoped to `logs/`; `bluetooth_le` overridden with `android:required="false" tools:replace="android:required"` (`L13-16`) so non-BLE Viewers can install. `ReleaseChecker` unchanged. |
| **S9** | **R8 / ProGuard & Release Integrity** | **PASS** | `app/build.gradle.kts:357-358` keeps `isMinifyEnabled = true` and `isShrinkResources = true`. `app/proguard-rules.pro:30-49` adds scoped keep rules for `com.google.mediapipe.{framework,gpu,tasks.core}.**`, `com.google.common.flogger.**`, and `GeneratedMessageLite` members (required because `tasks-vision:0.10.35` omits consumer `proguard.txt`), with no overly broad wildcard leaks. |

### Phase 2 Concrete Findings
1. **[P3] Missing `.gitattributes` LF pin for vendored JS assets causes Windows working-tree SHA-256 drift** — `docs/viewer/vendor/VERSIONS.txt:18-34`, `docs/viewer/vendor/mediapipe/{vision_bundle.mjs,wasm/vision_wasm_*_internal.js}`
   - **Evidence:** Git blobs in `HEAD` match `VERSIONS.txt` SHA-256 (`55D7AB62...`, `E7FD9858...`, `438D1FE8...`), whereas Windows checkout (`core.autocrlf=true`) produces `C0A1CE49...`, `CB02B405...`, `A3CAAD71...`.
   - **Fix:** Add `.gitattributes` rule `docs/viewer/vendor/** -text` (or `*.js text eol=lf` / `*.mjs text eol=lf`) and verify MediaPipe binary `.tflite`/`.wasm` hashes in `docs/viewer/test/config.test.js`.

---

## Phase 3 — Platform, TargetSDK, Browser & Media/Power (`P1`–`P6`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **P1** | **Android TargetSDK (37) & MinSDK (28) Compliance** | **PASS** | `app/build.gradle.kts:321-330` sets `compileSdk = 37.1`, `targetSdk = 37`, `minSdk = 28`, `ndk.abiFilters = ["arm64-v8a", "armeabi-v7a"]`, `noCompress += "tflite"`. `ACCESS_LOCAL_NETWORK` declared (`AndroidManifest.xml:22`) and requested for PA/PB (`MainActivity.kt:239, 249`). Edge-to-Edge `safeDrawingPadding()` applied across `ViewerModeScreen.kt` (HUD, `FollowModeStatusPill`, `GimbalOverlayCard`, compact battery badge). `Om7GimbalManager.kt:163` registers `btStateReceiver` with `RECEIVER_NOT_EXPORTED` on API 33+. |
| **P2** | **Permission UX & OS Label Accuracy** | **PASS** | Verified across all 4 `app/src/main/res/values*/strings.xml`: every local-network and OM7 BLE rationale/error string uses the real OS permission label (**Nearby devices** / **鄰近裝置** / **附近设备** / **付近のデバイス**), never raw constants or `"Local Network"` on Android. Permanent-denial Settings recovery intact (`MainActivity.kt:542`, `ViewerModeScreen.kt:1645, 1681`, `GimbalSettingsScreen.kt:152`). |
| **P3** | **Browser Compatibility (Chrome LNA, iOS Safari, PWA)** | **WARN (P2)** | Chrome LNA filter (`webrtc.js:343`), muted autoplay fallback (`app.js:1404`), iOS PWA banner + `onMicAcquired` resume (`app.js:1443`), and `sw.js` (`cammonitor-viewer-v21` + separate `cammonitor-mediapipe-0.10.35` cache) all intact. **Gap (`P2`):** `docs/viewer/src/app.js:1747-1750` wires `loadedmetadata` and `window.resize` to `syncVideoLayout()`, but does **not** listen to `video.addEventListener("resize", syncVideoLayout)` — if the camera changes orientation/resolution mid-stream (e.g., 720×1280 → 1280×720), `#remote-video` and `#follow-mode-canvas` stay sized to the old aspect ratio until a window resize or manual Rotate/Fit toggle, misaligning FollowMode overlays. **Nit (`P3`):** Duplicate `.ctrl-btn.dimmed` rule at `docs/viewer/styles.css:898` and `L1201`. |
| **P4** | **Power, Thermal & WakeLock Gotchas** | **PASS** | Gotcha #1 (`FLAG_KEEP_SCREEN_ON` cleared when `isLocked == true`, `CameraModeScreen.kt:225-233`) and Gotcha #2 (dynamic `WifiLock` acquired only while `activeViewersCount > 0`, `CameraMonitorService.kt:397-419, 883`) verified intact. OM7 BLE disconnects on `PAUSED_INACTIVITY` when `keepBtConnected == false` (default) (`CameraMonitorService.kt:515`, `Om7GimbalManager.kt:457-464`). `FollowModeController.kt:320-335` gates hot `Servo MOVE`/`STOP` formatting behind `AppLogger.minLevel == LogLevel.DEBUG`; FollowMode shuts off on `ON_PAUSE` (`ViewerModeScreen.kt:283`) and Web `visibilitychange: hidden` (`app.js:2112`). |
| **P5** | **CameraX Sensor & WebRTC Media Pipeline** | **PASS** | `CameraXVideoCapturer.kt` unchanged since `2.0.3`. Unified Plan transceiver order (`video RECV_ONLY`, `audio SEND_RECV`, DataChannel) preserved (`ViewerModeScreen.kt:465-481`). `WebRtcManager.kt:176-187` passes `effectiveRotation` to `remoteFrameSampler`; `FollowModeController.onVideoFrame()` calls `toI420()` synchronously on the EGL thread so decoder textures are never retained; `FollowModeYuvConverter.kt` clamps bounds and preserves `ByteBuffer` positions. |
| **P6** | **Upgrade & Data Migration Safety** | **WARN (P2)** | `Om7GimbalPrefs.kt:85-98` safely validates finite floats & enum fallback on persisted Home pose; `ViewerModeScreen.kt:189` and `app.js:1352` handle unknown/missing `gimbalSpeedPreset` safely; v1→v2 crypto migration untouched. **Warn (`P2`):** `appVersionName` (`app/build.gradle.kts:275`) is still `"2.0.3"` (`versionCode = 200000399`)—must be incremented (e.g., `"2.1.0"`) before tagging/publishing the next release. |

### Phase 3 Concrete Findings
1. **[P2] Web Viewer missing `<video>` `resize` listener misaligns FollowMode overlay on mid-stream orientation/resolution changes** — `docs/viewer/src/app.js:1747-1750`
   - **Fix:** Add `video.addEventListener("resize", syncVideoLayout);` alongside `loadedmetadata`.
2. **[P2] `appVersionName` not yet bumped past `"2.0.3"`** — `app/build.gradle.kts:275`
   - **Fix:** Bump `appVersionName` (e.g., `"2.1.0"`) and sync `Specification.md:12` when preparing the release tag.
3. **[P3] Duplicate `.ctrl-btn.dimmed` CSS selector** — `docs/viewer/styles.css:898-900, 1201-1203`
   - **Fix:** Remove the duplicate declaration at `L1201-1203`.

---

## Phase 4 — i18n, Config Parity & Documentation Sync (`I1`–`I5`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **I1** | **Android 4-Locale String Parity** | **PASS** | Programmatic XML check across `values`, `values-b+zh+Hant`, `values-b+zh+Hans`, `values-ja`: all 4 files have `282` keys, `0` missing, `0` extra, `0` format-specifier mismatches (`%1$s`/`%1$d`). `values/strings.xml` remains English. |
| **I2** | **Web Viewer 4-Locale Parity** | **PASS** | `docs/viewer/src/i18n.js` verified 100% key and `{placeholder}` parity across `en`, `zh-Hant`, `zh-Hans`, `ja` (including all `25` `follow_mode_*` and `15` `gimbal_*` keys) by `ui-i18n.test.js`. |
| **I3** | **Shared Config Parity** | **PASS** | `node scripts/sync-web-config.mjs --check` returned OK (`docs/viewer/src/config.js` and `docs/viewer/index.html` CSP `connect-src` match `cammonitor.config.json`). |
| **I4** | **Spec & Multilingual README Sync** | **WARN (P3)** | `Specification.md` Sections 5.7, 10, 11 and `README.md` / `README_TW.md` / `README_JA.md` all cover Settings, OM7, FollowMode (Android + Web), and Legal Notices/Disclaimers consistently. **Nit (`P3`):** `Specification.md` Section 1.2 Directory Map (`L65-120`) omits `data/gimbal/{Om7GimbalManager,Om7GimbalPrefs}.kt`, `ui/gimbal/GimbalThumbstick.kt`, `ui/settings/GimbalSettingsScreen.kt`, and `ui/common/TooltipIconButton.kt`. Also `README*.md` "No On-Device Object / Motion Detection" bullet under *Design Philosophy* could clarify "on the camera phone (PA)" to avoid sounding contradictory to optional viewer-side FollowMode. |
| **I5** | **Version, Service Worker & Contributor Metadata** | **WARN (P2)** | `docs/viewer/sw.js` is bumped to `cammonitor-viewer-v21` (with dedicated `cammonitor-mediapipe-0.10.35`). `git log --format="%aN <%aE>" 2.0.3..HEAD` shows only existing author (`sam` / `Sam Lu`), matching `AboutScreen.kt` `CONTRIBUTORS` and `app.js` `WEB_CONTRIBUTORS`. **Warn (`P2`):** `app/build.gradle.kts:275` still sets `appVersionName = "2.0.3"` (needs bump before next release). |

### Phase 4 Concrete Findings
1. **[P3] `Specification.md` Section 1.2 Directory Map omits OM7 & `TooltipIconButton` files** — `Specification.md:65-120`
   - **Fix:** Add `data/gimbal/{Om7GimbalManager,Om7GimbalPrefs}.kt`, `ui/gimbal/GimbalThumbstick.kt`, `ui/settings/GimbalSettingsScreen.kt`, and `ui/common/TooltipIconButton.kt` to the tree.

---

## Phase 5 — Automated Tests, R8 Release Build & Coverage Audit (`T1`–`T5`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **T1** | **Android JVM Unit Tests** | **PASS** | `.\gradlew.bat testDebugUnitTest --rerun-tasks` → `BUILD SUCCESSFUL` (`41` suites, **`257` tests, `0` failed, `0` skipped**), including `LocaleResourcesTest`, `AppConfigParityTest`, `ControlCommandGimbalTest`, `Om7GimbalManagerTest`, `SettingsLogicTest`, `FollowModeTrackerTest`, `FollowModeServoControllerTest`, `FollowModeStateMachineTest`, `FollowModeYuvConverterTest`. |
| **T2** | **Web Viewer Tests & Config Sync** | **PASS** | `node scripts/sync-web-config.mjs --check` → OK; `node --test docs/viewer/test/*.test.js` → **`71` tests, `71` passed, `0` failed, `0` skipped** (`18` FollowMode tests in `tracker.test.js`, CSP/SW/DOM-XSS checks in `config.test.js`, 4-locale parity in `ui-i18n.test.js`). |
| **T3** | **Release R8 Build & Lint** | **PASS** | `.\gradlew.bat assembleRelease` → `BUILD SUCCESSFUL` (`minifyReleaseWithR8` + `lintVitalRelease` clean; artifact `Camonitor-v2.0.3-20270102_181327.apk`, `47.87 MB`). Zero new R8 warnings (only pre-existing Netty `BlockHoundIntegration` service warning). Minor Kotlin warnings (`P3`) in new code: `FollowModeController.kt:270, 306` (unused `runCatching` return value) and `FollowModeStateMachine.kt:264` (redundant `else` in exhaustive `when`). |
| **T4** | **Regression Test Gap Audit** | **WARN (P2)** | Core pure-logic modules have thorough coverage, but 3 gaps exist: (1) **`FollowModeController.kt` has zero unit tests**, which allowed both `P1` concurrency bugs (`I420Buffer` leak on `dispose()` and stale `initJob` killing newer `tickJob`) to go undetected; (2) `config.test.js` does not verify SHA-256 of vendored MediaPipe binary assets against `VERSIONS.txt`; (3) Android `FollowModeStateMachineTest.kt` does not yet cover `onDetectorFailed` or `PAUSED` target expiration (covered in Web `tracker.test.js:420-495`). |
| **T5** | **Live Device Verification** | **N/A** | Read-only code review (no APK installed). Wireless ADB showed Pixel 6 Pro Camera (`192.168.100.107:5555`) online; no Android Viewer device attached. Both Android Phase 1 (Pixel 10 Pro + Pixel 6 Pro + OM7) and Web Phase 2 (GitHub Pages) were hardware-verified prior to this audit. |

---
