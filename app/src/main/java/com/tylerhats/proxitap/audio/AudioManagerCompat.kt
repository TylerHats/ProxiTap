package com.tylerhats.proxitap.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioRoute(val label: String) {
    EARPIECE("Earpiece"),
    SPEAKER("Speaker"),
    HEADSET("Earbuds")
}

class AudioManagerCompat(
    private val context: Context,
    private val onDevicesSelected: (route: AudioRoute, inputDevice: AudioDeviceInfo?, outputDevice: AudioDeviceInfo?) -> Unit = { _, _, _ -> },
    private val onStatusToast: (String) -> Unit = {}
) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val knownLock = Any()
    private val focusLock = Any()
    private val verifyLock = Any()

    @Volatile
    private var isBluetoothScoStarted = false
    @Volatile
    private var isStarted = false
    @Volatile
    private var isVoiceMode = true
    @Volatile
    private var useBluetoothMic = true
    @Volatile
    private var isDeviceCallbackRegistered = false
    @Volatile
    private var isCommListenerRegistered = false
    private var activeFocusRequest: AudioFocusRequest? = null
    private var pendingVerifyRunnable: Runnable? = null

    private val knownHeadsetDeviceIds = HashSet<Int>()

    private val _currentRoute = MutableStateFlow(AudioRoute.EARPIECE)
    val currentRoute: StateFlow<AudioRoute> = _currentRoute.asStateFlow()

    private val _isHeadsetAvailable = MutableStateFlow(false)
    val isHeadsetAvailable: StateFlow<Boolean> = _isHeadsetAvailable.asStateFlow()

    private val headsetTypes = setOf(
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_HDMI
    )

    private val commHeadsetPriority = listOf(
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_SPEAKER
    )

    private val inputHeadsetPriority = listOf(
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE
    )

    // Voice communication outputs must NEVER pick A2DP while SCO/communication mode is active
    private val voiceOutputHeadsetPriority = listOf(
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_SPEAKER
    )

    // Media outputs prioritize high-fidelity profiles (BLE/A2DP/USB/Wired)
    private val mediaOutputHeadsetPriority = listOf(
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    )

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (!isStarted || addedDevices == null) return

            // Ignore already-known devices fired immediately upon registerAudioDeviceCallback
            val newlyAdded = synchronized(knownLock) {
                addedDevices.filter { it.type in headsetTypes && knownHeadsetDeviceIds.add(it.id) }
            }
            if (newlyAdded.isEmpty()) return

            val hadHeadset = _isHeadsetAvailable.value
            val nowHasHeadset = detectHeadsetAvailable()
            _isHeadsetAvailable.value = nowHasHeadset

            if (nowHasHeadset) {
                Log.d("AudioManagerCompat", "New headset device(s) added: ${newlyAdded.map { it.type }}. Routing to HEADSET.")
                applyRoute(AudioRoute.HEADSET)
                if (!hadHeadset) {
                    onStatusToast("Switched audio to earbuds")
                }
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (!isStarted || removedDevices == null) return
            val removedHeadset = synchronized(knownLock) {
                var removed = false
                for (d in removedDevices) {
                    if (knownHeadsetDeviceIds.remove(d.id)) {
                        removed = true
                    }
                }
                removed
            }
            if (!removedHeadset) return

            val nowHasHeadset = detectHeadsetAvailable()
            _isHeadsetAvailable.value = nowHasHeadset

            if (!nowHasHeadset && _currentRoute.value == AudioRoute.HEADSET) {
                val fallback = if (isVoiceMode) AudioRoute.EARPIECE else AudioRoute.SPEAKER
                Log.d("AudioManagerCompat", "Headset/earbuds removed. Falling back to $fallback")
                applyRoute(fallback)
                onStatusToast("Earbuds disconnected, using ${fallback.label}")
            } else if (nowHasHeadset && _currentRoute.value == AudioRoute.HEADSET) {
                applyRoute(AudioRoute.HEADSET)
            }
        }
    }

    private val commDeviceListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (!isStarted) return@OnCommunicationDeviceChangedListener
        Log.d("AudioManagerCompat", "System communicationDevice changed to: ${device?.productName} (type=${device?.type})")
        val selection = synchronized(stateLock) {
            if (!isStarted || _currentRoute.value != AudioRoute.HEADSET || !isVoiceMode) {
                null
            } else {
                val inputDev = resolveHeadsetInputDevice()
                val outputDev = resolveHeadsetOutputDevice(device)
                Triple(AudioRoute.HEADSET, inputDev, outputDev)
            }
        }
        if (selection != null) {
            onDevicesSelected(selection.first, selection.second, selection.third)
        }
    }

    private fun snapshotHeadsetDeviceIds() {
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) {
            emptyArray()
        }
        synchronized(knownLock) {
            knownHeadsetDeviceIds.clear()
            devices.filter { it.type in headsetTypes }
                .forEach { knownHeadsetDeviceIds.add(it.id) }
        }
    }

    private fun requestFocusIfNeeded(voiceMode: Boolean, requestFocus: Boolean) {
        synchronized(focusLock) {
            abandonAudioFocusLocked()
            if (!requestFocus) return
            val attrs = AudioAttributes.Builder()
                .setUsage(if (voiceMode) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                .setContentType(if (voiceMode) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val gainType = if (voiceMode) {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            } else {
                AudioManager.AUDIOFOCUS_GAIN
            }
            val req = AudioFocusRequest.Builder(gainType)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener { /* ProxiTap manages call lifecycle explicitly */ }
                .build()
            activeFocusRequest = req
            try {
                audioManager.requestAudioFocus(req)
            } catch (e: Exception) {
                Log.w("AudioManagerCompat", "AudioFocus request failed: ${e.message}")
            }
        }
    }

    private fun abandonAudioFocus() {
        synchronized(focusLock) {
            abandonAudioFocusLocked()
        }
    }

    private fun abandonAudioFocusLocked() {
        val req = activeFocusRequest ?: return
        activeFocusRequest = null
        try {
            audioManager.abandonAudioFocusRequest(req)
        } catch (_: Exception) {}
    }

    fun startCallMode(voiceMode: Boolean, useBtMic: Boolean, requestFocus: Boolean = true) {
        val selection: Triple<AudioRoute, AudioDeviceInfo?, AudioDeviceInfo?>
        synchronized(stateLock) {
            if (isStarted) {
                stopCallModeLocked()
            }
            isVoiceMode = voiceMode
            useBluetoothMic = useBtMic
            isStarted = true

            requestFocusIfNeeded(voiceMode, requestFocus)
            try {
                audioManager.mode = if (isVoiceMode) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
            } catch (e: Exception) {
                Log.w("AudioManagerCompat", "Failed setting audio mode: ${e.message}")
            }

            snapshotHeadsetDeviceIds()

            try {
                audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
                isDeviceCallbackRegistered = true
            } catch (e: Exception) {
                Log.e("AudioManagerCompat", "Error registering AudioDeviceCallback", e)
            }
            try {
                audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, commDeviceListener)
                isCommListenerRegistered = true
            } catch (e: Exception) {
                Log.e("AudioManagerCompat", "Error adding OnCommunicationDeviceChangedListener", e)
            }

            val hasHeadset = detectHeadsetAvailable()
            _isHeadsetAvailable.value = hasHeadset

            val initialRoute = when {
                hasHeadset -> AudioRoute.HEADSET
                isVoiceMode -> AudioRoute.EARPIECE
                else -> AudioRoute.SPEAKER
            }
            Log.d("AudioManagerCompat", "Starting audio routing (voiceMode=$voiceMode, useBtMic=$useBtMic, hasHeadset=$hasHeadset) -> $initialRoute")
            selection = applyRouteLocked(initialRoute)
        }
        onDevicesSelected(selection.first, selection.second, selection.third)
    }

    fun updateBluetoothMicPreference(useBtMic: Boolean) {
        val selection: Triple<AudioRoute, AudioDeviceInfo?, AudioDeviceInfo?>? = synchronized(stateLock) {
            useBluetoothMic = useBtMic
            if (isStarted && _currentRoute.value == AudioRoute.HEADSET) {
                applyRouteLocked(AudioRoute.HEADSET)
            } else {
                null
            }
        }
        if (selection != null) {
            onDevicesSelected(selection.first, selection.second, selection.third)
        }
    }

    fun cycleAudioRoute() {
        var toastMsg: String? = null
        val selection: Triple<AudioRoute, AudioDeviceInfo?, AudioDeviceInfo?> = synchronized(stateLock) {
            val hasHeadset = detectHeadsetAvailable()
            _isHeadsetAvailable.value = hasHeadset

            val nextRoute = if (isVoiceMode) {
                if (hasHeadset) {
                    when (_currentRoute.value) {
                        AudioRoute.HEADSET -> AudioRoute.SPEAKER
                        AudioRoute.SPEAKER -> AudioRoute.EARPIECE
                        AudioRoute.EARPIECE -> AudioRoute.HEADSET
                    }
                } else {
                    when (_currentRoute.value) {
                        AudioRoute.SPEAKER -> AudioRoute.EARPIECE
                        else -> AudioRoute.SPEAKER
                    }
                }
            } else {
                if (hasHeadset) {
                    when (_currentRoute.value) {
                        AudioRoute.HEADSET -> AudioRoute.SPEAKER
                        else -> AudioRoute.HEADSET
                    }
                } else {
                    toastMsg = "No earbuds or headphones detected"
                    AudioRoute.SPEAKER
                }
            }
            applyRouteLocked(nextRoute)
        }
        toastMsg?.let { onStatusToast(it) }
        onDevicesSelected(selection.first, selection.second, selection.third)
    }

    private fun cancelPendingVerify() {
        synchronized(verifyLock) {
            pendingVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingVerifyRunnable = null
        }
    }

    fun applyRoute(route: AudioRoute) {
        val selection = synchronized(stateLock) {
            applyRouteLocked(route)
        }
        onDevicesSelected(selection.first, selection.second, selection.third)
    }

    private fun applyRouteLocked(route: AudioRoute): Triple<AudioRoute, AudioDeviceInfo?, AudioDeviceInfo?> {
        cancelPendingVerify()
        val effectiveRoute = if (!isVoiceMode && route == AudioRoute.EARPIECE) AudioRoute.SPEAKER else route
        _currentRoute.value = effectiveRoute
        var selectedInput: AudioDeviceInfo? = null
        var selectedOutput: AudioDeviceInfo? = null
        try {
            if (isVoiceMode) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                when (effectiveRoute) {
                    AudioRoute.HEADSET -> {
                        val commDevice = findHeadsetCommunicationDevice()
                        var commSet = false
                        if (commDevice != null) {
                            try {
                                commSet = audioManager.setCommunicationDevice(commDevice)
                                Log.d("AudioManagerCompat", "setCommunicationDevice(${commDevice.productName}, type=${commDevice.type}) = $commSet")
                            } catch (e: Exception) {
                                Log.e("AudioManagerCompat", "Failed setCommunicationDevice for headset", e)
                            }
                        }
                        if (!commSet && (commDevice == null || commDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) && useBluetoothMic) {
                            try {
                                @Suppress("DEPRECATION")
                                audioManager.startBluetoothSco()
                                @Suppress("DEPRECATION")
                                audioManager.isBluetoothScoOn = true
                                isBluetoothScoStarted = true
                            } catch (e: Exception) {
                                Log.e("AudioManagerCompat", "Fallback startBluetoothSco failed", e)
                            }
                        } else if (!useBluetoothMic) {
                            stopScoIfNeeded()
                        }

                        selectedInput = resolveHeadsetInputDevice()
                        selectedOutput = resolveHeadsetOutputDevice(commDevice)

                        val verify = Runnable {
                            val delayedSelection = synchronized(stateLock) {
                                if (isStarted && _currentRoute.value == AudioRoute.HEADSET) {
                                    val delayedIn = resolveHeadsetInputDevice()
                                    val delayedOut = resolveHeadsetOutputDevice(findHeadsetCommunicationDevice())
                                    Triple(AudioRoute.HEADSET, delayedIn, delayedOut)
                                } else {
                                    null
                                }
                            }
                            if (delayedSelection != null) {
                                onDevicesSelected(delayedSelection.first, delayedSelection.second, delayedSelection.third)
                            }
                        }
                        synchronized(verifyLock) {
                            pendingVerifyRunnable = verify
                            mainHandler.postDelayed(verify, 400L)
                        }
                    }
                    AudioRoute.SPEAKER -> {
                        stopScoIfNeeded()
                        val speakerComm = audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        }
                        var setOk = false
                        if (speakerComm != null) {
                            try {
                                setOk = audioManager.setCommunicationDevice(speakerComm)
                            } catch (e: Exception) {
                                Log.e("AudioManagerCompat", "Failed setCommunicationDevice for speaker", e)
                            }
                        }
                        if (!setOk) {
                            try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
                            @Suppress("DEPRECATION")
                            audioManager.isSpeakerphoneOn = true
                        }
                        selectedInput = findBuiltinMicDevice()
                        selectedOutput = findBuiltinSpeakerOutputDevice() ?: speakerComm
                    }
                    AudioRoute.EARPIECE -> {
                        stopScoIfNeeded()
                        val earpieceComm = audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        }
                        var setOk = false
                        if (earpieceComm != null) {
                            try {
                                setOk = audioManager.setCommunicationDevice(earpieceComm)
                            } catch (e: Exception) {
                                Log.e("AudioManagerCompat", "Failed setCommunicationDevice for earpiece", e)
                            }
                        }
                        if (!setOk) {
                            try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
                            @Suppress("DEPRECATION")
                            audioManager.isSpeakerphoneOn = false
                        }
                        selectedInput = findBuiltinMicDevice()
                        selectedOutput = findBuiltinEarpieceOutputDevice() ?: earpieceComm
                    }
                }
            } else {
                // Media Sharing Mode (48kHz Stereo Media)
                audioManager.mode = AudioManager.MODE_NORMAL
                stopScoIfNeeded()
                try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
                when (effectiveRoute) {
                    AudioRoute.HEADSET -> {
                        selectedOutput = findMediaHeadsetOutputDevice()
                    }
                    AudioRoute.SPEAKER, AudioRoute.EARPIECE -> {
                        selectedOutput = findBuiltinSpeakerOutputDevice()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("AudioManagerCompat", "Error applying audio route $effectiveRoute", e)
        }
        return Triple(effectiveRoute, selectedInput, selectedOutput)
    }

    private fun resolveHeadsetInputDevice(): AudioDeviceInfo? {
        return if (useBluetoothMic) findHeadsetInputDevice() else findBuiltinMicDevice()
    }

    private fun resolveHeadsetOutputDevice(commFallback: AudioDeviceInfo?): AudioDeviceInfo? {
        return if (isVoiceMode) {
            findVoiceHeadsetOutputDevice() ?: commFallback ?: findMediaHeadsetOutputDevice()
        } else {
            findMediaHeadsetOutputDevice() ?: commFallback
        }
    }

    private fun stopScoIfNeeded() {
        @Suppress("DEPRECATION")
        if (isBluetoothScoStarted || audioManager.isBluetoothScoOn) {
            try {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
            } catch (_: Exception) {}
            isBluetoothScoStarted = false
        }
    }

    fun stopCallMode() {
        synchronized(stateLock) {
            stopCallModeLocked()
        }
    }

    private fun stopCallModeLocked() {
        val wasActive = isStarted || isDeviceCallbackRegistered || isCommListenerRegistered || activeFocusRequest != null
        isStarted = false
        cancelPendingVerify()
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(knownLock) {
            knownHeadsetDeviceIds.clear()
        }
        if (isDeviceCallbackRegistered) {
            isDeviceCallbackRegistered = false
            try {
                audioManager.unregisterAudioDeviceCallback(deviceCallback)
            } catch (_: Exception) {}
        }
        if (isCommListenerRegistered) {
            isCommListenerRegistered = false
            try {
                audioManager.removeOnCommunicationDeviceChangedListener(commDeviceListener)
            } catch (_: Exception) {}
        }
        if (wasActive) {
            stopScoIfNeeded()
            try {
                audioManager.clearCommunicationDevice()
            } catch (_: Exception) {}
            try {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
                audioManager.mode = AudioManager.MODE_NORMAL
            } catch (_: Exception) {}
        }
        abandonAudioFocus()
    }

    fun detectHeadsetAvailable(): Boolean {
        val commHas = try {
            audioManager.availableCommunicationDevices.any { it.type in headsetTypes }
        } catch (_: Exception) { false }
        val outHas = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in headsetTypes }
        } catch (_: Exception) { false }
        return commHas || outHas
    }

    private fun findHeadsetCommunicationDevice(): AudioDeviceInfo? {
        val commDevices = try {
            audioManager.availableCommunicationDevices
        } catch (_: Exception) { emptyList() }

        for (type in commHeadsetPriority) {
            val match = commDevices.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return null
    }

    private fun findHeadsetInputDevice(): AudioDeviceInfo? {
        val inputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Exception) { emptyArray() }

        for (type in inputHeadsetPriority) {
            val match = inputs.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return findBuiltinMicDevice()
    }

    private fun findBuiltinMicDevice(): AudioDeviceInfo? {
        val inputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Exception) { emptyArray() }
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    private fun findVoiceHeadsetOutputDevice(): AudioDeviceInfo? {
        val outputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) { emptyArray() }

        for (type in voiceOutputHeadsetPriority) {
            val match = outputs.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return null
    }

    private fun findMediaHeadsetOutputDevice(): AudioDeviceInfo? {
        val outputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) { emptyArray() }

        for (type in mediaOutputHeadsetPriority) {
            val match = outputs.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return null
    }

    private fun findBuiltinSpeakerOutputDevice(): AudioDeviceInfo? {
        val outputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) { emptyArray() }
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun findBuiltinEarpieceOutputDevice(): AudioDeviceInfo? {
        val outputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) { emptyArray() }
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
    }
}
