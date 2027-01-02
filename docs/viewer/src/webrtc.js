import { APP_CONFIG } from "./config.js";
import { generateSessionId, utf8Encode } from "./crypto.js";
import { logger } from "./logger.js";
import { getAlternateBrokerUrl } from "./signaling.js";
import { computeTypicalConnectMs } from "./storage.js";
import { sanitizeDeviceName } from "./ui.js";

export const DEFAULT_TIMEOUT_SEC = 15;
export const DEFAULT_MAX_ATTEMPTS = 5;
export const OFFER_RETRY_INTERVAL_MS = 3000;
export const OFFER_RETRY_WAKING_INTERVAL_MS = 8000;
export const ICE_ESTABLISH_WATCHDOG_MS = 12_000;
export const COUNTDOWN_REVEAL_AFTER_SEC = 2;
export const SLOW_HINT_AFTER_SEC = 5;
export const FIRST_FRAME_FALLBACK_TIMEOUT_MS = 1500;
export const AUTO_RETRY_AFTER_TIMEOUT_MS = 10_000;
export const DISCONNECT_RECONNECT_DELAY_MS = 3000;
export const BATTERY_QUERY_INTERVAL_MS = 15_000;
export const PTT_IDLE_RELEASE_MS = 15_000;

export const MAX_ICE_CANDIDATES = 200;
export const MAX_DATACHANNEL_BYTES = 4_096;
export const GIMBAL_DATACHANNEL_BUFFERED_LIMIT = 16_384;
export const MAX_SDP_CHARS = 32_768;
export const MAX_SDP_LINES = 512;
export const MAX_SDP_MEDIA_SECTIONS = 3;
const ALLOWED_SDP_MEDIA_TYPES = new Set(["video", "audio", "application"]);
const VALID_NIGHT_MODES = new Set(["AUTO", "NIGHT", "NORMAL"]);
const VALID_GIMBAL_STATES = new Set(["UNAVAILABLE", "DISCONNECTED", "CONNECTING", "CONNECTED", "ERROR"]);
const VALID_GIMBAL_AUTO_OPS = new Set(["NONE", "RECENTER", "GO_HOME"]);
const VALID_GIMBAL_SPEEDS = new Set(["SLOW", "MEDIUM", "FAST"]);
const VALID_GIMBAL_ERRORS = new Set([
  "SHARED_APP",
  "BT_OFF",
  "PERMISSION",
  "CONNECT_FAILED",
  "RECENTER_FAILED",
  "SET_HOME_FAILED",
  "GO_HOME_FAILED",
  "NO_HOME"
]);

function roundTo(value, scale) {
  return Math.round(value * scale) / scale;
}

function isFiniteInRange(value, min, max) {
  return typeof value === "number" && Number.isFinite(value) && value >= min && value <= max;
}

export const ICE_SERVERS = APP_CONFIG.webrtc.iceServers;

export const ViewerConnectionStep = Object.freeze({
  CONNECTING_NETWORK: 0,
  REACHING_CAMERA: 1,
  ESTABLISHING_LINK: 2,
  STARTING_VIDEO: 3
});

export function createInitialProgress(typicalConnectMs = null) {
  return {
    currentStep: ViewerConnectionStep.CONNECTING_NETWORK,
    step1DurationMs: null,
    step2DurationMs: null,
    step3DurationMs: null,
    step4DurationMs: null,
    attempt: 1,
    maxAttempts: DEFAULT_MAX_ATTEMPTS,
    remainingTimeoutSec: DEFAULT_TIMEOUT_SEC,
    totalTimeoutSec: DEFAULT_TIMEOUT_SEC,
    isCameraWakingUp: false,
    typicalConnectMs
  };
}

export function elapsedWaitSec(progress) {
  return Math.max(0, (progress.totalTimeoutSec || DEFAULT_TIMEOUT_SEC) - (progress.remainingTimeoutSec ?? 0));
}

export function shouldShowCountdown(progress) {
  return (
    progress.currentStep === ViewerConnectionStep.REACHING_CAMERA &&
    (elapsedWaitSec(progress) >= COUNTDOWN_REVEAL_AFTER_SEC || progress.attempt > 1)
  );
}

export function shouldShowSlowHint(progress) {
  return (
    progress.currentStep === ViewerConnectionStep.REACHING_CAMERA &&
    !progress.isCameraWakingUp &&
    elapsedWaitSec(progress) >= SLOW_HINT_AFTER_SEC
  );
}

export function timeoutProgressFraction(progress) {
  if (!progress.totalTimeoutSec || progress.totalTimeoutSec <= 0) return 0;
  const clamped = Math.max(0, Math.min(progress.totalTimeoutSec, progress.remainingTimeoutSec));
  return clamped / progress.totalTimeoutSec;
}

export function formatDurationSec(durationMs) {
  const clampedMs = Math.max(100, Number(durationMs) || 100);
  return (clampedMs / 1000).toFixed(1);
}

