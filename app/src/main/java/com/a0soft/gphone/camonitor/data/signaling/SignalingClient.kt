package com.a0soft.gphone.camonitor.data.signaling

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.config.BrokerConfig
import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.model.SignalingEnvelope
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.ActivePairingContext
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.PeerRateLimiter
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import com.a0soft.gphone.camonitor.data.security.SecurityRepository
import com.a0soft.gphone.camonitor.log.AppLogger
import com.a0soft.gphone.camonitor.time.DefaultTimeProvider
import com.a0soft.gphone.camonitor.time.TimeProvider
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.MqttClientSslConfig
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import com.hivemq.client.mqtt.mqtt3.message.subscribe.Mqtt3Subscribe
import com.hivemq.client.mqtt.mqtt3.message.subscribe.Mqtt3Subscription
import com.hivemq.client.mqtt.mqtt3.message.unsubscribe.Mqtt3Unsubscribe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Thread-safe lifecycle epoch gate preventing a delayed stopListening() from tearing down
 * a newer startListening()/forceReconnect() session (e.g. rapid Back -> switch camera).
 */
internal class SignalingLifecycleGate {
    private val lock = Any()

    @Volatile
    var isListeningWanted: Boolean = false
        private set

    private var epoch: Long = 0L

    fun currentEpoch(): Long = synchronized(lock) { epoch }

    fun beginStart(forceNewEpoch: Boolean = false): Long = synchronized(lock) {
        val wasWanted = isListeningWanted
        isListeningWanted = true
        if (!wasWanted || forceNewEpoch) {
            epoch += 1L
        }
        epoch
    }

    fun beginStop(): Long = synchronized(lock) {
        isListeningWanted = false
        epoch += 1L
        epoch
    }

    fun isStartStillActive(expectedEpoch: Long): Boolean = synchronized(lock) {
        isListeningWanted && epoch == expectedEpoch
    }

    fun shouldExecuteDisconnect(stopEpoch: Long): Boolean = synchronized(lock) {
        !isListeningWanted && epoch == stopEpoch
    }
}

interface SignalingClient {
    val incomingMessages: SharedFlow<Pair<String, SignalingMessage>>
    val isConnectedFlow: StateFlow<Boolean>
    val activeBrokerHostFlow: StateFlow<String>

    suspend fun startListening(preferredBrokerHost: String? = null): Boolean
    suspend fun forceReconnect(preferredBrokerHost: String? = null): Boolean
    suspend fun refreshSubscriptions()
    suspend fun stopListening()
    fun stopListeningAsync() {}
    fun close() {}

    suspend fun sendPairedMessage(recipient: PairedDevice, message: SignalingMessage): Boolean
    suspend fun sendPairRequest(
        paDeviceId: String,
        otp: String,
        message: SignalingMessage.PairRequest
    ): Boolean
    suspend fun sendPairConfirm(
        pbDeviceId: String,
        otp: String,
        message: SignalingMessage.PairConfirm
    ): Boolean
}

internal sealed class TopicBinding {
    data class PairedPeer(val device: PairedDevice) : TopicBinding()
    object PairRequestInbox : TopicBinding()
    data class PairConfirmInbox(val paDeviceId: String, val paPkHash: String) : TopicBinding()
}

private data class IncomingMqttFrame(
    val topic: String,
    val payloadBytes: ByteArray
)

