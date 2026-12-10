package com.a0soft.gphone.camonitor.data.security

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.data.model.NightModeSetting
import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.model.SignalingEnvelope
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.log.AppLogger
import com.a0soft.gphone.camonitor.time.TimeProvider
import com.a0soft.gphone.camonitor.ui.home.CameraConnectionHistory
import org.json.JSONArray
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Active ephemeral pairing context (strictly separates PA camera-pairing vs PB viewer-pairing).
 */
sealed class ActivePairingContext {
    abstract val otp: String
    abstract val expiresAtMs: Long

    data class CameraPairing(
        override val otp: String,
        override val expiresAtMs: Long
    ) : ActivePairingContext()

    data class ViewerPairing(
        override val otp: String,
        val expectedPaDeviceId: String,
        val expectedPaPkHash: String,
        override val expiresAtMs: Long
    ) : ActivePairingContext()
}

interface SecurityRepository {
    fun getDeviceId(): String
    fun getDeviceName(): String
    fun setDeviceName(name: String)
    fun getDevicePublicKeyBase64(): String
    fun getDevicePublicKeyHash(): String = ProtocolV2.computePublicKeyHash(getDevicePublicKeyBase64())
    fun getKeyPair(): KeyPair

    // Protocol v2 Ephemeral Pairing Context
    fun generatePairingOtp(): String
    fun setActiveCameraPairingOtp(otp: String)
    fun setActiveViewerPairingContext(otp: String, expectedPaDeviceId: String, expectedPaPkHash: String)
    fun getActivePairingContext(): ActivePairingContext?
    fun clearPairingContext()

    // Whitelist & Streaming Limits
    companion object {
        const val MAX_PAIRED_CAMERAS = AppConfig.MAX_PAIRED_CAMERAS
        const val MAX_PAIRED_VIEWERS = AppConfig.MAX_PAIRED_VIEWERS
        const val MAX_CONCURRENT_VIEWERS = AppConfig.MAX_CONCURRENT_VIEWERS
    }

    fun getPairedDevices(): List<PairedDevice>
    fun getPairedCameras(): List<PairedDevice> =
        getPairedDevices().filter { it.normalizedRole() == PairedDevice.ROLE_CAMERA }
    fun getPairedViewers(): List<PairedDevice> =
        getPairedDevices().filter { it.normalizedRole() == PairedDevice.ROLE_VIEWER }

    fun addPairedDevice(device: PairedDevice, maxLimit: Int = MAX_PAIRED_CAMERAS): Boolean
    fun removePairedDevice(deviceId: String, role: String? = null)
    fun isDeviceWhitelisted(deviceId: String, role: String? = null): Boolean
    fun getPairedDevice(deviceId: String, role: String? = null): PairedDevice?
    fun updatePairedDeviceBroker(deviceId: String, role: String, brokerHost: String) {}

    // Protocol v2 Envelope Creation & Verification
    fun nextOfferTimestamp(cameraDeviceId: String): Long = System.currentTimeMillis()

    fun createE2eeEnvelope(
        recipientId: String,
        plaintextJson: String,
        encKey: ByteArray,
        timestampOverride: Long? = null
    ): SignalingEnvelope

    fun createPairRequestEnvelope(
        paDeviceId: String,
        plaintextJson: String,
        otpReqKey: ByteArray
    ): SignalingEnvelope

    fun createPairConfirmEnvelope(
        pbDeviceId: String,
        plaintextJson: String,
        otpConfirmKey: ByteArray
    ): SignalingEnvelope

    fun verifyAndDecryptE2eeEnvelope(
        envelope: SignalingEnvelope,
        senderDevice: PairedDevice,
        encKey: ByteArray
    ): String?

    fun verifyAndDecryptPairRequestEnvelope(
        envelope: SignalingEnvelope,
        otpReqKey: ByteArray
    ): Pair<String, SignalingMessage.PairRequest>?

    fun verifyAndDecryptPairConfirmEnvelope(
        envelope: SignalingEnvelope,
        expectedPaDeviceId: String,
        expectedPaPkHash: String,
        otpConfirmKey: ByteArray
    ): SignalingMessage.PairConfirm?

    /**
     * Persisted anti-replay for SDP Offers: returns false if [timestamp] is not strictly newer than
     * the last accepted Offer from [senderId]. Survives process restarts.
     */
    fun acceptOfferTimestamp(senderId: String, timestamp: Long): Boolean = true

