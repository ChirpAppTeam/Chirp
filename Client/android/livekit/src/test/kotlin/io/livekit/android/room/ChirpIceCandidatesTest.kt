package io.livekit.android.room

import livekit.org.webrtc.SessionDescription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChirpIceCandidatesTest {
    private val udp = "candidate:1 1 UDP 123 192.0.2.1 7882 typ host"
    private val tcp = "candidate:2 1 tcp 456 192.0.2.1 7881 typ host tcptype passive"

    @Test
    fun trickleRequiresUdp() {
        assertTrue(isUdpCandidate(udp))
        assertTrue(isUdpCandidate(udp.lowercase()))
        assertFalse(isUdpCandidate(tcp))
        assertFalse(isUdpCandidate("candidate:3 1"))
    }

    @Test
    fun offersAndAnswersKeepUdpAndOtherAttributes() {
        val sdp = "v=0\r\na=$tcp\r\na=$udp\r\na=end-of-candidates\r\n"
        for (type in listOf(SessionDescription.Type.OFFER, SessionDescription.Type.ANSWER)) {
            val filtered = SessionDescription(type, sdp).forChirpAudio()
            assertEquals(type, filtered.type)
            assertEquals("v=0\r\na=$udp\r\na=end-of-candidates\r\n", filtered.description)
        }
    }

    @Test
    fun rejectPartialCandidatesAndDoNotTreatAnExtraLineAsAnExtension() {
        for (bad in listOf("candidate:3 1 udp 1234", "$udp\r\na=$tcp", "$udp\u0000",
            udp.replace(":1 ", ": "), udp.replace("7882", "0"), udp.replace("typ", "unrecognized"),
            udp.replace("7882", "65536"), udp.replace("123 ", "? "))) assertFalse(isUdpCandidate(bad))
    }

    private val audio = "m=audio 9 UDP/TLS/RTP/SAVPF 111 0\r\na=rtpmap:111 opus/48000/2\r\n"

    private fun filtered(sdp: String) = SessionDescription(SessionDescription.Type.ANSWER, sdp).forChirpAudio().description

    @Test
    fun preferShortPacketsOnlyWhenOpusCanBeSentAndNoDurationWasNegotiated() {
        val header = "v=0\r\na=sendrecv\r\n"
        for (direction in listOf("", "a=recvonly\r\n", "a=sendrecv\r\n")) {
            val good = header + audio + direction + "a=fmtp:111 stereo=0; MinPTime=10\r\na=maxptime:40\r\n"
            assertEquals(good + "a=ptime:10\r\n", filtered(good))
            assertEquals(good, SessionDescription(SessionDescription.Type.OFFER, good).forChirpAudio().description)
            assertEquals(filtered(good), filtered(filtered(good)))
        }
        for (attribute in listOf("a=sendonly", "a=inactive", "a=ptime:20", "a=maxptime:9", "a=maxptime:?",
            "a=fmtp:111 minptime=20", "a=fmtp:111 minptime", "a=fmtp:111 MINPTIME = 0")) {
            val sdp = header + audio + attribute + "\r\n"
            assertEquals(sdp, filtered(sdp))
        }
        val inactive = "v=0\r\na=inactive\r\n" + audio
        assertEquals(inactive, filtered(inactive))
        val explicit = "v=0\r\na=ptime:20\r\n" + audio + audio
        assertEquals(explicit, filtered(explicit))
        val mixed = inactive + audio + "a=recvonly\r\n"
        assertEquals(mixed + "a=ptime:10\r\n", filtered(mixed))
    }

    @Test
    fun preserveUnrelatedSectionsAndDropNonUdpEvenWhenWhitespaceVaries() {
        val rejected = audio.replace("audio 9", "audio 0")
        val other = audio.replace("111 0", "0")
        val video = audio.replace("m=audio", "m=video")
        val rest = rejected + other + video
        val result = filtered(audio + "a=$tcp\r\n" + rest)
        assertEquals(audio + "a=ptime:10\r\n" + rest, result)
        assertFalse(isUdpCandidate("candidate:2 1  tcp 1234"))
        assertTrue(isUdpCandidate("candidate:2 1  udp 1234 2001:db8::10 7882 typ srflx raddr :: rport 0"))
        assertFalse(isUdpCandidate("bogus 1 udp 1234"))
    }
}
