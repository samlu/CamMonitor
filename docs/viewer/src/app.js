import { APP_CONFIG } from "./config.js";
import { createTranslator, resolveLocale } from "./i18n.js";
import { logger } from "./logger.js";
import {
  createQrWebcamScanner,
  parsePairingInputDetailed,
  runPairingHandshake,
  scrubPairHashFromUrl
} from "./pairing.js";
import { createSignalingClient } from "./signaling.js";
import { createIndexedDbStore, MAX_PAIRED_CAMERAS } from "./storage.js";
import {
  computeRotatedVideoLayout,
  createGimbalThrottler,
  detectAndroidBrowser,
  detectDefaultViewerName,
  detectIosSafariBanner,
  formatBatteryBadge,
  formatRelativeLastConnected,
  getLanguageOptionLabel,
  GIMBAL_CENTER_HOLD_MS,
  GIMBAL_CENTER_HOLD_RADIUS,
  LANGUAGE_OPTIONS,
  normalizeJoystickVector
} from "./ui.js";
import {
  createWebRtcViewerSession,
  formatDurationSec,
  nextNightMode,
  shouldShowCountdown,
  shouldShowSlowHint,
  timeoutProgressFraction,
  ViewerConnectionStep
} from "./webrtc.js";

const storage = createIndexedDbStore();
const signaling = createSignalingClient({ storage });

let locale = "en";
let localePref = "auto";
let t = createTranslator(locale);
let activeSession = null;
let activeCamera = null;
let qrScanner = null;
let wakeLockSentinel = null;
let hudHideTimer = null;
let lastTapTime = 0;
let viewerHistoryPushed = false;
let settingsHistoryPushed = false;
let pendingSwReload = false;
let swReloading = false;
let isPairingInProgress = false;

const GIMBAL_HOLD_CIRCUMFERENCE = 150.8;
const gimbalThrottler = createGimbalThrottler();
let gimbalHoldRaf = null;
let gimbalHoldStartMs = 0;
let gimbalHoldTriggered = false;
let gimbalKeepaliveTimer = null;
let gimbalPointerId = null;
let gimbalHeldVector = { yaw: 0, pitch: 0 };
const gimbalKeysHeld = new Set();

function createDefaultGimbalStatus() {
  return {
    available: false,
    state: "UNAVAILABLE",
    pan: null,
    pitch: null,
    bat: null,
    asleep: false,
    handleActive: false,
    autoOp: "NONE",
    hasHome: false,
    homePan: null,
    homePitch: null,
    speed: "MEDIUM",
    busy: false,
    error: null
  };
}

let gimbalState = {
  status: createDefaultGimbalStatus(),
  panelOpen: false,
  speed: "MEDIUM",
  speedInitialized: false,
  dragging: false
};

const WEB_CONTRIBUTORS = Object.freeze([
  { name: "samlu", handle: "@samlu", url: "https://github.com/samlu" },
  { name: "OWWhale", handle: "@OWWhale", url: "https://github.com/OWWhale" },
  { name: "Ikko Eltociear Ashimine", handle: "@eltociear", url: "https://github.com/eltociear" }
]);

let viewerState = {
  connState: "CONNECTING",
  connExtra: {},
  progress: null,
  fps: APP_CONFIG.webrtc.video.targetFps,
  battery: null,
  torchEnabled: false,
  nightMode: "AUTO",
  isNightActive: false,
  audioEnabled: false,
  rotationDeg: 0,
  fitMode: "fit",
  hudVisible: true,
  isPttActive: false,
  isAudioDucked: false
};

const $ = (id) => document.getElementById(id);

function createEl(tag, className = "", text = null) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== null) node.textContent = text;
  return node;
}

function createActionButton(className, label, onClick, id = null) {
  const btn = createEl("button", className, label);
  btn.type = "button";
  if (id) btn.id = id;
  btn.addEventListener("click", onClick);
  return btn;
}

function applyTranslations() {
  document.documentElement.lang = locale;
  for (const el of document.querySelectorAll("[data-i18n]")) {
    const key = el.getAttribute("data-i18n");
    if (key) el.textContent = t(key);
  }
  const settingsBtn = $("open-settings-btn");
  if (settingsBtn) {
    const label = t("settings_title");
    settingsBtn.setAttribute("aria-label", label);
    settingsBtn.setAttribute("title", label);
  }
  const settingsBackBtn = $("settings-back-btn");
  if (settingsBackBtn) {
    const backLabel = t("action_back");
    settingsBackBtn.setAttribute("aria-label", backLabel);
    settingsBackBtn.setAttribute("title", backLabel);
  }
  const settingsLangVal = $("settings-language-value");
  if (settingsLangVal) {
    settingsLangVal.textContent = getLanguageOptionLabel(localePref, t);
  }
  const pasteInput = $("pair-paste-input");
  if (pasteInput) {
    pasteInput.placeholder = t("pair_paste_placeholder", {
      url: APP_CONFIG.project.webViewerBaseUrl
    });
  }
  const renameInput = $("rename-input");
  if (renameInput) renameInput.placeholder = t("rename_placeholder");
  const bannerText = $("ios-pwa-banner-text");
  if (bannerText) bannerText.textContent = t("ios_pwa_banner");
}

async function acquireWakeLock() {
  try {
    if ("wakeLock" in navigator && typeof navigator.wakeLock.request === "function") {
      wakeLockSentinel = await navigator.wakeLock.request("screen");
      wakeLockSentinel.addEventListener("release", () => {
        wakeLockSentinel = null;
      });
    }
  } catch (_) {}
}

async function releaseWakeLock() {
  if (wakeLockSentinel) {
    try {
      await wakeLockSentinel.release();
    } catch (_) {}
    wakeLockSentinel = null;
  }
}

function syncVideoLayout() {
  const stage = $("video-stage");
  const video = $("remote-video");
  if (!stage || !video) return;
  const layout = computeRotatedVideoLayout({
    containerWidth: stage.clientWidth || window.innerWidth,
    containerHeight: stage.clientHeight || window.innerHeight,
    videoWidth: video.videoWidth || APP_CONFIG.webrtc.video.width,
    videoHeight: video.videoHeight || APP_CONFIG.webrtc.video.height,
    rotationDeg: viewerState.rotationDeg,
    fitMode: viewerState.fitMode
  });
  video.style.width = `${layout.width}px`;
  video.style.height = `${layout.height}px`;
  video.style.objectFit = viewerState.fitMode === "fill" ? "cover" : "contain";
  video.style.transform = layout.transform;
}

function syncAudioElement() {
  const video = $("remote-video");
  if (!video) return;
  video.muted = !viewerState.audioEnabled || viewerState.isAudioDucked;
}

function resetHudAutoHide() {
  clearTimeout(hudHideTimer);
  if (viewerState.hudVisible && activeCamera && viewerState.connState === "LIVE" && !gimbalState.dragging) {
    hudHideTimer = setTimeout(() => {
      if (gimbalState.dragging) return;
      viewerState.hudVisible = false;
      renderViewerHud();
    }, 5000);
  }
}

