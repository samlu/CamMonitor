import test from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import {
  computePublicKeyHash,
  createE2eeEnvelope,
  createPairConfirmEnvelope,
  dayBucketFor,
  deriveEcdhEncKey,
  deriveOtpConfirmKey,
  derivePairedRxTopicsWindow,
  derivePairMailboxKey,
  generateIdentityKeyPair
} from "../src/crypto.js";
import {
  createEnvelopeProcessor,
  createPeerRateLimiter,
  createSignalingClient,
  DEFAULT_BROKER_URL,
  getAlternateBrokerUrl,
  isClientHealthy,
  MAX_MQTT_PAYLOAD_BYTES,
  MAX_PAIR_PAYLOAD_BYTES,
  MAX_SEEN_NONCES,
  resolveBrokerOrder,
  resolveBrokerUrl,
  TIMESTAMP_TOLERANCE_MS
} from "../src/signaling.js";

test("resolveBrokerUrl canonicalizes allowlisted hosts and rejects injected ports/paths/userinfo", () => {
  assert.equal(resolveBrokerUrl(null), DEFAULT_BROKER_URL);
  assert.equal(resolveBrokerUrl(""), DEFAULT_BROKER_URL);
  assert.equal(resolveBrokerUrl("broker.hivemq.com"), "wss://broker.hivemq.com:8884/mqtt");
  assert.equal(resolveBrokerUrl("broker.emqx.io"), "wss://broker.emqx.io:8884/mqtt");
  // Injected port / path / userinfo on allowlisted host must canonicalize strictly
  assert.equal(
    resolveBrokerUrl("wss://user:pass@broker.hivemq.com:9999/evil?x=1"),
    "wss://broker.hivemq.com:8884/mqtt"
  );
  assert.equal(
    resolveBrokerUrl("wss://broker.emqx.io:443/other"),
    "wss://broker.emqx.io:8884/mqtt"
  );
  assert.equal(resolveBrokerUrl("evil.example.com"), DEFAULT_BROKER_URL);
  assert.equal(resolveBrokerUrl("ws://broker.emqx.io:8083/mqtt"), DEFAULT_BROKER_URL);

  assert.deepEqual(resolveBrokerOrder("broker.emqx.io"), [
    "wss://broker.emqx.io:8884/mqtt",
    "wss://broker.hivemq.com:8884/mqtt"
  ]);
  assert.equal(getAlternateBrokerUrl("wss://broker.hivemq.com:8884/mqtt"), "wss://broker.emqx.io:8884/mqtt");
});

test("createPeerRateLimiter enforces burst exhaustion and failure cooldown", () => {
  const limiter = createPeerRateLimiter({
    maxBurstTokens: 3,
    refillTokensPerSec: 1,
    failureThreshold: 2,
    failureWindowMs: 10_000,
    cooldownMs: 5_000
  });
  assert.equal(limiter.tryAcquire("peer1", 1000), true);
  assert.equal(limiter.tryAcquire("peer1", 1000), true);
  assert.equal(limiter.tryAcquire("peer1", 1000), true);
  assert.equal(limiter.tryAcquire("peer1", 1000), false);
  // 1s later -> refills 1 token
  assert.equal(limiter.tryAcquire("peer1", 2000), true);

  // Trigger auth failure cooldown
  limiter.recordAuthFailure("peer2", 5000);
  assert.equal(limiter.tryAcquire("peer2", 5000), true);
  limiter.recordAuthFailure("peer2", 5100);
  assert.equal(limiter.tryAcquire("peer2", 5200), false);
  assert.equal(limiter.tryAcquire("peer2", 10_200), true);
});

