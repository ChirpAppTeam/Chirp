package cn.youzifeile.chirp.ui

import android.content.ClipDescription
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test

class ReferenceActionsTest {
    @Test fun explicitPasteOnlyDisplaysAnEntireValidSiteLink() {
        val code = "chirp://connect?v=6&origin=https://fixture.test&sid=${"A".repeat(43)}&root=${"A".repeat(64)}"
        assertEquals(code, pastedSiteCode("  $code\n"))
        for (value in listOf(null, "", "some other text", "https://fixture.test", "chirp://pair?v=6",
            code.replace("v=6", "v=9"), "$code&v=6", code + " ".repeat(4096))) assertNull(pastedSiteCode(value))
    }

    @Test fun referencesGoToTheSystemChooserAsOnlyPlainText() {
        for (value in listOf("d2".repeat(32), "c1".repeat(48))) {
            val chooser = shareReference(value)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val payload = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, payload.action)
            assertEquals("text/plain", payload.type)
            assertEquals(setOf(Intent.EXTRA_TEXT), payload.extras?.keySet())
            assertEquals(value, payload.getStringExtra(Intent.EXTRA_TEXT))
            assertNull(payload.data)
            assertEquals(0, payload.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        for (invalid in listOf("chirp://pair?v=6", "https://example.test", "0".repeat(63), "z".repeat(96))) {
            assertThrows(IllegalArgumentException::class.java) { shareReference(invalid) }
        }
    }

    @Test fun aSecondCopyOfTheSameIdIsMarkedSensitiveAndDistinctWithoutTouchingTheSystemClipboard() {
        val id = "e4".repeat(32)
        val clip = referenceClip("Device", id)
        assertEquals(1, clip.itemCount)
        assertEquals(id, clip.getItemAt(0).text)
        assertTrue(clip.description.hasMimeType("text/plain"))
        val first = checkNotNull(clip.description.extras)
        assertTrue(first.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        val marker = first.keySet().single { it != ClipDescription.EXTRA_IS_SENSITIVE }
        val second = checkNotNull(referenceClip("Device", id).description.extras)
        assertNotEquals(first.getString(marker), second.getString(marker))
    }
}
