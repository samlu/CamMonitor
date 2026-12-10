const encoder = new TextEncoder();
const decoder = new TextDecoder();

export const PROTOCOL_VERSION = 2;
export const GCM_IV_BYTES = 12;
export const GCM_TAG_BYTES = 16;
export const OTP_MIN_LENGTH = 32;
export const PK_HASH_BYTES = 16;
export const DAY_BUCKET_MS = 86_400_000;

export const NONCE_HEX_REGEX = /^[0-9a-f]{32}$/;
export const PK_HASH_REGEX = /^[A-Za-z0-9_-]{22}$/;
export const SESSION_ID_REGEX = /^[0-9a-f]{16,64}$/;
export const DEVICE_ID_REGEX = /^[A-Za-z0-9._-]{1,64}$/;

export const OTP_SALT = encoder.encode("CamMonitor-v2-OTP-Salt");
export const OTP_REQ_INFO = encoder.encode("CamMonitor-v2-OTP-Req");
export const OTP_CONFIRM_INFO = encoder.encode("CamMonitor-v2-OTP-Confirm");
export const OTP_TOPIC_INFO = encoder.encode("CamMonitor-v2-Pair-Topic");

export const ECDH_SALT = encoder.encode("CamMonitor-v2-ECDH-Salt");
export const ECDH_TOPIC_INFO = encoder.encode("CamMonitor-v2-Topic-Key");
export const ECDH_E2EE_INFO_PREFIX = "CamMonitor-v2-E2EE|";

function subtle() {
  const s = globalThis.crypto?.subtle;
  if (!s) {
    throw new Error("WebCrypto SubtleCrypto is unavailable (HTTPS or localhost required)");
  }
  return s;
}

export function utf8Encode(str) {
  return encoder.encode(String(str));
}

export function utf8Decode(bytes) {
  return decoder.decode(bytes);
}

export function base64Encode(bytes) {
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let bin = "";
  const chunkSize = 0x8000;
  for (let i = 0; i < u8.length; i += chunkSize) {
    bin += String.fromCharCode(...u8.subarray(i, i + chunkSize));
  }
  return btoa(bin);
}

export function base64Decode(b64) {
  const normalized = String(b64).trim();
  const bin = atob(normalized);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) {
    out[i] = bin.charCodeAt(i);
  }
  return out;
}

export function base64UrlEncode(bytes) {
  return base64Encode(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function base64UrlDecode(b64Url) {
  let s = String(b64Url).trim().replace(/-/g, "+").replace(/_/g, "/");
  const mod = s.length % 4;
  if (mod === 2) s += "==";
  else if (mod === 3) s += "=";
  else if (mod === 1) throw new Error("Invalid base64url length");
  return base64Decode(s);
}

export function randomBytes(len) {
  const buf = new Uint8Array(len);
  globalThis.crypto.getRandomValues(buf);
  return buf;
}

export function randomHex(byteLen = 16) {
  const bytes = randomBytes(byteLen);
  let hex = "";
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, "0");
  }
  return hex;
}

export function generateOpaqueClientId() {
  return `c-${randomHex(8)}`;
}

export function generateSessionId() {
  return randomHex(8);
}

