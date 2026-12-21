package cn.youzifeile.chirp.ui

import android.content.res.AssetManager
import android.graphics.ImageDecoder
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One shared decode per appearance. The bitmap leaves composition with the theme. */
internal class TidePainting(private val night: Boolean) {
    val sky = Color(if (night) 0xFF102A3D else 0xFFD9EEFA)
    val sea = Color(if (night) 0xFF06253A else 0xFF0A4972)
    val ink = Color(if (night) 0xFFE8F4FC else 0xFF0A324D)
    private val name = if (night) "ChirpTidePanorama-dark.jpg" else "ChirpTidePanorama.jpg"
    private val lock = Mutex()
    var image by mutableStateOf<ImageBitmap?>(null)
        private set

    suspend fun load(assets: AssetManager) = lock.withLock {
        if (image != null) return@withLock
        image = withContext(Dispatchers.IO) {
            try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(assets, "artwork/$name")) { decoder, _, _ ->
                    // A single immutable bitmap is shared by activity and dialog renderers.
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }.asImageBitmap()
            } catch (_: IOException) {
                // The solid background still provides contrast for the text and controls.
                null
            }
        }
    }
}

internal val LocalTidePainting = staticCompositionLocalOf<TidePainting> { error("ChirpTheme required") }

internal enum class TidePlacement {
    Welcome, Room, Keys;

    // The gull is at (0.68, 0.46) in both 3:1 paintings. A centered crop would
    // cut off a wing on the welcome screen and put room titles across the bird.
    fun frame(width: Float, height: Float): IntRect {
        val welcome = this == Welcome
        val h = if (welcome) maxOf(height, width / 2f)
            else maxOf(height, width / 3f, minOf(height / .62f, width * .55f))
        val w = h * 3
        val focus = if (welcome) .54f else .765f
        val x = (width * focus - w * .68f).coerceIn(minOf(0f, width - w), 0f)
        val y = (height * .5f - h * .46f).coerceIn(minOf(0f, height - h), 0f)
        return IntRect(IntOffset(x.roundToInt(), y.roundToInt()), IntSize(w.roundToInt(), h.roundToInt()))
    }
}

@Composable
internal fun TideArtwork(placement: TidePlacement, modifier: Modifier = Modifier) {
    val painting = LocalTidePainting.current
    val assets = LocalContext.current.assets
    LaunchedEffect(painting, assets) { painting.load(assets) }
    val base = if (placement == TidePlacement.Room) painting.sea else painting.sky
    val settle = remember(placement) { Animatable(if (placement == TidePlacement.Welcome) 1.035f else 1f) }
    LaunchedEffect(placement, painting.image != null) {
        if (placement == TidePlacement.Welcome && painting.image != null) {
            settle.animateTo(1f, tween(520, easing = FastOutSlowInEasing))
        }
    }
    Spacer(modifier
        .background(base)
        .graphicsLayer {
            if (placement == TidePlacement.Welcome) {
                scaleX = settle.value
                scaleY = settle.value
            }
        }
        .drawWithCache {
            val frame = placement.frame(size.width, size.height)
            val shade = when (placement) {
                TidePlacement.Welcome -> Brush.verticalGradient(
                    0f to base, .08f to base.copy(alpha = .76f), .22f to base.copy(alpha = .22f),
                    .36f to base.copy(alpha = 0f),
                )
                TidePlacement.Room, TidePlacement.Keys -> Brush.horizontalGradient(
                    0f to base.copy(alpha = .98f), .36f to base.copy(alpha = .91f),
                    .51f to base.copy(alpha = .85f), .58f to base.copy(alpha = .74f),
                    .68f to base.copy(alpha = .16f), .75f to base.copy(alpha = 0f),
                )
            }
            onDrawBehind {
                painting.image?.let { bitmap ->
                    clipRect {
                        drawImage(bitmap, dstOffset = frame.topLeft, dstSize = frame.size, filterQuality = FilterQuality.Low)
                        drawRect(shade)
                    }
                }
            }
        })
}

internal const val TideTextFraction = .58f
internal val TideTextInset = 20.dp

/** Reserve the leading part of the artwork for text. The painting never takes focus or taps. */
@Composable
internal fun TideBanner(placement: TidePlacement, content: @Composable ColumnScope.() -> Unit) {
    val ink = if (placement == TidePlacement.Room) Color.White else LocalTidePainting.current.ink
    Box(Modifier.fillMaxWidth().heightIn(min = if (placement == TidePlacement.Room) 132.dp else 108.dp),
        contentAlignment = Alignment.CenterStart) {
        TideArtwork(placement, Modifier.matchParentSize())
        CompositionLocalProvider(LocalContentColor provides ink) {
            Column(Modifier.fillMaxWidth(TideTextFraction).padding(start = TideTextInset, top = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
        }
    }
}
