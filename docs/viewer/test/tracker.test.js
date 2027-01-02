import test from "node:test";
import assert from "node:assert/strict";
import {
  ActiveTrackClassFilter,
  ActiveTrackNotice,
  ActiveTrackPauseReason,
  ActiveTrackPhase,
  computeUprightFrameSize,
  createActiveTrackServo,
  createActiveTrackStateMachine,
  createActiveTrackTracker,
  displayToCameraError,
  framingPoint
} from "../src/tracker.js";

function boxCenteredAt(cx, cy, halfW = 0.05, halfH = 0.05) {
  return {
    left: Math.max(0, cx - halfW),
    top: Math.max(0, cy - halfH),
    right: Math.min(1, cx + halfW),
    bottom: Math.min(1, cy + halfH)
  };
}

function realOm7Dps(cmd, maxRateDps = 40) {
  const mag = Math.abs(cmd);
  if (mag <= 0.08) return 0;
  const norm = Math.max(0, Math.min(1, (mag - 0.08) / 0.92));
  return Math.sign(cmd) * norm * norm * maxRateDps;
}

function connectedStatus(overrides = {}) {
  return {
    available: true,
    state: "CONNECTED",
    hasHome: false,
    asleep: false,
    handleActive: false,
    busy: false,
    ...overrides
  };
}

test("computeUprightFrameSize scales proportionally and swaps axes on 90/270", () => {
  assert.deepEqual(computeUprightFrameSize(1280, 720, 0, 320), { width: 320, height: 180, rotationDeg: 0 });
  assert.deepEqual(computeUprightFrameSize(1280, 720, 90, 320), { width: 180, height: 320, rotationDeg: 90 });
  assert.deepEqual(computeUprightFrameSize(1280, 720, 180, 320), { width: 320, height: 180, rotationDeg: 180 });
  assert.deepEqual(computeUprightFrameSize(1280, 720, 270, 320), { width: 180, height: 320, rotationDeg: 270 });
});

test("tracker preserves trackId, enforces class filter, lingers 400ms, and picks smallest overlap", () => {
  const tracker = createActiveTrackTracker();
  const first = tracker.update(
    [
      { label: "chair", score: 0.92, box: { left: 0.05, top: 0.3, right: 0.2, bottom: 0.7 } },
      { label: "person", score: 0.9, box: { left: 0.2, top: 0.1, right: 0.8, bottom: 0.9 } },
      { label: "dog", score: 0.85, box: { left: 0.4, top: 0.5, right: 0.6, bottom: 0.7 } }
    ],
    1000,
    ActiveTrackClassFilter.SUBJECTS_ONLY,
    null
  );
  assert.equal(first.length, 2);
  const hit = tracker.hitTest(first, 0.5, 0.6, 0.02, 0.02);
  assert.equal(hit?.label, "dog");

  const dogId = hit.trackId;
  const second = tracker.update(
    [{ label: "dog", score: 0.35, box: { left: 0.41, top: 0.5, right: 0.61, bottom: 0.7 } }],
    1125,
    ActiveTrackClassFilter.SUBJECTS_ONLY,
    dogId
  );
  const lockedDog = second.find((t) => t.trackId === dogId);
  assert.ok(lockedDog, "Locked dog should survive at score 0.35");

  // Unselected person (lastSeen=1000) lingers at 1350ms; dog (lastSeen=1125) lingers until 1525ms
  const linger = tracker.update([], 1350, ActiveTrackClassFilter.SUBJECTS_ONLY, null);
  assert.equal(linger.length, 2);
  const personExpired = tracker.update([], 1450, ActiveTrackClassFilter.SUBJECTS_ONLY, null);
  assert.equal(personExpired.length, 1);
  assert.equal(personExpired[0].trackId, dogId);
  const expired = tracker.update([], 1550, ActiveTrackClassFilter.SUBJECTS_ONLY, null);
  assert.equal(expired.length, 0);
});