function isGimbalControlsEnabled() {
  const s = gimbalState.status;
  return s.available && s.state === "CONNECTED" && !s.asleep && !s.handleActive && !s.busy;
}

function setGimbalHoldProgress(fraction) {
  const arc = $("gimbal-hold-arc");
  if (!arc) return;
  const clamped = Math.max(0, Math.min(1, fraction));
  arc.style.strokeDashoffset = String(GIMBAL_HOLD_CIRCUMFERENCE * (1 - clamped));
}

function cancelGimbalCenterHold() {
  if (gimbalHoldRaf !== null) {
    cancelAnimationFrame(gimbalHoldRaf);
    gimbalHoldRaf = null;
  }
  gimbalHoldStartMs = 0;
  setGimbalHoldProgress(0);
}

function triggerGimbalRecenterFeedback() {
  try {
    navigator.vibrate?.([40, 30, 40]);
  } catch (_) {}
  const pad = $("gimbal-pad");
  if (pad) {
    pad.classList.remove("recenter-pulse");
    // Restart CSS keyframe animation cleanly on repeated re-centers
    void pad.offsetWidth;
    pad.classList.add("recenter-pulse");
  }
}

function startGimbalCenterHold() {
  cancelGimbalCenterHold();
  gimbalHoldTriggered = false;
  gimbalHoldStartMs = performance.now();
  const tick = () => {
    const elapsed = performance.now() - gimbalHoldStartMs;
    const progress = elapsed / GIMBAL_CENTER_HOLD_MS;
    if (progress >= 1) {
      gimbalHoldTriggered = true;
      cancelGimbalCenterHold();
      stopGimbalMotion();
      if (isGimbalControlsEnabled()) {
        triggerGimbalRecenterFeedback();
        activeSession?.recenterGimbal();
      }
      return;
    }
    setGimbalHoldProgress(progress);
    gimbalHoldRaf = requestAnimationFrame(tick);
  };
  gimbalHoldRaf = requestAnimationFrame(tick);
}

function setGimbalPuckPosition(yaw, pitch) {
  const pad = $("gimbal-pad");
  const puck = $("gimbal-puck");
  if (!pad || !puck) return;
  const maxPx = Math.max(1, pad.clientWidth / 2 - puck.offsetWidth / 2 - 4);
  puck.style.transform = `translate(${Math.round(yaw * maxPx)}px, ${Math.round(-pitch * maxPx)}px)`;
}

function ensureGimbalKeepalive() {
  if (gimbalKeepaliveTimer !== null) return;
  gimbalKeepaliveTimer = setInterval(() => {
    if (!isGimbalControlsEnabled()) {
      stopGimbalMotion();
      return;
    }
    if (gimbalHeldVector.yaw === 0 && gimbalHeldVector.pitch === 0) return;
    if (gimbalThrottler.shouldSendKeepalive(performance.now())) {
      activeSession?.moveGimbal(gimbalHeldVector.yaw, gimbalHeldVector.pitch, gimbalState.speed);
    }
  }, 50);
}

function clearGimbalKeepalive() {
  if (gimbalKeepaliveTimer !== null) {
    clearInterval(gimbalKeepaliveTimer);
    gimbalKeepaliveTimer = null;
  }
}

function emitGimbalMove(yaw, pitch) {
  gimbalHeldVector = { yaw, pitch };
  if (yaw === 0 && pitch === 0) {
    stopGimbalMotion();
    return;
  }
  ensureGimbalKeepalive();
  if (gimbalThrottler.shouldSendMove(performance.now(), yaw, pitch)) {
    activeSession?.moveGimbal(yaw, pitch, gimbalState.speed);
  }
}

function stopGimbalMotion() {
  cancelGimbalCenterHold();
  clearGimbalKeepalive();
  const wasActive = gimbalHeldVector.yaw !== 0 || gimbalHeldVector.pitch !== 0;
  gimbalHeldVector = { yaw: 0, pitch: 0 };
  gimbalState.dragging = false;
  gimbalThrottler.reset();
  setGimbalPuckPosition(0, 0);
  if (wasActive) {
    activeSession?.stopGimbal();
  }
  resetHudAutoHide();
}

function applyGimbalKeys() {
  if (!gimbalState.panelOpen || !isGimbalControlsEnabled()) return;
  let yaw = 0;
  let pitch = 0;
  if (gimbalKeysHeld.has("ArrowRight")) yaw += 1;
  if (gimbalKeysHeld.has("ArrowLeft")) yaw -= 1;
  if (gimbalKeysHeld.has("ArrowUp")) pitch += 1;
  if (gimbalKeysHeld.has("ArrowDown")) pitch -= 1;
  if (yaw !== 0 && pitch !== 0) {
    const inv = 1 / Math.SQRT2;
    yaw *= inv;
    pitch *= inv;
  }
  setGimbalPuckPosition(yaw, pitch);
  emitGimbalMove(yaw, pitch);
}

function renderGimbalUi() {
  const s = gimbalState.status;
  const toggleBtn = $("ctrl-gimbal-btn");
  const overlay = $("gimbal-overlay");
  if (!toggleBtn || !overlay) return;

  toggleBtn.classList.toggle("hidden", !s.available);
  const isConnected = s.state === "CONNECTED";
  toggleBtn.classList.toggle("dimmed", s.available && !isConnected);
  toggleBtn.classList.toggle("active", gimbalState.panelOpen && s.available);

  const showOverlay = gimbalState.panelOpen && s.available;
  overlay.classList.toggle("hidden", !showOverlay);
  if (!showOverlay) return;

  const tel = $("gimbal-telemetry");
  const panStr = s.pan != null ? `${Math.round(s.pan)}°` : "--°";
  const pitchStr = s.pitch != null ? `${Math.round(s.pitch)}°` : "--°";
  tel.textContent = `P ${panStr} T ${pitchStr}`;
  tel.classList.toggle("offline", !isConnected);

  const batEl = $("gimbal-battery");
  const batTextEl = $("gimbal-battery-text");
  if (batEl && batTextEl) {
    const hasBat = s.bat != null;
    batEl.classList.toggle("hidden", !hasBat);
    if (hasBat) {
      batTextEl.textContent = `${s.bat}%`;
      batEl.classList.toggle("offline", !isConnected);
      batEl.classList.toggle("low", isConnected && s.bat <= 20);
    }
  }

  const hintEl = $("gimbal-hint");
  let hint = "";
  if (s.error === "SHARED_APP") hint = t("gimbal_status_shared_app");
  else if (s.error === "BT_OFF") hint = t("gimbal_status_bt_off");
  else if (s.error === "PERMISSION") hint = t("gimbal_status_permission_needed");
  else if (!isConnected) hint = t("gimbal_status_offline");
  else if (s.asleep) hint = t("gimbal_status_asleep");
  else if (s.handleActive) hint = t("gimbal_status_handle_active");
  else if (s.busy) hint = t("gimbal_status_busy");
  else if (s.autoOp === "RECENTER") hint = t("gimbal_status_recentering");
  else if (s.autoOp === "GO_HOME") hint = t("gimbal_status_going_home");
  hintEl.textContent = hint;
  hintEl.classList.toggle("hidden", !hint);

  const controlsEnabled = isGimbalControlsEnabled();
  $("gimbal-pad").classList.toggle("disabled", !controlsEnabled);

  for (const chip of document.querySelectorAll(".gimbal-speed-chip")) {
    chip.classList.toggle("active", chip.getAttribute("data-speed") === gimbalState.speed);
  }

  $("gimbal-set-home-btn").disabled = !isConnected || s.asleep;
  const goHomeBtn = $("gimbal-go-home-btn");
  const isAutoMoving = s.autoOp !== "NONE";
  goHomeBtn.textContent = t(isAutoMoving ? "action_cancel" : "gimbal_go_home");
  goHomeBtn.disabled = !(isAutoMoving || (controlsEnabled && s.hasHome));
}

