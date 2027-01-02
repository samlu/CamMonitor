import test from "node:test";
import assert from "node:assert/strict";
import { generateIdentityKeyPair } from "../src/crypto.js";
import { createMemoryStore } from "../src/storage.js";
import {
  candidateDedupeKey,
  ControlCommand,
  createInitialProgress,
  createWebRtcViewerSession,
  extractCandidateIp,
  isLoopbackIp,
  isPrivateLocalIp,
  isValidRemoteSdp,
  MAX_DATACHANNEL_BYTES,
  MAX_ICE_CANDIDATES,
  MAX_SDP_CHARS,
  MAX_SDP_LINES,
  nextNightMode,
  parseControlCommand,
  queryLocalNetworkPermissionState,
  shouldFilterRemoteCandidate,
  shouldShowCountdown,
  shouldShowSlowHint,
  timeoutProgressFraction,
  ViewerConnectionStep
} from "../src/webrtc.js";

test("parseControlCommand round-trips all 10 variants and enforces 4 KB cap & numeric/enum bounds", () => {
  const cmds = [
    ControlCommand.torch(true),
    ControlCommand.torchReport(false),
    ControlCommand.pttStart(),
    ControlCommand.pttStop(),
    ControlCommand.rename("Nursery 寶寶房"),
    ControlCommand.battery(85, true),
    ControlCommand.queryBattery(),
    ControlCommand.setNightMode("NIGHT"),
    ControlCommand.nightModeReport("AUTO", true),
    ControlCommand.fpsReport(24)
  ];
  for (const c of cmds) {
    assert.deepEqual(parseControlCommand(JSON.stringify(c)), c);
  }
  assert.equal(parseControlCommand("bad json"), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "UNKNOWN" })), null);

  // Oversized > 4 KB rejected
  const hugeCmd = JSON.stringify({ cmd: "RENAME", name: "a".repeat(MAX_DATACHANNEL_BYTES + 10) });
  assert.equal(parseControlCommand(hugeCmd), null);

  // Bounds checks
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "RENAME", name: "" })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "RENAME", name: "   \t\n " })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "RENAME", name: "x".repeat(257) })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "BATTERY", pct: -1, charging: false })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "BATTERY", pct: 101, charging: false })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "FPS_REPORT", fps: -1 })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "FPS_REPORT", fps: 241 })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "SET_NIGHT_MODE", mode: "TURBO" })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "NIGHT_MODE_REPORT", mode: "INVALID", active: true })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "TORCH", enabled: "yes" })), null);

  // OM7 Gimbal commands
  const gimbalCmds = [
    ControlCommand.gimbalMove(0.425, -0.18, "FAST"),
    ControlCommand.gimbalMove(-1, 1),
    ControlCommand.gimbalStop(),
    ControlCommand.gimbalRecenter(),
    ControlCommand.gimbalSetHome(),
    ControlCommand.gimbalGoHome(),
    ControlCommand.gimbalCancel(),
    ControlCommand.gimbalStatus({
      available: true,
      state: "CONNECTED",
      pan: 12.4,
      pitch: -5.1,
      bat: 82,
      asleep: false,
      handleActive: false,
      autoOp: "GO_HOME",
      hasHome: true,
      homePan: 15,
      homePitch: -4.5,
      speed: "MEDIUM",
      busy: false
    })
  ];
  for (const c of gimbalCmds) {
    assert.deepEqual(parseControlCommand(JSON.stringify(c)), c);
  }
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "GIMBAL_MOVE", yaw: 1.5, pitch: 0 })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "GIMBAL_MOVE", yaw: 0.2, pitch: 0.2, speed: "TURBO" })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "GIMBAL_STATUS", available: true, state: "BOGUS" })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "GIMBAL_STATUS", available: true, state: "CONNECTED", pan: 200 })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "GIMBAL_STATUS", available: true, state: "CONNECTED", bat: 101 })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "GIMBAL_STATUS", available: true, state: "CONNECTED", autoOp: "SPIN" })), null);
  assert.equal(parseControlCommand(JSON.stringify({ cmd: "GIMBAL_STATUS", available: true, state: "CONNECTED", error: "UNKNOWN" })), null);
});

