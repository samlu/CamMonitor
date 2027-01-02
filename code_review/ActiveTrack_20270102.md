# ActiveTrack — User Model & Functional Specification

- **Feature Branch:** `feat/active-track`
- **Target Repo:** `CamMonitor` (Android Viewer + Web Viewer evaluation)
- **Dependency Prerequisite:** Existing `Om7Ctl` remote gimbal control (`io.github.samlu:om7lib:1.0.1` + Protocol v2 DataChannel commands `GIMBAL_MOVE`, `GIMBAL_STOP`, `GIMBAL_GO_HOME`, `GIMBAL_RECENTER`, `GIMBAL_STATUS`)
- **Status:** Phase 1 (Android Viewer) Implemented & Hardware-Verified (Pixel 10 Pro + Pixel 6 Pro + OM7); Phase 2 (Web Viewer) Implemented & Unit-Tested (awaiting browser live test)

## Requirements
- Runs **strictly on Viewer devices (`PB`)** — Camera device (`PA`) is often an older phone without enough RAM/CPU to run ML inference.
- **Only available when OM7 gimbal feature is enabled** (`gimbalStatus.available == true`).
- Turning on ActiveTrack first overlays **all identified live objects** (e.g., human, animal, etc.); user **taps one object** to start tracking.
- While tracking, the Viewer automatically steers the OM7 gimbal to keep the active object centered on screen.
- **Tapping the active object** switches back to the **untracked / selecting state** and shows all identified live objects again (ActiveTrack remains ON until explicitly turned OFF).
- Uses a **free-of-charge 3rd-party object detection / tracking library** (compatible with CamMonitor's Apache 2.0 license).
- Evaluates whether ActiveTrack can also be added to the **Web Viewer** or should be **Android Viewer only**.

---

## 1. User Model (End-to-End Journeys)

### Journey A — Eligibility & Discovery (Zero Clutter Without OM7)
1. Viewer connects to a paired camera and enters live streaming.
2. **Camera without OM7 (`gimbalStatus.available == false`):** The **ActiveTrack** button does **not appear** at all (zero HUD clutter, zero ML runtime loaded, zero extra CPU/RAM).
3. **Camera with OM7 enabled & paired (`gimbalStatus.available == true`):**
   - A compact **ActiveTrack toggle button** (target/reticle icon) appears next to the **Gimbal** button in the Viewer bottom HUD.
   - If the camera's OM7 is currently **offline / asleep / busy / handle-active**, the ActiveTrack button is shown **dimmed** (tapping shows a brief reason such as *"OM7 offline"* rather than spinning an idle detector).
   - **Camera phone (`PA`)** has zero ActiveTrack UI and runs zero ML code.

### Journey B — Enabling ActiveTrack & Choosing a Subject (`OFF → SELECTING`)
1. User taps the **ActiveTrack** button in the Viewer bottom HUD.
2. On first activation, the on-device detector initializes lazily (~150–400 ms on Android; ~1–2 s first download on Web if enabled) with a brief *"Starting ActiveTrack…"* pill.
3. Viewer enters **`SELECTING`** state:
   - Live bounding boxes appear over detected subjects on the video stream (e.g., `Person 92%`, `Dog 88%`, `Cat 84%`).
   - Static background furniture (`chair`, `couch`, `tv`, `bed`, `potted plant`, etc.) is filtered out by default so the screen isn't buried in false tap targets (see Section 10 Q2 for optional *All Objects* toggle).
   - A compact floating status pill displays: *"Tap an object to track"* (or *"Looking for subjects…"* if the scene is empty).
   - Tapping **empty video space** outside any box still toggles HUD visibility normally; tapping **inside any box** selects that subject without hiding the HUD.

### Journey C — Active Visual Tracking (`SELECTING → TRACKING`)
1. User taps a detected object box (e.g., `Dog`).
2. Crisp tactile/visual lock confirmation fires; Viewer enters **`TRACKING`** state:
   - The locked subject switches to a bright **green (`StatusLive`) corner-bracket reticle** labeled `Tracking: Dog` (with a subtle *"Tap to untrack"* hint).
   - All other non-selected bounding boxes hide so the live video remains uncluttered.
   - As the dog walks left, right, closer, or jumps up, the Viewer computes normalized offset from screen center and automatically sends throttled `GIMBAL_MOVE` commands over the existing WebRTC DataChannel to pan/tilt the OM7 smoothly until the subject sits inside the center deadband (`GIMBAL_STOP`).
   - For `Person`, framing targets the **nose tip** (`~26%` down from box top, smoothly blended to `<= 15%` for `box.top < 10%` so standing up with a clipped head tilts back up immediately without step discontinuities); for animals and other objects, framing targets the box center (`50%`).

### Journey D — Untracking & Switching Targets (`TRACKING → SELECTING`)
1. User **taps the active green bounding box** (or taps a compact `Untrack` icon on the status pill).
2. Viewer immediately sends `GIMBAL_STOP` so the OM7 smoothly halts, releases tracking lock, and returns to **`SELECTING`**:
   - ActiveTrack **stays ON** — all live detected object boxes reappear immediately so the user can tap a different subject (e.g., switch from `Dog` to `Person`).

### Journey E — Turning ActiveTrack Off (`SELECTING / TRACKING → OFF`)
1. User taps the **ActiveTrack** toggle button in the bottom HUD again (or exits Viewer Mode / backgrounds the app / loses WebRTC connection).
2. Viewer immediately sends `GIMBAL_STOP`, clears all overlays, stops video frame sampling, and releases detector worker resources (`0%` idle CPU/battery).

### Journey F — Handling Real-World Interruptions
| Event During `TRACKING` | User-Visible Behavior |
|---|---|
| **Target briefly occluded / blurred (`0–3 s`)** | Gimbal stops after `300 ms` (never pans blindly into a wall). Reticle turns dashed amber (*"Searching…"*). If the same class reappears near the predicted area within `3.0 s`, lock resumes seamlessly. |
| **Target leaves frame `> 3.0 s`** | Auto-untracks back to **`SELECTING`** (shows all live boxes) with a brief status hint (*"Target lost — tap an object to track"*). ActiveTrack stays ON. If no new object is tapped within **`15.0 s`** total from target loss (`12.0 s` after entering `SELECTING`) and OM7 is `CONNECTED && !asleep && !handleActive && !busy`, Viewer emits a one-shot **`GIMBAL_GO_HOME`** when `gimbalStatus.hasHome == true`, or **`GIMBAL_RECENTER`** (center position) when `gimbalStatus.hasHome == false`. Manual untrack (tapping active box) does **not** trigger auto-return. |
| **Manual OM7 control mutual exclusion** | **Strict mutual exclusion:** While ActiveTrack is ON (`state != OFF`), the Viewer HUD **Gimbal** toggle button is disabled/dimmed and the manual joystick panel is closed. Conversely, while the manual **Gimbal** joystick panel is open (`isGimbalPanelOpen == true`), the **ActiveTrack** toggle button is disabled/dimmed. |
| **Someone grabs physical OM7 handle (`handleActive = true`)** | ActiveTrack pauses sending commands, shows amber pill (*"Paused — OM7 handle active"*), and resumes automatically once handle is released. |
| **Another paired viewer grabs OM7 lease (`busy = true`)** | ActiveTrack pauses sending commands, shows amber pill (*"Paused — in use by another viewer"*). |
| **OM7 folds/sleeps or disconnects** | ActiveTrack sends no commands, shows *"Paused — OM7 offline / standby"*, and stops tracking cleanly. |
| **Viewer rotated (`0°/90°/180°/270°`) or `Fit/Fill` toggled** | Bounding boxes stay pixel-aligned to the video, and gimbal Pan/Tilt vectors inverse-rotate automatically so steering never reverses or swaps axes. |
| **App backgrounded / screen locked / network drops** | Immediately sends `GIMBAL_STOP` and turns ActiveTrack OFF (Camera's existing `450 ms` deadman timer guarantees hardware halt even if Viewer crashes abruptly). |

---

## 2. State Machine

```mermaid
stateDiagram-v2
    [*] --> OFF
    OFF --> INITIALIZING : Tap ActiveTrack ON (gimbal connected)
    INITIALIZING --> SELECTING : Detector ready
    INITIALIZING --> OFF : Init failed / User toggles OFF / Disconnect

    SELECTING --> TRACKING : Tap detected object box
    SELECTING --> OFF : Toggle ActiveTrack OFF / Disconnect / ON_PAUSE

    TRACKING --> LOST_GRACE : Active target missing from frame
    LOST_GRACE --> TRACKING : Re-acquired within 3.0s
    LOST_GRACE --> SELECTING : Timeout > 3.0s (GIMBAL_STOP; arm 15s GoHome/Recenter)

    TRACKING --> PAUSED : handleActive / busy / asleep / offline
    PAUSED --> TRACKING : Blocker cleared (target still locked)
    PAUSED --> SELECTING : Tap active box / target lost

    TRACKING --> SELECTING : Tap active object box (sends GIMBAL_STOP)
    TRACKING --> OFF : Toggle ActiveTrack OFF / Disconnect / ON_PAUSE
    LOST_GRACE --> OFF : Toggle ActiveTrack OFF / Disconnect / ON_PAUSE
    PAUSED --> OFF : Toggle ActiveTrack OFF / Disconnect / ON_PAUSE
```

---

## 3. Free 3rd-Party Library Evaluation

### 3.1 Android Viewer Candidates

| Library & Model | License / Cost | Detects Humans & Animals Out-of-the-Box? | Built-in `trackingId`? | Android 15–17 16 KB Page Size | APK Size Delta | Verdict |
|---|---|---|---|---|---|---|
| **MediaPipe Tasks Vision (`com.google.mediapipe:tasks-vision:0.10.35`) + `efficientdet_lite0_int8.tflite`** | **Apache 2.0** (free, matches CamMonitor) | **Yes** — 80 COCO classes (`person`, `dog`, `cat`, `bird`, `horse`, `sheep`, `cow`, `bear`, `car`, `bicycle`, etc.) | Pair with ~150-LOC pure Kotlin IoU + velocity tracker (unit-testable on JVM) | **Yes** (supported since `v0.10.26`) | **~9–11 MB** (JNI + 4.6 MB `.tflite` asset) | **Recommended** — cleanest API, zero Google Play Services, Apache 2.0, exact same model works on Web |
| **Google ML Kit Object Detection (`com.google.mlkit:object-detection:17.0.2`)** | Free (proprietary Google SDK ToS) | **No** — default coarse classifier only outputs *Home goods / Fashion / Food / Plants / Places* (no `person` or `animal` labels!). Requires bundling a custom `.tflite` anyway (`object-detection-custom`), capped at 5 objects | Yes | Yes | ~7–12 MB + custom model | **Not recommended** — fails human/animal labeling without custom model and adds proprietary ToS |
| **LiteRT (`com.google.ai.edge.litert:litert`) + `efficientdet_lite0_int8.tflite`** | **Apache 2.0** (free) | **Yes** (80 COCO classes) | Write IoU tracker | **Yes** | **~5–7 MB** (smallest) | **Strong runner-up** — ~3–4 MB smaller APK than MediaPipe, slightly more manual preprocessing/NMS code |
| **Ultralytics YOLOv8n / YOLO11n** | **AGPL-3.0** (commercial license required to stay Apache 2.0) | Yes | External tracker | Via LiteRT/ONNX | ~6–10 MB | **Rejected** — AGPL-3.0 conflicts with CamMonitor's Apache 2.0 license |
| **OpenCV CSRT / KCF Tracker** | Apache 2.0 | **No** (no object discovery) | Single-box only | Varies | ~15–25 MB | **Not suitable alone** |

**Android Recommendation:** **`com.google.mediapipe:tasks-vision:0.10.35`** + **`efficientdet_lite0_int8.tflite`** (~4.6 MB, 320×320 RGB, INT8, Apache 2.0) + a pure-Kotlin **`ActiveTrackEngine`** (multi-object IoU/centroid tracker + damped PD gimbal servo controller).
- Zero Google Play Services dependency (consistent with CamMonitor's zero-GMS philosophy).
- Native 16 KB page-size alignment verified (`>= 0.10.26`) for `targetSdk = 37`.
- **Why stay on `0.10.35` instead of `1.5.0`:** While `tasks-core:1.5.0` shrinks itself slightly (`18.0 MB` vs `20.4 MB` AAR via ThinLTO/ICF), it adds two new runtime dependencies (`litert:2.4.2` `7.74 MB` + `litert-gpu:2.4.2` `4.73 MB` AARs = `+12.47 MB` raw AAR overhead) plus `datatransport` telemetry runtime (`transport-backend-cct:3.1.0` + `transport-runtime:3.1.0`, vs `transport-api:3.0.0` only in `0.10.35`), while still depending on `flogger:0.6` and `protobuf-javalite:4.26.1`. Because ActiveTrack uses its own hardware-tuned tracker/servo and only needs `ObjectDetector`, `0.10.35` stays leaner and avoids unnecessary R8/telemetry risk.
- All tracking, hit-testing, rotation math, and PID/PD control logic live in pure Kotlin classes with **100% JVM unit test coverage** (`.\gradlew.bat testDebugUnitTest`).

---

### 3.2 Web Viewer Feasibility Evaluation (`docs/viewer/`)

**Verdict: YES — Web Viewer ActiveTrack is technically feasible and works well, with 3 explicit trade-offs.**

#### How It Works on Web
- **`@mediapipe/tasks-vision`** (Apache 2.0, compiled C++/WebAssembly + SIMD + optional WebGL/GPU delegate) consumes the existing `<video id="remote-video">` element directly via `detector.detectForVideo(videoEl, performance.now())`.
- Runs **100% client-side in the browser** — zero video frames leave the user's device; emits the exact same `activeSession.moveGimbal(yaw, pitch, speed)` / `stopGimbal()` commands.
- Uses the **exact same `efficientdet_lite0_int8.tflite` model** and a mirrored pure-JS `docs/viewer/src/tracker.js` (IoU tracker + PD servo controller), unit-tested in `node --test`.
- **Expected performance:**
  - Desktop Chrome / Edge / Firefox / Safari: **15–30+ FPS** easily (we throttle to **8–10 Hz**, matching the 15 FPS stream).
  - Android Chrome: **8–12 Hz** smoothly.
  - iPhone / iOS Safari PWA: **5–8 Hz** on recent iPhones; higher battery/thermal load on older iPhones (`< iPhone 13`).

#### 3 Trade-Offs to Approve Before Adding to Web Viewer
1. **CSP relaxation (`docs/viewer/index.html`):**
   - Running WebAssembly requires adding **`'wasm-unsafe-eval'`** to `script-src` in `index.html`.
   - Security impact: `'wasm-unsafe-eval'` **does NOT enable JS `eval()` or inline scripts** (`'unsafe-eval'` / `'unsafe-inline'` remain strictly forbidden). It is safe and standard for client-side WASM, and requires updating `config.test.js` + `Specification.md`.
2. **Offline / Vendored Asset Size (`~10 MB`):**
   - CamMonitor's security policy (`S7` / `vendor/VERSIONS.txt`) avoids unpinned external CDNs.
   - Vendoring `@mediapipe/tasks-vision` JS + WASM (`~5.5 MB`) + `efficientdet_lite0_int8.tflite` (`4.6 MB`) under `docs/viewer/vendor/mediapipe/` adds **~10 MB** to the Git repository (GitHub Pages limit is 1 GB, so well within limits).
   - **Must be lazy-loaded ONLY when the user toggles ActiveTrack ON** (explicitly excluded from `sw.js` `APP_SHELL_URLS`), so regular Web Viewer users incur **0 KB** extra startup download; once loaded, it is cached locally in the Cache API for instant reuse.
3. **WASM native memory cleanup:**
   - Must always call `detector.close()` when ActiveTrack is turned OFF, on `exitViewer()`, and on `pagehide` to prevent browser tab memory leaks.

#### Scope Options
- **Option A (Recommended — Two-Step Delivery):** Build & live-verify **Android Viewer first** on `feat/active-track` (locks down detection quality, framing, and OM7 PD tuning on real hardware), then port the proven tracker + PD parameters to **Web Viewer** (lazy-loaded vendored MediaPipe WASM) before squashing to `main` (or as a quick follow-up PR).
- **Option B (Android Viewer Only):** Ship Android Viewer only, keeping `docs/viewer/` ultra-lightweight (`< 500 KB`) with zero WASM/CSP changes.
- **Option C (Both Simultaneously):** Implement Android + Web Viewer together in one pass.

---

## 4. Architecture & Data Flow

### 4.1 Zero Camera-Side (`PA`) Impact
ActiveTrack reuses CamMonitor's existing Protocol v2 DataChannel commands (`GIMBAL_MOVE`, `GIMBAL_STOP`, `GIMBAL_GO_HOME`, `GIMBAL_RECENTER`, `GIMBAL_STATUS`):
- **No Camera APK changes required.**
- **No Protocol v2 wire changes.**
- Every Camera-side safety guarantee (`450 ms` deadman timer, single-controller lease, `30 Hz` burst guard, physical handle priority, asleep/folded protection, `0.2 s` BLE watchdog, `±120 °/s` safety ceiling, zero Roll / zero `04/3A`) remains enforced unconditionally on `PA`.

### 4.2 Android Viewer Pipeline

```mermaid
flowchart LR
    VR["WebRtcManager.remoteVideoSink\n(15 FPS hardware frame)"] -->|"Sampled @ ~7.5 Hz\nONLY when ActiveTrack ON\n(drop-oldest if busy)"| CONV["FrameSampler\nI420/Texture -> 320px upright Bitmap\n(frame.rotation + userRot)"]
    CONV -->|"Dispatchers.Default"| MP["MediaPipe ObjectDetector\nefficientdet_lite0_int8.tflite\n(Apache 2.0, CPU/GPU)"]
    MP -->|"Raw Detections [0..1]"| TRK["ActiveTrackEngine\n1. Class filter + EMA smooth\n2. IoU/centroid trackId matcher\n3. Locked target state machine"]
    TRK -->|"StateFlow<ActiveTrackUiState>"| UI["ViewerModeScreen\nActiveTrackOverlay Canvas\n(aligned w/ Fit/Fill + tap hit-test)"]
    TRK -->|"Inverse-rotate by -userRot\n-> Damped PD + curve compensation"| CMD["WebRtcManager.sendDataChannelCommand\nGIMBAL_MOVE(yaw, pitch, speed) / GIMBAL_STOP"]
```

#### Non-Blocking Frame Extraction (`WebRtcManager.kt`)
- Add an optional `@Volatile var remoteFrameSampler: ((VideoFrame) -> Unit)? = null` callback invoked inside `remoteVideoSink` **only when non-null** (zero overhead when ActiveTrack is OFF).
- Inside `ActiveTrackFrameExtractor`:
  - Enforce `minSampleIntervalMs = 125L` (`~8 Hz`; analyzes roughly every 2nd frame of CamMonitor's 15 FPS stream).
  - Guard with `AtomicBoolean(false)` (`isProcessing`): if the previous inference is still running, return immediately **without** calling `frame.buffer.toI420()` or allocating any memory — WebRTC's render thread never stalls.
  - Retain the `VideoFrame.Buffer` (`buffer.retain()`) and immediately dispatch conversion + inference to a single-thread background executor (`Dispatchers.Default.limitedParallelism(1)`), calling `buffer.release()` in a `finally` block (preventing native WebRTC buffer leaks!).
  - Convert to a compact upright `Bitmap` (max dimension `320 px`) rotated by `(frame.rotation + userRot) % 360` using a reusable RGB buffer to minimize GC churn.

### 4.3 Coordinate Alignment & Rotation Math

1. **Detection & Overlay Space (`[0..1] × [0..1]` display-oriented):**
   - Because the sampled bitmap is rotated by `effectiveRot = (frame.rotation + userRot) % 360`, MediaPipe sees upright people and animals regardless of camera orientation or Viewer `Rotate` clicks.
   - Bounding boxes are normalized to `[0..1] × [0..1]` of the displayed video frame.
   - In `ViewerModeScreen.kt`, the `ActiveTrackOverlay` Canvas sits directly over `AndroidView` with the **exact same `Modifier.size(viewWidth, viewHeight)`** inside the centered `.clipToBounds()` parent. This guarantees **pixel-exact alignment** for both `Aspect Fit` and `Aspect Fill` with zero manual letterbox/crop offset errors.
   - *(On Web Viewer: the `<canvas id="active-track-canvas">` uses the exact same `computeRotatedVideoLayout()` dimensions and sits cleanly aligned to `<video id="remote-video">`.)*

2. **Display Error → Physical Gimbal Axes (`-userRot` Inverse Rotation):**
   - Let target framing point in normalized display space be `(tx, ty)`.
   - Display error from center:
     - `ex = tx - 0.5f` (`+` = target is to the right of screen center → need to pan right)
     - `ey = 0.5f - ty` (`+` = target is above screen center → need to tilt up)
   - Because manual joystick commands in CamMonitor operate in **camera-native (`userRot = 0°`) physical axes**, inverse-rotate `(ex, ey)` by `-userRot` before feeding the gimbal servo:
     | Viewer `rotationDeg` (`userRot`) | `camEx` (Pan error) | `camEy` (Tilt error) |
     |---|---|---|
     | `0°` | `ex` | `ey` |
     | `90°` CW | `-ey` | `ex` |
     | `180°` | `-ex` | `-ey` |
     | `270°` CW | `ey` | `-ex` |
   - Camera PA's existing `invertPan` / `invertTilt` settings apply transparently on the camera side (exact same convention as the manual joystick!).

---

## 5. Multi-Object Tracker & Closed-Loop Gimbal Servo Design

### 5.1 Multi-Object Association (`ActiveTrackTracker`)
- MediaPipe `ObjectDetector` outputs per-frame bounding boxes + categories + scores (no persistent IDs).
- `ActiveTrackTracker` maintains stable `trackId: Int` across frames:
  - **Confidence threshold:** `>= 0.42` for new candidates; `>= 0.30` for continuing an already-locked active target (hysteresis prevents dropouts when a person briefly turns sideways).
  - **Matching score** (same label only, greedy highest-score match): `0.65 * IoU(predBox, detBox) + 0.35 * max(0, 1 - centerDist / 0.35)` with minimum match threshold `0.22`.
  - **Velocity prediction:** Simple damped linear velocity estimate `(vx, vy)` per track helps keep lock when a subject walks rapidly across frames.
  - **Box smoothing:** EMA (`alpha = 0.50`) removes frame-to-frame detector jitter.
  - **Display persistence:** Unselected tracks linger for `400 ms` after a missed frame so boxes don't flicker away right as the user taps; the **active locked target** persists up to **`3.0 s`** in `LOST_GRACE` before auto-untracking.

### 5.2 Visual Servo Controller (`ActiveTrackServoController`)
Remote tracking over WebRTC + BLE has **`~375–500 ms`** end-to-end loop latency (plus OM7 `~360 ms` ramp-down inertia), so aggressive gain or unbraked PD oscillates. The hardware-tuned servo uses:

1. **Hysteresis Deadband & Post-Stop Braking Cooldown (Zero Micro-Hunting):**
   - **Engage threshold:** `|e| > 0.10` (`10%` of frame) to start moving from rest.
   - **Settle threshold:** `|e| < 0.055` (`5.5%` of frame) to stop moving once centered.
   - **Post-stop cooldown:** `220 ms` after emitting `GIMBAL_STOP`, small/moderate errors (`<= 0.20`) wait for OM7 inertia to settle; large errors (`> 0.20`) override immediately.
   - Once both Pan and Tilt settle inside deadband, emit a single **`GIMBAL_STOP`** and remain silent.
2. **Non-Reversing Damped PD Law (Anti-Overshoot):**
   - Smoothed error `e_s` (EMA `alpha = 0.55`).
   - Derivative term `d = clamp((e_s - e_prev) / dt, -2.0, 2.0)` damps motion as the target approaches center.
   - Raw linear desired rate `u = Kp * e_s + Kd * d` (`Kp = 1.25`, `Kd = 0.20`, linear cap `0.58` / `~23.2 °/s`), **clamped to the same sign as `e_s`** so derivative braking smoothly decelerates to zero instead of reverse-kicking backward across center.
3. **Exact `om7lib` Deadzone-Quadratic Pre-Compensation:**
   - `om7lib` maps joystick input via `dps = maxSpeed * ((|cmd| - 0.08) / 0.92)²` (deadzone `0.08`).
   - Invert it cleanly via `cmd = sign(u) * (0.08 + 0.92 * sqrt(|u|))` (capped at `0.78`), producing crisp linear physical speed across **`5–23.2 °/s`** (bridging earlier `4.0 °/s` stall and `43.7 °/s` overshoot).
4. **Fixed `MEDIUM` Speed Preset (`40 °/s`):**
   - Always emits `GimbalSpeedPreset.MEDIUM` (`40 °/s`) to eliminate abrupt `MEDIUM <-> FAST` (`40 <-> 80 °/s`) gain jumps that caused vertical oscillation on live hardware.
5. **Keepalive & Safety Stops:**
   - While actively moving, sends `GIMBAL_MOVE` at inference cadence (`~8 Hz`, `125 ms`) — well inside Camera's `450 ms` deadman window and `30 Hz` burst guard.
   - While settled inside deadband (`0, 0`), sends a single `GIMBAL_STOP` and remains silent (frees the Camera's single-controller lease immediately so another viewer or manual joystick isn't blocked!).
   - On `LOST_GRACE`, stops sending after `300 ms` (`GIMBAL_STOP`) so the gimbal never keeps spinning when a person walks behind furniture.

---

## 6. UI / UX Specification

### 6.1 Viewer HUD Controls (`ViewerModeScreen.kt` + Web Viewer)
- **Conditional Bottom Bar Layout:**
  - When **`!gimbalStatus.available`**: preserves the original compact **1-row** layout (`Rotate`, `Fit/Fill`, `Hold to Talk`, `Audio`).
  - When **`gimbalStatus.available`**: uses a clean **2-row** layout so portrait screens never clip controls — **Row 1:** `Rotate`, `Fit/Fill`, `Gimbal`, `ActiveTrack`, `Audio`; **Row 2:** centered **`Hold to Talk`** pill (`44 dp` landscape / `52 dp` portrait). `GimbalOverlayCard` adjusts bottom clearance dynamically (`116 dp` landscape / `136 dp` portrait when HUD visible; `12 dp` / `16 dp` when hidden).
- **ActiveTrack toggle button:** `FilledTonalIconToggleButton` (`Icons.Default.CenterFocusStrong`) right next to the **Gimbal** button in Row 1.
  - Hidden when `!gimbalStatus.available`.
  - **Mutually exclusive with Manual Gimbal:** Disabled (`enabled = false`, `alpha = 0.35f`) while the manual Gimbal joystick panel is open (`isGimbalPanelOpen == true`). Conversely, while ActiveTrack is ON (`state != OFF`), the manual **Gimbal** button is disabled (`enabled = false`, `alpha = 0.35f`) and the manual joystick panel cannot be opened.
  - Dimmed (`alpha = 0.45f`) when `gimbalStatus.state != "CONNECTED"` or `asleep`.
  - Highlighted (`checked = true`) while `SELECTING`, `TRACKING`, `LOST_GRACE`, or `PAUSED`.
- **Compact floating status pill** (top-center, stays visible even when HUD auto-hides while ActiveTrack is ON):
  - Top offset is **dynamically measured via `onSizeChanged`**: `8 dp` below the top HUD card (including battery row) when controls are visible, or `8 dp` below the persistent `TopEnd` compact battery badge when controls are auto-hidden — preventing overlap in all orientations and font scales.
  - `INITIALIZING`: spinner + *"Starting ActiveTrack…"*
  - `SELECTING`: cyan dot + *"Tap an object to track"* + compact filter chip (`People & Pets` / `All`) + close `×` (shows *"Returning to Home…"* / *"Returning to center…"* briefly when the 15s lost-target auto-return fires).
  - `TRACKING`: green dot + *"Tracking: Person"* + quick **`Untrack`** button + close `×`.
  - `LOST_GRACE`: amber dot + *"Target lost — searching…"* + **`Untrack`**.
  - `PAUSED`: amber dot + reason (*"Paused — OM7 handle active"* / *"Paused — another viewer"* / *"OM7 offline"*).

### 6.2 On-Video Bounding Box Overlay
- **In `SELECTING`:**
  - Rounded rectangle (`2 dp` stroke, semi-transparent white/cyan `#00E5FF`) around each detected live object.
  - Top-left compact pill inside/above box: localized label + confidence (`Person 92%`, `Dog 86%`).
  - Tap hit area expands by `12 dp` around small boxes so distant pets/people are easy to tap on a phone screen; if overlapping boxes match a tap, choose the **smallest-area box** containing the tap point (so a `Dog` standing in front of a `Person` is easily selectable!).
- **In `TRACKING`:**
  - Unselected boxes hidden; locked target renders bold **green (`StatusLive`) corner brackets** (`3 dp` stroke) + `Tracking: <Label>` pill + subtle green aiming reticle dot (`4 dp` filled circle inside `8 dp` translucent ring) drawn at `ActiveTrackServoController.framingPoint(box, label)`.
  - Tapping inside the green box (with `+12 dp` slop) untracks immediately and returns to `SELECTING`.
- **In `LOST_GRACE`:**
  - Dashed amber (`StatusWarning`) outline at last predicted box for up to `3.0 s`.
- **Auto-Hide HUD Interaction:**
  - Tapping a box to lock or unlock does **not** toggle HUD visibility (`isControlsVisible`).
  - Tapping empty background space still toggles the HUD normally.
  - Double-tapping empty background space still toggles `Aspect Fit` / `Aspect Fill`.

---

## 7. Performance, Battery & Lifecycle Safety

- **Zero Idle Cost:** When ActiveTrack is OFF, `remoteFrameSampler = null` and `ObjectDetector` is **not instantiated** (lazy init on first toggle ON, closed cleanly in `onDispose` / `cleanupViewerResources()` / `ON_PAUSE`).
- **Thermal & Battery Control:**
  - Inference runs at **`~8 Hz`** on `320 px` downscaled bitmaps (takes `~15–30 ms` on Pixel 6/10 CPU via XNNPACK/NNAPI), keeping Viewer CPU modest (`~10–15%`) without thermal throttling.
  - Drops frames cleanly whenever inference is busy — WebRTC 15 FPS playback stays butter-smooth.
- **Lifecycle & Concurrency Safety (CamMonitor Gotchas):**
  - Keyed by `targetCamera?.deviceId` inside `key(selectedCameraDeviceId)` `ViewerModeScreen` — switching cameras (`Cam A → Back → Cam B`) immediately clears `remoteFrameSampler`, closes detector, and sends `GIMBAL_STOP`.
  - `ON_PAUSE` / `DISCONNECTED` / `FAILED` / `reconnectTrigger` immediately stops ActiveTrack and emits `GIMBAL_STOP` (never leaks background inference or runaway gimbal commands).
  - Never calls `AppLogger.i` per frame — logs only discrete state transitions (`ON`, `LOCKED`, `UNTRACKED`, `TARGET_LOST`, `OFF`) at `INFO`, and per-frame servo telemetry at `DEBUG` gated by `AppLogger.minLevel`.
- **i18n & Docs:** All new strings added with 100% parity across all 4 locales (`en`, `zh-Hant`, `zh-Hans`, `ja`) on Android (and Web Viewer if included); `Specification.md` and `README*.md` updated.

---

## 8. Testing Strategy

1. **Android JVM Unit Tests (`app/src/test/.../tracking/` — 257 tests passing across 41 suites):**
   - `ActiveTrackTrackerTest`: stable `trackId` across frame motion, class-mismatch isolation, `SUBJECTS_ONLY` vs `ALL_OBJECTS` filtering, EMA smoothing, `400 ms` unselected linger, locked-target lower-score hysteresis, overlapping-box smallest-area hit testing, `+12 dp` tap slop.
   - `ActiveTrackServoControllerTest`: `person` `26%` nose-tip framing vs animal `50%` center, smooth top-clip blend sweep (`box.top < 0.10`, zero step discontinuity), crouch→stand-up clipped-head convergence, deadband hysteresis (`0.10` / `0.055`), non-reversing PD braking, `220 ms` post-stop cooldown (`override > 0.20`), exact `om7lib` `0.08 + 0.92 * sqrt(|u|)` curve & physical rate bands (`4.5–25 °/s`), `375 ms` & `500 ms` delayed-plant convergence simulations, 2D Pan/Tilt convergence under all 4 viewer rotations (`0°/90°/180°/270°`), and deadband jitter immunity (`±0.045`).
   - `ActiveTrackStateMachineTest`: `OFF ↔ SELECTING ↔ TRACKING ↔ LOST_GRACE ↔ PAUSED`, tap-to-track & tap-active-to-untrack, `300 ms` lost-stop, `3.0 s` auto-untrack, `15.0 s` lost-target auto-return (`GIMBAL_GO_HOME` when `hasHome == true`, `GIMBAL_RECENTER` when `hasHome == false`, canceled on new tap, never armed on manual untrack or blocker), gating on `gimbalStatus.available` / `CONNECTED` / `handleActive` / `busy` / `asleep`.
   - `ActiveTrackYuvConverterTest`: `computeScaledDimensions` aspect/rotation handling and `0°/90°/180°/270°` corner pixel mapping with padded row stride (no `ByteBuffer` position mutation).
   - `LocaleResourcesTest`: 4-locale string parity (including 24 `active_track_*` keys; `person`/`dog`/`cat`/`bird` localized individually and other `SUBJECT_LABELS` collapsed to `active_track_label_animal`).
2. **Web Viewer Unit Tests (if Web Viewer included):**
   - `docs/viewer/test/tracker.test.js` mirroring tracker, hit-test, inverse-rotation, and PD servo tests + `ui-i18n.test.js` 4-locale parity + `config.test.js` CSP/SW verification.
3. **Build & Release Integrity:**
   - `.\gradlew.bat testDebugUnitTest lintDebug assembleRelease` (verify R8 keeps MediaPipe JNI classes cleanly, 16 KB page-size alignment, and check release APK size delta).
4. **Live Hardware Verification (Pixel 6 Pro Camera + OM7 + Pixel 10 Pro Viewer):**
   - Verify ActiveTrack hidden when OM7 disabled; visible when OM7 enabled.
   - Verify human & pet detection boxes align cleanly in Portrait/Landscape and Fit/Fill + `0°/90°/180°/270°` rotation.
   - Tap object → verify smooth centering without oscillation/hunting → walk across room → tap active box to untrack → verify all boxes return & OM7 halts immediately → test brief occlusion (< 3 s), full exit (> 3 s → 15 s auto-Home / auto-Recenter fallback), mutual exclusion with manual joystick button, and physical OM7 handle priority.

---

## 9. Risks & Mitigations

| Risk | Mitigation |
|---|---|
| **APK size increase** from MediaPipe + `efficientdet_lite0_int8.tflite` | **Mitigated:** Use INT8 quantized model (`4.39 MB`) + `ndk.abiFilters = ["arm64-v8a", "armeabi-v7a"]` trimming emulator-only `x86`/`x86_64` libs (`98.36 MB -> 47.85 MB` release APK). |
| **Gimbal oscillation / hunting over WAN latency** | **Hardware-verified fix:** Fixed `MEDIUM (40°/s)` preset, `engage 0.10 / settle 0.055`, non-reversing PD braking (`Kp=1.25, Kd=0.20`), exact `om7lib` `0.08 + 0.92*sqrt(|u|)` inversion (`5–23.2 °/s`), and `220 ms` post-stop cooldown (`override > 0.20`). |
| **Low-light / Night Mode false negatives** | Lower lock-continuation threshold (`0.30`) + `3.0 s` `LOST_GRACE` prevents premature untrack when lighting dips. |
| **Two viewers running ActiveTrack simultaneously** | Existing Camera PA single-controller lease arbitrates cleanly: Viewer #1 holds the lease while moving, Viewer #2 sees `busy = true` and pauses ActiveTrack. |
| **R8 stripping MediaPipe JNI / protobuf / Flogger** | **Mitigated:** `tasks-vision:0.10.35` omits consumer `proguard.txt`; explicit rules in `app/proguard-rules.pro` keep `com.google.mediapipe.{framework,gpu,tasks.core}.**`, `com.google.common.flogger.**`, and `GeneratedMessageLite` fields/builders (plus 2 `-dontwarn` lines for unused optional protos). Verified live on Pixel 10 Pro release APK. |

---

## 10. Locked Decisions (User Sign-Off — 2027-01-02)

1. **Web Viewer scope — Option A (Two-Step Delivery):** Phase 1 implemented & hardware-tuned on **Android Viewer** (`1bc5c2e`). Phase 2 implemented on **Web Viewer** (`docs/viewer/src/tracker.js`, `app.js`, `index.html`, `styles.css`, `sw.js`, `i18n.js`) with vendored lazy-loaded `@mediapipe/tasks-vision@0.10.35` + `efficientdet_lite0_int8.tflite` (`cammonitor-mediapipe-0.10.35` cache, `'wasm-unsafe-eval'` CSP, zero `APP_SHELL_URLS` bloat, `71/71` Web unit tests passing).
2. **Object class filter — People & Animals default + `All Objects` toggle chip:** Default filter covers `person`, `dog`, `cat`, `bird`, `horse`, `sheep`, `cow`, `elephant`, `bear`, `zebra`, `giraffe`; user can flip to `All` (all 80 COCO classes) right from the ActiveTrack pill.
3. **Android ML stack — MediaPipe `tasks-vision:0.10.35` + `efficientdet_lite0_int8.tflite`** bundled under `app/src/main/assets/models/efficientdet_lite0_int8.tflite` (Apache 2.0, zero GMS, 16 KB page-size aligned). Deliberately pinned on `0.10.35` over `1.5.0` to avoid LiteRT (`+12.47 MB` AARs) and `datatransport` telemetry runtime overhead (see Section 3.1).
4. **Manual Gimbal ↔ ActiveTrack mutual exclusion:** While ActiveTrack is ON, manual OM7 joystick control is disabled (HUD Gimbal button disabled/dimmed, panel closed). While the manual OM7 joystick panel is open, ActiveTrack is disabled (HUD ActiveTrack button disabled/dimmed).
5. **Target lost auto-return (`15 s`):** After `3.0 s` in `LOST_GRACE`, ActiveTrack untracks back to `SELECTING`. If no new object is tapped within **`15.0 s`** total from target loss (and OM7 is `CONNECTED && !asleep && !handleActive && !busy`), emit one-shot **`GIMBAL_GO_HOME`** when `gimbalStatus.hasHome == true`, or **`GIMBAL_RECENTER`** (center position) when `gimbalStatus.hasHome == false` (not triggered by manual untrack).
6. **`Person` framing point — Nose tip (`~26%` from box top + smooth top-clip blend):** Used for `person` (smoothly blended to `<= 15%` for `box.top < 0.10` so standing up out of frame tilts the gimbal back up reliably without step discontinuities); strict box center (`50%`) for animals and all other objects.
