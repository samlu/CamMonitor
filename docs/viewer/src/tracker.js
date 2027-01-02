/**
 * Pure-JS FollowMode engine mirrored 1:1 with Android Phase 1:
 * - Multi-object IoU + centroid tracker with damped linear velocity & EMA smoothing
 * - Hardware-tuned damped PD servo with exact om7lib deadzone-quadratic pre-compensation
 * - Lifecycle state machine (OFF / INITIALIZING / SELECTING / TRACKING / LOST_GRACE / PAUSED)
 *   with 300ms lost-stop, 3s auto-untrack, and 15s one-shot GoHome/Recenter fallback
 */

export const SUBJECT_LABELS = Object.freeze(
  new Set([
    "person",
    "dog",
    "cat",
    "bird",
    "horse",
    "sheep",
    "cow",
    "elephant",
    "bear",
    "zebra",
    "giraffe"
  ])
);

export const FollowModeClassFilter = Object.freeze({
  SUBJECTS_ONLY: "SUBJECTS_ONLY",
  ALL_OBJECTS: "ALL_OBJECTS"
});

export const FollowModePhase = Object.freeze({
  OFF: "OFF",
  INITIALIZING: "INITIALIZING",
  SELECTING: "SELECTING",
  TRACKING: "TRACKING",
  LOST_GRACE: "LOST_GRACE",
  PAUSED: "PAUSED"
});

export const FollowModePauseReason = Object.freeze({
  NONE: "NONE",
  HANDLE_ACTIVE: "HANDLE_ACTIVE",
  BUSY: "BUSY",
  ASLEEP: "ASLEEP",
  OFFLINE: "OFFLINE"
});

export const FollowModeNotice = Object.freeze({
  NONE: "NONE",
  TARGET_LOST: "TARGET_LOST",
  RETURNING_HOME: "RETURNING_HOME",
  RETURNING_CENTER: "RETURNING_CENTER",
  INIT_FAILED: "INIT_FAILED"
});

export const SERVO_DEFAULTS = Object.freeze({
  engageDeadband: 0.1,
  settleDeadband: 0.055,
  kp: 1.25,
  kd: 0.2,
  errorSmoothingAlpha: 0.55,
  maxLinearOutput: 0.58,
  maxCommandOutput: 0.78,
  om7Deadzone: 0.08,
  postStopCooldownMs: 220,
  cooldownOverrideError: 0.2,
  personFramingYRatio: 0.26,
  personTopClipBlendThreshold: 0.1,
  personTopClipFramingY: 0.15,
  minDtSec: 0.04,
  maxDtSec: 0.5,
  defaultDtSec: 0.125,
  maxDerivative: 2.0
});

export const TRACKER_DEFAULTS = Object.freeze({
  newCandidateMinScore: 0.42,
  lockedMinScore: 0.3,
  minMatchScore: 0.22,
  boxSmoothingAlpha: 0.5,
  velocitySmoothingAlpha: 0.4,
  unselectedPersistenceMs: 400,
  lockedGracePersistenceMs: 3000,
  iouWeight: 0.65,
  distWeight: 0.35,
  centerDistNormalizer: 0.35,
  maxVelocity: 2.0
});

export const STATE_DEFAULTS = Object.freeze({
  lostStopDelayMs: 300,
  lostUntrackTimeoutMs: 3000,
  autoReturnAfterLossMs: 15000,
  noticeDurationMs: 3000
});

function clamp(v, min, max) {
  return Math.max(min, Math.min(max, v));
}

function lerp(a, b, alpha) {
  return a + (b - a) * alpha;
}

export function normalizeLabel(label) {
  return typeof label === "string" ? label.trim().toLowerCase() : "";
}

export function matchesClassFilter(filter, label) {
  const normalized = normalizeLabel(label);
  if (!normalized) return false;
  if (filter === FollowModeClassFilter.ALL_OBJECTS) return true;
  return SUBJECT_LABELS.has(normalized);
}

export function clampRect(box) {
  const left = clamp(Number(box.left) || 0, 0, 1);
  const top = clamp(Number(box.top) || 0, 0, 1);
  const right = clamp(Number(box.right) || 0, left, 1);
  const bottom = clamp(Number(box.bottom) || 0, top, 1);
  return { left, top, right, bottom };
}