test("framingPoint targets 26% nose tip for person with smooth top-clip blend", () => {
  const box = { left: 0.2, top: 0.1, right: 0.6, bottom: 0.9 };
  const p = framingPoint(box, "person");
  assert.ok(Math.abs(p.tx - 0.4) < 1e-4);
  assert.ok(Math.abs(p.ty - 0.308) < 1e-4);

  const d = framingPoint(box, "dog");
  assert.ok(Math.abs(d.ty - 0.5) < 1e-4);

  let prevTy = null;
  for (let i = 14; i >= 0; i--) {
    const top = i * 0.01;
    const bottom = Math.min(1, top + 0.9);
    const { ty } = framingPoint({ left: 0.3, top, right: 0.7, bottom }, "person");
    if (prevTy !== null) {
      assert.ok(ty <= prevTy + 1e-4);
      assert.ok(Math.abs(prevTy - ty) <= 0.03);
    }
    prevTy = ty;
  }
});

test("displayToCameraError inverse rotates all 4 viewer orientations", () => {
  assert.deepEqual(displayToCameraError(0.3, 0.1, 0), { camEx: 0.3, camEy: 0.1 });
  assert.deepEqual(displayToCameraError(0.3, 0.1, 90), { camEx: -0.1, camEy: 0.3 });
  assert.deepEqual(displayToCameraError(0.3, 0.1, 180), { camEx: -0.3, camEy: -0.1 });
  assert.deepEqual(displayToCameraError(0.3, 0.1, 270), { camEx: 0.1, camEy: -0.3 });
});

test("servo matches tuned OM7 physical speed bands, non-reversing braking, and cooldown", () => {
  const cases = [
    [0.12, 4.5, 9.0],
    [0.25, 10.0, 16.0],
    [0.45, 18.0, 25.0]
  ];
  for (const [err, minDps, maxDps] of cases) {
    const servo = createActiveTrackServo({ errorSmoothingAlpha: 1.0 });
    const cmd = servo.computeCommand(boxCenteredAt(0.5 + err, 0.5), "dog", 0, 1000);
    assert.equal(cmd?.type, "MOVE");
    assert.equal(cmd.speed, "MEDIUM");
    const dps = Math.abs(realOm7Dps(cmd.yaw));
    assert.ok(dps >= minDps && dps <= maxDps, `err=${err} -> dps=${dps}`);
  }

  // Non-reversing braking
  const brakeServo = createActiveTrackServo({ errorSmoothingAlpha: 1.0 });
  const c1 = brakeServo.computeCommand(boxCenteredAt(0.5, 0.1), "dog", 0, 1000);
  assert.ok(c1?.type === "MOVE" && c1.pitch > 0);
  const c2 = brakeServo.computeCommand(boxCenteredAt(0.5, 0.38), "dog", 0, 1125);
  if (c2?.type === "MOVE") assert.ok(c2.pitch >= 0);

  // Cooldown 220ms
  const cdServo = createActiveTrackServo({ errorSmoothingAlpha: 1.0 });
  assert.equal(cdServo.computeCommand(boxCenteredAt(0.5, 0.25), "dog", 0, 1000)?.type, "MOVE");
  assert.deepEqual(cdServo.computeCommand(boxCenteredAt(0.5, 0.48), "dog", 0, 1125), { type: "STOP" });
  assert.equal(cdServo.computeCommand(boxCenteredAt(0.5, 0.34), "dog", 0, 1250), null);
  assert.equal(cdServo.computeCommand(boxCenteredAt(0.5, 0.34), "dog", 0, 1375)?.type, "MOVE");
});

