# CamMonitor Code Review — `feat/om7-ctl` (2027-01-01)

> **Scope:** Uncommitted feature branch `feat/om7-ctl` (branched from `main` @ `7b29a66`) implementing DJI Osmo Mobile 7 (OM7) remote gimbal control (`Om7Ctl`) across Android Camera Host, Android Viewer, and Web Viewer PWA.
> **Audit Mode:** Read-only phased audit per `AGENTS.md` Section 6 (32 checklist items across Phases 0–6).

## Phase 6 — Consolidated Verdict & Action Plan

### Verdict: **CHANGES REQUESTED**

**Checklist Scorecard (32 / 32 checks evaluated — zero silent skips):**
- **PASS:** `17` (`C1`, `C3`, `S1`, `S7`, `S8`, `S9`, `P1`, `P3`, `P5`, `P6`, `I1`–`I5`, `T1`, `T2`)
- **FAIL:** `5` (`C2`, `C4`, `C5`, `P2`, `P4`)
- **WARN:** `6` (`C6`, `C7`, `S2`, `S4`, `T3`, `T4`)
- **N/A:** `4` (`S3`, `S5`, `S6`, `T5`)

The architecture, Protocol v2 DataChannel hardening, R8 build, 4-locale i18n parity, and Web/Android feature parity are solid (`0` `P0` blockers; `223/223` Android JVM tests and `52/52` Web Viewer tests pass; R8 release APK builds cleanly). However, **6 `P1` issues** should be fixed before landing to `main` — especially a runaway-gimbal lock TOCTOU, a 10–25 Hz idle recomposition storm on `CameraModeScreen` during OLED standby, a permanent-denial BLE permission dead-end, and stale Viewer gimbal state across reconnects.

---

### Severity-Ranked Findings

#### P0 — Blocker (0)
None.