export function rectWidth(box) {
  return Math.max(0, box.right - box.left);
}

export function rectHeight(box) {
  return Math.max(0, box.bottom - box.top);
}

export function rectArea(box) {
  return rectWidth(box) * rectHeight(box);
}

export function rectCenterX(box) {
  return (box.left + box.right) * 0.5;
}

export function rectCenterY(box) {
  return (box.top + box.bottom) * 0.5;
}

export function rectIou(a, b) {
  const il = Math.max(a.left, b.left);
  const it = Math.max(a.top, b.top);
  const ir = Math.min(a.right, b.right);
  const ib = Math.min(a.bottom, b.bottom);
  const interW = Math.max(0, ir - il);
  const interH = Math.max(0, ib - it);
  const interArea = interW * interH;
  if (interArea <= 0) return 0;
  const unionArea = rectArea(a) + rectArea(b) - interArea;
  return unionArea <= 0 ? 0 : clamp(interArea / unionArea, 0, 1);
}

export function rectContainsWithSlop(box, x, y, slopX, slopY) {
  const sx = Math.max(0, slopX);
  const sy = Math.max(0, slopY);
  return (
    x >= box.left - sx &&
    x <= box.right + sx &&
    y >= box.top - sy &&
    y <= box.bottom + sy
  );
}

export function computeUprightFrameSize(srcW, srcH, rotationDeg = 0, maxDim = 320) {
  const w = Math.max(1, Number(srcW) || 1);
  const h = Math.max(1, Number(srcH) || 1);
  const rot = ((Math.round(Number(rotationDeg) || 0) % 360) + 360) % 360;
  const uprightW = rot === 90 || rot === 270 ? h : w;
  const uprightH = rot === 90 || rot === 270 ? w : h;
  const maxSide = Math.max(uprightW, uprightH);
  if (maxSide <= maxDim) {
    return { width: uprightW, height: uprightH, rotationDeg: rot };
  }
  const scale = maxDim / maxSide;
  return {
    width: Math.max(1, Math.round(uprightW * scale)),
    height: Math.max(1, Math.round(uprightH * scale)),
    rotationDeg: rot
  };
}

/**
 * People aim at the nose tip (26% from top) with a smooth top-edge clip blend
 * (box.top < 0.10 -> <= 0.15) so standing up out of frame tilts the gimbal
 * back up without step discontinuities; animals/others aim at center (50%).
 */
export function framingPoint(box, label) {
  const isPerson = normalizeLabel(label) === "person";
  const tx = rectCenterX(box);
  if (!isPerson) {
    return { tx, ty: rectCenterY(box) };
  }
  const h = rectHeight(box);
  const headY = box.top + h * SERVO_DEFAULTS.personFramingYRatio;
  if (box.top < SERVO_DEFAULTS.personTopClipBlendThreshold) {
    const blend = clamp(
      (SERVO_DEFAULTS.personTopClipBlendThreshold - box.top) /
        SERVO_DEFAULTS.personTopClipBlendThreshold,
      0,
      1
    );
    const clippedTarget = Math.min(headY, SERVO_DEFAULTS.personTopClipFramingY);
    return { tx, ty: headY + (clippedTarget - headY) * blend };
  }
  return { tx, ty: headY };
}

/**
 * Inverse-rotates display-space error (ex, ey) by -userRotationDeg
 * into camera-native (0°) gimbal axes.
 */
export function displayToCameraError(ex, ey, userRotationDeg = 0) {
  const normalized = ((Math.round(Number(userRotationDeg) || 0) % 360) + 360) % 360;
  switch (normalized) {
    case 90:
      return { camEx: -ey, camEy: ex };
    case 180:
      return { camEx: -ex, camEy: -ey };
    case 270:
      return { camEx: ey, camEy: -ex };
    default:
      return { camEx: ex, camEy: ey };
  }
}