function renderViewerHud() {
  const hud = $("viewer-hud");
  const floatingBat = $("floating-battery");
  if (!hud) return;
  hud.classList.toggle("hud-hidden", !viewerState.hudVisible);
  if (floatingBat) {
    floatingBat.classList.toggle("hidden", viewerState.hudVisible);
    const val = formatBatteryBadge(viewerState.battery?.pct, viewerState.battery?.charging);
    floatingBat.textContent = `📷 ${val}`;
  }

  $("viewer-cam-name").textContent = activeCamera?.name || "Camera";
  const dot = $("viewer-status-dot");
  const statusEl = $("viewer-status-text");
  const isLive = viewerState.connState === "LIVE";
  dot.classList.toggle("live", isLive);
  if (isLive) {
    statusEl.textContent = t("viewer_status_live", { fps: viewerState.fps });
  } else if (viewerState.connState === "DISCONNECTED") {
    statusEl.textContent = t("viewer_status_disconnected");
  } else if (viewerState.connState === "FAILED") {
    statusEl.textContent = t("viewer_status_failed");
  } else if (viewerState.connState === "CAMERA_TIMEOUT") {
    statusEl.textContent = t("viewer_status_timeout", { sec: viewerState.connExtra.timeoutSec || 15 });
  } else {
    statusEl.textContent = t("viewer_status_connecting");
  }

  const batVal = formatBatteryBadge(viewerState.battery?.pct, viewerState.battery?.charging);
  $("hud-battery-pill").textContent = `📷 ${batVal}`;

  const muteBtn = $("ctrl-mute-btn");
  muteBtn.classList.toggle("active", viewerState.audioEnabled);
  muteBtn.firstChild.textContent = viewerState.audioEnabled ? "🔊 " : "🔇 ";

  const torchBtn = $("ctrl-torch-btn");
  torchBtn.classList.toggle("active", viewerState.torchEnabled);

  const nightBtn = $("ctrl-night-btn");
  const nightLabelKey =
    viewerState.nightMode === "NIGHT"
      ? "ctrl_night_night"
      : viewerState.nightMode === "NORMAL"
      ? "ctrl_night_normal"
      : "ctrl_night_auto";
  $("ctrl-night-label").textContent = t(nightLabelKey);
  nightBtn.classList.toggle("active", viewerState.nightMode === "NIGHT");
  nightBtn.classList.toggle("night-active", viewerState.isNightActive);

  $("ctrl-fit-label").textContent = t(viewerState.fitMode === "fill" ? "ctrl_fill" : "ctrl_fit");

  const pttBtn = $("ctrl-ptt-btn");
  pttBtn.classList.toggle("transmitting", viewerState.isPttActive);
  $("ctrl-ptt-label").textContent = t(viewerState.isPttActive ? "ctrl_ptt_active" : "ctrl_ptt_idle");

  renderGimbalUi();
}

function renderCenterOverlay() {
  const wrap = $("viewer-center-overlay");
  const card = $("viewer-status-card");
  if (!wrap || !card) return;

  const st = viewerState.connState;
  if (st === "LIVE") {
    wrap.classList.add("hidden");
    card.replaceChildren();
    return;
  }
  wrap.classList.remove("hidden");

  if (st === "CAMERA_TIMEOUT") {
    const sec = viewerState.connExtra.timeoutSec || 15;
    const actions = createEl("div", "modal-actions");
    actions.append(
      createActionButton("btn-outline", t("action_back"), () => exitViewer(), "overlay-back-btn"),
      createActionButton("btn-primary", t("action_reconnect_now"), () => activeSession?.reconnect(), "overlay-reconnect-btn")
    );
    card.replaceChildren(
      createEl("div", "status-card-title", t("viewer_status_timeout", { sec })),
      createEl("div", "muted", t("viewer_timeout_desc")),
      actions
    );
    return;
  }

  if (st === "REJECTED") {
    const reason = viewerState.connExtra.reason || "REJECTED";
    const msg =
      reason === "MAX_CAPACITY_REACHED"
        ? t("viewer_rejected_capacity", { max: APP_CONFIG.limits.maxConcurrentViewers })
        : t("viewer_rejected", { reason });
    const actions = createEl("div", "modal-actions");
    actions.append(
      createActionButton("btn-outline", t("action_back"), () => exitViewer(), "overlay-back-btn"),
      createActionButton("btn-primary", t("action_retry"), () => activeSession?.reconnect(), "overlay-reconnect-btn")
    );
    card.replaceChildren(
      createEl("div", "status-card-title", t("viewer_status_failed")),
      createEl("div", "error-text", msg),
      actions
    );
    return;
  }

  if (st === "FAILED" || st === "DISCONNECTED") {
    const title = st === "FAILED" ? t("viewer_status_failed") : t("viewer_status_disconnected");
    const desc =
      st === "FAILED"
        ? viewerState.connExtra.reason === "LOCAL_NETWORK_BLOCKED"
          ? detectAndroidBrowser()
            ? t("viewer_lna_android_desc")
            : t("viewer_lna_blocked_desc")
          : viewerState.connExtra.reason === "SIGNALING_FAILED"
            ? t("viewer_signaling_failed_desc")
            : detectAndroidBrowser()
              ? t("viewer_lna_android_desc")
              : t("viewer_symmetric_nat_desc")
        : "";
    const actions = createEl("div", "modal-actions");
    actions.append(
      createActionButton("btn-outline", t("action_back"), () => exitViewer(), "overlay-back-btn"),
      createActionButton("btn-primary", t("action_reconnect_now"), () => activeSession?.reconnect(), "overlay-reconnect-btn")
    );
    const nodes = [createEl("div", "status-card-title", title)];
    if (desc) nodes.push(createEl("div", "muted", desc));
    nodes.push(actions);
    card.replaceChildren(...nodes);
    return;
  }

  const p = viewerState.progress;
  if (!p) return;

  const steps = [
    {
      idx: ViewerConnectionStep.CONNECTING_NETWORK,
      active: t("viewer_step_network_active"),
      done: t("viewer_step_network_done"),
      pending: t("viewer_step_network_active"),
      dur: p.step1DurationMs
    },
    {
      idx: ViewerConnectionStep.REACHING_CAMERA,
      active: p.isCameraWakingUp ? t("viewer_step_camera_waking") : t("viewer_step_camera_active"),
      done: t("viewer_step_camera_done"),
      pending: t("viewer_step_camera_pending"),
      dur: p.step2DurationMs
    },
    {
      idx: ViewerConnectionStep.ESTABLISHING_LINK,
      active: t("viewer_step_link_active"),
      done: t("viewer_step_link_done"),
      pending: t("viewer_step_link_pending"),
      dur: p.step3DurationMs
    },
    {
      idx: ViewerConnectionStep.STARTING_VIDEO,
      active: t("viewer_step_video_active"),
      done: t("viewer_step_video_done"),
      pending: t("viewer_step_video_pending"),
      dur: p.step4DurationMs
    }
  ];

  const nodes = [
    createEl("div", "status-card-title", t("viewer_connecting_to", { name: activeCamera?.name || "Camera" }))
  ];

  if (p.typicalConnectMs != null) {
    nodes.push(
      createEl(
        "div",
        "muted status-typical",
        t("viewer_usually_connects_in", { sec: formatDurationSec(p.typicalConnectMs) })
      )
    );
  }

  const stepList = createEl("ul", "step-list");
  for (const s of steps) {
    const isDone = p.currentStep > s.idx;
    const isActive = p.currentStep === s.idx;
    const cls = isDone ? "done" : isActive ? "active" : "";
    const mark = isDone ? "✓" : isActive ? "●" : "○";
    const label = isDone ? s.done : isActive ? s.active : s.pending;
    const dur = isDone && s.dur != null ? `${formatDurationSec(s.dur)}s` : "";
    const li = createEl("li", cls ? `step-item ${cls}` : "step-item");
    li.append(createEl("span", "", `${mark} ${label}`), createEl("span", "step-dur", dur));
    stepList.appendChild(li);
  }
  nodes.push(stepList);

  if (shouldShowCountdown(p)) {
    const countdownPct = Math.round(timeoutProgressFraction(p) * 100);
    nodes.push(
      createEl(
        "div",
        "muted status-countdown",
        t("viewer_attempt_countdown", { attempt: p.attempt, max: p.maxAttempts, sec: p.remainingTimeoutSec })
      )
    );
    const track = createEl("div", "progress-track");
    const fill = createEl("div", "progress-fill");
    fill.id = "overlay-progress-fill";
    fill.style.width = `${countdownPct}%`;
    track.appendChild(fill);
    nodes.push(track);
  }

  if (shouldShowSlowHint(p)) {
    nodes.push(createEl("div", "hint-warn", t("viewer_slow_hint")));
  }

  const actions = createEl("div", "modal-actions");
  actions.appendChild(createActionButton("btn-outline", t("action_back"), () => exitViewer(), "overlay-back-btn"));
  nodes.push(actions);

  card.replaceChildren(...nodes);
}

