import test from "node:test";
import assert from "node:assert/strict";
import {
  base64Decode,
  base64Encode,
  base64UrlDecode,
  base64UrlEncode,
  buildE2eeAad,
  computePublicKeyHash,
  constantTimeEquals,
  createE2eeEnvelope,
  createPairConfirmEnvelope,
  createPairRequestEnvelope,
  dayBucketFor,
  decryptAesGcm,
  derToP1363,
  deriveEcdhEncKey,
  deriveOtpConfirmKey,
  deriveOtpReqKey,
  derivePairedRxTopic,
  derivePairedRxTopicsWindow,
  derivePairMailboxKey,
  derivePairPaRxTopic,
  derivePairPbRxTopic,
  derivePairTopicKey,
  encryptAesGcm,
  evictPeerKey,
  formatOpaqueTopic,
  generateIdentityKeyPair,
  generateOpaqueClientId,
  generateSessionId,
  hkdfSha256,
  p1363ToDer,
  PK_HASH_REGEX,
  PROTOCOL_VERSION,
  SESSION_ID_REGEX,
  signPayload,
  utf8Decode,
  verifyPayload
} from "../src/crypto.js";

test("identity keypair creates non-extractable ECDSA and ECDH handles and SPKI public key", async () => {
  const kp = await generateIdentityKeyPair();
  assert.equal(kp.ecdsaPrivateKey.extractable, false);
  assert.equal(kp.ecdhPrivateKey.extractable, false);
  assert.ok(kp.publicKeySpkiBase64.length > 40);
  assert.equal("privateKeyPkcs8" in kp, false);
});

test("RFC 5869 HKDF-SHA256 matches test vector and separates OTP req/confirm/topic keys", async () => {
  // RFC 5869 Appendix A.1 (SHA-256 basic test case)
  const ikm = new Uint8Array(22).fill(0x0b);
  const salt = Uint8Array.from([0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c]);
  const info = Uint8Array.from([0xf0, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9]);
  const okm = await hkdfSha256(ikm, salt, info, 42);
  const hex = Array.from(okm, (b) => b.toString(16).padStart(2, "0")).join("");
  assert.equal(
    hex,
    "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
  );

  // Empty salt uses 32 zero bytes (matches explicit 32 zero bytes)
  const emptySaltOut = await hkdfSha256(ikm, new Uint8Array(0), info, 32);
  const zeroSaltOut = await hkdfSha256(ikm, new Uint8Array(32), info, 32);
  assert.deepEqual(emptySaltOut, zeroSaltOut);

  // OTP key separation
  const otp = "a".repeat(32);
  const reqKey = await deriveOtpReqKey(otp);
  const confirmKey = await deriveOtpConfirmKey(otp);
  const topicKey = await derivePairTopicKey(otp);
  assert.equal(reqKey.length, 32);
  assert.equal(confirmKey.length, 32);
  assert.equal(topicKey.length, 32);
  assert.notDeepEqual(reqKey, confirmKey);
  assert.notDeepEqual(reqKey, topicKey);
  assert.notDeepEqual(confirmKey, topicKey);
});

test("directional ECDH keys match peers per direction and differ across reverse direction", async () => {
  const a = await generateIdentityKeyPair();
  const b = await generateIdentityKeyPair();
  const kAB_fromA = await deriveEcdhEncKey(a.ecdhPrivateKey, b.publicKeySpkiBase64, "pa-1", "pb-1");
  const kAB_fromB = await deriveEcdhEncKey(b.ecdhPrivateKey, a.publicKeySpkiBase64, "pa-1", "pb-1");
  const kBA_fromB = await deriveEcdhEncKey(b.ecdhPrivateKey, a.publicKeySpkiBase64, "pb-1", "pa-1");
  assert.deepEqual(kAB_fromA, kAB_fromB);
  assert.notDeepEqual(kAB_fromA, kBA_fromB);

  const mbA = await derivePairMailboxKey(a.ecdhPrivateKey, b.publicKeySpkiBase64);
  const mbB = await derivePairMailboxKey(b.ecdhPrivateKey, a.publicKeySpkiBase64);
  assert.deepEqual(mbA, mbB);
  assert.notDeepEqual(mbA, kAB_fromA);

  // Defensive copy: mutating returned derived key must not corrupt cache
  const snapshot = new Uint8Array(kAB_fromA);
  kAB_fromA[0] ^= 0xff;
  const kAB_fromCache = await deriveEcdhEncKey(a.ecdhPrivateKey, b.publicKeySpkiBase64, "pa-1", "pb-1");
  assert.deepEqual(kAB_fromCache, snapshot);

  evictPeerKey(b.publicKeySpkiBase64, a.ecdhPrivateKey);
  const kAB_afterEvict = await deriveEcdhEncKey(a.ecdhPrivateKey, b.publicKeySpkiBase64, "pa-1", "pb-1");
  assert.deepEqual(kAB_afterEvict, snapshot);
});

