package cn.youzifeile.chirp.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun adaptiveLayersKeepTheGullWithinTheLauncherMask() {
        val icon = context.getDrawable(context.applicationInfo.icon) as AdaptiveIconDrawable
        val mono = requireNotNull(icon.monochrome)
        for (layer in listOf(icon.foreground, mono)) {
            val bitmap = createBitmap(432, 432)
            layer.setBounds(0, 0, 432, 432)
            layer.draw(Canvas(bitmap))
            fun visibleNear(cx: Int, cy: Int) = (cx - 10..cx + 10).any { x ->
                (cy - 10..cy + 10).any { y ->
                    (x - 216) * (x - 216) + (y - 216) * (y - 216) <= 132 * 132 &&
                        Color.alpha(bitmap.getPixel(x, y)) >= 128
                }
            }
            // 108 dp canvas at 4x. The body bleeds into the mask by design.
            assertTrue("Beak missing", visibleNear(336, 214))
            assertTrue("Forehead missing", visibleNear(210, 135))
            assertTrue("Neck missing", visibleNear(192, 237))
            assertFalse("Top margin filled", visibleNear(216, 97))
            bitmap.recycle()
        }
        savePreview(icon, mono)
    }

    private fun savePreview(icon: AdaptiveIconDrawable, mono: Drawable) {
        val folder = File(context.getExternalFilesDir(null), "ui-checks").apply { mkdirs() }
        fun save(name: String, bitmap: Bitmap) {
            File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        // Each 192 px tile shows the central 72 dp of the 108 dp adaptive layers.
        val preview = createBitmap(704, 256)
        val canvas = Canvas(preview)
        fun draw(layer: Drawable) {
            layer.setBounds(-48, -48, 240, 240)
            layer.draw(canvas)
        }
        canvas.drawColor(0xfff4f6f2.toInt())
        for (index in 0..2) {
            canvas.save()
            canvas.translate(32f + index * 224f, 32f)
            val radius = if (index == 0) 96f else 48f
            canvas.clipPath(Path().apply { addRoundRect(0f, 0f, 192f, 192f, radius, radius, Path.Direction.CW) })
            if (index == 2) {
                canvas.drawColor(0xffc6ebd2.toInt())
                mono.mutate().setTint(0xff123721.toInt())
                draw(mono)
            } else {
                draw(icon.background)
                draw(icon.foreground)
            }
            canvas.restore()
        }
        save("launcher-preview.png", preview)
        save("launcher-system.png", icon.toBitmap(256, 256))
    }
}