export function createFollowModeTracker(opts = {}) {
  const cfg = { ...TRACKER_DEFAULTS, ...opts };
  let nextTrackId = 1;
  const tracks = new Map();

  function shiftAndClamp(box, dx, dy) {
    return clampRect({
      left: box.left + dx,
      top: box.top + dy,
      right: box.right + dx,
      bottom: box.bottom + dy
    });
  }

  return {
    update(detections, nowMs, filter, lockedTrackId) {
      const validDetections = [];
      for (const det of detections || []) {
        const label = normalizeLabel(det?.label);
        const score = Number(det?.score);
        const box = det?.box;
        if (!label || !Number.isFinite(score) || !box) continue;
        if (
          !Number.isFinite(box.left) ||
          !Number.isFinite(box.top) ||
          !Number.isFinite(box.right) ||
          !Number.isFinite(box.bottom)
        ) {
          continue;
        }
        const clampedBox = clampRect(box);
        if (rectArea(clampedBox) <= 0) continue;
        const lockedTrack = lockedTrackId != null ? tracks.get(lockedTrackId) : null;
        const allowedForLock =
          lockedTrack != null && lockedTrack.label === label && score >= cfg.lockedMinScore;
        if ((matchesClassFilter(filter, label) && score >= cfg.lockedMinScore) || allowedForLock) {
          validDetections.push({ label, score, box: clampedBox });
        }
      }

      // Predict positions for existing tracks.
      const predicted = new Map();
      for (const [id, track] of tracks.entries()) {
        const dtSec = clamp((nowMs - track.lastSeenMs) / 1000, 0, 0.5);
        const damping = dtSec > 0 ? 0.7 : 0;
        predicted.set(
          id,
          shiftAndClamp(
            track.box,
            track.velocityX * dtSec * damping,
            track.velocityY * dtSec * damping
          )
        );
      }

      // Build greedy same-label match candidates.
      const candidates = [];
      for (const [id, track] of tracks.entries()) {
        const predBox = predicted.get(id) || track.box;
        const minScoreForTrack =
          id === lockedTrackId ? cfg.lockedMinScore : cfg.newCandidateMinScore;
        for (let detIdx = 0; detIdx < validDetections.length; detIdx++) {
          const det = validDetections[detIdx];
          if (det.label !== track.label || det.score < minScoreForTrack) continue;
          const iou = rectIou(predBox, det.box);
          const centerDist = Math.hypot(
            rectCenterX(predBox) - rectCenterX(det.box),
            rectCenterY(predBox) - rectCenterY(det.box)
          );
          const distScore = Math.max(0, 1 - centerDist / cfg.centerDistNormalizer);
          const combined = cfg.iouWeight * iou + cfg.distWeight * distScore;
          if (combined >= cfg.minMatchScore) {
            candidates.push({ trackId: id, detIdx, score: combined });
          }
        }
      }

      candidates.sort((a, b) => b.score - a.score);

      const matchedTrackIds = new Set();
      const matchedDetIndices = new Set();

      for (const c of candidates) {
        if (matchedTrackIds.has(c.trackId) || matchedDetIndices.has(c.detIdx)) continue;
        matchedTrackIds.add(c.trackId);
        matchedDetIndices.add(c.detIdx);

        const prev = tracks.get(c.trackId);
        const det = validDetections[c.detIdx];
        const dtSec = (nowMs - prev.lastSeenMs) / 1000;

        const smoothedBox = clampRect({
          left: lerp(prev.box.left, det.box.left, cfg.boxSmoothingAlpha),
          top: lerp(prev.box.top, det.box.top, cfg.boxSmoothingAlpha),
          right: lerp(prev.box.right, det.box.right, cfg.boxSmoothingAlpha),
          bottom: lerp(prev.box.bottom, det.box.bottom, cfg.boxSmoothingAlpha)
        });

        let vx = 0;
        let vy = 0;
        if (dtSec > 0 && dtSec <= 1.0) {
          const instVx = clamp(
            (rectCenterX(smoothedBox) - rectCenterX(prev.box)) / dtSec,
            -cfg.maxVelocity,
            cfg.maxVelocity
          );
          const instVy = clamp(
            (rectCenterY(smoothedBox) - rectCenterY(prev.box)) / dtSec,
            -cfg.maxVelocity,
            cfg.maxVelocity
          );
          vx = lerp(prev.velocityX, instVx, cfg.velocitySmoothingAlpha);
          vy = lerp(prev.velocityY, instVy, cfg.velocitySmoothingAlpha);
        }

        tracks.set(c.trackId, {
          trackId: c.trackId,
          label: prev.label,
          score: det.score,
          box: smoothedBox,
          velocityX: vx,
          velocityY: vy,
          lastSeenMs: nowMs,
          isLocked: c.trackId === lockedTrackId
        });
      }

      // Prune expired unmatched tracks.
      for (const [id, track] of Array.from(tracks.entries())) {
        const isLocked = id === lockedTrackId;
        if (!matchedTrackIds.has(id)) {
          const ageMs = nowMs - track.lastSeenMs;
          const maxAge = isLocked ? cfg.lockedGracePersistenceMs : cfg.unselectedPersistenceMs;
          if (ageMs > maxAge) {
            tracks.delete(id);
            continue;
          }
          tracks.set(id, { ...track, isLocked });
        }
      }

      // Spawn new tracks for unmatched detections.
      for (let detIdx = 0; detIdx < validDetections.length; detIdx++) {
        if (matchedDetIndices.has(detIdx)) continue;
        const det = validDetections[detIdx];
        if (det.score < cfg.newCandidateMinScore || !matchesClassFilter(filter, det.label)) {
          continue;
        }
        const id = nextTrackId++;
        tracks.set(id, {
          trackId: id,
          label: det.label,
          score: det.score,
          box: det.box,
          velocityX: 0,
          velocityY: 0,
          lastSeenMs: nowMs,
          isLocked: id === lockedTrackId
        });
      }

      return Array.from(tracks.values());
    },

    hitTest(visibleTracks, nx, ny, slopX, slopY) {
      if (!Number.isFinite(nx) || !Number.isFinite(ny)) return null;
      let best = null;
      let bestArea = Infinity;
      let bestDist = Infinity;
      for (const track of visibleTracks || []) {
        if (!rectContainsWithSlop(track.box, nx, ny, slopX, slopY)) continue;
        const area = rectArea(track.box);
        const dist = Math.hypot(rectCenterX(track.box) - nx, rectCenterY(track.box) - ny);
        if (area < bestArea - 1e-9 || (Math.abs(area - bestArea) <= 1e-9 && dist < bestDist)) {
          best = track;
          bestArea = area;
          bestDist = dist;
        }
      }
      return best;
    },

    reset() {
      tracks.clear();
      nextTrackId = 1;
    }
  };
}

