import assert from "node:assert/strict";
import fs from "node:fs";
import {
  base64Decode,
  base64Encode,
  buildE2eeAad,
  computePublicKeyHash,
  createE2eeEnvelope,
  createPairRequestEnvelope,
  dayBucketFor,
  decryptAesGcm,
  deriveEcdhEncKey,
  deriveOtpConfirmKey,
  deriveOtpReqKey,
  derivePairedRxTopic,
  derivePairMailboxKey,
  derivePairPaRxTopic,
  derivePairPbRxTopic,
  derivePairTopicKey,
  generateIdentityKeyPair,
  importPrivateKeysFromPkcs8,
  utf8Decode,
  verifyPayload
} from "../src/crypto.js";
import { createEnvelopeProcessor } from "../src/signaling.js";

const stdinStr = fs.readFileSync(0, "utf8");
const input = JSON.parse(stdinStr);

if (process.argv.includes("--verify-answer")) {
  const { now, pbId, paId, paPubB64, pbPkcs8B64, answerEnvelope, expectedSid } = input;
  const { ecdsaPrivateKey, ecdhPrivateKey } = await importPrivateKeysFromPkcs8(base64Decode(pbPkcs8B64));
  const processor = createEnvelopeProcessor({
    getIdentity: async () => ({
      deviceId: pbId,
      ecdsaPrivateKey,
      ecdhPrivateKey
    }),
    nowFn: () => now
  });
  const res = await processor.processIncomingE2ee(answerEnvelope, {
    deviceId: paId,
    publicKeyBase64: paPubB64
  });
  assert.ok(res, "v2 Answer envelope must decrypt and verify");
  assert.equal(res.usedOtpKey, false);
  assert.equal(res.message.type, "ANSWER");
  assert.equal(res.message.sid, expectedSid);
  process.stdout.write(JSON.stringify(res.message));
  process.exit(0);
}

// 1. Verify v2 RFC 5869 HKDF OTP keys (req, confirm, topic) match Android bit-for-bit
const derivedOtpReqKey = await deriveOtpReqKey(input.otp);
const derivedOtpConfirmKey = await deriveOtpConfirmKey(input.otp);
const derivedPairTopicKey = await derivePairTopicKey(input.otp);
assert.equal(base64Encode(derivedOtpReqKey), input.otpReqKeyB64, "OTP Req HKDF key mismatch");
assert.equal(base64Encode(derivedOtpConfirmKey), input.otpConfirmKeyB64, "OTP Confirm HKDF key mismatch");
assert.equal(base64Encode(derivedPairTopicKey), input.pairTopicKeyB64, "OTP Topic HKDF key mismatch");

// 2. Verify PA pkHash & ephemeral pairing topics match Android bit-for-bit
const computedPaPkHash = await computePublicKeyHash(input.paPubB64);
assert.equal(computedPaPkHash, input.paPkHash, "PA pkHash mismatch");
assert.equal(await derivePairPaRxTopic(derivedPairTopicKey, input.paId), input.pairPaRxTopic, "pair PA rx topic mismatch");
assert.equal(
  await derivePairPbRxTopic(derivedPairTopicKey, input.paId, input.pbId),
  input.pairPbRxTopic,
  "pair PB rx topic mismatch"
);

// 3. Verify raw AES-GCM with AAD decryption
const decRaw = utf8Decode(
  await decryptAesGcm(
    input.rawCipher,
    input.rawIv,
    input.rawTag,
    base64Decode(input.rawAesKeyB64),
    input.rawAad
  )
);
assert.equal(decRaw, input.rawPlain, "Raw AES-GCM + AAD plaintext mismatch");

// 4. Verify raw ECDSA ASN.1 DER signature from Android
const sigOk = await verifyPayload(input.rawPlain, input.rawSig, input.paPubB64);
assert.equal(sigOk, true, "Android ECDSA DER signature failed in WebCrypto");

// 5. Verify v2 PAIR_CONFIRM envelope via EnvelopeProcessor (OTP confirm key + AAD + pkHash + PoP)
const pbKp = await generateIdentityKeyPair({ keepPkcs8: true });
const processor = createEnvelopeProcessor({
  getIdentity: async () => ({
    deviceId: input.pbId,
    ecdsaPrivateKey: pbKp.ecdsaPrivateKey,
    ecdhPrivateKey: pbKp.ecdhPrivateKey
  }),
  nowFn: () => input.now
});
processor.setActivePairingContext(input.otp, input.paId, input.paPkHash);
const processedConfirm = await processor.processIncomingPairConfirm(input.confirmEnvelope);
assert.ok(processedConfirm, "v2 PAIR_CONFIRM envelope failed verification");
assert.equal(processedConfirm.usedOtpKey, true);
assert.equal(processedConfirm.message.type, "PAIR_CONFIRM");
assert.equal(processedConfirm.message.paDeviceId, input.paId);
assert.equal(processedConfirm.message.paPublicKeyBase64, input.paPubB64);

// 6. Generate directional Web -> Android ECDH keys, mailbox key, daily opaque topics, PAIR_REQUEST, and OFFER
const webPbToPaKey = await deriveEcdhEncKey(pbKp.ecdhPrivateKey, input.paPubB64, input.pbId, input.paId);
const webPaToPbKey = await deriveEcdhEncKey(pbKp.ecdhPrivateKey, input.paPubB64, input.paId, input.pbId);
const webMailboxKey = await derivePairMailboxKey(pbKp.ecdhPrivateKey, input.paPubB64);
const dayBucket = dayBucketFor(input.now);
const webPaDailyRxTopic = await derivePairedRxTopic(webMailboxKey, input.paId, dayBucket);
const webPbDailyRxTopic = await derivePairedRxTopic(webMailboxKey, input.pbId, dayBucket);

const pairRequestEnvelope = await createPairRequestEnvelope({
  pbDeviceId: input.pbId,
  paDeviceId: input.paId,
  plaintextJson: JSON.stringify({
    type: "PAIR_REQUEST",
    pbDeviceId: input.pbId,
    pbName: "iPhone Safari",
    pbPublicKeyBase64: pbKp.publicKeySpkiBase64
  }),
  otpReqKey: derivedOtpReqKey,
  ecdsaPrivateKey: pbKp.ecdsaPrivateKey,
  timestamp: input.now
});

const offerSid = "a1b2c3d4e5f60708";
const offerEnvelope = await createE2eeEnvelope({
  senderId: input.pbId,
  recipientId: input.paId,
  plaintextJson: JSON.stringify({
    type: "OFFER",
    sdp: "v=0\r\no=- 42 2 IN IP4 127.0.0.1",
    sid: offerSid
  }),
  encKey: webPbToPaKey,
  ecdsaPrivateKey: pbKp.ecdsaPrivateKey,
  timestamp: input.now + 500
});

process.stdout.write(
  JSON.stringify({
    verifiedAndroidVectors: true,
    pbPubB64: pbKp.publicKeySpkiBase64,
    pbPkcs8B64: base64Encode(new Uint8Array(pbKp.privateKeyPkcs8)),
    webPbToPaKeyB64: base64Encode(webPbToPaKey),
    webPaToPbKeyB64: base64Encode(webPaToPbKey),
    webMailboxKeyB64: base64Encode(webMailboxKey),
    webPaDailyRxTopic,
    webPbDailyRxTopic,
    offerSid,
    pairRequestEnvelope,
    offerEnvelope
  })
);
