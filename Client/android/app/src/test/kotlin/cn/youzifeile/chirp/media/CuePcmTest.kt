package cn.youzifeile.chirp.media

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CuePcmTest {
    @Test fun speakerGainKeepsTheOriginalPrivateAndLeavesHeadroom() {
        val quiet = shortArrayOf(1100, -1250, 0)
        assertArrayEquals(shortArrayOf(2200, -2500, 0), speakerCueSamples(quiet))
        assertArrayEquals(shortArrayOf(1100, -1250, 0), quiet)
        val peaks = ShortArray(120).also { it[0] = -20000; it[1] = 16000 }
        val boosted = speakerCueSamples(peaks)
        assertEquals(-29000, boosted.min().toInt())
        assertEquals(23200, boosted.max().toInt())
        val loud = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE)
        assertArrayEquals(loud, speakerCueSamples(loud))
    }

    private class Output : CueOutput {
        var fault: CueResult? = null
        var limit = 960
        var zeroWrites = 0
        var afterWrite: () -> Unit = {}
        val received = mutableListOf<Short>()
        override fun failure() = fault
        override var routed = true
        override val played get() = received.size
        override fun write(pcm: ShortArray, offset: Int, count: Int): Int {
            if (zeroWrites-- > 0) return 0
            val accepted = minOf(limit, count)
            repeat(accepted.coerceAtLeast(0)) { received.add(pcm[offset + it]) }
            afterWrite()
            return accepted
        }
    }

    @Test fun knownMutedOrAbsentOutputCannotClaimPlayback() {
        assertEquals(CueResult.Muted, cueOutputFailure(0, muted = false, connected = true))
        assertEquals(CueResult.Muted, cueOutputFailure(1, muted = true, connected = true))
        assertEquals(CueResult.Unavailable, cueOutputFailure(1, muted = false, connected = false))
        assertNull(cueOutputFailure(1, muted = false, connected = true))
    }

    @Test fun resamplesAndTrimsPaddingAfterDownmix() {
        assertArrayEquals(shortArrayOf(1000, 2000, 2000),
            cueSamples(shortArrayOf(1, -1, 3000, 1000), 24000, 2))
        assertThrows(IllegalArgumentException::class.java) { cueSamples(ShortArray(960), CUE_RATE, 1) }
        assertThrows(IllegalArgumentException::class.java) { cueSamples(ShortArray(960001), CUE_RATE, 2) }
    }

    @Test fun partialWritesZerosStallsAndLongRecordingsOnlySignalOnce() = runTest {
        val pcm = ShortArray(4 * CUE_RATE) { if (it == 2 || it == 4 * CUE_RATE - 1) 1001 else 0 }
        val original = pcm.copyOf()
        repeat(2) {
            val out = Output().apply { zeroWrites = 6; limit = 1 }
            val start = testScheduler.currentTime
            var acknowledgements = 0
            val result = streamCue(pcm, out, { testScheduler.currentTime }, Long.MAX_VALUE) {
                assertEquals(start + 12, it)
                assertEquals(3, out.received.size)
                acknowledgements++
                out.limit = 960
            }
            assertEquals(CueResult.Started, result)
            assertEquals(1, acknowledgements)
            assertArrayEquals(original, out.received.toShortArray())
            assertArrayEquals(original, pcm)
        }
    }

    @Test fun emptyUnroutedMutedFailedOrCancelledWritesNeverSignal() = runTest {
        suspend fun feed(output: Output, pcm: ShortArray = shortArrayOf(1234)) =
            streamCue(pcm, output, { testScheduler.currentTime }, Long.MAX_VALUE) { fail("false start") }
        assertEquals(CueResult.Failed, feed(Output(), shortArrayOf()))
        assertEquals(CueResult.Failed, feed(Output(), ShortArray(480)))
        assertEquals(CueResult.Unavailable, feed(Output().apply { routed = false }))
        val acquiredLate = Output().apply {
            limit = 1
            afterWrite = { routed = received.size > 1 }
        }
        assertEquals(CueResult.Failed, feed(acquiredLate, shortArrayOf(1234, 0)))
        assertEquals(CueResult.Failed, feed(Output().apply { limit = -1 }))
        assertEquals(CueResult.Failed, feed(Output().apply { limit = 0 }))
        assertEquals(CueResult.Muted, feed(Output().apply { afterWrite = { fault = CueResult.Muted } }))
        val waiting = launch { feed(Output().apply { limit = 0 }) }
        advanceTimeBy(10)
        waiting.cancelAndJoin()
    }
}