async function renderHome() {
  const identity = await storage.getOrCreateIdentity(detectDefaultViewerName());
  $("viewer-name-display").textContent = identity.deviceName;

  const cameras = await storage.listCameras();
  $("cameras-heading").textContent = t("home_cameras_heading", {
    count: cameras.length,
    max: MAX_PAIRED_CAMERAS
  });
  const listEl = $("camera-list");
  const emptyEl = $("empty-state");
  listEl.replaceChildren();

  if (cameras.length === 0) {
    emptyEl.classList.remove("hidden");
  } else {
    emptyEl.classList.add("hidden");
    const now = Date.now();
    for (const cam of cameras) {
      const card = createEl("div", "camera-card");
      const info = createEl("div", "camera-card-info");
      info.append(
        createEl("div", "camera-card-name", cam.name),
        createEl("div", "camera-card-sub", formatRelativeLastConnected(cam.lastConnectedAt, now, t))
      );

      const actions = createEl("div", "camera-card-actions");
      const unpairBtn = createActionButton("btn-danger-ghost", t("home_unpair"), (e) => {
        e.stopPropagation();
        openUnpairModal(cam);
      });
      const connectBtn = createActionButton("btn-tonal", `${t("home_connect")} ▶`, (e) => {
        e.stopPropagation();
        openViewer(cam);
      });
      actions.append(unpairBtn, connectBtn);

      card.append(info, actions);
      card.addEventListener("click", () => openViewer(cam));
      listEl.appendChild(card);
    }
  }

  const dismissed = await storage.getSetting("ios_pwa_banner_dismissed", false);
  const showBanner = !dismissed && detectIosSafariBanner();
  $("ios-pwa-banner").classList.toggle("hidden", !showBanner);

  const ephemeralBanner = $("ephemeral-storage-banner");
  if (ephemeralBanner) {
    ephemeralBanner.classList.toggle("hidden", !storage.isEphemeral());
  }
}