export function randomUuid() {
  if (typeof globalThis.crypto?.randomUUID === "function") {
    return globalThis.crypto.randomUUID();
  }
  const b = randomBytes(16);
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  const h = Array.from(b, (v) => v.toString(16).padStart(2, "0")).join("");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

export function constantTimeEquals(a, b) {
  const aBytes = encoder.encode(String(a));
  const bBytes = encoder.encode(String(b));
  if (aBytes.length !== bBytes.length) return false;
  let diff = 0;
  for (let i = 0; i < aBytes.length; i++) {
    diff |= aBytes[i] ^ bBytes[i];
  }
  return diff === 0;
}

export async function computePublicKeyHash(publicKeyBase64) {
  const spkiBytes = base64Decode(publicKeyBase64);
  const digest = new Uint8Array(await subtle().digest("SHA-256", spkiBytes));
  return base64UrlEncode(digest.subarray(0, PK_HASH_BYTES));
}

/**
 * Generates an EC NIST P-256 identity keypair once, imports non-extractable ECDSA (sign)
 * and ECDH (deriveBits) handles, and zeroes out the raw PKCS#8 export immediately.
 * `keepPkcs8` is reserved strictly for automated interop test harnesses and never persisted.
 */
export async function generateIdentityKeyPair({ keepPkcs8 = false } = {}) {
  const kp = await subtle().generateKey(
    { name: "ECDH", namedCurve: "P-256" },
    true,
    ["deriveBits"]
  );
  const spkiBuf = await subtle().exportKey("spki", kp.publicKey);
  const pkcs8Buf = await subtle().exportKey("pkcs8", kp.privateKey);
  const pkcs8Bytes = new Uint8Array(pkcs8Buf);
  const { ecdsaPrivateKey, ecdhPrivateKey } = await importPrivateKeysFromPkcs8(pkcs8Bytes);
  const publicKeySpkiBase64 = base64Encode(new Uint8Array(spkiBuf));
  if (!keepPkcs8) {
    pkcs8Bytes.fill(0);
    return { ecdsaPrivateKey, ecdhPrivateKey, publicKeySpkiBase64 };
  }
  return {
    ecdsaPrivateKey,
    ecdhPrivateKey,
    publicKeySpkiBase64,
    privateKeyPkcs8: pkcs8Bytes.buffer.slice(0)
  };
}

export async function importPrivateKeysFromPkcs8(pkcs8Input) {
  const bytes = pkcs8Input instanceof Uint8Array ? pkcs8Input : new Uint8Array(pkcs8Input);
  const ecdsaPrivateKey = await subtle().importKey(
    "pkcs8",
    bytes,
    { name: "ECDSA", namedCurve: "P-256" },
    false,
    ["sign"]
  );
  const ecdhPrivateKey = await subtle().importKey(
    "pkcs8",
    bytes,
    { name: "ECDH", namedCurve: "P-256" },
    false,
    ["deriveBits"]
  );
  return { ecdsaPrivateKey, ecdhPrivateKey };
}

const MAX_PUBKEY_CACHE_SIZE = 32;
const publicKeyCache = new Map();

export async function importPublicKeySpki(base64Str, algorithm) {
  const cacheKey = `${algorithm}|${base64Str}`;
  const cached = publicKeyCache.get(cacheKey);
  if (cached) return cached;

  const spkiBytes = base64Decode(base64Str);
  let key;
  if (algorithm === "ECDSA") {
    key = await subtle().importKey(
      "spki",
      spkiBytes,
      { name: "ECDSA", namedCurve: "P-256" },
      true,
      ["verify"]
    );
  } else if (algorithm === "ECDH") {
    key = await subtle().importKey(
      "spki",
      spkiBytes,
      { name: "ECDH", namedCurve: "P-256" },
      true,
      []
    );
  } else {
    throw new Error(`Unsupported algorithm: ${algorithm}`);
  }
  if (publicKeyCache.size >= MAX_PUBKEY_CACHE_SIZE) {
    publicKeyCache.clear();
  }
  publicKeyCache.set(cacheKey, key);
  return key;
}

/**
 * Standard RFC 5869 HKDF-SHA256 (Extract + Expand) backed by native WebCrypto HKDF.
 * When `saltInput` is empty, uses 32 zero bytes per RFC 5869 §2.2.
 */
export async function hkdfSha256(secretBytes, saltInput, infoInput, length = 32) {
  const ikm = secretBytes instanceof Uint8Array ? secretBytes : new Uint8Array(secretBytes);
  const rawSalt =
    saltInput == null
      ? new Uint8Array(0)
      : typeof saltInput === "string"
        ? encoder.encode(saltInput)
        : new Uint8Array(saltInput);
  const actualSalt = rawSalt.length > 0 ? rawSalt : new Uint8Array(32);
  const info =
    typeof infoInput === "string" ? encoder.encode(infoInput) : new Uint8Array(infoInput);

  const baseKey = await subtle().importKey("raw", ikm, "HKDF", false, ["deriveBits"]);
  const bits = await subtle().deriveBits(
    {
      name: "HKDF",
      hash: "SHA-256",
      salt: actualSalt,
      info
    },
    baseKey,
    length * 8
  );
  return new Uint8Array(bits);
}

export async function hmacSha256(keyBytes, dataInput) {
  const keyRaw = keyBytes instanceof Uint8Array ? keyBytes : new Uint8Array(keyBytes);
  const data = typeof dataInput === "string" ? encoder.encode(dataInput) : new Uint8Array(dataInput);
  const hmacKey = await subtle().importKey(
    "raw",
    keyRaw,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  return new Uint8Array(await subtle().sign("HMAC", hmacKey, data));
}

// --------------------------------------------------------- Protocol v2 Key Helpers

export async function deriveOtpReqKey(otpString) {
  return hkdfSha256(encoder.encode(otpString), OTP_SALT, OTP_REQ_INFO, 32);
}

export async function deriveOtpConfirmKey(otpString) {
  return hkdfSha256(encoder.encode(otpString), OTP_SALT, OTP_CONFIRM_INFO, 32);
}

export async function derivePairTopicKey(otpString) {
  return hkdfSha256(encoder.encode(otpString), OTP_SALT, OTP_TOPIC_INFO, 32);
}

const ecdhSecretCache = new WeakMap();
const ecdhDerivedKeyCache = new WeakMap();

async function deriveEcdhSharedBits(ecdhPrivateKey, remotePublicKeyBase64) {
  let perPriv = ecdhSecretCache.get(ecdhPrivateKey);
  if (!perPriv) {
    perPriv = new Map();
    ecdhSecretCache.set(ecdhPrivateKey, perPriv);
  }
  const cached = perPriv.get(remotePublicKeyBase64);
  if (cached) return cached;

  const remotePub = await importPublicKeySpki(remotePublicKeyBase64, "ECDH");
  const sharedBits = new Uint8Array(
    await subtle().deriveBits({ name: "ECDH", public: remotePub }, ecdhPrivateKey, 256)
  );
  if (perPriv.size >= 64) {
    perPriv.clear();
  }
  perPriv.set(remotePublicKeyBase64, sharedBits);
  return sharedBits;
}

function getDerivedKeyMap(ecdhPrivateKey) {
  let perPriv = ecdhDerivedKeyCache.get(ecdhPrivateKey);
  if (!perPriv) {
    perPriv = new Map();
    ecdhDerivedKeyCache.set(ecdhPrivateKey, perPriv);
  }
  return perPriv;
}

export async function deriveEcdhEncKey(ecdhPrivateKey, remotePublicKeyBase64, senderId, recipientId) {
  const perPriv = getDerivedKeyMap(ecdhPrivateKey);
  const cacheKey = `enc|${remotePublicKeyBase64}|${senderId}|${recipientId}`;
  const cached = perPriv.get(cacheKey);
  if (cached) return new Uint8Array(cached);

  const sharedBits = await deriveEcdhSharedBits(ecdhPrivateKey, remotePublicKeyBase64);
  const info = `${ECDH_E2EE_INFO_PREFIX}${senderId}|${recipientId}`;
  const derived = await hkdfSha256(sharedBits, ECDH_SALT, info, 32);
  if (perPriv.size >= 128) {
    perPriv.clear();
  }
  perPriv.set(cacheKey, new Uint8Array(derived));
  return derived;
}

export async function derivePairMailboxKey(ecdhPrivateKey, remotePublicKeyBase64) {
  const perPriv = getDerivedKeyMap(ecdhPrivateKey);
  const cacheKey = `mb|${remotePublicKeyBase64}`;
  const cached = perPriv.get(cacheKey);
  if (cached) return new Uint8Array(cached);

  const sharedBits = await deriveEcdhSharedBits(ecdhPrivateKey, remotePublicKeyBase64);
  const derived = await hkdfSha256(sharedBits, ECDH_SALT, ECDH_TOPIC_INFO, 32);
  if (perPriv.size >= 128) {
    perPriv.clear();
  }
  perPriv.set(cacheKey, new Uint8Array(derived));
  return derived;
}

export function evictPeerKey(remotePublicKeyBase64, ecdhPrivateKey = null) {
  publicKeyCache.delete(`ECDSA|${remotePublicKeyBase64}`);
  publicKeyCache.delete(`ECDH|${remotePublicKeyBase64}`);
  if (ecdhPrivateKey) {
    ecdhSecretCache.get(ecdhPrivateKey)?.delete(remotePublicKeyBase64);
    const derivedMap = ecdhDerivedKeyCache.get(ecdhPrivateKey);
    if (derivedMap) {
      for (const k of derivedMap.keys()) {
        if (k.startsWith(`enc|${remotePublicKeyBase64}|`) || k === `mb|${remotePublicKeyBase64}`) {
          derivedMap.delete(k);
        }
      }
    }
  }
}

// --------------------------------------------------------- Opaque Topics

export function dayBucketFor(epochMs) {
  return Math.floor(Number(epochMs) / DAY_BUCKET_MS);
}

export function formatOpaqueTopic(macBytes) {
  const u8 = macBytes instanceof Uint8Array ? macBytes : new Uint8Array(macBytes);
  if (u8.length < 16) throw new Error("MAC output must be at least 16 bytes");
  let hex = "";
  for (let i = 0; i < 16; i++) {
    hex += u8[i].toString(16).padStart(2, "0");
  }
  return `${hex.slice(0, 2)}/${hex.slice(2, 32)}`;
}

export async function derivePairPaRxTopic(pairTopicKey, paDeviceId) {
  const mac = await hmacSha256(pairTopicKey, `pa-rx|${paDeviceId}`);
  return formatOpaqueTopic(mac);
}

export async function derivePairPbRxTopic(pairTopicKey, paDeviceId, pbDeviceId) {
  const mac = await hmacSha256(pairTopicKey, `pb-rx|${paDeviceId}|${pbDeviceId}`);
  return formatOpaqueTopic(mac);
}

export async function derivePairedRxTopic(mailboxKey, recipientId, dayBucket) {
  const mac = await hmacSha256(mailboxKey, `rx|${recipientId}|${dayBucket}`);
  return formatOpaqueTopic(mac);
}

export async function derivePairedRxTopicsWindow(mailboxKey, recipientId, nowMs) {
  const current = dayBucketFor(nowMs);
  return Promise.all([
    derivePairedRxTopic(mailboxKey, recipientId, current - 1),
    derivePairedRxTopic(mailboxKey, recipientId, current),
    derivePairedRxTopic(mailboxKey, recipientId, current + 1)
  ]);
}

// --------------------------------------------------------- AES-256-GCM with AAD

export async function encryptAesGcm(plaintextInput, keyBytes, aadInput = null) {
  const plaintext =
    typeof plaintextInput === "string"
      ? encoder.encode(plaintextInput)
      : new Uint8Array(plaintextInput);
  const iv = randomBytes(GCM_IV_BYTES);
  const aesKey = await subtle().importKey("raw", keyBytes, { name: "AES-GCM" }, false, ["encrypt"]);
  const alg = { name: "AES-GCM", iv, tagLength: 128 };
  if (aadInput != null) {
    const aad = typeof aadInput === "string" ? encoder.encode(aadInput) : new Uint8Array(aadInput);
    if (aad.length > 0) alg.additionalData = aad;
  }
  const cipherWithTag = new Uint8Array(await subtle().encrypt(alg, aesKey, plaintext));
  const splitIdx = cipherWithTag.length - GCM_TAG_BYTES;
  const ciphertext = cipherWithTag.subarray(0, splitIdx);
  const tag = cipherWithTag.subarray(splitIdx);
  return {
    ciphertext: base64Encode(ciphertext),
    iv: base64Encode(iv),
    tag: base64Encode(tag)
  };
}

export async function decryptAesGcm(ciphertextB64, ivB64, tagB64, keyBytes, aadInput = null) {
  const ciphertext = base64Decode(ciphertextB64);
  const iv = base64Decode(ivB64);
  const tag = base64Decode(tagB64);
  if (iv.length !== GCM_IV_BYTES || tag.length !== GCM_TAG_BYTES) {
    throw new Error("Invalid AES-GCM IV or tag length");
  }
  const combined = new Uint8Array(ciphertext.length + tag.length);
  combined.set(ciphertext, 0);
  combined.set(tag, ciphertext.length);

  const aesKey = await subtle().importKey("raw", keyBytes, { name: "AES-GCM" }, false, ["decrypt"]);
  const alg = { name: "AES-GCM", iv, tagLength: 128 };
  if (aadInput != null) {
    const aad = typeof aadInput === "string" ? encoder.encode(aadInput) : new Uint8Array(aadInput);
    if (aad.length > 0) alg.additionalData = aad;
  }
  const plainBuf = await subtle().decrypt(alg, aesKey, combined);
  return new Uint8Array(plainBuf);
}

// --------------------------------------------------------- ECDSA DER <-> P1363

function encodeDerInteger(raw32) {
  let i = 0;
  while (i < raw32.length - 1 && raw32[i] === 0) {
    i++;
  }
  const needsZeroPad = (raw32[i] & 0x80) !== 0;
  const bodyLen = raw32.length - i + (needsZeroPad ? 1 : 0);
  const out = new Uint8Array(2 + bodyLen);
  out[0] = 0x02;
  out[1] = bodyLen;
  let pos = 2;
  if (needsZeroPad) {
    out[pos++] = 0x00;
  }
  out.set(raw32.subarray(i), pos);
  return out;
}

export function p1363ToDer(p1363Bytes) {
  const sig = p1363Bytes instanceof Uint8Array ? p1363Bytes : new Uint8Array(p1363Bytes);
  if (sig.length !== 64) {
    throw new Error(`Expected 64-byte P-256 IEEE P1363 signature, got ${sig.length}`);
  }
  const rDer = encodeDerInteger(sig.subarray(0, 32));
  const sDer = encodeDerInteger(sig.subarray(32, 64));
  const seqLen = rDer.length + sDer.length;
  const header = seqLen < 128 ? new Uint8Array([0x30, seqLen]) : new Uint8Array([0x30, 0x81, seqLen]);
  const out = new Uint8Array(header.length + seqLen);
  out.set(header, 0);
  out.set(rDer, header.length);
  out.set(sDer, header.length + rDer.length);
  return out;
}

function readDerInteger(der, offset) {
  if (offset + 2 > der.length || der[offset] !== 0x02) {
    throw new Error("Invalid ASN.1 INTEGER tag");
  }
  const len = der[offset + 1];
  const valStart = offset + 2;
  const valEnd = valStart + len;
  if (len === 0 || (len & 0x80) !== 0 || valEnd > der.length) {
    throw new Error("Invalid ASN.1 INTEGER length");
  }
  if ((der[valStart] & 0x80) !== 0) {
    throw new Error("Negative ASN.1 INTEGER");
  }
  if (len > 1 && der[valStart] === 0x00 && (der[valStart + 1] & 0x80) === 0) {
    throw new Error("Non-minimal ASN.1 INTEGER leading zero");
  }
  let sliceStart = valStart;
  if (der[sliceStart] === 0x00) {
    sliceStart += 1;
  }
  const magnitude = der.subarray(sliceStart, valEnd);
  if (magnitude.length > 32) {
    throw new Error("ASN.1 INTEGER exceeds 32 bytes for P-256");
  }
  const out = new Uint8Array(32);
  out.set(magnitude, 32 - magnitude.length);
  return { value: out, nextOffset: valEnd };
}

export function derToP1363(derBytes) {
  const der = derBytes instanceof Uint8Array ? derBytes : new Uint8Array(derBytes);
  if (der.length < 8 || der[0] !== 0x30) {
    throw new Error("Invalid ASN.1 DER SEQUENCE");
  }
  let seqLen = der[1];
  let pos = 2;
  if ((seqLen & 0x80) !== 0) {
    const lenBytes = seqLen & 0x7f;
    if (lenBytes !== 1 || der.length < 3) {
      throw new Error("Invalid ASN.1 DER SEQUENCE length");
    }
    seqLen = der[2];
    pos = 3;
  }
  if (pos + seqLen !== der.length) {
    throw new Error("ASN.1 DER SEQUENCE length mismatch or trailing bytes");
  }
  const r = readDerInteger(der, pos);
  const s = readDerInteger(der, r.nextOffset);
  if (s.nextOffset !== der.length) {
    throw new Error("Trailing bytes after ECDSA s component");
  }
  const out = new Uint8Array(64);
  out.set(r.value, 0);
  out.set(s.value, 32);
  return out;
}

// --------------------------------------------------------- Canonical AAD & Signatures

export function buildE2eeAad(senderId, recipientId, ts, nonce) {
  return `cm2|e2ee|${senderId}|${recipientId}|${ts}|${nonce}`;
}

export function buildE2eeSigInput(senderId, recipientId, ts, nonce, iv, ct, tag) {
  return `cm2|e2ee|${senderId}|${recipientId}|${ts}|${nonce}|${iv}|${ct}|${tag}`;
}

export function buildPairReqAad(paDeviceId, ts, nonce) {
  return `cm2|pair-req|${paDeviceId}|${ts}|${nonce}`;
}

export function buildPairReqSigInput(pbDeviceId, paDeviceId, ts, nonce, iv, ct, tag) {
  return `cm2|pair-req|${pbDeviceId}|${paDeviceId}|${ts}|${nonce}|${iv}|${ct}|${tag}`;
}

export function buildPairConfirmAad(paDeviceId, pbDeviceId, ts, nonce) {
  return `cm2|pair-confirm|${paDeviceId}|${pbDeviceId}|${ts}|${nonce}`;
}

export function buildPairConfirmSigInput(paDeviceId, pbDeviceId, ts, nonce, iv, ct, tag) {
  return `cm2|pair-confirm|${paDeviceId}|${pbDeviceId}|${ts}|${nonce}|${iv}|${ct}|${tag}`;
}

export async function signPayload(payloadStr, ecdsaPrivateKey) {
  const p1363Buf = await subtle().sign(
    { name: "ECDSA", hash: "SHA-256" },
    ecdsaPrivateKey,
    encoder.encode(payloadStr)
  );
  return base64Encode(p1363ToDer(new Uint8Array(p1363Buf)));
}

export async function verifyPayload(payloadStr, signatureB64, publicKeyBase64) {
  try {
    const pubKey = await importPublicKeySpki(publicKeyBase64, "ECDSA");
    const derBytes = base64Decode(signatureB64);
    const p1363 = derToP1363(derBytes);
    return await subtle().verify(
      { name: "ECDSA", hash: "SHA-256" },
      pubKey,
      p1363,
      encoder.encode(payloadStr)
    );
  } catch (_) {
    return false;
  }
}

export async function createE2eeEnvelope({
  senderId,
  recipientId,
  plaintextJson,
  encKey,
  ecdsaPrivateKey,
  timestamp = Date.now()
}) {
  const nonce = randomHex(16);
  const aad = buildE2eeAad(senderId, recipientId, timestamp, nonce);
  const { ciphertext, iv, tag } = await encryptAesGcm(plaintextJson, encKey, aad);
  const sigInput = buildE2eeSigInput(senderId, recipientId, timestamp, nonce, iv, ciphertext, tag);
  const sig = await signPayload(sigInput, ecdsaPrivateKey);
  return {
    v: PROTOCOL_VERSION,
    ts: timestamp,
    n: nonce,
    iv,
    ct: ciphertext,
    tag,
    sig
  };
}

export async function createPairRequestEnvelope({
  pbDeviceId,
  paDeviceId,
  plaintextJson,
  otpReqKey,
  ecdsaPrivateKey,
  timestamp = Date.now()
}) {
  const nonce = randomHex(16);
  const aad = buildPairReqAad(paDeviceId, timestamp, nonce);
  const { ciphertext, iv, tag } = await encryptAesGcm(plaintextJson, otpReqKey, aad);
  const sigInput = buildPairReqSigInput(pbDeviceId, paDeviceId, timestamp, nonce, iv, ciphertext, tag);
  const sig = await signPayload(sigInput, ecdsaPrivateKey);
  return {
    v: PROTOCOL_VERSION,
    ts: timestamp,
    n: nonce,
    iv,
    ct: ciphertext,
    tag,
    sig
  };
}

export async function createPairConfirmEnvelope({
  paDeviceId,
  pbDeviceId,
  plaintextJson,
  otpConfirmKey,
  ecdsaPrivateKey,
  timestamp = Date.now()
}) {
  const nonce = randomHex(16);
  const aad = buildPairConfirmAad(paDeviceId, pbDeviceId, timestamp, nonce);
  const { ciphertext, iv, tag } = await encryptAesGcm(plaintextJson, otpConfirmKey, aad);
  const sigInput = buildPairConfirmSigInput(paDeviceId, pbDeviceId, timestamp, nonce, iv, ciphertext, tag);
  const sig = await signPayload(sigInput, ecdsaPrivateKey);
  return {
    v: PROTOCOL_VERSION,
    ts: timestamp,
    n: nonce,
    iv,
    ct: ciphertext,
    tag,
    sig
  };
}