export function createFollowModeServo(opts = {}) {
  const cfg = { ...SERVO_DEFAULTS, ...opts };
  let lastUpdateMs = null;
  let lastStopMs = null;
  let smoothedEx = 0;
  let smoothedEy = 0;
  let prevSmoothedEx = 0;
  let prevSmoothedEy = 0;
  let isPanMoving = false;
  let isTiltMoving = false;
  let wasMoving = false;

  function computeNonReversingPd(error, derivative) {
    const raw = cfg.kp * error + cfg.kd * derivative;
    if (error > 0) return clamp(raw, 0, cfg.maxLinearOutput);
    if (error < 0) return clamp(raw, -cfg.maxLinearOutput, 0);
    return 0;
  }

  function compensateQuadraticCurve(linearOutput) {
    if (!Number.isFinite(linearOutput) || linearOutput === 0) return 0;
    const mag = clamp(Math.abs(linearOutput), 0, 1);
    const compensated = cfg.om7Deadzone + (1 - cfg.om7Deadzone) * Math.sqrt(mag);
    return clamp(Math.sign(linearOutput) * compensated, -cfg.maxCommandOutput, cfg.maxCommandOutput);
  }

  return {
    compensateQuadraticCurve,
    computeCommand(box, label, userRotationDeg, nowMs) {
      const { tx, ty } = framingPoint(box, label);
      const displayEx = tx - 0.5;
      const displayEy = 0.5 - ty;
      const { camEx, camEy } = displayToCameraError(displayEx, displayEy, userRotationDeg);

      const prevMs = lastUpdateMs;
      const dtSec =
        prevMs === null
          ? cfg.defaultDtSec
          : clamp((nowMs - prevMs) / 1000, cfg.minDtSec, cfg.maxDtSec);
      lastUpdateMs = nowMs;

      if (prevMs === null) {
        smoothedEx = camEx;
        smoothedEy = camEy;
        prevSmoothedEx = camEx;
        prevSmoothedEy = camEy;
      } else {
        prevSmoothedEx = smoothedEx;
        prevSmoothedEy = smoothedEy;
        smoothedEx += (camEx - smoothedEx) * cfg.errorSmoothingAlpha;
        smoothedEy += (camEy - smoothedEy) * cfg.errorSmoothingAlpha;
      }

      const inCooldown = !wasMoving && lastStopMs !== null && nowMs - lastStopMs < cfg.postStopCooldownMs;
      const effectiveEngage = inCooldown ? cfg.cooldownOverrideError : cfg.engageDeadband;

      isPanMoving = isPanMoving
        ? Math.abs(smoothedEx) >= cfg.settleDeadband
        : Math.abs(smoothedEx) > effectiveEngage;
      isTiltMoving = isTiltMoving
        ? Math.abs(smoothedEy) >= cfg.settleDeadband
        : Math.abs(smoothedEy) > effectiveEngage;

      if (!isPanMoving && !isTiltMoving) {
        const stopNeeded = wasMoving;
        wasMoving = false;
        if (stopNeeded) {
          lastStopMs = nowMs;
          return { type: "STOP" };
        }
        return null;
      }

      const dx = clamp((smoothedEx - prevSmoothedEx) / dtSec, -cfg.maxDerivative, cfg.maxDerivative);
      const dy = clamp((smoothedEy - prevSmoothedEy) / dtSec, -cfg.maxDerivative, cfg.maxDerivative);

      const linearYaw = isPanMoving ? computeNonReversingPd(smoothedEx, dx) : 0;
      const linearPitch = isTiltMoving ? computeNonReversingPd(smoothedEy, dy) : 0;

      const yaw = compensateQuadraticCurve(linearYaw);
      const pitch = compensateQuadraticCurve(linearPitch);

      if (yaw === 0 && pitch === 0) {
        const stopNeeded = wasMoving;
        wasMoving = false;
        if (stopNeeded) {
          lastStopMs = nowMs;
          return { type: "STOP" };
        }
        return null;
      }

      wasMoving = true;
      return { type: "MOVE", yaw, pitch, speed: "MEDIUM" };
    },
    reset() {
      lastUpdateMs = null;
      lastStopMs = null;
      smoothedEx = 0;
      smoothedEy = 0;
      prevSmoothedEx = 0;
      prevSmoothedEy = 0;
      isPanMoving = false;
      isTiltMoving = false;
      wasMoving = false;
    }
  };
}

