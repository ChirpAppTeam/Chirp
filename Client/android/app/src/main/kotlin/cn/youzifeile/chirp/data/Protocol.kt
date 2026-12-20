package cn.youzifeile.chirp.data

import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val APPLICATION_PROFILE = "chirp-room-security-v1"
internal const val VOICE_PROFILE = "chirp-voice-tree-v2"
internal val roomIDPattern = Regex("[A-Za-z0-9_-]{1,64}")
internal val entryIDPattern = Regex("[0-9a-f]{64}")
internal val digestPattern = Regex("[0-9a-f]{96}")
private val entropy = SecureRandom()
internal fun randomBytes(size: Int = 32) = ByteArray(size).also(entropy::nextBytes)
internal fun sha384(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-384").digest(b)
internal fun nowSeconds(): Long = System.currentTimeMillis() / 1000
internal fun Long.be(): ByteArray = ByteBuffer.allocate(8).putLong(this).array()
internal fun ByteArray.readLong(): Long {
    verify(size == 8)
    return ByteBuffer.wrap(this).long.also { verify(it >= 0) }
}
internal fun ByteArray.hex(): String = toHexString()
internal fun String.unhex(count: Int = 32): ByteArray {
    verify(length == count * 2 && all { it in '0'..'9' || it in 'a'..'f' })
    return hexToByteArray()
}
internal fun ByteArray.url64(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
internal fun String.from64(size: Int): ByteArray {
    verify(length == (size * 8 + 5) / 6)
    val bytes = try { Base64.getUrlDecoder().decode(this) } catch (_: IllegalArgumentException) { invalid() }
    verify(bytes.size == size && bytes.url64() == this)
    return bytes
}
internal fun String.utf8(): ByteArray = encodeToByteArray(throwOnInvalidSequence = true)
internal fun ByteArray.textUtf8(): String = decodeToString(throwOnInvalidSequence = true)
// Input methods can temporarily expose an unmatched surrogate. Validate text before
// creating protocol bytes, without making extra plaintext copies of passwords or drafts.
internal fun CharSequence.utf8Length(limit: Int): Int {
    if (length > limit) return -1
    var size = 0
    var i = 0
    while (i < length) {
        val ch = this[i++]
        val width = when {
            ch.code < 0x80 -> 1
            ch.code < 0x800 -> 2
            !ch.isSurrogate() -> 3
            ch.isHighSurrogate() && i < length && this[i].isLowSurrogate() -> { i++; 4 }
            else -> return -1
        }
        if (size > limit - width) return -1
        size += width
    }
    return size
}

internal fun Char.bidiControl() = this in "\u061c\u200e\u200f" || this in '\u202a'..'\u202e' || this in '\u2066'..'\u2069'

// Match the Unicode Default_Ignorable_Code_Point test used by Apple labels
// and the site's visible nickname check. Java identifier rules differ.
internal fun visibleLabelScalar(code: Int): Boolean = when (code) {
    0xad, 0x34f, 0x61c, in 0x115f..0x1160, in 0x17b4..0x17b5, in 0x180b..0x180f,
    in 0x200b..0x200f, in 0x202a..0x202e, in 0x2060..0x206f, 0x3164, in 0xfe00..0xfe0f,
    0xfeff, 0xffa0, in 0xfff0..0xfff8, in 0x1bca0..0x1bca3, in 0x1d173..0x1d17a,
    in 0xe0000..0xe0fff -> false
    else -> !Character.isWhitespace(code) && !Character.isSpaceChar(code)
}

internal fun validName(value: String) = value.utf8Length(320) > 0 && value.codePointCount(0, value.length) <= 80 &&
    value.none { it.isISOControl() || it.bidiControl() || it == '\u2028' || it == '\u2029' } &&
    value.codePoints().anyMatch {
        visibleLabelScalar(it) && !Character.isIdentifierIgnorable(it) && it != 0x2800 &&
            // The site's NFKC + full case fold turns combining iota into a letter.
            (it == 0x345 || Character.getType(it) !in Character.NON_SPACING_MARK.toInt()..Character.COMBINING_SPACING_MARK.toInt())
    }

internal data class ClientFailure(val code: String, val leftRoom: String? = null)
internal open class ChirpException(val code: String, val status: Int = 0) : IOException(code)
internal fun Exception.clientFailure(fallback: String = "CLIENT_UNEXPECTED"): ClientFailure = ClientFailure(when (this) {
    is ChirpException -> code
    is javax.net.ssl.SSLException -> "NATIVE_REJECTED"
    is java.net.ProtocolException, is java.nio.charset.CharacterCodingException -> "INVALID_RESPONSE"
    is java.io.InterruptedIOException, is kotlinx.coroutines.TimeoutCancellationException -> "CLIENT_NETWORK_TIMEOUT"
    is java.net.UnknownHostException, is java.net.NoRouteToHostException -> "CLIENT_NETWORK_UNAVAILABLE"
    is IOException -> "CLIENT_NETWORK_FAILURE"
    else -> fallback
})
internal fun invalid(code: String = "INVALID_RESPONSE"): Nothing = throw ChirpException(code)
internal fun verify(valid: Boolean, code: String = "INVALID_RESPONSE") { if (!valid) invalid(code) }

internal fun parseCode(raw: String, purpose: String, keys: Set<String>): Map<String, String> {
    verify(raw.utf8Length(4096) >= 0, "INVALID_CODE")
    try {
        val uri = URI(raw)
        verify(uri.scheme == "chirp" && uri.rawAuthority == purpose && uri.rawPath == "" &&
            uri.rawFragment == null, "INVALID_CODE")
        val parts = uri.rawQuery?.split('&') ?: invalid("INVALID_CODE")
        verify(parts.size == keys.size, "INVALID_CODE")
        fun decode(v: String) = URLDecoder.decode(v.replace("+", "%2B"), "UTF-8")
        return parts.associate {
            verify('=' in it, "INVALID_CODE")
            decode(it.substringBefore('=')) to decode(it.substringAfter('='))
        }.also { verify(it.keys == keys, "INVALID_CODE") }
    } catch (_: java.net.URISyntaxException) { invalid("INVALID_CODE") }
    catch (_: IllegalArgumentException) { invalid("INVALID_CODE") }
}

/** The signed origin is never normalized. Equivalent network endpoints share their pin. */
internal data class Site(val origin: String, val sid: String, val pin: String) {
    val authority: String
    val pinAuthority: String
    val key: String
    // Human verification uses exactly the text following sid= and root= in the admin invitation.
    val invitationID get() = sid.unhex().url64()
    val rootFingerprint get() = pin.unhex(48).url64()
    init {
        verify(origin.startsWith("https://") && origin.length <= 4096, "INVALID_CODE")
        val u = origin.toHttpUrlOrNull() ?: invalid("INVALID_CODE")
        verify(u.isHttps && u.username.isEmpty() && u.password.isEmpty() && u.encodedPath == "/" &&
            u.query == null && u.fragment == null, "INVALID_CODE")
        authority = origin.removePrefix("https://")
        verify(authority.isNotEmpty() && authority.all { it in 'a'..'z' || it in 'A'..'Z' || it in "0123456789.-:[]" } &&
            !authority.endsWith(':') && !u.host.endsWith('.'), "INVALID_CODE")
        // Match the signed host grammar in identity.rs before showing a site
        // for approval. OkHttp also accepts labels starting or ending in '-'.
        if (!authority.startsWith('[')) {
            val host = authority.substringBefore(':')
            verify(host.length <= 253 && host.split('.').all { label ->
                label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
                    label.all { it.isLetterOrDigit() || it == '-' }
            }, "INVALID_CODE")
        }
        pinAuthority = "[${u.host}]:${u.port}"
        // Local account index, pairing, launch and history keys. Never sent on the wire.
        key = sha384(Cbor.encode(listOf(APPLICATION_PROFILE, origin, sid.unhex(), pin.unhex(48)))).hex()
    }
    private fun code(purpose: String, vararg values: Pair<String, String>): String =
        "chirp://$purpose?" + (listOf("sid" to invitationID, "origin" to origin) + values)
            .joinToString("&") { (key, v) -> key + "=" + URLEncoder.encode(v, "UTF-8") }

    fun connectionCode() = code("connect", "v" to "6", "root" to rootFingerprint)

    fun pairingCode(session: ByteArray, hash: ByteArray): String {
        verify(session.size == 32 && hash.size == 48)
        return code("pair", "session" to session.url64(), "hash" to hash.url64())
    }

    fun readPairingCode(raw: String): SasJoin.Pairing {
        val items = parseCode(raw, "pair", setOf("sid", "origin", "session", "hash"))
        verify(items["sid"] == invitationID && items["origin"] == origin, "WRONG_SITE")
        return SasJoin.Pairing(items.getValue("session").from64(32), items.getValue("hash").from64(48))
    }
    companion object {
        fun parse(raw: String): Site {
            val q = parseCode(raw.trim(), "connect", setOf("v", "sid", "origin", "root"))
            verify(q["v"] == "6", "WRONG_PROTOCOL")
            return Site(q.getValue("origin"), q.getValue("sid").from64(32).hex(), q.getValue("root").from64(48).hex())
        }
    }
}
