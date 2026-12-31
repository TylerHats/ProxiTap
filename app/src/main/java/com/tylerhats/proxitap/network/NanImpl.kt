package com.tylerhats.proxitap.network

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.tylerhats.proxitap.util.SecurityUtils
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class NanImpl(private val context: Context) : LocalNetworkManager {

    private val wifiAwareManager: WifiAwareManager? =
        context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    // Dedicated handler for NAN timeouts/retries (safe to purge on stop without dropping user toasts)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val toastHandler = Handler(Looper.getMainLooper())

    private val sessionGen = AtomicLong(0)
    private val discoveryGen = AtomicLong(0)
    private val lifecycleGen = AtomicLong(0)

    @Volatile
    private var awareSession: WifiAwareSession? = null
    @Volatile
    private var publishSession: PublishDiscoverySession? = null
    @Volatile
    private var subscribeSession: SubscribeDiscoverySession? = null
    @Volatile
    private var peerNetworkCallback: ConnectivityManager.NetworkCallback? = null

    private val hostPeerCallbacks = ConcurrentHashMap<PeerHandle, ConnectivityManager.NetworkCallback>()
    private val hostPeerRequestTimestamps = ConcurrentHashMap<PeerHandle, Long>()
    private val establishedPeers = ConcurrentHashMap.newKeySet<PeerHandle>()
    val hostPeerNetworks = ConcurrentHashMap<PeerHandle, Network>()
    val hostPeerInetAddresses = ConcurrentHashMap<PeerHandle, InetAddress>()
    val peerHandleToIp = ConcurrentHashMap<PeerHandle, String>()
    val peerIpToHandleMap = ConcurrentHashMap<String, PeerHandle>()

    @Volatile
    private var localHostIpv6: String? = null

    @Volatile
    var lastPeerIpv6: String? = null
        private set

    @Volatile
    var activePeerNetwork: Network? = null
        private set

    @Volatile
    var lastPeerInetAddress: InetAddress? = null
        private set

    @Volatile
    var currentSessionId: String = ""
        private set

    override var onPeerNetworkAvailable: ((network: Network, hostIp: String, peerAddr: InetAddress?) -> Unit)? = null
    override var onHostPeerNetworkAvailable: ((peerIp: String, network: Network, peerAddr: InetAddress) -> Unit)? = null
    override var onHostPeerLost: ((peerIp: String?) -> Unit)? = null

    private val DISCOVERY_SERVICE_NAME = "ProxiTap_Discovery"
    private var currentPin: String = ""
    private var connectionRetryRunnable: Runnable? = null
    private var connectionRetryPeer: PeerHandle? = null
    private var discoveryWatchdogRunnable: Runnable? = null
    private var ndpWatchdogRunnable: Runnable? = null

    private val _connectedPeers = MutableStateFlow<List<PeerHandle>>(emptyList())
    val connectedPeers: StateFlow<List<PeerHandle>> = _connectedPeers.asStateFlow()

    @Volatile
    private var lastToastMessage: String = ""
    @Volatile
    private var lastToastTime: Long = 0L

    private fun showToast(message: String) {
        val now = System.currentTimeMillis()
        if (message == lastToastMessage && now - lastToastTime < 2500L) return
        lastToastMessage = message
        lastToastTime = now
        toastHandler.post {
            try {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Log.w("NanImpl", "Failed to show toast: ${e.message}")
            }
        }
    }

    private fun isInstantCommSupported(): Boolean {
        return try {
            wifiAwareManager?.characteristics?.isInstantCommunicationModeSupported == true
        } catch (_: Exception) {
            false
        }
    }

    override fun getActiveNetwork(): Network? = activePeerNetwork

    override fun getPeerInetAddress(): InetAddress? = lastPeerInetAddress

    override fun getLocalIpAddress(): String? = localHostIpv6

    fun currentLifecycleToken(): Long = lifecycleGen.get()

    fun stopIfTokenMatches(token: Long) {
        if (lifecycleGen.get() == token) {
            stop()
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun startHosting(
        lobbyName: String,
        pin: String,
        isMediaLobby: Boolean,
        isBidirectional: Boolean,
        isGroupVoice: Boolean
    ): String = suspendCancellableCoroutine { continuation ->
        stop()
        if (wifiAwareManager == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)) {
            showToast("Wi-Fi Aware is not supported on this device")
            continuation.resumeWithException(Exception("Wi-Fi Aware not supported on this device"))
            return@suspendCancellableCoroutine
        }

        if (!wifiAwareManager.isAvailable) {
            showToast("Wi-Fi Aware is disabled. Please enable Wi-Fi and Location.")
            continuation.resumeWithException(Exception("Wi-Fi Aware is currently disabled by the system"))
            return@suspendCancellableCoroutine
        }

        val gen = sessionGen.incrementAndGet()
        discoveryGen.incrementAndGet()
        lifecycleGen.incrementAndGet()

        val safeName = SecurityUtils.sanitizeLobbyName(lobbyName)
        currentSessionId = UUID.randomUUID().toString().take(8)
        currentPin = pin
        val serviceInfo =
            "$safeName|${if (pin.isNotBlank()) 1 else 0}|$currentSessionId|${if (isMediaLobby) 1 else 0}|${if (isBidirectional) 1 else 0}|${if (isGroupVoice) 1 else 0}"

        var attempt = 0
        val maxAttempts = 4
        val instantSupported = isInstantCommSupported()

        continuation.invokeOnCancellation {
            if (gen == sessionGen.get()) {
                stop()
            }
        }

        fun attemptHostSetup() {
            if (gen != sessionGen.get() || !continuation.isActive) return
            attempt++
            val useInstantMode = instantSupported && attempt == 1
            Log.d("NanImpl", "Starting NAN Host setup (attempt $attempt/$maxAttempts, instant=$useInstantMode)")

            try { publishSession?.close() } catch (_: Exception) {}
            publishSession = null
            try { awareSession?.close() } catch (_: Exception) {}
            awareSession = null

            var attemptCompleted = false
            val timeoutRunnable = Runnable {
                if (!attemptCompleted && gen == sessionGen.get() && continuation.isActive) {
                    attemptCompleted = true
                    Log.w("NanImpl", "NAN Host setup timed out on attempt $attempt")
                    if (attempt < maxAttempts) {
                        showToast("Wi-Fi Aware busy, retrying lobby setup ($attempt/$maxAttempts)...")
                        mainHandler.postDelayed({ attemptHostSetup() }, 500L)
                    } else {
                        showToast("Could not start Wi-Fi Aware lobby after $maxAttempts attempts")
                        continuation.resumeWithException(Exception("Timed out starting Wi-Fi Aware lobby"))
                    }
                }
            }
            mainHandler.postDelayed(timeoutRunnable, 4500L)

            wifiAwareManager.attach(object : AttachCallback() {
                override fun onAttached(session: WifiAwareSession) {
                    if (attemptCompleted || gen != sessionGen.get() || !continuation.isActive) {
                        try { session.close() } catch (_: Exception) {}
                        return
                    }
                    awareSession = session

                    val builder = PublishConfig.Builder()
                        .setServiceName(DISCOVERY_SERVICE_NAME)
                        .setServiceSpecificInfo(serviceInfo.toByteArray())
                        .setPublishType(PublishConfig.PUBLISH_TYPE_UNSOLICITED)
                        .setTtlSec(0)
                    if (useInstantMode) {
                        try {
                            builder.setInstantCommunicationModeEnabled(true, ScanResult.WIFI_BAND_5_GHZ)
                        } catch (e: Exception) {
                            Log.w("NanImpl", "InstantComm publish not applied: ${e.message}")
                        }
                    }

                    try {
                        session.publish(builder.build(), object : DiscoverySessionCallback() {
                            override fun onPublishStarted(session: PublishDiscoverySession) {
                                if (attemptCompleted || gen != sessionGen.get()) {
                                    try { session.close() } catch (_: Exception) {}
                                    return
                                }
                                attemptCompleted = true
                                mainHandler.removeCallbacks(timeoutRunnable)
                                publishSession = session
                                Log.d("NanImpl", "NAN Publish Started: $DISCOVERY_SERVICE_NAME")
                                val qrPayload = "PROXI:NAN:S:$serviceInfo"
                                if (continuation.isActive) {
                                    continuation.resume(qrPayload)
                                }
                            }

                            override fun onSessionConfigFailed() {
                                if (attemptCompleted || gen != sessionGen.get()) return
                                attemptCompleted = true
                                mainHandler.removeCallbacks(timeoutRunnable)
                                Log.e("NanImpl", "NAN Publish config failed on attempt $attempt")
                                if (attempt < maxAttempts && continuation.isActive) {
                                    showToast("Lobby publish busy, retrying ($attempt/$maxAttempts)...")
                                    mainHandler.postDelayed({ attemptHostSetup() }, 500L)
                                } else if (continuation.isActive) {
                                    showToast("Failed to publish Wi-Fi Aware lobby")
                                    continuation.resumeWithException(Exception("Failed to publish Wi-Fi Aware session"))
                                }
                            }

                            override fun onSessionTerminated() {
                                if (gen == sessionGen.get()) {
                                    Log.w("NanImpl", "Host publish session terminated by firmware")
                                    publishSession = null
                                }
                            }

                            override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                                if (gen != sessionGen.get()) return
                                val msgStr = String(message)
                                Log.d("NanImpl", "Host received message from peer: $msgStr")
                                when (msgStr) {
                                    "CONNECT" -> acceptPeerConnection(peerHandle, forceReset = false, expectedGen = gen)
                                    "RESET_NDP" -> {
                                        showToast("Peer retrying data link, resetting host channel...")
                                        acceptPeerConnection(peerHandle, forceReset = true, expectedGen = gen)
                                    }
                                }
                            }

                            override fun onMessageSendSucceeded(messageId: Int) {
                                Log.d("NanImpl", "Host message send succeeded: id=$messageId")
                            }

                            override fun onMessageSendFailed(messageId: Int) {
                                Log.w("NanImpl", "Host message send failed: id=$messageId")
                            }
                        }, mainHandler)
                    } catch (e: Exception) {
                        if (!attemptCompleted && gen == sessionGen.get()) {
                            attemptCompleted = true
                            mainHandler.removeCallbacks(timeoutRunnable)
                            Log.e("NanImpl", "NAN publish exception: ${e.message}")
                            if (attempt < maxAttempts && continuation.isActive) {
                                mainHandler.postDelayed({ attemptHostSetup() }, 500L)
                            } else if (continuation.isActive) {
                                continuation.resumeWithException(e)
                            }
                        }
                    }
                }

                override fun onAttachFailed() {
                    if (attemptCompleted || gen != sessionGen.get()) return
                    attemptCompleted = true
                    mainHandler.removeCallbacks(timeoutRunnable)
                    Log.e("NanImpl", "NAN Attach failed on attempt $attempt")
                    if (attempt < maxAttempts && continuation.isActive) {
                        showToast("Wi-Fi Aware attach failed, retrying ($attempt/$maxAttempts)...")
                        mainHandler.postDelayed({ attemptHostSetup() }, 500L)
                    } else if (continuation.isActive) {
                        showToast("Failed to attach to Wi-Fi Aware")
                        continuation.resumeWithException(Exception("Failed to attach to Wi-Fi Aware session"))
                    }
                }
            }, mainHandler)
        }

        attemptHostSetup()
    }

    fun stopDiscovery() {
        Log.d("NanImpl", "Stopping passive NAN discovery session")
        discoveryGen.incrementAndGet()
        try { subscribeSession?.close() } catch (_: Exception) {}
        subscribeSession = null
    }

    /**
     * Resets active data paths and discovery sessions while keeping an attached [WifiAwareSession]
     * alive so joining a lobby immediately after discovering it skips a cold firmware re-attach.
     */
    private fun stopKeepAwareSession() {
        sessionGen.incrementAndGet()
        discoveryGen.incrementAndGet()
        stopConnectionRetryLoop()
        mainHandler.removeCallbacksAndMessages(null)
        discoveryWatchdogRunnable = null
        ndpWatchdogRunnable = null

        try { publishSession?.close() } catch (_: Exception) {}
        try { subscribeSession?.close() } catch (_: Exception) {}
        publishSession = null
        subscribeSession = null

        peerNetworkCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        peerNetworkCallback = null

        hostPeerCallbacks.values.forEach { cb ->
            try { connectivityManager.unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        hostPeerCallbacks.clear()
        hostPeerRequestTimestamps.clear()
        establishedPeers.clear()
        hostPeerNetworks.clear()
        hostPeerInetAddresses.clear()
        peerHandleToIp.clear()
        peerIpToHandleMap.clear()

        try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
        localHostIpv6 = null
        lastPeerIpv6 = null
        lastPeerInetAddress = null
        activePeerNetwork = null
        _connectedPeers.value = emptyList()
    }

    override fun stop() {
        Log.d("NanImpl", "Stopping NAN Session...")
        lifecycleGen.incrementAndGet()
        stopKeepAwareSession()
        try { awareSession?.close() } catch (_: Exception) {}
        awareSession = null
        currentSessionId = ""
        currentPin = ""
    }

    @SuppressLint("MissingPermission")
    override fun discoverLobbies(onLobbyFound: (String, Boolean, Boolean, Boolean, String) -> Unit) {
        if (wifiAwareManager == null || !wifiAwareManager.isAvailable) return
        if (publishSession != null) return

        val gen = sessionGen.get()
        val dGen = discoveryGen.incrementAndGet()
        lifecycleGen.incrementAndGet()

        val startSubscribe: (WifiAwareSession) -> Unit = { session ->
            if (gen == sessionGen.get() && dGen == discoveryGen.get() && publishSession == null) {
                try { subscribeSession?.close() } catch (_: Exception) {}
                subscribeSession = null

                val config = SubscribeConfig.Builder()
                    .setServiceName(DISCOVERY_SERVICE_NAME)
                    .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_PASSIVE)
                    .build()

                try {
                    session.subscribe(config, object : DiscoverySessionCallback() {
                        override fun onSubscribeStarted(subSession: SubscribeDiscoverySession) {
                            if (gen != sessionGen.get() || dGen != discoveryGen.get()) {
                                try { subSession.close() } catch (_: Exception) {}
                                return
                            }
                            subscribeSession = subSession
                            Log.d("NanImpl", "Passive NAN Subscribe Started for Discovery")
                        }

                        override fun onSessionConfigFailed() {
                            if (gen != sessionGen.get() || dGen != discoveryGen.get()) return
                            Log.w("NanImpl", "Passive NAN Subscribe config failed, resetting session")
                            try { awareSession?.close() } catch (_: Exception) {}
                            awareSession = null
                        }

                        override fun onSessionTerminated() {
                            if (gen == sessionGen.get() && dGen == discoveryGen.get()) {
                                Log.w("NanImpl", "Passive NAN Subscribe session terminated by firmware")
                                subscribeSession = null
                            }
                        }

                        override fun onServiceDiscovered(
                            peerHandle: PeerHandle,
                            serviceSpecificInfo: ByteArray,
                            matchFilter: List<ByteArray>
                        ) {
                            if (gen != sessionGen.get() || dGen != discoveryGen.get()) return
                            val infoString = String(serviceSpecificInfo)
                            val parts = infoString.split("|")
                            if (parts.size >= 5) {
                                val lobbyName = parts[0]
                                val isProtected = parts[1] == "1"
                                val isMedia = parts[3] == "1"
                                val isBidi = parts[4] == "1"
                                onLobbyFound(lobbyName, isProtected, isMedia, isBidi, infoString)
                            } else if (parts.size >= 3) {
                                val lobbyName = parts[0]
                                val isProtected = parts[1] == "1"
                                onLobbyFound(lobbyName, isProtected, false, false, infoString)
                            }
                        }
                    }, mainHandler)
                } catch (e: Exception) {
                    Log.w("NanImpl", "Passive subscribe threw exception: ${e.message}")
                    try { awareSession?.close() } catch (_: Exception) {}
                    awareSession = null
                }
            }
        }

        val existingSession = awareSession
        if (existingSession != null) {
            startSubscribe(existingSession)
        } else {
            wifiAwareManager.attach(object : AttachCallback() {
                override fun onAttached(session: WifiAwareSession) {
                    if (gen != sessionGen.get() || dGen != discoveryGen.get() || publishSession != null) {
                        try { session.close() } catch (_: Exception) {}
                        return
                    }
                    awareSession = session
                    startSubscribe(session)
                }

                override fun onAttachFailed() {
                    Log.w("NanImpl", "Passive discovery attach failed")
                }
            }, mainHandler)
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun joinLobby(payload: String, pin: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            stopKeepAwareSession()
            if (wifiAwareManager == null) {
                showToast("Wi-Fi Aware is not supported on this device")
                continuation.resumeWithException(Exception("Wi-Fi Aware not supported"))
                return@suspendCancellableCoroutine
            }

            if (!wifiAwareManager.isAvailable) {
                showToast("Wi-Fi Aware is disabled. Please enable Wi-Fi and Location.")
                continuation.resumeWithException(Exception("Wi-Fi Aware is disabled"))
                return@suspendCancellableCoroutine
            }

            if (!payload.startsWith("PROXI:NAN:S:")) {
                continuation.resumeWithException(Exception("Invalid QR Code payload for NAN"))
                return@suspendCancellableCoroutine
            }

            val gen = sessionGen.incrementAndGet()
            discoveryGen.incrementAndGet()
            lifecycleGen.incrementAndGet()

            val targetServiceInfo = payload.removePrefix("PROXI:NAN:S:")
            val targetParts = targetServiceInfo.split("|")
            val targetLobbyName = targetParts.getOrNull(0) ?: ""
            val targetSessionId = targetParts.getOrNull(2) ?: ""
            currentSessionId = targetSessionId
            currentPin = pin

            var joinCompleted = false
            var ndpRetryCount = 0
            val maxNdpRetries = 5
            var midCallRetryCount = 0
            val maxMidCallRetries = 12
            var discoveredPeerHandle: PeerHandle? = null
            val instantSupported = isInstantCommSupported()

            continuation.invokeOnCancellation {
                if (gen == sessionGen.get()) {
                    stopKeepAwareSession()
                }
            }

            fun startSubscribeAndHandshake(useInstantMode: Boolean = instantSupported) {
                if (gen != sessionGen.get()) return
                try { subscribeSession?.close() } catch (_: Exception) {}
                subscribeSession = null

                val runSubscribe: (WifiAwareSession) -> Unit = { session ->
                    if (gen == sessionGen.get()) {
                        val builder = SubscribeConfig.Builder()
                            .setServiceName(DISCOVERY_SERVICE_NAME)
                            .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_PASSIVE)
                        if (useInstantMode) {
                            try {
                                builder.setInstantCommunicationModeEnabled(true, ScanResult.WIFI_BAND_5_GHZ)
                            } catch (e: Exception) {
                                Log.w("NanImpl", "InstantComm subscribe not applied: ${e.message}")
                            }
                        }

                        discoveryWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                        val watchdog = object : Runnable {
                            override fun run() {
                                if (gen == sessionGen.get() && !joinCompleted && discoveredPeerHandle == null && continuation.isActive) {
                                    showToast("Searching for host lobby, refreshing Wi-Fi Aware discovery...")
                                    Log.w("NanImpl", "Target lobby not discovered yet, resetting awareSession and retrying")
                                    try { awareSession?.close() } catch (_: Exception) {}
                                    awareSession = null
                                    startSubscribeAndHandshake(useInstantMode = false)
                                }
                            }
                        }
                        discoveryWatchdogRunnable = watchdog
                        mainHandler.postDelayed(watchdog, 4500L)

                        try {
                            session.subscribe(builder.build(), object : DiscoverySessionCallback() {
                                override fun onSubscribeStarted(subSession: SubscribeDiscoverySession) {
                                    if (gen != sessionGen.get()) {
                                        try { subSession.close() } catch (_: Exception) {}
                                        return
                                    }
                                    subscribeSession = subSession
                                    Log.d("NanImpl", "Targeted NAN Subscribe Started for: $targetServiceInfo (instant=$useInstantMode)")
                                }

                                override fun onSessionConfigFailed() {
                                    if (gen != sessionGen.get()) return
                                    Log.e("NanImpl", "Targeted NAN Subscribe failed, resetting session...")
                                    try { awareSession?.close() } catch (_: Exception) {}
                                    awareSession = null
                                    if (!joinCompleted && continuation.isActive) {
                                        showToast("Discovery busy, retrying lobby search...")
                                        mainHandler.postDelayed({ startSubscribeAndHandshake(useInstantMode = false) }, 450L)
                                    } else if (joinCompleted) {
                                        mainHandler.postDelayed({ startSubscribeAndHandshake(useInstantMode = false) }, 600L)
                                    }
                                }

                                override fun onSessionTerminated() {
                                    if (gen == sessionGen.get()) {
                                        Log.w("NanImpl", "Peer subscribe session terminated")
                                        subscribeSession = null
                                        if (joinCompleted && peerNetworkCallback == null) {
                                            mainHandler.postDelayed({ startSubscribeAndHandshake(useInstantMode = false) }, 500L)
                                        }
                                    }
                                }

                                override fun onServiceDiscovered(
                                    peerHandle: PeerHandle,
                                    serviceSpecificInfo: ByteArray,
                                    matchFilter: List<ByteArray>
                                ) {
                                    if (gen != sessionGen.get()) return
                                    val infoString = String(serviceSpecificInfo)
                                    val parts = infoString.split("|")
                                    val lobbyNameMatch = if (targetSessionId.isNotEmpty()) {
                                        parts.getOrNull(2) == targetSessionId
                                    } else {
                                        infoString == targetServiceInfo || (targetLobbyName.isNotEmpty() && parts.getOrNull(0) == targetLobbyName)
                                    }

                                    if (lobbyNameMatch) {
                                        discoveryWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                                        val prevHandle = discoveredPeerHandle
                                        discoveredPeerHandle = peerHandle
                                        val alreadyRetryingSamePeer =
                                            connectionRetryRunnable != null && prevHandle == peerHandle

                                        if (peerNetworkCallback == null && !joinCompleted && !alreadyRetryingSamePeer) {
                                            Log.d("NanImpl", "Target Lobby Discovered! Sending connection request to Host")
                                            startConnectionRetryLoop(peerHandle, gen)
                                        } else if (joinCompleted && peerNetworkCallback == null && !alreadyRetryingSamePeer) {
                                            Log.d("NanImpl", "Re-discovered Host after mid-call drop, re-requesting connection")
                                            startConnectionRetryLoop(peerHandle, gen)
                                        }
                                    }
                                }

                                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                                    if (gen != sessionGen.get()) return
                                    val msgStr = String(message)
                                    Log.d("NanImpl", "Peer received message from host: $msgStr")
                                    if (msgStr == "ACCEPT") {
                                        discoveryWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                                        stopConnectionRetryLoop()
                                        discoveredPeerHandle = peerHandle
                                        Log.d("NanImpl", "Host accepted connection! Requesting Data Path...")
                                        requestDataPathAsPeer(
                                            peerHandle = peerHandle,
                                            expectedGen = gen,
                                            continuation = continuation,
                                            isInitialJoin = !joinCompleted,
                                            onSuccess = {
                                                joinCompleted = true
                                                ndpRetryCount = 0
                                                midCallRetryCount = 0
                                            },
                                            onFailure = { reason ->
                                                if (gen != sessionGen.get()) return@requestDataPathAsPeer
                                                if (!joinCompleted) {
                                                    ndpRetryCount++
                                                    if (ndpRetryCount <= maxNdpRetries && continuation.isActive) {
                                                        showToast("Connection attempt didn't complete ($reason), retrying ($ndpRetryCount/$maxNdpRetries)...")
                                                        try {
                                                            subscribeSession?.sendMessage(peerHandle, 99, "RESET_NDP".toByteArray())
                                                        } catch (_: Exception) {}
                                                        mainHandler.postDelayed({
                                                            if (gen == sessionGen.get() && !joinCompleted && continuation.isActive) {
                                                                startConnectionRetryLoop(peerHandle, gen)
                                                            }
                                                        }, 400L)
                                                    } else if (continuation.isActive) {
                                                        showToast("Unable to establish Wi-Fi Aware link after $maxNdpRetries retries")
                                                        continuation.resume(false)
                                                    }
                                                } else if (midCallRetryCount < maxMidCallRetries) {
                                                    midCallRetryCount++
                                                    showToast("Wi-Fi Aware link interrupted, reconnecting to host...")
                                                    mainHandler.postDelayed({
                                                        if (gen != sessionGen.get()) return@postDelayed
                                                        val h = discoveredPeerHandle
                                                        val sub = subscribeSession
                                                        if (h != null && sub != null) {
                                                            try {
                                                                sub.sendMessage(h, 99, "RESET_NDP".toByteArray())
                                                            } catch (_: Exception) {}
                                                            startConnectionRetryLoop(h, gen)
                                                        } else {
                                                            startSubscribeAndHandshake(useInstantMode = false)
                                                        }
                                                    }, 500L)
                                                }
                                            }
                                        )
                                    }
                                }

                                override fun onMessageSendSucceeded(messageId: Int) {
                                    Log.d("NanImpl", "Active subscribe message send succeeded: id=$messageId")
                                }

                                override fun onMessageSendFailed(messageId: Int) {
                                    Log.w("NanImpl", "Active subscribe message send failed: id=$messageId")
                                }
                            }, mainHandler)
                        } catch (e: Exception) {
                            Log.w("NanImpl", "Reused awareSession failed on subscribe, re-attaching: ${e.message}")
                            try { awareSession?.close() } catch (_: Exception) {}
                            awareSession = null
                            if (!joinCompleted && continuation.isActive) {
                                mainHandler.postDelayed({ startSubscribeAndHandshake(useInstantMode = false) }, 250L)
                            }
                        }
                    }
                }

                val currentAware = awareSession
                if (currentAware == null) {
                    wifiAwareManager.attach(object : AttachCallback() {
                        override fun onAttached(session: WifiAwareSession) {
                            if (gen != sessionGen.get()) {
                                try { session.close() } catch (_: Exception) {}
                                return
                            }
                            awareSession = session
                            runSubscribe(session)
                        }

                        override fun onAttachFailed() {
                            if (gen != sessionGen.get()) return
                            Log.e("NanImpl", "Peer attach failed, retrying...")
                            if (!joinCompleted && continuation.isActive) {
                                showToast("Wi-Fi Aware busy, retrying connection...")
                                mainHandler.postDelayed({ startSubscribeAndHandshake(useInstantMode = false) }, 500L)
                            }
                        }
                    }, mainHandler)
                } else {
                    runSubscribe(currentAware)
                }
            }

            startSubscribeAndHandshake()
        }

    @SuppressLint("MissingPermission")
    private fun acceptPeerConnection(peerHandle: PeerHandle, forceReset: Boolean, expectedGen: Long) {
        if (expectedGen != sessionGen.get()) return
        val session = publishSession ?: run {
            Log.e("NanImpl", "acceptPeerConnection failed: publishSession is null")
            return
        }

        val existingCb = hostPeerCallbacks[peerHandle]
        val requestAge = System.currentTimeMillis() - (hostPeerRequestTimestamps[peerHandle] ?: 0L)
        if (existingCb != null) {
            if (forceReset || (!establishedPeers.contains(peerHandle) && requestAge > 3500L)) {
                Log.d("NanImpl", "Resetting existing responder NetworkCallback for peerHandle=$peerHandle (force=$forceReset, age=${requestAge}ms)")
                try { connectivityManager.unregisterNetworkCallback(existingCb) } catch (_: Exception) {}
                hostPeerCallbacks.remove(peerHandle)
                establishedPeers.remove(peerHandle)
                hostPeerNetworks.remove(peerHandle)
            } else {
                Log.d("NanImpl", "Responder NetworkRequest already active for peerHandle=$peerHandle. Resending ACCEPT.")
                try {
                    session.sendMessage(peerHandle, 2, "ACCEPT".toByteArray())
                } catch (e: Exception) {
                    Log.e("NanImpl", "Failed to resend ACCEPT message", e)
                }
                return
            }
        }

        // Clean up any stale un-established responder callbacks that might block the NAN interface
        hostPeerCallbacks.entries.toList().forEach { (handle, cb) ->
            if (handle != peerHandle && !establishedPeers.contains(handle)) {
                try { connectivityManager.unregisterNetworkCallback(cb) } catch (_: Exception) {}
                hostPeerCallbacks.remove(handle)
                hostPeerRequestTimestamps.remove(handle)
            }
        }

        val builder = WifiAwareNetworkSpecifier.Builder(session, peerHandle)
        if (currentPin.isNotBlank()) {
            builder.setPmk(SecurityUtils.deriveNanPmk(currentPin, currentSessionId))
        }
        val networkSpecifier = builder.build()

        val networkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(networkSpecifier)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            private var peerNetwork: Network? = null
            private var peerInetAddr: InetAddress? = null
            private var cleanPeerIp: String? = null
            private var notifiedService = false

            private fun maybeNotifyHostPeerReady() {
                if (expectedGen != sessionGen.get()) return
                val net = peerNetwork
                val addr = peerInetAddr
                val ip = cleanPeerIp
                if (net != null && addr != null && ip != null && !notifiedService) {
                    notifiedService = true
                    onHostPeerNetworkAvailable?.invoke(ip, net, addr)
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                super.onCapabilitiesChanged(network, networkCapabilities)
                if (expectedGen != sessionGen.get()) return
                val awareInfo = networkCapabilities.transportInfo as? WifiAwareNetworkInfo
                awareInfo?.peerIpv6Addr?.let { ipv6 ->
                    val ip = ipv6.hostAddress ?: return@let
                    lastPeerIpv6 = ip
                    lastPeerInetAddress = ipv6
                    val cleanIp = ip.split('%').first()
                    cleanPeerIp = cleanIp
                    peerInetAddr = ipv6
                    hostPeerInetAddresses[peerHandle] = ipv6
                    peerIpToHandleMap[cleanIp] = peerHandle
                    peerHandleToIp[peerHandle] = cleanIp
                    Log.d("NanImpl", "Host mapped peer IP: $ip (clean: $cleanIp) to PeerHandle: $peerHandle")
                    maybeNotifyHostPeerReady()
                }
            }

            override fun onAvailable(network: Network) {
                if (expectedGen != sessionGen.get()) {
                    try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                    return
                }
                Log.d("NanImpl", "Host Data Path Established with Peer!")
                peerNetwork = network
                activePeerNetwork = network
                establishedPeers.add(peerHandle)
                hostPeerNetworks[peerHandle] = network

                // Only bind process to network when serving a single NAN peer; for 2+ peers, avoid
                // pinning the process to one peer's %aware_dataX interface and rely on scoped IPv6.
                if (establishedPeers.size == 1) {
                    try { connectivityManager.bindProcessToNetwork(network) } catch (_: Exception) {}
                } else {
                    try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
                }

                if (!_connectedPeers.value.contains(peerHandle)) {
                    _connectedPeers.value = _connectedPeers.value + peerHandle
                }
                maybeNotifyHostPeerReady()
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                if (expectedGen != sessionGen.get()) return
                Log.w("NanImpl", "Host Data Path LOST for peer $peerHandle.")
                val wasEstablished = establishedPeers.remove(peerHandle)
                if (wasEstablished) {
                    showToast("Peer Wi-Fi Aware link dropped, waiting for automatic reconnect...")
                }
                try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                hostPeerCallbacks.remove(peerHandle, this)
                hostPeerRequestTimestamps.remove(peerHandle)
                hostPeerNetworks.remove(peerHandle)
                hostPeerInetAddresses.remove(peerHandle)
                val lostIp = peerHandleToIp.remove(peerHandle)
                if (lostIp != null) {
                    peerIpToHandleMap.remove(lostIp, peerHandle)
                }
                val nextAddr = hostPeerInetAddresses.values.firstOrNull()
                lastPeerInetAddress = nextAddr
                lastPeerIpv6 = nextAddr?.hostAddress
                _connectedPeers.value = _connectedPeers.value - peerHandle

                if (establishedPeers.isEmpty()) {
                    activePeerNetwork = null
                    try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
                } else if (establishedPeers.size == 1) {
                    val remainingNet = hostPeerNetworks.values.firstOrNull()
                    activePeerNetwork = remainingNet
                    if (remainingNet != null) {
                        try { connectivityManager.bindProcessToNetwork(remainingNet) } catch (_: Exception) {}
                    }
                }
                onHostPeerLost?.invoke(lostIp)
            }

            override fun onUnavailable() {
                super.onUnavailable()
                if (expectedGen != sessionGen.get()) return
                Log.e("NanImpl", "Host Data Path UNAVAILABLE for peer $peerHandle.")
                showToast("Client connection interrupted, ready for automatic retry...")
                establishedPeers.remove(peerHandle)
                hostPeerNetworks.remove(peerHandle)
                hostPeerInetAddresses.remove(peerHandle)
                val lostIp = peerHandleToIp.remove(peerHandle)
                if (lostIp != null) {
                    peerIpToHandleMap.remove(lostIp, peerHandle)
                }
                val nextAddr = hostPeerInetAddresses.values.firstOrNull()
                lastPeerInetAddress = nextAddr
                lastPeerIpv6 = nextAddr?.hostAddress
                try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                hostPeerCallbacks.remove(peerHandle, this)
                hostPeerRequestTimestamps.remove(peerHandle)
            }
        }

        hostPeerCallbacks[peerHandle] = callback
        hostPeerRequestTimestamps[peerHandle] = System.currentTimeMillis()
        connectivityManager.requestNetwork(networkRequest, callback, mainHandler, 10_000)

        // Watchdog on Host: if NDP does not complete within 9s, clean up responder callback so retries work cleanly
        mainHandler.postDelayed({
            if (expectedGen == sessionGen.get() && !establishedPeers.contains(peerHandle) && hostPeerCallbacks[peerHandle] === callback) {
                Log.w("NanImpl", "Host NDP responder timed out waiting for peer $peerHandle; resetting callback")
                showToast("Peer connection timed out, resetting channel for retry...")
                try { connectivityManager.unregisterNetworkCallback(callback) } catch (_: Exception) {}
                hostPeerCallbacks.remove(peerHandle, callback)
                hostPeerRequestTimestamps.remove(peerHandle)
            }
        }, 9000L)

        // Delay ACCEPT slightly so Host's responder NetworkRequest is registered in firmware before Peer initiates NDP
        mainHandler.postDelayed({
            if (expectedGen == sessionGen.get() && publishSession != null) {
                try {
                    session.sendMessage(peerHandle, 2, "ACCEPT".toByteArray())
                } catch (e: Exception) {
                    Log.e("NanImpl", "Failed to send ACCEPT message", e)
                }
            }
        }, 100L)

        // Backup ACCEPT in case the first NAN action frame is dropped over the air
        mainHandler.postDelayed({
            if (expectedGen == sessionGen.get() && !establishedPeers.contains(peerHandle) && hostPeerCallbacks.containsKey(peerHandle)) {
                try {
                    session.sendMessage(peerHandle, 3, "ACCEPT".toByteArray())
                } catch (_: Exception) {}
            }
        }, 450L)
    }

    @SuppressLint("MissingPermission")
    private fun requestDataPathAsPeer(
        peerHandle: PeerHandle,
        expectedGen: Long,
        continuation: CancellableContinuation<Boolean>,
        isInitialJoin: Boolean,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        if (expectedGen != sessionGen.get()) return
        if (peerNetworkCallback != null) {
            Log.d("NanImpl", "requestDataPathAsPeer called, but network request is already active.")
            return
        }
        val session = subscribeSession ?: run {
            Log.e("NanImpl", "requestDataPathAsPeer failed: subscribeSession is null")
            onFailure("session reset")
            return
        }

        val builder = WifiAwareNetworkSpecifier.Builder(session, peerHandle)
        if (currentPin.isNotBlank()) {
            builder.setPmk(SecurityUtils.deriveNanPmk(currentPin, currentSessionId))
        }
        val networkSpecifier = builder.build()

        val networkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(networkSpecifier)
            .build()

        var callbackHandled = false

        val callback = object : ConnectivityManager.NetworkCallback() {
            var isAvailable = false
            var hasIpv6 = false
            var activeNet: Network? = null
            var ipv6Addr: InetAddress? = null

            private fun checkAndResume() {
                if (expectedGen != sessionGen.get()) return
                if (isAvailable && hasIpv6 && !callbackHandled) {
                    callbackHandled = true
                    ndpWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    ndpWatchdogRunnable = null
                    val net = activeNet
                    if (net != null) {
                        activePeerNetwork = net
                    }
                    lastPeerInetAddress = ipv6Addr
                    onSuccess()
                    if (net != null) {
                        onPeerNetworkAvailable?.invoke(net, localHostIpv6 ?: "", ipv6Addr)
                    }
                    if (isInitialJoin && continuation.isActive) {
                        continuation.resume(true)
                    } else if (!isInitialJoin) {
                        showToast("Wi-Fi Aware link restored")
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                super.onCapabilitiesChanged(network, networkCapabilities)
                if (expectedGen != sessionGen.get()) return
                val awareInfo = networkCapabilities.transportInfo as? WifiAwareNetworkInfo
                awareInfo?.peerIpv6Addr?.let { ipv6 ->
                    ipv6Addr = ipv6
                    localHostIpv6 = ipv6.hostAddress
                    lastPeerIpv6 = ipv6.hostAddress
                    lastPeerInetAddress = ipv6
                    Log.d("NanImpl", "Host IPv6 Discovered: $localHostIpv6")
                    hasIpv6 = true
                    checkAndResume()
                }
            }

            override fun onAvailable(network: Network) {
                if (expectedGen != sessionGen.get()) {
                    try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                    return
                }
                Log.d("NanImpl", "Peer Data Path Established!")
                stopConnectionRetryLoop()
                activeNet = network
                activePeerNetwork = network
                try { connectivityManager.bindProcessToNetwork(network) } catch (_: Exception) {}
                if (!_connectedPeers.value.contains(peerHandle)) {
                    _connectedPeers.value = _connectedPeers.value + peerHandle
                }
                isAvailable = true
                checkAndResume()
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                if (expectedGen != sessionGen.get()) return
                Log.w("NanImpl", "Peer Data Path LOST.")
                stopConnectionRetryLoop()
                ndpWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                ndpWatchdogRunnable = null
                activePeerNetwork = null
                try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
                try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                if (peerNetworkCallback === this) {
                    peerNetworkCallback = null
                }
                _connectedPeers.value = _connectedPeers.value - peerHandle
                if (!callbackHandled) {
                    callbackHandled = true
                    onFailure("link dropped")
                } else {
                    onFailure("connection lost")
                }
            }

            override fun onUnavailable() {
                super.onUnavailable()
                if (expectedGen != sessionGen.get()) return
                Log.e("NanImpl", "Peer Data Path UNAVAILABLE.")
                stopConnectionRetryLoop()
                ndpWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                ndpWatchdogRunnable = null
                activePeerNetwork = null
                try { connectivityManager.bindProcessToNetwork(null) } catch (_: Exception) {}
                try { connectivityManager.unregisterNetworkCallback(this) } catch (_: Exception) {}
                if (peerNetworkCallback === this) {
                    peerNetworkCallback = null
                }
                if (!callbackHandled) {
                    callbackHandled = true
                    onFailure("data path busy")
                }
            }
        }

        peerNetworkCallback = callback
        connectivityManager.requestNetwork(networkRequest, callback, mainHandler, 6500)

        // Fallback watchdog in case requestNetwork timeout does not fire on some OEM builds
        ndpWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        val watchdog = Runnable {
            if (expectedGen == sessionGen.get() && !callbackHandled && peerNetworkCallback === callback) {
                Log.w("NanImpl", "Peer NDP request timed out after 7s; resetting and retrying")
                callbackHandled = true
                try { connectivityManager.unregisterNetworkCallback(callback) } catch (_: Exception) {}
                peerNetworkCallback = null
                onFailure("timeout")
            }
        }
        ndpWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, 7000L)
    }

    private fun startConnectionRetryLoop(peerHandle: PeerHandle, expectedGen: Long) {
        stopConnectionRetryLoop()
        connectionRetryPeer = peerHandle
        var sendCount = 0
        val runnable = object : Runnable {
            override fun run() {
                if (expectedGen != sessionGen.get()) return
                if (subscribeSession != null && peerNetworkCallback == null) {
                    sendCount++
                    if (sendCount == 4 || sendCount == 8) {
                        showToast("Waiting for host response, retrying handshake...")
                    }
                    Log.d("NanImpl", "Sending/retrying connection request to Host (attempt $sendCount)...")
                    try {
                        subscribeSession?.sendMessage(peerHandle, 1, "CONNECT".toByteArray())
                    } catch (e: Exception) {
                        Log.w("NanImpl", "Failed to send CONNECT message: ${e.message}")
                    }
                    mainHandler.postDelayed(this, 850L)
                }
            }
        }
        connectionRetryRunnable = runnable
        mainHandler.post(runnable)
    }

    private fun stopConnectionRetryLoop() {
        connectionRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        connectionRetryRunnable = null
        connectionRetryPeer = null
    }
}