async function setupPair(now = 1_764_000_000_000) {
  const pa = await generateIdentityKeyPair();
  const pb = await generateIdentityKeyPair();
  const paId = "pa-1";
  const pbId = "pb-1";
  const peerCamera = { deviceId: paId, publicKeyBase64: pa.publicKeySpkiBase64 };
  let currentTime = now;
  const processor = createEnvelopeProcessor({
    getIdentity: async () => ({
      deviceId: pbId,
      ecdsaPrivateKey: pb.ecdsaPrivateKey,
      ecdhPrivateKey: pb.ecdhPrivateKey
    }),
    nowFn: () => currentTime
  });
  return {
    pa,
    pb,
    paId,
    pbId,
    peerCamera,
    processor,
    setNow: (v) => {
      currentTime = v;
    },
    getNow: () => currentTime
  };
}

test("EnvelopeProcessor rejects malformed JSON, v1 envelopes, oversized payloads, and pairing types on E2EE topic", async () => {
  const ctx = await setupPair();
  assert.equal(await ctx.processor.processIncomingE2ee("{bad json", ctx.peerCamera), null);
  assert.equal(await ctx.processor.processIncomingE2ee(JSON.stringify({ v: 1 }), ctx.peerCamera), null);

  // Oversized > 64 KB rejected before JSON parse
  const huge = "x".repeat(MAX_MQTT_PAYLOAD_BYTES + 10);
  assert.equal(await ctx.processor.processIncomingE2ee(huge, ctx.peerCamera), null);

  // Oversized > 16 KB pairing payload rejected
  ctx.processor.setActivePairingContext("0".repeat(32), ctx.paId, await computePublicKeyHash(ctx.pa.publicKeySpkiBase64));
  assert.equal(await ctx.processor.processIncomingPairConfirm("x".repeat(MAX_PAIR_PAYLOAD_BYTES + 10)), null);

  // PAIR_CONFIRM sent over E2EE topic must be dropped
  const key = await deriveEcdhEncKey(ctx.pa.ecdhPrivateKey, ctx.pb.publicKeySpkiBase64, ctx.paId, ctx.pbId);
  const pairOverE2ee = await createE2eeEnvelope({
    senderId: ctx.paId,
    recipientId: ctx.pbId,
    plaintextJson: JSON.stringify({ type: "PAIR_CONFIRM", paDeviceId: ctx.paId, paName: "x", paPublicKeyBase64: "y" }),
    encKey: key,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });
  assert.equal(await ctx.processor.processIncomingE2ee(pairOverE2ee, ctx.peerCamera), null);
});

test("EnvelopeProcessor enforces +-120s window, directional ECDH keys, nonce dedup, and rollback on failure", async () => {
  const ctx = await setupPair();
  const keyPaToPb = await deriveEcdhEncKey(ctx.pa.ecdhPrivateKey, ctx.pb.publicKeySpkiBase64, ctx.paId, ctx.pbId);
  const wrongDirKey = await deriveEcdhEncKey(ctx.pa.ecdhPrivateKey, ctx.pb.publicKeySpkiBase64, ctx.pbId, ctx.paId);

  // Reverse direction key must fail AES-GCM
  const wrongDirEnv = await createE2eeEnvelope({
    senderId: ctx.paId,
    recipientId: ctx.pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "bad-dir", sid: "0123456789abcdef" }),
    encKey: wrongDirKey,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });
  assert.equal(await ctx.processor.processIncomingE2ee(wrongDirEnv, ctx.peerCamera), null);

  const expiredEnv = await createE2eeEnvelope({
    senderId: ctx.paId,
    recipientId: ctx.pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "old", sid: "0123456789abcdef" }),
    encKey: keyPaToPb,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow() - TIMESTAMP_TOLERANCE_MS - 1
  });
  assert.equal(await ctx.processor.processIncomingE2ee(expiredEnv, ctx.peerCamera), null);

  const futureEnv = await createE2eeEnvelope({
    senderId: ctx.paId,
    recipientId: ctx.pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "future", sid: "0123456789abcdef" }),
    encKey: keyPaToPb,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow() + TIMESTAMP_TOLERANCE_MS + 1
  });
  assert.equal(await ctx.processor.processIncomingE2ee(futureEnv, ctx.peerCamera), null);

  const validEnv = await createE2eeEnvelope({
    senderId: ctx.paId,
    recipientId: ctx.pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "ok", sid: "0123456789abcdef" }),
    encKey: keyPaToPb,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });

  // Spoofed signature with same nonce must roll back nonce so legitimate packet still works
  const tamperedSig = { ...validEnv, sig: "AAAA" };
  assert.equal(await ctx.processor.processIncomingE2ee(tamperedSig, ctx.peerCamera), null);
  assert.equal(ctx.processor._seenNoncesSize(), 0);

  const res = await ctx.processor.processIncomingE2ee(validEnv, ctx.peerCamera);
  assert.ok(res);
  assert.equal(res.message.sdp, "ok");
  // Replay rejected
  assert.equal(await ctx.processor.processIncomingE2ee(validEnv, ctx.peerCamera), null);
});

