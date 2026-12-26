package com.dasong.rokidbus.plugin.xiaomi

import com.dasong.rokidbus.plugin.xiaomi.CommandEnvelope.quote
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * The shared vector lives in xiaomi-doorbell/apps-script/test/vector.json; the Node harness
 * checks the same secret / payload / sig / envelope against Code.gs, and openssl agrees:
 * `printf %s "$payload" | openssl dgst -sha256 -hmac "$secret"`.
 */
class CommandEnvelopeTest {
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8" // bytes 0..31, NOT a real secret
    private val text = "提醒我下午三點打電話給\"會計師\"\n帶 C:\\護照 🙂"
    private val payload =
        """{"id":"3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03","device_id":"my-rokid-phone","text":"提醒我下午三點打電話給\"會計師\"\n帶 C:\\護照 🙂","created_at":"2026-12-20T11:43:30+08:00","source":"rokid-xiaomi-plugin","plugin_version":"0.2.0"}"""
    private val sig = "1f6dc60f432eb9fa7500d2a8e7504bbd8410bb347cc03ce0b018bcdcd79563ee"
    private val envelope =
        """{"payload":"{\"id\":\"3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03\",\"device_id\":\"my-rokid-phone\",\"text\":\"提醒我下午三點打電話給\\\"會計師\\\"\\n帶 C:\\\\護照 🙂\",\"created_at\":\"2026-12-20T11:43:30+08:00\",\"source\":\"rokid-xiaomi-plugin\",\"plugin_version\":\"0.2.0\"}","sig":"1f6dc60f432eb9fa7500d2a8e7504bbd8410bb347cc03ce0b018bcdcd79563ee"}"""

    @Test
    fun sharedVectorPayloadSignatureAndEnvelope() {
        val built = CommandEnvelope.build(
            text = text,
            secret = secret,
            now = Instant.parse("2026-12-20T03:43:30.789Z"),
            pluginVersion = "0.2.0",
            id = UUID.fromString("3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03"),
        )
        assertEquals(payload, CommandEnvelope.payload("3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03", text, "2026-12-20T11:43:30+08:00", "0.2.0"))
        assertEquals(sig, CommandEnvelope.sign(secret, payload))
        assertEquals(envelope, built.body)
        assertEquals("3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03", built.id)
        assertEquals("2026-12-20T11:43:30+08:00", built.createdAt)
    }

    @Test
    fun envelopeRoundTripsThroughAJsonParser() {
        val parsed = JSONObject(envelope)
        assertEquals(payload, parsed.getString("payload"))
        assertEquals(sig, parsed.getString("sig"))
        val command = JSONObject(parsed.getString("payload"))
        assertEquals(text, command.getString("text"))
        assertEquals(setOf("id", "device_id", "text", "created_at", "source", "plugin_version"), command.keys().asSequence().toSet())
    }

    @Test
    fun signatureIsLowercaseHexAndKeyedOnTheBase64urlText() {
        assertTrue(Regex("^[0-9a-f]{64}$").matches(CommandEnvelope.sign(secret, "x")))
        assertNotEquals(CommandEnvelope.sign(secret, payload), CommandEnvelope.sign(secret + "A", payload))
        assertNotEquals(CommandEnvelope.sign(secret, payload), CommandEnvelope.sign(secret, "$payload "))
    }

    @Test
    fun quotingMatchesJsonStringify() {
        fun q(s: String) = StringBuilder().apply { quote(s) }.toString()
        // Expected values are what ECMAScript JSON.stringify produces.
        assertEquals("\"a\\\"b\\\\c\"", q("a\"b\\c"))
        assertEquals("\"\\b\\f\\n\\r\\t\\u0001\\u001f\"", q("\b\u000c\n\r\t\u0001\u001f"))
        assertEquals("\"/ \u2028 \u007f 中\"", q("/ \u2028 \u007f 中"))
        assertEquals("\"\uD83D\uDE42\"", q("\uD83D\uDE42"))
        assertEquals("\"\\ud83d x \\ude42\"", q("\uD83D x \uDE42"))
    }

    @Test
    fun limitCountsCodePointsNotUtf16Units() {
        assertEquals(3, CommandEnvelope.codePoints("a中🙂"))
        assertTrue(CommandEnvelope.withinLimit("🙂".repeat(1_000))) // 2,000 UTF-16 units
        assertFalse(CommandEnvelope.withinLimit("字".repeat(1_001)))
        assertTrue(CommandEnvelope.withinLimit("字".repeat(1_000)))
    }

    @Test
    fun newSecretIs32BytesOfBase64url() {
        val a = CommandEnvelope.newSecret()
        val b = CommandEnvelope.newSecret(SecureRandom())
        assertTrue(CommandEnvelope.looksLikeSecret(a))
        assertEquals(43, a.length)
        assertEquals(32, Base64.getUrlDecoder().decode(a).size)
        assertNotEquals(a, b)
        assertFalse(CommandEnvelope.looksLikeSecret("$a="))
    }
}
