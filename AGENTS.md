# CamMonitor — AI Agent Working Guide (AGENTS.md)

Welcome to **CamMonitor**. This guide serves as the definitive reference for autonomous AI agents and coding assistants collaborating on this repository.

---

## 1. Core Operating Directives

1. **Mandatory Specification Review**:
   - [`Specification.md`](file:///E:/Antigravity/CamMonitor/Specification.md) is the **single authoritative source of truth** for CamMonitor's architecture, tech stack, directory structure, security protocols, data models, and UI flows.
   - Before designing, implementing, refactoring, or reviewing any code, agents **MUST read `Specification.md`** to fully understand the project architecture and domain constraints.
   - Any architectural change, UI adjustment, protocol update, or new feature MUST be reflected in [`Specification.md`](file:///E:/Antigravity/CamMonitor/Specification.md).
2. **Concrete Implementations Only**:
   - Never provide vague or high-level hand-waving. Provide exact code, file paths, diffs, and precise terminal commands.
   - Preserve existing code comments, docstrings, and formatting conventions unless explicitly asked to modify them.
3. **Strict Commit & Push Policy**:
   - **NEVER** execute `git commit` or `git push` automatically. Always ask or wait for explicit user approval before committing or pushing.
4. **Multilingual README Synchronization**:
   - Whenever user workflows, pairing procedures, UI controls, runtime permissions, or feature behaviors change, immediately update all public README files: [`README.md`](file:///E:/Antigravity/CamMonitor/README.md) (English), [`README_TW.md`](file:///E:/Antigravity/CamMonitor/README_TW.md) (Traditional Chinese), and [`README_JA.md`](file:///E:/Antigravity/CamMonitor/README_JA.md) (Japanese).
   - Keep feature descriptions, operational steps, and localized terminology aligned across all three documents.
5. **Mandatory Test Coverage & PR Verification**:
   - Write dedicated unit test cases for any new or modified logic, data models, crypto operations, protocol envelopes, or resource mappings (under `app/src/test/java/com/a0soft/gphone/camonitor/`).
   - Run `.\gradlew.bat testDebugUnitTest` to ensure 100% test pass rate.
   - When generating or opening a Pull Request (PR), execute the test suite and explicitly append the test execution command, total test count, and pass results directly into the PR description.

---

## 2. Internationalization (i18n) Rules

CamMonitor strictly supports four locales:
1. `app/src/main/res/values/strings.xml` (Default / English)
2. `app/src/main/res/values-b+zh+Hant/strings.xml` (Traditional Chinese)
3. `app/src/main/res/values-b+zh+Hans/strings.xml` (Simplified Chinese)
4. `app/src/main/res/values-ja/strings.xml` (Japanese)

> [!IMPORTANT]
> **Strict Key Parity Requirement**:
> Any string resource key added, modified, or removed in `values/strings.xml` MUST be updated across all 4 resource files.
> This parity is automatically checked and enforced by `LocaleResourcesTest.kt`. If any locale misses a key, the test suite will fail.

---

## 3. Contributor Tracking Workflow

When PRs are merged or new contributors contribute to CamMonitor:

1. **Extract Metadata**:
   - Inspect Git log or GitHub PR metadata: `git log --format='%aN <%aE>' | sort -u`.
   - Identify: Display Name, GitHub Handle (`@username`), GitHub Profile URL, and contribution area.
2. **Update Code & Resources**:
   - In [`AboutScreen.kt`](file:///E:/Antigravity/CamMonitor/app/src/main/java/com/a0soft/gphone/camonitor/ui/about/AboutScreen.kt): Append `ContributorInfo` to `CONTRIBUTORS` list.
   - In all 4 `strings.xml` files: Add localized `about_contributor_<username>_role`.
   - In [`Specification.md`](file:///E:/Antigravity/CamMonitor/Specification.md): Update Section 5.7 ("Contributors Card").
3. **Verify**:
   - Run `.\gradlew.bat testDebugUnitTest` to guarantee `LocaleResourcesTest` passes.

---

## 4. Build, Test & Device Execution Commands

All commands run via PowerShell on Windows.

### Compilation & Unit Tests
```powershell
# Run all Android JVM unit tests (199+ tests covering crypto, signaling, models, i18n parity, permissions)
.\gradlew.bat testDebugUnitTest

# Run all Web Viewer unit tests (45+ tests) & verify shared config sync
node scripts/sync-web-config.mjs --check
node --test docs/viewer/test/*.test.js

# Assemble debug & release (R8) APKs
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease

# Output APK path patterns:
# app/build/outputs/apk/debug/Camonitor-v<VERSION>-<TIMESTAMP>-debug.apk
# app/build/outputs/apk/release/Camonitor-v<VERSION>-<TIMESTAMP>.apk
```

### ADB Device Operations
Default Android SDK platform-tools path: `E:\Android\Sdk\platform-tools\adb.exe`

```powershell
# Check connected devices
& "E:\Android\Sdk\platform-tools\adb.exe" devices

# Discover dynamic wireless ADB TLS port (e.g., Pixel 6 Pro)
& "E:\Android\Sdk\platform-tools\adb.exe" mdns services

# Install latest debug APK
$apk = Get-ChildItem app\build\outputs\apk\debug\*.apk | Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
& "E:\Android\Sdk\platform-tools\adb.exe" -s <DEVICE_ID> install -r $apk

# Launch MainActivity
& "E:\Android\Sdk\platform-tools\adb.exe" -s <DEVICE_ID> shell am start -n com.a0soft.gphone.camonitor/.MainActivity
```

---

## 5. Critical Domain & Architecture Gotchas

1. **CameraX Sensor Coordinate Space**:
   - Resolution selection must account for sensor orientation (e.g. natural landscape sensor vs portrait device display). Never force 1:1 or narrow aspect ratios that collapse CameraX into fallback `192x108` mode.
2. **WebRTC Hardware Codec & Rotation**:
   - WebRTC frames are rotated via hardware OpenGL texture matrices in a proxy `VideoSink`.
   - Always call `SurfaceViewRenderer.release()` and unbind camera providers when composables are disposed (`DisposableEffect`).
3. **Foreground Service vs Activity Lifecycle**:
   - Camera streaming runs in `CameraMonitorService`. Tearing down the UI `MainActivity` or navigating back MUST NOT terminate camera broadcasting or clean up `AppLogger` disk logging while `CameraMonitorService.isRunning == true`.
4. **Log Verbosity & Thermal Control**:
   - The top bar bug icon (`Icons.Default.BugReport`) opens the verbosity menu (`Verbose (DEBUG)` vs `Standard (INFO)`).
   - High-rate frame logs must be checked against `AppLogger.minLevel` to avoid disk fill and thermal throttling on older devices.
5. **Display Keep-Awake & Black Screen Power (Gotcha #1)**:
   - `FLAG_KEEP_SCREEN_ON` MUST be held ONLY while unlocked (`!isLocked`).
   - When entering the OLED Black Screen (`isLocked == true`), `FLAG_KEEP_SCREEN_ON` MUST be released. Even on OLED panels displaying pure black (`#000000`) at 0.01 brightness, keeping `FLAG_KEEP_SCREEN_ON` blocks Android display suspend (`mHoldingDisplaySuspendBlocker`), burning ~180-240 mA continuously and preventing the SoC from entering deep sleep.
   - The touch guard is enforced by Compose `pointerInput` (`BlackScreenUnlockPolicy`) and does NOT depend on keeping the display awake.
6. **Dynamic WifiLock Lifecycle (Gotcha #2)**:
   - `WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY` / `HIGH_PERF`) MUST NOT be held continuously during 0-viewer standby.
   - Holding `WifiLock` disables 802.11 DTIM power save polling, forcing the Wi-Fi radio to stay awake 100% of the time (~60-80 mA continuous drain).
   - Acquire `WifiLock` ONLY when `activeViewersCount > 0` (active WebRTC video/audio streaming); release it when `activeViewersCount == 0`. MQTT TLS signaling keepalive (30s) functions reliably over standard 802.11 DTIM sleep.
7. **Android 17 Local Network Protection & Permission Label (Gotcha #3)**:
   - `targetSdk = 37` enforces runtime `android.permission.ACCESS_LOCAL_NETWORK` on both Camera (PA) and Viewer (PB) for same-LAN WebRTC UDP/ICE packets.
   - In Android 17's UI and Settings, this permission belongs to `NEARBY_DEVICES` and is shown to users as **Nearby devices** (`鄰近裝置` / `附近设备` / `付近のデバイス`) — NEVER instruct users to look for a `"Local Network"` setting on Android.
8. **Signaling Lifecycle Epoch Race on Rapid Camera Switch (Gotcha #4)**:
   - NEVER launch a detached `CoroutineScope(Dispatchers.IO).launch { signalingClient.stopListening() }` on UI exit/dispose.
   - Always invoke synchronous `signalingClient.stopListeningAsync()` on the caller thread so `SignalingLifecycleGate` advances the epoch immediately before navigating away, preventing an earlier camera's delayed disconnect from killing the next camera's MQTT connection.
9. **Singleton WebRTC StateFlow Replay & Peer/Generation Isolation (Gotcha #5)**:
   - Always reset `WebRtcManager` connection state (`_connectionState` and `_peerConnectionState`) to `NEW` in `closePeer()`, `closeAll()`, and `createPeerConnection()`, and reset `_remoteStreamFps` in `closeAll()`.
   - Gate all Viewer UI collectors (`peerConnectionState`, `dataChannelCommands`, `incomingMessages`) strictly by `peerId` + `generation` (or `attemptSid`), and key `ViewerModeScreen` with `key(selectedCameraDeviceId)` in `MainActivity`.

---

## 6. Complete Code Review Checklist & Protocol

When the user asks to **"do a code review according to AGENTS.md's complete code review checklist"** (or requests a full/PR/release audit), the agent **MUST** load and execute the workspace skill [`.agents/skills/cammonitor-code-review/SKILL.md`](file:///E:/Antigravity/CamMonitor/.agents/skills/cammonitor-code-review/SKILL.md) together with its itemized checklist [`.agents/skills/cammonitor-code-review/references/checklist.md`](file:///E:/Antigravity/CamMonitor/.agents/skills/cammonitor-code-review/references/checklist.md).

### Mandatory Step-by-Step Execution Discipline
- **Read-Only Audit First**: Write findings to `code_review/CodeReview_<YYYYMMDD>.md`; do not modify code during the review unless explicitly instructed.
- **One Phase at a Time**: Register all 7 phases in `update_steps` and complete them strictly in order, persisting each phase's findings to the report before starting the next phase so nothing is mixed up or skipped.
- **Zero Silent Skips**: Every single checklist ID below MUST appear in the report with `[PASS | FAIL | WARN | N/A]` and exact `file:line` or command evidence.

### Checklist Domains Overview (32 Checks across 7 Phases)
1. **Phase 0 — Scope, Spec Baseline & Automated Precheck**: Read `Specification.md`, inspect `git status`/`git diff`, and run [`.agents/skills/cammonitor-code-review/scripts/precheck.ps1`](file:///E:/Antigravity/CamMonitor/.agents/skills/cammonitor-code-review/scripts/precheck.ps1).
2. **Phase 1 — Concurrency, Lifecycle & State Machine (`C1`–`C7`)**: Detached coroutine cleanup races, singleton `StateFlow` replay leaks, `peerId`/`generation`/`sid` isolation, mutex TOCTOU/cancellation, swallowed failure returns & retry storms, mandatory 3-scenario adversarial timing walkthrough (`Cam A → Back → Cam B`, rapid retry/network drop, background/recreate with active FGS), and hardware/native disposal.
3. **Phase 2 — Security, Cryptography & Protocol v2 (`S1`–`S9`)**: Strict v2 metadata privacy, key custody/non-extractability & log hygiene, directional ECDH + HKDF + AES-GCM AAD, anti-replay/rate-limit/DoS caps, pairing `FLAG_SECURE`/PoP/key pinning, TLS/WSS broker allowlist, Web Viewer CSP/SRI/XSS, Android Manifest/IPC/update checker, and R8/ProGuard release integrity.
4. **Phase 3 — Platform, TargetSDK, Browser & Media/Power (`P1`–`P6`)**: Android API 28–37 compliance, permission UX & real OS label accuracy (`Nearby devices` / `鄰近裝置`), Chrome LNA & iOS Safari PWA compatibility, OLED Black Screen & dynamic `WifiLock` power gotchas, CameraX/WebRTC transceiver & PTT audio pipeline, and upgrade/migration safety.
5. **Phase 4 — i18n, Config Parity & Documentation Sync (`I1`–`I5`)**: Android 4-locale parity, Web Viewer 4-locale parity, `cammonitor.config.json` sync, `Specification.md` + `README.md`/`README_TW.md`/`README_JA.md` alignment, and version/`sw.js`/contributor metadata.
6. **Phase 5 — Automated Tests, R8 Release Build & Coverage Audit (`T1`–`T5`)**: Run `sync-web-config.mjs --check`, `node --test docs/viewer/test/*.test.js`, `.\gradlew.bat testDebugUnitTest`, `.\gradlew.bat assembleRelease`, audit regression test gaps, and optionally verify on connected ADB devices.
7. **Phase 6 — Consolidated Verdict & Prioritized Action Plan**: Finalize `P0`–`P3` severity-ranked findings with concrete diffs/fixes and overall verdict (`APPROVE` / `APPROVE WITH NOTES` / `CHANGES REQUESTED`).

---

## 7. Git Workflow (Local Feature Branch + Squash to `main`)

To keep GitHub's `main` history clean while allowing unlimited local WIP commits:

1. **Start a feature/fix**: Never commit WIP directly on `main`. Always branch locally first:
   - `git checkout main; git pull --ff-only; git checkout -b feat/<short-name>` (or `fix/<short-name>`).
2. **Save local WIP checkpoints** (only when explicitly asked by the user):
   - Stage and commit locally on the current feature branch (never push the feature branch unless the user asks for a temporary remote backup).
3. **Land to `main` (squash & push)** (only when explicitly asked by the user):
   - Verify current branch is **not** `main` and working tree is clean (or confirm with the user).
   - Run:
     ```powershell
     $branch = git branch --show-current
     git checkout main
     git pull --ff-only
     git merge --squash $branch
     git commit -m "<type>: <concise summary>"
     git push origin main
     git branch -D $branch
     ```
   - Never push if tests/checks required for the change are failing or if `merge --squash` produces conflicts (stop and report conflicts).
4. **Fallback (if WIP commits were accidentally made on local `main` and not yet pushed)**:
   - Only when explicitly asked by the user: `git reset --soft origin/main`, then create 1 clean commit and push `origin main`.
5. **Respect Strict Commit & Push Policy (Section 1.3)**:
   - **NEVER** run `git commit` or `git push` automatically—only execute steps 2–4 when explicitly prompted by the user.