test("EnvelopeProcessor fail-closed nonce cap refuses new packets at 2000 unexpired nonces and recovers after TTL", async () => {
  const pa = await generateIdentityKeyPair();
  const pb = await generateIdentityKeyPair();
  const paId = "pa-cap";
  const pbId = "pb-cap";
  const peerCamera = { deviceId: paId, publicKeyBase64: pa.publicKeySpkiBase64 };
  let now = 1_764_000_000_000;
  // Disable burst rate limit so we can deterministically fill seenNonces to 2000
  const processor = createEnvelopeProcessor({
    getIdentity: async () => ({
      deviceId: pbId,
      ecdsaPrivateKey: pb.ecdsaPrivateKey,
      ecdhPrivateKey: pb.ecdhPrivateKey
    }),
    nowFn: () => now,
    rateLimiter: createPeerRateLimiter({ maxBurstTokens: 5000, refillTokensPerSec: 5000 })
  });
  const key = await deriveEcdhEncKey(pa.ecdhPrivateKey, pb.publicKeySpkiBase64, paId, pbId);
  const firstEnv = await createE2eeEnvelope({
    senderId: paId,
    recipientId: pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "first", sid: "0123456789abcdef" }),
    encKey: key,
    ecdsaPrivateKey: pa.ecdsaPrivateKey,
    timestamp: now
  });
  assert.ok(await processor.processIncomingE2ee(firstEnv, peerCamera));

  // Fill remaining 1999 nonce entries with valid envelopes (small loop using distinct nonces)
  // Actually test fast by verifying 2000th succeeds and 2001st is rejected fail-closed!
  // Let's keep test fast (~250ms) by creating envelopes in parallel batches of 50.
  const makeEnv = (i) =>
    createE2eeEnvelope({
      senderId: paId,
      recipientId: pbId,
      plaintextJson: JSON.stringify({ type: "ICE_CANDIDATE", sdpMid: "0", sdpMLineIndex: 0, sdp: `c${i}`, sid: "0123456789abcdef" }),
      encKey: key,
      ecdsaPrivateKey: pa.ecdsaPrivateKey,
      timestamp: now
    });

  for (let start = 1; start < MAX_SEEN_NONCES; start += 100) {
    const end = Math.min(MAX_SEEN_NONCES, start + 100);
    const batch = await Promise.all(Array.from({ length: end - start }, (_, idx) => makeEnv(start + idx)));
    for (const env of batch) {
      const ok = await processor.processIncomingE2ee(env, peerCamera);
      assert.ok(ok);
    }
  }
  assert.equal(processor._seenNoncesSize(), MAX_SEEN_NONCES);

  // 2001st unexpired packet MUST be rejected fail-closed AND firstEnv must NOT be evicted!
  const overflowEnv = await makeEnv(9999);
  assert.equal(await processor.processIncomingE2ee(overflowEnv, peerCamera), null);
  assert.equal(await processor.processIncomingE2ee(firstEnv, peerCamera), null);

  // Advance past TTL -> old nonces purge and new valid envelope succeeds
  now += TIMESTAMP_TOLERANCE_MS + 5_000;
  const afterTtlEnv = await createE2eeEnvelope({
    senderId: paId,
    recipientId: pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "recovered", sid: "0123456789abcdef" }),
    encKey: key,
    ecdsaPrivateKey: pa.ecdsaPrivateKey,
    timestamp: now
  });
  const recovered = await processor.processIncomingE2ee(afterTtlEnv, peerCamera);
  assert.ok(recovered);
  assert.equal(recovered.message.sdp, "recovered");
});