export const ControlCommand = {
  torch: (enabled) => ({ cmd: "TORCH", enabled: Boolean(enabled) }),
  torchReport: (enabled) => ({ cmd: "TORCH_REPORT", enabled: Boolean(enabled) }),
  pttStart: () => ({ cmd: "PTT_START" }),
  pttStop: () => ({ cmd: "PTT_STOP" }),
  rename: (name) => ({ cmd: "RENAME", name: String(name) }),
  battery: (pct, charging) => ({ cmd: "BATTERY", pct: Number(pct), charging: Boolean(charging) }),
  queryBattery: () => ({ cmd: "QUERY_BATTERY" }),
  setNightMode: (mode) => ({ cmd: "SET_NIGHT_MODE", mode: String(mode) }),
  nightModeReport: (mode, active) => ({
    cmd: "NIGHT_MODE_REPORT",
    mode: String(mode),
    active: Boolean(active)
  }),
  fpsReport: (fps) => ({ cmd: "FPS_REPORT", fps: Number(fps) }),
  gimbalMove: (yaw, pitch, speed = null) => {
    const out = {
      cmd: "GIMBAL_MOVE",
      yaw: roundTo(Math.max(-1, Math.min(1, Number(yaw) || 0)), 1000),
      pitch: roundTo(Math.max(-1, Math.min(1, Number(pitch) || 0)), 1000)
    };
    if (typeof speed === "string" && VALID_GIMBAL_SPEEDS.has(speed)) {
      out.speed = speed;
    }
    return out;
  },
  gimbalStop: () => ({ cmd: "GIMBAL_STOP" }),
  gimbalRecenter: () => ({ cmd: "GIMBAL_RECENTER" }),
  gimbalSetHome: () => ({ cmd: "GIMBAL_SET_HOME" }),
  gimbalGoHome: () => ({ cmd: "GIMBAL_GO_HOME" }),
  gimbalCancel: () => ({ cmd: "GIMBAL_CANCEL" }),
  gimbalStatus: (opts = {}) => {
    const out = {
      cmd: "GIMBAL_STATUS",
      available: Boolean(opts.available),
      state: VALID_GIMBAL_STATES.has(opts.state) ? opts.state : "UNAVAILABLE",
      asleep: Boolean(opts.asleep),
      handleActive: Boolean(opts.handleActive),
      autoOp: VALID_GIMBAL_AUTO_OPS.has(opts.autoOp) ? opts.autoOp : "NONE",
      hasHome: Boolean(opts.hasHome),
      speed: VALID_GIMBAL_SPEEDS.has(opts.speed) ? opts.speed : "MEDIUM",
      busy: Boolean(opts.busy)
    };
    if (isFiniteInRange(opts.pan, -180, 180)) out.pan = roundTo(opts.pan, 10);
    if (isFiniteInRange(opts.pitch, -180, 180)) out.pitch = roundTo(opts.pitch, 10);
    if (isFiniteInRange(opts.bat, 0, 100)) out.bat = Math.round(opts.bat);
    if (isFiniteInRange(opts.homePan, -180, 180)) out.homePan = roundTo(opts.homePan, 10);
    if (isFiniteInRange(opts.homePitch, -180, 180)) out.homePitch = roundTo(opts.homePitch, 10);
    if (typeof opts.error === "string" && VALID_GIMBAL_ERRORS.has(opts.error)) out.error = opts.error;
    return out;
  }
};

export function parseControlCommand(jsonStr) {
  if (typeof jsonStr === "string" && utf8Encode(jsonStr).byteLength > MAX_DATACHANNEL_BYTES) {
    return null;
  }
  try {
    const obj = typeof jsonStr === "string" ? JSON.parse(jsonStr) : jsonStr;
    if (!obj || typeof obj.cmd !== "string") return null;
    switch (obj.cmd) {
      case "TORCH":
        if (typeof obj.enabled !== "boolean") return null;
        return { cmd: "TORCH", enabled: obj.enabled };
      case "TORCH_REPORT":
        if (typeof obj.enabled !== "boolean") return null;
        return { cmd: "TORCH_REPORT", enabled: obj.enabled };
      case "PTT_START":
        return { cmd: "PTT_START" };
      case "PTT_STOP":
        return { cmd: "PTT_STOP" };
      case "RENAME":
        if (typeof obj.name !== "string" || obj.name.trim().length === 0 || obj.name.length > 256) {
          return null;
        }
        return { cmd: "RENAME", name: obj.name };
      case "BATTERY":
        if (typeof obj.pct !== "number" || !Number.isFinite(obj.pct) || obj.pct < 0 || obj.pct > 100) {
          return null;
        }
        return { cmd: "BATTERY", pct: Math.round(obj.pct), charging: Boolean(obj.charging) };
      case "QUERY_BATTERY":
        return { cmd: "QUERY_BATTERY" };
      case "SET_NIGHT_MODE":
        if (typeof obj.mode !== "string" || !VALID_NIGHT_MODES.has(obj.mode)) return null;
        return { cmd: "SET_NIGHT_MODE", mode: obj.mode };
      case "NIGHT_MODE_REPORT":
        if (typeof obj.mode !== "string" || !VALID_NIGHT_MODES.has(obj.mode)) return null;
        return { cmd: "NIGHT_MODE_REPORT", mode: obj.mode, active: Boolean(obj.active) };
      case "FPS_REPORT":
        if (typeof obj.fps !== "number" || !Number.isFinite(obj.fps) || obj.fps < 0 || obj.fps > 240) {
          return null;
        }
        return { cmd: "FPS_REPORT", fps: Math.round(obj.fps) };
      case "GIMBAL_MOVE": {
        if (!isFiniteInRange(obj.yaw, -1, 1) || !isFiniteInRange(obj.pitch, -1, 1)) return null;
        const speed = obj.speed == null ? null : obj.speed;
        if (speed !== null && (typeof speed !== "string" || !VALID_GIMBAL_SPEEDS.has(speed))) {
          return null;
        }
        const out = { cmd: "GIMBAL_MOVE", yaw: obj.yaw, pitch: obj.pitch };
        if (speed !== null) out.speed = speed;
        return out;
      }
      case "GIMBAL_STOP":
        return { cmd: "GIMBAL_STOP" };
      case "GIMBAL_RECENTER":
        return { cmd: "GIMBAL_RECENTER" };
      case "GIMBAL_SET_HOME":
        return { cmd: "GIMBAL_SET_HOME" };
      case "GIMBAL_GO_HOME":
        return { cmd: "GIMBAL_GO_HOME" };
      case "GIMBAL_CANCEL":
        return { cmd: "GIMBAL_CANCEL" };
      case "GIMBAL_STATUS": {
        if (typeof obj.available !== "boolean") return null;
        if (typeof obj.state !== "string" || !VALID_GIMBAL_STATES.has(obj.state)) return null;
        const pan = obj.pan == null ? null : obj.pan;
        if (pan !== null && !isFiniteInRange(pan, -180, 180)) return null;
        const pitch = obj.pitch == null ? null : obj.pitch;
        if (pitch !== null && !isFiniteInRange(pitch, -180, 180)) return null;
        const bat = obj.bat == null ? null : obj.bat;
        if (bat !== null && !isFiniteInRange(bat, 0, 100)) return null;
        const autoOp = obj.autoOp == null ? "NONE" : obj.autoOp;
        if (typeof autoOp !== "string" || !VALID_GIMBAL_AUTO_OPS.has(autoOp)) return null;
        const homePan = obj.homePan == null ? null : obj.homePan;
        if (homePan !== null && !isFiniteInRange(homePan, -180, 180)) return null;
        const homePitch = obj.homePitch == null ? null : obj.homePitch;
        if (homePitch !== null && !isFiniteInRange(homePitch, -180, 180)) return null;
        const speed = obj.speed == null ? "MEDIUM" : obj.speed;
        if (typeof speed !== "string" || !VALID_GIMBAL_SPEEDS.has(speed)) return null;
        const error = obj.error == null ? null : obj.error;
        if (error !== null && (typeof error !== "string" || !VALID_GIMBAL_ERRORS.has(error))) {
          return null;
        }
        const parsed = {
          cmd: "GIMBAL_STATUS",
          available: obj.available,
          state: obj.state,
          asleep: Boolean(obj.asleep),
          handleActive: Boolean(obj.handleActive),
          autoOp,
          hasHome: Boolean(obj.hasHome),
          speed,
          busy: Boolean(obj.busy)
        };
        if (pan !== null) parsed.pan = pan;
        if (pitch !== null) parsed.pitch = pitch;
        if (bat !== null) parsed.bat = Math.round(bat);
        if (homePan !== null) parsed.homePan = homePan;
        if (homePitch !== null) parsed.homePitch = homePitch;
        if (error !== null) parsed.error = error;
        return parsed;
      }
      default:
        return null;
    }
  } catch (_) {
    return null;
  }
}

