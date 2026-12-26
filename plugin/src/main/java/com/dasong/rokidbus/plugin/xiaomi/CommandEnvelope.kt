package com.dasong.rokidbus.plugin.xiaomi

import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The signed body the Apps Script queue accepts :
 * `{"payload":"<the command as an exact JSON string>","sig":"<lowercase hex HMAC-SHA256>"}`.
 *
 * Apps Script cannot read custom request headers, so the signature travels in the body. The
 * server verifies the HMAC over the exact payload bytes, then parses them. Both strings are
 * written here by hand in a fixed field order (not by org.json, whose key order and `/` escaping
 * differ between Android and the JVM), so the bytes are deterministic and the same test vector
 * holds on the phone, in unit tests and in the Apps Script harness.
 *
 * The HMAC key is the secret's base64url text as UTF-8, exactly as the user pastes it into the
 * script property HMAC_SECRET. Neither the secret nor the text is ever logged.
 */
internal object CommandEnvelope {
    /** The plan's limit, counted in Unicode code points on both phone and server. */
    const val MAX_CODE_POINTS = 1_000

    data class Signed(val id: String, val createdAt: String, val body: String)

    fun codePoints(text: String): Int = text.codePointCount(0, text.length)

    fun withinLimit(text: String): Boolean = codePoints(text) <= MAX_CODE_POINTS

    fun build(
        text: String,
        secret: String,
        now: Instant,
        pluginVersion: String,
        id: UUID = UUID.randomUUID(),
    ): Signed {
        val createdAt = QueueCommand.createdAt(now)
        val payload = payload(id.toString(), text, createdAt, pluginVersion)
        return Signed(id.toString(), createdAt, envelope(payload, sign(secret, payload)))
    }

    /** The command, fields in contract order. */
    fun payload(id: String, text: String, createdAt: String, pluginVersion: String): String = buildString {
        append('{')
        field("id", id).append(',')
        field("device_id", QueueCommand.DEVICE_ID).append(',')
        field("text", text).append(',')
        field("created_at", createdAt).append(',')
        field("source", QueueCommand.SOURCE).append(',')
        field("plugin_version", pluginVersion)
        append('}')
    }

    fun envelope(payload: String, sig: String): String = buildString {
        append('{')
        field("payload", payload).append(',')
        field("sig", sig)
        append('}')
    }

    fun sign(secret: String, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            digest.forEach { b ->
                val v = b.toInt() and 0xff
                append(HEX[v ushr 4]).append(HEX[v and 0x0f])
            }
        }
    }

    /** 32 random bytes as unpadded base64url (43 characters). */
    fun newSecret(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(SECRET_BYTES).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).also { bytes.fill(0) }
    }

    fun looksLikeSecret(value: String): Boolean = SECRET_PATTERN.matches(value)

    private fun StringBuilder.field(name: String, value: String): StringBuilder {
        quote(name)
        append(':')
        quote(value)
        return this
    }

    /** JSON string escaping identical to ECMAScript `JSON.stringify` (lowercase \u00xx, lone surrogates escaped). */
    internal fun StringBuilder.quote(value: String) {
        append('"')
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\b' -> append("\\b")
                c == '\u000c' -> append("\\f")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' -> appendUnicodeEscape(c)
                Character.isHighSurrogate(c) && i + 1 < value.length && Character.isLowSurrogate(value[i + 1]) -> {
                    append(c).append(value[i + 1])
                    i++
                }
                Character.isSurrogate(c) -> appendUnicodeEscape(c)
                else -> append(c)
            }
            i++
        }
        append('"')
    }

    private fun StringBuilder.appendUnicodeEscape(c: Char) {
        val v = c.code
        append("\\u")
        for (shift in intArrayOf(12, 8, 4, 0)) append(HEX[(v shr shift) and 0x0f])
    }

    private const val SECRET_BYTES = 32
    private val SECRET_PATTERN = Regex("^[A-Za-z0-9_-]{43}$")
    private val HEX = "0123456789abcdef".toCharArray()
}