test("EnvelopeProcessor enforces pkHash pinning and Proof-of-Possession on v2 PAIR_CONFIRM", async () => {
  const ctx = await setupPair();
  const otp = "0123456789abcdef0123456789abcdef";
  const otpConfirmKey = await deriveOtpConfirmKey(otp);
  const paPkHash = await computePublicKeyHash(ctx.pa.publicKeySpkiBase64);
  ctx.processor.setActivePairingContext(otp, ctx.paId, paPkHash);

  // 1. Non-PAIR_CONFIRM message encrypted with OTP confirm key must be dropped
  const nonHandshake = await createPairConfirmEnvelope({
    paDeviceId: ctx.paId,
    pbDeviceId: ctx.pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "sneaky" }),
    otpConfirmKey,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });
  assert.equal(await ctx.processor.processIncomingPairConfirm(nonHandshake), null);

  // 2. MitM attacker who knows OTP substitutes their own public key -> fails pkHash check!
  const attacker = await generateIdentityKeyPair();
  const mitmConfirm = await createPairConfirmEnvelope({
    paDeviceId: ctx.paId,
    pbDeviceId: ctx.pbId,
    plaintextJson: JSON.stringify({
      type: "PAIR_CONFIRM",
      paDeviceId: ctx.paId,
      paName: "MitM Cam",
      paPublicKeyBase64: attacker.publicKeySpkiBase64
    }),
    otpConfirmKey,
    ecdsaPrivateKey: attacker.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });
  assert.equal(await ctx.processor.processIncomingPairConfirm(mitmConfirm), null);

  // 3. Attacker puts PA's real public key in body (passes pkHash) but signs with attacker key -> fails PoP!
  const spoofPop = await createPairConfirmEnvelope({
    paDeviceId: ctx.paId,
    pbDeviceId: ctx.pbId,
    plaintextJson: JSON.stringify({
      type: "PAIR_CONFIRM",
      paDeviceId: ctx.paId,
      paName: "Fake Cam",
      paPublicKeyBase64: ctx.pa.publicKeySpkiBase64
    }),
    otpConfirmKey,
    ecdsaPrivateKey: attacker.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });
  assert.equal(await ctx.processor.processIncomingPairConfirm(spoofPop), null);

  // 4. Genuine PAIR_CONFIRM signed by PA passes pkHash + PoP
  const validConfirm = await createPairConfirmEnvelope({
    paDeviceId: ctx.paId,
    pbDeviceId: ctx.pbId,
    plaintextJson: JSON.stringify({
      type: "PAIR_CONFIRM",
      paDeviceId: ctx.paId,
      paName: "Real Cam",
      paPublicKeyBase64: ctx.pa.publicKeySpkiBase64
    }),
    otpConfirmKey,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });
  const ok = await ctx.processor.processIncomingPairConfirm(validConfirm);
  assert.ok(ok);
  assert.equal(ok.usedOtpKey, true);
  assert.equal(ok.message.paName, "Real Cam");
});

test("nextOfferTimestamp is strictly monotonic even if clock steps back", async () => {
  const ctx = await setupPair(5000);
  const t1 = ctx.processor.nextOfferTimestamp(ctx.paId);
  const t2 = ctx.processor.nextOfferTimestamp(ctx.paId);
  ctx.setNow(4000);
  const t3 = ctx.processor.nextOfferTimestamp(ctx.paId);
  assert.equal(t1, 5000);
  assert.equal(t2, 5001);
  assert.equal(t3, 5002);
});

test("isClientHealthy detects disconnected, disconnecting, and closed WebSocket clients", () => {
  assert.equal(isClientHealthy(null), false);
  assert.equal(isClientHealthy({ connected: false }), false);
  assert.equal(isClientHealthy({ connected: true, disconnecting: true }), false);
  assert.equal(isClientHealthy({ connected: true, stream: { socket: { readyState: 3 } } }), false);
  assert.equal(isClientHealthy({ connected: true, stream: { socket: { readyState: 1 } } }), true);
  assert.equal(isClientHealthy({}), true);
});

