package cn.youzifeile.chirp.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class PreparedAvatarTest {
    @Test fun panoramaKeepsCenterDetailAndSavedPngMatchesThePreviewAfterSourceChanges() {
        val width = 4096
        // Keep the short side at the V6 wire size so one-pixel stripes must survive the crop.
        val height = 240
        val start = (width - height) / 2
        val row = IntArray(width) { x -> when {
            x < start -> Color.RED
            x >= start + height -> Color.BLUE
            x % 2 == 0 -> Color.BLACK
            else -> Color.WHITE
        } }
        val original = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) original.setPixels(row, 0, width, 0, y, width, 1)
        val bytes = ByteArrayOutputStream().use { out ->
            assertTrue(original.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        }
        original.recycle()
        val avatar = PreparedAvatar.prepare(bytes)
        bytes.fill(0)
        val saved = BitmapFactory.decodeByteArray(avatar.png, 0, avatar.png.size)
        try {
            assertEquals(240, saved.width)
            assertEquals(240, saved.height)
            for (x in 0 until height) assertEquals(row[start + x], saved.getPixel(x, height / 2))
            assertTrue(saved.sameAs(avatar.preview))
            requireNotNull(PreparedAvatar.decodeStored(avatar.png)).also {
                assertTrue(saved.sameAs(it))
                it.recycle()
            }
        } finally {
            saved.recycle()
            avatar.preview.recycle()
        }
    }

    @Test fun largerPanoramaScalesTheMiddleSquareAndCannotBeStoredUnprocessed() {
        val input = Bitmap.createBitmap(4096, 512, Bitmap.Config.ARGB_8888)
        val row = IntArray(input.width) { x -> when (x) {
            in 1792 until 2048 -> Color.BLACK
            in 2048 until 2304 -> Color.WHITE
            else -> Color.MAGENTA
        } }
        for (y in 0 until input.height) input.setPixels(row, 0, row.size, 0, y, row.size, 1)
        val original = ByteArrayOutputStream().use {
            assertTrue(input.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        }
        input.recycle()
        assertNull(PreparedAvatar.decodeStored(original))
        val avatar = PreparedAvatar.prepare(original)
        try {
            assertEquals(240, avatar.preview.width)
            assertEquals(240, avatar.preview.height)
            assertTrue(avatar.png.size <= 240 * 1024)
            for (x in 2..117) {
                assertEquals(Color.BLACK, avatar.preview.getPixel(x, 120))
                assertEquals(Color.WHITE, avatar.preview.getPixel(239 - x, 120))
            }
        } finally {
            avatar.preview.recycle()
        }
    }
}