export function candidateDedupeKey(cand) {
  return `${cand.sdpMid ?? ""}:${cand.sdpMLineIndex ?? 0}:${cand.sdp ?? ""}`;
}

export function extractCandidateIp(candidateSdp) {
  if (typeof candidateSdp !== "string") return "";
  const parts = candidateSdp.trim().split(/\s+/);
  return parts.length >= 5 ? parts[4] : "";
}

function expandIpv6Groups(ip) {
  const halves = ip.split("::");
  if (halves.length > 2) return null;

  const parsePart = (part, allowIpv4Tail) => {
    if (!part) return [];
    const tokens = part.split(":");
    const groups = [];
    for (let i = 0; i < tokens.length; i++) {
      const tok = tokens[i];
      if (!tok) return null;
      if (tok.includes(".")) {
        if (!allowIpv4Tail || i !== tokens.length - 1) return null;
        const octets = tok.split(".");
        if (octets.length !== 4) return null;
        const bytes = octets.map((o) => (/^\d{1,3}$/.test(o) ? Number(o) : -1));
        if (bytes.some((b) => b < 0 || b > 255)) return null;
        groups.push((bytes[0] << 8) | bytes[1], (bytes[2] << 8) | bytes[3]);
      } else {
        if (!/^[0-9a-f]{1,4}$/.test(tok)) return null;
        groups.push(parseInt(tok, 16));
      }
    }
    return groups;
  };

  if (halves.length === 1) {
    const all = parsePart(halves[0], true);
    return all && all.length === 8 ? all : null;
  }

  const head = parsePart(halves[0], false);
  const tail = parsePart(halves[1], true);
  if (!head || !tail) return null;
  const fillCount = 8 - head.length - tail.length;
  if (fillCount < 1) return null;
  return [...head, ...new Array(fillCount).fill(0), ...tail];
}

export function isLoopbackIp(ip) {
  if (!ip) return false;
  const lower = ip.toLowerCase();
  if (!lower.includes(":")) {
    return lower === "0.0.0.0" || lower.startsWith("127.");
  }
  const g = expandIpv6Groups(lower);
  if (!g) return false;
  const headZero = g[0] === 0 && g[1] === 0 && g[2] === 0 && g[3] === 0 && g[4] === 0;
  if (!headZero) return false;
  // Unspecified (::, 0:0:0:0:0:0:0:0) or loopback (::1, 0:0:0:0:0:0:0:1)
  if (g[5] === 0 && g[6] === 0 && (g[7] === 0 || g[7] === 1)) return true;
  // IPv4-mapped IPv6 (::ffff:0.0.0.0, ::ffff:127.x.x.x, ::ffff:7f00:1, expanded forms)
  if (g[5] === 0xffff) {
    if (g[6] === 0 && g[7] === 0) return true;
    if ((g[6] >>> 8) === 127) return true;
  }
  return false;
}

export function isPrivateLocalIp(ip) {
  if (!ip) return false;
  const lower = ip.toLowerCase();
  if (lower.endsWith(".local")) return true;
  if (lower.startsWith("10.") || lower.startsWith("192.168.") || lower.startsWith("169.254.")) {
    return true;
  }
  if (/^172\.(1[6-9]|2\d|3[01])\./.test(lower)) return true;
  if (/^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(lower)) return true;
  if (lower.startsWith("fe80:") || /^f[cd][0-9a-f]{2}:/.test(lower)) return true;
  return false;
}

export function isValidRemoteSdp(sdp) {
  if (typeof sdp !== "string" || !sdp.trim() || sdp.length > MAX_SDP_CHARS) return false;
  for (let i = 0; i < sdp.length; i++) {
    const code = sdp.charCodeAt(i);
    if (code < 0x20 && code !== 0x0d && code !== 0x0a && code !== 0x09) return false;
  }
  const lines = sdp
    .split("\n")
    .map((l) => l.replace(/\r$/, ""))
    .filter((l) => l.length > 0);
  if (lines.length === 0 || lines.length > MAX_SDP_LINES) return false;
  if (lines[0] !== "v=0") return false;

  let mediaCount = 0;
  for (const line of lines) {
    if (line.startsWith("m=")) {
      mediaCount += 1;
      if (mediaCount > MAX_SDP_MEDIA_SECTIONS) return false;
      const mediaType = line.slice(2).split(" ")[0].trim();
      if (!ALLOWED_SDP_MEDIA_TYPES.has(mediaType)) return false;
    }
  }
  return mediaCount >= 1 && mediaCount <= MAX_SDP_MEDIA_SECTIONS;
}