function createDefaultGimbalStatus() {
  return {
    available: false,
    state: "UNAVAILABLE",
    asleep: false,
    handleActive: false,
    hasHome: false,
    busy: false
  };
}

export function createFollowModeStateMachine(opts = {}) {
  const cfg = { ...STATE_DEFAULTS, ...opts };
  const tracker = opts.tracker || createFollowModeTracker();
  const servo = opts.servo || createFollowModeServo();

  let uiState = {
    phase: FollowModePhase.OFF,
    classFilter: FollowModeClassFilter.SUBJECTS_ONLY,
    visibleObjects: [],
    followModeId: null,
    activeLabel: null,
    pauseReason: FollowModePauseReason.NONE,
    notice: FollowModeNotice.NONE
  };

  let lastGimbalStatus = createDefaultGimbalStatus();
  let lastTracks = [];
  let lostSinceMs = null;
  let lostStopSent = false;
  let autoReturnDeadlineMs = null;
  let noticeExpiresAtMs = null;

  function derivePauseReason(status) {
    if (!status || status.state !== "CONNECTED") return FollowModePauseReason.OFFLINE;
    if (status.asleep) return FollowModePauseReason.ASLEEP;
    if (status.handleActive) return FollowModePauseReason.HANDLE_ACTIVE;
    if (status.busy) return FollowModePauseReason.BUSY;
    return FollowModePauseReason.NONE;
  }

  function clearLostAndReturnTimers() {
    lostSinceMs = null;
    lostStopSent = false;
    autoReturnDeadlineMs = null;
  }

  function checkNoticeExpiry(nowMs) {
    if (noticeExpiresAtMs !== null && nowMs >= noticeExpiresAtMs && uiState.notice !== FollowModeNotice.NONE) {
      noticeExpiresAtMs = null;
      uiState = { ...uiState, notice: FollowModeNotice.NONE };
    }
  }

  function transitionToLostSelecting(lostStartMs, nowMs) {
    servo.reset();
    lostSinceMs = null;
    lostStopSent = false;
    autoReturnDeadlineMs = lostStartMs + cfg.autoReturnAfterLossMs;
    const visible = lastTracks
      .filter(
        (t) =>
          matchesClassFilter(uiState.classFilter, t.label) &&
          nowMs - t.lastSeenMs <= TRACKER_DEFAULTS.unselectedPersistenceMs
      )
      .map((t) => ({ ...t, isLocked: false }));
    uiState = {
      ...uiState,
      phase: FollowModePhase.SELECTING,
      visibleObjects: visible,
      followModeId: null,
      activeLabel: null,
      pauseReason: derivePauseReason(lastGimbalStatus),
      notice: FollowModeNotice.TARGET_LOST
    };
    noticeExpiresAtMs = nowMs + cfg.noticeDurationMs;
  }

  function turnOff(sendStop = true) {
    const wasActive = uiState.phase !== FollowModePhase.OFF;
    tracker.reset();
    servo.reset();
    lastTracks = [];
    clearLostAndReturnTimers();
    noticeExpiresAtMs = null;
    uiState = {
      phase: FollowModePhase.OFF,
      classFilter: uiState.classFilter,
      visibleObjects: [],
      followModeId: null,
      activeLabel: null,
      pauseReason: FollowModePauseReason.NONE,
      notice: FollowModeNotice.NONE
    };
    return wasActive && sendStop ? [{ type: "STOP" }] : [];
  }

  function onTick(nowMs) {
    const commands = [];
    if (uiState.phase === FollowModePhase.LOST_GRACE) {
      if (lostSinceMs === null) lostSinceMs = nowMs;
      const elapsed = nowMs - lostSinceMs;
      if (elapsed >= cfg.lostStopDelayMs && !lostStopSent) {
        lostStopSent = true;
        servo.reset();
        commands.push({ type: "STOP" });
      }
      if (elapsed >= cfg.lostUntrackTimeoutMs) {
        const stopAlreadySent = lostStopSent;
        transitionToLostSelecting(lostSinceMs, nowMs);
        if (!stopAlreadySent) {
          commands.push({ type: "STOP" });
        }
      }
    } else if (uiState.phase === FollowModePhase.SELECTING) {
      if (autoReturnDeadlineMs !== null && nowMs >= autoReturnDeadlineMs) {
        autoReturnDeadlineMs = null;
        if (derivePauseReason(lastGimbalStatus) === FollowModePauseReason.NONE) {
          if (lastGimbalStatus.hasHome) {
            commands.push({ type: "GO_HOME" });
            uiState = { ...uiState, notice: FollowModeNotice.RETURNING_HOME };
          } else {
            commands.push({ type: "RECENTER" });
            uiState = { ...uiState, notice: FollowModeNotice.RETURNING_CENTER };
          }
          noticeExpiresAtMs = nowMs + cfg.noticeDurationMs;
        }
      }
    }
    checkNoticeExpiry(nowMs);
    return commands;
  }

  function untrackManual(nowMs = null) {
    if (
      uiState.phase !== FollowModePhase.TRACKING &&
      uiState.phase !== FollowModePhase.LOST_GRACE &&
      uiState.phase !== FollowModePhase.PAUSED
    ) {
      return [];
    }
    servo.reset();
    clearLostAndReturnTimers();
    noticeExpiresAtMs = null;
    const visible = lastTracks
      .filter(
        (t) =>
          matchesClassFilter(uiState.classFilter, t.label) &&
          (nowMs === null || nowMs - t.lastSeenMs <= TRACKER_DEFAULTS.unselectedPersistenceMs)
      )
      .map((t) => ({ ...t, isLocked: false }));
    uiState = {
      ...uiState,
      phase: FollowModePhase.SELECTING,
      visibleObjects: visible,
      followModeId: null,
      activeLabel: null,
      pauseReason: derivePauseReason(lastGimbalStatus),
      notice: FollowModeNotice.NONE
    };
    return [{ type: "STOP" }];
  }

  return {
    getState() {
      return uiState;
    },
    startInitializing(gimbalStatus) {
      lastGimbalStatus = gimbalStatus || createDefaultGimbalStatus();
      if (!lastGimbalStatus.available) {
        return turnOff(false);
      }
      tracker.reset();
      servo.reset();
      lastTracks = [];
      clearLostAndReturnTimers();
      noticeExpiresAtMs = null;
      uiState = {
        phase: FollowModePhase.INITIALIZING,
        classFilter: uiState.classFilter,
        visibleObjects: [],
        followModeId: null,
        activeLabel: null,
        pauseReason: FollowModePauseReason.NONE,
        notice: FollowModeNotice.NONE
      };
      return [];
    },
    onDetectorReady() {
      if (uiState.phase !== FollowModePhase.INITIALIZING) return [];
      uiState = {
        ...uiState,
        phase: FollowModePhase.SELECTING,
        visibleObjects: [],
        followModeId: null,
        activeLabel: null,
        pauseReason: derivePauseReason(lastGimbalStatus),
        notice: FollowModeNotice.NONE
      };
      noticeExpiresAtMs = null;
      return [];
    },
    onDetectorFailed(nowMs) {
      if (uiState.phase === FollowModePhase.OFF) return [];
      tracker.reset();
      servo.reset();
      lastTracks = [];
      clearLostAndReturnTimers();
      uiState = {
        ...uiState,
        phase: FollowModePhase.OFF,
        visibleObjects: [],
        followModeId: null,
        activeLabel: null,
        pauseReason: FollowModePauseReason.NONE,
        notice: FollowModeNotice.INIT_FAILED
      };
      noticeExpiresAtMs = nowMs + cfg.noticeDurationMs;
      return [];
    },
    turnOff,
    setClassFilter(filter) {
      if (uiState.classFilter === filter) return;
      const visible =
        uiState.phase === FollowModePhase.SELECTING
          ? lastTracks.filter((t) => matchesClassFilter(filter, t.label))
          : uiState.visibleObjects;
      uiState = { ...uiState, classFilter: filter, visibleObjects: visible };
    },
    onGimbalStatus(status, nowMs) {
      lastGimbalStatus = status || createDefaultGimbalStatus();
      if (uiState.phase === FollowModePhase.OFF) return [];
      if (!lastGimbalStatus.available) {
        return turnOff(false);
      }

      const blocker = derivePauseReason(lastGimbalStatus);
      const commands = [];

      if (
        uiState.phase === FollowModePhase.TRACKING ||
        uiState.phase === FollowModePhase.LOST_GRACE
      ) {
        if (blocker !== FollowModePauseReason.NONE) {
          servo.reset();
          commands.push({ type: "STOP" });
          uiState = { ...uiState, phase: FollowModePhase.PAUSED, pauseReason: blocker };
        }
      } else if (uiState.phase === FollowModePhase.PAUSED) {
        if (blocker === FollowModePauseReason.NONE) {
          servo.reset();
          const nextPhase =
            uiState.followModeId === null
              ? FollowModePhase.SELECTING
              : lostSinceMs !== null
              ? FollowModePhase.LOST_GRACE
              : FollowModePhase.TRACKING;
          uiState = { ...uiState, phase: nextPhase, pauseReason: FollowModePauseReason.NONE };
        } else {
          uiState = { ...uiState, pauseReason: blocker };
        }
      } else if (uiState.phase === FollowModePhase.SELECTING) {
        uiState = { ...uiState, pauseReason: blocker };
      }

      checkNoticeExpiry(nowMs);
      return commands;
    },
    onDetections(detections, userRotationDeg, nowMs) {
      const phase = uiState.phase;
      if (phase === FollowModePhase.OFF || phase === FollowModePhase.INITIALIZING) {
        return [];
      }

      const lockedId = uiState.followModeId;
      lastTracks = tracker.update(detections, nowMs, uiState.classFilter, lockedId);
      const commands = [];

      if (phase === FollowModePhase.SELECTING) {
        const visible = lastTracks.filter((t) => matchesClassFilter(uiState.classFilter, t.label));
        uiState = { ...uiState, visibleObjects: visible, followModeId: null, activeLabel: null };
        commands.push(...onTick(nowMs));
      } else if (phase === FollowModePhase.TRACKING) {
        const locked = lockedId !== null ? lastTracks.find((t) => t.trackId === lockedId) : null;
        if (locked && locked.lastSeenMs === nowMs) {
          lostSinceMs = null;
          lostStopSent = false;
          uiState = {
            ...uiState,
            visibleObjects: [{ ...locked, isLocked: true }],
            activeLabel: locked.label
          };
          const cmd = servo.computeCommand(locked.box, locked.label, userRotationDeg, nowMs);
          if (cmd) commands.push(cmd);
        } else if (locked) {
          if (lostSinceMs === null) lostSinceMs = nowMs;
          lostStopSent = false;
          uiState = {
            ...uiState,
            phase: FollowModePhase.LOST_GRACE,
            visibleObjects: [{ ...locked, isLocked: true }]
          };
          commands.push(...onTick(nowMs));
        } else {
          transitionToLostSelecting(nowMs, nowMs);
          commands.push({ type: "STOP" });
        }
      } else if (phase === FollowModePhase.LOST_GRACE) {
        const locked = lockedId !== null ? lastTracks.find((t) => t.trackId === lockedId) : null;
        if (locked && locked.lastSeenMs === nowMs) {
          lostSinceMs = null;
          lostStopSent = false;
          autoReturnDeadlineMs = null;
          noticeExpiresAtMs = null;
          uiState = {
            ...uiState,
            phase: FollowModePhase.TRACKING,
            visibleObjects: [{ ...locked, isLocked: true }],
            activeLabel: locked.label,
            notice: FollowModeNotice.NONE
          };
          const cmd = servo.computeCommand(locked.box, locked.label, userRotationDeg, nowMs);
          if (cmd) commands.push(cmd);
        } else {
          if (locked) {
            uiState = { ...uiState, visibleObjects: [{ ...locked, isLocked: true }] };
          }
          commands.push(...onTick(nowMs));
        }
      } else if (phase === FollowModePhase.PAUSED) {
        const locked = lockedId !== null ? lastTracks.find((t) => t.trackId === lockedId) : null;
        if (locked) {
          if (locked.lastSeenMs === nowMs) {
            lostSinceMs = null;
          } else if (lostSinceMs === null) {
            lostSinceMs = nowMs;
          }
          uiState = { ...uiState, visibleObjects: [{ ...locked, isLocked: true }] };
        } else if (lockedId !== null) {
          servo.reset();
          clearLostAndReturnTimers();
          uiState = {
            ...uiState,
            phase: FollowModePhase.SELECTING,
            visibleObjects: lastTracks.filter((t) => matchesClassFilter(uiState.classFilter, t.label)),
            followModeId: null,
            activeLabel: null
          };
        } else {
          uiState = {
            ...uiState,
            visibleObjects: lastTracks.filter((t) => matchesClassFilter(uiState.classFilter, t.label))
          };
        }
      }

      checkNoticeExpiry(nowMs);
      return commands;
    },
    onTick,
    onOverlayTap(nx, ny, slopX, slopY, nowMs = null) {
      if (uiState.phase === FollowModePhase.SELECTING) {
        const hit = tracker.hitTest(uiState.visibleObjects, nx, ny, slopX, slopY);
        if (!hit) return { consumed: false, commands: [] };
        clearLostAndReturnTimers();
        noticeExpiresAtMs = null;
        servo.reset();
        const blocker = derivePauseReason(lastGimbalStatus);
        uiState = {
          ...uiState,
          phase: blocker === FollowModePauseReason.NONE ? FollowModePhase.TRACKING : FollowModePhase.PAUSED,
          visibleObjects: [{ ...hit, isLocked: true }],
          followModeId: hit.trackId,
          activeLabel: hit.label,
          pauseReason: blocker,
          notice: FollowModeNotice.NONE
        };
        return { consumed: true, commands: [] };
      }
      if (
        uiState.phase === FollowModePhase.TRACKING ||
        uiState.phase === FollowModePhase.LOST_GRACE ||
        uiState.phase === FollowModePhase.PAUSED
      ) {
        const hit = tracker.hitTest(uiState.visibleObjects, nx, ny, slopX, slopY);
        if (!hit || hit.trackId !== uiState.followModeId) {
          return { consumed: false, commands: [] };
        }
        return { consumed: true, commands: untrackManual(nowMs) };
      }
      return { consumed: false, commands: [] };
    },
    untrackManual
  };
}