test("closed-loop delayed OM7 simulation converges on crouch/stand-up and all 4 rotations", () => {
  // Crouch -> stand-up clipped head convergence
  const servo = createActiveTrackServo();
  const fovDeg = 40;
  const stepMs = 125;
  const queue = [0, 0, 0];
  let gimbalDeg = 0;
  let rateDps = 0;
  let headDeg = -12;
  const hNorm = 0.75;

  const runPhase = (offset, steps) => {
    let reversals = 0;
    let lastSign = 0;
    for (let i = 0; i < steps; i++) {
      const nowMs = (offset + i) * stepMs;
      const headY = 0.5 - (headDeg - gimbalDeg) / fovDeg;
      const rawTop = headY - hNorm * 0.26;
      const box = {
        left: 0.3,
        top: Math.max(0, Math.min(0.98, rawTop)),
        right: 0.7,
        bottom: Math.max(0.02, Math.min(1, rawTop + hNorm))
      };
      const cmd = servo.computeCommand(box, "person", 0, nowMs);
      const pitch = cmd?.type === "MOVE" ? cmd.pitch : 0;
      if (pitch !== 0) {
        const s = Math.sign(pitch);
        if (lastSign !== 0 && s !== lastSign) reversals++;
        lastSign = s;
      }
      queue.push(pitch);
      rateDps += (realOm7Dps(queue.shift()) - rateDps) * 0.55;
      gimbalDeg += rateDps * (stepMs / 1000);
    }
    assert.ok(Math.abs(headDeg - gimbalDeg) / fovDeg < 0.1);
    assert.ok(reversals <= 1);
  };
  runPhase(0, 50);
  headDeg = 4;
  runPhase(60, 60);

  // 2D convergence under 0/90/180/270 rotations
  for (const rotDeg of [0, 90, 180, 270]) {
    const s2 = createActiveTrackServo();
    const yq = [0, 0, 0];
    const pq = [0, 0, 0];
    let gPan = 0;
    let gTilt = 0;
    let yRate = 0;
    let pRate = 0;
    for (let i = 0; i < 70; i++) {
      const camEx = (14 - gPan) / 60;
      const camEy = (-10 - gTilt) / 40;
      const dispEx = rotDeg === 90 ? camEy : rotDeg === 180 ? -camEx : rotDeg === 270 ? -camEy : camEx;
      const dispEy = rotDeg === 90 ? -camEx : rotDeg === 180 ? -camEy : rotDeg === 270 ? camEx : camEy;
      const cmd = s2.computeCommand(
        boxCenteredAt(Math.max(0.02, Math.min(0.98, 0.5 + dispEx)), Math.max(0.02, Math.min(0.98, 0.5 - dispEy))),
        "dog",
        rotDeg,
        i * stepMs
      );
      yq.push(cmd?.type === "MOVE" ? cmd.yaw : 0);
      pq.push(cmd?.type === "MOVE" ? cmd.pitch : 0);
      yRate += (realOm7Dps(yq.shift()) - yRate) * 0.55;
      pRate += (realOm7Dps(pq.shift()) - pRate) * 0.55;
      gPan += yRate * (stepMs / 1000);
      gTilt += pRate * (stepMs / 1000);
    }
    assert.ok(Math.abs(14 - gPan) / 60 < 0.1, `rot=${rotDeg} pan did not converge`);
    assert.ok(Math.abs(-10 - gTilt) / 40 < 0.1, `rot=${rotDeg} tilt did not converge`);
  }
});

test("state machine handles lost-target 15s GoHome/Recenter, manual untrack, and blockers", () => {
  const person = { label: "person", score: 0.9, box: boxCenteredAt(0.75, 0.5, 0.1, 0.2) };

  // With hasHome=true -> GO_HOME at 15s
  const smHome = createActiveTrackStateMachine();
  smHome.startInitializing(connectedStatus({ hasHome: true }));
  smHome.onDetectorReady();
  smHome.onDetections([person], 0, 200);
  assert.equal(smHome.onOverlayTap(0.75, 0.5, 0.02, 0.02).consumed, true);
  assert.equal(smHome.getState().phase, ActiveTrackPhase.TRACKING);

  smHome.onDetections([], 0, 1000);
  assert.equal(smHome.getState().phase, ActiveTrackPhase.LOST_GRACE);
  assert.deepEqual(smHome.onTick(1300), [{ type: "STOP" }]);
  assert.deepEqual(smHome.onTick(4000), []);
  assert.equal(smHome.getState().phase, ActiveTrackPhase.SELECTING);
  assert.equal(smHome.getState().notice, ActiveTrackNotice.TARGET_LOST);
  assert.deepEqual(smHome.onTick(16000), [{ type: "GO_HOME" }]);
  assert.equal(smHome.getState().notice, ActiveTrackNotice.RETURNING_HOME);
  assert.deepEqual(smHome.onTick(20000), []);

  // With hasHome=false -> RECENTER at 15s
  const smCenter = createActiveTrackStateMachine();
  smCenter.startInitializing(connectedStatus({ hasHome: false }));
  smCenter.onDetectorReady();
  smCenter.onDetections([person], 0, 200);
  smCenter.onOverlayTap(0.75, 0.5, 0.02, 0.02);
  smCenter.onDetections([], 0, 1000);
  smCenter.onTick(1300);
  smCenter.onTick(4000);
  assert.deepEqual(smCenter.onTick(16000), [{ type: "RECENTER" }]);
  assert.equal(smCenter.getState().notice, ActiveTrackNotice.RETURNING_CENTER);

  // Stale ghost target is not tappable after lost-target auto-untrack
  const staleTap = smCenter.onOverlayTap(0.75, 0.5, 0.02, 0.02);
  assert.equal(staleTap.consumed, false);
  assert.deepEqual(staleTap.commands, []);
  smCenter.onDetections([person], 0, 17000);
  smCenter.onOverlayTap(0.75, 0.5, 0.02, 0.02);
  assert.deepEqual(smCenter.onGimbalStatus(connectedStatus({ handleActive: true }), 17100), [{ type: "STOP" }]);
  assert.equal(smCenter.getState().phase, ActiveTrackPhase.PAUSED);
  assert.equal(smCenter.getState().pauseReason, ActiveTrackPauseReason.HANDLE_ACTIVE);
  smCenter.onGimbalStatus(connectedStatus({ handleActive: false }), 17200);
  assert.equal(smCenter.getState().phase, ActiveTrackPhase.TRACKING);
  assert.deepEqual(smCenter.untrackManual(), [{ type: "STOP" }]);
  assert.deepEqual(smCenter.onTick(40000), []);
  smCenter.onGimbalStatus(connectedStatus({ available: false }), 41000);
  assert.equal(smCenter.getState().phase, ActiveTrackPhase.OFF);
});

