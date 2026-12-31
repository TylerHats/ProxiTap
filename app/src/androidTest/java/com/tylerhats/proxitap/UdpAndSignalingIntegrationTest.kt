package com.tylerhats.proxitap

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tylerhats.proxitap.audio.DirectUdpAudioStreamer
import com.tylerhats.proxitap.audio.UdpProxy
import com.tylerhats.proxitap.audio.WebRtcUdpRelay
import com.tylerhats.proxitap.signaling.ConnectionState
import com.tylerhats.proxitap.signaling.SignalingClient
import com.tylerhats.proxitap.signaling.SignalingServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class UdpAndSignalingIntegrationTest {

    /**
     * Pre-fix M3A Reproducer (expected FAIL before M3A):
     * DirectUdpAudioStreamer.start() shadows `this@DirectUdpAudioStreamer.localPort`
     * with `DatagramSocket.getLocalPort()` (0 before bind), binding an ephemeral port
     * instead of 18085.
     */
    @Test
    fun repro_directUdpAudioStreamer_bindsExactConfiguredLocalPort() {
        val streamer = DirectUdpAudioStreamer(localPort = 18085, remotePort = 18085, authToken = 4242) { _, _ -> }
        try {
            streamer.start()
            val f = DirectUdpAudioStreamer::class.java.getDeclaredField("socket")
            f.isAccessible = true
            val sock = f.get(streamer) as? DatagramSocket
            assertNotNull("Socket should be bound", sock)
            assertEquals("DirectUdpAudioStreamer must bind exact localPort 18085", 18085, sock!!.localPort)
        } finally {
            streamer.stop()
        }
    }

    /**
     * Pre-fix M3A Reproducer (expected FAIL before M3A):
     * WebRtcUdpRelay.start() shadows `this@WebRtcUdpRelay.localPort` with
     * `DatagramSocket.getLocalPort()` (0 before bind), binding an ephemeral port instead of 18086.
     */
    @Test
    fun repro_webRtcUdpRelay_bindsExactConfiguredLocalPort() {
        val relay = WebRtcUdpRelay(localPort = 18086, remotePort = 18086, authToken = 4242) {}
        try {
            relay.start()
            val f = WebRtcUdpRelay::class.java.getDeclaredField("socket")
            f.isAccessible = true
            val sock = f.get(relay) as? DatagramSocket
            assertNotNull("Socket should be bound", sock)
            assertEquals("WebRtcUdpRelay must bind exact localPort 18086", 18086, sock!!.localPort)
        } finally {
            relay.stop()
        }
    }

    @Test
    fun udpProxy_buffersUntilTargetPortAndRelaysLoopback() {
        val receivedOnProxy = CountDownLatch(1)
        val proxy = UdpProxy(targetPort = null) { data ->
            if (data.decodeToString() == "FROM_WEBRTC") {
                receivedOnProxy.countDown()
            }
        }
        val targetSock = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 3000
        }
        val senderSock = DatagramSocket()
        try {
            assertTrue(proxy.start())
            assertTrue(proxy.localListenPort > 0)

            // Queue packet before target port is known
            proxy.sendUdpData("QUEUED_ICE_PKT".encodeToByteArray())
            proxy.updateTargetPort(targetSock.localPort)

            val rxBuf = ByteArray(256)
            val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
            targetSock.receive(rxPkt)
            assertEquals("QUEUED_ICE_PKT", String(rxPkt.data, 0, rxPkt.length))

            // Send from targetSock -> UdpProxy listen port
            val back = "FROM_WEBRTC".encodeToByteArray()
            senderSock.send(DatagramPacket(back, back.size, InetAddress.getByName("127.0.0.1"), proxy.localListenPort))
            assertTrue(receivedOnProxy.await(3, TimeUnit.SECONDS))
        } finally {
            proxy.stop()
            targetSock.close()
            senderSock.close()
        }
    }

    @Test
    fun directUdpStreamer_rapidStopRestartNoException() {
        val streamer = DirectUdpAudioStreamer(localPort = 18087, remotePort = 18087, authToken = 777) { _, _ -> }
        repeat(10) {
            streamer.start()
            streamer.stop()
        }
    }

    @Test
    fun signalingServerAndClient_joinWelcomeWrongPinFullLobbyAndBinaryRelay() = runBlocking {
        val port = 18180
        val srv = SignalingServer().apply {
            hostName = "TestHost"
            maxParticipants = 3
            expectedPin = "4321"
            expectedSessionId = "sess1"
            requireLinkLocalIpv6 = false
        }
        val rxAudioCount = AtomicInteger(0)
        val audioJob = launch(Dispatchers.IO) {
            srv.incomingAudio.collect { rxAudioCount.incrementAndGet() }
        }

        srv.startServer(port)
        val wrongPinClient = SignalingClient("127.0.0.1", port)
        val validClient1 = SignalingClient("127.0.0.1", port)
        val validClient2 = SignalingClient("127.0.0.1", port)
        val fourthClient = SignalingClient("127.0.0.1", port)

        try {
            // 1. Wrong PIN must receive REJECT
            val rejectDeferred = CompletableDeferred<String>()
            val wrongJob = launch(Dispatchers.IO) {
                wrongPinClient.incomingMessages.collect { msg ->
                    if (msg.optString("type") == "REJECT") {
                        rejectDeferred.complete(msg.optString("reason"))
                    }
                }
            }
            wrongPinClient.connect("p-wrong", "WrongPeer", pin = "0000", sessionId = "sess1")
            val rejectReason = withTimeout(8000) { rejectDeferred.await() }
            assertTrue(rejectReason.contains("PIN", ignoreCase = true))
            wrongJob.cancel()
            wrongPinClient.disconnect()

            // 2. Valid PIN receives WELCOME + PARTICIPANTS_UPDATE + Binary Audio
            val welcomeDeferred = CompletableDeferred<Int>()
            val partsDeferred = CompletableDeferred<Int>()
            val validJob = launch(Dispatchers.IO) {
                validClient1.incomingMessages.collect { msg ->
                    when (msg.optString("type")) {
                        "WELCOME" -> welcomeDeferred.complete(msg.optInt("udpAuthToken", 0))
                        "PARTICIPANTS_UPDATE" -> partsDeferred.complete(msg.getJSONArray("participants").length())
                    }
                }
            }
            validClient1.connect("p-valid1", "ValidPeer1", pin = "4321", sessionId = "sess1")
            val token = withTimeout(8000) { welcomeDeferred.await() }
            assertTrue(token != 0)
            assertEquals(2, withTimeout(8000) { partsDeferred.await() })
            assertEquals(ConnectionState.CONNECTED, validClient1.connectionState.value)

            validClient1.sendAudioData(byteArrayOf(0x50, 0x54, 1, 2, 3, 4))
            withTimeout(5000) {
                while (rxAudioCount.get() == 0) kotlinx.coroutines.delay(25)
            }

            // Fill remaining slot with second valid peer
            val w2 = CompletableDeferred<Unit>()
            val j2 = launch(Dispatchers.IO) {
                validClient2.incomingMessages.collect { if (it.optString("type") == "WELCOME") w2.complete(Unit) }
            }
            validClient2.connect("p-valid2", "ValidPeer2", pin = "4321", sessionId = "sess1")
            withTimeout(8000) { w2.await() }

            // 3. Full lobby rejects 4th participant when maxParticipants=3
            val fullDeferred = CompletableDeferred<String>()
            val fullJob = launch(Dispatchers.IO) {
                fourthClient.incomingMessages.collect { msg ->
                    if (msg.optString("type") == "REJECT") {
                        fullDeferred.complete(msg.optString("reason"))
                    }
                }
            }
            fourthClient.connect("p-fourth", "FourthPeer", pin = "4321", sessionId = "sess1")
            val fullReason = withTimeout(8000) { fullDeferred.await() }
            assertTrue(fullReason.contains("full", ignoreCase = true))

            fullJob.cancel()
            j2.cancel()
            validJob.cancel()
        } finally {
            audioJob.cancel()
            wrongPinClient.disconnect()
            validClient1.disconnect()
            validClient2.disconnect()
            fourthClient.disconnect()
            srv.stopServerAndAwait()
        }
    }

    /**
     * Pre-fix M3B Reproducer (expected FAIL before M3B):
     * Sending a malformed text frame throws unguarded JSONException in SignalingServer
     * and kills the WebSocket session before subsequent valid PING receives PONG.
     */
    @Test
    fun repro_signalingServer_survivesMalformedJsonFrame() = runBlocking {
        val port = 18181
        val srv = SignalingServer().apply {
            expectedSessionId = "malformed-test"
            requireLinkLocalIpv6 = false
        }
        srv.startServer(port)

        val client = HttpClient(CIO) {
            install(WebSockets)
        }
        try {
            var gotPong = false
            withTimeout(5000) {
                client.webSocket("ws://127.0.0.1:$port/signaling") {
                    send(Frame.Text("{broken_json"))
                    send(Frame.Text("""{"type":"PING","timestamp":12345}"""))
                    val reply = incoming.receive()
                    if (reply is Frame.Text) {
                        val json = JSONObject(reply.readText())
                        gotPong = json.optString("type") == "PONG" && json.optLong("timestamp") == 12345L
                    }
                }
            }
            assertTrue("SignalingServer should survive malformed JSON and reply PONG", gotPong)
        } finally {
            client.close()
            srv.stopServerAndAwait()
        }
    }

    /**
     * Pre-fix M3B Reproducer (expected FAIL before M3B):
     * SignalingServer._incomingMessages uses replay=16, so a new collector attached
     * after stopServer() / session restart receives stale JOIN/LEAVE messages.
     */
    @Test
    fun repro_signalingServer_noStaleReplayAfterStop() = runBlocking {
        val port = 18182
        val srv = SignalingServer().apply {
            expectedSessionId = "replay-test"
            requireLinkLocalIpv6 = false
        }
        srv.startServer(port)
        val client = SignalingClient("127.0.0.1", port)
        try {
            val welcome = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.IO) {
                srv.incomingMessages.collect { (_, json) ->
                    if (json.optString("type") == "JOIN") welcome.complete(Unit)
                }
            }
            client.connect("p-replay", "ReplayPeer", sessionId = "replay-test")
            withTimeout(4000) { welcome.await() }
            job.cancel()
            client.disconnect()
            srv.stopServerAndAwait()

            // Verify replay cache does not emit stale JOIN to a post-stop collector
            val staleEvent = withTimeoutOrNull(400) {
                srv.incomingMessages.first()
            }
            assertTrue("Expected no stale replayed messages after stopServer(); got $staleEvent", staleEvent == null)
        } finally {
            client.disconnect()
            srv.stopServerAndAwait()
        }
    }

    /**
     * Pre-fix M3B Reproducer (expected FAIL before M3B):
     * With maxParticipants=2, a 3rd peer with a different peerId arriving from the same NAT IP
     * evicts the live authenticated peer instead of receiving REJECT ("Lobby is full").
     */
    @Test
    fun repro_signalingServer_maxParticipants2DoesNotEvictLivePeer() = runBlocking {
        val port = 18183
        val srv = SignalingServer().apply {
            expectedSessionId = "evict-test"
            maxParticipants = 2
            requireLinkLocalIpv6 = false
        }
        srv.startServer(port)
        val p1 = SignalingClient("127.0.0.1", port)
        val p2 = SignalingClient("127.0.0.1", port)
        try {
            val w1 = CompletableDeferred<Unit>()
            val j1 = launch(Dispatchers.IO) {
                p1.incomingMessages.collect { if (it.optString("type") == "WELCOME") w1.complete(Unit) }
            }
            p1.connect("live-peer-1", "Live1", sessionId = "evict-test")
            withTimeout(5000) { w1.await() }

            val r2 = CompletableDeferred<String>()
            val j2 = launch(Dispatchers.IO) {
                p2.incomingMessages.collect {
                    if (it.optString("type") == "REJECT") r2.complete(it.optString("reason"))
                }
            }
            p2.connect("intruder-peer-2", "Intruder2", sessionId = "evict-test")
            val reason = withTimeout(5000) { r2.await() }
            assertTrue("3rd peer should be rejected when 1:1 lobby has live peer: $reason", reason.contains("full", ignoreCase = true))
            assertTrue("Live peer 1 must remain in peerIpAddresses", srv.peerIpAddresses.containsKey("live-peer-1"))
            j1.cancel()
            j2.cancel()
        } finally {
            p1.disconnect()
            p2.disconnect()
            srv.stopServerAndAwait()
        }
    }
}