test("ViewerConnectionProgress thresholds match Android Models.kt", () => {
  const p0 = createInitialProgress(1200);
  assert.equal(shouldShowCountdown(p0), false);
  assert.equal(shouldShowSlowHint(p0), false);
  assert.equal(timeoutProgressFraction(p0), 1);

  const p2 = {
    ...p0,
    currentStep: ViewerConnectionStep.REACHING_CAMERA,
    remainingTimeoutSec: 13
  };
  assert.equal(shouldShowCountdown(p2), true);
  assert.equal(shouldShowSlowHint(p2), false);

  const p5 = { ...p2, remainingTimeoutSec: 10 };
  assert.equal(shouldShowSlowHint(p5), true);
  assert.equal(shouldShowSlowHint({ ...p5, isCameraWakingUp: true }), false);
});

test("candidateDedupeKey and nextNightMode cycle", () => {
  assert.equal(candidateDedupeKey({ sdpMid: "0", sdpMLineIndex: 0, sdp: "cand1" }), "0:0:cand1");
  assert.equal(nextNightMode("AUTO"), "NIGHT");
  assert.equal(nextNightMode("NIGHT"), "NORMAL");
  assert.equal(nextNightMode("NORMAL"), "AUTO");
});

test("Chrome LNA remote ICE candidate filter drops loopback, CGNAT, and private LAN when LNA not granted", async () => {
  const loopback4 = "candidate:1 1 udp 2122129151 127.0.0.1 50942 typ host generation 0";
  const loopback6 = "candidate:2 1 udp 2122202367 ::1 44380 typ host generation 0";
  const lanHost = "candidate:3 1 udp 2122260223 192.168.100.107 55390 typ host generation 0";
  const srflx = "candidate:4 1 udp 1686052607 111.240.66.72 65253 typ srflx raddr 192.168.100.107 rport 55390 generation 0";
  const cgnat = "candidate:5 1 udp 2122260223 100.64.12.34 50000 typ host";

  assert.equal(extractCandidateIp(srflx), "111.240.66.72");
  assert.equal(isLoopbackIp("127.0.0.1"), true);
  assert.equal(isLoopbackIp("0.0.0.0"), true);
  assert.equal(isLoopbackIp("::1"), true);
  assert.equal(isLoopbackIp("::"), true);
  assert.equal(isLoopbackIp("0:0:0:0:0:0:0:1"), true);
  assert.equal(isLoopbackIp("0000:0000:0000:0000:0000:0000:0000:0001"), true);
  assert.equal(isLoopbackIp("0:0:0:0:0:0:0:0"), true);
  assert.equal(isLoopbackIp("::0"), true);
  assert.equal(isLoopbackIp("::0:1"), true);
  assert.equal(isLoopbackIp("::ffff:127.0.0.1"), true);
  assert.equal(isLoopbackIp("0:0:0:0:0:ffff:127.0.1.1"), true);
  assert.equal(isLoopbackIp("::FFFF:7f00:1"), true);
  assert.equal(isLoopbackIp("::ffff:0.0.0.0"), true);
  assert.equal(isLoopbackIp("::ffff:0:0"), true);
  assert.equal(isLoopbackIp("::ffff:192.168.1.50"), false);
  assert.equal(isLoopbackIp("1::2::3"), false);
  assert.equal(isLoopbackIp("fe80::1"), false);
  assert.equal(isPrivateLocalIp("192.168.100.107"), true);
  assert.equal(isPrivateLocalIp("111.240.66.72"), false);

  assert.equal(shouldFilterRemoteCandidate(loopback4, { localNetworkGranted: false }), true);
  assert.equal(shouldFilterRemoteCandidate(loopback6, { localNetworkGranted: false }), true);
  assert.equal(shouldFilterRemoteCandidate(lanHost, { localNetworkGranted: false }), true);
  assert.equal(shouldFilterRemoteCandidate(cgnat, { localNetworkGranted: false }), true);
  assert.equal(shouldFilterRemoteCandidate(srflx, { localNetworkGranted: false }), false);

  assert.equal(shouldFilterRemoteCandidate(loopback4, { localNetworkGranted: true }), true);
  assert.equal(shouldFilterRemoteCandidate(lanHost, { localNetworkGranted: true }), false);
  assert.equal(shouldFilterRemoteCandidate(cgnat, { localNetworkGranted: true }), false);

  // Permission query helper
  assert.equal(await queryLocalNetworkPermissionState(null), "unsupported");
  assert.equal(
    await queryLocalNetworkPermissionState({
      async query({ name }) {
        if (name === "local-network") return { state: "prompt" };
        throw new TypeError("unsupported");
      }
    }),
    "prompt"
  );
});

