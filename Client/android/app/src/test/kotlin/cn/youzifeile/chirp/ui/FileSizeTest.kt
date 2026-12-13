package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.CACHE_LIMIT
import cn.youzifeile.chirp.data.FILE_LIMIT
import cn.youzifeile.chirp.data.IMAGE_LIMIT
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class FileSizeTest {
    @Test fun policyLimitsAndAdjacentBytesAreDistinct() {
        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.US)) {
            for ((bytes, label) in listOf(IMAGE_LIMIT to "20 MiB", FILE_LIMIT to "100 MiB", CACHE_LIMIT to "512 MiB")) {
                assertEquals(label, formatFileSize(bytes, locale))
                assertEquals("> $label", formatFileSize(bytes + 1, locale))
                assertEquals("< $label", formatFileSize(bytes - 1, locale))
            }
        }
    }

    @Test fun unitsAreBinaryAndRespectLocale() {
        assertEquals("0 B", formatFileSize(0, Locale.US))
        assertEquals("1 KiB", formatFileSize(1024, Locale.US))
        assertEquals("1.75 MiB", formatFileSize(1792L * 1024, Locale.US))
        assertEquals("1,75 MiB", formatFileSize(1792L * 1024, Locale.FRANCE))
        assertEquals("1 GiB", formatFileSize(1024L * 1024 * 1024, Locale.US))
    }
}