test("computeUprightFrameSize leaves small frames unscaled and normalizes arbitrary rotations", () => {
  assert.deepEqual(computeUprightFrameSize(240, 160, 0, 320), { width: 240, height: 160, rotationDeg: 0 });
  assert.deepEqual(computeUprightFrameSize(240, 160, -90, 320), { width: 160, height: 240, rotationDeg: 270 });
  assert.deepEqual(computeUprightFrameSize(240, 160, 450, 320), { width: 160, height: 240, rotationDeg: 90 });
  assert.deepEqual(computeUprightFrameSize(0, -10, 0, 320), { width: 1, height: 1, rotationDeg: 0 });
});

test("tracker applies EMA box smoothing, isolates different labels, and rejects malformed detections", () => {
  const tracker = createActiveTrackTracker();
  const initial = tracker.update(
    [
      { label: "person", score: 0.9, box: { left: 0.2, top: 0.2, right: 0.4, bottom: 0.6 } },
      { label: "person", score: Number.NaN, box: { left: 0.1, top: 0.1, right: 0.2, bottom: 0.2 } },
      { label: "person", score: 0.9, box: { left: 0.5, top: 0.5, right: 0.5, bottom: 0.7 } },
      { label: "", score: 0.9, box: { left: 0.1, top: 0.1, right: 0.2, bottom: 0.2 } },
      { label: "dog", score: 0.9, box: { left: Number.POSITIVE_INFINITY, top: 0.1, right: 0.3, bottom: 0.3 } }
    ],
    1000,
    ActiveTrackClassFilter.SUBJECTS_ONLY,
    null
  );
  assert.equal(initial.length, 1);
  const personId = initial[0].trackId;

  // Same box with a different label gets a distinct trackId
  const moved = tracker.update(
    [
      { label: "person", score: 0.9, box: { left: 0.24, top: 0.2, right: 0.44, bottom: 0.6 } },
      { label: "cat", score: 0.9, box: { left: 0.2, top: 0.2, right: 0.4, bottom: 0.6 } }
    ],
    1125,
    ActiveTrackClassFilter.SUBJECTS_ONLY,
    null
  );
  assert.equal(moved.length, 2);
  const p = moved.find((t) => t.label === "person");
  const c = moved.find((t) => t.label === "cat");
  assert.equal(p.trackId, personId);
  assert.notEqual(c.trackId, personId);
  assert.ok(Math.abs(p.box.left - 0.22) < 1e-4, `expected EMA left 0.22, got ${p.box.left}`);
  assert.ok(Math.abs(p.box.right - 0.42) < 1e-4, `expected EMA right 0.42, got ${p.box.right}`);
  assert.ok(p.velocityX > 0);
});