class MqttSignalingClient(
    private val securityRepository: SecurityRepository,
    context: Context? = null,
    private val timeProvider: TimeProvider = DefaultTimeProvider()
) : SignalingClient {

    private val tag = "MqttSignalingClient"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _incomingMessages = MutableSharedFlow<Pair<String, SignalingMessage>>(extraBufferCapacity = 64)
    override val incomingMessages: SharedFlow<Pair<String, SignalingMessage>> = _incomingMessages.asSharedFlow()

    private val _isConnectedFlow = MutableStateFlow(false)
    override val isConnectedFlow: StateFlow<Boolean> = _isConnectedFlow.asStateFlow()

    private val _activeBrokerHostFlow = MutableStateFlow(PRIMARY_BROKER_HOST)
    override val activeBrokerHostFlow: StateFlow<String> = _activeBrokerHostFlow.asStateFlow()

    @Volatile
    private var activeClient: Mqtt3AsyncClient? = null
    private val clientGeneration = AtomicLong(0L)
    private val lifecycleGate = SignalingLifecycleGate()
    private val isListeningWanted: Boolean get() = lifecycleGate.isListeningWanted
    private val inFlightConnectJob = AtomicReference<Job?>(null)
    @Volatile
    private var preferredBrokerHost: String? = null
    private val jobLock = Any()
    private val reconnectJob = AtomicReference<Job?>(null)
    private val rolloverJob = AtomicReference<Job?>(null)
    @Volatile
    private var lastSyncedDayBucket: Long = Long.MIN_VALUE
    private val connectMutex = Mutex()
    private val subscriptionMutex = Mutex()

    private val topicBindings = ConcurrentHashMap<String, TopicBinding>()
    private val subscribedTopics = ConcurrentHashMap.newKeySet<String>()
    private val rateLimiter = PeerRateLimiter()
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Bounded incoming frame queue + fixed worker pool (defends against unbounded coroutine fan-out DoS)
    private val incomingChannel = Channel<IncomingMqttFrame>(
        capacity = INCOMING_CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    companion object {
        const val PRIMARY_BROKER_HOST = AppConfig.PRIMARY_BROKER_HOST
        const val PRIMARY_BROKER_PORT = AppConfig.PRIMARY_BROKER_PORT
        const val SECONDARY_BROKER_HOST = AppConfig.SECONDARY_BROKER_HOST
        const val SECONDARY_BROKER_PORT = AppConfig.SECONDARY_BROKER_PORT
        const val PUBLISH_TIMEOUT_MS = 5_000L
        const val INCOMING_CHANNEL_CAPACITY = 128
        const val WORKER_COUNT = 2
        const val ROLLOVER_CHECK_INTERVAL_MIN = 15L

        /**
         * Returns the allowlisted broker list ordered with [preferredHost] first (if allowlisted),
         * followed by the remaining configured brokers for failover.
         */
        fun resolveBrokerOrder(
            preferredHost: String?,
            brokers: List<BrokerConfig> = AppConfig.SIGNALING_BROKERS
        ): List<BrokerConfig> {
            val normalized = preferredHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val primaryFirst = brokers.sortedByDescending { it.primary }
            if (normalized == null) return primaryFirst
            val matched = primaryFirst.firstOrNull { it.host.equals(normalized, ignoreCase = true) }
                ?: return primaryFirst
            return listOf(matched) + primaryFirst.filterNot { it.host.equals(matched.host, ignoreCase = true) }
        }

        /**
         * Returns the alternate allowlisted broker host (for Viewer failover on CameraTimeout).
         */
        fun alternateBrokerHost(
            currentHost: String,
            brokers: List<BrokerConfig> = AppConfig.SIGNALING_BROKERS
        ): String? {
            return brokers.firstOrNull { !it.host.equals(currentHost, ignoreCase = true) }?.host
        }

        /**
         * Resolves IPv4-first socket candidates while preserving [canonicalHost] on the
         * [InetSocketAddress] so Netty's SslHandler emits the proper TLS SNI extension.
         */
        fun buildSniSocketAddress(canonicalHost: String, addressBytes: ByteArray, port: Int): InetSocketAddress {
            val namedInet = InetAddress.getByAddress(canonicalHost, addressBytes)
            return InetSocketAddress(namedInet, port)
        }
    }

    init {
        repeat(WORKER_COUNT) {
            scope.launch {
                for (frame in incomingChannel) {
                    processIncomingFrame(frame)
                }
            }
        }

        context?.let { ctx ->
            try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        AppLogger.i(tag, "Network available callback received")
                        if (isListeningWanted && !_isConnectedFlow.value) {
                            reconnectJob.getAndSet(null)?.cancel()
                            triggerReconnectLoop()
                        }
                    }

                    override fun onLost(network: Network) {
                        AppLogger.w(tag, "Network lost callback received")
                        _isConnectedFlow.value = false
                    }
                }
                cm?.registerNetworkCallback(request, cb)
                connectivityManager = cm
                networkCallback = cb
                AppLogger.d(tag, "Connectivity network callback registered successfully")
            } catch (e: Exception) {
                AppLogger.w(tag, "Unable to register network callback: ${e.message}")
            }
        }
    }

    override suspend fun startListening(preferredBrokerHost: String?): Boolean {
        val normalizedPreferred = preferredBrokerHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val brokerChanged = normalizedPreferred != null &&
            !normalizedPreferred.equals(_activeBrokerHostFlow.value, ignoreCase = true)
        if (normalizedPreferred != null) {
            this.preferredBrokerHost = normalizedPreferred
        }
        val myEpoch = lifecycleGate.beginStart(forceNewEpoch = brokerChanged)
        if (brokerChanged) {
            inFlightConnectJob.getAndSet(null)?.cancel()
        }

        val success = connectWithRetry(forceNew = brokerChanged, expectedEpoch = myEpoch)
        if (!success && lifecycleGate.isStartStillActive(myEpoch)) {
            triggerReconnectLoop()
        } else if (success && lifecycleGate.isStartStillActive(myEpoch)) {
            ensureRolloverWatcher()
        }
        return success
    }

    override suspend fun forceReconnect(preferredBrokerHost: String?): Boolean {
        val normalizedPreferred = preferredBrokerHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedPreferred != null) {
            this.preferredBrokerHost = normalizedPreferred
        }
        val myEpoch = lifecycleGate.beginStart(forceNewEpoch = true)
        reconnectJob.getAndSet(null)?.cancel()
        inFlightConnectJob.getAndSet(null)?.cancel()
        val success = connectWithRetry(forceNew = true, expectedEpoch = myEpoch)
        if (!success && lifecycleGate.isStartStillActive(myEpoch)) {
            triggerReconnectLoop()
        } else if (success && lifecycleGate.isStartStillActive(myEpoch)) {
            ensureRolloverWatcher()
        }
        return success
    }

    override suspend fun refreshSubscriptions() {
        val client = activeClient ?: return
        if (!_isConnectedFlow.value || !client.state.isConnected) return
        val gen = clientGeneration.get()
        syncSubscriptions(client, gen)
    }

    private fun ensureRolloverWatcher() {
        synchronized(jobLock) {
            if (rolloverJob.get()?.isActive == true) return
            val job = scope.launch {
                while (isActive && isListeningWanted) {
                    delay(ROLLOVER_CHECK_INTERVAL_MIN.minutes)
                    if (!isListeningWanted) break
                    val currentBucket = ProtocolV2.dayBucketFor(timeProvider.currentTimeMillis())
                    if (currentBucket != lastSyncedDayBucket && _isConnectedFlow.value) {
                        AppLogger.i(tag, "UTC day bucket rolled over ($lastSyncedDayBucket -> $currentBucket); refreshing v2 topics")
                        refreshSubscriptions()
                    }
                }
            }
            rolloverJob.getAndSet(job)?.cancel()
        }
    }

    private suspend fun resolveSocketCandidates(host: String, port: Int): List<InetSocketAddress> =
        withContext(Dispatchers.IO) {
            try {
                val addresses = InetAddress.getAllByName(host)
                val ipv4List = addresses.filterIsInstance<Inet4Address>()
                    .map { buildSniSocketAddress(host, it.address, port) }
                val ipv6List = addresses.filterIsInstance<Inet6Address>()
                    .map { buildSniSocketAddress(host, it.address, port) }
                val candidates = ipv4List + ipv6List
                if (candidates.isNotEmpty()) {
                    AppLogger.d(tag, "Resolved $host:$port candidates (${ipv4List.size} IPv4, ${ipv6List.size} IPv6)")
                    candidates
                } else {
                    listOf(InetSocketAddress.createUnresolved(host, port))
                }
            } catch (e: Exception) {
                AppLogger.w(tag, "Failed DNS resolution for $host: ${e.message}, using unresolved hostname")
                listOf(InetSocketAddress.createUnresolved(host, port))
            }
        }

    private suspend fun connectWithRetry(
        forceNew: Boolean = false,
        expectedEpoch: Long = lifecycleGate.currentEpoch()
    ): Boolean = connectMutex.withLock {
        if (!lifecycleGate.isStartStillActive(expectedEpoch)) return@withLock false
        val currentClient = activeClient
        if (!forceNew && _isConnectedFlow.value && currentClient != null && currentClient.state.isConnected) {
            syncSubscriptions(currentClient, clientGeneration.get())
            return@withLock true
        }

        try {
            activeClient?.disconnect()
        } catch (_: Exception) {}
        activeClient = null
        subscribedTopics.clear()

        val currentGen = clientGeneration.incrementAndGet()
        val brokers = resolveBrokerOrder(preferredBrokerHost)

        for (broker in brokers) {
            if (!lifecycleGate.isStartStillActive(expectedEpoch)) return@withLock false
            val canonicalHost = broker.host
            val port = broker.tlsPort
            val candidates = resolveSocketCandidates(canonicalHost, port)
            AppLogger.i(tag, "Attempting TLS connection to $canonicalHost:$port (${candidates.size} candidates, gen=$currentGen)...")

            for (socketAddr in candidates) {
                if (!lifecycleGate.isStartStillActive(expectedEpoch)) return@withLock false
                val attemptJob = Job(currentCoroutineContext()[Job])
                inFlightConnectJob.set(attemptJob)
                val success = try {
                    withContext(attemptJob) {
                        withTimeoutOrNull(8000.milliseconds) {
                            attemptConnect(
                                socketAddress = socketAddr,
                                expectedHost = canonicalHost,
                                generation = currentGen,
                                expectedEpoch = expectedEpoch
                            )
                        } ?: false
                    }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    AppLogger.d(tag, "Aborted superseded TLS connect attempt for $canonicalHost (gen=$currentGen)")
                    false
                } catch (e: Exception) {
                    AppLogger.w(tag, "TLS connection error for $canonicalHost ($socketAddr): ${e.message}")
                    false
                } finally {
                    inFlightConnectJob.compareAndSet(attemptJob, null)
                    attemptJob.cancel()
                }
                if (success) {
                    if (!lifecycleGate.isStartStillActive(expectedEpoch)) {
                        try { activeClient?.disconnect() } catch (_: Exception) {}
                        activeClient = null
                        _isConnectedFlow.value = false
                        return@withLock false
                    }
                    AppLogger.i(tag, "Connected via TLS to $canonicalHost:$port (gen=$currentGen)")
                    _activeBrokerHostFlow.value = canonicalHost
                    _isConnectedFlow.value = true
                    return@withLock true
                }
            }
            AppLogger.w(tag, "All TLS candidates failed for broker $canonicalHost:$port (gen=$currentGen)")
        }

        AppLogger.w(tag, "All configured MQTT brokers failed (gen=$currentGen)")
        _isConnectedFlow.value = false
        return@withLock false
    }

    private suspend fun attemptConnect(
        socketAddress: InetSocketAddress,
        expectedHost: String,
        generation: Long,
        expectedEpoch: Long
    ): Boolean {
        val connectedClient = suspendCancellableCoroutine<Mqtt3AsyncClient?> { continuation ->
            val clientId = CryptoUtils.generateOpaqueClientId()
            var hasEverConnected = false

            val sslConfig = MqttClientSslConfig.builder()
                .hostnameVerifier { _, session ->
                    HttpsURLConnection.getDefaultHostnameVerifier().verify(expectedHost, session)
                }
                .build()

            val newClient = MqttClient.builder()
                .useMqttVersion3()
                .identifier(clientId)
                .serverAddress(socketAddress)
                .sslConfig(sslConfig)
                .addConnectedListener {
                    if (generation == clientGeneration.get()) {
                        hasEverConnected = true
                        AppLogger.i(tag, "MQTT connected callback (gen=$generation, broker=$expectedHost)")
                    }
                }
                .addDisconnectedListener { context ->
                    if (generation == clientGeneration.get() && hasEverConnected) {
                        AppLogger.w(tag, "MQTT disconnected (gen=$generation, broker=$expectedHost): ${context.cause.message}")
                        _isConnectedFlow.value = false
                        subscribedTopics.clear()
                        if (isListeningWanted) {
                            triggerReconnectLoop()
                        }
                    }
                }
                .buildAsync()

            continuation.invokeOnCancellation {
                try {
                    newClient.disconnect()
                } catch (_: Exception) {}
            }

            try {
                newClient.connectWith()
                    .cleanSession(true)
                    .keepAlive(AppConfig.SIGNALING_KEEP_ALIVE_SEC)
                    .send()
                    .whenComplete { _, connectError ->
                        if (!continuation.isActive) {
                            try { newClient.disconnect() } catch (_: Exception) {}
                            return@whenComplete
                        }
                        if (connectError != null) {
                            AppLogger.w(tag, "Failed connecting to $expectedHost ($socketAddress, gen=$generation): ${connectError.message}")
                            try { newClient.disconnect() } catch (_: Exception) {}
                            continuation.resume(null)
                        } else {
                            continuation.resume(newClient)
                        }
                    }
            } catch (e: Exception) {
                AppLogger.e(tag, "Exception during connection attempt to $expectedHost", e)
                try { newClient.disconnect() } catch (_: Exception) {}
                if (continuation.isActive) continuation.resume(null)
            }
        } ?: return false

        if (generation != clientGeneration.get() || !lifecycleGate.isStartStillActive(expectedEpoch)) {
            try { connectedClient.disconnect() } catch (_: Exception) {}
            return false
        }

        activeClient = connectedClient
        subscribedTopics.clear()
        val subOk = syncSubscriptions(connectedClient, generation)
        if (!subOk) {
            try { connectedClient.disconnect() } catch (_: Exception) {}
            if (activeClient === connectedClient) {
                activeClient = null
            }
            _isConnectedFlow.value = false
            return false
        }
        return true
    }

    private fun computeDesiredBindings(nowMs: Long): Map<String, TopicBinding> {
        val desired = LinkedHashMap<String, TopicBinding>()
        val selfId = securityRepository.getDeviceId()
        val selfPriv = securityRepository.getKeyPair().private

        for (peer in securityRepository.getPairedDevices()) {
            try {
                val peerPub = CryptoUtils.publicKeyFromBase64(peer.publicKeyBase64)
                val mailboxKey = CryptoUtils.derivePairMailboxKey(selfPriv, peerPub)
                val topics = ProtocolV2.derivePairedRxTopicsWindow(mailboxKey, selfId, nowMs)
                for (t in topics) {
                    desired[t] = TopicBinding.PairedPeer(peer)
                }
            } catch (e: Exception) {
                AppLogger.w(tag, "Failed deriving v2 topics for peer ${peer.deviceId}: ${e.message}")
            }
        }

        when (val pairing = securityRepository.getActivePairingContext()) {
            is ActivePairingContext.CameraPairing -> {
                val pairTopicKey = CryptoUtils.derivePairTopicKey(pairing.otp)
                val paTopic = ProtocolV2.derivePairPaRxTopic(pairTopicKey, selfId)
                desired[paTopic] = TopicBinding.PairRequestInbox
            }
            is ActivePairingContext.ViewerPairing -> {
                val pairTopicKey = CryptoUtils.derivePairTopicKey(pairing.otp)
                val pbTopic = ProtocolV2.derivePairPbRxTopic(pairTopicKey, pairing.expectedPaDeviceId, selfId)
                desired[pbTopic] = TopicBinding.PairConfirmInbox(
                    paDeviceId = pairing.expectedPaDeviceId,
                    paPkHash = pairing.expectedPaPkHash
                )
            }
            null -> Unit
        }
        return desired
    }

    private suspend fun syncSubscriptions(client: Mqtt3AsyncClient, generation: Long): Boolean =
        subscriptionMutex.withLock {
            if (generation != clientGeneration.get() || !client.state.isConnected) return@withLock false
            val nowMs = timeProvider.currentTimeMillis()
            val desired = computeDesiredBindings(nowMs)
            lastSyncedDayBucket = ProtocolV2.dayBucketFor(nowMs)

            // Update topic binding lookup table first so incoming callbacks resolve immediately
            topicBindings.clear()
            topicBindings.putAll(desired)

            val toUnsubscribe = subscribedTopics.filter { it !in desired.keys }
            val toSubscribe = desired.keys.filter { it !in subscribedTopics }

            // Reset pairing rate-limit buckets whenever a fresh pairing inbox topic is subscribed
            // so prior-session auth failures cannot carry over into a new OTP pairing attempt.
            for (topic in toSubscribe) {
                when (desired[topic]) {
                    TopicBinding.PairRequestInbox -> rateLimiter.remove("pairing:req")
                    is TopicBinding.PairConfirmInbox -> rateLimiter.remove("pairing:confirm")
                    else -> Unit
                }
            }

            if (toUnsubscribe.isNotEmpty()) {
                try {
                    val builder = Mqtt3Unsubscribe.builder().topicFilter(toUnsubscribe.first())
                    for (i in 1 until toUnsubscribe.size) {
                        builder.addTopicFilter(toUnsubscribe[i])
                    }
                    val unsub = builder.build()
                    withTimeoutOrNull(4_000L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            client.unsubscribe(unsub).whenComplete { _, _ ->
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                    }
                    subscribedTopics.removeAll(toUnsubscribe.toSet())
                } catch (e: Exception) {
                    AppLogger.w(tag, "Unsubscribe error for stale topics: ${e.message}")
                }
            }

            if (toSubscribe.isEmpty()) return@withLock true

            // Batch all opaque topic filters into a single MQTT SUBSCRIBE packet (1 RTT vs N RTTs)
            val subscriptions = toSubscribe.map { topic ->
                Mqtt3Subscription.builder()
                    .topicFilter(topic)
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .build()
            }
            val subscribeMsg = Mqtt3Subscribe.builder()
                .addSubscriptions(subscriptions)
                .build()

            val subOk = withTimeoutOrNull(5_000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    client.subscribe(subscribeMsg) { publish ->
                        val rawBytes = publish.payloadAsBytes
                        if (rawBytes.size > ProtocolV2.MAX_MQTT_PAYLOAD_BYTES) {
                            return@subscribe
                        }
                        incomingChannel.trySend(
                            IncomingMqttFrame(
                                topic = publish.topic.toString(),
                                payloadBytes = rawBytes
                            )
                        )
                    }.whenComplete { _, err ->
                        if (cont.isActive) cont.resume(err == null)
                    }
                }
            } ?: false

            if (!subOk) {
                AppLogger.e(tag, "Failed subscribing to ${toSubscribe.size} opaque topics (gen=$generation)")
                return@withLock false
            }
            subscribedTopics.addAll(toSubscribe)

            AppLogger.i(tag, "Synced ${subscribedTopics.size} opaque v2 topic subscriptions in 1 batch (gen=$generation)")
            true
        }

    private fun triggerReconnectLoop() {
        val expectedEpoch = lifecycleGate.currentEpoch()
        if (!lifecycleGate.isStartStillActive(expectedEpoch)) return
        synchronized(jobLock) {
            if (reconnectJob.get()?.isActive == true) return
            val job = scope.launch {
                var delayMs = 2000L
                while (isActive && lifecycleGate.isStartStillActive(expectedEpoch) && !_isConnectedFlow.value) {
                    AppLogger.i(tag, "Scheduled reconnect in ${delayMs}ms...")
                    delay(delayMs.milliseconds)
                    if (!isActive || !lifecycleGate.isStartStillActive(expectedEpoch) || _isConnectedFlow.value) break

                    val success = connectWithRetry(expectedEpoch = expectedEpoch)
                    if (success) {
                        AppLogger.i(tag, "Reconnection successfully restored signaling on ${_activeBrokerHostFlow.value}")
                        ensureRolloverWatcher()
                        break
                    }
                    delayMs = (delayMs * 2).coerceAtMost(AppConfig.SIGNALING_MAX_RECONNECT_BACKOFF_MS)
                }
            }
            reconnectJob.getAndSet(job)?.cancel()
        }
    }

    private suspend fun processIncomingFrame(frame: IncomingMqttFrame) {
        try {
            val binding = topicBindings[frame.topic] ?: return
            val nowMs = timeProvider.currentTimeMillis()
            val rateKey = when (binding) {
                is TopicBinding.PairedPeer -> binding.device.deviceId
                TopicBinding.PairRequestInbox -> "pairing:req"
                is TopicBinding.PairConfirmInbox -> "pairing:confirm"
            }

            if (!rateLimiter.tryAcquire(rateKey, nowMs)) {
                return
            }

            val maxAllowedBytes = when (binding) {
                is TopicBinding.PairedPeer -> ProtocolV2.MAX_MQTT_PAYLOAD_BYTES
                TopicBinding.PairRequestInbox, is TopicBinding.PairConfirmInbox -> ProtocolV2.MAX_PAIR_PAYLOAD_BYTES
            }
            if (frame.payloadBytes.size > maxAllowedBytes) {
                rateLimiter.recordAuthFailure(rateKey, nowMs)
                return
            }

            val rawJson = String(frame.payloadBytes, Charsets.UTF_8)
            val envelope = SignalingEnvelope.fromJson(rawJson)
            if (envelope == null) {
                rateLimiter.recordAuthFailure(rateKey, nowMs)
                return
            }

            when (binding) {
                is TopicBinding.PairedPeer -> {
                    val peer = binding.device
                    val peerPub = CryptoUtils.publicKeyFromBase64(peer.publicKeyBase64)
                    val encKey = CryptoUtils.deriveEcdhEncKey(
                        privateKey = securityRepository.getKeyPair().private,
                        publicKey = peerPub,
                        senderId = peer.deviceId,
                        recipientId = securityRepository.getDeviceId()
                    )
                    val decryptedJson = securityRepository.verifyAndDecryptE2eeEnvelope(envelope, peer, encKey)
                    if (decryptedJson == null) {
                        if (rateLimiter.recordAuthFailure(rateKey, nowMs)) {
                            AppLogger.w(tag, "Peer ${peer.deviceId} hit auth failure cooldown")
                        }
                        return
                    }
                    rateLimiter.recordAuthSuccess(rateKey)
                    val message = SignalingMessage.fromJson(decryptedJson) ?: return
                    if (message is SignalingMessage.PairRequest || message is SignalingMessage.PairConfirm) {
                        AppLogger.w(tag, "Dropped pairing message arriving on paired E2EE topic from ${peer.deviceId}")
                        return
                    }
                    if (message is SignalingMessage.Offer &&
                        !securityRepository.acceptOfferTimestamp(peer.deviceId, envelope.timestamp)
                    ) {
                        AppLogger.w(tag, "Dropped replayed/stale Offer from ${peer.deviceId} (ts=${envelope.timestamp})")
                        return
                    }
                    AppLogger.i(tag, "Received verified v2 [${message.javaClass.simpleName}] from ${peer.deviceId}")
                    _incomingMessages.emit(peer.deviceId to message)
                }

                TopicBinding.PairRequestInbox -> {
                    val ctx = securityRepository.getActivePairingContext() as? ActivePairingContext.CameraPairing
                        ?: return
                    val otpReqKey = CryptoUtils.deriveOtpReqKey(ctx.otp)
                    val verified = securityRepository.verifyAndDecryptPairRequestEnvelope(envelope, otpReqKey)
                    if (verified == null) {
                        rateLimiter.recordAuthFailure(rateKey, nowMs)
                        return
                    }
                    rateLimiter.recordAuthSuccess(rateKey)
                    AppLogger.i(tag, "Received verified v2 [PairRequest] from ${verified.first}")
                    _incomingMessages.emit(verified)
                }

                is TopicBinding.PairConfirmInbox -> {
                    val ctx = securityRepository.getActivePairingContext() as? ActivePairingContext.ViewerPairing
                        ?: return
                    if (ctx.expectedPaDeviceId != binding.paDeviceId) return
                    val otpConfirmKey = CryptoUtils.deriveOtpConfirmKey(ctx.otp)
                    val confirm = securityRepository.verifyAndDecryptPairConfirmEnvelope(
                        envelope = envelope,
                        expectedPaDeviceId = ctx.expectedPaDeviceId,
                        expectedPaPkHash = ctx.expectedPaPkHash,
                        otpConfirmKey = otpConfirmKey
                    )
                    if (confirm == null) {
                        rateLimiter.recordAuthFailure(rateKey, nowMs)
                        return
                    }
                    rateLimiter.recordAuthSuccess(rateKey)
                    AppLogger.i(tag, "Received verified v2 [PairConfirm] from ${confirm.paDeviceId}")
                    _incomingMessages.emit(confirm.paDeviceId to confirm)
                }
            }
        } catch (e: Exception) {
            AppLogger.w(tag, "Error processing incoming signaling frame: ${e.message}")
        }
    }

    private suspend fun awaitConnection(timeoutMs: Long = 10_000L): Boolean {
        val expectedEpoch = lifecycleGate.currentEpoch()
        if (!lifecycleGate.isStartStillActive(expectedEpoch)) return false
        val currentClient = activeClient
        if (_isConnectedFlow.value && currentClient != null && currentClient.state.isConnected) return true
        val connectedNow = connectWithRetry(forceNew = false, expectedEpoch = expectedEpoch)
        if (connectedNow) return true
        if (!lifecycleGate.isStartStillActive(expectedEpoch)) return false
        return withTimeoutOrNull(timeoutMs.milliseconds) {
            _isConnectedFlow.first { it }
        } ?: false
    }

    private suspend fun publishEnvelope(targetTopic: String, envelope: SignalingEnvelope, label: String): Boolean {
        if (!lifecycleGate.isListeningWanted) return false
        val startPublish = System.currentTimeMillis()
        var connected = awaitConnection(7000L)
        if (!connected && lifecycleGate.isListeningWanted) {
            AppLogger.w(tag, "First awaitConnection failed before publishing $label, retrying...")
            connected = awaitConnection(5000L)
        }
        if (!connected || !lifecycleGate.isListeningWanted) {
            AppLogger.e(tag, "Cannot publish $label: MQTT not connected")
            return false
        }

        val payload = envelope.toJson().toByteArray(Charsets.UTF_8)
        val firstOk = publishOnce(activeClient, targetTopic, payload, startPublish, label)
        if (firstOk) return true

        // Zombie TCP socket or PUBACK timeout -> reconnect cleanly and retry once,
        // only if signaling is still desired (never resurrect MQTT after stopListeningAsync).
        if (!lifecycleGate.isListeningWanted) return false
        AppLogger.w(tag, "Reconnecting MQTT after $label publish failure/timeout...")
        val recovered = forceReconnect(_activeBrokerHostFlow.value)
        if (!recovered || !lifecycleGate.isListeningWanted) return false
        return publishOnce(activeClient, targetTopic, payload, System.currentTimeMillis(), label)
    }

    private suspend fun publishOnce(
        client: Mqtt3AsyncClient?,
        targetTopic: String,
        payload: ByteArray,
        startPublishMs: Long,
        label: String
    ): Boolean {
        if (client == null || !client.state.isConnected) {
            _isConnectedFlow.value = false
            return false
        }
        val result = withTimeoutOrNull(PUBLISH_TIMEOUT_MS.milliseconds) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                try {
                    client.publishWith()
                        .topic(targetTopic)
                        .qos(MqttQos.AT_LEAST_ONCE)
                        .payload(payload)
                        .send()
                        .whenComplete { _, throwable ->
                            val duration = System.currentTimeMillis() - startPublishMs
                            if (throwable != null) {
                                AppLogger.w(tag, "Failed publishing $label after ${duration}ms: ${throwable.message}")
                                _isConnectedFlow.value = false
                                if (continuation.isActive) continuation.resume(false)
                            } else {
                                AppLogger.d(tag, "Published $label (${payload.size}B in ${duration}ms)")
                                if (continuation.isActive) continuation.resume(true)
                            }
                        }
                } catch (e: Exception) {
                    AppLogger.w(tag, "Exception publishing $label: ${e.message}")
                    _isConnectedFlow.value = false
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        }
        if (result == null) {
            AppLogger.w(tag, "Publish timed out after ${PUBLISH_TIMEOUT_MS}ms for $label")
            _isConnectedFlow.value = false
            return false
        }
        return result
    }

    override suspend fun sendPairedMessage(recipient: PairedDevice, message: SignalingMessage): Boolean {
        val selfId = securityRepository.getDeviceId()
        val selfPriv = securityRepository.getKeyPair().private
        val remotePub = CryptoUtils.publicKeyFromBase64(recipient.publicKeyBase64)
        val encKey = CryptoUtils.deriveEcdhEncKey(selfPriv, remotePub, senderId = selfId, recipientId = recipient.deviceId)
        val mailboxKey = CryptoUtils.derivePairMailboxKey(selfPriv, remotePub)
        val nowMs = timeProvider.currentTimeMillis()
        val dayBucket = ProtocolV2.dayBucketFor(nowMs)
        val targetTopic = ProtocolV2.derivePairedRxTopic(mailboxKey, recipient.deviceId, dayBucket)
        val tsOverride = if (message is SignalingMessage.Offer) {
            securityRepository.nextOfferTimestamp(recipient.deviceId)
        } else null
        val envelope = securityRepository.createE2eeEnvelope(
            recipientId = recipient.deviceId,
            plaintextJson = message.toJson(),
            encKey = encKey,
            timestampOverride = tsOverride
        )
        return publishEnvelope(targetTopic, envelope, message.javaClass.simpleName)
    }

    override suspend fun sendPairRequest(
        paDeviceId: String,
        otp: String,
        message: SignalingMessage.PairRequest
    ): Boolean {
        val otpReqKey = CryptoUtils.deriveOtpReqKey(otp)
        val pairTopicKey = CryptoUtils.derivePairTopicKey(otp)
        val targetTopic = ProtocolV2.derivePairPaRxTopic(pairTopicKey, paDeviceId)
        val envelope = securityRepository.createPairRequestEnvelope(paDeviceId, message.toJson(), otpReqKey)
        return publishEnvelope(targetTopic, envelope, "PairRequest")
    }

    override suspend fun sendPairConfirm(
        pbDeviceId: String,
        otp: String,
        message: SignalingMessage.PairConfirm
    ): Boolean {
        val otpConfirmKey = CryptoUtils.deriveOtpConfirmKey(otp)
        val pairTopicKey = CryptoUtils.derivePairTopicKey(otp)
        val targetTopic = ProtocolV2.derivePairPbRxTopic(pairTopicKey, securityRepository.getDeviceId(), pbDeviceId)
        val envelope = securityRepository.createPairConfirmEnvelope(pbDeviceId, message.toJson(), otpConfirmKey)
        return publishEnvelope(targetTopic, envelope, "PairConfirm")
    }

    private fun beginStopInternal(): Long {
        val stopEpoch = lifecycleGate.beginStop()
        synchronized(jobLock) {
            reconnectJob.getAndSet(null)?.cancel()
            rolloverJob.getAndSet(null)?.cancel()
        }
        inFlightConnectJob.getAndSet(null)?.cancel()
        return stopEpoch
    }

    private suspend fun disconnectIfEpochCurrent(stopEpoch: Long) {
        connectMutex.withLock {
            if (!lifecycleGate.shouldExecuteDisconnect(stopEpoch)) {
                AppLogger.d(
                    tag,
                    "Skipping stale MQTT disconnect (stopEpoch=$stopEpoch, current=${lifecycleGate.currentEpoch()}, wanted=$isListeningWanted)"
                )
                return@withLock
            }
            try {
                activeClient?.disconnect()
                activeClient = null
                subscribedTopics.clear()
                topicBindings.clear()
                _isConnectedFlow.value = false
                AppLogger.i(tag, "Disconnected from MQTT signaling")
            } catch (e: Exception) {
                AppLogger.w(tag, "Error during MQTT disconnect: ${e.message}")
            }
        }
    }

    override suspend fun stopListening() {
        val stopEpoch = beginStopInternal()
        disconnectIfEpochCurrent(stopEpoch)
    }

    override fun stopListeningAsync() {
        val stopEpoch = beginStopInternal()
        scope.launch {
            disconnectIfEpochCurrent(stopEpoch)
        }
    }

    override fun close() {
        beginStopInternal()
        networkCallback?.let { cb ->
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        connectivityManager = null
        runCatching { activeClient?.disconnect() }
        activeClient = null
        subscribedTopics.clear()
        topicBindings.clear()
        _isConnectedFlow.value = false
        incomingChannel.close()
        scope.cancel()
    }
}
