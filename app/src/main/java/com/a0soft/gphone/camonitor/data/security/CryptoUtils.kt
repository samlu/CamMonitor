package com.a0soft.gphone.camonitor.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object CryptoUtils {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val EC_CURVE = "secp256r1"
    private const val GCM_IV_LENGTH = ProtocolV2.GCM_IV_BYTES
    private const val GCM_TAG_BYTES = ProtocolV2.GCM_TAG_BYTES
    private const val GCM_TAG_LENGTH = ProtocolV2.GCM_TAG_BITS

    private val secureRandom = SecureRandom()

    /**
     * Serialises AndroidKeyStore private-key operations (ECDH key agreement and
     * ECDSA signing). Declared before any method uses it so the object is fully
     * initialised before the first call.
     */
    private val keystoreLock = Any()

    private const val KEYSTORE_MAX_ATTEMPTS = 2
    private const val MAX_ECDH_CACHE_SIZE = 64
    private const val MAX_DERIVED_KEY_CACHE_SIZE = 128
    private const val MAX_PUBLIC_KEY_CACHE_SIZE = 32

    /**
     * Bounded cache of HKDF-Extracted ECDH PRKs (32 bytes) keyed by
     * `hash(privateKey) | hash(publicKey)` so raw private keys are never kept as heap strings
     * and KeyStore IPC is eliminated on subsequent packets.
     */
    private val ecdhPrkCache = ConcurrentHashMap<String, ByteArray>()

    /**
     * Bounded cache of HKDF-Expanded directional E2EE & mailbox keys keyed by
     * `kind|privId|pubHash|...` to avoid repeating HMAC-SHA256 Expand on every packet.
     */
    private val ecdhDerivedKeyCache = ConcurrentHashMap<String, ByteArray>()

    /**
     * Weak cache mapping PrivateKey instances to their hashed identifier so `privateKey.encoded`
     * is never copied repeatedly into heap memory on API 28-30.
     */
    private val privateKeyIdCache = WeakHashMap<PrivateKey, String>()
    private val privateKeyIdLock = Any()

    /**
     * Bounded cache of decoded X.509 EC PublicKey instances keyed by Base64 SPKI string.
     */
    private val publicKeyCache = ConcurrentHashMap<String, PublicKey>()

    private fun <T> withKeystoreRetry(block: () -> T): T =
        synchronized(keystoreLock) {
            var last: Throwable? = null
            for (attempt in 0 until KEYSTORE_MAX_ATTEMPTS) {
                try {
                    return block()
                } catch (t: Throwable) {
                    last = t
                    if (attempt < KEYSTORE_MAX_ATTEMPTS - 1) {
                        try {
                            Thread.sleep(40L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }
                }
            }
            throw last ?: IllegalStateException("KeyStore operation failed without an exception")
        }

    fun getOrCreateDeviceKeyPair(alias: String): KeyPair {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
            throw UnsupportedOperationException("KeyStore PURPOSE_AGREE_KEY requires Android 12 (API 31)+")
        }

        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(alias)) {
            try {
                val privateKey = keyStore.getKey(alias, null) as? PrivateKey
                val certificate = keyStore.getCertificate(alias)
                if (privateKey != null && certificate != null) {
                    val kp = KeyPair(certificate.publicKey, privateKey)
                    val agreement = KeyAgreement.getInstance("ECDH")
                    agreement.init(kp.private)
                    return kp
                }
            } catch (e: InvalidKeyException) {
                // Permanently incompatible legacy key (e.g., missing PURPOSE_AGREE_KEY): recreate
                try { keyStore.deleteEntry(alias) } catch (_: Exception) {}
            } catch (e: UnrecoverableKeyException) {
                // Permanently invalidated key entry: recreate
                try { keyStore.deleteEntry(alias) } catch (_: Exception) {}
            }
            // Any transient KeyStore/TEE failure (e.g., ProviderException, KeyStoreException)
            // propagates so SecurityRepository can retry loading the existing key intact.
        }

        val keyPairGenerator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY or KeyProperties.PURPOSE_AGREE_KEY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec(EC_CURVE))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()

        keyPairGenerator.initialize(spec)
        val kp = keyPairGenerator.generateKeyPair()

        // Verify key agreement capability
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(kp.private)
        return kp
    }

    fun generateSoftwareEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(EC_CURVE), secureRandom)
        return kpg.generateKeyPair()
    }

    fun softwareKeyPairToBase64(keyPair: KeyPair): Pair<String, String> {
        val privBase64 = Base64.getEncoder().encodeToString(keyPair.private.encoded)
        val pubBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        return Pair(privBase64, pubBase64)
    }

    fun softwareKeyPairFromBase64(privBase64: String, pubBase64: String): KeyPair {
        val kf = KeyFactory.getInstance("EC")
        val privSpec = PKCS8EncodedKeySpec(Base64.getDecoder().decode(privBase64))
        val pubSpec = X509EncodedKeySpec(Base64.getDecoder().decode(pubBase64))
        return KeyPair(kf.generatePublic(pubSpec), kf.generatePrivate(privSpec))
    }

    fun sign(data: ByteArray, privateKey: PrivateKey): String =
        withKeystoreRetry {
            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(privateKey)
            signer.update(data)
            Base64.getEncoder().encodeToString(signer.sign())
        }

    fun verify(data: ByteArray, signatureBase64: String, publicKey: PublicKey): Boolean {
        return try {
            val sigBytes = Base64.getDecoder().decode(signatureBase64)
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(data)
            verifier.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
    }

    fun publicKeyFromBase64(base64Str: String): PublicKey {
        publicKeyCache[base64Str]?.let { return it }
        val keyBytes = Base64.getDecoder().decode(base64Str)
        val spec = X509EncodedKeySpec(keyBytes)
        val kf = KeyFactory.getInstance("EC")
        val pubKey = kf.generatePublic(spec)
        if (publicKeyCache.size >= MAX_PUBLIC_KEY_CACHE_SIZE) {
            publicKeyCache.clear()
        }
        publicKeyCache[base64Str] = pubKey
        return pubKey
    }

    fun publicKeyToBase64(publicKey: PublicKey): String {
        return Base64.getEncoder().encodeToString(publicKey.encoded)
    }

    fun generateOtp(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun generateNonce(): String = randomHex(16)

    fun generateSessionId(): String = randomHex(8)

    fun generateOpaqueClientId(): String = "c-${randomHex(8)}"

    fun randomHex(byteLen: Int): String {
        val bytes = ByteArray(byteLen)
        secureRandom.nextBytes(bytes)
        return ProtocolV2.toHex(bytes)
    }

    /**
     * Standard RFC 5869 HKDF-SHA256 (Extract + Expand).
     * When [salt] is empty, RFC 5869 §2.2 uses HashLen (32) zero bytes as the Extract salt.
     */
    fun hkdfSha256(secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hkdfExtractSha256(secret, salt)
        return hkdfExpandSha256(prk, info, length)
    }

    fun hkdfExtractSha256(secret: ByteArray, salt: ByteArray): ByteArray {
        val actualSalt = if (salt.isNotEmpty()) salt else ByteArray(32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        return mac.doFinal(secret)
    }

    fun hkdfExpandSha256(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32)) { "Invalid HKDF output length: $length" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        var t = ByteArray(0)
        val okm = ByteBuffer.allocate(length)
        var i = 1
        while (okm.hasRemaining()) {
            mac.update(t)
            mac.update(info)
            mac.update(i.toByte())
            t = mac.doFinal()
            val toCopy = minOf(t.size, okm.remaining())
            okm.put(t, 0, toCopy)
            i++
        }
        return okm.array()
    }

    // --------------------------------------------------------- Protocol v2 Key Helpers

    fun deriveOtpReqKey(otp: String): ByteArray =
        hkdfSha256(otp.toByteArray(Charsets.UTF_8), ProtocolV2.OTP_SALT, ProtocolV2.OTP_REQ_INFO, 32)

    fun deriveOtpConfirmKey(otp: String): ByteArray =
        hkdfSha256(otp.toByteArray(Charsets.UTF_8), ProtocolV2.OTP_SALT, ProtocolV2.OTP_CONFIRM_INFO, 32)

    fun derivePairTopicKey(otp: String): ByteArray =
        hkdfSha256(otp.toByteArray(Charsets.UTF_8), ProtocolV2.OTP_SALT, ProtocolV2.OTP_TOPIC_INFO, 32)

    /**
     * Derives the directional 32-byte AES-256-GCM encryption key for messages sent from
     * [senderId] to [recipientId] using cached ECDH PRK + HKDF-Expand.
     */
    fun deriveEcdhEncKey(
        privateKey: PrivateKey,
        publicKey: PublicKey,
        senderId: String,
        recipientId: String
    ): ByteArray {
        val privId = getPrivateKeyId(privateKey)
        val pubHash = sha256Hex(publicKey.encoded)
        val derivedCacheKey = "enc|$privId|$pubHash|$senderId|$recipientId"
        ecdhDerivedKeyCache[derivedCacheKey]?.let { return it.clone() }

        val prk = deriveEcdhPrk(privateKey, publicKey, privId, pubHash)
        val info = "${ProtocolV2.ECDH_E2EE_INFO_PREFIX}$senderId|$recipientId".toByteArray(Charsets.UTF_8)
        val key = hkdfExpandSha256(prk, info, 32)
        if (ecdhDerivedKeyCache.size >= MAX_DERIVED_KEY_CACHE_SIZE) {
            ecdhDerivedKeyCache.clear()
        }
        ecdhDerivedKeyCache[derivedCacheKey] = key
        return key.clone()
    }

    /**
     * Derives the 32-byte per-pair mailbox topic key used to compute daily-rotating opaque MQTT topics.
     */
    fun derivePairMailboxKey(privateKey: PrivateKey, publicKey: PublicKey): ByteArray {
        val privId = getPrivateKeyId(privateKey)
        val pubHash = sha256Hex(publicKey.encoded)
        val derivedCacheKey = "mb|$privId|$pubHash"
        ecdhDerivedKeyCache[derivedCacheKey]?.let { return it.clone() }

        val prk = deriveEcdhPrk(privateKey, publicKey, privId, pubHash)
        val key = hkdfExpandSha256(prk, ProtocolV2.ECDH_TOPIC_INFO, 32)
        if (ecdhDerivedKeyCache.size >= MAX_DERIVED_KEY_CACHE_SIZE) {
            ecdhDerivedKeyCache.clear()
        }
        ecdhDerivedKeyCache[derivedCacheKey] = key
        return key.clone()
    }

    /**
     * Evicts cached ECDH PRK, derived keys, and PublicKey entries for a revoked peer.
     */
    fun evictPeerKey(publicKeyBase64: String) {
        publicKeyCache.remove(publicKeyBase64)
        val pubHash = try {
            sha256Hex(Base64.getDecoder().decode(publicKeyBase64))
        } catch (_: Exception) {
            return
        }
        ecdhPrkCache.keys.removeIf { it.endsWith("|$pubHash") }
        ecdhDerivedKeyCache.keys.removeIf { it.contains("|$pubHash|") || it.endsWith("|$pubHash") }
    }

    /**
     * Clears all in-memory key caches (e.g., on v2 migration or test teardown).
     */
    fun clearKeyCaches() {
        ecdhPrkCache.clear()
        ecdhDerivedKeyCache.clear()
        publicKeyCache.clear()
        synchronized(privateKeyIdLock) {
            privateKeyIdCache.clear()
        }
    }

    private fun getPrivateKeyId(privateKey: PrivateKey): String {
        synchronized(privateKeyIdLock) {
            privateKeyIdCache[privateKey]?.let { return it }
        }
        val encoded = privateKey.encoded
        val id = if (encoded != null) {
            try {
                "sw:${sha256Hex(encoded)}"
            } finally {
                encoded.fill(0)
            }
        } else {
            "ks:${System.identityHashCode(privateKey)}"
        }
        synchronized(privateKeyIdLock) {
            privateKeyIdCache[privateKey] = id
        }
        return id
    }

    /**
     * Serialises and caches HKDF-Extracted ECDH PRKs.
     *
     * AndroidKeyStore hands out a non-reentrant operation handle per key agreement;
     * synchronising and caching the extracted PRK eliminates KeyStore IPC contention
     * and avoids storing raw PKCS#8 private key strings in heap memory.
     */
    private fun deriveEcdhPrk(
        privateKey: PrivateKey,
        publicKey: PublicKey,
        privId: String,
        pubHash: String
    ): ByteArray {
        val cacheKey = "$privId|$pubHash"
        ecdhPrkCache[cacheKey]?.let { return it }

        return withKeystoreRetry {
            ecdhPrkCache[cacheKey]?.let { return@withKeystoreRetry it }
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(privateKey)
            agreement.doPhase(publicKey, true)
            val sharedSecret = agreement.generateSecret()
            val prk = try {
                hkdfExtractSha256(sharedSecret, ProtocolV2.ECDH_SALT)
            } finally {
                sharedSecret.fill(0)
            }
            if (ecdhPrkCache.size >= MAX_ECDH_CACHE_SIZE) {
                ecdhPrkCache.clear()
            }
            ecdhPrkCache[cacheKey] = prk
            prk
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return ProtocolV2.toHex(digest)
    }

    // --------------------------------------------------------- AES-256-GCM with AAD

    fun encryptAesGcm(
        plaintext: ByteArray,
        keyBytes: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): Triple<String, String, String> {
        val iv = ByteArray(GCM_IV_LENGTH)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val keySpec = SecretKeySpec(keyBytes, "AES")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_LENGTH, iv))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }

        val cipherWithTag = cipher.doFinal(plaintext)
        val cipherLen = cipherWithTag.size - GCM_TAG_BYTES
        val ciphertext = cipherWithTag.copyOfRange(0, cipherLen)
        val tag = cipherWithTag.copyOfRange(cipherLen, cipherWithTag.size)

        return Triple(
            Base64.getEncoder().encodeToString(ciphertext),
            Base64.getEncoder().encodeToString(iv),
            Base64.getEncoder().encodeToString(tag)
        )
    }

    fun decryptAesGcm(
        ciphertextBase64: String,
        ivBase64: String,
        tagBase64: String,
        keyBytes: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        val ciphertext = Base64.getDecoder().decode(ciphertextBase64)
        val iv = Base64.getDecoder().decode(ivBase64)
        val tag = Base64.getDecoder().decode(tagBase64)

        if (iv.size != GCM_IV_LENGTH || tag.size != GCM_TAG_BYTES) {
            throw IllegalArgumentException("Invalid AES-GCM IV (${iv.size}B) or tag (${tag.size}B) length")
        }

        val combined = ByteArray(ciphertext.size + tag.size)
        System.arraycopy(ciphertext, 0, combined, 0, ciphertext.size)
        System.arraycopy(tag, 0, combined, ciphertext.size, tag.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val keySpec = SecretKeySpec(keyBytes, "AES")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_LENGTH, iv))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(combined)
    }
}