test("tracker honors tap slop, ALL_OBJECTS filter, locked 3s grace, and reset()", () => {
  const tracker = createActiveTrackTracker();
  const tracks = tracker.update(
    [{ label: "chair", score: 0.88, box: { left: 0.3, top: 0.3, right: 0.5, bottom: 0.5 } }],
    1000,
    ActiveTrackClassFilter.ALL_OBJECTS,
    null
  );
  assert.equal(tracks.length, 1);
  const chairId = tracks[0].trackId;

  // Just inside slop succeeds; just outside misses
  assert.equal(tracker.hitTest(tracks, 0.53, 0.4, 0.04, 0.04)?.trackId, chairId);
  assert.equal(tracker.hitTest(tracks, 0.55, 0.4, 0.04, 0.04), null);
  assert.equal(tracker.hitTest(tracks, Number.NaN, 0.4, 0.04, 0.04), null);

  // Locked track survives 3000ms grace and expires at 3001ms
  assert.equal(tracker.update([], 3900, ActiveTrackClassFilter.ALL_OBJECTS, chairId).length, 1);
  assert.equal(tracker.update([], 4000, ActiveTrackClassFilter.ALL_OBJECTS, chairId).length, 1);
  assert.equal(tracker.update([], 4001, ActiveTrackClassFilter.ALL_OBJECTS, chairId).length, 0);

  // Reset restarts trackId numbering
  tracker.reset();
  const afterReset = tracker.update(
    [{ label: "person", score: 0.9, box: boxCenteredAt(0.5, 0.5, 0.1, 0.1) }],
    5000,
    ActiveTrackClassFilter.SUBJECTS_ONLY,
    null
  );
  assert.equal(afterReset[0].trackId, 1);
});

test("servo hysteresis deadband engages >0.10, settles <0.055, emits Stop once, and ignores jitter", () => {
  const servo = createActiveTrackServo({ errorSmoothingAlpha: 1.0, kd: 0 });
  // Inside engage deadband -> no move
  assert.equal(servo.computeCommand(boxCenteredAt(0.58, 0.5), "dog", 0, 1000), null);
  // Above 0.10 -> engage
  assert.equal(servo.computeCommand(boxCenteredAt(0.64, 0.5), "dog", 0, 1125)?.type, "MOVE");
  // Between 0.055 and 0.10 -> stay engaged
  assert.equal(servo.computeCommand(boxCenteredAt(0.58, 0.5), "dog", 0, 1250)?.type, "MOVE");
  // Below 0.055 -> single STOP, then null
  assert.deepEqual(servo.computeCommand(boxCenteredAt(0.54, 0.5), "dog", 0, 1375), { type: "STOP" });
  assert.equal(servo.computeCommand(boxCenteredAt(0.54, 0.5), "dog", 0, 1500), null);

  // Settled servo ignores ±0.045 jitter
  const jitterServo = createActiveTrackServo();
  for (let i = 0; i < 20; i++) {
    const jitter = i % 2 === 0 ? 0.045 : -0.045;
    assert.equal(jitterServo.computeCommand(boxCenteredAt(0.5 + jitter, 0.5 - jitter), "dog", 0, i * 125), null);
  }
});

test("servo compensateQuadraticCurve inverts om7lib deadzone curve and clamps output", () => {
  const servo = createActiveTrackServo();
  assert.equal(servo.compensateQuadraticCurve(0), 0);
  assert.equal(servo.compensateQuadraticCurve(Number.NaN), 0);
  assert.equal(servo.compensateQuadraticCurve(1.0), 0.78);
  assert.equal(servo.compensateQuadraticCurve(-1.0), -0.78);

  const expected = 0.08 + 0.92 * Math.sqrt(0.25);
  assert.ok(Math.abs(servo.compensateQuadraticCurve(0.25) - expected) < 1e-6);
  assert.ok(Math.abs(servo.compensateQuadraticCurve(-0.25) + expected) < 1e-6);
});

test("top-clipped person drives upward MEDIUM pitch capped at 0.78", () => {
  const servo = createActiveTrackServo({ errorSmoothingAlpha: 1.0 });
  const cmd = servo.computeCommand({ left: 0.25, top: 0.0, right: 0.75, bottom: 0.95 }, "person", 0, 1000);
  assert.equal(cmd?.type, "MOVE");
  assert.equal(cmd.speed, "MEDIUM");
  assert.ok(cmd.pitch > 0 && cmd.pitch <= 0.78, `expected upward pitch in (0, 0.78], got ${cmd.pitch}`);
});