function openViewer(cam) {
  if (activeSession) {
    activeSession.close();
    activeSession = null;
  }
  activeCamera = { ...cam };
  viewerState = {
    connState: "CONNECTING",
    connExtra: {},
    progress: null,
    fps: APP_CONFIG.webrtc.video.targetFps,
    battery: null,
    torchEnabled: false,
    nightMode: cam.nightModeSetting || "AUTO",
    isNightActive: false,
    audioEnabled: Boolean(cam.audioEnabled),
    rotationDeg: 0,
    fitMode: "fit",
    hudVisible: true,
    isPttActive: false,
    isAudioDucked: false
  };
  const savedSpeed = ["SLOW", "MEDIUM", "FAST"].includes(cam.gimbalSpeedPreset) ? cam.gimbalSpeedPreset : null;
  gimbalState = {
    status: createDefaultGimbalStatus(),
    panelOpen: false,
    speed: savedSpeed || "MEDIUM",
    speedInitialized: savedSpeed !== null,
    dragging: false
  };
  gimbalKeysHeld.clear();
  stopGimbalMotion();

  if (!viewerHistoryPushed) {
    try {
      history.pushState({ view: "viewer", deviceId: cam.deviceId }, "");
      viewerHistoryPushed = true;
    } catch (_) {}
  }

  $("home-view").classList.add("hidden");
  $("viewer-view").classList.remove("hidden");
  const video = $("remote-video");
  video.srcObject = null;
  syncAudioElement();
  syncVideoLayout();
  renderViewerHud();
  renderCenterOverlay();
  resetHudAutoHide();
  acquireWakeLock();

  activeSession = createWebRtcViewerSession({
    camera: activeCamera,
    storage,
    signaling,
    onStateChange: (state, extra) => {
      viewerState.connState = state;
      viewerState.connExtra = extra || {};
      if (state === "LIVE") {
        resetHudAutoHide();
      } else {
        clearTimeout(hudHideTimer);
        viewerState.hudVisible = true;
        if (state !== "STARTING_STREAM") {
          gimbalKeysHeld.clear();
          gimbalPointerId = null;
          gimbalHoldTriggered = false;
          stopGimbalMotion();
          gimbalState.panelOpen = false;
          gimbalState.status = createDefaultGimbalStatus();
          $("gimbal-set-home-modal").classList.add("hidden");
        }
      }
      renderViewerHud();
      renderCenterOverlay();
    },
    onProgressChange: (p) => {
      viewerState.progress = p;
      renderCenterOverlay();
    },
    onStream: (stream) => {
      video.srcObject = stream;
      syncAudioElement();
      video.play().catch((err) => {
        if (!video.muted) {
          logger.w("Video", `Unmuted autoplay blocked (${err?.name || "error"}); falling back to muted playback`);
          viewerState.audioEnabled = false;
          syncAudioElement();
          renderViewerHud();
          video.play().catch(() => {});
        }
      });
    },
    onCommand: (cmd) => {
      switch (cmd.cmd) {
        case "BATTERY":
          viewerState.battery = { pct: cmd.pct, charging: cmd.charging };
          renderViewerHud();
          break;
        case "TORCH_REPORT":
          viewerState.torchEnabled = cmd.enabled;
          renderViewerHud();
          break;
        case "NIGHT_MODE_REPORT":
          viewerState.nightMode = cmd.mode;
          viewerState.isNightActive = cmd.active;
          storage.updateCamera(activeCamera.deviceId, { nightModeSetting: cmd.mode }).catch(() => {});
          renderViewerHud();
          break;
        case "FPS_REPORT":
          viewerState.fps = cmd.fps;
          renderViewerHud();
          break;
        case "GIMBAL_STATUS":
          gimbalState.status = {
            available: cmd.available,
            state: cmd.state,
            pan: cmd.pan,
            pitch: cmd.pitch,
            bat: cmd.bat,
            asleep: cmd.asleep,
            handleActive: cmd.handleActive,
            autoOp: cmd.autoOp,
            hasHome: cmd.hasHome,
            homePan: cmd.homePan,
            homePitch: cmd.homePitch,
            speed: cmd.speed,
            busy: cmd.busy,
            error: cmd.error
          };
          if (!cmd.available) {
            gimbalState.panelOpen = false;
            gimbalKeysHeld.clear();
            gimbalPointerId = null;
            gimbalHoldTriggered = false;
            stopGimbalMotion();
          } else {
            if (!isGimbalControlsEnabled()) {
              gimbalKeysHeld.clear();
              gimbalPointerId = null;
              gimbalHoldTriggered = false;
              stopGimbalMotion();
            }
            if (!gimbalState.speedInitialized && ["SLOW", "MEDIUM", "FAST"].includes(cmd.speed)) {
              gimbalState.speed = cmd.speed;
              gimbalState.speedInitialized = true;
            }
          }
          renderGimbalUi();
          break;
        default:
          break;
      }
    },
    onCameraUpdate: (patch) => {
      if (patch.name) activeCamera.name = patch.name;
      if (typeof patch.fps === "number") viewerState.fps = patch.fps;
      renderViewerHud();
      renderCenterOverlay();
    },
    onDuckAudio: (duck) => {
      viewerState.isAudioDucked = duck;
      syncAudioElement();
    },
    onMicAcquired: () => {
      // iOS Safari may pause <video> when transitioning audio session to playAndRecord
      video.play().catch(() => {});
    },
    onPttStateChange: (active) => {
      viewerState.isPttActive = active;
      renderViewerHud();
    }
  });

  activeSession.start();
}

async function exitViewer({ fromPopState = false } = {}) {
  clearTimeout(hudHideTimer);
  gimbalKeysHeld.clear();
  stopGimbalMotion();
  gimbalState.panelOpen = false;
  $("gimbal-set-home-modal").classList.add("hidden");
  renderGimbalUi();
  if (activeSession) {
    activeSession.close();
    activeSession = null;
  }
  activeCamera = null;
  if (!fromPopState && viewerHistoryPushed) {
    viewerHistoryPushed = false;
    try {
      history.back();
    } catch (_) {}
  } else {
    viewerHistoryPushed = false;
  }
  const video = $("remote-video");
  if (video) video.srcObject = null;
  if (document.fullscreenElement) {
    document.exitFullscreen?.().catch(() => {});
  }
  await releaseWakeLock();
  await signaling.stopListening();
  if (pendingSwReload && !swReloading) {
    swReloading = true;
    window.location.reload();
    return;
  }
  $("viewer-view").classList.add("hidden");
  $("home-view").classList.remove("hidden");
  await renderHome();
}

function stopQrScanner() {
  if (qrScanner) {
    qrScanner.stop();
    qrScanner = null;
  }
}

function openPairModal(defaultTab = "scan") {
  $("pair-error-msg").classList.add("hidden");
  $("pair-existing-connect-btn").classList.add("hidden");
  $("pair-status-msg").textContent = "";
  $("pair-paste-input").value = "";
  $("pair-modal").classList.remove("hidden");
  switchPairTab(defaultTab);
}

function closePairModal() {
  stopQrScanner();
  $("pair-modal").classList.add("hidden");
}

function switchPairTab(tab) {
  const isScan = tab === "scan";
  $("pair-tab-scan").classList.toggle("active", isScan);
  $("pair-tab-paste").classList.toggle("active", !isScan);
  $("pair-panel-scan").classList.toggle("hidden", !isScan);
  $("pair-panel-paste").classList.toggle("hidden", isScan);
  stopQrScanner();
  if (isScan) {
    qrScanner = createQrWebcamScanner({
      videoEl: $("qr-video"),
      onDetected: (payload) => startPairingFromPayload(payload),
      onVersionMismatch: () => {
        $("pair-error-msg").textContent = t("pair_version_mismatch");
        $("pair-error-msg").classList.remove("hidden");
      },
      onError: () => {
        $("pair-error-msg").textContent = t("pair_camera_error");
        $("pair-error-msg").classList.remove("hidden");
        switchPairTab("paste");
      }
    });
    qrScanner.start();
  }
}

async function startPairingFromPayload(payload) {
  $("pair-modal").classList.remove("hidden");
  stopQrScanner();
  $("pair-error-msg").classList.add("hidden");
  $("pair-existing-connect-btn").classList.add("hidden");
  $("pair-status-msg").textContent = t("pair_status_connecting");

  const res = await runPairingHandshake({
    payload,
    storage,
    signaling,
    onStatus: (stage, p) => {
      if (stage === "CONNECTING_BROKER") {
        $("pair-status-msg").textContent = t("pair_status_connecting");
      } else if (stage === "BROKER_RETRYING") {
        $("pair-status-msg").textContent = t("pair_status_retrying_broker");
      } else if (stage === "AUTHENTICATING") {
        $("pair-status-msg").textContent = t("pair_status_authenticating", { name: p.name });
      }
    }
  });

  if (res.ok) {
    closePairModal();
    await renderHome();
    openViewer(res.camera);
    return;
  }

  await signaling.stopListening();
  $("pair-status-msg").textContent = "";
  const errEl = $("pair-error-msg");
  if (res.reason === "MAX_CAMERAS_REACHED") {
    errEl.textContent = t("pair_limit_reached", { max: MAX_PAIRED_CAMERAS });
  } else if (res.reason === "PUBLIC_KEY_MISMATCH") {
    errEl.textContent = t("pair_status_pubkey_mismatch");
  } else if (res.reason === "TIMEOUT") {
    errEl.textContent = t("pair_status_timeout");
    if (res.alreadyPairedCamera) {
      const btn = $("pair-existing-connect-btn");
      btn.textContent = t("pair_timeout_existing_btn", { name: res.alreadyPairedCamera.name });
      btn.classList.remove("hidden");
      btn.onclick = () => {
        closePairModal();
        openViewer(res.alreadyPairedCamera);
      };
    }
  } else {
    errEl.textContent = t("pair_invalid_input");
  }
  errEl.classList.remove("hidden");
}

