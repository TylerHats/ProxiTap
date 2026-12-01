package com.tylerhats.proxitap.signaling

import android.util.Log
import com.tylerhats.proxitap.util.SecurityUtils
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.*
import io.ktor.server.plugins.origin
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

class SignalingServer {
    @Volatile
    private var server: ApplicationEngine? = null
    private val serverScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val sessions = ConcurrentHashMap<String, DefaultWebSocketServerSession>()
    private val peerAudioChannels = ConcurrentHashMap<String, Channel<ByteArray>>()
    private val participantNames = ConcurrentHashMap<String, String>()
    val peerIpAddresses = ConcurrentHashMap<String, String>()

    @Volatile
    var hostName = "Host"
    @Volatile
    var maxParticipants = 4
    @Volatile
    var expectedPin: String = ""
    @Volatile
    var expectedSessionId: String = ""
    @Volatile
    var requireLinkLocalIpv6: Boolean = false

    val udpAuthToken: Int = SecureRandom().nextInt().let { if (it == 0) 1 else it }

    private val _incomingMessages = MutableSharedFlow<Pair<String, JSONObject>>(
        replay = 16,
        extraBufferCapacity = 64
    )
    val incomingMessages = _incomingMessages.asSharedFlow()

    private val _incomingAudio = MutableSharedFlow<Pair<String, ByteArray>>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingAudio = _incomingAudio.asSharedFlow()

    private suspend fun broadcastParticipants() {
        val participantsList = JSONArray()

        val hostObj = JSONObject().apply {
            put("id", "HOST")
            put("name", hostName)
            put("isHost", true)
        }
        participantsList.put(hostObj)

        participantNames.forEach { (id, name) ->
            val p = JSONObject().apply {
                put("id", id)
                put("name", name)
                put("isHost", false)
            }
            participantsList.put(p)
        }

        val msg = JSONObject().apply {
            put("type", "PARTICIPANTS_UPDATE")
            put("participants", participantsList)
        }

        val msgString = msg.toString()
        sessions.values.forEach { session ->
            try {
                session.send(Frame.Text(msgString))
            } catch (e: Exception) {
                Log.w("SignalingServer", "Failed to send PARTICIPANTS_UPDATE to a peer: ${e.message}")
            }
        }
        _incomingMessages.tryEmit(Pair("HOST", msg))
    }

    private fun pruneInactiveSessions() {
        val staleIds = sessions.entries.filter { !it.value.isActive }.map { it.key }
        for (id in staleIds) {
            sessions.remove(id)
            peerAudioChannels.remove(id)?.close()
            participantNames.remove(id)
            peerIpAddresses.remove(id)
            _incomingMessages.tryEmit(Pair(id, JSONObject().put("type", "LEAVE")))
        }
    }

    private fun verifyJoinPin(json: JSONObject): Boolean {
        if (expectedPin.isBlank()) return true
        val suppliedHash = json.optString("pinHash", "")
        if (suppliedHash.isNotEmpty()) {
            val expectedHash = SecurityUtils.hashPin(expectedPin, expectedSessionId)
            if (SecurityUtils.constantTimeEquals(suppliedHash, expectedHash)) return true
            if (expectedSessionId.isNotEmpty()) {
                val fallbackHash = SecurityUtils.hashPin(expectedPin, "")
                if (SecurityUtils.constantTimeEquals(suppliedHash, fallbackHash)) return true
            }
        }
        val suppliedPin = json.optString("pin", "")
        return suppliedPin.isNotEmpty() && SecurityUtils.constantTimeEquals(suppliedPin, expectedPin)
    }

