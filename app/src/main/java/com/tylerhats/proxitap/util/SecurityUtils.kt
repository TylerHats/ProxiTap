package com.tylerhats.proxitap.util

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Cryptographic and input-sanitization helpers used across networking, signaling, and QR flows.
 */
object SecurityUtils {

    private const val PMK_ITERATIONS = 10_000
    private const val PMK_KEY_LENGTH_BITS = 256
    private const val MAX_LOBBY_NAME_LEN = 48
    private const val MAX_DISPLAY_NAME_LEN = 40

    /**
     * Derives a 32-byte Pairwise Master Key (PMK) for Wi-Fi Aware data paths using PBKDF2-HMAC-SHA256.
     */
    fun deriveNanPmk(pin: String, sessionId: String): ByteArray {
        val salt = "ProxiTap-NAN-PMK:$sessionId".toByteArray(StandardCharsets.UTF_8)
        val spec = PBEKeySpec(pin.toCharArray(), salt, PMK_ITERATIONS, PMK_KEY_LENGTH_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Computes a SHA-256 hex digest binding a lobby PIN to a specific session ID for signaling JOIN auth.
     */
    fun hashPin(pin: String, sessionId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest("$sessionId:$pin".toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Constant-time string comparison to avoid timing side channels on PIN or token checks.
     */
    fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.toByteArray(StandardCharsets.UTF_8)
        val bBytes = b.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(aBytes, bBytes)
    }

    /**
     * Strips protocol delimiters (`|`, `;`) and control characters from lobby names.
     */
    fun sanitizeLobbyName(raw: String): String {
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch != '|' && ch != ';' && !ch.isISOControl()) {
                    append(ch)
                }
            }
        }.trim()
        return cleaned.take(MAX_LOBBY_NAME_LEN).ifEmpty { "ProxiTap_Lobby" }
    }

    /**
     * Strips control characters from participant display names and enforces a bounded length.
     */
    fun sanitizeDisplayName(raw: String): String {
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (!ch.isISOControl()) {
                    append(ch)
                }
            }
        }.trim()
        return cleaned.take(MAX_DISPLAY_NAME_LEN).ifEmpty { "Unknown Device" }
    }

    private val HTTP_URL_REGEX = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

    /**
     * Extracts the first valid `http://` or `https://` URL from shared caption text
     * (e.g., TikTok/YouTube/SoundCloud share intents), stripping trailing punctuation.
     */
    fun extractFirstHttpUrl(sharedText: String?): String? {
        if (sharedText.isNullOrBlank()) return null
        val matches = HTTP_URL_REGEX.findAll(sharedText)
        for (m in matches) {
            var candidate = m.value.trimEnd('.', ',', ';', ')', ']', '!', '?', '"', '\'')
            val parsed = try {
                URI(candidate)
            } catch (_: Exception) {
                null
            } ?: continue
            val schemeValid = parsed.scheme.equals("http", ignoreCase = true) ||
                parsed.scheme.equals("https", ignoreCase = true)
            if (schemeValid && !parsed.host.isNullOrBlank()) {
                return candidate
            }
        }
        return null
    }

    /**
     * Strictly validates that a scanned QR payload is an HTTPS ProxiTap join deep link.
     */
    fun isValidProxiTapJoinUri(rawUrl: String): Boolean {
        return try {
            val uri = URI(rawUrl.trim())
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals("pt.htsth.app", ignoreCase = true) &&
                uri.path == "/join"
        } catch (_: Exception) {
            false
        }
    }
}