test("createSignalingClient uses opaque clientId, daily-rotating opaque topics, and dual-broker failover", async () => {
  const pa = await generateIdentityKeyPair();
  const pb = await generateIdentityKeyPair();
  const now = 1_764_000_000_000;
  const cam = { deviceId: "pa-opaque", name: "Cam", publicKeyBase64: pa.publicKeySpkiBase64 };
  const storage = {
    getOrCreateIdentity: async () => ({
      deviceId: "pb-opaque",
      ecdsaPrivateKey: pb.ecdsaPrivateKey,
      ecdhPrivateKey: pb.ecdhPrivateKey,
      publicKeySpkiBase64: pb.publicKeySpkiBase64
    }),
    listCameras: async () => [cam]
  };

  const attemptedUrls = [];
  const subscribed = [];
  let receivedOpts = null;
  const mqttConnectFn = (url, opts) => {
    attemptedUrls.push(url);
    receivedOpts = opts;
    const c = new EventEmitter();
    c.connected = false;
    c.end = () => {
      c.connected = false;
    };
    c.subscribe = (topic, _o, cb) => {
      if (Array.isArray(topic)) subscribed.push(...topic);
      else subscribed.push(topic);
      cb(null);
    };
    c.unsubscribe = (_t, cb) => cb?.(null);
    c.publish = (_t, _p, _o, cb) => cb(null);
    // Fail primary broker, succeed on failover secondary broker!
    if (attemptedUrls.length === 1) {
      setTimeout(() => c.emit("error", new Error("primary down")), 5);
    } else {
      setTimeout(() => {
        c.connected = true;
        c.emit("connect");
      }, 5);
    }
    return c;
  };

  const sig = createSignalingClient({ storage, mqttConnectFn, connectTimeoutMs: 200, nowFn: () => now });
  assert.equal(await sig.startListening(), true);
  assert.deepEqual(attemptedUrls, [
    "wss://broker.hivemq.com:8884/mqtt",
    "wss://broker.emqx.io:8884/mqtt"
  ]);
  assert.equal(sig.getActiveBrokerHost(), "broker.emqx.io");
  assert.match(receivedOpts.clientId, /^c-[0-9a-f]{16}$/);
  assert.equal(receivedOpts.timerVariant, "native");
  assert.equal(receivedOpts.protocolVersion, 4);

  // Verify opaque daily window topics (3 topics, zero cammonitor/ or UUID leakage)
  const mailboxKey = await derivePairMailboxKey(pb.ecdhPrivateKey, pa.publicKeySpkiBase64);
  const expectedTopics = await derivePairedRxTopicsWindow(mailboxKey, "pb-opaque", now);
  assert.deepEqual(subscribed.sort(), expectedTopics.slice().sort());
  for (const t of subscribed) {
    assert.match(t, /^[0-9a-f]{2}\/[0-9a-f]{30}$/);
    assert.equal(t.includes("cammonitor"), false);
    assert.equal(t.includes("pb-opaque"), false);
  }
  await sig.stopListening();
});

test("stopListening during in-flight MQTT connect cancels cleanly without deadlocking connectPromise", async () => {
  const pb = await generateIdentityKeyPair();
  const storage = {
    getOrCreateIdentity: async () => ({
      deviceId: "pb-deadlock",
      ecdsaPrivateKey: pb.ecdsaPrivateKey,
      ecdhPrivateKey: pb.ecdhPrivateKey
    }),
    listCameras: async () => []
  };

  let connectCalls = 0;
  const clients = [];
  const mqttConnectFn = () => {
    connectCalls += 1;
    const c = new EventEmitter();
    c.connected = false;
    c.ended = false;
    c.end = () => {
      c.ended = true;
      c.connected = false;
    };
    c.subscribe = (_t, _o, cb) => cb(null);
    c.publish = (_t, _p, _o, cb) => cb(null);
    clients.push(c);
    if (connectCalls === 2) {
      setTimeout(() => {
        c.connected = true;
        c.emit("connect");
      }, 10);
    }
    return c;
  };

  const sig = createSignalingClient({ storage, mqttConnectFn, connectTimeoutMs: 500 });
  const p1 = sig.startListening();
  await new Promise((r) => setTimeout(r, 15));
  await sig.stopListening();

  assert.equal(await p1, false);
  assert.equal(clients[0].ended, true);

  const ok2 = await sig.startListening();
  assert.equal(ok2, true);
  assert.equal(connectCalls, 2);
  assert.equal(sig.isConnected(), true);
  await sig.stopListening();
});

