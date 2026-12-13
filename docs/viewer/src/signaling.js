import { APP_CONFIG } from "./config.js";
import {
  buildE2eeAad,
  buildE2eeSigInput,
  buildPairConfirmAad,
  buildPairConfirmSigInput,
  buildPairReqAad,
  buildPairReqSigInput,
  computePublicKeyHash,
  constantTimeEquals,
  createE2eeEnvelope,
  createPairRequestEnvelope,
  dayBucketFor,
  decryptAesGcm,
  deriveEcdhEncKey,
  deriveOtpConfirmKey,
  deriveOtpReqKey,
  derivePairedRxTopic,
  derivePairedRxTopicsWindow,
  derivePairMailboxKey,
  derivePairPaRxTopic,
  derivePairPbRxTopic,
  derivePairTopicKey,
  DEVICE_ID_REGEX,
  generateOpaqueClientId,
  NONCE_HEX_REGEX,
  PROTOCOL_VERSION,
  utf8Decode,
  utf8Encode,
  verifyPayload
} from "./crypto.js";
import { logger } from "./logger.js";

const PRIMARY_BROKER =
  APP_CONFIG.signaling.brokers.find((b) => b.primary) || APP_CONFIG.signaling.brokers[0];
const BROKERS_BY_HOST = new Map(
  APP_CONFIG.signaling.brokers.map((b) => [b.host.toLowerCase(), b])
);

function brokerToWssUrl(broker) {
  return `wss://${broker.host}:${broker.wssPort}${broker.wssPath}`;
}

export const DEFAULT_BROKER_URL = brokerToWssUrl(PRIMARY_BROKER);
export const ALLOWED_BROKER_HOSTS = new Set(BROKERS_BY_HOST.keys());
export const TIMESTAMP_TOLERANCE_MS = 120_000;
export const NONCE_RETENTION_MS = 120_000;
export const MAX_SEEN_NONCES = 2_000;
export const MAX_MQTT_PAYLOAD_BYTES = 65_536;
export const MAX_PAIR_PAYLOAD_BYTES = 16_384;
export const PUBLISH_TIMEOUT_MS = 5000;
export const PAGE_HIDDEN_REFRESH_MS = 10_000;
export const ROLLOVER_CHECK_INTERVAL_MS = 15 * 60_000;

export function isClientHealthy(client) {
  if (!client) return false;
  if (client.disconnecting === true || client.disconnected === true) return false;
  if (typeof client.connected === "boolean" && !client.connected) return false;
  const readyState = client.stream?.socket?.readyState;
  if (typeof readyState === "number" && readyState !== 1) return false;
  return true;
}

/**
 * Resolves a broker hint (URL or host) strictly to a canonical allowlisted WSS URL.
 * Never returns raw user-supplied port/path/userinfo.
 */
export function resolveBrokerUrl(brokerHint) {
  if (!brokerHint || typeof brokerHint !== "string") {
    return DEFAULT_BROKER_URL;
  }
  const trimmed = brokerHint.trim();
  if (!trimmed) return DEFAULT_BROKER_URL;

  try {
    if (trimmed.startsWith("wss://") || trimmed.startsWith("ws://")) {
      const parsed = new URL(trimmed);
      if (parsed.protocol === "wss:") {
        const matched = BROKERS_BY_HOST.get(parsed.hostname.toLowerCase());
        if (matched) return brokerToWssUrl(matched);
      }
      return DEFAULT_BROKER_URL;
    }
    const hostOnly = trimmed.split(":")[0].toLowerCase();
    const matched = BROKERS_BY_HOST.get(hostOnly);
    if (matched) {
      return brokerToWssUrl(matched);
    }
  } catch (_) {}
  return DEFAULT_BROKER_URL;
}

export function extractBrokerHost(brokerUrl) {
  try {
    return new URL(brokerUrl).hostname.toLowerCase();
  } catch (_) {
    return PRIMARY_BROKER.host.toLowerCase();
  }
}

export function resolveBrokerOrder(preferredHint = null) {
  const ordered = [
    PRIMARY_BROKER,
    ...APP_CONFIG.signaling.brokers.filter((b) => b.host !== PRIMARY_BROKER.host)
  ].map(brokerToWssUrl);

  if (!preferredHint) return ordered;
  const preferredUrl = resolveBrokerUrl(preferredHint);
  return [preferredUrl, ...ordered.filter((u) => u !== preferredUrl)];
}

export function getAlternateBrokerUrl(currentUrl) {
  const ordered = resolveBrokerOrder(null);
  return ordered.find((u) => u !== currentUrl) || null;
}