    // Preferences / Settings
    fun isViewerAudioPlaybackEnabled(): Boolean
    fun setViewerAudioPlaybackEnabled(enabled: Boolean)
    fun getNightModeSetting(): NightModeSetting = NightModeSetting.AUTO
    fun setNightModeSetting(setting: NightModeSetting) {}
    fun getTypicalConnectDurationMs(cameraDeviceId: String): Long? = null
    fun recordConnectDurationMs(cameraDeviceId: String, durationMs: Long) {}
}

class DefaultSecurityRepository(
    context: Context,
    private val timeProvider: TimeProvider
) : SecurityRepository {

    companion object {
        const val TIMESTAMP_TOLERANCE_MS = ProtocolV2.TIMESTAMP_TOLERANCE_MS
        const val NONCE_RETENTION_MS = ProtocolV2.NONCE_RETENTION_MS
        const val MAX_SEEN_NONCES = ProtocolV2.MAX_SEEN_NONCES
        const val NONCE_SWEEP_INTERVAL_MS = 5_000L
        const val AUTH_FAIL_LOG_THROTTLE_MS = 2_000L
        const val SECURE_PREFS_NAME = "cammonitor_secure_prefs"
        const val PROTOCOL_SCHEMA_KEY = "protocol_schema_version"
        const val PAIRING_OTP_TTL_MS = 5 * 60 * 1000L
        const val MAX_CONNECT_DURATION_SAMPLES = 3
        const val MIN_VALID_CONNECT_DURATION_MS = 100L
        const val MAX_VALID_CONNECT_DURATION_MS = 30_000L

        private const val KEYSTORE_INIT_ATTEMPTS = 2

        fun updateConnectDurationSamples(existing: List<Long>, newDurationMs: Long): List<Long> {
            val clamped = newDurationMs.coerceIn(MIN_VALID_CONNECT_DURATION_MS, MAX_VALID_CONNECT_DURATION_MS)
            return (existing + clamped).takeLast(MAX_CONNECT_DURATION_SAMPLES)
        }

        private fun roleCacheKey(deviceId: String, role: String): String = "$deviceId:$role"
    }

    /** True when the encrypted store could not be opened and identity/pairings are memory-only. */
    @Volatile
    var isStorageEphemeral: Boolean = false
        private set

    private val prefs: SharedPreferences by lazy { openSecurePrefs(context) }

    private fun openSecurePrefs(context: Context): SharedPreferences {
        val result = SecureStorageRecovery.open(
            create = {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    SECURE_PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            },
            wipe = {
                AppLogger.e("SecurityRepository", "Secure storage unreadable twice; wiping it. Paired devices must be re-paired.")
                context.deleteSharedPreferences(SECURE_PREFS_NAME)
                pairedDevicesCache.clear()
                isCacheLoaded = true
                try {
                    java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                        .deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                } catch (e: Exception) {
                    AppLogger.w("SecurityRepository", "Failed deleting master key alias: ${e.message}")
                }
            },
            onAttemptFailed = { attempt, e ->
                AppLogger.e("SecurityRepository", "Secure storage attempt #$attempt failed: ${e.message}", e)
            }
        )
        val secure = result.value
        if (secure == null) {
            isStorageEphemeral = true
            AppLogger.e("SecurityRepository", "SECURE STORAGE UNAVAILABLE: identity and pairings are memory-only for this process")
            return InMemorySharedPreferences()
        }
        migrateLegacyPlaintextPrefs(context, secure)
        return secure
    }

    /** Moves (or scrubs) any plaintext file left behind by legacy builds. */
    @Suppress("ApplySharedPref")
    private fun migrateLegacyPlaintextPrefs(context: Context, secure: SharedPreferences) {
        val legacy = context.getSharedPreferences(LegacyPrefsMigration.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val legacyAll = legacy.all
        if (legacyAll.isEmpty() || !LegacyPrefsMigration.hasLegacyIdentity(legacyAll)) return
        val entries = LegacyPrefsMigration.entriesToMigrate(legacyAll, secure.contains("device_id"))
        if (entries.isNotEmpty()) {
            secure.edit(commit = true) {
                entries.forEach { (k, v) ->
                    when (v) {
                        is String -> putString(k, v)
                        is Boolean -> putBoolean(k, v)
                        is Int -> putInt(k, v)
                        is Long -> putLong(k, v)
                        is Float -> putFloat(k, v)
                        is Set<*> -> putStringSet(k, v.filterIsInstance<String>().toSet())
                    }
                }
            }
        }
        context.deleteSharedPreferences(LegacyPrefsMigration.LEGACY_PREFS_NAME)
        AppLogger.i("SecurityRepository", "Legacy plaintext preferences scrubbed (migrated=${entries.size} entries)")
    }

    private val offerReplayGuard = OfferReplayGuard(object : OfferTimestampStore {
        override fun get(senderId: String): Long? =
            prefs.getLong("offer_hwm_$senderId", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
        override fun put(senderId: String, timestamp: Long) {
            prefs.edit { putLong("offer_hwm_$senderId", timestamp) }
        }
        override fun remove(senderId: String) {
            prefs.edit { remove("offer_hwm_$senderId") }
        }
    })

    override fun acceptOfferTimestamp(senderId: String, timestamp: Long): Boolean =
        offerReplayGuard.accept(senderId, timestamp)

    private val deviceId: String
    private var keyPair: KeyPair
    @Volatile
    private var activePairingContext: ActivePairingContext? = null

    // Bounded in-memory nonce cache keyed by "<scope>|<nonce>" -> timestamp
    private val seenNonces = ConcurrentHashMap<String, Long>()
    private val lastNonceSweepMs = AtomicLong(0L)
    private val lastAuthFailLogMs = AtomicLong(0L)
    private val lastSentOfferTimestamps = ConcurrentHashMap<String, Long>()

    // Role-isolated paired device cache keyed by "<deviceId>:<ROLE>"
    private val pairedDevicesCache = ConcurrentHashMap<String, PairedDevice>()
    @Volatile
    private var isCacheLoaded = false

    init {
        migrateToProtocolV2IfNeeded(context)

        var id = prefs.getString("device_id", null)
        if (id == null) {
            id = UUID.randomUUID().toString()
            prefs.edit { putString("device_id", id) }
        }
        deviceId = id

        val alias = "cammonitor_device_key_$deviceId"
        val hasStoredSoftwareKey = prefs.contains("device_priv_key") && prefs.contains("device_pub_key")

        keyPair = if (!hasStoredSoftwareKey &&
            !isStorageEphemeral &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
        ) {
            tryHardwareKeyPairWithRetry(alias) ?: run {
                AppLogger.w("SecurityRepository", "KeyStore ECDH unavailable after retries; falling back to encrypted software key")
                getOrCreateSoftwareKeyPair()
            }
        } else {
            getOrCreateSoftwareKeyPair()
        }
    }

    /**
     * Clean v2.0.0 migration: wipes all v1 paired devices, Offer HWMs, connect histories,
     * and rotates the device UUID + EC keypair so no previously exposed v1 MQTT UUIDs remain active
     * and newly generated KeyStore keys omit DIGEST_NONE.
     */
    @Suppress("ApplySharedPref")
    private fun migrateToProtocolV2IfNeeded(context: Context) {
        val currentSchema = prefs.getInt(PROTOCOL_SCHEMA_KEY, 1)
        if (currentSchema >= ProtocolV2.PROTOCOL_VERSION) return

        val oldId = prefs.getString("device_id", null)
        val hasLegacyState = oldId != null || prefs.contains("paired_devices") || prefs.contains("device_priv_key")
        if (hasLegacyState) {
            if (oldId != null) {
                try {
                    java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                        .deleteEntry("cammonitor_device_key_$oldId")
                } catch (_: Exception) {}
            }
            val oldName = prefs.getString("device_name", null)
            val oldDefaultName = oldId?.let { "CamMonitor-" + it.takeLast(4).uppercase() }
            val preserveCustomName = oldName?.takeIf { it.isNotBlank() && it != oldDefaultName }

            val keysToRemove = prefs.all.keys.filter { key ->
                key == "device_id" ||
                    key == "device_priv_key" ||
                    key == "device_pub_key" ||
                    key == "key_using_software_fallback" ||
                    key == "key_ecdh_capable_v2" ||
                    key == "paired_devices" ||
                    key == "device_name" ||
                    key.startsWith("offer_hwm_") ||
                    key.startsWith("connect_durations_")
            }

            prefs.edit(commit = true) {
                keysToRemove.forEach { remove(it) }
                if (preserveCustomName != null) {
                    putString("device_name", preserveCustomName)
                }
                putInt(PROTOCOL_SCHEMA_KEY, ProtocolV2.PROTOCOL_VERSION)
            }
            try {
                CameraConnectionHistory.clearAll(context)
            } catch (_: Exception) {}
            CryptoUtils.clearKeyCaches()
            pairedDevicesCache.clear()
            isCacheLoaded = true
            AppLogger.i(
                "SecurityRepository",
                "Migrated storage to Protocol v2: cleared legacy v1 pairings and rotated device identity"
            )
        } else {
            prefs.edit(commit = true) {
                putInt(PROTOCOL_SCHEMA_KEY, ProtocolV2.PROTOCOL_VERSION)
            }
        }
    }

    private fun tryHardwareKeyPairWithRetry(alias: String): KeyPair? {
        for (attempt in 1..KEYSTORE_INIT_ATTEMPTS) {
            try {
                return CryptoUtils.getOrCreateDeviceKeyPair(alias)
            } catch (e: Exception) {
                AppLogger.w("SecurityRepository", "KeyStore ECDH attempt #$attempt failed: ${e.message}")
                if (attempt < KEYSTORE_INIT_ATTEMPTS) {
                    try {
                        Thread.sleep(50L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        return null
    }

    private fun getOrCreateSoftwareKeyPair(): KeyPair {
        val storedPriv = prefs.getString("device_priv_key", null)
        val storedPub = prefs.getString("device_pub_key", null)
        if (storedPriv != null && storedPub != null) {
            return try {
                CryptoUtils.softwareKeyPairFromBase64(storedPriv, storedPub)
            } catch (e: Exception) {
                AppLogger.w("SecurityRepository", "Failed decoding software key, generating new: ${e.message}")
                generateAndSaveSoftwareKeyPair()
            }
        }
        return generateAndSaveSoftwareKeyPair()
    }

    private fun generateAndSaveSoftwareKeyPair(): KeyPair {
        val swKp = CryptoUtils.generateSoftwareEcKeyPair()
        val (priv, pub) = CryptoUtils.softwareKeyPairToBase64(swKp)
        prefs.edit {
            putString("device_priv_key", priv)
            putString("device_pub_key", pub)
        }
        return swKp
    }

    override fun getDeviceId(): String = deviceId

    override fun getDeviceName(): String {
        val defaultName = "CamMonitor-" + deviceId.takeLast(4).uppercase()
        return prefs.getString("device_name", defaultName) ?: defaultName
    }

    override fun setDeviceName(name: String) {
        prefs.edit { putString("device_name", name.trim()) }
        AppLogger.i("SecurityRepository", "Device name updated: $name")
    }

    override fun getDevicePublicKeyBase64(): String = CryptoUtils.publicKeyToBase64(keyPair.public)

    override fun getKeyPair(): KeyPair = keyPair

    // --------------------------------------------------------- Pairing Context

    override fun generatePairingOtp(): String {
        val otp = CryptoUtils.generateOtp()
        setActiveCameraPairingOtp(otp)
        return otp
    }

    override fun setActiveCameraPairingOtp(otp: String) {
        activePairingContext = ActivePairingContext.CameraPairing(
            otp = otp,
            expiresAtMs = timeProvider.currentTimeMillis() + PAIRING_OTP_TTL_MS
        )
        AppLogger.i("SecurityRepository", "Active v2 camera pairing OTP armed")
    }

    override fun setActiveViewerPairingContext(
        otp: String,
        expectedPaDeviceId: String,
        expectedPaPkHash: String
    ) {
        activePairingContext = ActivePairingContext.ViewerPairing(
            otp = otp,
            expectedPaDeviceId = expectedPaDeviceId,
            expectedPaPkHash = expectedPaPkHash,
            expiresAtMs = timeProvider.currentTimeMillis() + PAIRING_OTP_TTL_MS
        )
        AppLogger.i("SecurityRepository", "Active v2 viewer pairing context armed for $expectedPaDeviceId")
    }

    override fun getActivePairingContext(): ActivePairingContext? {
        val ctx = activePairingContext ?: return null
        if (timeProvider.currentTimeMillis() > ctx.expiresAtMs) {
            activePairingContext = null
            return null
        }
        return ctx
    }

    override fun clearPairingContext() {
        activePairingContext = null
    }

    // --------------------------------------------------------- Paired Devices (Role-Isolated)

    private fun ensureCacheLoaded(): ConcurrentHashMap<String, PairedDevice> {
        if (!isCacheLoaded) {
            synchronized(pairedDevicesCache) {
                if (!isCacheLoaded) {
                    val jsonStr = prefs.getString("paired_devices", "[]") ?: "[]"
                    try {
                        val arr = JSONArray(jsonStr)
                        for (i in 0 until arr.length()) {
                            val dev = PairedDevice.fromJson(arr.getJSONObject(i))
                            val role = dev.normalizedRole() ?: continue
                            pairedDevicesCache[roleCacheKey(dev.deviceId, role)] = dev.copy(role = role)
                        }
                    } catch (e: Exception) {
                        AppLogger.e("SecurityRepository", "Failed to parse paired devices into cache", e)
                    }
                    isCacheLoaded = true
                }
            }
        }
        return pairedDevicesCache
    }

    override fun getPairedDevices(): List<PairedDevice> = ensureCacheLoaded().values.toList()

    override fun addPairedDevice(device: PairedDevice, maxLimit: Int): Boolean {
        val role = device.normalizedRole() ?: run {
            AppLogger.w("SecurityRepository", "Refusing to add paired device without explicit role: ${device.deviceId}")
            return false
        }
        val normalized = device.copy(role = role)
        val key = roleCacheKey(normalized.deviceId, role)
        val cache = ensureCacheLoaded()
        val (added, finalCount) = synchronized(pairedDevicesCache) {
            val roleCount = cache.values.count { it.normalizedRole() == role }
            if (roleCount >= maxLimit && !cache.containsKey(key)) {
                false to roleCount
            } else {
                val isNew = !cache.containsKey(key)
                cache[key] = normalized
                savePairedDevices(cache.values.toList())
                true to (if (isNew) roleCount + 1 else roleCount)
            }
        }
        if (!added) {
            AppLogger.w("SecurityRepository", "Cannot add paired device: Max $maxLimit devices reached for role $role")
            return false
        }
        AppLogger.i(
            "SecurityRepository",
            "Paired device saved: ${normalized.name} (${normalized.deviceId}, role=$role) [roleCount=$finalCount/$maxLimit]"
        )
        return true
    }

    override fun removePairedDevice(deviceId: String, role: String?) {
        val cache = ensureCacheLoaded()
        val removed = mutableListOf<PairedDevice>()
        val targetRole = role?.uppercase()?.takeIf { it == PairedDevice.ROLE_CAMERA || it == PairedDevice.ROLE_VIEWER }
        val stillHasAnyRole = synchronized(pairedDevicesCache) {
            if (targetRole != null) {
                cache.remove(roleCacheKey(deviceId, targetRole))?.let { removed.add(it) }
            } else {
                val keysToRemove = cache.keys.filter { it.startsWith("$deviceId:") }
                keysToRemove.forEach { k -> cache.remove(k)?.let { removed.add(it) } }
            }
            savePairedDevices(cache.values.toList())
            cache.values.any { it.deviceId == deviceId }
        }

        if (!stillHasAnyRole) {
            removed.forEach { CryptoUtils.evictPeerKey(it.publicKeyBase64) }
            prefs.edit { remove("connect_durations_$deviceId") }
            offerReplayGuard.forget(deviceId)
        }
        AppLogger.i("SecurityRepository", "Removed paired device: $deviceId (role=${targetRole ?: "ALL"})")
    }

    override fun isDeviceWhitelisted(deviceId: String, role: String?): Boolean =
        getPairedDevice(deviceId, role) != null

    override fun getPairedDevice(deviceId: String, role: String?): PairedDevice? {
        val cache = ensureCacheLoaded()
        val targetRole = role?.uppercase()?.takeIf { it == PairedDevice.ROLE_CAMERA || it == PairedDevice.ROLE_VIEWER }
        return if (targetRole != null) {
            cache[roleCacheKey(deviceId, targetRole)]
        } else {
            cache.values.firstOrNull { it.deviceId == deviceId }
        }
    }

    override fun updatePairedDeviceBroker(deviceId: String, role: String, brokerHost: String) {
        val targetRole = role.uppercase()
        val cache = ensureCacheLoaded()
        val key = roleCacheKey(deviceId, targetRole)
        synchronized(pairedDevicesCache) {
            val existing = cache[key] ?: return
            if (existing.broker == brokerHost) return
            cache[key] = existing.copy(broker = brokerHost)
            savePairedDevices(cache.values.toList())
        }
    }

    private fun savePairedDevices(list: List<PairedDevice>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit { putString("paired_devices", arr.toString()) }
    }

    // --------------------------------------------------------- Protocol v2 Envelopes

    override fun nextOfferTimestamp(cameraDeviceId: String): Long {
        val now = timeProvider.currentTimeMillis()
        return lastSentOfferTimestamps.compute(cameraDeviceId) { _, prev ->
            if (prev != null && now <= prev) prev + 1L else now
        } ?: now
    }

    override fun createE2eeEnvelope(
        recipientId: String,
        plaintextJson: String,
        encKey: ByteArray,
        timestampOverride: Long?
    ): SignalingEnvelope {
        val ts = timestampOverride ?: timeProvider.currentTimeMillis()
        val nonce = CryptoUtils.generateNonce()
        val aad = ProtocolV2.buildE2eeAad(deviceId, recipientId, ts, nonce)
        val (ct, iv, tag) = CryptoUtils.encryptAesGcm(plaintextJson.toByteArray(Charsets.UTF_8), encKey, aad)
        val sigInput = ProtocolV2.buildE2eeSigInput(deviceId, recipientId, ts, nonce, iv, ct, tag)
        val sig = CryptoUtils.sign(sigInput, keyPair.private)
        return SignalingEnvelope(
            version = ProtocolV2.PROTOCOL_VERSION,
            timestamp = ts,
            nonce = nonce,
            iv = iv,
            ciphertext = ct,
            tag = tag,
            signature = sig
        )
    }

    override fun createPairRequestEnvelope(
        paDeviceId: String,
        plaintextJson: String,
        otpReqKey: ByteArray
    ): SignalingEnvelope {
        val ts = timeProvider.currentTimeMillis()
        val nonce = CryptoUtils.generateNonce()
        val aad = ProtocolV2.buildPairReqAad(paDeviceId, ts, nonce)
        val (ct, iv, tag) = CryptoUtils.encryptAesGcm(plaintextJson.toByteArray(Charsets.UTF_8), otpReqKey, aad)
        val sigInput = ProtocolV2.buildPairReqSigInput(deviceId, paDeviceId, ts, nonce, iv, ct, tag)
        val sig = CryptoUtils.sign(sigInput, keyPair.private)
        return SignalingEnvelope(
            version = ProtocolV2.PROTOCOL_VERSION,
            timestamp = ts,
            nonce = nonce,
            iv = iv,
            ciphertext = ct,
            tag = tag,
            signature = sig
        )
    }

    override fun createPairConfirmEnvelope(
        pbDeviceId: String,
        plaintextJson: String,
        otpConfirmKey: ByteArray
    ): SignalingEnvelope {
        val ts = timeProvider.currentTimeMillis()
        val nonce = CryptoUtils.generateNonce()
        val aad = ProtocolV2.buildPairConfirmAad(deviceId, pbDeviceId, ts, nonce)
        val (ct, iv, tag) = CryptoUtils.encryptAesGcm(plaintextJson.toByteArray(Charsets.UTF_8), otpConfirmKey, aad)
        val sigInput = ProtocolV2.buildPairConfirmSigInput(deviceId, pbDeviceId, ts, nonce, iv, ct, tag)
        val sig = CryptoUtils.sign(sigInput, keyPair.private)
        return SignalingEnvelope(
            version = ProtocolV2.PROTOCOL_VERSION,
            timestamp = ts,
            nonce = nonce,
            iv = iv,
            ciphertext = ct,
            tag = tag,
            signature = sig
        )
    }

    override fun verifyAndDecryptE2eeEnvelope(
        envelope: SignalingEnvelope,
        senderDevice: PairedDevice,
        encKey: ByteArray
    ): String? {
        val now = timeProvider.currentTimeMillis()
        if (!isEnvelopeFresh(envelope, now)) {
            logAuthWarnThrottled(now, "E2EE envelope discarded: invalid version/timestamp/nonce from ${senderDevice.deviceId}")
            return null
        }

        val nonceKey = "${senderDevice.deviceId}|${envelope.nonce}"
        if (!reserveNonce(nonceKey, envelope.timestamp, now)) {
            return null
        }

        // 1. AES-256-GCM decrypt + AAD verify FIRST (~5 µs): external attackers fail before ECDSA
        val aad = ProtocolV2.buildE2eeAad(senderDevice.deviceId, deviceId, envelope.timestamp, envelope.nonce)
        val decryptedBytes = try {
            CryptoUtils.decryptAesGcm(envelope.ciphertext, envelope.iv, envelope.tag, encKey, aad)
        } catch (e: Exception) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "E2EE GCM auth failed for ${senderDevice.deviceId}: ${e.javaClass.simpleName}")
            return null
        }

        // 2. ECDSA P-256 verify SECOND over canonical delimited payload including iv & tag
        val sigInput = ProtocolV2.buildE2eeSigInput(
            senderId = senderDevice.deviceId,
            recipientId = deviceId,
            timestamp = envelope.timestamp,
            nonce = envelope.nonce,
            iv = envelope.iv,
            ciphertext = envelope.ciphertext,
            tag = envelope.tag
        )
        val sigOk = try {
            val senderPubKey = CryptoUtils.publicKeyFromBase64(senderDevice.publicKeyBase64)
            CryptoUtils.verify(sigInput, envelope.signature, senderPubKey)
        } catch (_: Exception) {
            false
        }
        if (!sigOk) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "E2EE ECDSA signature invalid for ${senderDevice.deviceId}")
            return null
        }

        return String(decryptedBytes, Charsets.UTF_8)
    }

    override fun verifyAndDecryptPairRequestEnvelope(
        envelope: SignalingEnvelope,
        otpReqKey: ByteArray
    ): Pair<String, SignalingMessage.PairRequest>? {
        val now = timeProvider.currentTimeMillis()
        if (!isEnvelopeFresh(envelope, now)) return null

        val nonceKey = "pair-req|${envelope.nonce}"
        if (!reserveNonce(nonceKey, envelope.timestamp, now)) return null

        val aad = ProtocolV2.buildPairReqAad(deviceId, envelope.timestamp, envelope.nonce)
        val plainBytes = try {
            CryptoUtils.decryptAesGcm(envelope.ciphertext, envelope.iv, envelope.tag, otpReqKey, aad)
        } catch (e: Exception) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "PAIR_REQUEST GCM auth failed: ${e.javaClass.simpleName}")
            return null
        }

        val msg = SignalingMessage.fromJson(String(plainBytes, Charsets.UTF_8)) as? SignalingMessage.PairRequest
        if (msg == null ||
            !ProtocolV2.DEVICE_ID_REGEX.matches(msg.pbDeviceId) ||
            msg.pbPublicKeyBase64.isBlank()
        ) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "PAIR_REQUEST dropped: invalid inner message")
            return null
        }

        // Proof-of-Possession ECDSA check over full canonical payload including iv & tag
        val sigInput = ProtocolV2.buildPairReqSigInput(
            pbDeviceId = msg.pbDeviceId,
            paDeviceId = deviceId,
            timestamp = envelope.timestamp,
            nonce = envelope.nonce,
            iv = envelope.iv,
            ciphertext = envelope.ciphertext,
            tag = envelope.tag
        )
        val popOk = try {
            val claimedPubKey = CryptoUtils.publicKeyFromBase64(msg.pbPublicKeyBase64)
            CryptoUtils.verify(sigInput, envelope.signature, claimedPubKey)
        } catch (_: Exception) {
            false
        }
        if (!popOk) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "PAIR_REQUEST dropped: PoP signature verification failed for ${msg.pbDeviceId}")
            return null
        }

        return msg.pbDeviceId to msg
    }

    override fun verifyAndDecryptPairConfirmEnvelope(
        envelope: SignalingEnvelope,
        expectedPaDeviceId: String,
        expectedPaPkHash: String,
        otpConfirmKey: ByteArray
    ): SignalingMessage.PairConfirm? {
        val now = timeProvider.currentTimeMillis()
        if (!isEnvelopeFresh(envelope, now)) return null

        val nonceKey = "pair-confirm|${envelope.nonce}"
        if (!reserveNonce(nonceKey, envelope.timestamp, now)) return null

        val aad = ProtocolV2.buildPairConfirmAad(expectedPaDeviceId, deviceId, envelope.timestamp, envelope.nonce)
        val plainBytes = try {
            CryptoUtils.decryptAesGcm(envelope.ciphertext, envelope.iv, envelope.tag, otpConfirmKey, aad)
        } catch (e: Exception) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "PAIR_CONFIRM GCM auth failed: ${e.javaClass.simpleName}")
            return null
        }

        val msg = SignalingMessage.fromJson(String(plainBytes, Charsets.UTF_8)) as? SignalingMessage.PairConfirm
        if (msg == null || msg.paDeviceId != expectedPaDeviceId || msg.paPublicKeyBase64.isBlank()) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "PAIR_CONFIRM dropped: paDeviceId mismatch or malformed")
            return null
        }

        // Verify PA public key fingerprint matches QR pkHash (defeats shared-link MitM)
        val actualPkHash = try {
            ProtocolV2.computePublicKeyHash(msg.paPublicKeyBase64)
        } catch (_: Exception) {
            ""
        }
        if (!ProtocolV2.constantTimeEquals(actualPkHash, expectedPaPkHash)) {
            seenNonces.remove(nonceKey)
            AppLogger.w("SecurityRepository", "PAIR_CONFIRM rejected: PA public key hash mismatch for $expectedPaDeviceId")
            return null
        }

        // Verify PA Proof-of-Possession signature
        val sigInput = ProtocolV2.buildPairConfirmSigInput(
            paDeviceId = expectedPaDeviceId,
            pbDeviceId = deviceId,
            timestamp = envelope.timestamp,
            nonce = envelope.nonce,
            iv = envelope.iv,
            ciphertext = envelope.ciphertext,
            tag = envelope.tag
        )
        val popOk = try {
            val paPubKey = CryptoUtils.publicKeyFromBase64(msg.paPublicKeyBase64)
            CryptoUtils.verify(sigInput, envelope.signature, paPubKey)
        } catch (_: Exception) {
            false
        }
        if (!popOk) {
            seenNonces.remove(nonceKey)
            logAuthWarnThrottled(now, "PAIR_CONFIRM dropped: PoP signature invalid for $expectedPaDeviceId")
            return null
        }

        return msg
    }

    private fun isEnvelopeFresh(envelope: SignalingEnvelope, now: Long): Boolean {
        if (envelope.version != ProtocolV2.PROTOCOL_VERSION) return false
        if (!ProtocolV2.NONCE_HEX_REGEX.matches(envelope.nonce)) return false
        if (envelope.timestamp <= 0L) return false
        if (envelope.timestamp < now - TIMESTAMP_TOLERANCE_MS) return false
        if (envelope.timestamp > now + TIMESTAMP_TOLERANCE_MS) return false
        return true
    }

    /**
     * Atomically reserves [nonceKey] with a fail-closed upper bound of [MAX_SEEN_NONCES].
     * Never evicts unexpired nonces.
     */
    private fun reserveNonce(nonceKey: String, envelopeTimestamp: Long, now: Long): Boolean {
        val lastSweep = lastNonceSweepMs.get()
        if (now - lastSweep >= NONCE_SWEEP_INTERVAL_MS || seenNonces.size >= MAX_SEEN_NONCES) {
            if (lastNonceSweepMs.compareAndSet(lastSweep, now)) {
                cleanOldNonces(now)
            }
        }
        if (seenNonces.size >= MAX_SEEN_NONCES) {
            cleanOldNonces(now)
            if (seenNonces.size >= MAX_SEEN_NONCES) {
                logAuthWarnThrottled(now, "Anti-replay nonce cache full ($MAX_SEEN_NONCES); failing closed")
                return false
            }
        }
        if (seenNonces.putIfAbsent(nonceKey, envelopeTimestamp) != null) {
            AppLogger.d("SecurityRepository", "Envelope duplicate nonce discarded ($nonceKey)")
            return false
        }
        return true
    }

    private fun cleanOldNonces(now: Long) {
        seenNonces.entries.removeIf { (now - it.value) > NONCE_RETENTION_MS }
    }

    private fun logAuthWarnThrottled(now: Long, message: String) {
        val last = lastAuthFailLogMs.get()
        if (now - last >= AUTH_FAIL_LOG_THROTTLE_MS && lastAuthFailLogMs.compareAndSet(last, now)) {
            AppLogger.w("SecurityRepository", message)
        }
    }

    // --------------------------------------------------------- Settings

    override fun isViewerAudioPlaybackEnabled(): Boolean =
        prefs.getBoolean("viewer_audio_playback_enabled", false)

    override fun setViewerAudioPlaybackEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("viewer_audio_playback_enabled", enabled) }
        AppLogger.i("SecurityRepository", "Viewer audio playback enabled: $enabled")
    }

    override fun getNightModeSetting(): NightModeSetting {
        val name = prefs.getString("night_mode_setting", NightModeSetting.AUTO.name) ?: NightModeSetting.AUTO.name
        return try {
            NightModeSetting.valueOf(name)
        } catch (_: Exception) {
            NightModeSetting.AUTO
        }
    }

    override fun setNightModeSetting(setting: NightModeSetting) {
        prefs.edit { putString("night_mode_setting", setting.name) }
        AppLogger.i("SecurityRepository", "Night mode setting persisted: $setting")
    }

    override fun getTypicalConnectDurationMs(cameraDeviceId: String): Long? {
        val raw = prefs.getString("connect_durations_$cameraDeviceId", null) ?: return null
        val samples = raw.split(",").mapNotNull { it.trim().toLongOrNull() }
        if (samples.isEmpty()) return null
        return samples.sum() / samples.size
    }

    override fun recordConnectDurationMs(cameraDeviceId: String, durationMs: Long) {
        val raw = prefs.getString("connect_durations_$cameraDeviceId", null)
        val existing = raw?.split(",")?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList()
        val updated = updateConnectDurationSamples(existing, durationMs)
        prefs.edit { putString("connect_durations_$cameraDeviceId", updated.joinToString(",")) }
        AppLogger.i(
            "SecurityRepository",
            "Recorded connect duration for $cameraDeviceId: ${durationMs}ms (rolling avg=${updated.sum() / updated.size}ms)"
        )
    }

    internal fun seenNoncesCount(): Int = seenNonces.size
}