#### P1 — High (6)
1. **P1-1 — Runaway-gimbal TOCTOU & unsynchronized mutable state in `Om7GimbalManager`** (`C4`)
   - **Location:** [`Om7GimbalManager.kt:476-511, 542-543, 591-592, 85-95`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManager.kt#L476-L511)
   - **Issue:** `om7.setJoystickYawPitch()`, `om7.recenter()`, `om7.moveToPose()`, `om7.cancelOperation()`, and `transientErrorCode` run *outside* `synchronized(lock)`. If `handleStop()`, `deadmanJob`, `onPeerDisconnected()`, or `disconnectForServiceStop()` executes between releasing `lock` and `om7.setJoystickYawPitch()`, the late `setJoystickYawPitch()` restarts `om7lib`'s 25 Hz loop with **no active deadman timer**.
   - **Fix:** Call `om7.setJoystickYawPitch()` / `recenter()` / `moveToPose()` / `cancelOperation()` and guard `transientErrorCode`, `btReceiverRegistered`, `lastAttitudeEmitMs`, and `lastObservedOpState` inside `synchronized(lock)` (or `@Volatile` where single-writer).

2. **P1-2 — 10–25 Hz idle Compose recomposition storm on `CameraModeScreen` & `SettingsScreen`** (`P4`)
   - **Location:** [`Om7GimbalManager.kt:99, 198-199`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManager.kt#L197-L207), [`CameraModeScreen.kt:82`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/camera/CameraModeScreen.kt#L82), [`SettingsScreen.kt:83`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/settings/SettingsScreen.kt#L83)
   - **Issue:** Every `om7.attitude` sample (~10–25 Hz whenever OM7 is connected) mutates `_uiState`, forcing the entire `CameraModeScreen` (even during OLED Black Screen & standby) and `SettingsRoute` to recompose 10–25×/sec despite neither screen rendering `attitude`.
   - **Fix:** Remove `attitude` from `GimbalManagerState` and expose a separate `val attitude: StateFlow<Attitude?>` on `Om7GimbalManager`, collected **only** inside `GimbalSettingsRoute` (and read directly by `statusForPeer()`).

3. **P1-3 — Non-monotonic wall clock breaks 30 Hz rate guard & 1 Hz attitude throttle on NTP step-back** (`C4`)
   - **Location:** [`Om7GimbalManager.kt:79, 202, 494`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManager.kt#L79)
   - **Issue:** `nowMs = { System.currentTimeMillis() }` jumps backward on NTP sync/manual clock change, making `now - lastMs < 33L` stay `true` (dropping all `GIMBAL_MOVE` frames) and freezing `attitude` broadcasts until the wall clock catches up.
   - **Fix:** Default `nowMs: () -> Long = { System.nanoTime() / 1_000_000L }` (monotonic and JVM-unit-test safe).

4. **P1-4 — Stale `gimbalStatus` & unstopped keepalive on WebRTC disconnect/reconnect (Android + Web)** (`C2`, `C6b`)
   - **Location:** [`ViewerModeScreen.kt:325-350, 760-780`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/viewer/ViewerModeScreen.kt#L325-L350), [`docs/viewer/src/app.js:711-724`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/app.js#L711-L724), [`WebRtcManager.kt:671`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/webrtc/WebRtcManager.kt#L671)
   - **Issue:** Neither Viewer resets `gimbalStatus` to `UNAVAILABLE` or stops active joystick keepalives when WebRTC transitions to `DISCONNECTED`/`FAILED` or retries (`reconnectTrigger++`). Because Camera PA skips sending initial `GimbalStatus` when `!available`, disabling OM7 on PA during a brief disconnect leaves Viewers permanently stuck displaying stale `CONNECTED` gimbal controls after reconnect.
   - **Fix:** Reset `gimbalStatus` to `UNAVAILABLE` (closing overlay & stopping motion/keepalives) on `reconnectTrigger` / `DISCONNECTED` / `FAILED` in `ViewerModeScreen.kt`, and when `state !== "LIVE"` in `docs/viewer/src/app.js` `onStateChange`.

5. **P1-5 — Permanent BLE permission denial dead-end in `GimbalSettingsScreen`** (`P2`)
   - **Location:** [`GimbalSettingsScreen.kt:52-76, 350-366`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/settings/GimbalSettingsScreen.kt#L350-L366)
   - **Issue:** The missing-BLE-permission `GimbalWarningBanner` (with **Open Settings**) is gated inside `if (state.enabled)`. If Nearby devices / Location permission was permanently denied, tapping **Enable OM7 Gimbal** silently fails with `state.enabled == false`, hiding the banner and leaving no recovery path.
   - **Fix:** Track `var permissionDeniedAttempted by remember { mutableStateOf(false) }` on denied launcher results, and render the missing-permission `GimbalWarningBanner` **above** `if (state.enabled)` whenever `!state.hasBlePermission && (state.enabled || permissionDeniedAttempted)`.

6. **P1-6 — Settings inline test pad stalls after `450 ms` during steady hold** (`C5`)
   - **Location:** [`GimbalSettingsScreen.kt:644-650`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/settings/GimbalSettingsScreen.kt#L644-L650)
   - **Issue:** `GimbalThumbstick2D` only fires `onVector` on pointer movement; unlike `GimbalOverlayCard`, `GimbalSettingsScreen` has no `150 ms` keepalive loop, so holding the puck steady off-center trips `Om7GimbalManager`'s `450 ms` deadman timeout and stops the gimbal mid-hold.
   - **Fix:** Add a `150 ms` keepalive `LaunchedEffect` + `GimbalMoveThrottler` around the Settings test pad (or move the throttler/keepalive into a shared helper/composable used by both `GimbalOverlayCard` and `GimbalSettingsScreen`).

#### P2 — Medium (6)
7. **P2-1 — `disconnectForServiceStop()` invoked twice on `CameraMonitorService.onDestroy()` & blocks Main thread** (`C4`)
   - **Location:** [`CameraMonitorService.kt:436, 870`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/service/CameraMonitorService.kt#L866-L872), [`Om7GimbalManager.kt:422-437`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManager.kt#L422-L437)
   - **Fix:** Short-circuit `disconnectForServiceStop()` when `om7.connectionInfo.value.state` is already `IDLE`/`DISCONNECTED`, and remove the redundant second call in `onDestroy()` (keep only inside `stopStreaming()` or guard with a flag).
8. **P2-2 — Android Viewer does not stop gimbal drag on `ON_PAUSE`** (`C6c`)
   - **Location:** [`ViewerModeScreen.kt:231-249`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/viewer/ViewerModeScreen.kt#L231-L249)
   - **Fix:** On `Lifecycle.Event.ON_PAUSE`, if `isGimbalDragging`, set `isGimbalDragging = false` and send `ControlCommand.GimbalStop` (matching Web Viewer's `blur`/`visibilitychange`).
9. **P2-3 — Vacuous permission grant on empty result + unnecessary BLE bounce on Settings rotation** (`C5`, `C6c`)
   - **Location:** [`GimbalSettingsScreen.kt:60, 96-100`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/settings/GimbalSettingsScreen.kt#L58-L100)
   - **Fix:** Check `val allGranted = result.isNotEmpty() && result.values.all { it } && gimbalManager.refreshPermissionState()`, and in `DisposableEffect.onDispose`, only disconnect when `(context as? Activity)?.isChangingConfigurations != true`.
10. **P2-4 — Web Viewer `GIMBAL_STATUS` disable mid-drag doesn't clear `gimbalKeysHeld` / `gimbalPointerId`** (`C5`)
    - **Location:** [`docs/viewer/src/app.js:761-787`](file:///E:/Antigravity/CamMonitor/docs/viewer/src/app.js#L761-L787)
    - **Fix:** When `!isGimbalControlsEnabled()` after applying `GIMBAL_STATUS`, immediately clear `gimbalKeysHeld`, `gimbalPointerId`, and call `stopGimbalMotion()`.
11. **P2-5 — `handleSetHome()` lacks single-controller lease ownership check** (`S4`)
    - **Location:** [`Om7GimbalManager.kt:548-566`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManager.kt#L548-L566)
    - **Fix:** Reject `handleSetHome(peerId)` inside `synchronized(lock)` when `activeControllerPeerId != null && activeControllerPeerId != peerId` (matching `handleRecenter`/`handleGoHome`/`handleCancel`).
12. **P2-6 — Regression test gaps** (`T4`)
    - **Location:** [`Om7GimbalManagerTest.kt`](file:///E:/Antigravity/CamMonitor/app/src/test/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManagerTest.kt), [`docs/viewer/test/webrtc.test.js`](file:///E:/Antigravity/CamMonitor/docs/viewer/test/webrtc.test.js)
    - **Fix:** Add unit tests covering: (a) `GIMBAL_MOVE.speed` override & restore on stop/deadman/disconnect; (b) `30 Hz` burst guard & monotonic clock; (c) `handleSetHome` lease rejection, `handleRecenter`, `handleCancel`, `asleep`, `handleActive`, and `onBluetoothStateChanged(false)`; (d) `attitude` decoupled from `uiState`; (e) Web Viewer `16 KB` `bufferedAmount` congestion skip in `webrtc.test.js`.

#### P3 — Low / Polish (5)
13. **P3-1 — Redact BLE MAC addresses inside `CamMonitorOm7Logger`** (`S2`): Apply a MAC regex in [`Om7GimbalManager.kt:806-816`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManager.kt#L806-L816) so any raw MAC emitted by `om7lib` is masked before entering `AppLogger`.
14. **P3-2 — Android Lint `ModifierParameter` warning** (`T3`): Move `modifier: Modifier = Modifier` to be the first optional parameter of `GimbalThumbstick2D` ([`GimbalThumbstick.kt:108`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/gimbal/GimbalThumbstick.kt#L108)).
15. **P3-3 — Compiler warnings cleanup** (`T3`): Silence/handle unused `runCatching` results (`Om7GimbalManager.kt:167`, `GimbalSettingsScreen.kt:144,151`) and switch `Icons.Default.BluetoothSearching` → `Icons.AutoMirrored.Filled.BluetoothSearching` (`GimbalSettingsScreen.kt:470`).
16. **P3-4 — Explicit JSON `null` symmetry for `autoOp`/`speed`** (`S4`): Guard `optString` with `!json.isNull(key)` in [`Models.kt:710,718`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/data/model/Models.kt#L710-L718) to match `docs/viewer/src/webrtc.js`.
17. **P3-5 — `WebRtcManager.closeAll()` / `DataChannel.CLOSED` lease release & localized Settings telemetry label** (`C7`, `I1`): Optionally notify `onPeerClosed` in `WebRtcManager.closeAll()`, and localize `"Pan ... · Tilt ..."` in `GimbalSettingsScreen.kt:454,634` if desired.

---

### Recommended Fix Order
1. **Core Manager (`Om7GimbalManager.kt` + `CameraMonitorService.kt`):** Fix `P1-1` (lock TOCTOU), `P1-2` (decouple `attitude` `StateFlow`), `P1-3` (monotonic `nanoTime`), `P2-1` (single non-blocking `disconnectForServiceStop`), `P2-5` (`handleSetHome` lease check), `P3-1` (MAC log redaction), `P3-3` (`runCatching`).
2. **Android Viewer & Settings UI (`ViewerModeScreen.kt`, `GimbalSettingsScreen.kt`, `GimbalThumbstick.kt`, `SettingsScreen.kt`, `CameraModeScreen.kt`):** Fix `P1-4` (reset `gimbalStatus` on reconnect), `P1-5` (permission banner visibility on permanent denial), `P1-6` (Settings test pad 150 ms keepalive), `P2-2` (`ON_PAUSE` stop), `P2-3` (`result.isNotEmpty()` + `isChangingConfigurations`), `P3-2` (`ModifierParameter`), `P3-3` (`AutoMirrored` icon).
3. **Web Viewer (`docs/viewer/src/app.js`, `docs/viewer/sw.js`):** Fix `P1-4` (reset `gimbalState` & stop motion on `state !== "LIVE"`), `P2-4` (clear keys/pointer on `!isGimbalControlsEnabled()`), and bump `sw.js` cache to `v16` if `app.js` changes.
4. **Protocol & Tests (`Models.kt`, `Om7GimbalManagerTest.kt`, `webrtc.test.js`, `Specification.md`):** Fix `P3-4`, add `P2-6` regression tests, re-run `sync-web-config --check`, `node --test`, `.\gradlew.bat testDebugUnitTest lintDebug assembleRelease`, and update test counts in `Specification.md`.

---

## Phase 0 — Scope, Spec Baseline & Automated Precheck

### Authoritative Baseline Reviewed
- [`Specification.md`](file:///E:/Antigravity/CamMonitor/Specification.md) (Sections 5.8, 5.9, 10)
- [`code_review/OM7Ctrl_20270101.md`](file:///E:/Antigravity/CamMonitor/code_review/OM7Ctrl_20270101.md)
- [`AGENTS.md`](file:///E:/Antigravity/CamMonitor/AGENTS.md)

### Changed & New Files Inventory (28 modified, 7 new)
- **Build & Manifest:** `gradle/libs.versions.toml`, `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`
- **Android Core / Protocol / Service:**
  - `app/src/main/java/com/a0soft/gphone/camonitor/CamMonitorApp.kt`
  - `app/src/main/java/com/a0soft/gphone/camonitor/MainActivity.kt`
  - `app/src/main/java/com/a0soft/gphone/camonitor/data/model/Models.kt`
  - `app/src/main/java/com/a0soft/gphone/camonitor/data/webrtc/WebRtcManager.kt`
  - `app/src/main/java/com/a0soft/gphone/camonitor/service/CameraMonitorService.kt`
  - `app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalPrefs.kt` *(new)*
  - `app/src/main/java/com/a0soft/gphone/camonitor/data/gimbal/Om7GimbalManager.kt` *(new)*
- **Android UI:**
  - `app/src/main/java/com/a0soft/gphone/camonitor/ui/gimbal/GimbalThumbstick.kt` *(new)*
  - `app/src/main/java/com/a0soft/gphone/camonitor/ui/settings/GimbalSettingsScreen.kt` *(new)*
  - `app/src/main/java/com/a0soft/gphone/camonitor/ui/settings/SettingsScreen.kt`
  - `app/src/main/java/com/a0soft/gphone/camonitor/ui/camera/CameraModeScreen.kt`
  - `app/src/main/java/com/a0soft/gphone/camonitor/ui/viewer/ViewerModeScreen.kt`
- **Android i18n:** `values/strings.xml`, `values-b+zh+Hant/strings.xml`, `values-b+zh+Hans/strings.xml`, `values-ja/strings.xml`
- **Web Viewer:** `docs/viewer/index.html`, `docs/viewer/styles.css`, `docs/viewer/sw.js`, `docs/viewer/src/app.js`, `docs/viewer/src/webrtc.js`, `docs/viewer/src/ui.js`, `docs/viewer/src/i18n.js`
- **Tests & Docs:** `ControlCommandGimbalTest.kt` *(new)*, `Om7GimbalManagerTest.kt` *(new)*, `docs/viewer/test/webrtc.test.js`, `docs/viewer/test/ui-i18n.test.js`, `Specification.md`, `README.md`, `README_TW.md`, `README_JA.md`, `code_review/OM7Ctrl_20270101.md` *(new)*

### Precheck Script (`precheck.ps1`) Summary
- **Web Config Sync:** `[sync-web-config] OK` (`docs/viewer/src/config.js` & `index.html` CSP match `cammonitor.config.json`).
- **Web Viewer Unit Tests:** `52/52` passed (`0` failed, `0` skipped).
- **Flagged Concurrency / Hot-Flow Hits to Inspect in Phase 1:**
  - `Om7GimbalManager.kt:78` (`CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`), `Om7GimbalManager.kt:99,113` (`_uiState`, `_statusBroadcastSignal`).
  - `ViewerModeScreen.kt:276` (`CoroutineScope(SupervisorJob() + Dispatchers.IO).launch`) — verify not regressed.
  - `GimbalThumbstick.kt:119` (`rememberCoroutineScope()`).
  - `WebRtcManager.kt` (`_dataChannelCommands`, `_peerConnectionState`, `onPeerClosed`).
  - `CameraMonitorService.kt` (`serviceScope`, gimbal command routing, `disconnectForServiceStop()`).
- **Power / Manifest Hits to Inspect in Phase 2–3:** `AndroidManifest.xml` (`allowBackup="false"`, `ACCESS_LOCAL_NETWORK`, `bluetooth_le` override), `FLAG_KEEP_SCREEN_ON` and `WifiLock` lifecycle untouched/intact.

---

## Phase 1 — Concurrency, Lifecycle & State Machine (`C1`–`C7`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **C1** | Detached Coroutines & Async Cleanup Races | **PASS** | `ViewerModeScreen.kt:283` uses synchronous `signalingClient.stopListeningAsync()`. `Om7GimbalManager.kt:78` uses an application-scoped `SupervisorJob` (`Dispatchers.Main.immediate`) and binds BLE teardown to `CameraMonitorService`. No detached `CoroutineScope(IO).launch { stopListening() }` introduced. |
| **C2** | Singleton & Hot Flow Replay Leaks | **FAIL** | **(P1)** Neither `ViewerModeScreen.kt:325-350,760-780` nor `docs/viewer/src/app.js:711-724` resets `gimbalStatus` to `UNAVAILABLE` (or stops active gimbal motion) on WebRTC `DISCONNECTED`/`FAILED`/reconnect. Combined with `WebRtcManager.kt:671` & `CameraMonitorService.kt:819` omitting initial `GimbalStatus` when `!available`, disabling OM7 during a disconnect leaves Viewers permanently stuck with stale `CONNECTED` gimbal controls after reconnect. |
| **C3** | Peer, Generation & Session ID (`sid`) Isolation | **PASS** | `MainActivity.kt:455` wraps `ViewerModeScreen` in `key(selectedCameraDeviceId)`; `ViewerModeScreen.kt:640-683` filters `dataChannelCommands` by `peerId == expectedPeerId` and keys gimbal state by `remember(targetCamera?.deviceId)`. `Om7GimbalManager.kt` enforces single-controller `activeControllerPeerId` lease and per-peer `busy` projection. |
| **C4** | Mutex TOCTOU & Uncancellable Blocking | **FAIL** | **(P1)** Multiple concurrency defects in `Om7GimbalManager.kt`: (1) **Runaway-gimbal TOCTOU** (`L476-511`, `L542-543`, `L591-592`): `om7.setJoystickYawPitch()` / `om7.recenter()` / `om7.moveToPose()` execute *outside* `synchronized(lock)`, racing with `handleStop()` / `deadmanJob` / `onPeerDisconnected()` / `disconnectForServiceStop()`; a late `setJoystickYawPitch()` after `releaseJoystickYawPitch()` leaves `om7lib`'s 25 Hz loop driving the gimbal with no deadman timer. (2) **Non-monotonic wall clock** (`L79`): `nowMs = { System.currentTimeMillis() }` breaks rate-guard (`L494`) and attitude throttle (`L202`) if wall clock steps backward (NTP). (3) Unsynchronized mutable fields (`transientErrorCode`, `lastAttitudeEmitMs`, `lastObservedOpState`, `btReceiverRegistered`). (4) `disconnectForServiceStop()` (`L422-437`) blocks Main thread up to `500 ms` via `disconnectSync` and is invoked **twice** on `CameraMonitorService.onDestroy()` (`L436` + `L870`). |
| **C5** | Swallowed Failure Returns & Retry Storms | **FAIL** | **(P2)** Three reliability bugs: (1) **Settings inline test pad missing keepalive** (`GimbalSettingsScreen.kt:644-650`): calls `handleMove` directly from `GimbalThumbstick2D` without a 150 ms keepalive loop, so holding the puck steady off-center in Settings trips the 450 ms deadman timer and halts the gimbal mid-hold. (2) **Vacuous permission grant** (`GimbalSettingsScreen.kt:60`): `result.values.all { it }` returns `true` when Android cancels the permission prompt with an empty map, wrongly enabling OM7 and opening the scan dialog. (3) **Web Viewer `GIMBAL_STATUS` disable mid-drag** (`docs/viewer/src/app.js:761-787`): when `available` remains `true` but `asleep`/`handleActive`/`busy`/`state !== "CONNECTED"` flips on, `gimbalKeysHeld` and `gimbalPointerId` aren't cleared immediately (50 ms interval only stops motion without clearing `gimbalPointerId`, risking resumed drag with `dragging = false`). |
| **C6** | Adversarial Timing Walkthrough (3 Scenarios) | **WARN** | **(a) Cam A → Back → Cam B `<200ms`:** PASS — `key(selectedCameraDeviceId)` + `cleanupViewerResources()` + `stopListeningAsync()` + `peerId` filtering isolate cameras cleanly.<br>**(b) Double-tap / Rapid Retry / Wi-Fi drop & restore:** FAIL — tied to `C2` (stale `gimbalStatus` & unstopped keepalive on disconnect/reconnect in both Android and Web Viewers).<br>**(c) Activity recreate / backgrounding with active FGS:** WARN — Camera host PA is **PASS** (`CameraMonitorService` owns BLE across OLED lock & Activity recreate). Minor gaps: Android Viewer `ViewerModeScreen.kt:231-249` doesn't send `GimbalStop` on `ON_PAUSE` (unlike Web Viewer `blur`/`visibilitychange`/`pagehide`), and `GimbalSettingsScreen.kt:96-100` bounces BLE disconnect/reconnect on screen rotation when `isRunning == false` (missing `isChangingConfigurations` check). |
| **C7** | Hardware & Native Resource Disposal | **WARN** | `GimbalThumbstick2D` `DisposableEffect` (`L127-132`) and `pointerInput(enabled)` `finally` (`L222-228`) reliably emit `onRelease()`. `CameraMonitorService.onDestroy()` tears down `gimbalStatusJob`, `onPeerClosed`, and BLE. Minor: `WebRtcManager.closeAll()` (`L1001-1032`) does not invoke `onPeerClosed` for open peers, and `DataChannel.State.CLOSED` (`L692`) relies on the 450 ms deadman rather than immediately releasing a peer's gimbal lease. |

### Phase 1 Findings Summary
- **P1-1 (`Om7GimbalManager.kt:476-511, 542-543, 591-592`):** Move `om7.setJoystickYawPitch()`, `om7.recenter()`, `om7.moveToPose()`, `om7.cancelOperation()`, and `transientErrorCode` updates inside `synchronized(lock)` so a racing `handleStop`/`deadmanJob`/`onPeerDisconnected` can never be overwritten by an in-flight `handleMove`.
- **P1-2 (`Om7GimbalManager.kt:79`):** Replace wall-clock `System.currentTimeMillis()` default for `nowMs` with monotonic `System.nanoTime() / 1_000_000L` so NTP backward clock steps cannot wedge the 30 Hz rate guard or 1 Hz attitude broadcaster.
- **P1-3 (`ViewerModeScreen.kt:325-350, 760-780` & `docs/viewer/src/app.js:711-724`):** Reset `gimbalStatus` to `UNAVAILABLE` and stop active gimbal motion/keepalives whenever WebRTC enters `DISCONNECTED`/`FAILED` or starts a reconnect (`reconnectTrigger`), preventing stale `CONNECTED` UI if OM7 is disabled while offline.
- **P1-4 (`GimbalSettingsScreen.kt:644-650`):** Add the same 150 ms keepalive loop (or share `GimbalMoveThrottler` + keepalive) on the Settings inline test pad so holding the stick stationary off-center doesn't stall after 450 ms.
- **P2-1 (`CameraMonitorService.kt:436, 870` & `Om7GimbalManager.kt:422-437`):** Guard `disconnectForServiceStop()` so `onDestroy()` doesn't invoke `emergencyStop()` + `disconnectSync(500L)` twice on the Main thread (and skip `disconnectSync` when already `IDLE`/`DISCONNECTED`).
- **P2-2 (`ViewerModeScreen.kt:231-249`):** Stop active gimbal drag/keepalive and send `ControlCommand.GimbalStop` on `Lifecycle.Event.ON_PAUSE` (matching Web Viewer's `blur`/`visibilitychange`).
- **P2-3 (`GimbalSettingsScreen.kt:60, 96-100`):** Require `result.isNotEmpty()` in `permissionLauncher` (prevent vacuous `all {} == true` on cancelled prompt) and skip `disconnectIfNotStreaming` when `(context as? Activity)?.isChangingConfigurations == true`.
- **P2-4 (`docs/viewer/src/app.js:761-787`):** When `GIMBAL_STATUS` causes `!isGimbalControlsEnabled()` (e.g., `asleep`, `handleActive`, `busy`, `DISCONNECTED`), immediately clear `gimbalKeysHeld`, `gimbalPointerId`, and call `stopGimbalMotion()`.

---

## Phase 2 — Security, Cryptography & Protocol v2 (`S1`–`S9`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **S1** | Protocol v2 Strictness & Metadata Privacy | **PASS** | Zero MQTT/v2 outer-envelope changes. All 7 gimbal commands flow exclusively inside DTLS-encrypted WebRTC DataChannels after v2 E2EE signaling; `GIMBAL_STATUS` omits BLE MAC addresses and peer UUIDs (projects only per-peer `busy: Boolean`). |
| **S2** | Key Custody, Non-Extractability & Log Hygiene | **WARN** | `AndroidManifest.xml:33` (`allowBackup="false"`) and `data_extraction_rules.xml` exclude all `sharedpref` (including `cammonitor_ui_prefs`) and `logs/`. Zero secrets touched. **(P3)** `CamMonitorOm7Logger` (`Om7GimbalManager.kt:806-816`) forwards `om7lib` log strings verbatim to `AppLogger`, and `AppLogger.redactLogTextForExport()` (`AppLogger.kt:239`) only redacts UUIDs — any raw BLE MAC logged by `om7lib` would remain unredacted in exported logs. |
| **S3** | Directional ECDH, HKDF & AES-256-GCM AAD | **N/A** | Scoped diff review: `CryptoUtils`, `ProtocolV2`, `SecurityRepository`, `crypto.js`, and `signaling.js` were not modified on `feat/om7-ctl`. |
| **S4** | Anti-Replay, Clock Skew & DoS Caps | **WARN** | 4 KB DataChannel cap enforced on Android (`Models.kt:637`) and Web (`webrtc.js:158`); strict finite range & enum allowlists for all gimbal fields (`yaw`/`pitch` `[-1,1]`, `pan`/`pitch`/`homePan`/`homePitch` `[-180,180]`, `bat` `0..100`, allowlisted `state`/`autoOp`/`speed`/`error`); `30 Hz` burst guard + `450 ms` deadman + Web `16 KB` `bufferedAmount` drop. **(P2)** `Om7GimbalManager.handleSetHome()` (`L548-566`) does not check `activeControllerPeerId` lease ownership, allowing Viewer B to overwrite saved Home mid-pan while Viewer A holds the lease. **(P3)** `Models.kt:710,718` uses `optString` without `isNull` check, so explicit JSON `null` for `autoOp`/`speed` fails closed instead of defaulting like `webrtc.js:230,236`. |
| **S5** | Pairing, QR Anti-Screenshot & Key Pinning | **N/A** | Scoped diff review: QR pairing, `FLAG_SECURE`, OTP expiry, and public-key pinning were not modified. |
| **S6** | Transport & Broker Allowlist | **N/A** | Scoped diff review: MQTT TLS/WSS broker allowlist and SNI/hostname verification were not modified. |
| **S7** | Web Viewer Hardening (CSP, SRI, XSS) | **PASS** | `docs/viewer/index.html:10-12` retains strict CSP (`default-src 'self'; object-src 'none'; script-src 'self'; style-src 'self'`) and `no-referrer`; zero inline scripts/styles or `innerHTML` added; `renderGimbalUi()` (`app.js:295-345`) uses `.textContent` exclusively; zero new external scripts. |
| **S8** | Android Manifest, IPC & Update Checker | **PASS** | `AndroidManifest.xml:13-16` overrides `bluetooth_le` to `required="false"`. Merged manifest confirms `CameraMonitorService` and `FileProvider` stay `exported="false"`, `BLUETOOTH_SCAN` carries `neverForLocation`, and legacy BT/Location permissions are capped at `maxSdkVersion="30"`. `btStateReceiver` (`Om7GimbalManager.kt:152`) registers with `RECEIVER_NOT_EXPORTED` on API 33+. |
| **S9** | R8 / ProGuard & Release Integrity | **PASS** | `app/build.gradle.kts` keeps `isMinifyEnabled = true` and `isShrinkResources = true`; `proguard-rules.pro` clean (zero overly broad rules added). Full R8 `assembleRelease` verification executed in Phase 5 (`T3`). |

### Phase 2 Findings Summary
- **P2-5 (`Om7GimbalManager.kt:548-566`):** Enforce single-controller lease ownership in `handleSetHome(peerId)` (reject when `activeControllerPeerId != null && activeControllerPeerId != peerId`, matching `handleRecenter`/`handleGoHome`/`handleCancel`).
- **P3-1 (`Om7GimbalManager.kt:806-816`):** Redact MAC address patterns (`([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}`) inside `CamMonitorOm7Logger.log()` so `om7lib` logs match `redactMacForLog()` hygiene on export.
- **P3-2 (`Models.kt:710,718`):** Guard `autoOp` and `speed` parsing with `if (json.has(k) && !json.isNull(k))` before `optString` so explicit JSON `null` behaves identically across Android and Web Viewer (`webrtc.js`).

---

## Phase 3 — Platform, TargetSDK, Browser & Media/Power (`P1`–`P6`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **P1** | Android TargetSDK (37) & MinSDK (28) Compliance | **PASS** | `AndroidManifest.xml:13-16` overrides `bluetooth_le` to `required="false"`. Merged manifest correctly adds API 31+ `BLUETOOTH_SCAN` (`neverForLocation`) & `BLUETOOTH_CONNECT` and caps legacy `BLUETOOTH`/`BLUETOOTH_ADMIN`/`ACCESS_FINE_LOCATION` at `maxSdkVersion="30"`. Keeping `foregroundServiceType="camera|microphone"` avoids requiring `BLUETOOTH_CONNECT` at FGS start for non-OM7 users. `GimbalSettingsScreen.kt:294` & `ViewerModeScreen.kt:1279` respect `safeDrawing` edge-to-edge insets. `onOpenBluetoothSettings` (`GimbalSettingsScreen.kt:148-156`) safely falls back from `ACTION_REQUEST_ENABLE` to `ACTION_BLUETOOTH_SETTINGS` on `SecurityException`. |
| **P2** | Permission UX & OS Label Accuracy | **FAIL** | OS labels in all 4 locales (`strings.xml:193-194`) accurately reference **Nearby devices** (`鄰近裝置` / `附近设备` / `付近のデバイス`) on API 31+ and **Location** on API 28–30. **(P1)** **Permanent-denial dead-end in `GimbalSettingsScreen.kt:350-366`**: the missing-BLE-permission `GimbalWarningBanner` (with **Open Settings** recovery) is rendered *inside* `if (state.enabled)`. When a user who previously denied Nearby devices taps the **Enable OM7 Gimbal** switch, `permissionLauncher` returns denied without enabling `state.enabled`, so the warning banner never renders and the switch silently appears broken with no path to App Settings. |
| **P3** | Browser Compatibility (Chrome LNA, iOS Safari, PWA) | **PASS** | `docs/viewer/styles.css:925-930` sets `touch-action: none` and `-webkit-user-select: none` on `.gimbal-pad` to block mobile Safari/Chrome scroll & swipe-back. `app.js:244` guards `navigator.vibrate?.(25)` for iOS Safari. `#gimbal-overlay` (`z-index: 24`, below modals at `z-index: 40`) is a sibling of `#viewer-hud` so it remains interactive if HUD hides. Landscape compact side-by-side CSS (`@media (orientation: landscape) and (max-height: 520px)`) verified cleanly layered. `docs/viewer/sw.js` bumped to `cammonitor-viewer-v15`. |
| **P4** | Power, Thermal & WakeLock Gotchas | **FAIL** | Gotcha #1 (`FLAG_KEEP_SCREEN_ON` released on OLED Black Screen) and Gotcha #2 (dynamic `WifiLock` only when `activeViewersCount > 0`) are untouched and intact. `WebRtcManager.kt:707` downgrades high-rate `GimbalMove` logs to `DEBUG`. **(P1)** **20–25 Hz idle Compose recomposition storm on `CameraModeScreen` (and `SettingsRoute`)**: `Om7GimbalManager.kt:198-199` updates `_uiState` on every `om7.attitude` sample (~10–25 Hz continuously whenever OM7 is connected), and `CameraModeScreen.kt:82` collects `app.gimbalManager.uiState.collectAsState()` at the root composable even though `CameraModeScreen` never displays `attitude`! This forces the entire Camera screen (including while locked in OLED Black Screen / standby) to recompose 10–25 times/second continuously, wasting CPU & battery. |
| **P5** | CameraX Sensor & WebRTC Media Pipeline | **PASS** | Zero changes to CameraX resolution selection, OpenGL rotation, Unified Plan transceiver ordering (`video mid=0 → audio mid=1 → DataChannel`), or PTT audio/ducking pipeline. Gimbal commands ride on the existing ordered `"control"` DataChannel. |
| **P6** | Upgrade & Data Migration Safety | **PASS** | `Om7GimbalPrefs.kt` uses null-safe defaults (`enabled = false`, `invertPan = true`, `invertTilt = true`, `isFinite()` & `runCatching { MountState.valueOf }` on Home pose). Web Viewer `app.js:679` safely defaults missing `cam.gimbalSpeedPreset` without bumping IndexedDB schema. Older Camera/Viewer peers silently ignore unknown additive `cmd` strings. |

### Phase 3 Findings Summary
- **P1-5 (`Om7GimbalManager.kt:99,198-199`, `CameraModeScreen.kt:82`, `SettingsScreen.kt:83`):** Decouple high-frequency `attitude` telemetry from `uiState` into a separate `val attitude: StateFlow<Attitude?>` collected *only* by `GimbalSettingsRoute` (or collect a `distinctUntilChanged` projection without `attitude` in `CameraModeScreen`/`SettingsRoute`) to eliminate 10–25 Hz continuous idle recompositions and battery/thermal overhead during Camera Mode and OLED Black Screen.
- **P1-6 (`GimbalSettingsScreen.kt:52-76, 350-366`):** Track a `permissionDeniedAttempted` flag when `permissionLauncher` returns denied, and render the missing-BLE-permission `GimbalWarningBanner` (with **Open Settings**) *above* `if (state.enabled)` whenever `!state.hasBlePermission && (state.enabled || permissionDeniedAttempted)`.

---

## Phase 4 — i18n, Config Parity & Documentation Sync (`I1`–`I5`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **I1** | Android 4-Locale String Parity | **PASS** | Exact 53-line key parity across `values/strings.xml`, `values-b+zh+Hant/strings.xml`, `values-b+zh+Hans/strings.xml`, and `values-ja/strings.xml` (`action_close`, `settings_section_hardware`, and 51 `gimbal_*` keys). Format specifiers (`%1$s`, `%2$s`) match across all 4 locales. Default `values/strings.xml` stays English. *(Minor P3 note: `GimbalSettingsScreen.kt:454,634` hardcodes `"Pan ... · Tilt ..."` instead of a localized string resource, unlike `gimbal_home_saved_fmt`.)* |
| **I2** | Web Viewer 4-Locale Parity | **PASS** | `docs/viewer/src/i18n.js` adds 15 `gimbal_*` keys symmetrically across `en`, `zh-Hant`, `zh-Hans`, and `ja`; verified by `ui-i18n.test.js` (`i18n has 100% key and {placeholder} parity across all 4 locales`). |
| **I3** | Shared Config Parity | **PASS** | `node scripts/sync-web-config.mjs --check` returned `[sync-web-config] OK`. |
| **I4** | Spec & Multilingual README Sync | **PASS** | `Specification.md` (Sections 5.8, 5.9, 10), `code_review/OM7Ctrl_20270101.md`, `README.md`, `README_TW.md`, and `README_JA.md` all reflect OM7 features, rear-camera `invertPan`/`invertTilt` defaults, scan radio buttons, `<deviceName> offline` subtitle, 2-line speed chips, live Pan/Tilt readout, and landscape joystick layout. |
| **I5** | Version, Service Worker & Contributor Metadata | **PASS** | `docs/viewer/sw.js` bumped to `cammonitor-viewer-v15` (clearing stale caches for updated HTML/CSS/JS). `app/build.gradle.kts` `appVersionName = "2.0.3"` valid; no new contributors added. |

---

## Phase 5 — Automated Tests, R8 Release Build & Coverage Audit (`T1`–`T5`)

| ID | Check | Status | Evidence & Notes |
|---|---|---|---|
| **T1** | Android JVM Unit Tests | **PASS** | `.\gradlew.bat testDebugUnitTest`: **223 tests across 37 suites — 0 failed, 0 errors, 0 skipped** (including `Om7GimbalManagerTest`, `ControlCommandGimbalTest`, `LocaleResourcesTest`, `WebViewerCryptoInteropTest`). |
| **T2** | Web Viewer Tests & Config Sync | **PASS** | `node scripts/sync-web-config.mjs --check`: `[sync-web-config] OK`. `node --test docs/viewer/test/*.test.js`: **52/52 passed (0 failed, 0 skipped)**. |
| **T3** | Release R8 Build & Lint | **WARN** | `.\gradlew.bat lintDebug assembleRelease`: **BUILD SUCCESSFUL** (R8 `minifyReleaseWithR8` + `lintVitalRelease` clean, only pre-existing benign `BlockHoundIntegration` warning). Two minor warnings flagged: **(P3)** `lintDebug` reported 1 `ModifierParameter` warning at `GimbalThumbstick.kt:108` (`modifier: Modifier = Modifier` should precede `stickSize` / `onDragActiveChange`), and Kotlin compiler flagged unused `runCatching` return values (`Om7GimbalManager.kt:167`, `GimbalSettingsScreen.kt:144,151`) and deprecated `Icons.Default.BluetoothSearching` (`GimbalSettingsScreen.kt:470`). |
| **T4** | Regression Test Gap Audit | **WARN** | Core lease, deadman, scan filter, Go Home (`04/3A` exclusion), and JSON bounds have solid tests. **Missing unit test coverage (P2):** (1) `GIMBAL_MOVE.speed` override & restore-on-stop/deadman/disconnect; (2) 30 Hz (`33 ms`) burst guard + monotonic clock edge case; (3) `handleSetHome` lease check, `handleRecenter`, `handleCancel`, `asleep`, `handleActive`, and `onBluetoothStateChanged(false)`; (4) `WebRtcViewerSession.moveGimbal` 16 KB `bufferedAmount` backpressure drop in `docs/viewer/test/webrtc.test.js`; (5) `GimbalManager` decoupling of `attitude` flow from `uiState`. |
| **T5** | Live Device Verification | **N/A** | Read-only code audit. `adb devices` shows Pixel 6 Pro (`192.168.100.107:5555`) attached with the pre-review debug APK; live re-verification should be run after fixing `P1`/`P2` items. |

---

## Remediation Verification (2027-01-01)

All `P1` (6), `P2` (6), and `P3` (5) findings above have been resolved and verified:
- `node scripts/sync-web-config.mjs --check` → **OK**
- `node --test docs/viewer/test/*.test.js` → **53/53 passed** (`0` failed, `0` skipped)
- `.\gradlew.bat testDebugUnitTest` → **227/227 passed across 37 suites** (`0` failed, `0` errors, `0` skipped)
- `.\gradlew.bat lintDebug` → **0 issues** (`ModifierParameter` resolved)
- `.\gradlew.bat assembleDebug assembleRelease` → **BUILD SUCCESSFUL** (`0` compiler warnings across gimbal files; R8 release APK `Camonitor-v2.0.3-20270101_180832.apk`)
- **Post-fix verdict:** **APPROVE**