test("closed-loop delayed OM7 simulation converges under 500ms WAN latency", () => {
  const servo = createActiveTrackServo();
  const stepMs = 125;
  const delayQueue = [0, 0, 0, 0]; // 4 * 125ms = 500ms round-trip latency
  let gimbalDeg = 0;
  let rateDps = 0;
  const targetDeg = 14;
  let reversals = 0;
  let lastSign = 0;

  for (let i = 0; i < 80; i++) {
    const camEx = (targetDeg - gimbalDeg) / 60;
    const cmd = servo.computeCommand(
      boxCenteredAt(Math.max(0.02, Math.min(0.98, 0.5 + camEx)), 0.5),
      "dog",
      0,
      i * stepMs
    );
    const yaw = cmd?.type === "MOVE" ? cmd.yaw : 0;
    if (yaw !== 0) {
      const s = Math.sign(yaw);
      if (lastSign !== 0 && s !== lastSign) reversals++;
      lastSign = s;
    }
    delayQueue.push(yaw);
    rateDps += (realOm7Dps(delayQueue.shift()) - rateDps) * 0.55;
    gimbalDeg += rateDps * (stepMs / 1000);
  }
  assert.ok(Math.abs(targetDeg - gimbalDeg) / 60 < 0.1, `final error too large: gimbalDeg=${gimbalDeg}`);
  assert.ok(reversals <= 2, `too many reversals under 500ms latency: ${reversals}`);
});

test("state machine handles detector init failure, unavailable start, and turnOff idempotence", () => {
  const sm = createActiveTrackStateMachine();
  assert.deepEqual(sm.turnOff(true), []);
  assert.deepEqual(sm.startInitializing(connectedStatus({ available: false })), []);
  assert.equal(sm.getState().phase, ActiveTrackPhase.OFF);

  sm.startInitializing(connectedStatus());
  assert.equal(sm.getState().phase, ActiveTrackPhase.INITIALIZING);
  assert.deepEqual(sm.onDetectorFailed(500), []);
  assert.equal(sm.getState().phase, ActiveTrackPhase.OFF);
  assert.equal(sm.getState().notice, ActiveTrackNotice.INIT_FAILED);

  // Notice auto-clears after 3000ms
  sm.onTick(3499);
  assert.equal(sm.getState().notice, ActiveTrackNotice.INIT_FAILED);
  sm.onTick(3500);
  assert.equal(sm.getState().notice, ActiveTrackNotice.NONE);
});

test("state machine cancels auto-return on re-acquire in LOST_GRACE or new selection before 15s", () => {
  const person = { label: "person", score: 0.9, box: boxCenteredAt(0.7, 0.5, 0.1, 0.2) };
  const sm = createActiveTrackStateMachine();
  sm.startInitializing(connectedStatus({ hasHome: true }));
  sm.onDetectorReady();
  sm.onDetections([person], 0, 200);
  sm.onOverlayTap(0.7, 0.5, 0.02, 0.02);
  assert.equal(sm.getState().phase, ActiveTrackPhase.TRACKING);

  // Brief loss -> re-acquire before 3s
  sm.onDetections([], 0, 1000);
  assert.equal(sm.getState().phase, ActiveTrackPhase.LOST_GRACE);
  sm.onDetections([person], 0, 2200);
  assert.equal(sm.getState().phase, ActiveTrackPhase.TRACKING);
  assert.equal(sm.getState().notice, ActiveTrackNotice.NONE);
  assert.deepEqual(sm.onTick(18000), []);

  // Full loss (>3s) -> select new target at 8s cancels 15s auto-return
  sm.onDetections([], 0, 20000);
  sm.onTick(23000);
  assert.equal(sm.getState().phase, ActiveTrackPhase.SELECTING);
  sm.onDetections([{ label: "dog", score: 0.9, box: boxCenteredAt(0.3, 0.5, 0.1, 0.1) }], 0, 28000);
  assert.equal(sm.onOverlayTap(0.3, 0.5, 0.02, 0.02).consumed, true);
  assert.equal(sm.getState().phase, ActiveTrackPhase.TRACKING);
  assert.deepEqual(sm.onTick(40000), []);
});

