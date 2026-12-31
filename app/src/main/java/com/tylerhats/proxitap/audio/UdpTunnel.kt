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

internal fun parseNumericIp(ipOrKey: String): InetAddress? {
    val clean = ipOrKey.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    if (clean.isEmpty()) return null
    val isIpv4Literal = clean.all { it in '0'..'9' || it == '.' } && clean.count { it == '.' } == 3
    val isIpv6Literal = clean.contains(':') && clean.all {
        it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
    }
    if (!isIpv4Literal && !isIpv6Literal) return null
    return try {
        InetAddress.getByName(clean)
    } catch (_: Exception) {
        null
    }
}

internal fun addrBytesKey(addr: InetAddress): String =
    addr.address.joinToString("") { "%02x".format(it) }

internal fun joinBounded(thread: Thread?, deadlineMs: Long) {
    if (thread == null || thread === Thread.currentThread()) return
    val remaining = deadlineMs - System.currentTimeMillis()
    if (remaining <= 0L) return
    try {
        thread.join(remaining)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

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

    private val lifecycleLock = Any()
    private var rxThread: Thread? = null
    private var txThread: Thread? = null

    fun start(): Boolean {
        synchronized(lifecycleLock) {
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
                        s.receive(packet)
                        val data = packet.data.copyOf(packet.length)
                        onUdpDataReceived(data)
                    } catch (_: SocketException) {
                        if (isRunning && !s.isClosed) Log.w("UdpProxy", "Socket closed/error on port $localListenPort")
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
                val txPacket = DatagramPacket(EMPTY_PACKET, 0, localAddress, 0)
                while (isRunning) {
                    try {
                        val data = txQueue.take()
                        if (!isRunning || s.isClosed) break
                        val target = localTargetPort
                        if (target == null) {
                            if (data.isNotEmpty()) {
                                synchronized(pendingLock) {
                                    while (pendingPackets.size >= 16) pendingPackets.poll()
                                    pendingPackets.offer(data)
                                }
                            }
                            continue
                        }
                        txPacket.address = localAddress
                        txPacket.port = target
                        while (true) {
                            val queued = synchronized(pendingLock) { pendingPackets.poll() } ?: break
                            try {
                                txPacket.setData(queued, 0, queued.size)
                                s.send(txPacket)
                            } catch (_: Exception) {}
                        }
                        if (data.isNotEmpty()) {
                            txPacket.setData(data, 0, data.size)
                            s.send(txPacket)
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: SocketException) {
                        if (!isRunning || s.isClosed) break
                    } catch (e: Exception) {
                        if (isRunning) Log.w("UdpProxy", "Error sending UDP to $localTargetPort: ${e.message}")
                    }
                }
            }, "ProxiTap-UdpProxyTx").apply { start() }

            return true
        }
    }

    fun updateTargetPort(newTargetPort: Int?) {
        localTargetPort = newTargetPort
        if (newTargetPort != null && isRunning) {
            val hasPending = synchronized(pendingLock) { pendingPackets.isNotEmpty() }
            if (hasPending) {
                offerTx(EMPTY_PACKET)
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

    fun resetTarget() {
        localTargetPort = null
        synchronized(pendingLock) { pendingPackets.clear() }
        txQueue.clear()
    }

    fun stop() {
        stopAndAwait(500L)
    }

    fun stopAndAwait(timeoutMs: Long = 1000L) {
        val rx: Thread?
        val tx: Thread?
        synchronized(lifecycleLock) {
            isRunning = false
            synchronized(pendingLock) { pendingPackets.clear() }
            txQueue.clear()
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            rx = rxThread
            tx = txThread
            rxThread = null
            txThread = null
            rx?.interrupt()
            tx?.interrupt()
        }
        val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        joinBounded(rx, deadlineMs)
        joinBounded(tx, deadlineMs)
    }

    private companion object {
        val EMPTY_PACKET = ByteArray(0)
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
    internal class PeerEndpoint(
        val key: String,
        @Volatile var address: InetAddress,
        @Volatile var lastReceivedSeqNum: Int = -1,
        @Volatile var lastRxAudioTimeMs: Long = 0L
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
    private val suppressedAutoPinPeers = ConcurrentHashMap<String, Long>()
    private val txQueue = ArrayBlockingQueue<Pair<ByteArray, InetAddress?>>(16)
    private val lifecycleLock = Any()

    @Volatile
    var onAudioFrameWithSender: ((ByteArray, Int, InetAddress) -> Unit)? = null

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
        suppressedAutoPinPeers.remove(addrBytesKey(address))
        peers.entries.removeIf { (k, ep) ->
            k != peerKey && ep.address.address.contentEquals(address.address)
        }
        peers[peerKey] = PeerEndpoint(peerKey, address)
        Log.d("DirectUdpAudio", "Registered UDP peer [$peerKey] -> ${address.hostAddress}")
        sendKeepAliveTo(address)
    }

    fun addOrUpdatePeerIp(peerKey: String, ipStr: String) {
        try {
            val clean = ipStr.trim().removePrefix("[").removeSuffix("]")
            if (clean.isEmpty() || parseNumericIp(clean) == null) return
            val resolved = InetAddress.getByName(clean)
            suppressedAutoPinPeers.remove(addrBytesKey(resolved))

            val existing = peers[peerKey]
            val existingSameIp = peers.entries.firstOrNull { (k, ep) ->
                k != peerKey && ep.address.address.contentEquals(resolved.address)
            }
            if (existingSameIp != null) {
                peers.remove(existingSameIp.key)
            }

            val baseEndpoint = existing ?: existingSameIp?.value
            val hasScope = clean.contains("%")
            // Preserve a kernel-scoped InetAddress when raw IPv6/IPv4 bytes already match and new string is unscoped
            val addrToStore = if (
                baseEndpoint != null &&
                baseEndpoint.address.address.contentEquals(resolved.address) &&
                !hasScope
            ) {
                baseEndpoint.address
            } else {
                resolved
            }

            val shouldNotify = existing == null ||
                !existing.address.address.contentEquals(addrToStore.address) ||
                (hasScope && existing.address != addrToStore)
            peers[peerKey] = PeerEndpoint(peerKey, addrToStore)
            if (shouldNotify) {
                Log.d("DirectUdpAudio", "Resolved UDP peer [$peerKey] -> $addrToStore")
                sendKeepAliveTo(addrToStore)
            }
        } catch (e: Exception) {
            Log.e("DirectUdpAudio", "Failed to resolve peer IP '$ipStr': ${e.message}")
        }
    }

    fun removePeer(peerKey: String) {
        val now = System.currentTimeMillis()
        peers.remove(peerKey)?.let { removed ->
            suppressedAutoPinPeers[addrBytesKey(removed.address)] = now + AUTO_PIN_SUPPRESS_MS
        }
        val parsed = parseNumericIp(peerKey)
        if (parsed != null) {
            suppressedAutoPinPeers[addrBytesKey(parsed)] = now + AUTO_PIN_SUPPRESS_MS
            val iter = peers.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.address.address.contentEquals(parsed.address)) {
                    suppressedAutoPinPeers[addrBytesKey(entry.value.address)] = now + AUTO_PIN_SUPPRESS_MS
                    iter.remove()
                }
            }
        }
        if (peers.isEmpty()) {
            txQueue.clear()
            lastReceivedSeqNum = -1
            lastRxAudioTimeMs = 0L
            lossTracker.reset()
        }
    }

    fun clearPeers() {
        val now = System.currentTimeMillis()
        peers.values.forEach { ep ->
            suppressedAutoPinPeers[addrBytesKey(ep.address)] = now + AUTO_PIN_SUPPRESS_MS
        }
        peers.clear()
        txQueue.clear()
        lastReceivedSeqNum = -1
        lastRxAudioTimeMs = 0L
        lossTracker.reset()
    }

    internal fun peerCount(): Int = peers.size

    internal fun hasPeer(peerKey: String): Boolean = peers.containsKey(peerKey)

    internal fun resolveAuthorizedPeerEndpoint(
        srcAddr: InetAddress,
        expectedToken: Int,
        rxToken: Int,
        nowMs: Long = System.currentTimeMillis()
    ): PeerEndpoint? {
        if (!isPacketAuthorized(srcAddr, expectedToken, rxToken, requireLinkLocal)) {
            return null
        }
        for (endpoint in peers.values) {
            if (endpoint.address.address.contentEquals(srcAddr.address)) {
                endpoint.address = srcAddr
                return endpoint
            }
        }
        val keyBytes = addrBytesKey(srcAddr)
        val suppressedUntil = suppressedAutoPinPeers[keyBytes] ?: 0L
        if (suppressedUntil > nowMs) {
            return null
        }
        suppressedAutoPinPeers.remove(keyBytes)

        // Allow initial scoped address pin only when token matched and IPv6/IPv4 wasn't learned yet
        if (expectedToken != 0 && peers.isEmpty()) {
            val key = srcAddr.hostAddress?.split('%')?.first() ?: "peer"
            val created = PeerEndpoint(key, srcAddr)
            peers[key] = created
            return created
        }
        return null
    }

    internal fun tryPinOrAcceptIncomingPeer(
        srcAddr: InetAddress,
        expectedToken: Int,
        rxToken: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = resolveAuthorizedPeerEndpoint(srcAddr, expectedToken, rxToken, nowMs) != null

    internal fun computeLostPacketsForEndpoint(
        endpoint: PeerEndpoint,
        seqNum: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Int? {
        val prevSeq = endpoint.lastReceivedSeqNum
        val prevTime = endpoint.lastRxAudioTimeMs
        endpoint.lastRxAudioTimeMs = nowMs

        if (prevSeq == -1 || (nowMs - prevTime) > 600L) {
            endpoint.lastReceivedSeqNum = seqNum
            return 0
        }
        if (seqNum < 25 && prevSeq in 30 until (SEQ_MOD - 100)) {
            endpoint.lastReceivedSeqNum = seqNum
            return 0
        }
        val expectedNext = (prevSeq + 1) % SEQ_MOD
        var diff = seqNum - expectedNext
        if (diff < -(SEQ_MOD / 2)) diff += SEQ_MOD
        if (diff > (SEQ_MOD / 2)) diff -= SEQ_MOD
        if (diff < 0) {
            if (diff > -500) return null
            endpoint.lastReceivedSeqNum = seqNum
            return 0
        }
        endpoint.lastReceivedSeqNum = seqNum
        return diff.coerceIn(0, 5)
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
        synchronized(lifecycleLock) {
            if (isRunning) return
            val bindPort = this@DirectUdpAudioStreamer.localPort
            val s = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 65536
                    sendBufferSize = 65536
                    try {
                        // DSCP EF (46 -> 0xB8) maps traffic onto Wi-Fi WMM Voice (AC_VO)
                        trafficClass = 0xB8
                    } catch (_: Exception) {}
                    bind(InetSocketAddress(bindPort))
                }
            } catch (e: Exception) {
                Log.e("DirectUdpAudio", "Failed to bind UDP socket on port $bindPort", e)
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
                Log.d("DirectUdpAudio", "Listening on UDP port $bindPort (bound=${s.localPort})")

                while (isRunning) {
                    try {
                        packet.length = buffer.size
                        s.receive(packet)
                        if (packet.length < HEADER_BYTES) continue

                        val srcAddr = packet.address ?: continue
                        val expectedToken = authToken
                        val rxToken =
                            ((buffer[0].toInt() and 0xFF) shl 24) or
                                ((buffer[1].toInt() and 0xFF) shl 16) or
                                ((buffer[2].toInt() and 0xFF) shl 8) or
                                (buffer[3].toInt() and 0xFF)
                        val endpoint = resolveAuthorizedPeerEndpoint(srcAddr, expectedToken, rxToken)
                            ?: continue

                        val seqNum = ((buffer[4].toInt() and 0xFF) shl 8) or (buffer[5].toInt() and 0xFF)
                        if (seqNum == KEEPALIVE_SEQ || packet.length == HEADER_BYTES) {
                            continue
                        }

                        lossTracker.trackPacket(seqNum)

                        val lostBefore = computeLostPacketsForEndpoint(endpoint, seqNum) ?: continue

                        val rawAudio = ByteArray(packet.length - HEADER_BYTES)
                        System.arraycopy(buffer, HEADER_BYTES, rawAudio, 0, rawAudio.size)
                        onAudioFrameReceived(rawAudio, lostBefore)
                        onAudioFrameWithSender?.invoke(rawAudio, lostBefore, srcAddr)
                    } catch (_: SocketException) {
                        if (!isRunning || s.isClosed) break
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
                val txPacket = DatagramPacket(packetBuf, 0)
                while (isRunning) {
                    try {
                        val (data, excludeAddr) = txQueue.take()
                        if (!isRunning || s.isClosed) break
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

                        txPacket.setData(packetBuf, 0, totalLen)
                        txPacket.port = remotePort
                        for (endpoint in peers.values) {
                            if (excludeAddr != null && endpoint.address.address.contentEquals(excludeAddr.address)) {
                                continue
                            }
                            try {
                                txPacket.address = endpoint.address
                                s.send(txPacket)
                            } catch (_: Exception) {}
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: SocketException) {
                        if (!isRunning || s.isClosed) break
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
    }

    fun hasActivePeer(): Boolean = peers.isNotEmpty()

    fun sendAudio(data: ByteArray, excludePeerAddress: InetAddress? = null) {
        if (!isRunning || peers.isEmpty()) return
        val item = data to excludePeerAddress
        if (!txQueue.offer(item)) {
            txQueue.poll()
            txQueue.offer(item)
        }
    }

    fun stop() {
        stopAndAwait(500L)
    }

    fun stopAndAwait(timeoutMs: Long = 1000L) {
        val rx: Thread?
        val tx: Thread?
        val ka: Thread?
        synchronized(lifecycleLock) {
            isRunning = false
            peers.clear()
            suppressedAutoPinPeers.clear()
            txQueue.clear()
            lastReceivedSeqNum = -1
            lastRxAudioTimeMs = 0L
            lossTracker.reset()
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            rx = rxThread
            tx = txThread
            ka = keepAliveThread
            rxThread = null
            txThread = null
            keepAliveThread = null
            rx?.interrupt()
            tx?.interrupt()
            ka?.interrupt()
        }
        val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        joinBounded(rx, deadlineMs)
        joinBounded(tx, deadlineMs)
        joinBounded(ka, deadlineMs)
    }

    companion object {
        const val HEADER_BYTES = 6
        const val SEQ_MOD = 65535
        const val KEEPALIVE_SEQ = 0xFFFF
        internal const val AUTO_PIN_SUPPRESS_MS = 5000L

        internal fun isPacketAuthorized(
            srcAddr: InetAddress,
            expectedToken: Int,
            rxToken: Int,
            requireLinkLocal: Boolean
        ): Boolean {
            if (srcAddr.isLoopbackAddress) return false
            if (requireLinkLocal && !srcAddr.isLinkLocalAddress) return false
            if (expectedToken == 0 || rxToken != expectedToken) return false
            return true
        }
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

    data class ProbeResult(
        val sent: Int,
        val received: Int,
        val lossPct: Float,
        val avgRttMs: Double?
    )

    private val lifecycleLock = Any()
    private val suppressedAutoPinPeers = ConcurrentHashMap<String, Long>()
    private val txQueue = ArrayBlockingQueue<ByteArray>(48)
    private var rxThread: Thread? = null
    private var txThread: Thread? = null
    private var keepAliveThread: Thread? = null

    private val probeIdCounter = java.util.concurrent.atomic.AtomicInteger(1)
    @Volatile
    private var activeProbeId: Int = -1
    private val probeRttsMs = java.util.Collections.synchronizedList(mutableListOf<Long>())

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
        suppressedAutoPinPeers.remove(addrBytesKey(address))
        targetAddress = address
        sendKeepAlive()
    }

    fun updatePeerIp(ipStr: String) {
        try {
            val clean = ipStr.trim().removePrefix("[").removeSuffix("]")
            if (clean.isEmpty() || parseNumericIp(clean) == null) return
            val resolved = InetAddress.getByName(clean)
            suppressedAutoPinPeers.remove(addrBytesKey(resolved))
            val existing = targetAddress
            val hasScope = clean.contains("%")
            if (existing == null || !existing.address.contentEquals(resolved.address) || (hasScope && existing != resolved)) {
                targetAddress = resolved
                sendKeepAlive()
            }
        } catch (e: Exception) {
            Log.w("WebRtcUdpRelay", "Failed to resolve peer IP '$ipStr': ${e.message}")
        }
    }

    fun removePeer(ipStr: String) {
        val now = System.currentTimeMillis()
        val parsed = parseNumericIp(ipStr)
        if (parsed != null) {
            suppressedAutoPinPeers[addrBytesKey(parsed)] = now + DirectUdpAudioStreamer.AUTO_PIN_SUPPRESS_MS
        }
        val current = targetAddress
        if (current != null && (parsed == null || current.address.contentEquals(parsed.address))) {
            suppressedAutoPinPeers[addrBytesKey(current)] = now + DirectUdpAudioStreamer.AUTO_PIN_SUPPRESS_MS
            clearPeerState()
        }
    }

    fun clearPeer() {
        targetAddress?.let {
            suppressedAutoPinPeers[addrBytesKey(it)] = System.currentTimeMillis() + DirectUdpAudioStreamer.AUTO_PIN_SUPPRESS_MS
        }
        clearPeerState()
    }

    private fun clearPeerState() {
        targetAddress = null
        udpConfirmed = false
        lastRxTimeMs = 0L
        txQueue.clear()
    }

    internal fun currentTargetAddress(): InetAddress? = targetAddress

    internal fun tryAcceptIncomingPeer(
        srcAddr: InetAddress,
        expectedToken: Int,
        rxToken: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!DirectUdpAudioStreamer.isPacketAuthorized(srcAddr, expectedToken, rxToken, requireLinkLocal)) {
            return false
        }
        val existingTarget = targetAddress
        if (existingTarget == null) {
            val keyBytes = addrBytesKey(srcAddr)
            val suppressedUntil = suppressedAutoPinPeers[keyBytes] ?: 0L
            if (suppressedUntil > nowMs) {
                return false
            }
            suppressedAutoPinPeers.remove(keyBytes)
            targetAddress = srcAddr
            return true
        }
        if (existingTarget.address.contentEquals(srcAddr.address)) {
            targetAddress = srcAddr
            return true
        }
        return false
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
        synchronized(lifecycleLock) {
            if (isRunning) return
            val bindPort = this@WebRtcUdpRelay.localPort
            val s = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 65536
                    sendBufferSize = 65536
                    try {
                        trafficClass = 0xB8 // DSCP EF (AC_VO)
                    } catch (_: Exception) {}
                    bind(InetSocketAddress(bindPort))
                }
            } catch (e: Exception) {
                Log.e("WebRtcUdpRelay", "Failed to bind WebRTC UDP relay on port $bindPort", e)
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
                        s.receive(packet)
                        if (packet.length < 4) continue

                        val srcAddr = packet.address ?: continue
                        val expectedToken = authToken
                        val rxToken =
                            ((buffer[0].toInt() and 0xFF) shl 24) or
                                ((buffer[1].toInt() and 0xFF) shl 16) or
                                ((buffer[2].toInt() and 0xFF) shl 8) or
                                (buffer[3].toInt() and 0xFF)
                        if (!tryAcceptIncomingPeer(srcAddr, expectedToken, rxToken)) {
                            continue
                        }

                        udpConfirmed = true
                        lastRxTimeMs = System.currentTimeMillis()

                        if (packet.length == 4) continue // keepalive

                        // Intercept DTX recovery probe packets (0xFE/0xFD + 'P', disjoint from STUN/DTLS/RTP per RFC 7983)
                        if (packet.length >= 16 && buffer[5] == PROBE_MAGIC_1) {
                            val kind = buffer[4]
                            if (kind == PROBE_REQ_BYTE) {
                                val ack = ByteArray(16)
                                System.arraycopy(buffer, 0, ack, 0, 4)
                                ack[4] = PROBE_ACK_BYTE
                                ack[5] = PROBE_MAGIC_1
                                System.arraycopy(buffer, 6, ack, 6, 10)
                                try {
                                    s.send(DatagramPacket(ack, ack.size, srcAddr, remotePort))
                                } catch (_: Exception) {}
                                continue
                            } else if (kind == PROBE_ACK_BYTE) {
                                val ackId = ((buffer[6].toInt() and 0xFF) shl 8) or (buffer[7].toInt() and 0xFF)
                                if (ackId == activeProbeId) {
                                    var txMs = 0L
                                    for (i in 0 until 8) {
                                        txMs = (txMs shl 8) or (buffer[8 + i].toLong() and 0xFFL)
                                    }
                                    val rtt = (System.currentTimeMillis() - txMs).coerceAtLeast(0L)
                                    probeRttsMs.add(rtt)
                                }
                                continue
                            }
                        }

                        val payload = ByteArray(packet.length - 4)
                        System.arraycopy(buffer, 4, payload, 0, payload.size)
                        onPacketReceived(payload)
                    } catch (_: SocketException) {
                        if (!isRunning || s.isClosed) break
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
                val txPacket = DatagramPacket(outBuf, 0)
                while (isRunning) {
                    try {
                        val payload = txQueue.take()
                        if (!isRunning || s.isClosed) break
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
                        txPacket.setData(outBuf, 0, totalLen)
                        txPacket.address = target
                        txPacket.port = remotePort
                        s.send(txPacket)
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: SocketException) {
                        if (!isRunning || s.isClosed) break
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
    }

    fun sendPacket(payload: ByteArray) {
        if (!isRunning) return
        if (!txQueue.offer(payload)) {
            txQueue.poll()
            txQueue.offer(payload)
        }
    }

    /**
     * Sends a short burst of full-size silent UDP probe packets (default 5 x 320 B) while DTX is
     * silent to measure real link RTT and loss before pulling dynamic Opus bitrate back up.
     */
    fun runRecoveryProbe(
        packetCount: Int = 5,
        payloadBytes: Int = 320,
        intervalMs: Long = 20L,
        waitAfterMs: Long = 160L
    ): ProbeResult? {
        val s = socket ?: return null
        val target = targetAddress ?: return null
        if (!isRunning || !isUdpPathActive || packetCount <= 0) return null

        val probeId = probeIdCounter.getAndIncrement() and 0xFFFF
        probeRttsMs.clear()
        activeProbeId = probeId

        val totalLen = 4 + payloadBytes.coerceAtLeast(16)
        val pktBuf = ByteArray(totalLen)
        val token = authToken
        pktBuf[0] = ((token ushr 24) and 0xFF).toByte()
        pktBuf[1] = ((token ushr 16) and 0xFF).toByte()
        pktBuf[2] = ((token ushr 8) and 0xFF).toByte()
        pktBuf[3] = (token and 0xFF).toByte()
        pktBuf[4] = PROBE_REQ_BYTE
        pktBuf[5] = PROBE_MAGIC_1
        pktBuf[6] = ((probeId ushr 8) and 0xFF).toByte()
        pktBuf[7] = (probeId and 0xFF).toByte()

        val dp = DatagramPacket(pktBuf, pktBuf.size, target, remotePort)
        var sent = 0
        try {
            repeat(packetCount) { idx ->
                if (!isRunning || socket !== s) return@repeat
                val nowMs = System.currentTimeMillis()
                for (i in 0 until 8) {
                    pktBuf[8 + i] = ((nowMs ushr ((7 - i) * 8)) and 0xFFL).toByte()
                }
                try {
                    s.send(dp)
                    sent++
                } catch (_: Exception) {}
                if (idx < packetCount - 1) {
                    try { Thread.sleep(intervalMs) } catch (_: InterruptedException) { return null }
                }
            }
            if (sent == 0) return null
            try { Thread.sleep(waitAfterMs) } catch (_: InterruptedException) { return null }
        } finally {
            activeProbeId = -1
        }

        val rtts = synchronized(probeRttsMs) { probeRttsMs.toList() }
        val received = rtts.size.coerceAtMost(sent)
        val lossPct = ((sent - received).toFloat() / sent.toFloat()) * 100f
        val avgRtt = if (rtts.isNotEmpty()) rtts.average() else null
        return ProbeResult(sent = sent, received = received, lossPct = lossPct, avgRttMs = avgRtt)
    }

    fun stop() {
        stopAndAwait(500L)
    }

    fun stopAndAwait(timeoutMs: Long = 1000L) {
        val rx: Thread?
        val tx: Thread?
        val ka: Thread?
        synchronized(lifecycleLock) {
            isRunning = false
            suppressedAutoPinPeers.clear()
            clearPeerState()
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            rx = rxThread
            tx = txThread
            ka = keepAliveThread
            rxThread = null
            txThread = null
            keepAliveThread = null
            rx?.interrupt()
            tx?.interrupt()
            ka?.interrupt()
        }
        val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        joinBounded(rx, deadlineMs)
        joinBounded(tx, deadlineMs)
        joinBounded(ka, deadlineMs)
    }

    companion object {
        const val PROBE_REQ_BYTE: Byte = 0xFE.toByte()
        const val PROBE_ACK_BYTE: Byte = 0xFD.toByte()
        const val PROBE_MAGIC_1: Byte = 'P'.code.toByte()

        internal fun buildProbePacketForTest(
            token: Int,
            probeId: Int,
            txTimeMs: Long,
            payloadBytes: Int = 320
        ): ByteArray {
            val out = ByteArray(4 + payloadBytes.coerceAtLeast(16))
            out[0] = ((token ushr 24) and 0xFF).toByte()
            out[1] = ((token ushr 16) and 0xFF).toByte()
            out[2] = ((token ushr 8) and 0xFF).toByte()
            out[3] = (token and 0xFF).toByte()
            out[4] = PROBE_REQ_BYTE
            out[5] = PROBE_MAGIC_1
            out[6] = ((probeId ushr 8) and 0xFF).toByte()
            out[7] = (probeId and 0xFF).toByte()
            for (i in 0 until 8) {
                out[8 + i] = ((txTimeMs ushr ((7 - i) * 8)) and 0xFFL).toByte()
            }
            return out
        }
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