export function isValidEnvelopeShape(env) {
  if (!env || typeof env !== "object") return false;
  return (
    env.v === PROTOCOL_VERSION &&
    typeof env.ts === "number" &&
    Number.isSafeInteger(env.ts) &&
    env.ts > 0 &&
    typeof env.n === "string" &&
    NONCE_HEX_REGEX.test(env.n) &&
    typeof env.iv === "string" &&
    env.iv.length > 0 &&
    typeof env.ct === "string" &&
    env.ct.length > 0 &&
    typeof env.tag === "string" &&
    env.tag.length > 0 &&
    typeof env.sig === "string" &&
    env.sig.length > 0
  );
}

/**
 * Per-peer token bucket + authentication-failure cooldown limiter.
 */
export function createPeerRateLimiter({
  maxBurstTokens = 60,
  refillTokensPerSec = 30,
  failureThreshold = 10,
  failureWindowMs = 10_000,
  cooldownMs = 5_000,
  maxTrackedKeys = 64
} = {}) {
  const states = new Map();

  function getOrCreate(key, nowMs) {
    let st = states.get(key);
    if (st) {
      states.delete(key);
      states.set(key, st);
      return st;
    }
    if (states.size >= maxTrackedKeys) {
      const oldest = states.keys().next().value;
      if (oldest !== undefined) states.delete(oldest);
    }
    st = {
      tokens: maxBurstTokens,
      lastRefillMs: nowMs,
      consecutiveFailures: 0,
      firstFailureMs: 0,
      cooldownUntilMs: 0
    };
    states.set(key, st);
    return st;
  }

  return {
    tryAcquire(key, nowMs) {
      const st = getOrCreate(key, nowMs);
      if (nowMs < st.cooldownUntilMs) return false;
      const elapsedMs = Math.max(0, nowMs - st.lastRefillMs);
      if (elapsedMs > 0) {
        st.tokens = Math.min(maxBurstTokens, st.tokens + (elapsedMs / 1000) * refillTokensPerSec);
        st.lastRefillMs = nowMs;
      }
      if (st.tokens < 1) return false;
      st.tokens -= 1;
      return true;
    },
    recordAuthFailure(key, nowMs) {
      const st = getOrCreate(key, nowMs);
      if (st.consecutiveFailures === 0 || nowMs - st.firstFailureMs > failureWindowMs) {
        st.consecutiveFailures = 1;
        st.firstFailureMs = nowMs;
      } else {
        st.consecutiveFailures += 1;
      }
      if (st.consecutiveFailures >= failureThreshold) {
        st.cooldownUntilMs = nowMs + cooldownMs;
        st.consecutiveFailures = 0;
        return true;
      }
      return false;
    },
    recordAuthSuccess(key) {
      const st = states.get(key);
      if (st) {
        st.consecutiveFailures = 0;
        st.firstFailureMs = 0;
        st.cooldownUntilMs = 0;
      }
    },
    remove(key) {
      states.delete(key);
    },
    clear() {
      states.clear();
    }
  };
}

/**
 * Pure, testable Protocol v2 envelope processor mirroring Android SecurityRepository + SignalingClient.
 * Enforces payload byte limits, per-peer rate limits, fail-closed nonce cap, and AES-GCM-before-ECDSA.
 */