test("isValidRemoteSdp validates SDP structure, media allowlist, and size/line caps", () => {
  const validSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n";
  assert.equal(isValidRemoteSdp(validSdp), true);
  assert.equal(isValidRemoteSdp(""), false);
  assert.equal(isValidRemoteSdp("not-sdp"), false);
  assert.equal(isValidRemoteSdp("v=0\r\ns=-\r\n"), false, "SDP without m= section must be rejected");
  assert.equal(isValidRemoteSdp("v=0\r\nm=text 9 UDP 0\r\n"), false, "Disallowed media section must be rejected");
  assert.equal(
    isValidRemoteSdp("v=0\r\nm=video 9 x\r\nm=audio 9 x\r\nm=application 9 x\r\nm=video 9 x\r\n"),
    false,
    "More than 3 media sections must be rejected"
  );
  assert.equal(isValidRemoteSdp("v=0\r\nm=video 9 x\u0000\r\n"), false, "Control chars must be rejected");
  assert.equal(isValidRemoteSdp("v=0\r\nm=video 9 x\r\n" + "a=x\r\n".repeat(MAX_SDP_LINES)), false);
  assert.equal(isValidRemoteSdp("v=0\r\nm=video 9 x\r\na=" + "x".repeat(MAX_SDP_CHARS)), false);
});

function createMockPeerConnection() {
  const calls = [];
  const addedCandidates = [];
  let remoteDescSet = false;
  const sender = {
    track: null,
    async replaceTrack(t) {
      this.track = t;
      calls.push(["replaceTrack", t]);
    }
  };
  const localDc = {
    label: "control",
    readyState: "connecting",
    sent: [],
    send(d) {
      this.sent.push(d);
    },
    close() {
      this.readyState = "closed";
    }
  };
  const pc = {
    connectionState: "new",
    calls,
    addedCandidates,
    localDc,
    sender,
    isRemoteDescSet: () => remoteDescSet,
    addTransceiver(kind, init) {
      calls.push(["addTransceiver", kind, init.direction]);
      return kind === "audio" ? { sender } : {};
    },
    createDataChannel(label, init) {
      calls.push(["createDataChannel", label, init.ordered]);
      return localDc;
    },
    async createOffer() {
      calls.push(["createOffer"]);
      return { type: "offer", sdp: "v=0\r\nm=video\r\nm=audio\r\nm=application" };
    },
    async setLocalDescription(desc) {
      calls.push(["setLocalDescription", desc.type]);
    },
    async setRemoteDescription(desc) {
      remoteDescSet = true;
      calls.push(["setRemoteDescription", desc.type]);
    },
    async addIceCandidate(cand) {
      addedCandidates.push(cand);
    },
    close() {
      calls.push(["close"]);
    }
  };
  return pc;
}

