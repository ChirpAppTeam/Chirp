package cn.youzifeile.chirp.data

import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun textLimitsMatchWireBytesWithoutAcceptingMalformedInput() {
        for (value in listOf("", "a", "á", "天", "🐦", "中文🪶 9\n", "は\u3099")) {
            val expected = value.utf8().size
            assertEquals(expected, value.utf8Length(expected))
            if (expected > 0) assertEquals(-1, value.utf8Length(expected - 1))
        }
        assertTrue(validName("🍊".repeat(80)))
        for (value in listOf("\ud800", "a\udc00", "\u2800", "\u0300", "\u202etxt", "\u200d", "\u3164", "\uffa0",
            "\ufff0", "\u17b4\u17b5", "🪶".repeat(81))) {
            assertFalse(validName(value))
        }
    }

    private fun connect(site: Site) = site.connectionCode()

    @Test fun connectAndPairingCodesBindEveryFieldAndPurpose() {
        val code = connect(fixture)
        assertEquals(fixture, Site.parse(code))
        assertTrue(code.contains("root=" + fixture.rootFingerprint))
        assertTrue(code.contains("sid=" + fixture.invitationID))
        assertEquals(64, fixture.rootFingerprint.length)
        assertEquals(43, fixture.invitationID.length)
        assertEquals(fixture.copy(origin = "https://[::1]:8443"),
            Site.parse(connect(fixture.copy(origin = "https://[::1]:8443"))))
        val pair = fixture.pairingCode(alice.id.unhex(), bob.fingerprint.unhex(48))
        assertEquals(alice.id, fixture.readPairingCode(pair).id.hex())
        rejects("WRONG_SITE") { fixture.copy(sid = hexId(2)).readPairingCode(pair) }
        rejects("INVALID_CODE") { fixture.readPairingCode(pair.replace("pair?", "verify?")) }
        for (invalid in listOf(pair, "$code#fragment", "$code&v=6", "$code&x=1", code.replace("connect?", "connect/?"),
            code.replace("v=6", "sid=6"), code.replace("origin", "orig%00in"), code.replace("v=6", "v=%"))) {
            rejects("INVALID_CODE") { Site.parse(invalid) }
        }
        rejects("WRONG_PROTOCOL") { Site.parse(code.replace("v=6", "v=600")) }
        rejects { "AB".from64(1) }
        rejects { "AA==".from64(1) }
        rejects { "A0".unhex(1) }
    }

    @Test fun signedOriginIsExactButTheSameEndpointUsesOnePin() {
        val a = fixture.copy(origin = "https://Fixture.TEST")
        assertNotEquals(a.key, fixture.key)
        assertEquals(a.pinAuthority, fixture.pinAuthority)
        assertEquals(a.pinAuthority, fixture.copy(origin = "https://fixture.test:00443").pinAuthority)
        assertEquals(fixture.copy(origin = "https://[::1]").pinAuthority,
            fixture.copy(origin = "https://[0:0:0:0:0:0:0:1]:443").pinAuthority)
        for (origin in listOf("http://fixture.test", "https://user@fixture.test", "https://fixture.test/",
            "https://fixture.test:0", "https://fixture.test:65536", "https://fixture.test\\other", "https://fixture.test.",
            "https://-fixture.test", "https://fixture-.test", "https://.fixture", "https://fixture..test",
            "https://[::1]extra", "https://[::1%25zone]", "https://" + "x".repeat(64) + ".test",
            "https://" + ("x".repeat(63) + ".").repeat(3) + "x".repeat(62),
            "https://fixture.test/path", "https://fixture.test:443?", "https://fixture.test/#x", "https://fixture.test:")) {
            rejects("INVALID_CODE") { fixture.copy(origin = origin) }
        }
    }

    @Test fun deterministicMapKeysAndFullPrecisionIntegersSurviveSplitReads() {
        val values = listOf(0L, 23, 24, 255, 256, 65535, 65536, 0xffff_ffffL, 0x100000000L, 9007199254740993L, Long.MAX_VALUE)
        val expected = fields("long_key" to listOf(true, false, null, "松雀🐦"), "a" to values)
        val bytes = Cbor.encode(expected)
        assertEquals("a26161", bytes.take(3).toByteArray().hex())
        val input = object : ByteArrayInputStream(bytes + Cbor.encode(22L)) {
            override fun read(buf: ByteArray, off: Int, len: Int) = super.read(buf, off, minOf(1, len))
        }
        assertEquals(expected, Cbor.read(input))
        assertEquals(22L, Cbor.read(input))
        assertEquals(-1, input.read())
    }

    @Test fun refusesTruncationAmbiguousEncodingsAndOversizedShapes() {
        val canonical = Cbor.encode(fields("key" to randomBytes(128)))
        for (length in 0 until canonical.size) {
            rejects { Cbor.decode(canonical.copyOf(length)) }
        }
        for (wire in listOf("1801", "1900ff", "1a0000fffe", "1b00000000ffffffff", "1b8000000000000000",
            "ff", "fa00000000", "21", "9f01ff", "bf00ff", "a10001", "a2616101616102", "a2616201616102",
            "61ff", "f6f6", "818181818181818181818181818181818100", "9a7fffffff", "5a7fffffff")) {
            rejects { Cbor.decode(wire.hexToByteArray()) }
        }
        rejects { Cbor.encode(ByteArray(Cbor.LIMIT)) }
        rejects { Cbor.encode((0..32).associate { it.toString() to 0 }) }
    }

    @Test fun onlyInterruptedStreamsAreEligibleForNetworkRecovery() {
        val partial = byteArrayOf(0x62, 0x61)
        assertTrue(assertThrows(IOException::class.java) { Cbor.read(partial.inputStream()) }.interruption)
        assertFalse(assertThrows(IOException::class.java) { Cbor.decode(partial) }.interruption)
        rejects { Cbor.read("61ff".hexToByteArray().inputStream()) }
        for (error in listOf(javax.net.ssl.SSLHandshakeException("ignored"), javax.net.ssl.SSLPeerUnverifiedException("ignored"),
            java.net.ProtocolException("ignored"), java.nio.charset.MalformedInputException(1))) {
            assertFalse(error.interruption)
            assertTrue(error.clientFailure().code in setOf("NATIVE_REJECTED", "INVALID_RESPONSE"))
        }
        assertTrue(java.net.SocketTimeoutException().interruption)
        assertTrue(java.net.SocketException().interruption)
    }

    @Test fun transportErrorsDoNotExposeServerText() {
        rejects("CLIENT_HTTP_FAILURE") { Reply(403, "message with account info").checked() }
        rejects("CLIENT_HTTP_FAILURE") { Reply(500, "X".repeat(81)).checked() }
        rejects("DENIED") { Reply(403, "DENIED").checked() }
        for (code in listOf("REUNLOCK_IDLE", "APPLICATION_NOT_RECEIVED", "UNLOCK_CANCELLED",
            "AUTHORIZATION_STALE", "LOGIN_EXPIRED", "INVALID", "RESERVED_NICKNAME", "PROFILE_MISMATCH", "PROFILE_REQUIRED",
            "DIRECTORY_INVALID", "DIRECTORY_LIMIT")) {
            rejects("CLIENT_HTTP_FAILURE") { Reply(403, code).checked() }
        }
        for ((status, code) in listOf(400 to "RESERVED_NICKNAME", 409 to "LOGIN_EXPIRED",
            409 to "PROFILE_REQUIRED", 409 to "PROFILE_MISMATCH", 413 to "DIRECTORY_LIMIT",
            429 to "BUSY", 503 to "BUSY", 503 to "MAINTENANCE", 413 to "ATTACHMENT_QUOTA")) {
            rejects(code) { Reply(status, code).checked() }
        }
        assertEquals("CLIENT_NETWORK_TIMEOUT", java.net.SocketTimeoutException("ignored").clientFailure().code)
        assertEquals("CLIENT_NETWORK_UNAVAILABLE", java.net.UnknownHostException("ignored").clientFailure().code)
    }
}