export function createEnvelopeProcessor({
  getIdentity,
  nowFn = () => Date.now(),
  rateLimiter = createPeerRateLimiter()
}) {
  const seenNonces = new Map();
  const lastOfferTimestamps = new Map();
  let lastSweepMs = 0;
  let lastAuthWarnMs = 0;

  let activePairing = null; // { otp, expectedPaDeviceId, expectedPaPkHash, expiresAt }

  function warnAuthThrottled(now, msg) {
    if (now - lastAuthWarnMs >= 2000) {
      lastAuthWarnMs = now;
      logger.w("Signaling", msg);
    }
  }

  function cleanExpiredNonces(now) {
    for (const [k, ts] of seenNonces.entries()) {
      if (now - ts > NONCE_RETENTION_MS) {
        seenNonces.delete(k);
      }
    }
    lastSweepMs = now;
  }

  function reserveNonce(nonceKey, envelopeTs, now) {
    if (now - lastSweepMs >= 5000 || seenNonces.size >= MAX_SEEN_NONCES) {
      cleanExpiredNonces(now);
    }
    if (seenNonces.size >= MAX_SEEN_NONCES) {
      warnAuthThrottled(now, `Anti-replay nonce cache full (${MAX_SEEN_NONCES}); failing closed`);
      return false;
    }
    if (seenNonces.has(nonceKey)) {
      logger.d("Signaling", `Dropped duplicate nonce ${nonceKey}`);
      return false;
    }
    seenNonces.set(nonceKey, envelopeTs);
    return true;
  }

  function setActivePairingContext(otp, expectedPaDeviceId, expectedPaPkHash, ttlMs = 5 * 60_000) {
    activePairing = {
      otp,
      expectedPaDeviceId,
      expectedPaPkHash,
      expiresAt: nowFn() + ttlMs
    };
    rateLimiter.remove?.("pairing:confirm");
  }

  function getActivePairingContext() {
    if (activePairing && nowFn() > activePairing.expiresAt) {
      activePairing = null;
    }
    return activePairing;
  }

  function clearPairingContext() {
    activePairing = null;
  }

  function nextOfferTimestamp(cameraDeviceId) {
    const now = nowFn();
    const prev = lastOfferTimestamps.get(cameraDeviceId) || 0;
    const next = now > prev ? now : prev + 1;
    lastOfferTimestamps.set(cameraDeviceId, next);
    return next;
  }

  function parseBoundedEnvelope(rawInput, maxBytes) {
    if (rawInput instanceof Uint8Array) {
      if (rawInput.byteLength > maxBytes) return null;
      try {
        const obj = JSON.parse(utf8Decode(rawInput));
        return isValidEnvelopeShape(obj) ? obj : null;
      } catch (_) {
        return null;
      }
    }
    if (typeof rawInput === "string") {
      if (utf8Encode(rawInput).byteLength > maxBytes) return null;
      try {
        const obj = JSON.parse(rawInput);
        return isValidEnvelopeShape(obj) ? obj : null;
      } catch (_) {
        return null;
      }
    }
    if (rawInput && typeof rawInput === "object") {
      return isValidEnvelopeShape(rawInput) ? rawInput : null;
    }
    return null;
  }

  async function processIncomingE2ee(rawInput, peerCamera) {
    const now = nowFn();
    const rateKey = peerCamera.deviceId;
    if (!rateLimiter.tryAcquire(rateKey, now)) return null;

    const envelope = parseBoundedEnvelope(rawInput, MAX_MQTT_PAYLOAD_BYTES);
    if (!envelope) {
      rateLimiter.recordAuthFailure(rateKey, now);
      return null;
    }
    if (envelope.ts < now - TIMESTAMP_TOLERANCE_MS || envelope.ts > now + TIMESTAMP_TOLERANCE_MS) {
      warnAuthThrottled(now, `Dropped envelope: timestamp out of 120s window (${envelope.ts})`);
      return null;
    }

    const identity = await getIdentity();
    if (!identity) return null;

    const nonceKey = `${peerCamera.deviceId}|${envelope.n}`;
    if (!reserveNonce(nonceKey, envelope.ts, now)) return null;

    // 1. AES-256-GCM decrypt + AAD verify FIRST (~5µs): external attackers never reach ECDSA
    const aad = buildE2eeAad(peerCamera.deviceId, identity.deviceId, envelope.ts, envelope.n);
    let decryptedJson;
    try {
      const encKey = await deriveEcdhEncKey(
        identity.ecdhPrivateKey,
        peerCamera.publicKeyBase64,
        peerCamera.deviceId,
        identity.deviceId
      );
      const plainBytes = await decryptAesGcm(envelope.ct, envelope.iv, envelope.tag, encKey, aad);
      decryptedJson = utf8Decode(plainBytes);
    } catch (_) {
      seenNonces.delete(nonceKey);
      rateLimiter.recordAuthFailure(rateKey, now);
      warnAuthThrottled(now, `E2EE GCM auth failed for ${peerCamera.deviceId}`);
      return null;
    }

    // 2. ECDSA P-256 verify SECOND over canonical delimited payload including iv & tag
    const sigInput = buildE2eeSigInput(
      peerCamera.deviceId,
      identity.deviceId,
      envelope.ts,
      envelope.n,
      envelope.iv,
      envelope.ct,
      envelope.tag
    );
    const sigOk = await verifyPayload(sigInput, envelope.sig, peerCamera.publicKeyBase64);
    if (!sigOk) {
      seenNonces.delete(nonceKey);
      rateLimiter.recordAuthFailure(rateKey, now);
      warnAuthThrottled(now, `E2EE ECDSA signature invalid for ${peerCamera.deviceId}`);
      return null;
    }

    let message;
    try {
      message = JSON.parse(decryptedJson);
    } catch (_) {
      seenNonces.delete(nonceKey);
      return null;
    }
    if (!message || typeof message.type !== "string") {
      seenNonces.delete(nonceKey);
      return null;
    }
    if (message.type === "PAIR_REQUEST" || message.type === "PAIR_CONFIRM") {
      seenNonces.delete(nonceKey);
      warnAuthThrottled(now, `Dropped pairing message [${message.type}] on paired E2EE topic`);
      return null;
    }

    rateLimiter.recordAuthSuccess(rateKey);
    return { senderId: peerCamera.deviceId, message, usedOtpKey: false };
  }

  async function processIncomingPairConfirm(rawInput) {
    const now = nowFn();
    const ctx = getActivePairingContext();
    if (!ctx) return null;

    const rateKey = "pairing:confirm";
    if (!rateLimiter.tryAcquire(rateKey, now)) return null;

    const envelope = parseBoundedEnvelope(rawInput, MAX_PAIR_PAYLOAD_BYTES);
    if (!envelope) {
      rateLimiter.recordAuthFailure(rateKey, now);
      return null;
    }
    if (envelope.ts < now - TIMESTAMP_TOLERANCE_MS || envelope.ts > now + TIMESTAMP_TOLERANCE_MS) {
      return null;
    }

    const identity = await getIdentity();
    if (!identity) return null;

    const nonceKey = `pair-confirm|${envelope.n}`;
    if (!reserveNonce(nonceKey, envelope.ts, now)) return null;

    const aad = buildPairConfirmAad(ctx.expectedPaDeviceId, identity.deviceId, envelope.ts, envelope.n);
    let decryptedJson;
    try {
      const otpConfirmKey = await deriveOtpConfirmKey(ctx.otp);
      const plainBytes = await decryptAesGcm(envelope.ct, envelope.iv, envelope.tag, otpConfirmKey, aad);
      decryptedJson = utf8Decode(plainBytes);
    } catch (_) {
      seenNonces.delete(nonceKey);
      rateLimiter.recordAuthFailure(rateKey, now);
      return null;
    }

    let message;
    try {
      message = JSON.parse(decryptedJson);
    } catch (_) {
      seenNonces.delete(nonceKey);
      return null;
    }
    if (
      !message ||
      message.type !== "PAIR_CONFIRM" ||
      message.paDeviceId !== ctx.expectedPaDeviceId ||
      typeof message.paPublicKeyBase64 !== "string" ||
      !message.paPublicKeyBase64
    ) {
      seenNonces.delete(nonceKey);
      return null;
    }

    // Verify PA public key fingerprint against QR pkHash (defeats shared-link MitM)
    let actualHash = "";
    try {
      actualHash = await computePublicKeyHash(message.paPublicKeyBase64);
    } catch (_) {}
    if (!constantTimeEquals(actualHash, ctx.expectedPaPkHash)) {
      seenNonces.delete(nonceKey);
      logger.w("Signaling", `PAIR_CONFIRM rejected: PA pkHash mismatch for ${ctx.expectedPaDeviceId}`);
      return null;
    }

    // Proof-of-Possession ECDSA check
    const sigInput = buildPairConfirmSigInput(
      ctx.expectedPaDeviceId,
      identity.deviceId,
      envelope.ts,
      envelope.n,
      envelope.iv,
      envelope.ct,
      envelope.tag
    );
    const popOk = await verifyPayload(sigInput, envelope.sig, message.paPublicKeyBase64);
    if (!popOk) {
      seenNonces.delete(nonceKey);
      logger.w("Signaling", `PAIR_CONFIRM dropped: PoP signature failed for ${ctx.expectedPaDeviceId}`);
      return null;
    }

    rateLimiter.recordAuthSuccess(rateKey);
    return { senderId: ctx.expectedPaDeviceId, message, usedOtpKey: true };
  }

  /**
   * Used by cross-platform tests to validate PA-side PAIR_REQUEST verification parity.
   */
  async function processIncomingPairRequest(rawInput, otp, paDeviceId) {
    const now = nowFn();
    const envelope = parseBoundedEnvelope(rawInput, MAX_PAIR_PAYLOAD_BYTES);
    if (!envelope) return null;
    if (envelope.ts < now - TIMESTAMP_TOLERANCE_MS || envelope.ts > now + TIMESTAMP_TOLERANCE_MS) {
      return null;
    }
    const nonceKey = `pair-req|${envelope.n}`;
    if (!reserveNonce(nonceKey, envelope.ts, now)) return null;

    const aad = buildPairReqAad(paDeviceId, envelope.ts, envelope.n);
    let decryptedJson;
    try {
      const otpReqKey = await deriveOtpReqKey(otp);
      const plainBytes = await decryptAesGcm(envelope.ct, envelope.iv, envelope.tag, otpReqKey, aad);
      decryptedJson = utf8Decode(plainBytes);
    } catch (_) {
      seenNonces.delete(nonceKey);
      return null;
    }

    let message;
    try {
      message = JSON.parse(decryptedJson);
    } catch (_) {
      seenNonces.delete(nonceKey);
      return null;
    }
    if (
      !message ||
      message.type !== "PAIR_REQUEST" ||
      typeof message.pbDeviceId !== "string" ||
      !DEVICE_ID_REGEX.test(message.pbDeviceId) ||
      !message.pbPublicKeyBase64
    ) {
      seenNonces.delete(nonceKey);
      return null;
    }

    const sigInput = buildPairReqSigInput(
      message.pbDeviceId,
      paDeviceId,
      envelope.ts,
      envelope.n,
      envelope.iv,
      envelope.ct,
      envelope.tag
    );
    const popOk = await verifyPayload(sigInput, envelope.sig, message.pbPublicKeyBase64);
    if (!popOk) {
      seenNonces.delete(nonceKey);
      return null;
    }
    return { senderId: message.pbDeviceId, message, usedOtpKey: true };
  }

  return {
    setActivePairingContext,
    getActivePairingContext,
    clearPairingContext,
    nextOfferTimestamp,
    processIncomingE2ee,
    processIncomingPairConfirm,
    processIncomingPairRequest,
    _seenNoncesSize: () => seenNonces.size
  };
}