test("WebRtcViewerSession enforces v2 sid, ICE candidate cap (200), DataChannel 4 KB cap, broker save, and PTT safety", async () => {
  const pa = await generateIdentityKeyPair();
  const storage = createMemoryStore();
  await storage.getOrCreateIdentity("Test Browser");
  await storage.saveCamera({
    deviceId: "pa-1",
    name: "Living Room",
    publicKeyBase64: pa.publicKeySpkiBase64
  });
  const cam = await storage.getCamera("pa-1");

  const msgHandlers = new Set();
  const connHandlers = new Set();
  const sentSignals = [];
  const signaling = {
    onMessage: (cb) => {
      msgHandlers.add(cb);
      return () => msgHandlers.delete(cb);
    },
    onConnectionChange: (cb) => {
      connHandlers.add(cb);
      return () => connHandlers.delete(cb);
    },
    getActiveBrokerHost: () => "broker.emqx.io",
    async startListening() {
      return true;
    },
    async sendPairedMessage(targetCam, msg) {
      sentSignals.push({ id: targetCam.deviceId, msg });
      return true;
    }
  };

  let mockPc;
  const duckStates = [];
  const receivedCommands = [];
  let micAcquireCount = 0;

  let resolveGum;
  const fakeTrack = {
    enabled: true,
    readyState: "live",
    stopped: false,
    stop() {
      this.stopped = true;
      this.readyState = "ended";
    }
  };

  const session = createWebRtcViewerSession({
    camera: cam,
    storage,
    signaling,
    peerConnectionFactory: () => {
      mockPc = createMockPeerConnection();
      return mockPc;
    },
    getUserMediaFn: () => {
      micAcquireCount += 1;
      if (micAcquireCount === 1) {
        return new Promise((r) => {
          resolveGum = () => r({ getAudioTracks: () => [{ ...fakeTrack }] });
        });
      }
      return Promise.resolve({ getAudioTracks: () => [fakeTrack] });
    },
    onDuckAudio: (d) => duckStates.push(d),
    onCommand: (cmd) => receivedCommands.push(cmd)
  });

  session.start();
  await new Promise((r) => setTimeout(r, 20));

  assert.deepEqual(mockPc.calls.slice(0, 4), [
    ["addTransceiver", "video", "recvonly"],
    ["addTransceiver", "audio", "sendrecv"],
    ["createDataChannel", "control", true],
    ["createOffer"]
  ]);
  assert.equal(sentSignals[0].msg.type, "OFFER");
  const sid = sentSignals[0].msg.sid;
  assert.match(sid, /^[0-9a-f]{16}$/);

  // Stale-sid ANSWER / ICE must be ignored!
  for (const cb of msgHandlers) {
    await cb({ senderId: "pa-1", message: { type: "ANSWER", sdp: "v=0\r\nstale", sid: "deadbeef00000000" } });
    await cb({ senderId: "pa-1", message: { type: "ICE_CANDIDATE", sdpMid: "0", sdpMLineIndex: 0, sdp: "stale-cand", sid: "deadbeef00000000" } });
  }
  assert.equal(mockPc.isRemoteDescSet(), false);

  // Buffer 205 distinct remote ICE candidates -> capped at 200 (and duplicates ignored)
  for (const cb of msgHandlers) {
    for (let i = 0; i < MAX_ICE_CANDIDATES + 5; i++) {
      await cb({ senderId: "pa-1", message: { type: "ICE_CANDIDATE", sdpMid: "0", sdpMLineIndex: 0, sdp: `cand-${i}`, sid } });
    }
    // Duplicate ignored
    await cb({ senderId: "pa-1", message: { type: "ICE_CANDIDATE", sdpMid: "0", sdpMLineIndex: 0, sdp: "cand-0", sid } });
  }
  assert.equal(mockPc.addedCandidates.length, 0);

  // Malformed ANSWER SDP must be ignored without touching PeerConnection
  for (const cb of msgHandlers) {
    await cb({ senderId: "pa-1", message: { type: "ANSWER", sdp: "v=0\r\nm=text 9 bad", sid } });
  }
  assert.equal(mockPc.isRemoteDescSet(), false);

  // Matching-sid CAMERA_WAKING + ANSWER -> drains up to MAX_ICE_CANDIDATES and saves working broker
  for (const cb of msgHandlers) {
    await cb({ senderId: "pa-1", message: { type: "CAMERA_WAKING", cameraName: "Hallway", sid } });
    await cb({ senderId: "pa-1", message: { type: "ANSWER", sdp: "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendonly", cameraName: "Hallway", fps: 24, sid } });
  }
  assert.equal(mockPc.addedCandidates.length, MAX_ICE_CANDIDATES);
  const updatedCam = await storage.getCamera("pa-1");
  assert.equal(updatedCam.name, "Hallway");
  assert.equal(updatedCam.broker, "broker.emqx.io");

  // Dual DataChannel + 4 KB cap
  const paDc = {
    label: "control",
    readyState: "open",
    sent: [],
    send(d) {
      this.sent.push(d);
    },
    close() {}
  };
  mockPc.ondatachannel({ channel: paDc });
  assert.ok(paDc.sent.some((s) => JSON.parse(s).cmd === "QUERY_BATTERY"));
  // Oversized DataChannel payload dropped before dispatch
  paDc.onmessage({ data: JSON.stringify({ cmd: "RENAME", name: "z".repeat(MAX_DATACHANNEL_BYTES + 100) }) });
  assert.equal(receivedCommands.length, 0);

  paDc.onmessage({ data: JSON.stringify({ cmd: "BATTERY", pct: 77, charging: true }) });
  assert.deepEqual(receivedCommands[0], { cmd: "BATTERY", pct: 77, charging: true });

  // RENAME command strips ISO control chars and clamps to 32 chars before onCommand / storage
  paDc.onmessage({
    data: JSON.stringify({ cmd: "RENAME", name: "  \u0000Nursery\u0007_" + "X".repeat(40) })
  });
  const renameCmd = receivedCommands.at(-1);
  assert.equal(renameCmd.cmd, "RENAME");
  assert.equal(renameCmd.name, ("Nursery_" + "X".repeat(40)).slice(0, 32));
  assert.equal((await storage.getCamera("pa-1")).name, renameCmd.name);

  // PTT interrupted during prompt
  const firstPtt = session.startPtt();
  session.stopPtt();
  resolveGum();
  assert.equal(await firstPtt, false);
  assert.equal(duckStates.length, 0);

  // Second PTT succeeds
  assert.equal(await session.startPtt(), true);
  assert.equal(fakeTrack.enabled, true);
  assert.deepEqual(duckStates, [true]);
  assert.equal(JSON.parse(paDc.sent.at(-1)).cmd, "PTT_START");

  session.stopPtt();
  assert.equal(fakeTrack.enabled, false);
  assert.deepEqual(duckStates, [true, false]);
  assert.equal(JSON.parse(paDc.sent.at(-1)).cmd, "PTT_STOP");

  session.close();
});