    suspend fun startServer(port: Int = 8080) {
        withTimeoutOrNull(800L) { lastStopJob?.join() }
        Log.d("SignalingServer", "Starting Ktor WebSocket server on port $port")

        for (attempt in 1..5) {
            try {
                server = embeddedServer(CIO, port = port, host = "0.0.0.0") {
                    install(WebSockets) {
                        pingPeriod = Duration.ofSeconds(4)
                        timeout = Duration.ofSeconds(6)
                        maxFrameSize = 65_536L
                        masking = false
                    }
                    routing {
                        webSocket("/signaling") {
                            val rawRemoteHost = this.call.request.origin.remoteHost
                            val cleanRemoteHost = rawRemoteHost
                                .removePrefix("[")
                                .removeSuffix("]")
                                .split('%')
                                .first()

                            if (requireLinkLocalIpv6) {
                                val normalized = cleanRemoteHost.lowercase()
                                val isAllowed = normalized.startsWith("fe80:") ||
                                    normalized == "::1" ||
                                    normalized == "127.0.0.1"
                                if (!isAllowed) {
                                    Log.w("SignalingServer", "Rejected non-NAN connection from $rawRemoteHost")
                                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Direct Wi-Fi Aware link required"))
                                    return@webSocket
                                }
                            }

                            Log.d("SignalingServer", "New client connected from $cleanRemoteHost")
                            var currentPeerId: String? = null
                            val outboundAudioChannel = Channel<ByteArray>(
                                capacity = 12,
                                onBufferOverflow = BufferOverflow.DROP_OLDEST
                            )
                            val audioSenderJob = launch {
                                for (audioBytes in outboundAudioChannel) {
                                    try {
                                        send(Frame.Binary(true, audioBytes))
                                    } catch (_: Exception) {
                                        break
                                    }
                                }
                            }

                            try {
                                incoming.consumeEach { frame ->
                                    if (frame is Frame.Text) {
                                        val message = frame.readText()
                                        if (message.length > 65_536) return@consumeEach
                                        val json = JSONObject(message)
                                        val type = json.optString("type")

                                        if (type == "PING") {
                                            val pong = JSONObject().apply {
                                                put("type", "PONG")
                                                put("timestamp", json.optLong("timestamp"))
                                            }
                                            send(Frame.Text(pong.toString()))
                                            return@consumeEach
                                        }

                                        if (type == "JOIN") {
                                            if (!verifyJoinPin(json)) {
                                                val rejectMsg = JSONObject().apply {
                                                    put("type", "REJECT")
                                                    put("reason", "Incorrect PIN")
                                                }
                                                send(Frame.Text(rejectMsg.toString()))
                                                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Incorrect PIN"))
                                                return@consumeEach
                                            }

                                            val rawPeerId = json.optString("peerId", "").trim()
                                            if (rawPeerId.isEmpty() || rawPeerId == "HOST") {
                                                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid peerId"))
                                                return@consumeEach
                                            }
                                            val joiningPeerId = rawPeerId.take(64)
                                            currentPeerId = joiningPeerId

                                            val rawName = if (json.has("deviceName")) json.optString("deviceName") else "Unknown Device"
                                            val deviceName = SecurityUtils.sanitizeDisplayName(rawName)

                                            pruneInactiveSessions()

                                            val isExistingPeer = sessions.containsKey(joiningPeerId)
                                            if (!isExistingPeer && sessions.size + 1 >= maxParticipants) {
                                                var evictedZombie = false
                                                if (maxParticipants == 2) {
                                                    val staleIds = peerIpAddresses.entries
                                                        .filter { it.value == cleanRemoteHost && it.key != joiningPeerId }
                                                        .map { it.key }
                                                    for (staleId in staleIds) {
                                                        val staleSession = sessions.remove(staleId)
                                                        if (staleSession != null) {
                                                            evictedZombie = true
                                                            peerAudioChannels.remove(staleId)?.close()
                                                            participantNames.remove(staleId)
                                                            peerIpAddresses.remove(staleId)
                                                            _incomingMessages.tryEmit(Pair(staleId, JSONObject().put("type", "LEAVE")))
                                                            serverScope.launch {
                                                                try {
                                                                    staleSession.close(CloseReason(CloseReason.Codes.NORMAL, "Replaced by reconnect"))
                                                                } catch (_: Exception) {}
                                                            }
                                                        }
                                                    }
                                                }
                                                if (!evictedZombie && sessions.size + 1 >= maxParticipants) {
                                                    val rejectMsg = JSONObject().apply {
                                                        put("type", "REJECT")
                                                        put("reason", "Lobby is full (limit $maxParticipants)")
                                                    }
                                                    send(Frame.Text(rejectMsg.toString()))
                                                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Lobby is full"))
                                                    return@consumeEach
                                                }
                                            }

                                            val previousSession = sessions.put(joiningPeerId, this)
                                            if (previousSession != null && previousSession !== this) {
                                                peerAudioChannels.remove(joiningPeerId)?.close()
                                                serverScope.launch {
                                                    try {
                                                        previousSession.close(CloseReason(CloseReason.Codes.NORMAL, "Reconnected"))
                                                    } catch (_: Exception) {}
                                                }
                                            }

                                            peerAudioChannels[joiningPeerId] = outboundAudioChannel
                                            peerIpAddresses[joiningPeerId] = cleanRemoteHost
                                            participantNames[joiningPeerId] = deviceName
                                            Log.d("SignalingServer", "Peer $joiningPeerId authenticated from $cleanRemoteHost")

                                            val welcomeMsg = JSONObject().apply {
                                                put("type", "WELCOME")
                                                put("peerId", joiningPeerId)
                                                put("udpAuthToken", udpAuthToken)
                                                put("sessionId", expectedSessionId)
                                            }
                                            send(Frame.Text(welcomeMsg.toString()))
                                            broadcastParticipants()
                                        }

                                        // Require authenticated JOIN before processing any control/WebRTC messages
                                        val authedPeerId = currentPeerId ?: return@consumeEach

                                        if (type == "UPDATE_NAME") {
                                            val newName = SecurityUtils.sanitizeDisplayName(json.optString("name", ""))
                                            participantNames[authedPeerId] = newName
                                            broadcastParticipants()
                                            return@consumeEach
                                        }

                                        // Block spoofed host-only control messages from clients
                                        if (type in setOf("SETTINGS", "SESSION_CLOSED", "REJECT", "PARTICIPANTS_UPDATE", "WELCOME")) {
                                            return@consumeEach
                                        }

                                        _incomingMessages.tryEmit(Pair(authedPeerId, json))

                                        if (json.has("target") && type in setOf("OFFER", "ANSWER", "ICE")) {
                                            val targetId = json.optString("target")
                                            if (targetId != "HOST" && targetId != authedPeerId) {
                                                try {
                                                    sessions[targetId]?.send(Frame.Text(message))
                                                } catch (_: Exception) {}
                                            }
                                        }
                                    } else if (frame is Frame.Binary) {
                                        val senderId = currentPeerId ?: return@consumeEach
                                        val bytes = frame.readBytes()
                                        _incomingAudio.tryEmit(Pair(senderId, bytes))

                                        // Non-blocking enqueue to all other connected peers
                                        peerAudioChannels.forEach { (id, channel) ->
                                            if (id != senderId) {
                                                channel.trySend(bytes)
                                            }
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e("SignalingServer", "Error in WebSocket connection: ${e.message}")
                            } finally {
                                outboundAudioChannel.close()
                                audioSenderJob.cancel()
                                Log.d("SignalingServer", "Client $currentPeerId disconnected")
                                currentPeerId?.let { id ->
                                    if (sessions.remove(id, this)) {
                                        peerAudioChannels.remove(id, outboundAudioChannel)
                                        participantNames.remove(id)
                                        peerIpAddresses.remove(id)
                                        _incomingMessages.tryEmit(Pair(id, JSONObject().put("type", "LEAVE")))
                                        try {
                                            broadcastParticipants()
                                        } catch (_: Exception) {}
                                    }
                                }
                            }
                        }
                    }
                }.start(wait = false)
                return
            } catch (e: Exception) {
                Log.e("SignalingServer", "Failed to start Ktor server on port $port (attempt $attempt): ${e.message}")
                if (attempt < 5) {
                    delay(250L)
                }
            }
        }
    }

    suspend fun sendMessageToPeer(targetPeerId: String, json: JSONObject) {
        try {
            sessions[targetPeerId]?.send(Frame.Text(json.toString()))
        } catch (e: Exception) {
            Log.w("SignalingServer", "Failed to send message to peer $targetPeerId: ${e.message}")
        }
    }

    suspend fun broadcastMessage(json: JSONObject) {
        val msgString = json.toString()
        sessions.values.forEach {
            try {
                it.send(Frame.Text(msgString))
            } catch (_: Exception) {}
        }
    }

    suspend fun updateHostName(newHostName: String) {
        hostName = SecurityUtils.sanitizeDisplayName(newHostName)
        broadcastParticipants()
    }

    fun broadcastAudioData(data: ByteArray) {
        peerAudioChannels.values.forEach { channel ->
            channel.trySend(data)
        }
    }

    fun stopServer() {
        Log.d("SignalingServer", "Stopping Ktor WebSocket server (async)")
        val engineToStop = server
        server = null
        val sessionsSnapshot = sessions.values.toList()
        sessions.clear()
        peerAudioChannels.values.forEach { it.close() }
        peerAudioChannels.clear()
        participantNames.clear()
        peerIpAddresses.clear()

        lastStopJob = serverScope.launch {
            val msg = JSONObject().apply { put("type", "SESSION_CLOSED") }.toString()
            withTimeoutOrNull(300L) {
                sessionsSnapshot.forEach { session ->
                    try {
                        session.send(Frame.Text(msg))
                        session.close(CloseReason(CloseReason.Codes.NORMAL, "Host closed session"))
                    } catch (_: Exception) {}
                }
            }
            try {
                engineToStop?.stop(100, 350)
            } catch (_: Exception) {}
        }
    }

    companion object {
        @Volatile
        private var lastStopJob: Job? = null
    }
}