function openUnpairModal(cam) {
  $("unpair-message").textContent = t("unpair_modal_message", { name: cam.name });
  $("unpair-modal").classList.remove("hidden");
  $("unpair-confirm-btn").onclick = async () => {
    if (activeCamera?.deviceId === cam.deviceId) {
      await exitViewer();
    }
    await storage.deleteCamera(cam.deviceId);
    await signaling.refreshSubscriptions().catch(() => {});
    $("unpair-modal").classList.add("hidden");
    await renderHome();
  };
}

function renderLogs() {
  const container = $("logs-container");
  if (!container) return;
  const list = logger.getEntries();
  container.textContent = "";
  if (list.length === 0) {
    const span = document.createElement("span");
    span.className = "muted";
    span.textContent = t("logs_empty");
    container.appendChild(span);
    return;
  }
  const frag = document.createDocumentFragment();
  for (const e of list) {
    const row = document.createElement("div");
    const safeLevel = ["DEBUG", "INFO", "WARN", "ERROR"].includes(e.level) ? e.level : "INFO";
    row.className = `log-${safeLevel}`;
    row.textContent = `[${e.clock} ${e.rel}] [${e.level}] [${e.tag}] ${e.message}`;
    frag.appendChild(row);
  }
  container.appendChild(frag);
  container.scrollTop = container.scrollHeight;
}

function openSettingsView() {
  $("home-view").classList.add("hidden");
  $("settings-view").classList.remove("hidden");
  const settingsLangVal = $("settings-language-value");
  if (settingsLangVal) {
    settingsLangVal.textContent = getLanguageOptionLabel(localePref, t);
  }
  if (!settingsHistoryPushed) {
    try {
      window.history.pushState({ view: "settings" }, "");
      settingsHistoryPushed = true;
    } catch (_) {}
  }
}

function closeSettingsView({ fromPopState = false } = {}) {
  if ($("settings-view").classList.contains("hidden")) return;
  $("language-modal").classList.add("hidden");
  $("about-modal").classList.add("hidden");
  $("logs-modal").classList.add("hidden");
  $("settings-view").classList.add("hidden");
  $("home-view").classList.remove("hidden");
  if (settingsHistoryPushed && !fromPopState && window.history.state?.view === "settings") {
    settingsHistoryPushed = false;
    try {
      window.history.back();
    } catch (_) {}
  } else {
    settingsHistoryPushed = false;
  }
}

function openLanguageModal() {
  const container = $("language-options");
  if (!container) return;
  container.replaceChildren();
  const currentPref = localePref || "auto";
  for (const opt of LANGUAGE_OPTIONS) {
    const isSelected = currentPref === opt.value;
    const btn = createEl("button", isSelected ? "lang-option selected" : "lang-option");
    btn.type = "button";
    btn.setAttribute("role", "radio");
    btn.setAttribute("aria-checked", String(isSelected));
    const dot = createEl("span", "lang-option-dot");
    dot.setAttribute("aria-hidden", "true");
    const label = createEl("span", "", opt.labelKey ? t(opt.labelKey) : opt.label);
    btn.append(dot, label);
    btn.addEventListener("click", async () => {
      $("language-modal").classList.add("hidden");
      if (opt.value === (localePref || "auto")) return;
      localePref = opt.value;
      locale = resolveLocale(localePref === "auto" ? null : localePref);
      t = createTranslator(locale);
      applyTranslations();
      await storage.setSetting("locale", localePref).catch((err) => {
        logger.w("Settings", `Failed to persist locale: ${err?.message || err}`);
      });
      await renderHome();
    });
    container.appendChild(btn);
  }
  $("language-modal").classList.remove("hidden");
}

function openAboutModal() {
  const ghLink = $("about-github-link");
  if (ghLink) {
    const owner = encodeURIComponent(APP_CONFIG.project.githubOwner);
    const repo = encodeURIComponent(APP_CONFIG.project.githubRepo);
    ghLink.href = `https://github.com/${owner}/${repo}`;
  }
  const list = $("about-contributors-list");
  if (list) {
    list.replaceChildren();
    for (const c of WEB_CONTRIBUTORS) {
      const a = document.createElement("a");
      a.className = "about-contributor-row";
      a.href = c.url;
      a.target = "_blank";
      a.rel = "noopener noreferrer";
      a.append(
        createEl("span", "", c.name),
        createEl("span", "muted", c.handle)
      );
      list.appendChild(a);
    }
  }
  $("about-modal").classList.remove("hidden");
}