test("WebRtcViewerSession extends Offer retry on CAMERA_WAKING, handles duplicate/split-brain ANSWER, and fires ICE watchdog retry", async () => {
  const pa = await generateIdentityKeyPair();
  const storage = createMemoryStore();
  await storage.getOrCreateIdentity("Test Browser");
  await storage.saveCamera({
    deviceId: "pa-resilience",
    name: "Porch",
    publicKeyBase64: pa.publicKeySpkiBase64
  });
  const cam = await storage.getCamera("pa-resilience");

  const msgHandlers = new Set();
  const sentOffers = [];
  let forceReconnectCalls = 0;
  const signaling = {
    onMessage: (cb) => {
      msgHandlers.add(cb);
      return () => msgHandlers.delete(cb);
    },
    onConnectionChange: () => () => {},
    getActiveBrokerHost: () => "broker.hivemq.com",
    async startListening() {
      return true;
    },
    async forceReconnect() {
      forceReconnectCalls += 1;
      return true;
    },
    async sendPairedMessage(_cam, msg) {
      if (msg.type === "OFFER") sentOffers.push(msg);
      return true;
    }
  };

  const pcs = [];
  const states = [];
  const session = createWebRtcViewerSession({
    camera: cam,
    storage,
    signaling,
    offerRetryIntervalMs: 30,
    wakingRetryIntervalMs: 250,
    iceWatchdogMs: 60,
    peerConnectionFactory: () => {
      const pc = createMockPeerConnection();
      pcs.push(pc);
      return pc;
    },
    onStateChange: (st, extra) => states.push({ st, extra })
  });

  session.start();
  await new Promise((r) => setTimeout(r, 15));
  assert.equal(sentOffers.length, 1);
  const sid1 = sentOffers[0].sid;

  for (const cb of msgHandlers) {
    await cb({ senderId: "pa-resilience", message: { type: "CAMERA_WAKING", cameraName: "Porch", sid: sid1 } });
  }
  await new Promise((r) => setTimeout(r, 60));
  assert.equal(sentOffers.length, 1, "Offer must NOT retransmit at 30ms after CAMERA_WAKING");

  for (const cb of msgHandlers) {
    await cb({ senderId: "pa-resilience", message: { type: "ANSWER", sdp: "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=ans1", sid: sid1 } });
    await cb({ senderId: "pa-resilience", message: { type: "ANSWER", sdp: "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=ans1", sid: sid1 } });
  }
  assert.equal(pcs.length, 1);

  // ICE watchdog triggers reconnect with a fresh sid2
  await new Promise((r) => setTimeout(r, 95));
  assert.equal(forceReconnectCalls, 1);
  assert.equal(pcs.length, 2);
  const sid2 = sentOffers.at(-1).sid;
  assert.notEqual(sid2, sid1);

  for (const cb of msgHandlers) {
    await cb({ senderId: "pa-resilience", message: { type: "ANSWER", sdp: "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=ans2", sid: sid2 } });
    await cb({ senderId: "pa-resilience", message: { type: "ANSWER", sdp: "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=ans3-different", sid: sid2 } });
  }
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(pcs.length, 3);

  session.close();
});

