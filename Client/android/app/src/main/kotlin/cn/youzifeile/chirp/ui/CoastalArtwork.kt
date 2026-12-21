package cn.youzifeile.chirp.ui

import android.content.res.AssetManager
import android.graphics.ImageDecoder
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Shared coastal paintings and watercolor gull atlases, aligned with the Windows client. */
internal enum class CoastScene { Beacon, Sail, Moon, Tide }

internal enum class GullPose { Search, Mail, Friends, Music }

internal enum class SettingsGullPose { Microphone, Key, Folder, Journal }

/** Deterministic room-to-scene mapping matching Windows Illustrations.SceneFor. */
internal fun coastSceneFor(roomId: String): CoastScene {
    var seed = 0u
    for (ch in roomId) seed = seed * 31u + ch.code.toUInt()
    return CoastScene.entries[((seed + 3u) % 4u).toInt()]
}

internal class CoastalArtStore {
    private val coastLock = Mutex()
    private val gullsLock = Mutex()
    private val settingsLock = Mutex()

    var coast by mutableStateOf<ImageBitmap?>(null)
        private set
    var gulls by mutableStateOf<ImageBitmap?>(null)
        private set
    var settingsGulls by mutableStateOf<ImageBitmap?>(null)
        private set

    suspend fun loadCoast(assets: AssetManager) = coastLock.withLock {
        if (coast != null) return@withLock
        coast = decodeAsset(assets, "artwork/Coast.jpg")
    }

    suspend fun loadGulls(assets: AssetManager) = gullsLock.withLock {
        if (gulls != null) return@withLock
        gulls = decodeAsset(assets, "artwork/Gulls.png")
    }

    suspend fun loadSettingsGulls(assets: AssetManager) = settingsLock.withLock {
        if (settingsGulls != null) return@withLock
        settingsGulls = decodeAsset(assets, "artwork/SettingsGulls.png")
    }

    private suspend fun decodeAsset(assets: AssetManager, path: String): ImageBitmap? =
        withContext(Dispatchers.IO) {
            try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(assets, path)) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }.asImageBitmap()
            } catch (_: IOException) {
                null
            }
        }
}

internal val LocalCoastalArt = staticCompositionLocalOf { CoastalArtStore() }

/** Paints one of the four coastal scenes, cropped either as a room cover or a square thumbnail. */
@Composable
internal fun CoastalPanorama(
    scene: CoastScene,
    modifier: Modifier = Modifier,
    thumbnail: Boolean = false,
) {
    val assets = LocalContext.current.assets
    val tide = LocalTidePainting.current
    val art = LocalCoastalArt.current
    LaunchedEffect(scene, tide, art, assets) {
        if (scene == CoastScene.Tide) tide.load(assets) else art.loadCoast(assets)
    }
    val bitmap = if (scene == CoastScene.Tide) tide.image else art.coast
    val backdrop = when (scene) {
        CoastScene.Beacon -> Color(0xFF17456E)
        CoastScene.Sail -> Color(0xFF3E4B72)
        CoastScene.Moon -> Color(0xFF0B2240)
        CoastScene.Tide -> tide.sea
    }
    Spacer(
        modifier
            .clearAndSetSemantics {}
            .background(backdrop)
            .drawWithCache {
                val width = size.width
                val height = size.height
                val w = maxOf(width, height * 3.06f)
                val h = if (scene == CoastScene.Tide) w / 3f else w
                val focusX = when (scene) {
                    CoastScene.Tide -> .68f
                    CoastScene.Moon -> .84f
                    else -> .79f
                }
                val focusY = when (scene) {
                    CoastScene.Beacon, CoastScene.Moon -> .35f
                    CoastScene.Sail -> .50f
                    CoastScene.Tide -> .47f
                }
                val band = if (scene == CoastScene.Tide) 0 else scene.ordinal
                val bandHeight = w / 3f
                val minTop = bandHeight * .008f
                val maxTop = (bandHeight * .992f - height).coerceAtLeast(minTop)
                val top = (bandHeight * focusY - height * .5f).coerceIn(minTop, maxTop)
                val anchor = if (thumbnail) .50f else .77f
                val left = (width * anchor - w * focusX).coerceIn(minOf(0f, width - w), 0f)
                val dstOffset = IntOffset(left.roundToInt(), (-bandHeight * band - top).roundToInt())
                val dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1))
                val coverShade = if (thumbnail) null else Brush.horizontalGradient(
                    0f to Color(0xEC081E3E),
                    .48f to Color(0xBC092449),
                    .74f to Color(0x280B2340),
                    1f to Color.Transparent,
                )
                onDrawBehind {
                    bitmap?.let { image ->
                        clipRect {
                            drawImage(
                                image = image,
                                dstOffset = dstOffset,
                                dstSize = dstSize,
                                filterQuality = FilterQuality.Medium,
                            )
                            coverShade?.let { drawRect(it) }
                        }
                    }
                }
            },
    )
}

/** Room cover banner using the room's coastal scene with crisp white foreground on the left shade. */
@Composable
internal fun CoastalRoomBanner(
    scene: CoastScene,
    minHeight: Dp = 148.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight),
        contentAlignment = Alignment.CenterStart,
    ) {
        CoastalPanorama(scene, Modifier.matchParentSize())
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Column(
                Modifier
                    .fillMaxWidth(.64f)
                    .padding(start = 20.dp, top = 18.dp, bottom = 18.dp, end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

/** Rounded coastal thumbnail for room rows, matching Windows LobbyPage aesthetics. */
@Composable
internal fun RoomThumbnail(
    scene: CoastScene,
    size: Dp = 50.dp,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(13.dp)
    Box(
        modifier
            .size(size)
            .clip(shape)
            .border(.5.dp, Color.White.copy(alpha = .24f), shape),
    ) {
        CoastalPanorama(scene, Modifier.matchParentSize(), thumbnail = true)
    }
}

/** Watercolor gull spot illustration from the 2x2 Gulls.png atlas. */
@Composable
internal fun GullIllustration(
    pose: GullPose,
    size: Dp = 112.dp,
    modifier: Modifier = Modifier,
) {
    val assets = LocalContext.current.assets
    val art = LocalCoastalArt.current
    LaunchedEffect(art, assets) { art.loadGulls(assets) }
    val sheet = art.gulls
    AtlasCell(sheet, pose.ordinal, modifier.size(size))
}

/** Watercolor settings gull icon from the 2x2 SettingsGulls.png atlas. */
@Composable
internal fun SettingsGullIcon(
    pose: SettingsGullPose,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val assets = LocalContext.current.assets
    val art = LocalCoastalArt.current
    LaunchedEffect(art, assets) { art.loadSettingsGulls(assets) }
    val sheet = art.settingsGulls
    AtlasCell(sheet, pose.ordinal, modifier.size(size))
}

@Composable
private fun AtlasCell(
    sheet: ImageBitmap?,
    index: Int,
    modifier: Modifier,
) {
    Spacer(
        modifier
            .clearAndSetSemantics {}
            .drawWithCache {
                val col = index % 2
                val row = index / 2
                onDrawBehind {
                    val bitmap = sheet ?: return@onDrawBehind
                    val halfW = bitmap.width / 2
                    val halfH = bitmap.height / 2
                    val pad = 2
                    drawImage(
                        image = bitmap,
                        srcOffset = IntOffset(col * halfW + pad, row * halfH + pad),
                        srcSize = IntSize((halfW - pad * 2).coerceAtLeast(1), (halfH - pad * 2).coerceAtLeast(1)),
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1)),
                        filterQuality = FilterQuality.High,
                    )
                }
            },
    )
}