function wireEvents() {
  $("open-settings-btn").addEventListener("click", openSettingsView);
  $("settings-back-btn").addEventListener("click", () => closeSettingsView());
  $("settings-language-btn").addEventListener("click", openLanguageModal);
  $("language-cancel-btn").addEventListener("click", () => $("language-modal").classList.add("hidden"));
  $("language-modal").addEventListener("click", (e) => {
    if (e.target === $("language-modal")) $("language-modal").classList.add("hidden");
  });
  $("settings-logs-btn").addEventListener("click", () => {
    renderLogs();
    $("logs-modal").classList.remove("hidden");
  });
  $("settings-about-btn").addEventListener("click", openAboutModal);
  $("about-close-btn").addEventListener("click", () => $("about-modal").classList.add("hidden"));
  $("about-modal").addEventListener("click", (e) => {
    if (e.target === $("about-modal")) $("about-modal").classList.add("hidden");
  });

  $("ios-pwa-dismiss-btn").addEventListener("click", async () => {
    await storage.setSetting("ios_pwa_banner_dismissed", true);
    $("ios-pwa-banner").classList.add("hidden");
  });

  $("rename-viewer-btn").addEventListener("click", async () => {
    const id = await storage.getOrCreateIdentity();
    $("rename-input").value = id.deviceName;
    $("rename-modal").classList.remove("hidden");
  });
  $("rename-cancel-btn").addEventListener("click", () => $("rename-modal").classList.add("hidden"));
  $("rename-save-btn").addEventListener("click", async () => {
    await storage.setDeviceName($("rename-input").value);
    $("rename-modal").classList.add("hidden");
    await renderHome();
  });

  $("open-pair-btn").addEventListener("click", () => openPairModal("scan"));
  $("pair-close-btn").addEventListener("click", closePairModal);
  $("pair-tab-scan").addEventListener("click", () => switchPairTab("scan"));
  $("pair-tab-paste").addEventListener("click", () => switchPairTab("paste"));
  $("pair-paste-submit").addEventListener("click", () => {
    const parsed = parsePairingInputDetailed($("pair-paste-input").value);
    if (!parsed.ok) {
      $("pair-error-msg").textContent =
        parsed.reason === "VERSION_MISMATCH" ? t("pair_version_mismatch") : t("pair_invalid_input");
      $("pair-error-msg").classList.remove("hidden");
      return;
    }
    startPairingFromPayload(parsed.payload);
  });

  $("unpair-cancel-btn").addEventListener("click", () => $("unpair-modal").classList.add("hidden"));

  $("logs-close-btn").addEventListener("click", () => $("logs-modal").classList.add("hidden"));
  $("logs-clear-btn").addEventListener("click", () => {
    logger.clear();
    renderLogs();
  });
  $("logs-copy-btn").addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(logger.exportText());
      $("logs-copy-btn").textContent = t("logs_copied");
      setTimeout(() => {
        $("logs-copy-btn").textContent = t("logs_copy");
      }, 2000);
    } catch (_) {}
  });
  logger.subscribe(() => {
    if (!$("logs-modal").classList.contains("hidden")) renderLogs();
  });

  // Viewer interactions
  $("viewer-back-btn").addEventListener("click", () => exitViewer());
  const video = $("remote-video");
  video.addEventListener("loadedmetadata", syncVideoLayout);
  video.addEventListener("loadeddata", () => activeSession?.notifyFirstFrame());
  video.addEventListener("playing", () => activeSession?.notifyFirstFrame());
  window.addEventListener("resize", syncVideoLayout);

  $("video-stage").addEventListener("click", () => {
    const now = Date.now();
    if (now - lastTapTime < 280) {
      viewerState.fitMode = viewerState.fitMode === "fit" ? "fill" : "fit";
      syncVideoLayout();
      renderViewerHud();
      resetHudAutoHide();
      lastTapTime = 0;
      return;
    }
    lastTapTime = now;
    viewerState.hudVisible = !viewerState.hudVisible;
    renderViewerHud();
    resetHudAutoHide();
  });

  $("ctrl-mute-btn").addEventListener("click", () => {
    viewerState.audioEnabled = !viewerState.audioEnabled;
    syncAudioElement();
    if (viewerState.audioEnabled) {
      video.play().catch(() => {});
    }
    if (activeCamera) {
      storage.updateCamera(activeCamera.deviceId, { audioEnabled: viewerState.audioEnabled }).catch(() => {});
    }
    renderViewerHud();
    resetHudAutoHide();
  });

  $("ctrl-torch-btn").addEventListener("click", () => {
    const next = !viewerState.torchEnabled;
    viewerState.torchEnabled = next;
    activeSession?.setTorch(next);
    renderViewerHud();
    resetHudAutoHide();
  });

  $("ctrl-night-btn").addEventListener("click", () => {
    const next = nextNightMode(viewerState.nightMode);
    viewerState.nightMode = next;
    activeSession?.setNightMode(next);
    if (activeCamera) {
      storage.updateCamera(activeCamera.deviceId, { nightModeSetting: next }).catch(() => {});
    }
    renderViewerHud();
    resetHudAutoHide();
  });

  $("ctrl-rotate-btn").addEventListener("click", () => {
    viewerState.rotationDeg = (viewerState.rotationDeg + 90) % 360;
    syncVideoLayout();
    resetHudAutoHide();
  });

  $("ctrl-fit-btn").addEventListener("click", () => {
    viewerState.fitMode = viewerState.fitMode === "fit" ? "fill" : "fit";
    syncVideoLayout();
    renderViewerHud();
    resetHudAutoHide();
  });

  $("ctrl-fullscreen-btn").addEventListener("click", () => {
    const el = $("viewer-view");
    if (document.fullscreenElement) {
      document.exitFullscreen?.().catch(() => {});
    } else {
      el.requestFullscreen?.().catch(() => {});
    }
    resetHudAutoHide();
  });

  // OM7 Gimbal overlay controls
  $("ctrl-gimbal-btn").addEventListener("click", () => {
    gimbalState.panelOpen = !gimbalState.panelOpen;
    if (!gimbalState.panelOpen) {
      gimbalKeysHeld.clear();
      stopGimbalMotion();
    }
    renderGimbalUi();
    resetHudAutoHide();
  });
  $("gimbal-close-btn").addEventListener("click", () => {
    gimbalState.panelOpen = false;
    gimbalKeysHeld.clear();
    stopGimbalMotion();
    renderGimbalUi();
  });
  for (const chip of document.querySelectorAll(".gimbal-speed-chip")) {
    chip.addEventListener("click", () => {
      const next = chip.getAttribute("data-speed");
      if (!["SLOW", "MEDIUM", "FAST"].includes(next)) return;
      gimbalState.speed = next;
      gimbalState.speedInitialized = true;
      if (activeCamera) {
        storage.updateCamera(activeCamera.deviceId, { gimbalSpeedPreset: next }).catch(() => {});
      }
      renderGimbalUi();
      resetHudAutoHide();
    });
  }
  $("gimbal-set-home-btn").addEventListener("click", () => {
    $("gimbal-set-home-modal").classList.remove("hidden");
  });
  $("gimbal-set-home-cancel-btn").addEventListener("click", () => {
    $("gimbal-set-home-modal").classList.add("hidden");
  });
  $("gimbal-set-home-confirm-btn").addEventListener("click", () => {
    $("gimbal-set-home-modal").classList.add("hidden");
    activeSession?.setGimbalHome();
  });
  $("gimbal-go-home-btn").addEventListener("click", () => {
    if (gimbalState.status.autoOp !== "NONE") {
      activeSession?.cancelGimbal();
    } else {
      activeSession?.goGimbalHome();
    }
  });

  const gimbalPad = $("gimbal-pad");
  const handleGimbalPointer = (e, isInitialDown) => {
    const rect = gimbalPad.getBoundingClientRect();
    const cx = rect.left + rect.width / 2;
    const cy = rect.top + rect.height / 2;
    const maxRadius = Math.max(1, Math.min(rect.width, rect.height) / 2 - 20);
    const { yaw, pitch, mag } = normalizeJoystickVector(e.clientX - cx, e.clientY - cy, maxRadius);

    if (isInitialDown && mag <= GIMBAL_CENTER_HOLD_RADIUS) {
      setGimbalPuckPosition(yaw, pitch);
      startGimbalCenterHold();
      return;
    }
    if (gimbalHoldTriggered) return;
    if (gimbalHoldRaf !== null && mag <= GIMBAL_CENTER_HOLD_RADIUS) {
      setGimbalPuckPosition(yaw, pitch);
      return;
    }
    if (mag > GIMBAL_CENTER_HOLD_RADIUS) {
      cancelGimbalCenterHold();
    }
    setGimbalPuckPosition(yaw, pitch);
    emitGimbalMove(yaw, pitch);
  };

  gimbalPad.addEventListener("pointerdown", (e) => {
    if (!isGimbalControlsEnabled()) return;
    e.preventDefault();
    e.stopPropagation();
    gimbalPointerId = e.pointerId;
    gimbalState.dragging = true;
    clearTimeout(hudHideTimer);
    gimbalPad.setPointerCapture?.(e.pointerId);
    handleGimbalPointer(e, true);
  });
  gimbalPad.addEventListener("pointermove", (e) => {
    if (gimbalPointerId !== e.pointerId) return;
    if (!isGimbalControlsEnabled()) {
      gimbalPointerId = null;
      stopGimbalMotion();
      return;
    }
    e.preventDefault();
    handleGimbalPointer(e, false);
  });
  for (const evName of ["pointerup", "pointercancel", "lostpointercapture"]) {
    gimbalPad.addEventListener(evName, (e) => {
      if (gimbalPointerId !== null && e.pointerId !== gimbalPointerId) return;
      gimbalPointerId = null;
      gimbalHoldTriggered = false;
      stopGimbalMotion();
    });
  }

  const pttBtn = $("ctrl-ptt-btn");
  pttBtn.addEventListener("pointerdown", (e) => {
    e.preventDefault();
    pttBtn.setPointerCapture?.(e.pointerId);
    activeSession?.startPtt();
    resetHudAutoHide();
  });
  for (const evName of ["pointerup", "pointercancel", "pointerleave"]) {
    pttBtn.addEventListener(evName, () => {
      activeSession?.stopPtt();
    });
  }

  window.addEventListener("keydown", (e) => {
    const tag = document.activeElement?.tagName;
    if (tag === "INPUT" || tag === "TEXTAREA") return;
    if (e.code === "Escape") {
      if (!$("gimbal-set-home-modal").classList.contains("hidden")) {
        e.preventDefault();
        $("gimbal-set-home-modal").classList.add("hidden");
        return;
      }
      if (!$("language-modal").classList.contains("hidden")) {
        e.preventDefault();
        $("language-modal").classList.add("hidden");
        return;
      }
      if (!$("about-modal").classList.contains("hidden")) {
        e.preventDefault();
        $("about-modal").classList.add("hidden");
        return;
      }
      if (!$("logs-modal").classList.contains("hidden")) {
        e.preventDefault();
        $("logs-modal").classList.add("hidden");
        return;
      }
      if (!$("settings-view").classList.contains("hidden")) {
        e.preventDefault();
        closeSettingsView();
        return;
      }
      if (activeCamera && gimbalState.panelOpen) {
        e.preventDefault();
        gimbalState.panelOpen = false;
        gimbalKeysHeld.clear();
        stopGimbalMotion();
        renderGimbalUi();
        return;
      }
      if (activeCamera) {
        e.preventDefault();
        exitViewer();
        return;
      }
    }
    if (activeCamera && gimbalState.panelOpen && isGimbalControlsEnabled()) {
      if (["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].includes(e.code)) {
        e.preventDefault();
        if (!gimbalKeysHeld.has(e.code)) {
          gimbalKeysHeld.add(e.code);
          applyGimbalKeys();
        }
        return;
      }
      if (e.code === "KeyC" && !e.repeat) {
        e.preventDefault();
        activeSession?.recenterGimbal();
        return;
      }
      if (e.code === "KeyH" && !e.repeat && gimbalState.status.hasHome) {
        e.preventDefault();
        activeSession?.goGimbalHome();
        return;
      }
    }
    if (e.code === "Space" && !e.repeat && activeSession) {
      e.preventDefault();
      activeSession.startPtt();
    }
  });
  window.addEventListener("popstate", (ev) => {
    const stateView = ev.state?.view;
    if (activeCamera && stateView !== "viewer") {
      exitViewer({ fromPopState: true });
    } else if (!$("settings-view").classList.contains("hidden") && stateView !== "settings") {
      closeSettingsView({ fromPopState: true });
    }
  });
  window.addEventListener("keyup", (e) => {
    if (gimbalKeysHeld.has(e.code)) {
      gimbalKeysHeld.delete(e.code);
      if (gimbalKeysHeld.size === 0) {
        stopGimbalMotion();
      } else {
        applyGimbalKeys();
      }
    }
    if (e.code === "Space" && activeSession) {
      activeSession.stopPtt();
    }
  });
  window.addEventListener("blur", () => {
    if (gimbalKeysHeld.size > 0 || gimbalState.dragging || gimbalHeldVector.yaw !== 0 || gimbalHeldVector.pitch !== 0) {
      gimbalKeysHeld.clear();
      gimbalPointerId = null;
      stopGimbalMotion();
    }
  });

  window.addEventListener("online", () => signaling.handleNetworkOnline());
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "hidden") {
      gimbalKeysHeld.clear();
      gimbalPointerId = null;
      stopGimbalMotion();
      signaling.handlePageHidden();
    } else if (document.visibilityState === "visible") {
      signaling.handlePageVisible({ resumeIfWanted: Boolean(activeCamera) });
      if (activeCamera) acquireWakeLock();
    }
  });
  window.addEventListener("pageshow", (ev) => {
    if (ev.persisted && activeCamera) {
      signaling.handlePageVisible({ resumeIfWanted: true });
      activeSession?.reconnect();
      acquireWakeLock();
    }
  });
  window.addEventListener("pagehide", () => {
    gimbalKeysHeld.clear();
    stopGimbalMotion();
    activeSession?.stopPtt();
    signaling.stopListening();
    releaseWakeLock();
  });
}