export function createSignalingClient({
  storage,
  mqttConnectFn = null,
  publishTimeoutMs = PUBLISH_TIMEOUT_MS,
  connectTimeoutMs = 8500,
  hiddenRefreshMs = PAGE_HIDDEN_REFRESH_MS,
  nowFn = () => Date.now()
}) {
  const listeners = new Set();
  const connectionListeners = new Set();

  const processor = createEnvelopeProcessor({
    getIdentity: () => storage.getOrCreateIdentity(),
    nowFn
  });

  let activeClient = null;
  let clientGeneration = 0;
  let isListeningWanted = false;
  let isConnected = false;
  let preferredBrokerHint = null;
  let activeBrokerUrl = DEFAULT_BROKER_URL;
  let reconnectTimer = null;
  let rolloverTimer = null;
  let lastSyncedDayBucket = null;
  let backoffMs = 2000;
  let connectPromise = null;
  let cancelPendingConnect = null;
  let hiddenAtMs = null;

  const topicBindings = new Map(); // topic -> { kind: "e2ee", camera } | { kind: "pair_confirm" }
  const subscribedTopics = new Set();

  function setConnected(val) {
    if (isConnected === val) return;
    isConnected = val;
    for (const cb of connectionListeners) {
      try {
        cb(val);
      } catch (_) {}
    }
  }

  function clearTimers() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    if (rolloverTimer) {
      clearInterval(rolloverTimer);
      rolloverTimer = null;
    }
  }

  function ensureRolloverWatcher() {
    if (rolloverTimer) return;
    rolloverTimer = setInterval(() => {
      if (!isListeningWanted || !isConnected) return;
      const currentBucket = dayBucketFor(nowFn());
      if (currentBucket !== lastSyncedDayBucket) {
        logger.i("MQTT", `UTC day bucket rolled over (${lastSyncedDayBucket} -> ${currentBucket}); refreshing v2 topics`);
        refreshSubscriptions().catch(() => {});
      }
    }, ROLLOVER_CHECK_INTERVAL_MS);
    rolloverTimer.unref?.();
  }

  function abortInFlightAndCloseClient() {
    clearTimers();
    clientGeneration += 1;
    const cancel = cancelPendingConnect;
    cancelPendingConnect = null;
    connectPromise = null;
    if (cancel) {
      try {
        cancel();
      } catch (_) {}
    }
    const client = activeClient;
    activeClient = null;
    subscribedTopics.clear();
    setConnected(false);
    if (client) {
      try {
        client.end(true);
      } catch (_) {}
    }
  }

  function scheduleReconnect() {
    if (!isListeningWanted || (isConnected && isClientHealthy(activeClient)) || reconnectTimer) return;
    const wait = backoffMs;
    backoffMs = Math.min(APP_CONFIG.signaling.maxReconnectBackoffMs, backoffMs * 2);
    logger.i("MQTT", `Scheduling reconnect in ${wait}ms...`);
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      if (isListeningWanted && (!isConnected || !isClientHealthy(activeClient))) {
        connectInternal().catch(() => {});
      }
    }, wait);
  }

  async function computeDesiredBindings(nowMs) {
    const desired = new Map();
    const identity = await storage.getOrCreateIdentity();
    const cameras = await storage.listCameras();

    for (const cam of cameras) {
      try {
        const mailboxKey = await derivePairMailboxKey(identity.ecdhPrivateKey, cam.publicKeyBase64);
        const topics = await derivePairedRxTopicsWindow(mailboxKey, identity.deviceId, nowMs);
        for (const t of topics) {
          desired.set(t, { kind: "e2ee", camera: cam });
        }
      } catch (err) {
        logger.w("MQTT", `Failed deriving v2 topics for camera ${cam.deviceId}: ${err.message}`);
      }
    }

    const pairing = processor.getActivePairingContext();
    if (pairing) {
      const pairTopicKey = await derivePairTopicKey(pairing.otp);
      const pbTopic = await derivePairPbRxTopic(pairTopicKey, pairing.expectedPaDeviceId, identity.deviceId);
      desired.set(pbTopic, { kind: "pair_confirm" });
    }
    return desired;
  }

  async function syncSubscriptionsOnClient(client, gen) {
    if (!client || gen !== clientGeneration || !isClientHealthy(client)) return false;
    const nowMs = nowFn();
    const desired = await computeDesiredBindings(nowMs);
    if (gen !== clientGeneration) return false;

    lastSyncedDayBucket = dayBucketFor(nowMs);
    topicBindings.clear();
    for (const [t, b] of desired.entries()) {
      topicBindings.set(t, b);
    }

    const toUnsub = Array.from(subscribedTopics).filter((t) => !desired.has(t));
    const toSub = Array.from(desired.keys()).filter((t) => !subscribedTopics.has(t));

    if (toUnsub.length > 0 && typeof client.unsubscribe === "function") {
      await new Promise((resolve) => {
        let settled = false;
        const done = () => {
          if (!settled) {
            settled = true;
            clearTimeout(timer);
            resolve();
          }
        };
        const timer = setTimeout(done, 4000);
        try {
          client.unsubscribe(toUnsub, done);
        } catch (_) {
          done();
        }
      });
      for (const t of toUnsub) subscribedTopics.delete(t);
    }

    if (toSub.length === 0) return true;

    const ok = await new Promise((resolve) => {
      let settled = false;
      const done = (val) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          resolve(val);
        }
      };
      const timer = setTimeout(() => {
        logger.w("MQTT", `Subscribe timed out after 5000ms (${toSub.length} topics)`);
        done(false);
      }, 5000);
      try {
        client.subscribe(toSub, { qos: 1 }, (err) => {
          if (err) {
            logger.e("MQTT", `Subscribe failed (${toSub.length} topics): ${err.message}`);
            done(false);
          } else {
            for (const t of toSub) subscribedTopics.add(t);
            done(true);
          }
        });
      } catch (err) {
        logger.e("MQTT", `Subscribe threw: ${err.message}`);
        done(false);
      }
    });
    if (ok) {
      logger.i("MQTT", `Synced ${subscribedTopics.size} opaque v2 topic subscriptions (gen=${gen})`);
    }
    return ok;
  }

  async function refreshSubscriptions() {
    if (!activeClient || !isConnected || !isClientHealthy(activeClient)) return false;
    return syncSubscriptionsOnClient(activeClient, clientGeneration);
  }

  async function attemptSingleBrokerConnect(brokerUrl, gen, timeoutMs, connectImpl) {
    const clientId = generateOpaqueClientId();
    logger.i("MQTT", `Connecting to ${brokerUrl} (gen=${gen})`);

    return await new Promise((resolve) => {
      let settled = false;
      let hasEverConnected = false;
      let client = null;
      let timeoutId = null;

      const finish = (ok) => {
        if (!settled) {
          settled = true;
          clearTimeout(timeoutId);
          if (cancelPendingConnect === cancel) {
            cancelPendingConnect = null;
          }
          resolve(ok);
        }
      };

      const cancel = () => {
        if (client) {
          try {
            client.end(true);
          } catch (_) {}
        }
        finish(false);
      };
      cancelPendingConnect = cancel;

      if (!isListeningWanted || gen !== clientGeneration) {
        finish(false);
        return;
      }

      client = connectImpl(brokerUrl, {
        clientId,
        protocolVersion: 4,
        clean: true,
        keepalive: APP_CONFIG.signaling.keepAliveSec,
        reconnectPeriod: 0,
        connectTimeout: Math.max(1000, timeoutMs - 500),
        timerVariant: "native"
      });

      timeoutId = setTimeout(() => {
        if (!settled) {
          if (gen === clientGeneration) {
            logger.w("MQTT", `Connection timeout on ${brokerUrl} (gen=${gen})`);
            setConnected(false);
          }
          try {
            client.end(true);
          } catch (_) {}
          finish(false);
        }
      }, timeoutMs);

      client.on("connect", async () => {
        if (gen !== clientGeneration) {
          try {
            client.end(true);
          } catch (_) {}
          finish(false);
          return;
        }
        hasEverConnected = true;
        backoffMs = 2000;
        activeClient = client;
        activeBrokerUrl = brokerUrl;
        subscribedTopics.clear();

        const subOk = await syncSubscriptionsOnClient(client, gen);
        if (!subOk || gen !== clientGeneration) {
          try {
            client.end(true);
          } catch (_) {}
          if (activeClient === client) activeClient = null;
          setConnected(false);
          finish(false);
          return;
        }

        setConnected(true);
        ensureRolloverWatcher();
        finish(true);
      });

      client.on("message", (topic, payload) => {
        if (gen !== clientGeneration) return;
        const binding = topicBindings.get(topic);
        if (!binding) return;

        const rawBytes =
          typeof payload === "string"
            ? utf8Encode(payload)
            : payload instanceof Uint8Array
              ? payload
              : new Uint8Array(payload);
        if (rawBytes.byteLength > MAX_MQTT_PAYLOAD_BYTES) return;

        const promise =
          binding.kind === "pair_confirm"
            ? processor.processIncomingPairConfirm(rawBytes)
            : processor.processIncomingE2ee(rawBytes, binding.camera);

        promise
          .then((res) => {
            if (!res) return;
            for (const cb of listeners) {
              try {
                cb(res);
              } catch (_) {}
            }
          })
          .catch((err) => {
            logger.e("MQTT", `Message handler error: ${err.message}`);
          });
      });

      const handleDrop = (reason) => {
        if (gen !== clientGeneration) {
          finish(false);
          return;
        }
        if (activeClient === client) {
          activeClient = null;
          subscribedTopics.clear();
        }
        setConnected(false);
        if (!settled) {
          logger.w("MQTT", `Connect failed on ${brokerUrl} (${reason}, gen=${gen})`);
          finish(false);
        } else if (hasEverConnected) {
          logger.w("MQTT", `Disconnected from ${brokerUrl} (${reason}, gen=${gen})`);
          if (isListeningWanted) {
            scheduleReconnect();
          }
        }
      };

      client.on("error", (err) => handleDrop(err?.message || "error"));
      client.on("close", () => handleDrop("close"));
      client.on("offline", () => handleDrop("offline"));
    });
  }

  async function connectInternal(timeoutMs = connectTimeoutMs) {
    if (!isListeningWanted) return false;
    if (isConnected && isClientHealthy(activeClient)) {
      await refreshSubscriptions();
      return true;
    }
    if (activeClient && !isClientHealthy(activeClient)) {
      logger.w("MQTT", "Detected stale/unhealthy MQTT socket; resetting before connect");
      abortInFlightAndCloseClient();
    }
    if (connectPromise) return connectPromise;

    const connectImpl = mqttConnectFn || globalThis.mqtt?.connect;
    if (typeof connectImpl !== "function") {
      throw new Error("Vendored mqtt.min.js client is not loaded");
    }

    const gen = ++clientGeneration;
    const myPromise = (async () => {
      await storage.getOrCreateIdentity();
      if (!isListeningWanted || gen !== clientGeneration) return false;

      if (activeClient) {
        try {
          activeClient.end(true);
        } catch (_) {}
        activeClient = null;
        subscribedTopics.clear();
      }

      const candidates = resolveBrokerOrder(preferredBrokerHint);
      for (const brokerUrl of candidates) {
        if (!isListeningWanted || gen !== clientGeneration) return false;
        const ok = await attemptSingleBrokerConnect(brokerUrl, gen, timeoutMs, connectImpl);
        if (ok) return true;
      }
      return false;
    })();

    connectPromise = myPromise;
    try {
      return await myPromise;
    } finally {
      if (connectPromise === myPromise) {
        connectPromise = null;
      }
    }
  }

  function publishOnce(client, targetTopic, payloadStr) {
    if (!isClientHealthy(client)) {
      return Promise.resolve({ ok: false, timedOut: false, reason: "unhealthy_socket" });
    }
    return new Promise((resolve) => {
      let settled = false;
      const done = (result) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          resolve(result);
        }
      };
      const timer = setTimeout(() => {
        logger.w("MQTT", `Publish timed out after ${publishTimeoutMs}ms; treating socket as dead`);
        done({ ok: false, timedOut: true, reason: "timeout" });
      }, publishTimeoutMs);

      try {
        client.publish(targetTopic, payloadStr, { qos: 1 }, (err) => {
          if (err) {
            logger.w("MQTT", `Publish failed: ${err.message}`);
            done({ ok: false, timedOut: false, reason: err.message || "error" });
          } else {
            done({ ok: true, timedOut: false });
          }
        });
      } catch (err) {
        logger.w("MQTT", `Publish threw: ${err.message}`);
        done({ ok: false, timedOut: false, reason: err.message || "throw" });
      }
    });
  }

  async function publishWithRecovery(targetTopic, payloadStr, label) {
    let connected = await ensureConnected(7000);
    if (!connected) {
      logger.w("MQTT", `Initial connect failed before sending ${label}; forcing fresh reconnect`);
      connected = await forceReconnect(preferredBrokerHint, 5000);
    }
    if (!connected || !activeClient) {
      logger.w("MQTT", `Cannot send ${label}: not connected`);
      return false;
    }

    const first = await publishOnce(activeClient, targetTopic, payloadStr);
    if (first.ok) return true;

    logger.w("MQTT", `Reconnecting MQTT after ${label} publish failure (${first.reason})`);
    const recovered = await forceReconnect(activeBrokerUrl, 5000);
    if (!recovered || !activeClient) return false;
    const retry = await publishOnce(activeClient, targetTopic, payloadStr);
    return retry.ok;
  }

  async function ensureConnected(timeoutMs = 7000) {
    if (isConnected && isClientHealthy(activeClient)) return true;
    isListeningWanted = true;
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    const ok = await connectInternal(timeoutMs);
    if (ok && isConnected && isClientHealthy(activeClient)) return true;
    if (connectPromise) {
      abortInFlightAndCloseClient();
    }
    return false;
  }

  async function forceReconnect(brokerHint = null, timeoutMs = connectTimeoutMs) {
    if (brokerHint) {
      preferredBrokerHint = resolveBrokerUrl(brokerHint);
    }
    abortInFlightAndCloseClient();
    isListeningWanted = true;
    backoffMs = 2000;
    const ok = await connectInternal(timeoutMs);
    if (!ok && isListeningWanted) {
      scheduleReconnect();
    }
    return ok;
  }

  return {
    setActivePairingContext: processor.setActivePairingContext,
    clearPairingContext: processor.clearPairingContext,
    refreshSubscriptions,
    getActiveBrokerUrl: () => activeBrokerUrl,
    getActiveBrokerHost: () => extractBrokerHost(activeBrokerUrl),
    onMessage(cb) {
      listeners.add(cb);
      return () => listeners.delete(cb);
    },
    onConnectionChange(cb) {
      connectionListeners.add(cb);
      return () => connectionListeners.delete(cb);
    },
    isConnected: () => isConnected && isClientHealthy(activeClient),
    async startListening(brokerHint = null, { forceFresh = false } = {}) {
      const explicitUrl = brokerHint ? resolveBrokerUrl(brokerHint) : null;
      const shouldSwitchBroker = explicitUrl !== null && explicitUrl !== activeBrokerUrl;
      if (forceFresh || (shouldSwitchBroker && (activeClient || connectPromise))) {
        abortInFlightAndCloseClient();
      }
      if (explicitUrl) {
        preferredBrokerHint = explicitUrl;
      } else if (!preferredBrokerHint) {
        preferredBrokerHint = DEFAULT_BROKER_URL;
      }
      isListeningWanted = true;
      backoffMs = 2000;
      if (reconnectTimer) {
        clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      const ok = await connectInternal();
      if (!ok && isListeningWanted) {
        scheduleReconnect();
      }
      return ok;
    },
    forceReconnect,
    async stopListening() {
      isListeningWanted = false;
      abortInFlightAndCloseClient();
      logger.i("MQTT", "Stopped MQTT signaling");
    },
    ensureConnected,
    async sendPairedMessage(camera, messageObj, { isOffer = false } = {}) {
      const identity = await storage.getOrCreateIdentity();
      const encKey = await deriveEcdhEncKey(
        identity.ecdhPrivateKey,
        camera.publicKeyBase64,
        identity.deviceId,
        camera.deviceId
      );
      const mailboxKey = await derivePairMailboxKey(identity.ecdhPrivateKey, camera.publicKeyBase64);
      const timestamp = isOffer ? processor.nextOfferTimestamp(camera.deviceId) : nowFn();
      const targetTopic = await derivePairedRxTopic(mailboxKey, camera.deviceId, dayBucketFor(timestamp));
      const envelope = await createE2eeEnvelope({
        senderId: identity.deviceId,
        recipientId: camera.deviceId,
        plaintextJson: JSON.stringify(messageObj),
        encKey,
        ecdsaPrivateKey: identity.ecdsaPrivateKey,
        timestamp
      });
      return publishWithRecovery(targetTopic, JSON.stringify(envelope), messageObj.type);
    },
    async sendPairRequest(paDeviceId, otp, messageObj) {
      const identity = await storage.getOrCreateIdentity();
      const otpReqKey = await deriveOtpReqKey(otp);
      const pairTopicKey = await derivePairTopicKey(otp);
      const targetTopic = await derivePairPaRxTopic(pairTopicKey, paDeviceId);
      const envelope = await createPairRequestEnvelope({
        pbDeviceId: identity.deviceId,
        paDeviceId,
        plaintextJson: JSON.stringify(messageObj),
        otpReqKey,
        ecdsaPrivateKey: identity.ecdsaPrivateKey,
        timestamp: nowFn()
      });
      return publishWithRecovery(targetTopic, JSON.stringify(envelope), "PAIR_REQUEST");
    },
    handleNetworkOnline() {
      if (isListeningWanted && (!isConnected || !isClientHealthy(activeClient))) {
        backoffMs = 2000;
        forceReconnect().catch(() => {});
      }
    },
    handlePageHidden() {
      hiddenAtMs = nowFn();
    },
    handlePageVisible({ resumeIfWanted = false } = {}) {
      const hiddenDur = hiddenAtMs !== null ? Math.max(0, nowFn() - hiddenAtMs) : 0;
      hiddenAtMs = null;
      if (resumeIfWanted) {
        isListeningWanted = true;
      }
      if (!isListeningWanted) return;
      if (!isConnected || !isClientHealthy(activeClient) || hiddenDur >= hiddenRefreshMs) {
        logger.i("MQTT", `Refreshing MQTT connection on page visible (hidden=${hiddenDur}ms, connected=${isConnected})`);
        forceReconnect().catch(() => {});
      }
    }
  };
}