test("QoS-1 publish timeout tears down zombie socket, force-reconnects, and retries once on opaque topic", async () => {
  const pa = await generateIdentityKeyPair();
  const pb = await generateIdentityKeyPair();
  const cam = { deviceId: "pa-target", publicKeyBase64: pa.publicKeySpkiBase64 };
  const storage = {
    getOrCreateIdentity: async () => ({
      deviceId: "pb-pub",
      ecdsaPrivateKey: pb.ecdsaPrivateKey,
      ecdhPrivateKey: pb.ecdhPrivateKey
    }),
    listCameras: async () => [cam]
  };

  let connectCalls = 0;
  const publishCalls = [];
  const mqttConnectFn = () => {
    connectCalls += 1;
    const gen = connectCalls;
    const c = new EventEmitter();
    c.connected = false;
    c.end = () => {
      c.connected = false;
    };
    c.subscribe = (_t, _o, cb) => cb(null);
    c.publish = (topic, _payload, _opts, cb) => {
      publishCalls.push({ gen, topic });
      if (gen === 1) return; // zombie socket
      cb(null);
    };
    setTimeout(() => {
      c.connected = true;
      c.emit("connect");
    }, 5);
    return c;
  };

  const sig = createSignalingClient({
    storage,
    mqttConnectFn,
    publishTimeoutMs: 40,
    connectTimeoutMs: 500
  });
  assert.equal(await sig.startListening(), true);
  const sent = await sig.sendPairedMessage(
    cam,
    { type: "OFFER", sdp: "v=0", sid: "0123456789abcdef" },
    { isOffer: true }
  );
  assert.equal(sent, true);
  assert.equal(connectCalls, 2);
  assert.equal(publishCalls.length, 2);
  assert.match(publishCalls[0].topic, /^[0-9a-f]{2}\/[0-9a-f]{30}$/);
  assert.equal(publishCalls[0].topic, publishCalls[1].topic);
  await sig.stopListening();
});

test("handlePageVisible refreshes stale socket after long hidden duration and resumes after pagehide", async () => {
  const pb = await generateIdentityKeyPair();
  let now = 1_000_000;
  const storage = {
    getOrCreateIdentity: async () => ({
      deviceId: "pb-vis",
      ecdsaPrivateKey: pb.ecdsaPrivateKey,
      ecdhPrivateKey: pb.ecdhPrivateKey
    }),
    listCameras: async () => []
  };

  let connectCalls = 0;
  const mqttConnectFn = () => {
    connectCalls += 1;
    const c = new EventEmitter();
    c.connected = false;
    c.end = () => {
      c.connected = false;
    };
    c.subscribe = (_t, _o, cb) => cb(null);
    setTimeout(() => {
      c.connected = true;
      c.emit("connect");
    }, 5);
    return c;
  };

  const sig = createSignalingClient({
    storage,
    mqttConnectFn,
    hiddenRefreshMs: 10_000,
    nowFn: () => now
  });
  assert.equal(await sig.startListening(), true);
  assert.equal(connectCalls, 1);

  sig.handlePageHidden();
  now += 15_000;
  sig.handlePageVisible();
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(connectCalls, 2);

  await sig.stopListening();
  assert.equal(sig.isConnected(), false);
  sig.handlePageVisible({ resumeIfWanted: true });
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(connectCalls, 3);
  assert.equal(sig.isConnected(), true);
  await sig.stopListening();
});