async function bootstrap() {
  // Scrub #pair= from the address bar immediately before any async I/O
  const rawHash = scrubPairHashFromUrl();

  const savedLocalePref = await storage.getSetting("locale", "auto");
  localePref = savedLocalePref || "auto";
  locale = resolveLocale(localePref === "auto" ? null : localePref);
  t = createTranslator(locale);
  applyTranslations();
  wireEvents();

  if ("serviceWorker" in navigator) {
    const hadController = Boolean(navigator.serviceWorker.controller);
    navigator.serviceWorker.addEventListener("controllerchange", () => {
      if (!hadController || swReloading) return;
      if (activeCamera || isPairingInProgress) {
        pendingSwReload = true;
        return;
      }
      swReloading = true;
      window.location.reload();
    });
    navigator.serviceWorker
      .register("./sw.js", { updateViaCache: "none" })
      .then((reg) => {
        reg.update().catch(() => {});
        document.addEventListener("visibilitychange", () => {
          if (document.visibilityState === "visible" && !swReloading) {
            reg.update().catch(() => {});
          }
        });
      })
      .catch(() => {});
  }

  await renderHome();

  if (rawHash) {
    const parsed = parsePairingInputDetailed(rawHash);
    if (parsed.ok) {
      isPairingInProgress = true;
      try {
        await startPairingFromPayload(parsed.payload);
      } finally {
        isPairingInProgress = false;
      }
    } else {
      openPairModal("paste");
      $("pair-error-msg").textContent =
        parsed.reason === "VERSION_MISMATCH" ? t("pair_version_mismatch") : t("pair_invalid_input");
      $("pair-error-msg").classList.remove("hidden");
    }
  }
}

bootstrap().catch((err) => {
  logger.e("App", `Bootstrap error: ${err.message}`);
});
