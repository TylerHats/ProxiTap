package com.tylerhats.proxitap.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityUtilsTest {

    @Test
    fun deriveNanPmk_alwaysReturns32BytesAndVariesWithSalt() {
        val pins = listOf("", "1234", "a".repeat(64), "🔑🛡️测试pin")
        for (pin in pins) {
            val pmk = SecurityUtils.deriveNanPmk(pin, "sess-abc")
            assertEquals("PMK must always be 32 bytes for pin='$pin'", 32, pmk.size)
        }

        val pmkA1 = SecurityUtils.deriveNanPmk("9988", "session-1")
        val pmkA2 = SecurityUtils.deriveNanPmk("9988", "session-1")
        val pmkB = SecurityUtils.deriveNanPmk("9988", "session-2")
        val pmkC = SecurityUtils.deriveNanPmk("9989", "session-1")

        assertArrayEquals(pmkA1, pmkA2)
        assertFalse(pmkA1.contentEquals(pmkB))
        assertFalse(pmkA1.contentEquals(pmkC))
    }

    @Test
    fun hashPin_and_constantTimeEquals_workCorrectly() {
        val h1 = SecurityUtils.hashPin("4321", "sid-1")
        val h2 = SecurityUtils.hashPin("4321", "sid-1")
        val hDiffPin = SecurityUtils.hashPin("4322", "sid-1")
        val hDiffSid = SecurityUtils.hashPin("4321", "sid-2")

        assertEquals(64, h1.length)
        assertTrue(SecurityUtils.constantTimeEquals(h1, h2))
        assertFalse(SecurityUtils.constantTimeEquals(h1, hDiffPin))
        assertFalse(SecurityUtils.constantTimeEquals(h1, hDiffSid))
        assertFalse(SecurityUtils.constantTimeEquals("abc", "abcd"))
    }

    @Test
    fun sanitizeLobbyAndDisplayNames_stripsDelimitersAndControlChars() {
        assertEquals("Chill Room", SecurityUtils.sanitizeLobbyName("  Chill |;Room\n\t "))
        assertEquals("ProxiTap_Lobby", SecurityUtils.sanitizeLobbyName("|||;\u0000"))
        assertEquals(48, SecurityUtils.sanitizeLobbyName("X".repeat(80)).length)

        assertEquals("Tyler Pixel", SecurityUtils.sanitizeDisplayName("  Tyler\r\n Pixel\u0007 "))
        assertEquals("Unknown Device", SecurityUtils.sanitizeDisplayName("\n\t"))
        assertEquals(40, SecurityUtils.sanitizeDisplayName("Y".repeat(60)).length)
    }

    @Test
    fun isValidProxiTapJoinUri_validatesSchemeHostAndPathStrictly() {
        assertTrue(SecurityUtils.isValidProxiTapJoinUri("https://pt.htsth.app/join?mode=nan&service=foo"))
        assertTrue(SecurityUtils.isValidProxiTapJoinUri("HTTPS://PT.HTSTH.APP/join?mode=hotspot"))

        assertFalse(SecurityUtils.isValidProxiTapJoinUri("http://pt.htsth.app/join?mode=nan"))
        assertFalse(SecurityUtils.isValidProxiTapJoinUri("https://evil.com/?next=https://pt.htsth.app/join"))
        assertFalse(SecurityUtils.isValidProxiTapJoinUri("https://pt.htsth.app.evil.com/join"))
        assertFalse(SecurityUtils.isValidProxiTapJoinUri("https://pt.htsth.app/other"))
        assertFalse(SecurityUtils.isValidProxiTapJoinUri("javascript:alert(1)"))
    }

    @Test
    fun extractFirstHttpUrl_handlesCaptionsPunctuationAndRejectsUnsafeSchemes() {
        assertEquals(
            "https://www.tiktok.com/t/ZTR123abc/",
            SecurityUtils.extractFirstHttpUrl("Check out this video! https://www.tiktok.com/t/ZTR123abc/.")
        )
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ?si=test123",
            SecurityUtils.extractFirstHttpUrl("(Watch https://youtu.be/dQw4w9WgXcQ?si=test123)!")
        )
        assertEquals(
            "http://example.com/path",
            SecurityUtils.extractFirstHttpUrl("bad javascript:alert(1) good http://example.com/path")
        )

        assertNull(SecurityUtils.extractFirstHttpUrl(null))
        assertNull(SecurityUtils.extractFirstHttpUrl("   "))
        assertNull(SecurityUtils.extractFirstHttpUrl("tiktok://video/12345 javascript:alert(1) file:///etc/passwd"))
    }
}