test("startListening(null) preserves active failover broker connection and EnvelopeProcessor rejects float ts", async () => {
  const ctx = await setupPair();
  const keyPaToPb = await deriveEcdhEncKey(ctx.pa.ecdhPrivateKey, ctx.pb.publicKeySpkiBase64, ctx.paId, ctx.pbId);
  const floatTsEnv = await createE2eeEnvelope({
    senderId: ctx.paId,
    recipientId: ctx.pbId,
    plaintextJson: JSON.stringify({ type: "ANSWER", sdp: "ok", sid: "0123456789abcdef" }),
    encKey: keyPaToPb,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow() + 0.5
  });
  assert.equal(await ctx.processor.processIncomingE2ee(floatTsEnv, ctx.peerCamera), null);

  const storage = {
    getOrCreateIdentity: async () => ({
      deviceId: ctx.pbId,
      ecdsaPrivateKey: ctx.pb.ecdsaPrivateKey,
      ecdhPrivateKey: ctx.pb.ecdhPrivateKey
    }),
    listCameras: async () => []
  };
  let connectCalls = 0;
  const mqttConnectFn = (url) => {
    connectCalls += 1;
    const c = new EventEmitter();
    c.connected = false;
    c.end = () => {
      c.connected = false;
    };
    c.subscribe = (_t, _o, cb) => cb(null);
    setTimeout(() => {
      if (url.includes("hivemq")) {
        c.emit("error", new Error("primary down"));
      } else {
        c.connected = true;
        c.emit("connect");
      }
    }, 5);
    return c;
  };

  const sig = createSignalingClient({ storage, mqttConnectFn, connectTimeoutMs: 500 });
  assert.equal(await sig.startListening(), true);
  assert.equal(sig.getActiveBrokerHost(), "broker.emqx.io");
  const callsAfterFailover = connectCalls;
  // Calling startListening(null) while already connected on failover broker must reuse it
  assert.equal(await sig.startListening(null), true);
  assert.equal(connectCalls, callsAfterFailover);
  assert.equal(sig.getActiveBrokerHost(), "broker.emqx.io");
  await sig.stopListening();
});

test("setActivePairingContext resets pairing:confirm rate-limit cooldown for fresh OTP attempt", async () => {
  const ctx = await setupPair();
  const oldOtp = "old-otp-0123456789abcdefghijklmnopqrstuvwxyz";
  const newOtp = "new-otp-0123456789abcdefghijklmnopqrstuvwxyz";
  const paPkHash = await computePublicKeyHash(ctx.pa.publicKeySpkiBase64);

  ctx.processor.setActivePairingContext(oldOtp, ctx.paId, paPkHash);
  // Trigger 10 auth failures to put pairing:confirm into 5s cooldown
  for (let i = 0; i < 10; i++) {
    assert.equal(await ctx.processor.processIncomingPairConfirm("not-json"), null);
  }

  // Starting a fresh OTP pairing session resets pairing:confirm bucket immediately
  ctx.processor.setActivePairingContext(newOtp, ctx.paId, paPkHash);
  const confirmKey = await deriveOtpConfirmKey(newOtp);
  const confirmEnv = await createPairConfirmEnvelope({
    paDeviceId: ctx.paId,
    pbDeviceId: ctx.pbId,
    plaintextJson: JSON.stringify({
      type: "PAIR_CONFIRM",
      paDeviceId: ctx.paId,
      paName: "Baby Cam",
      paPublicKeyBase64: ctx.pa.publicKeySpkiBase64
    }),
    otpConfirmKey: confirmKey,
    ecdsaPrivateKey: ctx.pa.ecdsaPrivateKey,
    timestamp: ctx.getNow()
  });

  const ok = await ctx.processor.processIncomingPairConfirm(confirmEnv);
  assert.ok(ok, "Fresh pairing session must not be blocked by prior pairing cooldown");
  assert.equal(ok.message.paName, "Baby Cam");
});