test("WebRtcViewerSession fails cleanly with SIGNALING_FAILED when MQTT cannot connect", async () => {
  const pa = await generateIdentityKeyPair();
  const storage = createMemoryStore();
  await storage.getOrCreateIdentity("Test Browser");
  await storage.saveCamera({
    deviceId: "pa-offline",
    name: "Garage",
    publicKeyBase64: pa.publicKeySpkiBase64
  });
  const cam = await storage.getCamera("pa-offline");

  let forceCalls = 0;
  const signaling = {
    onMessage: () => () => {},
    onConnectionChange: () => () => {},
    async startListening() {
      return false;
    },
    async forceReconnect() {
      forceCalls += 1;
      return false;
    },
    async sendPairedMessage() {
      return false;
    }
  };

  const states = [];
  const session = createWebRtcViewerSession({
    camera: cam,
    storage,
    signaling,
    peerConnectionFactory: () => createMockPeerConnection(),
    onStateChange: (st, extra) => states.push({ st, extra })
  });

  session.start();
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(forceCalls, 1);
  assert.equal(states.at(-1).st, "FAILED");
  assert.equal(states.at(-1).extra.reason, "SIGNALING_FAILED");
  session.close();
});

test("WebRtcViewerSession drops congested moveGimbal frames (>16 KB) but always delivers stopGimbal", async () => {
  const pa = await generateIdentityKeyPair();
  const storage = createMemoryStore();
  await storage.getOrCreateIdentity("Test Browser");
  await storage.saveCamera({
    deviceId: "pa-gimbal",
    name: "GimbalCam",
    publicKeyBase64: pa.publicKeySpkiBase64
  });
  const cam = await storage.getCamera("pa-gimbal");

  const signaling = {
    onMessage: () => () => {},
    onConnectionChange: () => () => {},
    getActiveBrokerHost: () => "broker.hivemq.com",
    async startListening() {
      return true;
    },
    async forceReconnect() {
      return true;
    },
    async sendPairedMessage() {
      return true;
    }
  };

  let pcRef = null;
  const session = createWebRtcViewerSession({
    camera: cam,
    storage,
    signaling,
    peerConnectionFactory: () => {
      pcRef = createMockPeerConnection();
      return pcRef;
    }
  });

  session.start();
  await new Promise((r) => setTimeout(r, 20));
  pcRef.localDc.readyState = "open";
  pcRef.localDc.bufferedAmount = 0;

  assert.equal(session.moveGimbal(0.5, -0.25, "FAST"), true);
  assert.equal(session.recenterGimbal(), true);
  assert.equal(session.setGimbalHome(), true);
  assert.equal(session.goGimbalHome(), true);
  assert.equal(session.cancelGimbal(), true);

  // Under congestion (> 16 KB buffered), GIMBAL_MOVE is skipped while safety-critical GIMBAL_STOP still sends
  pcRef.localDc.bufferedAmount = 20_000;
  assert.equal(session.moveGimbal(0.8, 0.0, "FAST"), false);
  assert.equal(session.stopGimbal(), true);

  const sentCmds = pcRef.localDc.sent.map((s) => JSON.parse(s).cmd);
  assert.deepEqual(sentCmds, [
    "GIMBAL_MOVE",
    "GIMBAL_RECENTER",
    "GIMBAL_SET_HOME",
    "GIMBAL_GO_HOME",
    "GIMBAL_CANCEL",
    "GIMBAL_STOP"
  ]);

  session.close();
});
