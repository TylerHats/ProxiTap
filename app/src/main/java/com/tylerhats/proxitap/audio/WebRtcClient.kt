package com.tylerhats.proxitap.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.util.Log
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.Collections
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WebRtcClient(
    private val context: Context,
    private val onAudioError: (String) -> Unit = {}
) {

    interface SignalingCallback {
        fun onOfferCreated(peerId: String, sdp: String)
        fun onAnswerCreated(peerId: String, sdp: String)
        fun onIceCandidate(peerId: String, sdpMid: String, sdpMLineIndex: Int, sdp: String)
        fun onIceConnectionStateChanged(peerId: String, state: PeerConnection.IceConnectionState) {}
    }

    private val lifecycleLock = Any()
    private val isDisposed = AtomicBoolean(false)

    @Volatile
    private var peerConnectionFactory: PeerConnectionFactory? = null
    @Volatile
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    @Volatile
    private var preferredInputDevice: AudioDeviceInfo? = null
    @Volatile
    private var localAudioSource: AudioSource? = null
    @Volatile
    private var localAudioTrack: AudioTrack? = null

    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val remoteDescriptionSet = ConcurrentHashMap.newKeySet<String>()
    private val pendingIceCandidates = ConcurrentHashMap<String, MutableList<IceCandidate>>()
    private val lastPacketsLost = ConcurrentHashMap<String, Long>()
    private val lastPacketsReceived = ConcurrentHashMap<String, Long>()

    @Volatile
    var isNoiseSuppressionEnabled: Boolean = true
    @Volatile
    var isAcousticEchoCancellationEnabled: Boolean = true
    @Volatile
    var opusDtxEnabled: Boolean = true
    @Volatile
    var opusBitrateBps: Int = 128000
    @Volatile
    var opusPtimeMs: Int = 20

    @Volatile
    private var audioLevelTimer: Timer? = null

    fun hasWebRtcInitialized(): Boolean = !isDisposed.get() && peerConnectionFactory != null

    fun setPreferredInputDevice(device: AudioDeviceInfo?) {
        synchronized(lifecycleLock) {
            preferredInputDevice = device
            if (isDisposed.get()) return
            try {
                audioDeviceModule?.setPreferredInputDevice(device)
            } catch (e: Exception) {
                Log.e("WebRtcClient", "Error setting preferred input device", e)
            }
        }
    }

    fun initWebRtcAndTracks() {
        synchronized(lifecycleLock) {
            isDisposed.set(false)
            initWebRtc()
            createLocalAudioTrack()
        }
    }

    private fun initWebRtc() {
        Log.d("WebRtcClient", "Initializing Audio-Only WebRTC")
        synchronized(WebRtcClient::class.java) {
            if (!isGlobalInitDone) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .createInitializationOptions()
                )
                isGlobalInitDone = true
            }
        }

        val voiceAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val hwAec = isAcousticEchoCancellationEnabled && JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
        val hwNs = isNoiseSuppressionEnabled && JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()

        val adm = JavaAudioDeviceModule.builder(context)
            .setAudioAttributes(voiceAttrs)
            .setUseHardwareAcousticEchoCanceler(hwAec)
            .setUseHardwareNoiseSuppressor(hwNs)
            .setUseLowLatency(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
                    Log.e("WebRtcClient", "AudioRecord init error: $errorMessage")
                    onAudioError("Microphone init issue, retrying audio route...")
                }

                override fun onWebRtcAudioRecordStartError(
                    errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                    errorMessage: String?
                ) {
                    Log.e("WebRtcClient", "AudioRecord start error ($errorCode): $errorMessage")
                    onAudioError("Microphone start issue, checking audio device...")
                }

                override fun onWebRtcAudioRecordError(errorMessage: String?) {
                    Log.e("WebRtcClient", "AudioRecord error: $errorMessage")
                }
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
                    Log.e("WebRtcClient", "AudioTrack init error: $errorMessage")
                    onAudioError("Audio output init issue, checking audio device...")
                }

                override fun onWebRtcAudioTrackStartError(
                    errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
                    errorMessage: String?
                ) {
                    Log.e("WebRtcClient", "AudioTrack start error ($errorCode): $errorMessage")
                }

                override fun onWebRtcAudioTrackError(errorMessage: String?) {
                    Log.e("WebRtcClient", "AudioTrack error: $errorMessage")
                }
            })
            .createAudioDeviceModule()

        adm.setSpeakerMute(false)
        adm.setMicrophoneMute(false)
        audioDeviceModule = adm
        preferredInputDevice?.let {
            try { adm.setPreferredInputDevice(it) } catch (_: Exception) {}
        }

        // Audio-only PeerConnectionFactory: omit video factories / EglBase for faster startup and lower RAM
        peerConnectionFactory = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
    }

    private fun createLocalAudioTrack() {
        val factory = peerConnectionFactory ?: return

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", isAcousticEchoCancellationEnabled.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", isNoiseSuppressionEnabled.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }

        localAudioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("LOCAL_AUDIO_TRACK", localAudioSource)
        localAudioTrack?.setEnabled(true)
        Log.d("WebRtcClient", "Local Audio Track created.")
    }

    fun setMute(muted: Boolean) {
        synchronized(lifecycleLock) {
            if (isDisposed.get()) return
            try {
                localAudioTrack?.setEnabled(!muted)
            } catch (_: Exception) {}
        }
    }

    fun hasPeerConnection(peerId: String): Boolean = !isDisposed.get() && peerConnections.containsKey(peerId)

    fun getIceConnectionState(peerId: String): PeerConnection.IceConnectionState? =
        if (isDisposed.get()) null else try {
            peerConnections[peerId]?.iceConnectionState()
        } catch (_: Exception) {
            null
        }

    fun createPeerConnection(peerId: String, isHost: Boolean, signalingCallback: SignalingCallback) {
        synchronized(lifecycleLock) {
            if (isDisposed.get()) return
            Log.d("WebRtcClient", "Creating PeerConnection for $peerId (isHost=$isHost)")
            val factory = peerConnectionFactory ?: return

            removePeerConnectionLocked(peerId)
            remoteDescriptionSet.remove(peerId)
            pendingIceCandidates[peerId] = Collections.synchronizedList(mutableListOf())

            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val pcObserver = object : PeerConnection.Observer {
                override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    if (isDisposed.get()) return
                    Log.d("WebRtcClient", "ICE Connection State for $peerId: $state")
                    if (state != null) {
                        signalingCallback.onIceConnectionStateChanged(peerId, state)
                    }
                }
                override fun onIceConnectionReceivingChange(p0: Boolean) {}
                override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (isDisposed.get()) return
                    if (candidate != null) {
                        signalingCallback.onIceCandidate(peerId, candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp)
                    }
                }
                override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
                override fun onAddStream(p0: MediaStream?) {}
                override fun onRemoveStream(p0: MediaStream?) {}
                override fun onDataChannel(p0: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                    if (isDisposed.get()) return
                    Log.d("WebRtcClient", "Received remote track from $peerId (id=${receiver?.id()})")
                    try {
                        receiver?.track()?.setEnabled(true)
                    } catch (e: Exception) {
                        Log.w("WebRtcClient", "Failed to enable remote track: ${e.message}")
                    }
                }
            }

            val pc = factory.createPeerConnection(rtcConfig, pcObserver)
            if (pc != null) {
                peerConnections[peerId] = pc
                if (isHost) {
                    localAudioTrack?.let {
                        pc.addTransceiver(
                            it,
                            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                        )
                    }
                }
            }
        }
    }

    private fun flushPendingIceCandidates(peerId: String) {
        if (isDisposed.get()) return
        val pc = peerConnections[peerId] ?: return
        val sigState = try { pc.signalingState() } catch (_: Exception) { null }
        if (sigState == null || sigState == PeerConnection.SignalingState.CLOSED) return
        val list = pendingIceCandidates[peerId] ?: return
        synchronized(list) {
            if (list.isNotEmpty()) {
                Log.d("WebRtcClient", "Flushing ${list.size} queued ICE candidates for $peerId")
                for (c in list) {
                    if (isDisposed.get() || peerConnections[peerId] !== pc) break
                    try {
                        pc.addIceCandidate(c)
                    } catch (e: Exception) {
                        Log.e("WebRtcClient", "Error adding queued ICE candidate", e)
                    }
                }
                list.clear()
            }
        }
    }

    fun triggerIceRestart(peerId: String, signalingCallback: SignalingCallback) {
        if (isDisposed.get()) return
        val pc = peerConnections[peerId] ?: return
        val sigState = try { pc.signalingState() } catch (_: Exception) { null }
        if (sigState == null || sigState == PeerConnection.SignalingState.CLOSED) return
        Log.d("WebRtcClient", "Triggering ICE Restart for $peerId")
        remoteDescriptionSet.remove(peerId)
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        try {
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null || isDisposed.get() || peerConnections[peerId] !== pc) return
                    val state = try { pc.signalingState() } catch (_: Exception) { null }
                    if (state == null || state == PeerConnection.SignalingState.CLOSED) return
                    val munged = SessionDescription(
                        sdp.type,
                        mungeSdpForOpus(sdp.description, opusDtxEnabled, opusBitrateBps, opusPtimeMs)
                    )
                    try {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetSuccess() {
                                if (!isDisposed.get() && peerConnections[peerId] === pc) {
                                    signalingCallback.onOfferCreated(peerId, munged.description)
                                }
                            }
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(p0: String?) {
                                Log.e("WebRtcClient", "SetLocalDescription failed on ICE restart: $p0")
                            }
                        }, munged)
                    } catch (e: Exception) {
                        Log.w("WebRtcClient", "SetLocalDescription threw on ICE restart: ${e.message}")
                    }
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(p0: String?) { Log.e("WebRtcClient", "ICE Restart Offer failed: $p0") }
                override fun onSetFailure(p0: String?) {}
            }, constraints)
        } catch (e: Exception) {
            Log.w("WebRtcClient", "triggerIceRestart failed: ${e.message}")
        }
    }

    fun createOffer(peerId: String, signalingCallback: SignalingCallback) {
        if (isDisposed.get()) return
        val pc = peerConnections[peerId] ?: return
        val sigState = try { pc.signalingState() } catch (_: Exception) { null }
        if (sigState == null || sigState == PeerConnection.SignalingState.CLOSED) return
        Log.d("WebRtcClient", "Creating offer for $peerId")
        remoteDescriptionSet.remove(peerId)
        try {
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null || isDisposed.get() || peerConnections[peerId] !== pc) return
                    val state = try { pc.signalingState() } catch (_: Exception) { null }
                    if (state == null || state == PeerConnection.SignalingState.CLOSED) return
                    val munged = SessionDescription(
                        sdp.type,
                        mungeSdpForOpus(sdp.description, opusDtxEnabled, opusBitrateBps, opusPtimeMs)
                    )
                    try {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetSuccess() {
                                if (!isDisposed.get() && peerConnections[peerId] === pc) {
                                    signalingCallback.onOfferCreated(peerId, munged.description)
                                }
                            }
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(p0: String?) {
                                Log.e("WebRtcClient", "SetLocalDescription failed on offer: $p0")
                            }
                        }, munged)
                    } catch (e: Exception) {
                        Log.w("WebRtcClient", "SetLocalDescription threw on offer: ${e.message}")
                    }
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(p0: String?) { Log.e("WebRtcClient", "Offer creation failed: $p0") }
                override fun onSetFailure(p0: String?) {}
            }, MediaConstraints())
        } catch (e: Exception) {
            Log.w("WebRtcClient", "createOffer failed: ${e.message}")
        }
    }

    fun handleRemoteOffer(peerId: String, sdp: String, signalingCallback: SignalingCallback) {
        if (isDisposed.get()) return
        val pc = peerConnections[peerId] ?: return
        val sigState = try { pc.signalingState() } catch (_: Exception) { null }
        if (sigState != PeerConnection.SignalingState.STABLE &&
            sigState != PeerConnection.SignalingState.HAVE_REMOTE_OFFER
        ) {
            Log.w("WebRtcClient", "Ignoring remote offer for $peerId in signalingState=$sigState")
            return
        }
        Log.d("WebRtcClient", "Handling remote offer from $peerId")
        remoteDescriptionSet.remove(peerId)
        val sessionDesc = SessionDescription(SessionDescription.Type.OFFER, sdp)
        try {
            pc.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() {
                    if (isDisposed.get() || peerConnections[peerId] !== pc) return
                    val stateAfterSet = try { pc.signalingState() } catch (_: Exception) { null }
                    if (stateAfterSet != PeerConnection.SignalingState.HAVE_REMOTE_OFFER) {
                        Log.w("WebRtcClient", "Skipping createAnswer for $peerId in signalingState=$stateAfterSet")
                        return
                    }
                    remoteDescriptionSet.add(peerId)
                    flushPendingIceCandidates(peerId)

                    val track = localAudioTrack
                    try {
                        for (transceiver in pc.transceivers) {
                            if (transceiver.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) {
                                transceiver.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                                if (track != null) {
                                    transceiver.sender.setTrack(track, false)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w("WebRtcClient", "Transceiver config failed for $peerId: ${e.message}")
                    }

                    try {
                        pc.createAnswer(object : SdpObserver {
                            override fun onCreateSuccess(answerSdp: SessionDescription?) {
                                if (answerSdp == null || isDisposed.get() || peerConnections[peerId] !== pc) return
                                val stateBeforeLocal = try { pc.signalingState() } catch (_: Exception) { null }
                                if (stateBeforeLocal != PeerConnection.SignalingState.HAVE_REMOTE_OFFER) {
                                    Log.w("WebRtcClient", "Skipping setLocalDescription(ANSWER) for $peerId in state=$stateBeforeLocal")
                                    return
                                }
                                val munged = SessionDescription(
                                    answerSdp.type,
                                    mungeSdpForOpus(answerSdp.description, opusDtxEnabled, opusBitrateBps, opusPtimeMs)
                                )
                                try {
                                    pc.setLocalDescription(object : SdpObserver {
                                        override fun onCreateSuccess(p0: SessionDescription?) {}
                                        override fun onSetSuccess() {
                                            if (!isDisposed.get() && peerConnections[peerId] === pc) {
                                                signalingCallback.onAnswerCreated(peerId, munged.description)
                                            }
                                        }
                                        override fun onCreateFailure(p0: String?) {}
                                        override fun onSetFailure(p0: String?) {
                                            Log.e("WebRtcClient", "SetLocalDescription failed on answer: $p0")
                                        }
                                    }, munged)
                                } catch (e: Exception) {
                                    Log.w("WebRtcClient", "SetLocalDescription threw on answer: ${e.message}")
                                }
                            }
                            override fun onSetSuccess() {}
                            override fun onCreateFailure(p0: String?) { Log.e("WebRtcClient", "Create Answer failed: $p0") }
                            override fun onSetFailure(p0: String?) {}
                        }, MediaConstraints())
                    } catch (e: Exception) {
                        Log.w("WebRtcClient", "createAnswer failed for $peerId: ${e.message}")
                    }
                }
                override fun onCreateFailure(p0: String?) {}
                override fun onSetFailure(p0: String?) { Log.e("WebRtcClient", "Set Remote Offer failed: $p0") }
            }, sessionDesc)
        } catch (e: Exception) {
            Log.w("WebRtcClient", "setRemoteDescription(OFFER) failed for $peerId: ${e.message}")
        }
    }

    fun handleRemoteAnswer(peerId: String, sdp: String) {
        if (isDisposed.get()) return
        val pc = peerConnections[peerId] ?: return
        val sigState = try { pc.signalingState() } catch (_: Exception) { null }
        if (sigState != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
            Log.w("WebRtcClient", "Ignoring remote answer for $peerId in signalingState=$sigState")
            return
        }
        Log.d("WebRtcClient", "Handling remote answer from $peerId")
        val sessionDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        try {
            pc.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() {
                    if (isDisposed.get() || peerConnections[peerId] !== pc) return
                    remoteDescriptionSet.add(peerId)
                    flushPendingIceCandidates(peerId)
                }
                override fun onCreateFailure(p0: String?) {}
                override fun onSetFailure(p0: String?) {
                    Log.e("WebRtcClient", "Set Remote Answer failed: $p0")
                }
            }, sessionDesc)
        } catch (e: Exception) {
            Log.w("WebRtcClient", "setRemoteDescription(ANSWER) failed for $peerId: ${e.message}")
        }
    }

    fun handleRemoteIceCandidate(peerId: String, sdpMid: String, sdpMLineIndex: Int, sdp: String) {
        if (isDisposed.get()) return
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, sdp)
        if (!remoteDescriptionSet.contains(peerId)) {
            Log.d("WebRtcClient", "Queueing ICE candidate for $peerId until remote description is set")
            val list = pendingIceCandidates.getOrPut(peerId) {
                Collections.synchronizedList(mutableListOf())
            }
            list.add(candidate)
            return
        }
        val pc = peerConnections[peerId] ?: return
        val sigState = try { pc.signalingState() } catch (_: Exception) { null }
        if (sigState == null || sigState == PeerConnection.SignalingState.CLOSED) return
        try {
            pc.addIceCandidate(candidate)
        } catch (e: Exception) {
            Log.w("WebRtcClient", "addIceCandidate failed for $peerId: ${e.message}")
        }
    }

    fun startAudioLevelMonitoring(onSpeakingChanged: (Boolean) -> Unit) {
        synchronized(lifecycleLock) {
            audioLevelTimer?.cancel()
            if (isDisposed.get()) return
            val timer = Timer("ProxiTap-AudioLevel", true)
            audioLevelTimer = timer
            timer.schedule(object : TimerTask() {
                override fun run() {
                    if (isDisposed.get()) {
                        onSpeakingChanged(false)
                        return
                    }
                    val pcs = peerConnections.values.toList()
                    if (pcs.isEmpty()) {
                        onSpeakingChanged(false)
                        return
                    }
                    val anySpeaking = AtomicBoolean(false)
                    val remaining = AtomicInteger(pcs.size)
                    pcs.forEach { pc ->
                        try {
                            if (isDisposed.get() || pc.signalingState() == PeerConnection.SignalingState.CLOSED) {
                                if (remaining.decrementAndGet() == 0) {
                                    onSpeakingChanged(anySpeaking.get())
                                }
                                return@forEach
                            }
                            pc.getStats { report ->
                                for (stat in report.statsMap.values) {
                                    if (stat.type == "inbound-rtp" && stat.members["kind"] == "audio") {
                                        val audioLevel = (stat.members["audioLevel"] as? Number)?.toDouble()
                                        if (audioLevel != null && audioLevel > 0.05) {
                                            anySpeaking.set(true)
                                        }
                                    }
                                }
                                if (remaining.decrementAndGet() == 0) {
                                    onSpeakingChanged(anySpeaking.get())
                                }
                            }
                        } catch (_: Exception) {
                            if (remaining.decrementAndGet() == 0) {
                                onSpeakingChanged(anySpeaking.get())
                            }
                        }
                    }
                }
            }, 0, 500)
        }
    }

    fun dispose() {
        synchronized(lifecycleLock) {
            val alreadyDisposed = isDisposed.getAndSet(true)
            if (alreadyDisposed &&
                peerConnectionFactory == null &&
                peerConnections.isEmpty() &&
                audioDeviceModule == null &&
                localAudioTrack == null &&
                localAudioSource == null
            ) {
                return
            }
            Log.d("WebRtcClient", "Disposing WebRTC Client")
            audioLevelTimer?.cancel()
            audioLevelTimer = null
            for (pc in peerConnections.values) {
                try {
                    pc.close()
                    pc.dispose()
                } catch (e: Exception) {
                    Log.e("WebRtcClient", "Failed to dispose PC", e)
                }
            }
            peerConnections.clear()
            remoteDescriptionSet.clear()
            pendingIceCandidates.clear()
            lastPacketsLost.clear()
            lastPacketsReceived.clear()

            try { localAudioTrack?.setEnabled(false) } catch (_: Exception) {}
            try { localAudioTrack?.dispose() } catch (e: Exception) { Log.e("WebRtcClient", "Failed to dispose localAudioTrack", e) }
            localAudioTrack = null

            try { localAudioSource?.dispose() } catch (e: Exception) { Log.e("WebRtcClient", "Failed to dispose localAudioSource", e) }
            localAudioSource = null

            try { peerConnectionFactory?.dispose() } catch (e: Exception) { Log.e("WebRtcClient", "Failed to dispose factory", e) }
            peerConnectionFactory = null

            try { audioDeviceModule?.release() } catch (e: Exception) { Log.e("WebRtcClient", "Failed to release audioDeviceModule", e) }
            audioDeviceModule = null
        }
    }

    fun removePeerConnection(peerId: String) {
        synchronized(lifecycleLock) {
            removePeerConnectionLocked(peerId)
        }
    }

    private fun removePeerConnectionLocked(peerId: String) {
        remoteDescriptionSet.remove(peerId)
        pendingIceCandidates.remove(peerId)
        lastPacketsLost.remove(peerId)
        lastPacketsReceived.remove(peerId)
        val pc = peerConnections.remove(peerId)
        try {
            pc?.close()
            pc?.dispose()
        } catch (e: Exception) {
            Log.e("WebRtcClient", "Error removing PeerConnection for $peerId", e)
        }
        if (pc != null) {
            Log.d("WebRtcClient", "Peer connection removed for $peerId")
        }
    }

    fun renegotiateAllPeers(signalingCallback: SignalingCallback) {
        if (isDisposed.get()) return
        peerConnections.keys.forEach { peerId ->
            createOffer(peerId, signalingCallback)
        }
    }

    fun applyAudioSettingsToActiveConnections() {
        synchronized(lifecycleLock) {
            if (isDisposed.get()) return
            val clampedBitrate = opusBitrateBps.coerceAtLeast(8000)
            Log.d("WebRtcClient", "Applying settings: Bitrate=$clampedBitrate DTX=$opusDtxEnabled")
            for (pc in peerConnections.values) {
                try {
                    if (pc.signalingState() == PeerConnection.SignalingState.CLOSED) continue
                    for (sender in pc.senders) {
                        if (sender.track()?.kind() == "audio") {
                            val parameters = sender.parameters
                            if (parameters != null) {
                                for (encoding in parameters.encodings) {
                                    encoding.maxBitrateBps = clampedBitrate
                                }
                                sender.parameters = parameters
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w("WebRtcClient", "Failed applying settings to sender: ${e.message}")
                }
            }
        }
    }

    fun updateAudioConstraints(nsEnabled: Boolean, aecEnabled: Boolean) {
        synchronized(lifecycleLock) {
            if (isDisposed.get()) return
            val factory = peerConnectionFactory ?: return
            Log.d("WebRtcClient", "Updating local audio constraints NS=$nsEnabled, AEC=$aecEnabled")

            val oldTrack = localAudioTrack
            val oldSource = localAudioSource

            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", aecEnabled.toString()))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", nsEnabled.toString()))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            }

            val newSource = factory.createAudioSource(audioConstraints)
            val newTrack = factory.createAudioTrack("LOCAL_AUDIO_TRACK", newSource)
            val wasEnabled = oldTrack?.enabled() ?: true
            newTrack.setEnabled(wasEnabled)

            localAudioSource = newSource
            localAudioTrack = newTrack

            for (pc in peerConnections.values) {
                try {
                    if (pc.signalingState() == PeerConnection.SignalingState.CLOSED) continue
                    for (sender in pc.senders) {
                        if (sender.track()?.kind() == "audio") {
                            sender.setTrack(newTrack, false)
                        }
                    }
                } catch (e: Exception) {
                    Log.w("WebRtcClient", "Error updating sender track: ${e.message}")
                }
            }

            try {
                oldTrack?.setEnabled(false)
                oldTrack?.dispose()
            } catch (e: Exception) {
                Log.e("WebRtcClient", "Error disposing old audio track", e)
            }
            try {
                oldSource?.dispose()
            } catch (e: Exception) {
                Log.e("WebRtcClient", "Error disposing old audio source", e)
            }
        }
    }

    fun getPeerConnectionQuality(
        peerId: String,
        callback: (rttMs: Double?, packetLossRate: Float?, hasTraffic: Boolean) -> Unit
    ) {
        if (isDisposed.get()) {
            callback(null, null, false)
            return
        }
        val pc = peerConnections[peerId]
        if (pc == null) {
            callback(null, null, false)
            return
        }
        val sigState = try { pc.signalingState() } catch (_: Exception) { null }
        if (sigState == null || sigState == PeerConnection.SignalingState.CLOSED) {
            callback(null, null, false)
            return
        }
        try {
            pc.getStats { report ->
                if (isDisposed.get()) {
                    callback(null, null, false)
                    return@getStats
                }
                var nominatedRtt: Double? = null
                var succeededRtt: Double? = null
                var packetsReceived: Long? = null
                var packetsLost: Long? = null

                for (stat in report.statsMap.values) {
                    if (stat.type == "candidate-pair") {
                        val state = stat.members["state"] as? String
                        val nominated = stat.members["nominated"] as? Boolean ?: false
                        val currentRtt = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                        if (currentRtt != null && state == "succeeded") {
                            val ms = currentRtt * 1000.0
                            if (nominated) {
                                nominatedRtt = ms
                            } else if (succeededRtt == null) {
                                succeededRtt = ms
                            }
                        }
                    }
                    if (stat.type == "inbound-rtp" && stat.members["kind"] == "audio") {
                        val lost = (stat.members["packetsLost"] as? Number)?.toLong()
                        val received = (stat.members["packetsReceived"] as? Number)?.toLong()
                        if (lost != null) packetsLost = lost
                        if (received != null) packetsReceived = received
                    }
                }

                val rtt = nominatedRtt ?: succeededRtt
                var hasTraffic = false
                val lossRate = if (packetsLost != null && packetsReceived != null) {
                    val lastLost = lastPacketsLost[peerId] ?: 0L
                    val lastReceived = lastPacketsReceived[peerId] ?: 0L

                    val deltaLost = (packetsLost - lastLost).coerceAtLeast(0L)
                    val deltaReceived = (packetsReceived - lastReceived).coerceAtLeast(0L)

                    lastPacketsLost[peerId] = packetsLost
                    lastPacketsReceived[peerId] = packetsReceived

                    val deltaTotal = deltaLost + deltaReceived
                    if (deltaTotal > 0) {
                        hasTraffic = true
                        (deltaLost.toFloat() / deltaTotal.toFloat()) * 100f
                    } else {
                        0f
                    }
                } else {
                    null
                }
                callback(rtt, lossRate, hasTraffic)
            }
        } catch (_: Exception) {
            callback(null, null, false)
        }
    }

    companion object {
        @Volatile
        private var isGlobalInitDone = false

        private val OPUS_RTPMAP_REGEX = Regex("^a=rtpmap:(\\d+)\\s+opus/48000(?:/\\d+)?$", RegexOption.IGNORE_CASE)

        /**
         * Safely injects/updates Opus fmtp parameters (`minptime=10`, `useinbandfec=1`, `usedtx`,
         * `maxaveragebitrate`, `stereo=0`, `maxplaybackrate=48000`) for the dynamically detected
         * Opus payload type while preserving clean `\r\n` SDP line endings.
         * When [opusPtimeMs] == 10, sets `a=ptime:10` for ultra-low-latency 1:1 calls.
         */
        internal fun mungeSdpForOpus(
            sdp: String,
            opusDtxEnabled: Boolean,
            opusBitrateBps: Int,
            opusPtimeMs: Int = 20
        ): String {
            if (sdp.isEmpty()) return sdp
            val hadTrailingNewline = sdp.endsWith("\n")
            val rawLines = sdp.split("\r\n", "\n")
            val lines = if (hadTrailingNewline && rawLines.lastOrNull()?.isEmpty() == true) {
                rawLines.dropLast(1).toMutableList()
            } else {
                rawLines.toMutableList()
            }

            var opusPt: String? = null
            var rtpmapIndex = -1
            for (i in lines.indices) {
                val match = OPUS_RTPMAP_REGEX.matchEntire(lines[i].trim())
                if (match != null) {
                    opusPt = match.groupValues[1]
                    rtpmapIndex = i
                    break
                }
            }
            if (opusPt == null) {
                return if (hadTrailingNewline) lines.joinToString("\r\n") + "\r\n" else lines.joinToString("\r\n")
            }

            val dtxVal = if (opusDtxEnabled) "1" else "0"
            val clampedBitrate = opusBitrateBps.coerceAtLeast(8000).toString()
            val fmtpPrefix = "a=fmtp:$opusPt "

            val desiredParams = linkedMapOf(
                "minptime" to "10",
                "useinbandfec" to "1",
                "usedtx" to dtxVal,
                "maxaveragebitrate" to clampedBitrate,
                "stereo" to "0",
                "maxplaybackrate" to "48000"
            )

            var foundFmtp = false
            for (i in lines.indices) {
                val trimmed = lines[i].trim()
                if (trimmed.startsWith(fmtpPrefix)) {
                    foundFmtp = true
                    val existingPart = trimmed.substring(fmtpPrefix.length).trim()
                    val merged = linkedMapOf<String, String>()
                    if (existingPart.isNotEmpty()) {
                        for (token in existingPart.split(";")) {
                            val t = token.trim()
                            if (t.isEmpty()) continue
                            val eq = t.indexOf('=')
                            if (eq > 0) {
                                merged[t.substring(0, eq).trim()] = t.substring(eq + 1).trim()
                            } else {
                                merged[t] = ""
                            }
                        }
                    }
                    merged.putAll(desiredParams)
                    val rebuilt = merged.entries.joinToString(";") { (k, v) ->
                        if (v.isEmpty()) k else "$k=$v"
                    }
                    lines[i] = "$fmtpPrefix$rebuilt"
                }
            }

            if (!foundFmtp && rtpmapIndex >= 0) {
                val rebuilt = desiredParams.entries.joinToString(";") { (k, v) -> "$k=$v" }
                lines.add(rtpmapIndex + 1, "$fmtpPrefix$rebuilt")
            }

            if (opusPtimeMs == 10) {
                val ptimeIdx = lines.indexOfFirst { it.trim().startsWith("a=ptime:") }
                if (ptimeIdx >= 0) {
                    lines[ptimeIdx] = "a=ptime:10"
                } else {
                    val mAudioIdx = lines.indexOfFirst { it.trim().startsWith("m=audio ") }
                    if (mAudioIdx >= 0) {
                        lines.add(mAudioIdx + 1, "a=ptime:10")
                    }
                }
            } else {
                val ptimeIdx = lines.indexOfFirst { it.trim().startsWith("a=ptime:") }
                if (ptimeIdx >= 0) {
                    lines[ptimeIdx] = "a=ptime:20"
                }
            }

            return if (hadTrailingNewline) {
                lines.joinToString("\r\n") + "\r\n"
            } else {
                lines.joinToString("\r\n")
            }
        }
    }
}
