package com.tylerhats.proxitap.signaling

import android.util.Log
import com.tylerhats.proxitap.util.SecurityUtils
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.websocket.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject
import kotlin.time.Duration.Companion.milliseconds

enum class ConnectionState {
    DISCONNECTED, CONNECTING, CONNECTED
}

class SignalingClient(
    initialHostIp: String,
    private val port: Int = 8080,
    private val onStatusMessage: ((String) -> Unit)? = null
) {

    @Volatile
    private var currentHostIp: String = normalizeHost(initialHostIp)

    private val client = HttpClient(CIO) {
        install(WebSockets) {
            pingInterval = 5_000.milliseconds
        }
        engine {
            requestTimeout = 5_000L
        }
    }

    @Volatile
    private var session: DefaultClientWebSocketSession? = null
    private var connectionScope: CoroutineScope? = null
    @Volatile
    private var isIntentionallyDisconnected = false

    private val _incomingMessages = MutableSharedFlow<JSONObject>(
        replay = 16,
        extraBufferCapacity = 64
    )
    val incomingMessages = _incomingMessages.asSharedFlow()

    private val _incomingAudio = MutableSharedFlow<ByteArray>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingAudio = _incomingAudio.asSharedFlow()

    private val outgoingAudioChannel = Channel<ByteArray>(
        capacity = 24,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    @Volatile
    private var joinPeerId: String = ""
    @Volatile
    private var joinDeviceName: String = ""
    @Volatile
    private var joinPin: String = ""
    @Volatile
    private var joinSessionId: String = ""

    private fun normalizeHost(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.contains(":") && !trimmed.startsWith("[")) {
            "[$trimmed]"
        } else {
            trimmed
        }
    }

    /**
     * Updates the Host IP after a Wi-Fi Aware / Hotspot reconnect so the WebSocket loop
     * immediately dials the new interface/IPv6 address instead of retrying a stale endpoint.
     */
    fun updateHostIp(newIp: String) {
        val normalized = normalizeHost(newIp)
        if (normalized.isBlank() || normalized == currentHostIp) return
        Log.d("SignalingClient", "Updating Signaling Host IP to: $normalized (was $currentHostIp)")
        currentHostIp = normalized
        val staleSession = session
        session = null
        connectionScope?.launch {
            try { staleSession?.close() } catch (_: Exception) {}
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun connect(myPeerId: String, deviceName: String, pin: String = "", sessionId: String = "") {
        isIntentionallyDisconnected = false
        _incomingMessages.resetReplayCache()
        joinPeerId = myPeerId
        joinDeviceName = deviceName
        joinPin = pin
        joinSessionId = sessionId
        startReconnectLoop()
    }

    private fun buildJoinJson(myPeerId: String, deviceName: String): JSONObject {
        return JSONObject().apply {
            put("type", "JOIN")
            put("peerId", myPeerId)
            put("deviceName", SecurityUtils.sanitizeDisplayName(deviceName))
            if (joinPin.isNotBlank()) {
                put("pinHash", SecurityUtils.hashPin(joinPin, joinSessionId))
            }
        }
    }

    fun sendJoinMessage(myPeerId: String, deviceName: String) {
        sendMessage(buildJoinJson(myPeerId, deviceName))
    }

    private fun startReconnectLoop() {
        connectionScope?.cancel()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        connectionScope = scope

        scope.launch {
            var consecutiveFailures = 0
            var everConnected = false

            while (!isIntentionallyDisconnected && isActive) {
                _connectionState.value = ConnectionState.CONNECTING
                val targetHost = currentHostIp
                try {
                    Log.d("SignalingClient", "Attempting to connect to ws://$targetHost:$port/signaling (attempt ${consecutiveFailures + 1})")
                    client.webSocket(
                        method = HttpMethod.Get,
                        host = targetHost,
                        port = port,
                        path = "/signaling"
                    ) {
                        if (currentHostIp != targetHost || isIntentionallyDisconnected) {
                            try { close(CloseReason(CloseReason.Codes.NORMAL, "Target updated")) } catch (_: Exception) {}
                            return@webSocket
                        }
                        session = this
                        val wasReconnect = everConnected || consecutiveFailures >= 2
                        everConnected = true
                        consecutiveFailures = 0
                        _connectionState.value = ConnectionState.CONNECTED
                        Log.d("SignalingClient", "Successfully connected to Host Signaling Server")
                        if (wasReconnect) {
                            onStatusMessage?.invoke("Signaling link connected")
                        }

                        while (outgoingAudioChannel.tryReceive().isSuccess) { /* clear stale frames */ }

                        val sendJob = launch {
                            for (data in outgoingAudioChannel) {
                                try {
                                    send(Frame.Binary(true, data))
                                } catch (e: Exception) {
                                    Log.e("SignalingClient", "Error sending audio frame", e)
                                    break
                                }
                            }
                        }

                        send(Frame.Text(buildJoinJson(joinPeerId, joinDeviceName).toString()))

                        try {
                            incoming.consumeEach { frame ->
                                if (isIntentionallyDisconnected) return@consumeEach
                                if (frame is Frame.Text) {
                                    val text = frame.readText()
                                    val json = try {
                                        JSONObject(text)
                                    } catch (e: JSONException) {
                                        Log.w("SignalingClient", "Ignoring malformed JSON frame: ${e.message}")
                                        return@consumeEach
                                    }
                                    val type = json.optString("type")
                                    if (type == "SESSION_CLOSED" || type == "REJECT") {
                                        Log.d("SignalingClient", "Received $type from host. Disconnecting intentionally.")
                                        isIntentionallyDisconnected = true
                                        _incomingMessages.tryEmit(json)
                                        try {
                                            session?.close(CloseReason(CloseReason.Codes.NORMAL, type))
                                        } catch (_: Exception) {}
                                        return@consumeEach
                                    }
                                    if (type == "PING") {
                                        val pong = JSONObject().apply {
                                            put("type", "PONG")
                                            put("timestamp", json.optLong("timestamp"))
                                        }
                                        send(Frame.Text(pong.toString()))
                                    } else {
                                        _incomingMessages.tryEmit(json)
                                    }
                                } else if (frame is Frame.Binary) {
                                    val bytes = frame.readBytes()
                                    _incomingAudio.tryEmit(bytes)
                                }
                            }
                        } finally {
                            sendJob.cancel()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    consecutiveFailures++
                    Log.e("SignalingClient", "WebSocket connection failed (attempt $consecutiveFailures): ${e.message}")
                    if (!isIntentionallyDisconnected) {
                        if (everConnected && consecutiveFailures == 1) {
                            onStatusMessage?.invoke("Host signaling interrupted, reconnecting...")
                        } else if (!everConnected && consecutiveFailures == 2) {
                            onStatusMessage?.invoke("Waiting for host network interface, retrying...")
                        }
                    }
                } finally {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    session = null
                }

                if (!isIntentionallyDisconnected) {
                    val backoffMs = if (currentHostIp != targetHost) {
                        50L // Immediately dial newly updated host IP
                    } else {
                        when (consecutiveFailures) {
                            1 -> 300L
                            2 -> 600L
                            3 -> 1000L
                            else -> 1500L
                        }
                    }
                    delay(backoffMs)
                }
            }
        }
    }

    fun sendMessage(json: JSONObject) {
        if (isIntentionallyDisconnected) return
        val activeSession = session ?: return
        connectionScope?.launch {
            try {
                activeSession.send(Frame.Text(json.toString()))
            } catch (e: Exception) {
                Log.w("SignalingClient", "Failed to send message: ${e.message}")
            }
        }
    }

    suspend fun sendMessageSuspend(json: JSONObject) {
        withTimeoutOrNull(350L) {
            try {
                session?.send(Frame.Text(json.toString()))
            } catch (e: Exception) {
                Log.w("SignalingClient", "Failed to send message suspend: ${e.message}")
            }
        }
    }

    fun sendAudioData(data: ByteArray) {
        if (isIntentionallyDisconnected || session == null) return
        outgoingAudioChannel.trySend(data)
    }

    private suspend fun closeResources(
        activeSession: DefaultClientWebSocketSession?,
        scopeToClose: CoroutineScope?
    ) {
        withTimeoutOrNull(300L) {
            try {
                activeSession?.close(CloseReason(CloseReason.Codes.NORMAL, "Client disconnected"))
            } catch (_: Exception) {}
            try {
                client.close()
            } catch (_: Exception) {}
        }
        scopeToClose?.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun disconnect() {
        Log.d("SignalingClient", "Disconnecting client")
        isIntentionallyDisconnected = true
        _connectionState.value = ConnectionState.DISCONNECTED
        while (outgoingAudioChannel.tryReceive().isSuccess) { /* clear */ }
        _incomingMessages.resetReplayCache()
        val activeSession = session
        session = null
        val scopeToClose = connectionScope
        connectionScope = null
        CoroutineScope(Dispatchers.IO).launch {
            closeResources(activeSession, scopeToClose)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun disconnectSuspend() {
        Log.d("SignalingClient", "Disconnecting client (suspend)")
        isIntentionallyDisconnected = true
        _connectionState.value = ConnectionState.DISCONNECTED
        while (outgoingAudioChannel.tryReceive().isSuccess) { /* clear */ }
        _incomingMessages.resetReplayCache()
        val activeSession = session
        session = null
        val scopeToClose = connectionScope
        connectionScope = null
        closeResources(activeSession, scopeToClose)
    }
}