export function shouldFilterRemoteCandidate(candidateSdp, { localNetworkGranted = true } = {}) {
  const ip = extractCandidateIp(candidateSdp);
  if (!ip) return false;
  if (isLoopbackIp(ip)) return true;
  if (!localNetworkGranted && isPrivateLocalIp(ip)) return true;
  return false;
}

export async function queryLocalNetworkPermissionState(permissionsApi = globalThis.navigator?.permissions) {
  if (!permissionsApi || typeof permissionsApi.query !== "function") {
    return "unsupported";
  }
  for (const name of ["local-network", "local-network-access"]) {
    try {
      const status = await permissionsApi.query({ name });
      if (status && typeof status.state === "string") {
        return status.state;
      }
    } catch (_) {}
  }
  return "unsupported";
}

export function nextNightMode(current) {
  if (current === "AUTO") return "NIGHT";
  if (current === "NIGHT") return "NORMAL";
  return "AUTO";
}

export function createWebRtcViewerSession({
  camera,
  storage,
  signaling,
  onStateChange = () => {},
  onProgressChange = () => {},
  onStream = () => {},
  onCommand = () => {},
  onCameraUpdate = () => {},
  onDuckAudio = () => {},
  onMicAcquired = () => {},
  onPttStateChange = () => {},
  peerConnectionFactory = null,
  getUserMediaFn = null,
  permissionsApi = globalThis.navigator?.permissions,
  offerRetryIntervalMs = OFFER_RETRY_INTERVAL_MS,
  wakingRetryIntervalMs = OFFER_RETRY_WAKING_INTERVAL_MS,
  iceWatchdogMs = ICE_ESTABLISH_WATCHDOG_MS,
  nowFn = () => Date.now()
}) {
  let pc = null;
  let audioTransceiver = null;
  const dataChannels = new Set();
  let closed = false;
  let sessionGen = 0;
  let currentAttemptSid = null;
  let brokerOverrideUrl = null;
  let localNetworkState = "unsupported";
  let localNetworkGranted = true;

  let currentState = "CONNECTING";
  let progress = createInitialProgress(computeTypicalConnectMs(camera.connectDurationsMs));
  let connectStartMs = 0;
  let stepStartMs = 0;
  let hasRenderedFirstFrame = false;
  let isRemoteDescSet = false;
  let appliedAnswerSdp = null;
  let cameraWakingReceived = false;
  let iceWatchdogRetried = false;
  let cameraName = camera.name || "Camera";

  const seenRemoteCandidates = new Set();
  const pendingRemoteCandidates = [];
  const localCandidates = [];
  let localOfferSdp = null;

  let unsubSignalingMsg = null;
  let unsubSignalingConn = null;
  let countdownTimer = null;
  let retryTimer = null;
  let iceWatchdogTimer = null;
  let autoRetryTimeoutTimer = null;
  let disconnectReconnectTimer = null;
  let firstFrameFallbackTimer = null;
  let batteryPollTimer = null;
  const burstTimers = [];
  let rescheduleOfferRetry = null;

  // PTT state
  let micTrack = null;
  let micIdleTimer = null;
  let pttPressSeq = 0;
  let isPttTransmitting = false;

  function setState(nextState, extra = {}) {
    currentState = nextState;
    onStateChange(nextState, extra);
  }

  function updateProgress(patch) {
    progress = { ...progress, ...patch };
    onProgressChange({ ...progress });
  }

  function clearConnectionTimers() {
    clearInterval(countdownTimer);
    countdownTimer = null;
    clearTimeout(retryTimer);
    retryTimer = null;
    clearTimeout(iceWatchdogTimer);
    iceWatchdogTimer = null;
    clearTimeout(autoRetryTimeoutTimer);
    autoRetryTimeoutTimer = null;
    clearTimeout(disconnectReconnectTimer);
    disconnectReconnectTimer = null;
    clearTimeout(firstFrameFallbackTimer);
    firstFrameFallbackTimer = null;
    clearInterval(batteryPollTimer);
    batteryPollTimer = null;
    while (burstTimers.length) {
      clearTimeout(burstTimers.pop());
    }
    rescheduleOfferRetry = null;
  }

  function releaseMicHardware() {
    clearTimeout(micIdleTimer);
    micIdleTimer = null;
    if (audioTransceiver?.sender && typeof audioTransceiver.sender.replaceTrack === "function") {
      try {
        audioTransceiver.sender.replaceTrack(null).catch(() => {});
      } catch (_) {}
    }
    if (micTrack) {
      try {
        micTrack.stop();
      } catch (_) {}
      micTrack = null;
    }
  }

  function scheduleMicIdleRelease() {
    clearTimeout(micIdleTimer);
    micIdleTimer = setTimeout(() => {
      if (!isPttTransmitting) {
        logger.d("PTT", "Releasing idle microphone track after 15s");
        releaseMicHardware();
      }
    }, PTT_IDLE_RELEASE_MS);
  }

  function sendCommand(cmdObj, { skipIfCongested = false } = {}) {
    const payload = JSON.stringify(cmdObj);
    const openChannels = Array.from(dataChannels).filter((dc) => dc.readyState === "open");
    if (openChannels.length === 0) return false;
    const target = openChannels[openChannels.length - 1];
    if (skipIfCongested && (target.bufferedAmount || 0) > GIMBAL_DATACHANNEL_BUFFERED_LIMIT) {
      return false;
    }
    try {
      target.send(payload);
      return true;
    } catch (err) {
      logger.w("DataChannel", `Send failed: ${err.message}`);
      return false;
    }
  }

  function bindDataChannel(dc) {
    if (!dc || dataChannels.has(dc)) return;
    dataChannels.add(dc);

    const handleOpen = () => {
      logger.i("DataChannel", `DataChannel "${dc.label}" open`);
      sendCommand(ControlCommand.queryBattery());
    };

    dc.onopen = handleOpen;
    if (dc.readyState === "open") {
      handleOpen();
    }
    dc.onmessage = (ev) => {
      if (typeof ev.data !== "string" || utf8Encode(ev.data).byteLength > MAX_DATACHANNEL_BYTES) {
        return;
      }
      const cmd = parseControlCommand(ev.data);
      if (!cmd) return;
      if (cmd.cmd === "RENAME") {
        const sanitized = sanitizeDeviceName(cmd.name, cameraName);
        cameraName = sanitized;
        storage.updateCamera(camera.deviceId, { name: sanitized }).catch(() => {});
        onCameraUpdate({ name: sanitized });
        onCommand({ ...cmd, name: sanitized });
        return;
      }
      onCommand(cmd);
    };
    dc.onclose = () => {
      dataChannels.delete(dc);
    };
    dc.onerror = (err) => {
      logger.w("DataChannel", `Error on channel: ${err?.message || "unknown"}`);
    };
  }

  async function flushPendingIce() {
    if (!pc || !isRemoteDescSet) return;
    while (pendingRemoteCandidates.length > 0) {
      const cand = pendingRemoteCandidates.shift();
      try {
        await pc.addIceCandidate(cand);
      } catch (err) {
        logger.w("WebRTC", `Failed adding buffered ICE candidate: ${err.message}`);
      }
    }
  }

  async function addRemoteIceCandidate(msg) {
    if (shouldFilterRemoteCandidate(msg.sdp, { localNetworkGranted })) {
      logger.d(
        "WebRTC",
        `Filtered remote ICE candidate (${extractCandidateIp(msg.sdp)}, lna=${localNetworkState})`
      );
      return;
    }
    if (seenRemoteCandidates.size >= MAX_ICE_CANDIDATES) {
      return;
    }
    const key = candidateDedupeKey(msg);
    if (seenRemoteCandidates.has(key)) return;
    seenRemoteCandidates.add(key);

    const cand = {
      sdpMid: msg.sdpMid,
      sdpMLineIndex: msg.sdpMLineIndex,
      candidate: msg.sdp
    };
    if (pc && isRemoteDescSet) {
      try {
        await pc.addIceCandidate(cand);
      } catch (err) {
        logger.w("WebRTC", `Failed adding remote ICE candidate: ${err.message}`);
      }
    } else if (pendingRemoteCandidates.length < MAX_ICE_CANDIDATES) {
      pendingRemoteCandidates.push(cand);
    }
  }

  async function completeToLive() {
    if (closed || currentState === "LIVE") return;
    const now = nowFn();
    const step4Dur = Math.max(50, now - stepStartMs);
    const totalDur = Math.max(100, now - connectStartMs);
    updateProgress({
      step4DurationMs: progress.step4DurationMs ?? step4Dur
    });
    setState("LIVE");
    await storage.recordConnectDuration(camera.deviceId, totalDur, now).catch(() => {});
    logger.i("WebRTC", `Stream LIVE (total=${totalDur}ms)`);
  }

  function teardownPeer() {
    clearConnectionTimers();
    if (isPttTransmitting) {
      isPttTransmitting = false;
      onDuckAudio(false);
      onPttStateChange(false);
    }
    releaseMicHardware();
    for (const dc of dataChannels) {
      try {
        dc.close();
      } catch (_) {}
    }
    dataChannels.clear();
    if (pc) {
      try {
        pc.onicecandidate = null;
        pc.ontrack = null;
        pc.ondatachannel = null;
        pc.onconnectionstatechange = null;
        pc.oniceconnectionstatechange = null;
        pc.close();
      } catch (_) {}
      pc = null;
    }
    audioTransceiver = null;
    isRemoteDescSet = false;
    appliedAnswerSdp = null;
    cameraWakingReceived = false;
    localOfferSdp = null;
    localCandidates.length = 0;
    pendingRemoteCandidates.length = 0;
    seenRemoteCandidates.clear();
  }

  function startIceEstablishWatchdog(gen) {
    clearTimeout(iceWatchdogTimer);
    iceWatchdogTimer = setTimeout(() => {
      if (closed || gen !== sessionGen || !pc || pc.connectionState === "connected" || currentState === "LIVE") {
        return;
      }
      if (!iceWatchdogRetried) {
        iceWatchdogRetried = true;
        logger.w(
          "WebRTC",
          `ICE did not reach connected within ${iceWatchdogMs}ms after Answer; retrying once with fresh session`
        );
        startAttempt({ forceFreshSignaling: true });
      } else {
        logger.w("WebRTC", `ICE stalled after Answer (${iceWatchdogMs}ms) on retry; marking FAILED`);
        setState("FAILED", {
          reason: !localNetworkGranted ? "LOCAL_NETWORK_BLOCKED" : "SYMMETRIC_NAT"
        });
      }
    }, iceWatchdogMs);
  }

  async function startAttempt({ forceFreshSignaling = false } = {}) {
    if (closed) return;
    const gen = ++sessionGen;
    const attemptSid = generateSessionId();
    currentAttemptSid = attemptSid;
    teardownPeer();

    connectStartMs = nowFn();
    stepStartMs = connectStartMs;
    hasRenderedFirstFrame = false;
    setState("CONNECTING");
    const refreshedCam = (await storage.getCamera(camera.deviceId)) || camera;
    updateProgress(createInitialProgress(computeTypicalConnectMs(refreshedCam.connectDurationsMs)));

    localNetworkState = await queryLocalNetworkPermissionState(permissionsApi);
    localNetworkGranted = localNetworkState === "granted" || localNetworkState === "unsupported";
    if (!localNetworkGranted) {
      logger.w(
        "WebRTC",
        `Local Network Access permission is "${localNetworkState}"; filtering private LAN ICE candidates to protect UDP sockets`
      );
    }

    const brokerHint = brokerOverrideUrl || refreshedCam.broker || camera.broker || null;
    let mqttConnected =
      (forceFreshSignaling || brokerOverrideUrl) && typeof signaling.forceReconnect === "function"
        ? await signaling.forceReconnect(brokerHint)
        : await signaling.startListening(brokerHint);
    if (closed || gen !== sessionGen) return;

    if (!mqttConnected && typeof signaling.forceReconnect === "function") {
      logger.w("WebRTC", "Initial MQTT connect failed; retrying once with fresh socket");
      mqttConnected = await signaling.forceReconnect(brokerHint);
      if (closed || gen !== sessionGen) return;
    }
    if (!mqttConnected) {
      logger.e("WebRTC", "Signaling broker connection failed");
      setState("FAILED", { reason: "SIGNALING_FAILED" });
      return;
    }

    const afterMqtt = nowFn();
    const step1Dur = Math.max(50, afterMqtt - stepStartMs);
    stepStartMs = afterMqtt;
    updateProgress({
      currentStep: ViewerConnectionStep.REACHING_CAMERA,
      step1DurationMs: step1Dur,
      attempt: 1,
      remainingTimeoutSec: DEFAULT_TIMEOUT_SEC
    });

    const createPc =
      peerConnectionFactory ||
      ((cfg) => new globalThis.RTCPeerConnection(cfg));
    try {
      pc = createPc({ iceServers: ICE_SERVERS, iceCandidatePoolSize: 2 });
    } catch (err) {
      logger.e("WebRTC", `RTCPeerConnection creation failed: ${err.message}`);
      setState("FAILED", { reason: "INIT_FAILED" });
      return;
    }

    // Mandatory Unified Plan order: video (mid 0, recvonly) -> audio (mid 1, sendrecv) -> DataChannel
    pc.addTransceiver("video", { direction: "recvonly" });
    audioTransceiver = pc.addTransceiver("audio", { direction: "sendrecv" });
    const localDc = pc.createDataChannel("control", { ordered: true });
    bindDataChannel(localDc);

    pc.ondatachannel = (ev) => {
      if (ev?.channel) bindDataChannel(ev.channel);
    };

    const mediaStream = typeof globalThis.MediaStream === "function" ? new globalThis.MediaStream() : null;

    pc.ontrack = (ev) => {
      if (closed || gen !== sessionGen) return;
      const track = ev.track;
      const stream = ev.streams?.[0] || mediaStream;
      if (stream && track && !stream.getTracks().includes(track)) {
        try {
          stream.addTrack(track);
        } catch (_) {}
      }
      if (stream) {
        onStream(stream, track);
      }
    };

    pc.onicecandidate = (ev) => {
      if (closed || gen !== sessionGen || !ev?.candidate || !ev.candidate.candidate) return;
      const candObj = {
        sdpMid: ev.candidate.sdpMid ?? "0",
        sdpMLineIndex: ev.candidate.sdpMLineIndex ?? 0,
        sdp: ev.candidate.candidate,
        sid: attemptSid
      };
      if (localCandidates.length < MAX_ICE_CANDIDATES) {
        localCandidates.push(candObj);
      }
      signaling
        .sendPairedMessage(camera, { type: "ICE_CANDIDATE", ...candObj })
        .catch(() => {});
    };

    const handlePeerFailed = () => {
      clearTimeout(iceWatchdogTimer);
      iceWatchdogTimer = null;
      if (!iceWatchdogRetried && currentState !== "LIVE") {
        iceWatchdogRetried = true;
        logger.w("WebRTC", "PeerConnection failed before LIVE; retrying once with fresh session");
        startAttempt({ forceFreshSignaling: true });
        return;
      }
      setState("FAILED", {
        reason: !localNetworkGranted ? "LOCAL_NETWORK_BLOCKED" : "SYMMETRIC_NAT"
      });
    };

    pc.oniceconnectionstatechange = () => {
      if (closed || gen !== sessionGen || !pc) return;
      const iceSt = pc.iceConnectionState;
      logger.d("WebRTC", `IceConnectionState -> ${iceSt}`);
      if (iceSt === "connected" || iceSt === "completed") {
        clearTimeout(iceWatchdogTimer);
        iceWatchdogTimer = null;
      } else if (iceSt === "failed" && pc.connectionState !== "failed") {
        handlePeerFailed();
      }
    };

    pc.onconnectionstatechange = () => {
      if (closed || gen !== sessionGen || !pc) return;
      const st = pc.connectionState;
      logger.i("WebRTC", `PeerConnectionState -> ${st}`);
      if (st === "connected") {
        clearTimeout(iceWatchdogTimer);
        iceWatchdogTimer = null;
        iceWatchdogRetried = false;
        const now = nowFn();
        const step3Dur = Math.max(50, now - stepStartMs);
        stepStartMs = now;
        updateProgress({
          currentStep: ViewerConnectionStep.STARTING_VIDEO,
          step1DurationMs: progress.step1DurationMs ?? 100,
          step2DurationMs: progress.step2DurationMs ?? 200,
          step3DurationMs: step3Dur
        });
        if (hasRenderedFirstFrame) {
          completeToLive();
        } else {
          clearTimeout(firstFrameFallbackTimer);
          firstFrameFallbackTimer = setTimeout(() => {
            if (!closed && gen === sessionGen && pc?.connectionState === "connected") {
              completeToLive();
            }
          }, FIRST_FRAME_FALLBACK_TIMEOUT_MS);
        }
        burstTimers.push(
          setTimeout(() => sendCommand(ControlCommand.queryBattery()), 500),
          setTimeout(() => sendCommand(ControlCommand.queryBattery()), 2000)
        );
        clearInterval(batteryPollTimer);
        batteryPollTimer = setInterval(() => {
          sendCommand(ControlCommand.queryBattery());
        }, BATTERY_QUERY_INTERVAL_MS);
      } else if (st === "failed") {
        handlePeerFailed();
      } else if (st === "disconnected") {
        setState("DISCONNECTED");
        clearTimeout(disconnectReconnectTimer);
        disconnectReconnectTimer = setTimeout(() => {
          if (!closed && gen === sessionGen && currentState === "DISCONNECTED") {
            logger.i("WebRTC", "Auto-reconnecting after 3s disconnect...");
            startAttempt({ forceFreshSignaling: true });
          }
        }, DISCONNECT_RECONNECT_DELAY_MS);
      }
    };

    try {
      const offer = await pc.createOffer();
      if (closed || gen !== sessionGen) return;
      await pc.setLocalDescription(offer);
      if (closed || gen !== sessionGen) return;
      localOfferSdp = offer.sdp;
    } catch (err) {
      logger.e("WebRTC", `Offer creation failed: ${err.message}`);
      setState("FAILED", { reason: "OFFER_FAILED" });
      return;
    }

    let remaining = DEFAULT_TIMEOUT_SEC;
    countdownTimer = setInterval(() => {
      if (closed || gen !== sessionGen || isRemoteDescSet) {
        clearInterval(countdownTimer);
        countdownTimer = null;
        return;
      }
      remaining = Math.max(0, remaining - 1);
      updateProgress({ remainingTimeoutSec: remaining });
      if (remaining <= 0) {
        clearInterval(countdownTimer);
        countdownTimer = null;
        clearTimeout(retryTimer);
        retryTimer = null;
        logger.w("WebRTC", `Camera did not respond within ${DEFAULT_TIMEOUT_SEC}s`);
        setState("CAMERA_TIMEOUT", { timeoutSec: DEFAULT_TIMEOUT_SEC });
        autoRetryTimeoutTimer = setTimeout(() => {
          if (!closed && gen === sessionGen && currentState === "CAMERA_TIMEOUT") {
            const activeUrl =
              typeof signaling.getActiveBrokerUrl === "function" ? signaling.getActiveBrokerUrl() : null;
            const altUrl = activeUrl ? getAlternateBrokerUrl(activeUrl) : null;
            if (altUrl) {
              brokerOverrideUrl = altUrl;
              logger.i("WebRTC", `Auto-retrying after CameraTimeout on alternate broker: ${altUrl}`);
            } else {
              logger.i("WebRTC", "Auto-retrying after CameraTimeout...");
            }
            startAttempt({ forceFreshSignaling: true });
          }
        }, AUTO_RETRY_AFTER_TIMEOUT_MS);
      }
    }, 1000);

    let attempt = 1;
    const scheduleRetry = (customDelayMs = null) => {
      clearTimeout(retryTimer);
      retryTimer = null;
      if (closed || gen !== sessionGen || isRemoteDescSet || attempt >= DEFAULT_MAX_ATTEMPTS) return;
      const delayMs =
        customDelayMs !== null
          ? customDelayMs
          : cameraWakingReceived
            ? wakingRetryIntervalMs
            : offerRetryIntervalMs;
      retryTimer = setTimeout(async () => {
        if (
          closed ||
          gen !== sessionGen ||
          isRemoteDescSet ||
          currentState === "CAMERA_TIMEOUT" ||
          !localOfferSdp
        ) {
          return;
        }
        attempt += 1;
        updateProgress({ attempt });
        if (attempt >= 2 && currentState === "CONNECTING") {
          setState("WAITING_RESPONSE");
        }
        await signaling.sendPairedMessage(
          camera,
          { type: "OFFER", sdp: localOfferSdp, sid: attemptSid },
          { isOffer: true }
        );
        for (const cand of localCandidates) {
          signaling
            .sendPairedMessage(camera, { type: "ICE_CANDIDATE", ...cand })
            .catch(() => {});
        }
        scheduleRetry();
      }, delayMs);
    };
    rescheduleOfferRetry = (delayMs) => scheduleRetry(delayMs);
    scheduleRetry();

    const offerSent = await signaling.sendPairedMessage(
      camera,
      { type: "OFFER", sdp: localOfferSdp, sid: attemptSid },
      { isOffer: true }
    );
    if (!offerSent && !closed && gen === sessionGen && !isRemoteDescSet) {
      logger.w("WebRTC", "Initial Offer publish failed; Offer retry timer will retransmit");
    }
  }

  function start() {
    closed = false;
    unsubSignalingMsg = signaling.onMessage(async ({ senderId, message }) => {
      if (closed || senderId !== camera.deviceId || !message) return;
      // Enforce strict sid binding on all session responses (kills cross-reload replay)
      if (!message.sid || message.sid !== currentAttemptSid) {
        return;
      }
      switch (message.type) {
        case "CAMERA_WAKING": {
          cameraWakingReceived = true;
          if (message.cameraName) {
            cameraName = sanitizeDeviceName(message.cameraName, cameraName);
            onCameraUpdate({ name: cameraName });
          }
          updateProgress({ isCameraWakingUp: true });
          if (!isRemoteDescSet && typeof rescheduleOfferRetry === "function") {
            rescheduleOfferRetry(wakingRetryIntervalMs);
          }
          break;
        }
        case "ANSWER": {
          if (!isValidRemoteSdp(message.sdp)) {
            logger.w("WebRTC", `Rejected malformed remote Answer SDP (len=${typeof message.sdp === "string" ? message.sdp.length : 0})`);
            return;
          }
          if (isRemoteDescSet) {
            if (appliedAnswerSdp === message.sdp) {
              logger.d("WebRTC", "Ignoring duplicate Answer with identical SDP");
              return;
            }
            if (pc?.connectionState !== "connected" && currentState !== "LIVE") {
              logger.w("WebRTC", "Received newer Answer after PeerConnection already stable; restarting attempt to resync");
              startAttempt();
            }
            return;
          }
          clearInterval(countdownTimer);
          countdownTimer = null;
          clearTimeout(retryTimer);
          retryTimer = null;
          const answerGen = sessionGen;
          const now = nowFn();
          const step2Dur = Math.max(50, now - stepStartMs);
          stepStartMs = now;
          brokerOverrideUrl = null;
          if (typeof signaling.getActiveBrokerHost === "function") {
            const workingBroker = signaling.getActiveBrokerHost();
            storage.updateCamera(camera.deviceId, { broker: workingBroker }).catch(() => {});
          }
          updateProgress({
            currentStep: ViewerConnectionStep.ESTABLISHING_LINK,
            step2DurationMs: step2Dur,
            isCameraWakingUp: false
          });
          if (message.cameraName) {
            cameraName = sanitizeDeviceName(message.cameraName, cameraName);
            storage.updateCamera(camera.deviceId, { name: cameraName }).catch(() => {});
            onCameraUpdate({ name: cameraName });
          }
          if (typeof message.fps === "number" && Number.isFinite(message.fps) && message.fps >= 0 && message.fps <= 240) {
            onCameraUpdate({ fps: Math.round(message.fps) });
          }
          if (pc) {
            try {
              await pc.setRemoteDescription({ type: "answer", sdp: message.sdp });
              if (closed || answerGen !== sessionGen) return;
              isRemoteDescSet = true;
              appliedAnswerSdp = message.sdp;
              if (currentState !== "LIVE") {
                setState("STARTING_STREAM");
              }
              startIceEstablishWatchdog(answerGen);
              await flushPendingIce();
              for (const cand of localCandidates) {
                signaling
                  .sendPairedMessage(camera, { type: "ICE_CANDIDATE", ...cand })
                  .catch(() => {});
              }
            } catch (err) {
              logger.e("WebRTC", `Failed setting remote answer: ${err.message}`);
            }
          }
          break;
        }
        case "ICE_CANDIDATE":
          await addRemoteIceCandidate(message);
          break;
        case "REJECT":
          clearConnectionTimers();
          setState("REJECTED", {
            reason: sanitizeDeviceName(message.reason || "REJECTED", "REJECTED")
          });
          break;
        default:
          break;
      }
    });

    unsubSignalingConn = signaling.onConnectionChange((connected) => {
      if (
        connected &&
        !closed &&
        (currentState === "DISCONNECTED" ||
          currentState === "FAILED" ||
          currentState === "CAMERA_TIMEOUT")
      ) {
        logger.i("WebRTC", "Signaling restored — reconnecting camera session");
        startAttempt();
      }
    });

    startAttempt();
  }

  async function startPtt() {
    const seq = ++pttPressSeq;
    clearTimeout(micIdleTimer);
    micIdleTimer = null;

    if (!audioTransceiver?.sender) return false;

    if (!micTrack || micTrack.readyState === "ended") {
      const gum =
        getUserMediaFn ||
        ((c) => globalThis.navigator.mediaDevices.getUserMedia(c));
      try {
        const stream = await gum({
          audio: {
            echoCancellation: true,
            noiseSuppression: true,
            autoGainControl: true
          },
          video: false
        });
        const newTrack = stream.getAudioTracks()[0] || null;
        if (!newTrack) return false;

        if (closed || seq !== pttPressSeq) {
          try {
            newTrack.stop();
          } catch (_) {}
          return false;
        }

        micTrack = newTrack;
        await audioTransceiver.sender.replaceTrack(micTrack);
        onMicAcquired();
      } catch (err) {
        logger.w("PTT", `Microphone acquisition failed: ${err.message}`);
        return false;
      }
    }

    if (closed || seq !== pttPressSeq) {
      if (micTrack) micTrack.enabled = false;
      return false;
    }

    micTrack.enabled = true;
    isPttTransmitting = true;
    onDuckAudio(true);
    onPttStateChange(true);
    sendCommand(ControlCommand.pttStart());
    return true;
  }

  function stopPtt() {
    pttPressSeq += 1;
    if (micTrack) {
      micTrack.enabled = false;
      scheduleMicIdleRelease();
    }
    if (isPttTransmitting) {
      isPttTransmitting = false;
      onDuckAudio(false);
      onPttStateChange(false);
      sendCommand(ControlCommand.pttStop());
    }
  }

  return {
    start,
    reconnect: () => {
      iceWatchdogRetried = false;
      if (currentState === "CAMERA_TIMEOUT") {
        const activeUrl =
          typeof signaling.getActiveBrokerUrl === "function" ? signaling.getActiveBrokerUrl() : null;
        const altUrl = activeUrl ? getAlternateBrokerUrl(activeUrl) : null;
        if (altUrl) {
          brokerOverrideUrl = altUrl;
          logger.i("WebRTC", `Manual reconnect after CameraTimeout switching to alternate broker: ${altUrl}`);
        }
      }
      return startAttempt({ forceFreshSignaling: true });
    },
    notifyFirstFrame() {
      hasRenderedFirstFrame = true;
      if (
        progress.currentStep === ViewerConnectionStep.STARTING_VIDEO ||
        pc?.connectionState === "connected"
      ) {
        completeToLive();
      }
    },
    sendCommand,
    setTorch: (enabled) => sendCommand(ControlCommand.torch(enabled)),
    setNightMode: (mode) => sendCommand(ControlCommand.setNightMode(mode)),
    queryBattery: () => sendCommand(ControlCommand.queryBattery()),
    moveGimbal: (yaw, pitch, speed) =>
      sendCommand(ControlCommand.gimbalMove(yaw, pitch, speed), { skipIfCongested: true }),
    stopGimbal: () => sendCommand(ControlCommand.gimbalStop()),
    recenterGimbal: () => sendCommand(ControlCommand.gimbalRecenter()),
    setGimbalHome: () => sendCommand(ControlCommand.gimbalSetHome()),
    goGimbalHome: () => sendCommand(ControlCommand.gimbalGoHome()),
    cancelGimbal: () => sendCommand(ControlCommand.gimbalCancel()),
    startPtt,
    stopPtt,
    close() {
      closed = true;
      sessionGen += 1;
      if (unsubSignalingMsg) {
        unsubSignalingMsg();
        unsubSignalingMsg = null;
      }
      if (unsubSignalingConn) {
        unsubSignalingConn();
        unsubSignalingConn = null;
      }
      teardownPeer();
    },
    _getState: () => currentState,
    _getProgress: () => ({ ...progress }),
    _getAttemptSid: () => currentAttemptSid,
    _getIceCacheSizes: () => ({
      seen: seenRemoteCandidates.size,
      pending: pendingRemoteCandidates.length,
      local: localCandidates.length
    })
  };
}
