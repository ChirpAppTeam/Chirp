package cn.youzifeile.chirp.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import cn.youzifeile.chirp.R
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BrandMarkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun brandRetainsBlueBackgroundAndGoldBeakInBothThemes() {
        compose.setContent {
            Column {
                for (dark in listOf(false, true)) ChirpTheme(darkTheme = dark) {
                    for (dp in listOf(36, 116)) {
                        Box(Modifier.testTag("gull-$dark-$dp")) { ChirpAppIcon(dp.dp) }
                    }
                }
            }
        }
        for (dark in listOf(false, true)) for (dp in listOf(36, 116)) {
            val tag = "gull-$dark-$dp"
            verifyColor(tag, compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap())
        }
    }

    @Test fun launcherAndPrivacyScreenUseFullColorArtwork() {
        val activity = compose.activity
        val width = (160 * activity.resources.displayMetrics.density).toInt()
        listOf(R.mipmap.ic_chirp_launcher, R.mipmap.ic_chirp_launcher_round, R.drawable.ic_chirp_splash,
            R.drawable.ic_chirp_avatar, R.drawable.chirp_privacy_cover).forEach {
            val image = checkNotNull(activity.getDrawable(it)).toBitmap(width, width)
            verifyColor(activity.resources.getResourceEntryName(it), image)
        }
    }

    @Test fun taskMarkIncludesTheLockInTheLowerRightCorner() {
        val activity = compose.activity
        val mark = checkNotNull(activity.getDrawable(R.drawable.chirp_locked_mark)).toBitmap(200, 200)
        verifyColor("Task icon", mark)
        val badge = IntArray(48 * 48)
        mark.getPixels(badge, 0, 48, 134, 134, 48, 48)
        val accent = activity.getColor(R.color.chirp_accent_light)
        val background = badge.count { it == accent }
        val lock = badge.count { it == Color.WHITE }
        assertTrue("Missing lock background ($background pixels)", background > 800)
        assertTrue("Missing white lock ($lock pixels)", lock > 180)
    }

    private fun verifyColor(name: String, bitmap: Bitmap) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        // The smallest mark occupies about a quarter of the privacy cover fixture.
        val gold = pixels.count { Color.alpha(it) > 220 && Color.red(it) > 220 &&
            Color.green(it) in 130..210 && Color.blue(it) < 125 }
        val blue = pixels.count { Color.alpha(it) > 220 && Color.red(it) in 170..224 &&
            Color.green(it) > 205 && Color.blue(it) - Color.red(it) > 18 }
        assertTrue("$name lost the gold beak", gold > pixels.size / 900)
        assertTrue("$name lost the blue background", blue > pixels.size / 25)
    }

    @Test fun theAppShipsBothFullResolutionGullPanoramasAndSwitchesWithTheTheme() {
        val assets = compose.activity.assets
        val day = TidePainting(false)
        val night = TidePainting(true)
        kotlinx.coroutines.runBlocking {
            day.load(assets)
            night.load(assets)
        }
        val images = listOf(day, night).map { checkNotNull(it.image) }
        images.forEach { assertTrue(it.width == 2172 && it.height == 724) }
        fun waterLevel(image: ImageBitmap): Int {
            val bitmap = image.asAndroidBitmap()
            // Night feathers contain long shadows. Compare highlights across both
            // wings with open water rather than testing the shade at one pixel.
            fun patch(x: Int) = IntArray(390 * 245).also {
                bitmap.getPixels(it, 0, 390, x, 210, 390, 245)
            }
            val ocean = patch(900)
            val gull = patch(1280)
            fun highlights(pixels: IntArray) = pixels.count { Color.red(it) > 120 }
            assertTrue("Missing gull against the water", highlights(gull) - highlights(ocean) > gull.size / 25)
            assertTrue("Missing blue water", ocean.count { Color.blue(it) > Color.red(it) } > ocean.size * 9 / 10)
            return ocean.sumOf { Color.green(it) } / ocean.size
        }
        assertTrue("Wrong day/night painting", waterLevel(images.first()) - waterLevel(images.last()) > 50)
    }

    @Test fun roomAndKeyBannersKeepTextReadableOverTheActualPaintings() {
        val samples = listOf(TidePainting(false), TidePainting(true))
        val placements = listOf(TidePlacement.Room, TidePlacement.Keys)
        val ink = mutableMapOf<String, ComposeColor>()
        kotlinx.coroutines.runBlocking {
            samples.forEach { it.load(compose.activity.assets) }
        }
        compose.setContent {
            Column {
                samples.forEachIndexed { index, painting ->
                    CompositionLocalProvider(LocalTidePainting provides painting) {
                        for (placement in placements) {
                            val tag = "$index-$placement"
                            Box(Modifier.width(375.dp).testTag(tag)) {
                                // Measure the finished crop and gradient without glyphs masking the background.
                                TideBanner(placement) {
                                    val color = LocalContentColor.current
                                    SideEffect { ink[tag] = color }
                                }
                            }
                        }
                    }
                }
            }
        }
        for (index in samples.indices) for (placement in placements) {
            val tag = "$index-$placement"
            val image = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            val text = compose.runOnIdle { ink.getValue(tag).luminance() } + .05f
            val width = (image.width * TideTextFraction).toInt()
            val row = IntArray(image.width)
            var minimum = Float.MAX_VALUE
            var highlights = 0
            for (y in 0 until image.height step 3) {
                image.getPixels(row, 0, image.width, 0, y, image.width, 1)
                for (x in 0 until width step 3) {
                    val backdrop = ComposeColor(row[x]).luminance() + .05f
                    minimum = minOf(minimum, maxOf(text, backdrop) / minOf(text, backdrop))
                }
                for (x in width until row.size) if (Color.red(row[x]) > 120) highlights++
            }
            assertTrue("$tag text contrast dropped to $minimum", minimum >= 4.5f)
            assertTrue("$tag lost the gull", highlights > image.width * image.height / 1000)
        }
    }

    @Test fun materialAndWallpaperPalettesKeepTextLegibleAndNeverTintTheBrand() {
        fun checkInk(tag: String, pair: String, ink: ComposeColor, background: ComposeColor) {
            val a = ink.luminance() + .05f
            val b = background.luminance() + .05f
            val ratio = maxOf(a, b) / minOf(a, b)
            assertTrue("$tag $pair contrast $ratio", ratio >= 4.5f)
        }
        compose.setContent {
            Column {
                for (dark in listOf(false, true)) for (dynamic in listOf(false, true)) {
                    ChirpTheme(darkTheme = dark, dynamicColor = dynamic) {
                        val tag = "gull-$dark-$dynamic"
                        with(MaterialTheme.colorScheme) {
                            checkInk(tag, "primary action", onPrimary, primary)
                            checkInk(tag, "link", primary, surface)
                            checkInk(tag, "label", onSurfaceVariant, surface)
                            checkInk(tag, "row", onSurface, surfaceContainerLow)
                            checkInk(tag, "authorization warning", tertiary, surfaceContainerLow)
                            checkInk(tag, "header", onPrimaryContainer, primaryContainer)
                            checkInk(tag, "control", onSecondaryContainer, secondaryContainer)
                            checkInk(tag, "warning", onTertiaryContainer, tertiaryContainer)
                            checkInk(tag, "room invitation", onTertiaryFixed, tertiaryFixedDim)
                            checkInk(tag, "account detail", onSurfaceVariant, primaryContainer)
                            checkInk(tag, "speaking member", onSurfaceVariant, secondaryContainer)
                            checkInk(tag, "active room action", primary, primaryContainer)
                            checkInk(tag, "selected route", primary, secondaryContainer)
                            checkInk(tag, "warning action", primary, tertiaryContainer)
                            checkInk(tag, "dialog text", onSurfaceVariant, surfaceContainerHigh)
                            checkInk(tag, "dialog action", primary, surfaceContainerHigh)
                            checkInk(tag, "dialog error", error, surfaceContainerHigh)
                            checkInk(tag, "error", onErrorContainer, errorContainer)
                            checkInk(tag, "leave", onError, error)
                            checkInk(tag, "feedback", inverseOnSurface, inverseSurface)
                        }
                        Box(Modifier.testTag(tag)) { ChirpAppIcon() }
                    }
                }
            }
        }
        for (dark in listOf(false, true)) for (dynamic in listOf(false, true)) {
            val tag = "gull-$dark-$dynamic"
            verifyColor(tag, compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap())
        }
        val activity = compose.activity
        val lightCanvas = ComposeColor(activity.getColor(R.color.chirp_canvas_light))
        val darkCanvas = ComposeColor(activity.getColor(R.color.chirp_canvas_dark))
        val lightBrand = ComposeColor(activity.getColor(R.color.chirp_accent_light))
        val darkBrand = ComposeColor(activity.getColor(R.color.chirp_accent_dark))
        for (dark in listOf(false, true)) for (contrast in listOf(0f, 0.5f, 1f)) {
            val scheme = chirpColors(
                dark = dark,
                canvas = if (dark) darkCanvas else lightCanvas,
                brand = if (dark) darkBrand else lightBrand,
                contrast = contrast,
                dynamic = null,
            )
            val tag = "contrast-$dark-$contrast"
            with(scheme) {
                checkInk(tag, "primary action", onPrimary, primary)
                checkInk(tag, "link", primary, surface)
                checkInk(tag, "label", onSurfaceVariant, surface)
                checkInk(tag, "row", onSurface, surfaceContainerLow)
                checkInk(tag, "authorization warning", tertiary, surfaceContainerLow)
                checkInk(tag, "header", onPrimaryContainer, primaryContainer)
                checkInk(tag, "warning", onTertiaryContainer, tertiaryContainer)
                checkInk(tag, "room invitation", onTertiaryFixed, tertiaryFixedDim)
                checkInk(tag, "error", onErrorContainer, errorContainer)
                checkInk(tag, "leave", onError, error)
            }
        }
    }
}
