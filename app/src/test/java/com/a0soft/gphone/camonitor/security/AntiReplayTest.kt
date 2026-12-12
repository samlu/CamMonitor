package com.a0soft.gphone.camonitor.security

import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.DefaultSecurityRepository
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import com.a0soft.gphone.camonitor.time.TimeProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.security.KeyPair
import java.util.concurrent.ConcurrentHashMap

class FakeTimeProvider : TimeProvider {
    var currentTime: Long = 1728723600000L
    override fun currentTimeMillis(): Long = currentTime
    override suspend fun delayMillis(timeMillis: Long) { currentTime += timeMillis }
}

class FakeSecurityRepository(
    private val timeProvider: FakeTimeProvider
) {
    val keyPair: KeyPair = CryptoUtils.generateSoftwareEcKeyPair()
    val pairedDevices = mutableListOf<PairedDevice>()
    private val seenNonces = ConcurrentHashMap<String, Long>()
    var activeOtp: String? = null
    var myDeviceId: String = "my-camera-id"

    fun verifyEnvelope(timestamp: Long, nonce: String, senderId: String, recipientId: String = myDeviceId): Boolean {
        if (recipientId != myDeviceId) return false
        val now = timeProvider.currentTimeMillis()
        if (timestamp <= 0L || timestamp < now - DefaultSecurityRepository.TIMESTAMP_TOLERANCE_MS || timestamp > now + DefaultSecurityRepository.TIMESTAMP_TOLERANCE_MS) {
            return false
        }
        // Fail-closed nonce cap (never evict unexpired nonces!)
        if (seenNonces.size >= ProtocolV2.MAX_SEEN_NONCES) {
            val cutoff = now - ProtocolV2.NONCE_RETENTION_MS
            seenNonces.entries.removeIf { it.value < cutoff }
            if (seenNonces.size >= ProtocolV2.MAX_SEEN_NONCES) {
                return false
            }
        }
        if (seenNonces.putIfAbsent(nonce, timestamp) != null) {
            return false
        }
        if (pairedDevices.none { it.deviceId == senderId } && activeOtp == null) {
            seenNonces.remove(nonce)
            return false
        }
        return true
    }
}

class AntiReplayTest {

    private lateinit var fakeTimeProvider: FakeTimeProvider
    private lateinit var securityRepo: FakeSecurityRepository

    @Before
    fun setup() {
        fakeTimeProvider = FakeTimeProvider()
        securityRepo = FakeSecurityRepository(fakeTimeProvider)
        securityRepo.pairedDevices.add(
            PairedDevice("pb-1", "Viewer 1", "key1", fakeTimeProvider.currentTimeMillis(), role = PairedDevice.ROLE_VIEWER)
        )
    }

    @Test
    fun testValidEnvelopeWithinWindow_Passes() {
        val timestamp = fakeTimeProvider.currentTimeMillis()
        assertTrue(securityRepo.verifyEnvelope(timestamp, "unique-nonce-1", "pb-1"))
    }

    @Test
    fun testEnvelopeWithinExtendedDriftWindow_Passes() {
        val past60s = fakeTimeProvider.currentTimeMillis() - 60_000L
        assertTrue(securityRepo.verifyEnvelope(past60s, "nonce-drift-past", "pb-1"))

        val future60s = fakeTimeProvider.currentTimeMillis() + 60_000L
        assertTrue(securityRepo.verifyEnvelope(future60s, "nonce-drift-future", "pb-1"))
    }

    @Test
    fun testExpiredAndFutureEnvelopes_Rejected() {
        assertFalse(securityRepo.verifyEnvelope(fakeTimeProvider.currentTimeMillis() - 121_000L, "old", "pb-1"))
        assertFalse(securityRepo.verifyEnvelope(fakeTimeProvider.currentTimeMillis() + 125_000L, "future", "pb-1"))
        assertFalse(securityRepo.verifyEnvelope(Long.MIN_VALUE, "min", "pb-1"))
        assertFalse(securityRepo.verifyEnvelope(0L, "zero", "pb-1"))
        assertFalse(securityRepo.verifyEnvelope(-1000L, "neg", "pb-1"))
    }

    @Test
    fun testDuplicateNonce_Rejected() {
        val timestamp = fakeTimeProvider.currentTimeMillis()
        assertTrue(securityRepo.verifyEnvelope(timestamp, "dup-nonce", "pb-1"))
        assertFalse(securityRepo.verifyEnvelope(timestamp, "dup-nonce", "pb-1"))
    }

    @Test
    fun testFailClosedNonceCapRefusesUnexpiredOverflowAndRecoversAfterTtl() {
        val ts = fakeTimeProvider.currentTimeMillis()
        for (i in 0 until ProtocolV2.MAX_SEEN_NONCES) {
            assertTrue("Nonce #$i must be accepted", securityRepo.verifyEnvelope(ts, "n-$i", "pb-1"))
        }
        // 2001st unexpired nonce must fail closed AND first nonce must remain protected against replay
        assertFalse("Overflow beyond MAX_SEEN_NONCES must fail closed", securityRepo.verifyEnvelope(ts, "n-overflow", "pb-1"))
        assertFalse("Earliest unexpired nonce must NOT be evicted", securityRepo.verifyEnvelope(ts, "n-0", "pb-1"))

        // Advance time past retention window -> expired nonces purge and new packets succeed
        fakeTimeProvider.currentTime += ProtocolV2.NONCE_RETENTION_MS + 5_000L
        assertTrue(securityRepo.verifyEnvelope(fakeTimeProvider.currentTimeMillis(), "n-after-ttl", "pb-1"))
    }

    @Test
    fun testConcurrentDuplicateNonce_AtomicDeduplication() {
        val timestamp = fakeTimeProvider.currentTimeMillis()
        val targetNonce = "concurrent-race-nonce"
        val threadCount = 8
        val executor = java.util.concurrent.Executors.newFixedThreadPool(threadCount)
        val latch = java.util.concurrent.CountDownLatch(threadCount)
        val acceptedCount = java.util.concurrent.atomic.AtomicInteger(0)

        for (i in 0 until threadCount) {
            executor.execute {
                try {
                    if (securityRepo.verifyEnvelope(timestamp, targetNonce, "pb-1")) {
                        acceptedCount.incrementAndGet()
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        executor.shutdown()
        assertEquals(1, acceptedCount.get())
    }
}
