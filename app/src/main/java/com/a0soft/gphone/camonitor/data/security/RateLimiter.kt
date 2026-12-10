package com.a0soft.gphone.camonitor.data.security

/**
 * Pure JVM-testable per-peer token bucket + authentication-failure cooldown limiter
 * protecting signaling endpoints from public-broker packet floods and CPU/log exhaustion.
 */
class PeerRateLimiter(
    private val maxBurstTokens: Double = 60.0,
    private val refillTokensPerSec: Double = 30.0,
    private val failureThreshold: Int = 10,
    private val failureWindowMs: Long = 10_000L,
    private val cooldownMs: Long = 5_000L,
    private val maxTrackedKeys: Int = 64
) {
    private data class BucketState(
        var tokens: Double,
        var lastRefillMs: Long,
        var consecutiveFailures: Int = 0,
        var firstFailureMs: Long = 0L,
        var cooldownUntilMs: Long = 0L,
        var lastSeenMs: Long = 0L
    )

    private val lock = Any()
    private val states = LinkedHashMap<String, BucketState>(16, 0.75f, true)

    /**
     * Returns true if a message from [key] should be processed, or false if rate-limited / in cooldown.
     */
    fun tryAcquire(key: String, nowMs: Long): Boolean = synchronized(lock) {
        val state = getOrCreateStateLocked(key, nowMs)
        state.lastSeenMs = nowMs

        if (nowMs < state.cooldownUntilMs) {
            return false
        }

        val elapsedMs = (nowMs - state.lastRefillMs).coerceAtLeast(0L)
        if (elapsedMs > 0L) {
            val added = (elapsedMs / 1000.0) * refillTokensPerSec
            state.tokens = (state.tokens + added).coerceAtMost(maxBurstTokens)
            state.lastRefillMs = nowMs
        }

        if (state.tokens < 1.0) {
            return false
        }
        state.tokens -= 1.0
        true
    }

    /**
     * Records an authentication/decryption failure for [key]. Triggers a cooldown once
     * [failureThreshold] failures accumulate within [failureWindowMs].
     */
    fun recordAuthFailure(key: String, nowMs: Long): Boolean = synchronized(lock) {
        val state = getOrCreateStateLocked(key, nowMs)
        state.lastSeenMs = nowMs
        if (state.consecutiveFailures == 0 || (nowMs - state.firstFailureMs) > failureWindowMs) {
            state.consecutiveFailures = 1
            state.firstFailureMs = nowMs
        } else {
            state.consecutiveFailures += 1
        }
        if (state.consecutiveFailures >= failureThreshold) {
            state.cooldownUntilMs = nowMs + cooldownMs
            state.consecutiveFailures = 0
            return true
        }
        false
    }

    fun recordAuthSuccess(key: String) = synchronized(lock) {
        states[key]?.let {
            it.consecutiveFailures = 0
            it.firstFailureMs = 0L
            it.cooldownUntilMs = 0L
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            states.remove(key)
        }
    }

    fun clear() = synchronized(lock) {
        states.clear()
    }

    private fun getOrCreateStateLocked(key: String, nowMs: Long): BucketState {
        states[key]?.let { return it }
        if (states.size >= maxTrackedKeys) {
            val eldestKey = states.keys.firstOrNull()
            if (eldestKey != null) {
                states.remove(eldestKey)
            }
        }
        return BucketState(tokens = maxBurstTokens, lastRefillMs = nowMs, lastSeenMs = nowMs).also {
            states[key] = it
        }
    }
}
