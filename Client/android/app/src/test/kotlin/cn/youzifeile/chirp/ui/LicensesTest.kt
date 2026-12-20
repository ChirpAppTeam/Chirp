package cn.youzifeile.chirp.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicensesTest {
    @Test fun paginatesLongNoticesOnLineBoundariesWithoutDroppingText() {
        assertTrue(paginateLicenseText("").isEmpty())
        val short = "Apache License 2.0\nCopyright example"
        assertEquals(listOf(short), paginateLicenseText(short, maxChars = 512))

        val lines = (1..120).joinToString("\n") { "dependency-$it — MIT OR Apache-2.0" }
        val pages = paginateLicenseText(lines, maxChars = 300)
        assertTrue(pages.size > 5)
        assertEquals(lines, pages.joinToString(""))
        pages.dropLast(1).forEach { page ->
            assertTrue(page.length <= 300)
            assertTrue(page.endsWith("\n"))
        }
    }

    @Test fun neverSplitsASurrogatePairAcrossPageBoundary() {
        val emoji = "\uD83D\uDD12" // lock emoji (surrogate pair)
        val repeated = emoji.repeat(180)
        val pages = paginateLicenseText(repeated, maxChars = 257)
        assertEquals(repeated, pages.joinToString(""))
        pages.forEach { page ->
            assertTrue(!Character.isHighSurrogate(page.last()))
            assertTrue(!Character.isLowSurrogate(page.first()))
        }
    }
}
