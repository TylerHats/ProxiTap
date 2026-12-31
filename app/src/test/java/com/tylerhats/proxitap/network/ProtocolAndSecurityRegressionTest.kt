package com.tylerhats.proxitap.network

import com.tylerhats.proxitap.signaling.SignalingServer
import com.tylerhats.proxitap.util.SecurityUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolAndSecurityRegressionTest {

    @Test
    fun nanServiceInfo_and_deepLinkRoundTripCoverAllVariants() {
        val safeName = SecurityUtils.sanitizeLobbyName("Party|Room;\u0007Test")
        assertEquals("PartyRoomTest", safeName)

        val sessionId = "a1b2c3d4"
        val pin = "4920"
        val pmk1 = SecurityUtils.deriveNanPmk(pin, sessionId)
        val pmk2 = SecurityUtils.deriveNanPmk(pin, sessionId)
        val pmkOtherSession = SecurityUtils.deriveNanPmk(pin, "deadbeef")
        assertEquals(32, pmk1.size)
        assertTrue(pmk1.contentEquals(pmk2))
        assertFalse(pmk1.contentEquals(pmkOtherSession))

        val hash1 = SecurityUtils.hashPin(pin, sessionId)
        val hash2 = SecurityUtils.hashPin(pin, sessionId)
        assertTrue(SecurityUtils.constantTimeEquals(hash1, hash2))
        assertNotEquals(hash1, SecurityUtils.hashPin("0000", sessionId))

        // Validate all 3 deep-link variants supported by MainActivity (with URL-encoded service metadata)
        assertTrue(
            SecurityUtils.isValidProxiTapJoinUri(
                "https://pt.htsth.app/join?mode=nan&service=Lobby%7C1%7Ca1b2%7C0%7C0%7C0&pin=1234&media=false&bidi=false&groupVoice=false&protected=true"
            )
        )
        assertTrue(
            SecurityUtils.isValidProxiTapJoinUri(
                "https://pt.htsth.app/join?mode=hotspot&service=SSID&media=true&bidi=true&groupVoice=false&protected=false"
            )
        )
        assertTrue(
            SecurityUtils.isValidProxiTapJoinUri(
                "https://pt.htsth.app/join?mode=nan&service=OpenLobby%7C0%7Cxyz%7C1%7C1%7C1&media=true&bidi=true&groupVoice=true"
            )
        )
        assertFalse(SecurityUtils.isValidProxiTapJoinUri("http://pt.htsth.app/join?mode=nan"))
        assertFalse(SecurityUtils.isValidProxiTapJoinUri("https://evil.example/join?mode=nan"))
    }

    @Test
    fun signalingServer_isRemoteAllowed_matrixEnforcesNanLinkLocalAndRejectsBypass() {
        val cases = listOf(
            Triple("127.0.0.1", true, false),
            Triple("127.0.0.1", false, true), // Note: SignalingServer allows LAN non-link-local when requireLinkLocal=false
            Triple("::1", true, false),
            Triple("[fe80::1%wlan0]", true, false),
            Triple("fe80::1%WLAN0", true, false),
            Triple("fe80::1%aware_data0", true, true),
            Triple("[fe80::abcd:1234%aware_data1]", true, true),
            Triple("10.0.2.2", true, false),
            Triple("10.0.2.2", false, true),
            Triple("192.168.43.1", true, false),
            Triple("192.168.43.1", false, true)
        )
        for ((host, reqLinkLocal, expected) in cases) {
            assertEquals("host=$host req=$reqLinkLocal", expected, SignalingServer.isRemoteAllowed(host, reqLinkLocal))
        }
    }

    @Test
    fun extractFirstHttpUrl_handlesShareIntentCaptionsSafely() {
        assertEquals(
            "https://music.youtube.com/watch?v=abc123",
            SecurityUtils.extractFirstHttpUrl("Check out this track! https://music.youtube.com/watch?v=abc123.")
        )
        assertEquals(
            "http://10.0.2.2:18088/player.html",
            SecurityUtils.extractFirstHttpUrl("Play http://10.0.2.2:18088/player.html, now!")
        )
        assertNull(SecurityUtils.extractFirstHttpUrl("javascript:alert(1) intent://scan/#Intent;end"))
        assertNull(SecurityUtils.extractFirstHttpUrl("   "))
    }
}
