package com.tylerhats.proxitap.audio

import android.net.Network
import android.os.Process
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Local loopback UDP bridge (`127.0.0.1:0` <-> peer WebRTC ICE port) running on dedicated
 * urgent-audio threads to avoid per-packet coroutine overhead or static port collisions.
 */
class UdpProxy(
    targetPort: Int?,
    private val onUdpDataReceived: (ByteArray) -> Unit
) {
    @Volatile
    var localListenPort: Int = 0
        private set

    @Volatile
    var localTargetPort: Int? = targetPort
        private set

    private var socket: DatagramSocket? = null
    @Volatile
    private var isRunning = false
    private val localAddress: InetAddress = InetAddress.getByName("127.0.0.1")

    private val pendingLock = Object()
    private val pendingPackets = ConcurrentLinkedQueue<ByteArray>()
    private val txQueue = ArrayBlockingQueue<ByteArray>(48)

    private var rxThread: Thread? = null
    private var txThread: Thread? = null

    fun start(): Boolean {
        if (isRunning) return true
        val s = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 65536
                sendBufferSize = 65536
                bind(InetSocketAddress(localAddress, 0))
            }
        } catch (e: Exception) {
            Log.e("UdpProxy", "Failed to bind ephemeral UDP Proxy socket", e)
            return false
        }

        socket = s
        localListenPort = s.localPort
        isRunning = true
        Log.d("UdpProxy", "Bound UDP Proxy on 127.0.0.1:$localListenPort, target=$localTargetPort")

        rxThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            val buffer = ByteArray(65535)
            val packet = DatagramPacket(buffer, buffer.size)
            while (isRunning) {
                try {
                    packet.length = buffer.size
                    socket?.receive(packet) ?: break
                    val data = packet.data.copyOf(packet.length)
                    onUdpDataReceived(data)
                } catch (_: SocketException) {
                    if (isRunning) Log.w("UdpProxy", "Socket closed/error on port $localListenPort")
                    break
                } catch (e: Exception) {
                    if (isRunning) Log.e("UdpProxy", "Error receiving UDP on port $localListenPort", e)
                }
            }
        }, "ProxiTap-UdpProxyRx").apply { start() }

        txThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            while (isRunning) {
                try {
                    val data = txQueue.take()
                    if (!isRunning) break
                    val target = localTargetPort
                    if (target == null) {
                        synchronized(pendingLock) {
                            while (pendingPackets.size >= 16) pendingPackets.poll()
                            pendingPackets.offer(data)
                        }
                        continue
                    }
                    while (true) {
                        val queued = synchronized(pendingLock) { pendingPackets.poll() } ?: break
                        try {
                            socket?.send(DatagramPacket(queued, queued.size, localAddress, target))
                        } catch (_: Exception) {}
                    }
                    if (data.isNotEmpty()) {
                        socket?.send(DatagramPacket(data, data.size, localAddress, target))
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: SocketException) {
                    if (!isRunning) break
                } catch (e: Exception) {
                    if (isRunning) Log.w("UdpProxy", "Error sending UDP to $localTargetPort: ${e.message}")
                }
            }
        }, "ProxiTap-UdpProxyTx").apply { start() }

        return true
    }

    fun updateTargetPort(newTargetPort: Int?) {
        localTargetPort = newTargetPort
        if (newTargetPort != null && isRunning) {
            val hasPending = synchronized(pendingLock) { pendingPackets.isNotEmpty() }
            if (hasPending) {
                offerTx(ByteArray(0))
            }
        }
    }

    private fun offerTx(data: ByteArray) {
        if (!txQueue.offer(data)) {
            txQueue.poll()
            txQueue.offer(data)
        }
    }

    fun sendUdpData(data: ByteArray) {
        if (!isRunning) return
        if (localTargetPort == null) {
            synchronized(pendingLock) {
                while (pendingPackets.size >= 16) pendingPackets.poll()
                pendingPackets.offer(data)
            }
            return
        }
        offerTx(data)
    }

    fun stop() {
        isRunning = false
        synchronized(pendingLock) { pendingPackets.clear() }
        txQueue.clear()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        rxThread?.interrupt()
        txThread?.interrupt()
        rxThread = null
        txThread = null
    }
}

