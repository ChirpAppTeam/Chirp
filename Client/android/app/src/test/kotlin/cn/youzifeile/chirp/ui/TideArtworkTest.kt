package cn.youzifeile.chirp.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class TideArtworkTest {
    @Test fun bothWingtipsFitAndStayOutsideTitleAndFooter() {
        val cases = mapOf(
            TidePlacement.Welcome to listOf(411 to 420, 411 to 320, 411 to 168),
            TidePlacement.Room to listOf(379 to 132, 375 to 160, 375 to 210),
            TidePlacement.Keys to listOf(371 to 108, 371 to 136),
        )
        for ((placement, sizes) in cases) for ((w, h) in sizes) {
            val frame = placement.frame(w.toFloat(), h.toFloat())
            val welcome = placement == TidePlacement.Welcome
            assertTrue(frame.left <= 0 && frame.top <= 0 && frame.right >= w && frame.bottom >= h)
            // Observed tips on the shared 2172 by 724 paintings. Allow a small margin.
            assertTrue(frame.left + frame.width * .593f > (if (welcome) .04f else .58f) * w)
            assertTrue(frame.left + frame.width * .768f < w * .98f)
            assertTrue(frame.top + frame.height * .29f > 0)
            assertTrue(frame.top + frame.height * .64f < h - (if (welcome) 32 else 0))
        }
    }
}