test("state machine suppresses auto-return under blockers and drops expired paused target without auto-return", () => {
  const person = { label: "person", score: 0.9, box: boxCenteredAt(0.75, 0.5, 0.1, 0.2) };

  // Blocker active at 15s deadline suppresses GoHome
  const smBlocked = createActiveTrackStateMachine();
  smBlocked.startInitializing(connectedStatus({ hasHome: true }));
  smBlocked.onDetectorReady();
  smBlocked.onDetections([person], 0, 200);
  smBlocked.onOverlayTap(0.75, 0.5, 0.02, 0.02);
  smBlocked.onDetections([], 0, 1000);
  smBlocked.onTick(1300);
  smBlocked.onTick(4000);
  smBlocked.onGimbalStatus(connectedStatus({ hasHome: true, busy: true }), 15000);
  assert.equal(smBlocked.getState().phase, ActiveTrackPhase.SELECTING);
  assert.equal(smBlocked.getState().pauseReason, ActiveTrackPauseReason.BUSY);
  assert.deepEqual(smBlocked.onTick(16000), []);

  // Expired target while PAUSED drops to SELECTING without arming auto-return
  const smPaused = createActiveTrackStateMachine();
  smPaused.startInitializing(connectedStatus({ hasHome: true }));
  smPaused.onDetectorReady();
  smPaused.onDetections([person], 0, 200);
  smPaused.onOverlayTap(0.75, 0.5, 0.02, 0.02);
  smPaused.onGimbalStatus(connectedStatus({ hasHome: true, asleep: true }), 300);
  assert.equal(smPaused.getState().phase, ActiveTrackPhase.PAUSED);
  smPaused.onDetections([], 0, 500);
  smPaused.onDetections([], 0, 4000);
  assert.equal(smPaused.getState().phase, ActiveTrackPhase.SELECTING);
  smPaused.onGimbalStatus(connectedStatus({ hasHome: true, asleep: false }), 5000);
  assert.deepEqual(smPaused.onTick(25000), []);
});

test("state machine live classFilter toggle updates visibleObjects and preserves locked non-subject", () => {
  const chair = { label: "chair", score: 0.9, box: boxCenteredAt(0.25, 0.5, 0.1, 0.15) };
  const person = { label: "person", score: 0.9, box: boxCenteredAt(0.75, 0.5, 0.1, 0.2) };
  const sm = createActiveTrackStateMachine();
  sm.startInitializing(connectedStatus());
  sm.onDetectorReady();
  sm.onDetections([chair, person], 0, 200);
  assert.equal(sm.getState().visibleObjects.length, 1);
  assert.equal(sm.getState().visibleObjects[0].label, "person");

  // Flip to ALL_OBJECTS -> next detection cycle reveals chair immediately
  sm.setClassFilter(ActiveTrackClassFilter.ALL_OBJECTS);
  sm.onDetections([chair, person], 0, 325);
  assert.equal(sm.getState().visibleObjects.length, 2);

  // Flipping back to SUBJECTS_ONLY immediately hides unselected chair without waiting for next frame
  sm.setClassFilter(ActiveTrackClassFilter.SUBJECTS_ONLY);
  assert.equal(sm.getState().visibleObjects.length, 1);
  assert.equal(sm.getState().visibleObjects[0].label, "person");

  // Lock chair under ALL_OBJECTS, then flip back to SUBJECTS_ONLY -> locked chair stays tracked
  sm.setClassFilter(ActiveTrackClassFilter.ALL_OBJECTS);
  assert.equal(sm.getState().visibleObjects.length, 2);
  assert.equal(sm.onOverlayTap(0.25, 0.5, 0.02, 0.02).consumed, true);
  assert.equal(sm.getState().activeLabel, "chair");
  sm.setClassFilter(ActiveTrackClassFilter.SUBJECTS_ONLY);
  const moveCmds = sm.onDetections([chair], 0, 450);
  assert.equal(sm.getState().phase, ActiveTrackPhase.TRACKING);
  assert.equal(sm.getState().activeLabel, "chair");
  assert.ok(moveCmds.some((c) => c.type === "MOVE"));
});