/**
 * High-priority direct UDP audio streamer for Media Sharing lobbies (1:1 mono, 1:1 bidirectional,
 * and group fan-out). Prepends a 4-byte session auth token + 2-byte sequence header and marks
 * outgoing traffic with DSCP EF (`0xB8` / WMM AC_VO) for minimal latency over Wi-Fi.
 */
class DirectUdpAudioStreamer(
    private val localPort: Int = 8085,
    private val remotePort: Int = 8085,
    @Volatile var authToken: Int = 0,
    private val onAudioFrameReceived: (ByteArray, Int) -> Unit
) {
    private data class PeerEndpoint(
        val key: String,
        @Volatile var address: InetAddress
    )

    @Volatile
    private var socket: DatagramSocket? = null
    @Volatile
    private var boundNetwork: Network? = null
    @Volatile
    private var isRunning = false
    @Volatile
    private var requireLinkLocal: Boolean = false

    private var sendSeqNum = 0
    private var lastReceivedSeqNum = -1
    private var lastRxAudioTimeMs = 0L
    val lossTracker = UdpPacketLossTracker()

    private val peers = ConcurrentHashMap<String, PeerEndpoint>()
    private val txQueue = ArrayBlockingQueue<ByteArray>(8)

    private var rxThread: Thread? = null
    private var txThread: Thread? = null
    private var keepAliveThread: Thread? = null

    fun setRequireLinkLocal(require: Boolean) {
        requireLinkLocal = require
    }

    fun updateAuthToken(token: Int) {
        authToken = token
    }

    fun addOrUpdatePeer(peerKey: String, address: InetAddress) {
        peers[peerKey] = PeerEndpoint(peerKey, address)
        Log.d("DirectUdpAudio", "Registered UDP peer [$peerKey] -> ${address.hostAddress}")
        sendKeepAliveTo(address)
    }

    fun addOrUpdatePeerIp(peerKey: String, ipStr: String) {
        try {
            val clean = ipStr.trim().removePrefix("[").removeSuffix("]")
            if (clean.isEmpty()) return
            val resolved = InetAddress.getByName(clean)
            val existing = peers[peerKey]
            // Preserve a kernel-scoped InetAddress when raw IPv6/IPv4 bytes already match
            if (existing == null || !existing.address.address.contentEquals(resolved.address) || !clean.contains("%")) {
                if (existing == null || !existing.address.address.contentEquals(resolved.address)) {
                    peers[peerKey] = PeerEndpoint(peerKey, resolved)
                    Log.d("DirectUdpAudio", "Resolved UDP peer [$peerKey] -> $resolved")
                    sendKeepAliveTo(resolved)
                }
            }
        } catch (e: Exception) {
            Log.e("DirectUdpAudio", "Failed to resolve peer IP '$ipStr': ${e.message}")
        }
    }

    fun removePeer(peerKey: String) {
        peers.remove(peerKey)
    }

    fun clearPeers() {
        peers.clear()
    }

    fun bindToNetwork(network: Network?) {
        boundNetwork = network
        val s = socket ?: return
        if (network != null) {
            try {
                network.bindSocket(s)
                Log.d("DirectUdpAudio", "Bound UDP port $localPort to active network")
            } catch (e: Exception) {
                Log.w("DirectUdpAudio", "Failed to bind UDP socket to network: ${e.message}")
            }
        }
        peers.values.forEach { sendKeepAliveTo(it.address) }
    }

    private fun sendKeepAliveTo(target: InetAddress) {
        val s = socket ?: return
        if (!isRunning) return
        val token = authToken
        val payload = byteArrayOf(
            ((token ushr 24) and 0xFF).toByte(),
            ((token ushr 16) and 0xFF).toByte(),
            ((token ushr 8) and 0xFF).toByte(),
            (token and 0xFF).toByte(),
            0xFF.toByte(),
            0xFF.toByte()
        )
        try {
            s.send(DatagramPacket(payload, payload.size, target, remotePort))
        } catch (_: Exception) {}
    }

    fun start() {
        if (isRunning) return
        val s = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 65536
                sendBufferSize = 65536
                try {
                    // DSCP EF (46 -> 0xB8) maps traffic onto Wi-Fi WMM Voice (AC_VO)
                    trafficClass = 0xB8
                } catch (_: Exception) {}
                bind(InetSocketAddress(localPort))
            }
        } catch (e: Exception) {
            Log.e("DirectUdpAudio", "Failed to bind UDP socket on port $localPort", e)
            return
        }

        socket = s
        isRunning = true
        boundNetwork?.let { net ->
            try { net.bindSocket(s) } catch (_: Exception) {}
        }

        rxThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            val buffer = ByteArray(4096)
            val packet = DatagramPacket(buffer, buffer.size)
            Log.d("DirectUdpAudio", "Listening on UDP port $localPort")

            while (isRunning) {
                try {
                    packet.length = buffer.size
                    socket?.receive(packet) ?: break
                    if (packet.length < HEADER_BYTES) continue

                    val srcAddr = packet.address ?: continue
                    if (requireLinkLocal && !srcAddr.isLinkLocalAddress && !srcAddr.isLoopbackAddress) {
                        continue
                    }

                    val expectedToken = authToken
                    val rxToken =
                        ((buffer[0].toInt() and 0xFF) shl 24) or
                            ((buffer[1].toInt() and 0xFF) shl 16) or
                            ((buffer[2].toInt() and 0xFF) shl 8) or
                            (buffer[3].toInt() and 0xFF)
                    if (expectedToken != 0 && rxToken != expectedToken) {
                        continue
                    }

                    // Validate or refresh scoped InetAddress only for registered peers (never allow unpinned LAN hijack)
                    var knownPeer = false
                    for (endpoint in peers.values) {
                        if (endpoint.address.address.contentEquals(srcAddr.address)) {
                            endpoint.address = srcAddr
                            knownPeer = true
                            break
                        }
                    }
                    if (!knownPeer) {
                        // Allow initial scoped address pin only when token matched and IPv6/IPv4 wasn't learned yet
                        if (expectedToken != 0 && peers.isEmpty()) {
                            val key = srcAddr.hostAddress?.split('%')?.first() ?: "peer"
                            peers[key] = PeerEndpoint(key, srcAddr)
                            knownPeer = true
                        } else {
                            continue
                        }
                    }

                    val seqNum = ((buffer[4].toInt() and 0xFF) shl 8) or (buffer[5].toInt() and 0xFF)
                    if (seqNum == KEEPALIVE_SEQ || packet.length == HEADER_BYTES) {
                        continue
                    }

                    lossTracker.trackPacket(seqNum)

                    val now = System.currentTimeMillis()
                    val prevTime = lastRxAudioTimeMs
                    lastRxAudioTimeMs = now

                    val lostBefore: Int
                    if (lastReceivedSeqNum == -1 || (now - prevTime) > 600L) {
                        lastReceivedSeqNum = seqNum
                        lostBefore = 0
                    } else if (seqNum < 25 && lastReceivedSeqNum in 30 until (SEQ_MOD - 100)) {
                        // Sender restarted from sequence 0; resync cleanly
                        lastReceivedSeqNum = seqNum
                        lostBefore = 0
                    } else {
                        val expectedNext = (lastReceivedSeqNum + 1) % SEQ_MOD
                        var diff = seqNum - expectedNext
                        if (diff < -(SEQ_MOD / 2)) diff += SEQ_MOD
                        if (diff > (SEQ_MOD / 2)) diff -= SEQ_MOD
                        if (diff < 0) {
                            if (diff > -500) continue
                            lastReceivedSeqNum = seqNum
                            lostBefore = 0
                        } else {
                            lostBefore = diff.coerceIn(0, 5)
                            lastReceivedSeqNum = seqNum
                        }
                    }

                    val rawAudio = ByteArray(packet.length - HEADER_BYTES)
                    System.arraycopy(buffer, HEADER_BYTES, rawAudio, 0, rawAudio.size)
                    onAudioFrameReceived(rawAudio, lostBefore)
                } catch (_: SocketException) {
                    if (!isRunning) break
                } catch (e: Exception) {
                    if (isRunning) Log.e("DirectUdpAudio", "Error in UDP receiver: ${e.message}")
                }
            }
        }, "ProxiTap-MediaUdpRx").apply { start() }

        txThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            var packetBuf = ByteArray(2048)
            while (isRunning) {
                try {
                    val data = txQueue.take()
                    if (!isRunning) break
                    if (peers.isEmpty()) continue

                    val totalLen = data.size + HEADER_BYTES
                    if (packetBuf.size < totalLen) {
                        packetBuf = ByteArray(totalLen)
                    }

                    val token = authToken
                    val seq = sendSeqNum
                    sendSeqNum = (sendSeqNum + 1) % SEQ_MOD

                    packetBuf[0] = ((token ushr 24) and 0xFF).toByte()
                    packetBuf[1] = ((token ushr 16) and 0xFF).toByte()
                    packetBuf[2] = ((token ushr 8) and 0xFF).toByte()
                    packetBuf[3] = (token and 0xFF).toByte()
                    packetBuf[4] = ((seq ushr 8) and 0xFF).toByte()
                    packetBuf[5] = (seq and 0xFF).toByte()
                    System.arraycopy(data, 0, packetBuf, HEADER_BYTES, data.size)

                    val s = socket ?: continue
                    for (endpoint in peers.values) {
                        try {
                            s.send(DatagramPacket(packetBuf, totalLen, endpoint.address, remotePort))
                        } catch (_: Exception) {}
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (isRunning) Log.w("DirectUdpAudio", "Error sending UDP audio frame: ${e.message}")
                }
            }
        }, "ProxiTap-MediaUdpTx").apply { start() }

        keepAliveThread = Thread({
            while (isRunning) {
                for (endpoint in peers.values) {
                    sendKeepAliveTo(endpoint.address)
                }
                try {
                    Thread.sleep(300L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "ProxiTap-MediaUdpKA").apply { start() }
    }

    fun sendAudio(data: ByteArray) {
        if (!isRunning || peers.isEmpty()) return
        if (!txQueue.offer(data)) {
            txQueue.poll()
            txQueue.offer(data)
        }
    }

    fun stop() {
        isRunning = false
        peers.clear()
        txQueue.clear()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        rxThread?.interrupt()
        txThread?.interrupt()
        keepAliveThread?.interrupt()
        rxThread = null
        txThread = null
        keepAliveThread = null
    }

    companion object {
        const val HEADER_BYTES = 6
        const val SEQ_MOD = 65535
        const val KEEPALIVE_SEQ = 0xFFFF
    }
}

/**
 * Authenticated direct UDP relay (port 8086) for 1:1 WebRTC ICE/DTLS/SRTP datagrams so WebRTC
 * runs over true low-latency UDP with packet loss / FEC instead of TCP-throttled WebSockets.
 */
class WebRtcUdpRelay(
    private val localPort: Int = 8086,
    private val remotePort: Int = 8086,
    @Volatile var authToken: Int = 0,
    private val onPacketReceived: (ByteArray) -> Unit
) {
    @Volatile
    private var socket: DatagramSocket? = null
    @Volatile
    private var boundNetwork: Network? = null
    @Volatile
    private var targetAddress: InetAddress? = null
    @Volatile
    private var isRunning = false
    @Volatile
    private var requireLinkLocal = false

    @Volatile
    private var udpConfirmed = false
    @Volatile
    private var lastRxTimeMs = 0L

    private val txQueue = ArrayBlockingQueue<ByteArray>(48)
    private var rxThread: Thread? = null
    private var txThread: Thread? = null
    private var keepAliveThread: Thread? = null

    val isUdpPathActive: Boolean
        get() = udpConfirmed && (System.currentTimeMillis() - lastRxTimeMs) < 3500L

    fun setRequireLinkLocal(require: Boolean) {
        requireLinkLocal = require
    }

    fun updateAuthToken(token: Int) {
        authToken = token
        sendKeepAlive()
    }

    fun updatePeerAddress(address: InetAddress) {
        targetAddress = address
        sendKeepAlive()
    }

    fun updatePeerIp(ipStr: String) {
        try {
            val clean = ipStr.trim().removePrefix("[").removeSuffix("]")
            if (clean.isEmpty()) return
            val resolved = InetAddress.getByName(clean)
            val existing = targetAddress
            if (existing == null || !existing.address.contentEquals(resolved.address) || clean.contains("%")) {
                if (existing == null || !existing.address.contentEquals(resolved.address)) {
                    targetAddress = resolved
                    sendKeepAlive()
                }
            }
        } catch (e: Exception) {
            Log.w("WebRtcUdpRelay", "Failed to resolve peer IP '$ipStr': ${e.message}")
        }
    }

    fun bindToNetwork(network: Network?) {
        boundNetwork = network
        val s = socket ?: return
        if (network != null) {
            try {
                network.bindSocket(s)
            } catch (e: Exception) {
                Log.w("WebRtcUdpRelay", "bindSocket failed: ${e.message}")
            }
        }
        sendKeepAlive()
    }

    private fun sendKeepAlive() {
        val s = socket ?: return
        val target = targetAddress ?: return
        if (!isRunning) return
        val token = authToken
        val ka = byteArrayOf(
            ((token ushr 24) and 0xFF).toByte(),
            ((token ushr 16) and 0xFF).toByte(),
            ((token ushr 8) and 0xFF).toByte(),
            (token and 0xFF).toByte()
        )
        try {
            s.send(DatagramPacket(ka, ka.size, target, remotePort))
        } catch (_: Exception) {}
    }

    fun start() {
        if (isRunning) return
        val s = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 65536
                sendBufferSize = 65536
                try {
                    trafficClass = 0xB8 // DSCP EF (AC_VO)
                } catch (_: Exception) {}
                bind(InetSocketAddress(localPort))
            }
        } catch (e: Exception) {
            Log.e("WebRtcUdpRelay", "Failed to bind WebRTC UDP relay on port $localPort", e)
            return
        }

        socket = s
        isRunning = true
        boundNetwork?.let { net ->
            try { net.bindSocket(s) } catch (_: Exception) {}
        }

        rxThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            val buffer = ByteArray(65535)
            val packet = DatagramPacket(buffer, buffer.size)

            while (isRunning) {
                try {
                    packet.length = buffer.size
                    socket?.receive(packet) ?: break
                    if (packet.length < 4) continue

                    val srcAddr = packet.address ?: continue
                    if (requireLinkLocal && !srcAddr.isLinkLocalAddress && !srcAddr.isLoopbackAddress) {
                        continue
                    }

                    val expectedToken = authToken
                    val rxToken =
                        ((buffer[0].toInt() and 0xFF) shl 24) or
                            ((buffer[1].toInt() and 0xFF) shl 16) or
                            ((buffer[2].toInt() and 0xFF) shl 8) or
                            (buffer[3].toInt() and 0xFF)
                    if (expectedToken != 0 && rxToken != expectedToken) {
                        continue
                    }

                    val existingTarget = targetAddress
                    if (existingTarget == null || existingTarget.address.contentEquals(srcAddr.address)) {
                        targetAddress = srcAddr
                    } else {
                        continue
                    }

                    udpConfirmed = true
                    lastRxTimeMs = System.currentTimeMillis()

                    if (packet.length == 4) continue // keepalive

                    val payload = ByteArray(packet.length - 4)
                    System.arraycopy(buffer, 4, payload, 0, payload.size)
                    onPacketReceived(payload)
                } catch (_: SocketException) {
                    if (!isRunning) break
                } catch (e: Exception) {
                    if (isRunning) Log.w("WebRtcUdpRelay", "RX error: ${e.message}")
                }
            }
        }, "ProxiTap-RtcUdpRx").apply { start() }

        txThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            var outBuf = ByteArray(2048)
            while (isRunning) {
                try {
                    val payload = txQueue.take()
                    if (!isRunning) break
                    val target = targetAddress ?: continue
                    val totalLen = payload.size + 4
                    if (outBuf.size < totalLen) {
                        outBuf = ByteArray(totalLen)
                    }
                    val token = authToken
                    outBuf[0] = ((token ushr 24) and 0xFF).toByte()
                    outBuf[1] = ((token ushr 16) and 0xFF).toByte()
                    outBuf[2] = ((token ushr 8) and 0xFF).toByte()
                    outBuf[3] = (token and 0xFF).toByte()
                    System.arraycopy(payload, 0, outBuf, 4, payload.size)
                    socket?.send(DatagramPacket(outBuf, totalLen, target, remotePort))
                } catch (_: InterruptedException) {
                    break
                } catch (_: SocketException) {
                    if (!isRunning) break
                } catch (e: Exception) {
                    if (isRunning) Log.w("WebRtcUdpRelay", "TX error: ${e.message}")
                }
            }
        }, "ProxiTap-RtcUdpTx").apply { start() }

        keepAliveThread = Thread({
            while (isRunning) {
                sendKeepAlive()
                try {
                    Thread.sleep(300L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "ProxiTap-RtcUdpKA").apply { start() }
    }

    fun sendPacket(payload: ByteArray) {
        if (!isRunning) return
        if (!txQueue.offer(payload)) {
            txQueue.poll()
            txQueue.offer(payload)
        }
    }

    fun stop() {
        isRunning = false
        udpConfirmed = false
        targetAddress = null
        txQueue.clear()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        rxThread?.interrupt()
        txThread?.interrupt()
        keepAliveThread?.interrupt()
        rxThread = null
        txThread = null
        keepAliveThread = null
    }
}

class UdpPacketLossTracker(
    private val windowSize: Int = 100,
    private val seqModulo: Int = DirectUdpAudioStreamer.SEQ_MOD
) {
    private var lastSeqNum = -1
    private var receivedCount = 0
    private var expectedCount = 0

    @Synchronized
    fun trackPacket(seqNum: Int) {
        if (seqNum < 0 || seqNum >= seqModulo) return
        if (lastSeqNum == -1) {
            lastSeqNum = seqNum
            receivedCount = 1
            expectedCount = 1
            return
        }

        val expectedNext = (lastSeqNum + 1) % seqModulo
        var diff = seqNum - expectedNext
        if (diff < -(seqModulo / 2)) diff += seqModulo
        if (diff > (seqModulo / 2)) diff -= seqModulo

        if (seqNum < 25 && lastSeqNum in 30 until (seqModulo - 100)) {
            // Stream restart
            lastSeqNum = seqNum
            expectedCount += 1
            receivedCount += 1
        } else if (diff >= 0) {
            expectedCount += 1 + diff
            receivedCount += 1
            lastSeqNum = seqNum
        } else {
            receivedCount += 1
        }

        if (expectedCount > windowSize) {
            expectedCount /= 2
            receivedCount /= 2
        }
    }

    @Synchronized
    fun getLossRate(): Float {
        if (expectedCount <= 0) return 0f
        val lost = expectedCount - receivedCount
        if (lost <= 0) return 0f
        return ((lost.toFloat() / expectedCount) * 100f).coerceIn(0f, 100f)
    }

    @Synchronized
    fun reset() {
        lastSeqNum = -1
        receivedCount = 0
        expectedCount = 0
    }
}