test("pkHash, constantTimeEquals, opaque topics, clientId, and sessionId follow Protocol v2 specs", async () => {
  const kp = await generateIdentityKeyPair();
  const h = await computePublicKeyHash(kp.publicKeySpkiBase64);
  assert.match(h, PK_HASH_REGEX);
  assert.equal(h.length, 22);
  assert.equal(constantTimeEquals(h, h), true);
  assert.equal(constantTimeEquals(h, h.slice(0, 21) + (h[21] === "a" ? "b" : "a")), false);
  assert.equal(constantTimeEquals("abc", "abcd"), false);

  assert.match(generateOpaqueClientId(), /^c-[0-9a-f]{16}$/);
  assert.match(generateSessionId(), SESSION_ID_REGEX);

  const mac = new Uint8Array(32).map((_, i) => i);
  const formatted = formatOpaqueTopic(mac);
  assert.match(formatted, /^[0-9a-f]{2}\/[0-9a-f]{30}$/);
  assert.equal(formatted.includes("cammonitor"), false);

  const topicKey = await derivePairTopicKey("0123456789abcdef0123456789abcdef");
  const paTopic = await derivePairPaRxTopic(topicKey, "pa-1");
  const pbTopic = await derivePairPbRxTopic(topicKey, "pa-1", "pb-1");
  assert.match(paTopic, /^[0-9a-f]{2}\/[0-9a-f]{30}$/);
  assert.match(pbTopic, /^[0-9a-f]{2}\/[0-9a-f]{30}$/);
  assert.notEqual(paTopic, pbTopic);

  const mailboxKey = new Uint8Array(32).fill(9);
  const nowMs = 1_764_000_000_000;
  const win = await derivePairedRxTopicsWindow(mailboxKey, "pb-1", nowMs);
  assert.equal(win.length, 3);
  assert.equal(new Set(win).size, 3);
  assert.equal(win[1], await derivePairedRxTopic(mailboxKey, "pb-1", dayBucketFor(nowMs)));
});

test("AES-256-GCM enforces AAD binding, 12-byte IV, 16-byte tag, and tamper detection", async () => {
  const key = new Uint8Array(32).map((_, i) => (i + 5) & 0xff);
  const plain = "CamMonitor SDP + ICE 繁體中文 日本語";
  const aad = buildE2eeAad("pa-1", "pb-1", 1700000000000, "a".repeat(32));
  const { ciphertext, iv, tag } = await encryptAesGcm(plain, key, aad);
  assert.equal(base64Decode(iv).length, 12);
  assert.equal(base64Decode(tag).length, 16);

  const decrypted = utf8Decode(await decryptAesGcm(ciphertext, iv, tag, key, aad));
  assert.equal(decrypted, plain);

  // Wrong AAD must reject
  await assert.rejects(() => decryptAesGcm(ciphertext, iv, tag, key, aad + "|tamper"));
  // Missing AAD must reject
  await assert.rejects(() => decryptAesGcm(ciphertext, iv, tag, key, null));

  // Flip 1 bit in tag -> must fail
  const badTag = base64Decode(tag);
  badTag[0] ^= 0x01;
  await assert.rejects(() => decryptAesGcm(ciphertext, iv, base64Encode(badTag), key, aad));

  // Non-12B IV or non-16B tag must reject
  await assert.rejects(() => decryptAesGcm(ciphertext, base64Encode(new Uint8Array(16)), tag, key, aad));
  await assert.rejects(() => decryptAesGcm(ciphertext, iv, base64Encode(new Uint8Array(12)), key, aad));
});

