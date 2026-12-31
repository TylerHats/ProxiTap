package com.tylerhats.proxitap.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.edit
import com.tylerhats.proxitap.MainActivity
import com.tylerhats.proxitap.network.HotspotImpl
import com.tylerhats.proxitap.network.LocalNetworkManager
import com.tylerhats.proxitap.network.NanImpl
import com.tylerhats.proxitap.signaling.ConnectionState
import com.tylerhats.proxitap.signaling.SignalingClient
import com.tylerhats.proxitap.signaling.SignalingServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class RawParticipant(
    val id: String,
    val name: String,
    val isHost: Boolean
)

data class PeerQuality(
    val peerId: String,
    val deviceName: String,
    val pingMs: Long?,
    val packetLossRate: Float?,
    val isHost: Boolean,
    val bitrateBps: Int? = null
)

class CallService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val teardownScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val teardownMutex = Mutex()
    @Volatile
    private var activeTeardownJob: Job? = null
    @Volatile
    private var activeInitJob: Job? = null
    @Volatile
    private var callScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var myPeerId = UUID.randomUUID().toString()
    private val endCallLock = Any()
    private val callLifecycleGen = AtomicLong(0)
    private val sessionEpoch = AtomicLong(0)
    private val nextStartEpoch = AtomicLong(1)
    @Volatile
    private var minAcceptedStartEpoch = 1L
    @Volatile
    private var isEndingCall = false
    @Volatile
    private var isInitializingCall = false
    @Volatile
    private var isCallInitialized = false
    @Volatile
    private var webRtcNeedsReset = false
    @Volatile
    private var initDeferred = CompletableDeferred<Unit>()
    private var callStartTime = 0L
    private var currentDynamicBitrate = 128000
    private var statsPollerJob: Job? = null
    private val probeInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastProbeSummary: String? = null
    private val adaptiveRedController = AdaptiveRedController()
    private val groupSeqCounter = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var activeHostSignalingCallback: WebRtcClient.SignalingCallback? = null

    fun allocateStartEpoch(): Long = nextStartEpoch.getAndIncrement()

    // Core Dependencies
    lateinit var webRtcClient: WebRtcClient
        private set
    lateinit var audioManagerCompat: AudioManagerCompat
        private set

    var signalingServer: SignalingServer? = null
        private set
    var signalingClient: SignalingClient? = null
        private set

    // UI State Observables
    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking

    private val _speakingPeers = MutableStateFlow<Set<String>>(emptySet())
    val speakingPeers: StateFlow<Set<String>> = _speakingPeers

    private val peerLastActiveMs = ConcurrentHashMap<String, Long>()
    private val speakerTagToPeerId = ConcurrentHashMap<Int, String>()

    private val _distanceMeters = MutableStateFlow<Float?>(null)
    val distanceMeters: StateFlow<Float?> = _distanceMeters

    private val _participants = MutableStateFlow<List<String>>(emptyList())
    val participants: StateFlow<List<String>> = _participants

    private val _rawParticipants = MutableStateFlow<List<RawParticipant>>(emptyList())
    val rawParticipants: StateFlow<List<RawParticipant>> = _rawParticipants

    private val _peerQualities = MutableStateFlow<Map<String, PeerQuality>>(emptyMap())
    val peerQualities: StateFlow<Map<String, PeerQuality>> = _peerQualities

    private val peerPings = ConcurrentHashMap<String, Long>()
    private val smoothedPings = ConcurrentHashMap<String, Double>()
    private val smoothedLosses = ConcurrentHashMap<String, Float>()
    private val hostPeerIps = ConcurrentHashMap<String, String>()
    private val peerMediaLosses = ConcurrentHashMap<String, Float>()
    private var successiveExcellentReadings = 0

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted

    private val _connectionStats = MutableStateFlow<Map<String, String>>(emptyMap())
    val connectionStats: StateFlow<Map<String, String>> = _connectionStats

    private val _hasJoined = MutableStateFlow(false)
    val hasJoined: StateFlow<Boolean> = _hasJoined

    private val _isConnecting = MutableStateFlow(true)
    val isConnecting: StateFlow<Boolean> = _isConnecting

    private val _isReconnecting = MutableStateFlow(false)
    val isReconnecting: StateFlow<Boolean> = _isReconnecting

    private val _isHostSignalingFlow = MutableStateFlow(false)
    val isHostSignalingFlow: StateFlow<Boolean> = _isHostSignalingFlow

    @Volatile
    var isHostSignaling = false
        private set

    val audioRoute: StateFlow<AudioRoute>
        get() = audioManagerCompat.currentRoute

    val isHeadsetAvailable: StateFlow<Boolean>
        get() = audioManagerCompat.isHeadsetAvailable

    fun cycleAudioRoute() {
        if (::audioManagerCompat.isInitialized) {
            audioManagerCompat.cycleAudioRoute()
        }
    }

    fun setHasJoined(joined: Boolean) {
        _hasJoined.value = joined
    }

    private var hardwarePttManager: HardwarePttManager? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    var isMediaLobby = false
        private set
    var isBidirectional = false
        private set
    var isGroupVoice = false
        private set
    @Volatile
    private var activeNetworkMode: String = "nan"

    private var mediaStreamer: MediaStreamer? = null
    private val mediaStreamerMutex = Mutex()
    private val outgoingAudioChannel = Channel<ByteArray>(
        capacity = 24,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    // Ordered WebSocket fallback queue for WebRTC packets while UDP relay is punching
    private val outgoingRtcWsChannel = Channel<ByteArray>(
        capacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    @Volatile
    private var myIcePort: Int? = null
    @Volatile
    private var udpProxy: UdpProxy? = null
    @Volatile
    private var directUdpStreamer: DirectUdpAudioStreamer? = null
    @Volatile
    private var webRtcUdpRelay: WebRtcUdpRelay? = null

    lateinit var nanImpl: NanImpl
    lateinit var hotspotImpl: HotspotImpl

    @Volatile
    private var lastToastMessage: String = ""
    @Volatile
    private var lastToastTime: Long = 0L

    private fun showToast(message: String, duration: Int = Toast.LENGTH_SHORT) {
        val now = System.currentTimeMillis()
        if (message == lastToastMessage && now - lastToastTime < 2500L) return
        lastToastMessage = message
        lastToastTime = now
        mainHandler.post {
            try {
                Toast.makeText(applicationContext, message, duration).show()
            } catch (e: Exception) {
                Log.w("CallService", "Failed to show toast: ${e.message}")
            }
        }
    }

    fun getNetworkManager(mode: String?): LocalNetworkManager {
        return if (mode == "hotspot") hotspotImpl else nanImpl
    }

    private fun createFreshWebRtcClient(): WebRtcClient {
        val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        return WebRtcClient(
            context = this,
            onAudioError = { errMsg -> showToast(errMsg) }
        ).apply {
            isNoiseSuppressionEnabled = prefs.getBoolean("ns_enabled", true)
            isAcousticEchoCancellationEnabled = prefs.getBoolean("aec_enabled", true)
            opusDtxEnabled = prefs.getBoolean("opus_dtx", true)
            opusBitrateBps = prefs.getInt("opus_bitrate", 128000).coerceIn(8000, 128000)
            opusPtimeMs = if (prefs.getBoolean("opus_low_latency_10ms", false)) 10 else 20
        }
    }

    @Synchronized
    private fun ensureUdpProxy(): UdpProxy {
        val existing = udpProxy
        if (existing != null) {
            val mPort = myIcePort
            if (mPort != null && existing.localTargetPort != mPort) {
                existing.updateTargetPort(mPort)
            }
            return existing
        }
        val created = UdpProxy(targetPort = myIcePort) { data ->
            val relay = webRtcUdpRelay
            if (relay != null && relay.isUdpPathActive) {
                relay.sendPacket(data)
            } else {
                outgoingRtcWsChannel.trySend(data)
            }
        }
        created.start()
        udpProxy = created
        return created
    }

    private fun rewriteRemoteIceCandidate(sdp: String, proxyPort: Int): String {
        if (proxyPort <= 0) return sdp
        val parts = sdp.split(" ")
        if (parts.size >= 6 &&
            parts[1] == "1" &&
            parts[2].equals("udp", ignoreCase = true) &&
            parts[4] == "127.0.0.1"
        ) {
            val updated = parts.toMutableList()
            updated[5] = proxyPort.toString()
            return updated.joinToString(" ")
        }
        return sdp
    }

    private fun extractRtpLoopbackPort(sdp: String): Int? {
        if (!sdp.contains("127.0.0.1")) return null
        val parts = sdp.split(" ")
        if (parts.size >= 6 &&
            parts[1] == "1" &&
            parts[2].equals("udp", ignoreCase = true) &&
            parts[4] == "127.0.0.1"
        ) {
            return parts[5].toIntOrNull()
        }
        return null
    }

    @Synchronized
    private fun ensureDirectUdpStreamer(): DirectUdpAudioStreamer {
        val existing = directUdpStreamer
        if (existing != null) return existing
        val created = DirectUdpAudioStreamer(
            localPort = 8085,
            remotePort = 8085,
            authToken = signalingServer?.udpAuthToken ?: 0
        ) { audioData, lostBefore ->
            if (isGroupVoice) {
                playTaggedGroupAudio(audioData)
            } else {
                mediaStreamer?.playAudioData(audioData, lostBefore)
            }
        }.apply {
            onAudioFrameWithSender = { audioData, _, srcAddr ->
                if (isGroupVoice && isHostSignaling) {
                    sendAudio(audioData, excludePeerAddress = srcAddr)
                    val wsCount = signalingServer?.peerIpAddresses?.size ?: 0
                    if (wsCount > peerCount()) {
                        outgoingAudioChannel.trySend(audioData)
                    }
                }
            }
        }
        created.setRequireLinkLocal(activeNetworkMode == "nan")
        created.start()
        directUdpStreamer = created
        return created
    }

    @Synchronized
    private fun ensureWebRtcUdpRelay(): WebRtcUdpRelay {
        val existing = webRtcUdpRelay
        if (existing != null) return existing
        val created = WebRtcUdpRelay(
            localPort = 8086,
            remotePort = 8086,
            authToken = signalingServer?.udpAuthToken ?: 0
        ) { packet ->
            udpProxy?.sendUdpData(packet)
        }
        created.setRequireLinkLocal(activeNetworkMode == "nan")
        created.start()
        webRtcUdpRelay = created
        return created
    }

    private fun acquireCallLocks() {
        try {
            if (wifiLock == null) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wifiManager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "ProxiTap::CallServiceWifiLock"
                )
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w("CallService", "Failed to acquire wifiLock: ${e.message}")
        }

        try {
            if (wakeLock == null) {
                val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProxiTap::CallServiceCpuWakeLock")
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w("CallService", "Failed to acquire wakeLock: ${e.message}")
        }
    }

    private fun releaseCallLocks() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    inner class LocalBinder : Binder() {
        fun getService(): CallService = this@CallService
    }

    override fun onCreate() {
        super.onCreate()

        nanImpl = NanImpl(this)
        hotspotImpl = HotspotImpl(this)
        audioManagerCompat = AudioManagerCompat(
            context = this,
            onDevicesSelected = { _, inputDev, outputDev ->
                if (::webRtcClient.isInitialized && !webRtcNeedsReset) {
                    webRtcClient.setPreferredInputDevice(inputDev)
                }
                mediaStreamer?.setPreferredDevices(inputDev, outputDev)
            },
            onStatusToast = { msg -> showToast(msg) }
        )

        createNotificationChannel()

        val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(this)

        webRtcClient = createFreshWebRtcClient()

        val pttEnabled = prefs.getBoolean("hardware_ptt", false)
        hardwarePttManager = HardwarePttManager(this) {
            toggleMute()
        }.apply {
            isHardwarePttEnabled = pttEnabled
        }

        // Combined participants formatting runs on serviceScope for the lifetime of the bound service
        serviceScope.launch {
            _rawParticipants.collect { plist ->
                val formattedList = plist.map { p ->
                    val isMe = (p.id == myPeerId) || (isHostSignaling && p.id == "HOST")
                    val suffix = when {
                        isMe && p.isHost -> " (You, Host)"
                        isMe -> " (You)"
                        p.isHost -> " (Host)"
                        else -> ""
                    }
                    "${p.name}$suffix"
                }
                _participants.value = formattedList
            }
        }
    }

    companion object {
        const val ACTION_END_CALL = "com.tylerhats.proxitap.action.END_CALL"
        const val ACTION_SET_MUTE = "com.tylerhats.proxitap.action.SET_MUTE"
        private const val NOTIFICATION_CHANNEL_ID = "proxitap_call_channel_v2"
    }

    private fun encodeAndTagGroupOpus(opusBytes: ByteArray, rms: Float): ByteArray {
        val tag = myPeerId.hashCode() and 0xFFFF
        val seq = groupSeqCounter.getAndIncrement() and 0xFFFF
        val level = AudioPacketCodec.quantizeRms(rms)
        return AudioPacketCodec.encodeGroupPacket(tag, seq, level, opusBytes)
    }

    private fun sendGroupAudioPacket(packet: ByteArray) {
        val udp = directUdpStreamer
        if (udp != null && udp.hasActivePeer()) {
            udp.sendAudio(packet)
            if (isHostSignaling) {
                // Also mirror to any guests that haven't pinned UDP yet
                val udpCount = udp.peerCount()
                val wsCount = signalingServer?.peerIpAddresses?.size ?: 0
                if (wsCount > udpCount) {
                    outgoingAudioChannel.trySend(packet)
                }
            }
        } else if (isHostSignaling) {
            outgoingAudioChannel.trySend(packet)
        } else {
            signalingClient?.sendAudioData(packet)
        }
    }

    private fun markSpeakerActive(speakerTag: Int, rmsLevel: Int) {
        if (rmsLevel <= 0) return
        val peerId = speakerTagToPeerId[speakerTag] ?: return
        peerLastActiveMs[peerId] = System.currentTimeMillis()
    }

    private fun refreshSpeakingPeers() {
        val now = System.currentTimeMillis()
        val active = HashSet<String>()
        val iter = peerLastActiveMs.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value <= 450L) {
                active.add(e.key)
            } else {
                iter.remove()
            }
        }
        if (_speakingPeers.value != active) {
            _speakingPeers.value = active
        }
        if (isGroupVoice) {
            _isSpeaking.value = active.any { it != myPeerId && !(isHostSignaling && it == "HOST") }
        }
    }

    private fun playTaggedGroupAudio(data: ByteArray) {
        if (AudioPacketCodec.isGroupOpusPacket(data)) {
            val pkt = AudioPacketCodec.decodeGroupPacket(data) ?: return
            markSpeakerActive(pkt.speakerTag, pkt.rmsLevel)
            mediaStreamer?.playEncodedGroupAudio("spk_${pkt.speakerTag}", pkt.seqNum, pkt.opusPayload)
        } else if (data.size > 4 && data[0] == 'P'.code.toByte() && data[1] == 'T'.code.toByte()) {
            val speakerTag = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
            val pcm = data.copyOfRange(4, data.size)
            val rms = AudioPacketCodec.computePcm16Rms(pcm)
            markSpeakerActive(speakerTag, AudioPacketCodec.quantizeRms(rms))
            mediaStreamer?.playPeerAudioData("spk_$speakerTag", pcm)
        } else {
            mediaStreamer?.playPeerAudioData("default", data)
        }
    }

    fun initializeCall(
        mediaLobby: Boolean,
        bidirectional: Boolean,
        groupVoice: Boolean,
        mediaResult: Int = 0,
        mediaData: Intent? = null,
        requiresProjection: Boolean = false
    ) {
        val myEpoch: Long
        val prevTeardown: Job?
        val targetInitDeferred: CompletableDeferred<Unit>
        val activeScope: CoroutineScope

        synchronized(endCallLock) {
            if (isCallInitialized || isInitializingCall) {
                Log.d("CallService", "initializeCall skipped: already initialized or initializing for current call")
                return
            }
            isInitializingCall = true
            callLifecycleGen.incrementAndGet()
            myEpoch = sessionEpoch.get()
            prevTeardown = activeTeardownJob
            targetInitDeferred = initDeferred
            activeScope = callScope
            isMediaLobby = mediaLobby
            isBidirectional = bidirectional
            isGroupVoice = groupVoice
            if (callStartTime == 0L) {
                callStartTime = System.currentTimeMillis()
            }
        }

        val initJob = activeScope.launch {
            try {
                prevTeardown?.join()
                if (!isActive || sessionEpoch.get() != myEpoch) {
                    return@launch
                }

                acquireCallLocks()

                val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
                currentDynamicBitrate = prefs.getInt("opus_bitrate", 128000).coerceIn(8000, 128000)
                adaptiveRedController.reset()
                lastProbeSummary = null
                val useBluetoothMic = prefs.getBoolean("bluetooth_mic", true)

                val isVoiceMode = !mediaLobby || groupVoice
                // Do NOT steal AudioFocus from the host device's YouTube/TikTok/Spotify while capturing system audio
                val shouldRequestFocus = isVoiceMode || !requiresProjection

                if (isVoiceMode) {
                    hardwarePttManager?.start()
                } else {
                    hardwarePttManager?.stop()
                }

                // Launch single Group Voice / fallback outgoing WS loops for this call lifecycle
                activeScope.launch {
                    for (audioData in outgoingAudioChannel) {
                        if (!isActive) break
                        if (isHostSignaling) {
                            signalingServer?.broadcastAudioData(audioData)
                        }
                    }
                }
                activeScope.launch {
                    for (rtcPacket in outgoingRtcWsChannel) {
                        if (!isActive) break
                        if (isHostSignaling) {
                            signalingServer?.broadcastAudioData(rtcPacket)
                        } else {
                            signalingClient?.sendAudioData(rtcPacket)
                        }
                    }
                }

                if (!mediaLobby) {
                    // 1:1 Direct Voice (WebRTC) — do NOT instantiate MediaStreamer (avoids dual Voice Communication tracks)
                    val freshRtc = if (webRtcNeedsReset || !::webRtcClient.isInitialized || !webRtcClient.hasWebRtcInitialized()) {
                        createFreshWebRtcClient()
                    } else {
                        null
                    }
                    val rtc = synchronized(endCallLock) {
                        if (sessionEpoch.get() != myEpoch) {
                            null
                        } else {
                            if (freshRtc != null) {
                                webRtcClient = freshRtc
                                webRtcNeedsReset = false
                            }
                            webRtcClient
                        }
                    } ?: return@launch
                    if (!rtc.hasWebRtcInitialized()) {
                        try {
                            rtc.initWebRtcAndTracks()
                        } catch (e: Exception) {
                            Log.e("CallService", "Error initializing WebRTC", e)
                            showToast("Audio engine init error: ${e.message}")
                        }
                    }
                    rtc.startAudioLevelMonitoring { speaking ->
                        _isSpeaking.value = speaking
                    }
                } else {
                    // Media Sharing or Group Voice
                    val streamer = MediaStreamer(this@CallService)
                    val attached = synchronized(endCallLock) {
                        if (sessionEpoch.get() != myEpoch) {
                            false
                        } else {
                            mediaStreamer = streamer
                            true
                        }
                    }
                    if (!attached) {
                        streamer.stopAndAwait(500L)
                        return@launch
                    }
                    val isMono = groupVoice
                    val sampleRate = 48000
                    streamer.mediaFrameMs = prefs.getInt("media_frame_ms", 10).let { if (it == 5) 5 else 10 }
                    streamer.mediaBitrateBps = prefs.getInt("media_opus_bitrate", 160000).coerceIn(64000, 320000)
                    streamer.mediaRedEnabled = adaptiveRedController.isRedEnabled

                    val needsLocalPlayback = groupVoice || bidirectional || !requiresProjection
                    if (needsLocalPlayback) {
                        streamer.startPlayback(
                            isMono = isMono,
                            sampleRate = sampleRate,
                            enableMixer = groupVoice
                        )
                    }

                    if (!groupVoice && mediaResult != 0 && mediaData != null) {
                        val projectionManager =
                            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        val projection = projectionManager.getMediaProjection(mediaResult, mediaData)
                        if (projection != null) {
                            streamer.startCapture(
                                projection = projection,
                                enableSilenceSuppression = true,
                                onCaptureBlockedHint = {
                                    showToast(
                                        "No app audio detected. DRM/blocked apps like TikTok block capture — open it inside ProxiTap's Web Player instead.",
                                        Toast.LENGTH_LONG
                                    )
                                },
                                onProjectionStopped = {
                                    Log.w("CallService", "MediaProjection stopped by system/user")
                                    if (sessionEpoch.get() == myEpoch && isCallInitialized && !isEndingCall && isMediaLobby && !isGroupVoice) {
                                        showToast("Screen audio capture stopped")
                                        if (!isBidirectional) {
                                            mainHandler.post {
                                                if (sessionEpoch.get() == myEpoch && isCallInitialized && !isEndingCall) {
                                                    endCall()
                                                    sendBroadcast(Intent("com.tylerhats.proxitap.CALL_ENDED").setPackage(packageName))
                                                }
                                            }
                                        }
                                    }
                                }
                            ) { audioData ->
                                directUdpStreamer?.sendAudio(audioData)
                            }
                        }
                    } else if (groupVoice) {
                        val groupBitrate = prefs.getInt("group_opus_bitrate", 32000).coerceIn(12000, 96000)
                        var lastLocalRms = 0f
                        streamer.startMicrophoneCapture(
                            sampleRate = sampleRate,
                            enableOpus = true,
                            opusBitrateBps = groupBitrate,
                            onLocalRms = { rms, active ->
                                lastLocalRms = rms
                                if (active && !_isMuted.value) {
                                    peerLastActiveMs[myPeerId] = System.currentTimeMillis()
                                }
                            }
                        ) { audioData ->
                            if (!_isMuted.value) {
                                val pkt = encodeAndTagGroupOpus(audioData, lastLocalRms)
                                sendGroupAudioPacket(pkt)
                            }
                        }
                    }
                }

                if (!isActive || sessionEpoch.get() != myEpoch) {
                    return@launch
                }

                // Start audio routing once engines are ready so preferred devices apply immediately without duplicate switch
                audioManagerCompat.startCallMode(
                    voiceMode = isVoiceMode,
                    useBtMic = useBluetoothMic,
                    requestFocus = shouldRequestFocus
                )

                val completed = synchronized(endCallLock) {
                    if (sessionEpoch.get() != myEpoch) {
                        false
                    } else {
                        isCallInitialized = true
                        isInitializingCall = false
                        true
                    }
                }
                if (!completed) return@launch
                startStatsPoller()
                if (isGroupVoice) {
                    activeScope.launch {
                        while (isActive) {
                            refreshSpeakingPeers()
                            delay(250L)
                        }
                    }
                }
                targetInitDeferred.complete(Unit)
            } finally {
                synchronized(endCallLock) {
                    if (sessionEpoch.get() == myEpoch) {
                        isInitializingCall = false
                    }
                }
                if (!targetInitDeferred.isCompleted) {
                    targetInitDeferred.complete(Unit)
                }
            }
        }
        synchronized(endCallLock) {
            if (sessionEpoch.get() == myEpoch) {
                activeInitJob = initJob
            }
        }
    }

    private fun startStatsPoller() {
        statsPollerJob?.cancel()
        statsPollerJob = callScope.launch {
            while (isActive) {
                val stats = mutableMapOf<String, String>()
                stats["Audio Route"] = if (::audioManagerCompat.isInitialized) {
                    audioManagerCompat.currentRoute.value.label
                } else {
                    "Default"
                }
                stats["Media Streamer"] = if (mediaStreamer != null) "Active" else "Inactive"
                stats["Hardware PTT"] = if (hardwarePttManager?.isHardwarePttEnabled == true) "Enabled" else "Disabled"
                stats["Network Transport"] = if (isHostSignaling) "Server Mode ($activeNetworkMode)" else "Client Mode ($activeNetworkMode)"
                stats["Lobby Type"] = when {
                    isGroupVoice -> "Group Voice"
                    isMediaLobby && isBidirectional -> "Bidirectional Media (Direct UDP)"
                    isMediaLobby -> "Media Broadcast (Direct UDP)"
                    else -> "Direct Voice (WebRTC)"
                }
                stats["Audio Path"] = when {
                    isMediaLobby && !isGroupVoice -> "Direct UDP :8085"
                    isGroupVoice && directUdpStreamer?.hasActivePeer() == true -> "Direct UDP :8085 (WS Fallback)"
                    !isMediaLobby && webRtcUdpRelay?.isUdpPathActive == true -> "Direct UDP :8086"
                    !isMediaLobby -> "WebRTC (Signaling Relay)"
                    else -> "WebSocket Group Mixer"
                }
                stats["Audio Output"] = mediaStreamer?.activePlaybackBackend ?: if (!isMediaLobby) "WebRTC AudioDeviceModule" else "Inactive"
                val statsPrefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
                if (isMediaLobby && !isGroupVoice) {
                    val mediaBps = statsPrefs.getInt("media_opus_bitrate", 160000)
                    val frameMs = mediaStreamer?.mediaFrameMs ?: statsPrefs.getInt("media_frame_ms", 10)
                    stats["Audio Codec"] = "Opus CELT ${mediaBps / 1000} kbps (${frameMs}ms)"
                    stats["Media RED"] = if (adaptiveRedController.isRedEnabled) "Active (1-frame)" else "Standby"
                } else if (isGroupVoice) {
                    val grpBps = statsPrefs.getInt("group_opus_bitrate", 32000)
                    stats["Audio Codec"] = "Opus VoIP ${grpBps / 1000} kbps (48kHz, FEC)"
                } else {
                    val ptime = if (::webRtcClient.isInitialized) webRtcClient.opusPtimeMs else 20
                    stats["Audio Codec"] = "Opus ${currentDynamicBitrate / 1000} kbps (${ptime}ms, FEC)"
                    lastProbeSummary?.let { stats["DTX Recovery Probe"] = it }
                }
                if (isMediaLobby && isHostSignaling && peerMediaLosses.isNotEmpty()) {
                    val avgLoss = peerMediaLosses.values.average().toFloat()
                    stats["Link Loss"] = String.format(Locale.US, "%.1f%%", avgLoss)
                    if (!isGroupVoice) {
                        val redActive = adaptiveRedController.update(avgLoss)
                        mediaStreamer?.mediaRedEnabled = redActive
                    } else {
                        mediaStreamer?.updateGroupExpectedLoss(avgLoss.toInt().coerceIn(0, 30))
                    }
                } else if (isMediaLobby && !isGroupVoice && !isHostSignaling) {
                    val localLoss = directUdpStreamer?.lossTracker?.getLossRate() ?: 0f
                    val redActive = adaptiveRedController.update(localLoss)
                    mediaStreamer?.mediaRedEnabled = redActive
                }

                _connectionStats.value = stats

                if (_hasJoined.value) {
                    val pingMsg = JSONObject().apply {
                        put("type", "PING")
                        put("timestamp", System.currentTimeMillis())
                    }
                    if (isHostSignaling) {
                        _rawParticipants.value.forEach { p ->
                            if (p.id != "HOST") {
                                callScope.launch { signalingServer?.sendMessageToPeer(p.id, pingMsg) }
                            }
                        }
                    } else {
                        signalingClient?.sendMessage(pingMsg)
                        if (isMediaLobby) {
                            val rxLoss = directUdpStreamer?.lossTracker?.getLossRate() ?: 0f
                            val mediaStatsMsg = JSONObject().apply {
                                put("type", "MEDIA_STATS")
                                put("lossRate", rxLoss.toDouble())
                            }
                            signalingClient?.sendMessage(mediaStatsMsg)
                        }
                    }

                    val currentRawParts = _rawParticipants.value
                    val newQualities = mutableMapOf<String, PeerQuality>()

                    currentRawParts.forEach { p ->
                        val isMe = (p.id == myPeerId) || (isHostSignaling && p.id == "HOST")
                        if (!isMe) {
                            val ping = peerPings[p.id]

                            if (isMediaLobby && !isGroupVoice) {
                                val localRxLoss = directUdpStreamer?.lossTracker?.getLossRate() ?: 0f
                                val remoteRxLoss = if (isHostSignaling) peerMediaLosses[p.id] else null
                                val lossRate = when {
                                    isHostSignaling && !isBidirectional -> remoteRxLoss ?: 0f
                                    remoteRxLoss != null -> maxOf(localRxLoss, remoteRxLoss)
                                    else -> localRxLoss
                                }
                                val mediaBps = statsPrefs.getInt("media_opus_bitrate", 160000)
                                val effectiveBps = if (adaptiveRedController.isRedEnabled) mediaBps * 2 else mediaBps
                                newQualities[p.id] = PeerQuality(
                                    peerId = p.id,
                                    deviceName = p.name,
                                    pingMs = ping,
                                    packetLossRate = lossRate,
                                    isHost = p.isHost,
                                    bitrateBps = effectiveBps
                                )
                            } else if (!isMediaLobby) {
                                webRtcClient.getPeerConnectionQuality(p.id) { rtt, loss, hasTraffic ->
                                    val rttVal = rtt?.toLong() ?: ping
                                    val servicePrefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
                                    val dynamicEnabled = servicePrefs.getBoolean("dynamic_bitrate_enabled", true)
                                    val currentBitrate = if (isHostSignaling && dynamicEnabled) {
                                        currentDynamicBitrate
                                    } else {
                                        webRtcClient.opusBitrateBps
                                    }
                                    val q = PeerQuality(
                                        peerId = p.id,
                                        deviceName = p.name,
                                        pingMs = rttVal,
                                        packetLossRate = loss,
                                        isHost = p.isHost,
                                        bitrateBps = currentBitrate
                                    )
                                    synchronized(_peerQualities) {
                                        if (_hasJoined.value && _rawParticipants.value.any { it.id == p.id }) {
                                            val currentMap = _peerQualities.value.toMutableMap()
                                            currentMap[p.id] = q
                                            _peerQualities.value = currentMap
                                        }
                                    }

                                    if (isHostSignaling && !isGroupVoice && !isMediaLobby && dynamicEnabled) {
                                        val maxBitrate = servicePrefs.getInt("opus_bitrate", 128000).coerceIn(8000, 128000)
                                        if (hasTraffic) {
                                            val alpha = 0.35f
                                            val prevPing = smoothedPings[p.id]
                                            val nextPing = if (rttVal != null) {
                                                if (prevPing != null) (alpha.toDouble() * rttVal + (1.0 - alpha.toDouble()) * prevPing) else rttVal.toDouble()
                                            } else prevPing
                                            if (nextPing != null) smoothedPings[p.id] = nextPing

                                            val prevLoss = smoothedLosses[p.id]
                                            val nextLoss = if (loss != null) {
                                                if (prevLoss != null) (alpha * loss + (1f - alpha) * prevLoss) else loss
                                            } else prevLoss
                                            if (nextLoss != null) smoothedLosses[p.id] = nextLoss

                                            adjustDynamicBitrate(nextPing?.toLong(), nextLoss, maxBitrate)
                                        } else if (currentDynamicBitrate < maxBitrate &&
                                            (ping == null || ping <= 45L) &&
                                            webRtcUdpRelay?.isUdpPathActive == true &&
                                            probeInFlight.compareAndSet(false, true)
                                        ) {
                                            // Active DTX Recovery Probe: send full-size silent UDP packets to confirm link capacity
                                            val peerId = p.id
                                            callScope.launch {
                                                try {
                                                    val res = webRtcUdpRelay?.runRecoveryProbe(packetCount = 5, payloadBytes = 320)
                                                    if (res != null && res.avgRttMs != null) {
                                                        lastProbeSummary = String.format(
                                                            Locale.US,
                                                            "%d/%d ok (%.0fms, %.0f%% loss)",
                                                            res.received,
                                                            res.sent,
                                                            res.avgRttMs,
                                                            res.lossPct
                                                        )
                                                        smoothedPings[peerId] = res.avgRttMs
                                                        smoothedLosses[peerId] = res.lossPct
                                                        adjustDynamicBitrate(res.avgRttMs.toLong(), res.lossPct, maxBitrate)
                                                    }
                                                } finally {
                                                    probeInFlight.set(false)
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                val streamBitrate = statsPrefs.getInt("group_opus_bitrate", 32000)
                                val localRxLoss = directUdpStreamer?.lossTracker?.getLossRate() ?: 0f
                                val remoteRxLoss = if (isHostSignaling) peerMediaLosses[p.id] else null
                                val grpLoss = when {
                                    isHostSignaling -> remoteRxLoss ?: 0f
                                    else -> localRxLoss
                                }
                                newQualities[p.id] = PeerQuality(
                                    peerId = p.id,
                                    deviceName = p.name,
                                    pingMs = ping,
                                    packetLossRate = grpLoss,
                                    isHost = p.isHost,
                                    bitrateBps = streamBitrate
                                )
                            }
                        }
                    }

                    val validIds = currentRawParts.map { it.id }.toSet()
                    synchronized(_peerQualities) {
                        val currentMap = _peerQualities.value.toMutableMap()
                        currentMap.keys.retainAll(validIds)
                        newQualities.forEach { (id, q) -> currentMap[id] = q }
                        _peerQualities.value = currentMap
                    }

                    if (isHostSignaling) {
                        val updateMsg = JSONObject().apply {
                            put("type", "QUALITIES_UPDATE")
                            val array = JSONArray()
                            _peerQualities.value.forEach { (peerId, q) ->
                                array.put(
                                    JSONObject().apply {
                                        put("peerId", peerId)
                                        put("pingMs", q.pingMs ?: -1L)
                                        put("packetLossRate", q.packetLossRate?.toDouble() ?: -1.0)
                                        put("bitrateBps", q.bitrateBps ?: -1)
                                    }
                                )
                            }
                            put("qualities", array)
                        }
                        callScope.launch { signalingServer?.broadcastMessage(updateMsg) }
                    }
                } else {
                    if (_peerQualities.value.isNotEmpty()) {
                        _peerQualities.value = emptyMap()
                    }
                    peerPings.clear()
                }

                delay(2000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END_CALL) {
            Log.d("CallService", "Received ACTION_END_CALL from Notification")
            endCall()
            sendBroadcast(Intent("com.tylerhats.proxitap.CALL_ENDED").setPackage(packageName))
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_MUTE) {
            toggleMute()
            return START_STICKY
        }

        val isMedia = intent?.getBooleanExtra("isMediaLobby", false) ?: false
        val isBidi = intent?.getBooleanExtra("isBidirectional", false) ?: false
        val isGrp = intent?.getBooleanExtra("isGroupVoice", false) ?: false
        val requiresProjection = intent?.getBooleanExtra("requiresProjection", false) ?: false
        val intentEpoch = intent?.getLongExtra("start_epoch", -1L) ?: -1L

        val (isCancelledStart, notif) = synchronized(endCallLock) {
            if (intentEpoch != -1L && intentEpoch < minAcceptedStartEpoch) {
                true to createNotification()
            } else {
                // Keep track of callStartTime before notification creation so chronometer is accurate
                if (callStartTime == 0L) {
                    callStartTime = System.currentTimeMillis()
                }
                isMediaLobby = isMedia
                isBidirectional = isBidi
                isGroupVoice = isGrp
                false to createNotification()
            }
        }

        if (isCancelledStart) {
            Log.d("CallService", "Ignoring cancelled ghost start (epoch=$intentEpoch < $minAcceptedStartEpoch)")
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val fgsType = when {
            isMedia && requiresProjection && isBidi ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            isMedia && requiresProjection ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            isMedia && !isGrp ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            else ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        startForeground(1, notif, fgsType)

        val shouldInit = synchronized(endCallLock) {
            intent != null && intent.hasExtra("isMediaLobby") && !isCallInitialized && !isInitializingCall
        }
        if (shouldInit && intent != null) {
            val mResult = intent.getIntExtra("media_projection_result", 0)
            val mData = intent.getParcelableExtra("media_projection_data", Intent::class.java)
            initializeCall(
                mediaLobby = isMedia,
                bidirectional = isBidi,
                groupVoice = isGrp,
                mediaResult = mResult,
                mediaData = mData,
                requiresProjection = requiresProjection
            )
        }

        return START_NOT_STICKY
    }

    fun toggleMute() {
        val newMuted = !_isMuted.value
        _isMuted.value = newMuted

        if (isCallInitialized && !isEndingCall) {
            try {
                val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                notificationManager.notify(1, createNotification())
            } catch (_: Exception) {}
        }

        if (isMediaLobby && mediaStreamer != null) {
            return
        }

        if (::webRtcClient.isInitialized && !webRtcNeedsReset) {
            webRtcClient.setMute(newMuted)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (sharedPreferences == null || key == null) return

        when (key) {
            "ns_enabled" -> {
                val enabled = sharedPreferences.getBoolean(key, true)
                if (::webRtcClient.isInitialized) {
                    webRtcClient.isNoiseSuppressionEnabled = enabled
                    if (isCallInitialized && !isMediaLobby) {
                        webRtcClient.updateAudioConstraints(enabled, webRtcClient.isAcousticEchoCancellationEnabled)
                    }
                }
                if (isHostSignaling) broadcastSettings()
                if (isCallInitialized && isGroupVoice) restartMediaStreamerForGroupVoice()
            }
            "aec_enabled" -> {
                val enabled = sharedPreferences.getBoolean(key, true)
                if (::webRtcClient.isInitialized) {
                    webRtcClient.isAcousticEchoCancellationEnabled = enabled
                    if (isCallInitialized && !isMediaLobby) {
                        webRtcClient.updateAudioConstraints(webRtcClient.isNoiseSuppressionEnabled, enabled)
                    }
                }
                if (isHostSignaling) broadcastSettings()
                if (isCallInitialized && isGroupVoice) restartMediaStreamerForGroupVoice()
            }
            "hardware_ptt" -> {
                hardwarePttManager?.isHardwarePttEnabled = sharedPreferences.getBoolean(key, false)
            }
            "bluetooth_mic" -> {
                val useBluetooth = sharedPreferences.getBoolean(key, true)
                if (isCallInitialized && ::audioManagerCompat.isInitialized) {
                    audioManagerCompat.updateBluetoothMicPreference(useBluetooth)
                }
            }
            "opus_dtx" -> {
                val enabled = sharedPreferences.getBoolean(key, true)
                if (::webRtcClient.isInitialized) {
                    webRtcClient.opusDtxEnabled = enabled
                }
                if (isGroupVoice) {
                    mediaStreamer?.updateDtxSettings(enabled, sharedPreferences.getFloat("dtx_threshold", 50f))
                }
                if (isHostSignaling) broadcastSettings()
            }
            "opus_bitrate" -> {
                val bitrate = sharedPreferences.getInt(key, 128000).coerceIn(8000, 128000)
                currentDynamicBitrate = currentDynamicBitrate.coerceAtMost(bitrate)
                if (::webRtcClient.isInitialized) {
                    webRtcClient.opusBitrateBps = bitrate
                    if (isCallInitialized && !isMediaLobby) {
                        webRtcClient.applyAudioSettingsToActiveConnections()
                    }
                }
                if (isHostSignaling) broadcastSettings()
            }
            "opus_low_latency_10ms" -> {
                val lowLat = sharedPreferences.getBoolean(key, false)
                if (::webRtcClient.isInitialized) {
                    webRtcClient.opusPtimeMs = if (lowLat) 10 else 20
                    if (isHostSignaling && isCallInitialized && !isMediaLobby) {
                        broadcastSettings()
                        activeHostSignalingCallback?.let { cb ->
                            webRtcClient.renegotiateAllPeers(cb)
                        }
                    }
                }
            }
            "media_frame_ms" -> {
                val frameMs = sharedPreferences.getInt(key, 10).let { if (it == 5) 5 else 10 }
                mediaStreamer?.mediaFrameMs = frameMs
                if (isHostSignaling) broadcastSettings()
            }
            "media_opus_bitrate" -> {
                val bps = sharedPreferences.getInt(key, 160000).coerceIn(64000, 320000)
                mediaStreamer?.updateMediaBitrate(bps)
                if (isHostSignaling) broadcastSettings()
            }
            "group_opus_bitrate" -> {
                val bps = sharedPreferences.getInt(key, 32000).coerceIn(12000, 96000)
                mediaStreamer?.updateGroupOpusBitrate(bps)
                if (isHostSignaling) broadcastSettings()
            }
            "dtx_threshold" -> {
                val thresh = sharedPreferences.getFloat(key, 50f).coerceIn(10f, 250f)
                if (isGroupVoice) {
                    mediaStreamer?.updateDtxSettings(sharedPreferences.getBoolean("opus_dtx", true), thresh)
                }
                if (isHostSignaling) broadcastSettings()
            }
            "group_sample_rate" -> {
                val rate = sharedPreferences.getInt(key, 16000)
                if (isHostSignaling) broadcastSettings()
                if (isCallInitialized && isGroupVoice) restartMediaStreamerForGroupVoice(rate)
            }
            "display_name" -> {
                val newName = sharedPreferences.getString(key, Build.MODEL) ?: Build.MODEL
                if (isHostSignaling) {
                    callScope.launch { signalingServer?.updateHostName(newName) }
                } else if (isCallInitialized) {
                    val updateMsg = JSONObject().apply {
                        put("type", "UPDATE_NAME")
                        put("name", newName)
                    }
                    signalingClient?.sendMessage(updateMsg)
                }
            }
            "max_participants" -> {
                val maxParts = if (!isMediaLobby || (isBidirectional && !isGroupVoice)) 2 else sharedPreferences.getInt(key, 4)
                signalingServer?.maxParticipants = maxParts
            }
        }
    }

    private fun restartMediaStreamerForGroupVoice(customRate: Int? = null) {
        callScope.launch {
            mediaStreamerMutex.withLock {
                if (!isCallInitialized || !isGroupVoice) return@withLock
                val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
                val groupBitrate = prefs.getInt("group_opus_bitrate", 32000).coerceIn(12000, 96000)
                val sampleRate = 48000
                Log.d("CallService", "Restarting MediaStreamer for Group Voice (Opus 48kHz @ ${groupBitrate / 1000} kbps)")
                try { mediaStreamer?.stopAndAwait(800L) } catch (_: Exception) {}

                val newStreamer = MediaStreamer(this@CallService)
                mediaStreamer = newStreamer
                try {
                    newStreamer.startPlayback(isMono = true, sampleRate = sampleRate, enableMixer = true)
                    var lastLocalRms = 0f
                    newStreamer.startMicrophoneCapture(
                        sampleRate = sampleRate,
                        enableOpus = true,
                        opusBitrateBps = groupBitrate,
                        onLocalRms = { rms, active ->
                            lastLocalRms = rms
                            if (active && !_isMuted.value) {
                                peerLastActiveMs[myPeerId] = System.currentTimeMillis()
                            }
                        }
                    ) { audioData ->
                        if (!_isMuted.value) {
                            val pkt = encodeAndTagGroupOpus(audioData, lastLocalRms)
                            sendGroupAudioPacket(pkt)
                        }
                    }
                } catch (e: Exception) {
                    Log.e("CallService", "Error restarting group streamer", e)
                }

                if (::audioManagerCompat.isInitialized) {
                    audioManagerCompat.applyRoute(audioManagerCompat.currentRoute.value)
                }
            }
        }
    }

    private fun broadcastSettings() {
        if (!isHostSignaling) return
        val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        val dynamicEnabled = prefs.getBoolean("dynamic_bitrate_enabled", true)
        val finalBitrate = if (!isGroupVoice && !isMediaLobby && dynamicEnabled) {
            currentDynamicBitrate
        } else {
            prefs.getInt("opus_bitrate", 128000).coerceIn(8000, 128000)
        }

        val settingsMsg = JSONObject().apply {
            put("type", "SETTINGS")
            put("opusBitrate", finalBitrate)
            put("opusDtx", prefs.getBoolean("opus_dtx", true))
            put("opusPtimeMs", if (prefs.getBoolean("opus_low_latency_10ms", false)) 10 else 20)
            put("mediaFrameMs", prefs.getInt("media_frame_ms", 10).let { if (it == 5) 5 else 10 })
            put("mediaOpusBitrate", prefs.getInt("media_opus_bitrate", 160000).coerceIn(64000, 320000))
            put("groupOpusBitrate", prefs.getInt("group_opus_bitrate", 32000).coerceIn(12000, 96000))
            put("dtxThreshold", prefs.getFloat("dtx_threshold", 50f).toDouble())
            put("nsEnabled", prefs.getBoolean("ns_enabled", true))
            put("aecEnabled", prefs.getBoolean("aec_enabled", true))
            put("groupSampleRate", prefs.getInt("group_sample_rate", 16000))
        }
        callScope.launch { signalingServer?.broadcastMessage(settingsMsg) }
    }

    private fun adjustDynamicBitrate(ping: Long?, loss: Float?, targetMaxBitrate: Int) {
        val steps = listOf(8000, 16000, 24000, 32000, 48000, 64000, 96000, 128000)
        var currentIndex = steps.indexOf(currentDynamicBitrate)
        if (currentIndex == -1) {
            currentIndex = steps.indexOfFirst { it >= currentDynamicBitrate }.takeIf { it >= 0 } ?: (steps.size - 1)
        }
        val targetIndex = steps.indexOfLast { it <= targetMaxBitrate }.coerceAtLeast(0)

        var newIndex = currentIndex
        if (ping != null && loss != null) {
            if (ping > 220 || loss > 8f) {
                newIndex = (currentIndex - 2).coerceIn(0, targetIndex)
                successiveExcellentReadings = 0
            } else if (ping > 120 || loss > 4f) {
                val stepDown = if (currentIndex >= 4) 2 else 1
                newIndex = (currentIndex - stepDown).coerceIn(0, targetIndex)
                successiveExcellentReadings = 0
            } else if (ping > 75 || loss > 1.5f) {
                newIndex = (currentIndex - 1).coerceIn(0, targetIndex)
                successiveExcellentReadings = 0
            } else if (ping <= 45 && loss <= 0.5f) {
                successiveExcellentReadings++
                if (successiveExcellentReadings >= 2) {
                    newIndex = (currentIndex + 1).coerceIn(0, targetIndex)
                    successiveExcellentReadings = 0
                } else {
                    newIndex = currentIndex.coerceAtMost(targetIndex)
                }
            } else {
                successiveExcellentReadings = 0
                newIndex = currentIndex.coerceAtMost(targetIndex)
            }
        } else {
            newIndex = currentIndex.coerceAtMost(targetIndex)
        }

        val newBitrate = steps[newIndex]
        if (newBitrate != currentDynamicBitrate) {
            currentDynamicBitrate = newBitrate
            webRtcClient.opusBitrateBps = newBitrate
            webRtcClient.applyAudioSettingsToActiveConnections()
            Log.d("CallService", "Dynamic Quality Adjustment: ${newBitrate / 1000} kbps (Ping=${ping}ms, Loss=${loss}%)")
            broadcastSettings()
        }
    }

    private fun handleParticipantsUpdate(json: JSONObject) {
        val array = json.getJSONArray("participants")
        val list = ArrayList<RawParticipant>(array.length())
        for (i in 0 until array.length()) {
            val p = array.getJSONObject(i)
            list.add(
                RawParticipant(
                    id = p.getString("id"),
                    name = p.getString("name"),
                    isHost = p.optBoolean("isHost", false)
                )
            )
        }
        val previousIds = _rawParticipants.value.map { it.id }.toSet()
        val validIds = list.map { it.id }.toSet()
        speakerTagToPeerId.clear()
        list.forEach { p -> speakerTagToPeerId[p.id.hashCode() and 0xFFFF] = p.id }
        _rawParticipants.value = list

        if (isGroupVoice) {
            for (removedId in previousIds) {
                if (removedId !in validIds && removedId != "HOST" && removedId != myPeerId) {
                    mediaStreamer?.removePeerAudio("spk_${removedId.hashCode() and 0xFFFF}")
                    peerLastActiveMs.remove(removedId)
                }
            }
        }

        peerPings.keys.retainAll(validIds)
        smoothedPings.keys.retainAll(validIds)
        smoothedLosses.keys.retainAll(validIds)
        peerMediaLosses.keys.retainAll(validIds)
        synchronized(_peerQualities) {
            val currentMap = _peerQualities.value.toMutableMap()
            if (currentMap.keys.retainAll(validIds)) {
                _peerQualities.value = currentMap
            }
        }
    }

    fun startHostSignaling(
        mode: String = "nan",
        pin: String = "",
        sessionId: String = nanImpl.currentSessionId,
        port: Int = 8080
    ) {
        callLifecycleGen.incrementAndGet()
        activeNetworkMode = mode
        _isConnecting.value = false
        _isReconnecting.value = false
        myPeerId = "HOST"

        callScope.launch {
            initDeferred.await()
            if (signalingServer != null) {
                Log.d("CallService", "Signaling Server already running")
                return@launch
            }

            isHostSignaling = true
            _isHostSignalingFlow.value = true

            val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
            val hostDisplayName = prefs.getString("display_name", Build.MODEL) ?: Build.MODEL
            val maxParts = if (!isMediaLobby || (isBidirectional && !isGroupVoice)) 2 else prefs.getInt("max_participants", 4)
            val resolvedSessionId = if (mode == "nan" && sessionId.isBlank()) nanImpl.currentSessionId else sessionId

            val srv = SignalingServer().apply {
                hostName = hostDisplayName
                maxParticipants = maxParts
                expectedPin = pin
                expectedSessionId = resolvedSessionId
                requireLinkLocalIpv6 = (mode == "nan")
            }
            signalingServer = srv

            if (isMediaLobby) {
                ensureDirectUdpStreamer().updateAuthToken(srv.udpAuthToken)
            } else {
                ensureUdpProxy()
                ensureWebRtcUdpRelay().updateAuthToken(srv.udpAuthToken)
            }

            val netMgr = getNetworkManager(mode)
            netMgr.onHostPeerNetworkAvailable = { peerIp, _, peerAddr ->
                if (isMediaLobby) {
                    directUdpStreamer?.addOrUpdatePeer(peerIp, peerAddr)
                } else {
                    webRtcUdpRelay?.updatePeerAddress(peerAddr)
                }
            }
            netMgr.onHostPeerLost = { lostIp ->
                if (lostIp != null) {
                    if (isMediaLobby) {
                        directUdpStreamer?.removePeer(lostIp)
                    } else {
                        webRtcUdpRelay?.removePeer(lostIp)
                    }
                }
            }

            if (mode == "nan") {
                nanImpl.hostPeerInetAddresses.values.forEach { addr ->
                    val cleanIp = addr.hostAddress?.split('%')?.first() ?: return@forEach
                    if (isMediaLobby) {
                        directUdpStreamer?.addOrUpdatePeer(cleanIp, addr)
                    } else {
                        webRtcUdpRelay?.updatePeerAddress(addr)
                    }
                }
            }

            val hostSignalingCallback = object : WebRtcClient.SignalingCallback {
                override fun onOfferCreated(peerId: String, sdp: String) {
                    val offerMsg = JSONObject().apply {
                        put("type", "OFFER")
                        put("target", peerId)
                        put("sdp", sdp)
                    }
                    callScope.launch { signalingServer?.sendMessageToPeer(peerId, offerMsg) }
                }

                override fun onAnswerCreated(peerId: String, sdp: String) {}

                override fun onIceCandidate(peerId: String, sdpMid: String, sdpMLineIndex: Int, sdp: String) {
                    if (!isCallInitialized || isEndingCall) return
                    extractRtpLoopbackPort(sdp)?.let { portVal ->
                        myIcePort = portVal
                        ensureUdpProxy().updateTargetPort(portVal)
                        val iceMsg = JSONObject().apply {
                            put("type", "ICE")
                            put("target", peerId)
                            put("sdpMid", sdpMid)
                            put("sdpMLineIndex", sdpMLineIndex)
                            put("sdp", sdp)
                        }
                        callScope.launch { signalingServer?.sendMessageToPeer(peerId, iceMsg) }
                    }
                }

                override fun onIceConnectionStateChanged(peerId: String, state: PeerConnection.IceConnectionState) {
                    val cb = this
                    if (state == PeerConnection.IceConnectionState.FAILED) {
                        showToast("Voice link unstable, renegotiating with client...")
                        callScope.launch {
                            delay(300L)
                            if (_rawParticipants.value.any { it.id == peerId }) {
                                webRtcClient.createPeerConnection(peerId, isHost = true, cb)
                                webRtcClient.createOffer(peerId, cb)
                            }
                        }
                    }
                }
            }
            activeHostSignalingCallback = hostSignalingCallback

            fun setupPeerSession(senderId: String) {
                val peerIp = signalingServer?.peerIpAddresses?.get(senderId)
                if (isMediaLobby) {
                    val streamer = ensureDirectUdpStreamer()
                    val scopedAddr = nanImpl.hostPeerInetAddresses.values.firstOrNull {
                        it.hostAddress?.split('%')?.first() == peerIp
                    }
                    if (scopedAddr != null && peerIp != null) {
                        streamer.addOrUpdatePeer(peerIp, scopedAddr)
                    } else if (peerIp != null) {
                        streamer.addOrUpdatePeerIp(peerIp, peerIp)
                    }
                    broadcastSettings()
                } else {
                    val relay = ensureWebRtcUdpRelay()
                    val scopedAddr = nanImpl.hostPeerInetAddresses.values.firstOrNull {
                        it.hostAddress?.split('%')?.first() == peerIp
                    } ?: nanImpl.lastPeerInetAddress
                    if (scopedAddr != null) {
                        relay.updatePeerAddress(scopedAddr)
                    } else if (peerIp != null) {
                        relay.updatePeerIp(peerIp)
                    }

                    ensureUdpProxy()
                    webRtcClient.createPeerConnection(senderId, isHost = true, hostSignalingCallback)
                    webRtcClient.createOffer(senderId, hostSignalingCallback)

                    broadcastSettings()
                }
            }

            callScope.launch {
                srv.incomingMessages.collect { (senderId, json) ->
                    try {
                        when (json.optString("type")) {
                            "PONG" -> {
                                val timestamp = json.optLong("timestamp")
                                if (timestamp > 0L) {
                                    peerPings[senderId] = System.currentTimeMillis() - timestamp
                                }
                            }
                            "MEDIA_STATS" -> {
                                val reportedLoss = json.optDouble("lossRate", -1.0).toFloat()
                                if (reportedLoss >= 0f) {
                                    peerMediaLosses[senderId] = reportedLoss.coerceIn(0f, 100f)
                                }
                            }
                            "JOIN" -> {
                                Log.d("CallService", "Peer $senderId joined.")
                                val newIp = srv.peerIpAddresses[senderId]
                                val oldIp = hostPeerIps[senderId]
                                if (oldIp != null && oldIp != newIp && !srv.peerIpAddresses.containsValue(oldIp)) {
                                    directUdpStreamer?.removePeer(oldIp)
                                    if (!isMediaLobby) webRtcUdpRelay?.removePeer(oldIp)
                                }
                                if (newIp != null) {
                                    hostPeerIps[senderId] = newIp
                                }
                                setupPeerSession(senderId)
                            }
                            "REQUEST_OFFER" -> {
                                Log.d("CallService", "Peer $senderId requested fresh WebRTC OFFER")
                                showToast("Re-syncing audio channel with client...")
                                setupPeerSession(senderId)
                            }
                            "LEAVE" -> {
                                Log.d("CallService", "Peer $senderId left.")
                                val leftIp = json.optString("peerIp", "").ifEmpty { null }
                                    ?: hostPeerIps.remove(senderId)
                                    ?: srv.peerIpAddresses[senderId]
                                hostPeerIps.remove(senderId)
                                peerPings.remove(senderId)
                                smoothedPings.remove(senderId)
                                smoothedLosses.remove(senderId)
                                peerMediaLosses.remove(senderId)
                                synchronized(_peerQualities) {
                                    val currentMap = _peerQualities.value.toMutableMap()
                                    if (currentMap.remove(senderId) != null) {
                                        _peerQualities.value = currentMap
                                    }
                                }
                                if (!isMediaLobby) {
                                    webRtcClient.removePeerConnection(senderId)
                                    myIcePort = null
                                    udpProxy?.resetTarget()
                                    while (outgoingRtcWsChannel.tryReceive().isSuccess) { /* clear stale ICE/DTLS packets */ }
                                    successiveExcellentReadings = 0
                                    if (srv.peerIpAddresses.isEmpty()) {
                                        val configuredBitrate = prefs.getInt("opus_bitrate", 64000).coerceAtLeast(8000)
                                        currentDynamicBitrate = configuredBitrate
                                        webRtcClient.opusBitrateBps = configuredBitrate
                                    }
                                    if (leftIp != null && !srv.peerIpAddresses.containsValue(leftIp)) {
                                        webRtcUdpRelay?.removePeer(leftIp)
                                    } else if (srv.peerIpAddresses.isEmpty()) {
                                        webRtcUdpRelay?.clearPeer()
                                    }
                                } else if (!isGroupVoice) {
                                    if (leftIp != null && !srv.peerIpAddresses.containsValue(leftIp)) {
                                        directUdpStreamer?.removePeer(leftIp)
                                    }
                                } else {
                                    mediaStreamer?.removePeerAudio("spk_${senderId.hashCode() and 0xFFFF}")
                                }
                            }
                            "PARTICIPANTS_UPDATE" -> {
                                handleParticipantsUpdate(json)
                            }
                            "ANSWER" -> {
                                if (!isMediaLobby) {
                                    val sdp = json.optString("sdp")
                                    if (sdp.isNotEmpty()) {
                                        webRtcClient.handleRemoteAnswer(senderId, sdp)
                                    }
                                }
                            }
                            "ICE" -> {
                                if (!isMediaLobby) {
                                    val rawSdp = json.optString("sdp")
                                    if (rawSdp.isNotEmpty() && extractRtpLoopbackPort(rawSdp) != null) {
                                        val proxy = ensureUdpProxy()
                                        val rewrittenSdp = rewriteRemoteIceCandidate(rawSdp, proxy.localListenPort)
                                        webRtcClient.handleRemoteIceCandidate(
                                            senderId,
                                            json.optString("sdpMid"),
                                            json.optInt("sdpMLineIndex", 0),
                                            rewrittenSdp
                                        )
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w("CallService", "Error processing host signaling message: ${e.message}")
                    }
                }
            }

            callScope.launch {
                srv.incomingAudio.collect { (_, audioData) ->
                    if (isGroupVoice) {
                        playTaggedGroupAudio(audioData)
                    } else if (!isMediaLobby) {
                        udpProxy?.sendUdpData(audioData)
                    }
                }
            }

            srv.startServer(port)
        }
    }

    fun startPeerSignaling(
        mode: String = "nan",
        hostIp: String,
        pin: String = "",
        sessionId: String = nanImpl.currentSessionId,
        port: Int = 8080
    ) {
        callLifecycleGen.incrementAndGet()
        activeNetworkMode = mode
        callScope.launch {
            initDeferred.await()
            if (signalingClient != null) {
                Log.d("CallService", "Signaling Client already running")
                return@launch
            }

            isHostSignaling = false
            _isHostSignalingFlow.value = false

            val netMgr = getNetworkManager(mode)
            val activeNet = netMgr.getActiveNetwork()
            val peerAddr = netMgr.getPeerInetAddress()

            if (isMediaLobby) {
                val streamer = ensureDirectUdpStreamer()
                if (peerAddr != null) streamer.addOrUpdatePeer("HOST", peerAddr)
                else streamer.addOrUpdatePeerIp("HOST", hostIp)
                streamer.bindToNetwork(activeNet)
            } else {
                ensureUdpProxy()
                val relay = ensureWebRtcUdpRelay()
                if (peerAddr != null) relay.updatePeerAddress(peerAddr)
                else relay.updatePeerIp(hostIp)
                relay.bindToNetwork(activeNet)
            }

            netMgr.onPeerNetworkAvailable = { net, newHostIp, newPeerAddr ->
                val cleanNewIp = newHostIp.ifBlank { newPeerAddr?.hostAddress ?: "" }
                if (cleanNewIp.isNotEmpty()) {
                    signalingClient?.updateHostIp(cleanNewIp)
                }
                directUdpStreamer?.let { streamer ->
                    if (newPeerAddr != null) streamer.addOrUpdatePeer("HOST", newPeerAddr)
                    else if (cleanNewIp.isNotEmpty()) streamer.addOrUpdatePeerIp("HOST", cleanNewIp)
                    streamer.bindToNetwork(net)
                }
                webRtcUdpRelay?.let { relay ->
                    if (newPeerAddr != null) relay.updatePeerAddress(newPeerAddr)
                    else if (cleanNewIp.isNotEmpty()) relay.updatePeerIp(cleanNewIp)
                    relay.bindToNetwork(net)
                }
            }

            val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
            val deviceName = prefs.getString("display_name", Build.MODEL) ?: Build.MODEL
            val client = SignalingClient(
                initialHostIp = hostIp,
                port = port,
                onStatusMessage = { msg -> showToast(msg) }
            )
            signalingClient = client
            val resolvedSessionId = if (mode == "nan" && sessionId.isBlank()) nanImpl.currentSessionId else sessionId

            var hasConnectedOnce = false
            var connectedTimestamp = 0L
            var handshakeWatchdogJob: Job? = null

            callScope.launch {
                client.connectionState.collect { state ->
                    when (state) {
                        ConnectionState.CONNECTED -> {
                            connectedTimestamp = System.currentTimeMillis()
                            _isConnecting.value = false
                            _isReconnecting.value = false

                            handshakeWatchdogJob?.cancel()
                            handshakeWatchdogJob = callScope.launch {
                                delay(2200L)
                                if (client.connectionState.value == ConnectionState.CONNECTED &&
                                    _rawParticipants.value.isEmpty()
                                ) {
                                    Log.w("CallService", "No PARTICIPANTS_UPDATE after 2.2s; re-sending JOIN")
                                    showToast("Syncing lobby state with host...")
                                    client.sendJoinMessage(myPeerId, deviceName)
                                }

                                if (!isMediaLobby) {
                                    delay(2300L)
                                    val iceState = webRtcClient.getIceConnectionState("HOST")
                                    if (client.connectionState.value == ConnectionState.CONNECTED &&
                                        iceState != PeerConnection.IceConnectionState.CONNECTED &&
                                        iceState != PeerConnection.IceConnectionState.COMPLETED
                                    ) {
                                        Log.w("CallService", "WebRTC ICE not connected after 4.5s (state=$iceState); requesting fresh OFFER")
                                        showToast("Voice link slow to start, retrying audio handshake...")
                                        val reqOffer = JSONObject().apply {
                                            put("type", "REQUEST_OFFER")
                                            put("peerId", myPeerId)
                                        }
                                        client.sendMessage(reqOffer)
                                    }
                                }
                            }
                        }
                        ConnectionState.CONNECTING,
                        ConnectionState.DISCONNECTED -> {
                            handshakeWatchdogJob?.cancel()
                            if (connectedTimestamp > 0L && (System.currentTimeMillis() - connectedTimestamp) > 3000L) {
                                hasConnectedOnce = true
                            }
                            if (hasConnectedOnce) {
                                _isConnecting.value = false
                                _isReconnecting.value = true
                            } else {
                                _isConnecting.value = true
                                _isReconnecting.value = false
                            }
                        }
                    }
                }
            }

            val signalingCallback = object : WebRtcClient.SignalingCallback {
                override fun onOfferCreated(peerId: String, sdp: String) {}

                override fun onAnswerCreated(peerId: String, sdp: String) {
                    val answerMsg = JSONObject().apply {
                        put("type", "ANSWER")
                        put("target", peerId)
                        put("sdp", sdp)
                    }
                    client.sendMessage(answerMsg)
                }

                override fun onIceCandidate(peerId: String, sdpMid: String, sdpMLineIndex: Int, sdp: String) {
                    if (!isCallInitialized || isEndingCall) return
                    extractRtpLoopbackPort(sdp)?.let { portVal ->
                        myIcePort = portVal
                        ensureUdpProxy().updateTargetPort(portVal)
                        val iceMsg = JSONObject().apply {
                            put("type", "ICE")
                            put("target", peerId)
                            put("sdpMid", sdpMid)
                            put("sdpMLineIndex", sdpMLineIndex)
                            put("sdp", sdp)
                        }
                        client.sendMessage(iceMsg)
                    }
                }

                override fun onIceConnectionStateChanged(peerId: String, state: PeerConnection.IceConnectionState) {
                    if (state == PeerConnection.IceConnectionState.FAILED) {
                        showToast("Voice stream interrupted, re-establishing audio...")
                        val reqOffer = JSONObject().apply {
                            put("type", "REQUEST_OFFER")
                            put("peerId", myPeerId)
                        }
                        client.sendMessage(reqOffer)
                    }
                }
            }

            callScope.launch {
                client.incomingMessages.collect { json ->
                    try {
                        when (json.optString("type")) {
                            "PONG" -> {
                                val timestamp = json.optLong("timestamp")
                                if (timestamp > 0L) {
                                    peerPings["HOST"] = System.currentTimeMillis() - timestamp
                                }
                            }
                            "WELCOME" -> {
                                val token = json.optInt("udpAuthToken", 0)
                                if (token != 0) {
                                    directUdpStreamer?.updateAuthToken(token)
                                    webRtcUdpRelay?.updateAuthToken(token)
                                }
                            }
                            "QUALITIES_UPDATE" -> {
                                val array = json.optJSONArray("qualities") ?: return@collect
                                val currentParts = _rawParticipants.value
                                val validIds = currentParts.map { it.id }.toSet()
                                val updatedIds = HashSet<String>()
                                synchronized(_peerQualities) {
                                    val newQualities = _peerQualities.value.toMutableMap()
                                    for (i in 0 until array.length()) {
                                        val obj = array.optJSONObject(i) ?: continue
                                        val peerId = obj.optString("peerId")
                                        if (peerId.isEmpty() || peerId == myPeerId) continue
                                        if (validIds.isNotEmpty() && peerId !in validIds) continue
                                        val part = currentParts.find { it.id == peerId }
                                        val ping = obj.optLong("pingMs", -1L)
                                        val loss = obj.optDouble("packetLossRate", -1.0)
                                        val bRate = obj.optInt("bitrateBps", -1)
                                        updatedIds.add(peerId)
                                        newQualities[peerId] = PeerQuality(
                                            peerId = peerId,
                                            deviceName = part?.name ?: "Unknown Device",
                                            pingMs = if (ping >= 0) ping else null,
                                            packetLossRate = if (loss >= 0) loss.toFloat() else null,
                                            isHost = part?.isHost ?: false,
                                            bitrateBps = if (bRate >= 0) bRate else null
                                        )
                                    }
                                    newQualities.keys.retainAll { key ->
                                        key == "HOST" || (key in updatedIds && (validIds.isEmpty() || key in validIds))
                                    }
                                    _peerQualities.value = newQualities
                                }
                            }
                            "REJECT" -> {
                                val reason = json.optString("reason", "Connection rejected")
                                Log.w("CallService", "Rejected by Host: $reason")
                                showToast("Connection failed: $reason", Toast.LENGTH_LONG)
                                endCall(sendLeave = false)
                                sendBroadcast(Intent("com.tylerhats.proxitap.CALL_ENDED").setPackage(packageName))
                            }
                            "SESSION_CLOSED" -> {
                                Log.d("CallService", "Host closed the session. Ending call.")
                                showToast("Host ended the lobby")
                                endCall(sendLeave = false)
                                sendBroadcast(Intent("com.tylerhats.proxitap.CALL_ENDED").setPackage(packageName))
                            }
                            else -> {
                                if (json.has("target") && json.optString("target") != myPeerId) return@collect
                                when (json.optString("type")) {
                                    "PARTICIPANTS_UPDATE" -> {
                                        handleParticipantsUpdate(json)
                                    }
                                    "SETTINGS" -> {
                                        val bitrate = json.optInt("opusBitrate", 128000).coerceIn(8000, 128000)
                                        val dtx = json.optBoolean("opusDtx", true)
                                        val ptimeMs = json.optInt("opusPtimeMs", 20).let { if (it == 10) 10 else 20 }
                                        val mediaFrameMs = json.optInt("mediaFrameMs", 10).let { if (it == 5) 5 else 10 }
                                        val mediaOpusBitrate = json.optInt("mediaOpusBitrate", 160000).coerceIn(64000, 320000)
                                        val groupOpusBitrate = json.optInt("groupOpusBitrate", 32000).coerceIn(12000, 96000)
                                        val dtxThresh = json.optDouble("dtxThreshold", 50.0).toFloat().coerceIn(10f, 250f)
                                        val ns = json.optBoolean("nsEnabled", true)
                                        val aec = json.optBoolean("aecEnabled", true)
                                        val rawSampleRate = json.optInt("groupSampleRate", 16000)
                                        val groupSampleRate = if (rawSampleRate in setOf(8000, 16000, 32000, 44100)) rawSampleRate else 16000

                                        val localPrefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
                                        val oldNs = localPrefs.getBoolean("ns_enabled", true)
                                        val oldAec = localPrefs.getBoolean("aec_enabled", true)

                                        val nsChanged = oldNs != ns
                                        val aecChanged = oldAec != aec

                                        localPrefs.unregisterOnSharedPreferenceChangeListener(this@CallService)
                                        localPrefs.edit {
                                            putBoolean("opus_dtx", dtx)
                                            putBoolean("opus_low_latency_10ms", ptimeMs == 10)
                                            putInt("media_frame_ms", mediaFrameMs)
                                            putInt("media_opus_bitrate", mediaOpusBitrate)
                                            putInt("group_opus_bitrate", groupOpusBitrate)
                                            putFloat("dtx_threshold", dtxThresh)
                                            putBoolean("ns_enabled", ns)
                                            putBoolean("aec_enabled", aec)
                                            putInt("group_sample_rate", groupSampleRate)
                                        }
                                        localPrefs.registerOnSharedPreferenceChangeListener(this@CallService)

                                        if (!isMediaLobby) {
                                            webRtcClient.opusBitrateBps = bitrate
                                            webRtcClient.opusDtxEnabled = dtx
                                            webRtcClient.opusPtimeMs = ptimeMs
                                            webRtcClient.isNoiseSuppressionEnabled = ns
                                            webRtcClient.isAcousticEchoCancellationEnabled = aec
                                            webRtcClient.applyAudioSettingsToActiveConnections()
                                            if (nsChanged || aecChanged) {
                                                webRtcClient.updateAudioConstraints(ns, aec)
                                            }
                                        } else if (isGroupVoice) {
                                            mediaStreamer?.updateDtxSettings(dtx, dtxThresh)
                                            mediaStreamer?.updateGroupOpusBitrate(groupOpusBitrate)
                                            if (nsChanged || aecChanged) {
                                                restartMediaStreamerForGroupVoice(48000)
                                            }
                                        } else {
                                            mediaStreamer?.mediaFrameMs = mediaFrameMs
                                            mediaStreamer?.updateMediaBitrate(mediaOpusBitrate)
                                        }
                                    }
                                    "OFFER" -> {
                                        if (!isMediaLobby) {
                                            val sdp = json.optString("sdp")
                                            if (sdp.isNotEmpty()) {
                                                webRtcClient.createPeerConnection("HOST", isHost = false, signalingCallback)
                                                webRtcClient.handleRemoteOffer("HOST", sdp, signalingCallback)
                                            }
                                        }
                                    }
                                    "ICE" -> {
                                        if (!isMediaLobby) {
                                            val rawSdp = json.optString("sdp")
                                            if (rawSdp.isNotEmpty() && extractRtpLoopbackPort(rawSdp) != null) {
                                                val proxy = ensureUdpProxy()
                                                val rewrittenSdp = rewriteRemoteIceCandidate(rawSdp, proxy.localListenPort)
                                                webRtcClient.handleRemoteIceCandidate(
                                                    "HOST",
                                                    json.optString("sdpMid"),
                                                    json.optInt("sdpMLineIndex", 0),
                                                    rewrittenSdp
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w("CallService", "Error processing peer signaling message: ${e.message}")
                    }
                }
            }

            callScope.launch {
                client.incomingAudio.collect { audioData ->
                    if (isGroupVoice) {
                        playTaggedGroupAudio(audioData)
                    } else if (!isMediaLobby) {
                        udpProxy?.sendUdpData(audioData)
                    }
                }
            }

            client.connect(myPeerId, deviceName, pin = pin, sessionId = resolvedSessionId)
        }
    }

    fun endCall(sendLeave: Boolean = true) {
        synchronized(endCallLock) {
            if (isEndingCall) return
            isEndingCall = true
            try {
                Log.d("CallService", "Ending call and resetting service cleanly (non-blocking)")
                val endedCallGen = callLifecycleGen.incrementAndGet()
                sessionEpoch.incrementAndGet()
                minAcceptedStartEpoch = nextStartEpoch.get()
                val nanToken = nanImpl.currentLifecycleToken()
                val hotspotToken = hotspotImpl.currentLifecycleToken()

                statsPollerJob?.cancel()
                statsPollerJob = null

                val wasHost = isHostSignaling
                val clientToClose = signalingClient
                val serverToStop = signalingServer
                signalingClient = null
                signalingServer = null
                isHostSignaling = false
                _isHostSignalingFlow.value = false

                val prevInitJob = activeInitJob
                activeInitJob = null

                // Cancel per-call coroutines and create a fresh scope + initDeferred for the next call
                try { callScope.cancel() } catch (_: Exception) {}
                callScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                initDeferred = CompletableDeferred()
                isCallInitialized = false
                isInitializingCall = false

                _isSpeaking.value = false
                _speakingPeers.value = emptySet()
                peerLastActiveMs.clear()
                speakerTagToPeerId.clear()
                activeHostSignalingCallback = null
                lastProbeSummary = null
                adaptiveRedController.reset()
                _rawParticipants.value = emptyList()
                _participants.value = emptyList()
                synchronized(_peerQualities) {
                    _peerQualities.value = emptyMap()
                }
                _connectionStats.value = emptyMap()
                _hasJoined.value = false
                _isMuted.value = false
                _isConnecting.value = true
                _isReconnecting.value = false
                isMediaLobby = false
                isBidirectional = false
                isGroupVoice = false
                myIcePort = null

                while (outgoingAudioChannel.tryReceive().isSuccess) { /* clear */ }
                while (outgoingRtcWsChannel.tryReceive().isSuccess) { /* clear */ }
                callStartTime = 0L
                peerPings.clear()
                smoothedPings.clear()
                smoothedLosses.clear()
                hostPeerIps.clear()
                peerMediaLosses.clear()
                successiveExcellentReadings = 0
                myPeerId = UUID.randomUUID().toString()

                val rtcToDispose = if (::webRtcClient.isInitialized && !webRtcNeedsReset) {
                    webRtcNeedsReset = true
                    webRtcClient
                } else {
                    null
                }

                val proxyToStop = udpProxy
                udpProxy = null

                val directUdpToStop = directUdpStreamer
                directUdpStreamer = null

                val rtcRelayToStop = webRtcUdpRelay
                webRtcUdpRelay = null

                val mediaToStop = mediaStreamer
                mediaStreamer = null

                nanImpl.onPeerNetworkAvailable = null
                nanImpl.onHostPeerNetworkAvailable = null
                nanImpl.onHostPeerLost = null
                hotspotImpl.onPeerNetworkAvailable = null
                hotspotImpl.onHostPeerNetworkAvailable = null
                hotspotImpl.onHostPeerLost = null

                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(1)
                } catch (_: Exception) {}

                val prevTeardown = activeTeardownJob
                activeTeardownJob = teardownScope.launch {
                    prevTeardown?.let { withTimeoutOrNull(2500L) { it.join() } }
                    teardownMutex.withLock {
                        prevInitJob?.let { withTimeoutOrNull(1500L) { it.join() } }
                        try {
                            if (::audioManagerCompat.isInitialized) {
                                try { audioManagerCompat.stopCallMode() } catch (_: Exception) {}
                            }
                            try { hardwarePttManager?.stop() } catch (_: Exception) {}
                            releaseCallLocks()

                            if (!wasHost && clientToClose != null) {
                                if (sendLeave) {
                                    try {
                                        clientToClose.sendMessageSuspend(JSONObject().apply { put("type", "LEAVE") })
                                    } catch (_: Exception) {}
                                }
                                try {
                                    clientToClose.disconnectSuspend()
                                } catch (_: Exception) {}
                            }
                            try {
                                serverToStop?.stopServerAndAwait()
                            } catch (_: Exception) {}

                            try { mediaToStop?.stopAndAwait(1000L) } catch (_: Exception) {}
                            try { proxyToStop?.stopAndAwait(1000L) } catch (_: Exception) {}
                            try { directUdpToStop?.stopAndAwait(1000L) } catch (_: Exception) {}
                            try { rtcRelayToStop?.stopAndAwait(1000L) } catch (_: Exception) {}
                            try { rtcToDispose?.dispose() } catch (_: Exception) {}
                        } finally {
                            nanImpl.stopIfTokenMatches(nanToken)
                            hotspotImpl.stopIfTokenMatches(hotspotToken)
                            if (callLifecycleGen.get() == endedCallGen) {
                                stopSelf()
                            }
                        }
                    }
                }
            } finally {
                isEndingCall = false
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d("CallService", "Service Destroyed")
        if (isCallInitialized || isInitializingCall || signalingServer != null || signalingClient != null) {
            endCall(sendLeave = false)
            try { nanImpl.stop() } catch (_: Exception) {}
            try { hotspotImpl.stop() } catch (_: Exception) {}
        }
        val prefs = getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        try { prefs.unregisterOnSharedPreferenceChangeListener(this) } catch (_: Exception) {}
        try { hardwarePttManager?.release() } catch (_: Exception) {}
        hardwarePttManager = null
        try { serviceScope.cancel() } catch (_: Exception) {}
        val pendingTeardown = activeTeardownJob
        teardownScope.launch {
            withTimeoutOrNull(3000L) { pendingTeardown?.join() }
            try { teardownScope.cancel() } catch (_: Exception) {}
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "ProxiTap Active Call",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Keeps the audio stream active while connected to a ProxiTap lobby"
            setSound(null, null)
            enableVibration(false)
        }
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        val appIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pendingAppIntent = PendingIntent.getActivity(
            this, 0, appIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val endCallIntent = Intent(this, CallService::class.java).apply { action = ACTION_END_CALL }
        val pendingEndCallIntent = PendingIntent.getService(
            this, 1, endCallIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val person = Person.Builder()
            .setName("ProxiTap Lobby")
            .setImportant(true)
            .build()

        val callStyle = NotificationCompat.CallStyle.forOngoingCall(person, pendingEndCallIntent)

        val statusText = when {
            isGroupVoice -> "Group Voice stream is running"
            isMediaLobby && isBidirectional -> "Bidirectional Media stream is running"
            isMediaLobby -> "Media Sharing stream is running"
            else -> "1-on-1 Voice call is running"
        }

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("ProxiTap Call Active")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setStyle(callStyle)
            .setWhen(callStartTime)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingAppIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)

        if (!isMediaLobby || isGroupVoice) {
            val muteIntent = Intent(this, CallService::class.java).apply { action = ACTION_SET_MUTE }
            val pendingMuteIntent = PendingIntent.getService(
                this, 2, muteIntent, PendingIntent.FLAG_IMMUTABLE
            )
            val muteActionTitle = if (isMuted.value) "Unmute" else "Mute"
            val muteIcon = if (isMuted.value) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off
            builder.addAction(
                NotificationCompat.Action.Builder(muteIcon, muteActionTitle, pendingMuteIntent).build()
            )
        }

        return builder.build()
    }
}