test("v2 envelopes omit outer senderId and recipientId metadata", async () => {
  const a = await generateIdentityKeyPair();
  const key = new Uint8Array(32).fill(3);
  const e2ee = await createE2eeEnvelope({
    senderId: "pa-1",
    recipientId: "pb-1",
    plaintextJson: '{"type":"ANSWER"}',
    encKey: key,
    ecdsaPrivateKey: a.ecdsaPrivateKey,
    timestamp: 1_764_000_000_000
  });
  const req = await createPairRequestEnvelope({
    pbDeviceId: "pb-1",
    paDeviceId: "pa-1",
    plaintextJson: '{"type":"PAIR_REQUEST"}',
    otpReqKey: key,
    ecdsaPrivateKey: a.ecdsaPrivateKey,
    timestamp: 1_764_000_000_000
  });
  const confirm = await createPairConfirmEnvelope({
    paDeviceId: "pa-1",
    pbDeviceId: "pb-1",
    plaintextJson: '{"type":"PAIR_CONFIRM"}',
    otpConfirmKey: key,
    ecdsaPrivateKey: a.ecdsaPrivateKey,
    timestamp: 1_764_000_000_000
  });
  for (const env of [e2ee, req, confirm]) {
    assert.equal(env.v, PROTOCOL_VERSION);
    assert.equal("senderId" in env, false);
    assert.equal("recipientId" in env, false);
    assert.deepEqual(Object.keys(env).sort(), ["ct", "iv", "n", "sig", "tag", "ts", "v"]);
  }
});

test("p1363ToDer and derToP1363 handle 0x80 high-bit padding, leading zeros, and <32-byte integers", () => {
  const r = new Uint8Array(32);
  r[0] = 0x80;
  r[31] = 0x01;
  const s = new Uint8Array(32);
  s[2] = 0x7f;

  const p1363 = new Uint8Array(64);
  p1363.set(r, 0);
  p1363.set(s, 32);

  const der = p1363ToDer(p1363);
  assert.equal(der[0], 0x30);
  const roundTrip = derToP1363(der);
  assert.deepEqual(roundTrip, p1363);
});

test("derToP1363 rejects malformed, negative, non-minimal, and trailing-byte encodings", () => {
  const valid = p1363ToDer(new Uint8Array(64).fill(1));
  const withTrailing = new Uint8Array(valid.length + 1);
  withTrailing.set(valid);
  withTrailing[valid.length] = 0x00;
  assert.throws(() => derToP1363(withTrailing));
  assert.throws(() => derToP1363(new Uint8Array([0x30, 0x06, 0x02, 0x01, 0x80, 0x02, 0x01, 0x01])));
  assert.throws(() => derToP1363(new Uint8Array([0x30, 0x07, 0x02, 0x02, 0x00, 0x01, 0x02, 0x01, 0x01])));
});

test("ECDSA signPayload and verifyPayload succeed over 50 random signatures and reject tampering", async () => {
  const kp = await generateIdentityKeyPair();
  for (let i = 0; i < 50; i++) {
    const msg = `envelope-${i}-${Math.random()}`;
    const sig = await signPayload(msg, kp.ecdsaPrivateKey);
    assert.equal(await verifyPayload(msg, sig, kp.publicKeySpkiBase64), true);
    assert.equal(await verifyPayload(msg + "!", sig, kp.publicKeySpkiBase64), false);
  }
});

test("base64url encode/decode omits padding and restores arbitrary UTF-8", () => {
  const bytes = new TextEncoder().encode("CamMonitor #pair=測試🎉");
  const enc = base64UrlEncode(bytes);
  assert.equal(enc.includes("="), false);
  assert.deepEqual(base64UrlDecode(enc), bytes);
});
