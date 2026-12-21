package cn.youzifeile.chirp.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.star
import androidx.graphics.shapes.toPath
import androidx.lifecycle.withResumed
import androidx.window.core.layout.WindowSizeClass
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.ClientFailure
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.data.LogOutcome
import cn.youzifeile.chirp.data.Profile

internal fun View.chirpHaptic(confirm: Boolean = false) {
    performHapticFeedback(if (confirm) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK)
}

@Composable
internal fun Glyph(@DrawableRes icon: Int, modifier: Modifier = Modifier,
    label: String? = null, tint: Color = LocalContentColor.current) {
    Icon(painterResource(icon), label, modifier.size(24.dp), tint)
}

@Composable
internal fun StatusPill(
    text: String,
    tone: ChirpTone = ChirpTone.Neutral,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
) {
    val swatch = LocalChirpTones.current[tone]
    val highContrast = LocalChirpPalette.current.highContrast
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = swatch.container,
        contentColor = swatch.ink,
        border = if (highContrast) BorderStroke(0.75.dp, swatch.border) else null,
    ) {
        Row(
            Modifier.padding(horizontal = 9.dp, vertical = 3.5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) Glyph(icon, Modifier.size(13.dp), tint = swatch.ink)
            Text(
                text,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@DrawableRes
internal fun platformIconRes(platform: String?): Int? = when (platform) {
    "windows" -> R.drawable.ic_platform_windows
    "macos" -> R.drawable.ic_platform_desktop
    "android" -> R.drawable.ic_platform_android
    "ios" -> R.drawable.ic_platform_ios
    else -> null
}

@Composable
internal fun platformLabel(platform: String?): String = when (platform) {
    "android" -> "Android"
    "windows" -> "Windows"
    "macos" -> "macOS"
    "ios" -> "iOS"
    else -> stringResource(R.string.unknown_platform)
}

@Composable
internal fun PlatformBadge(
    platform: String?,
    modifier: Modifier = Modifier,
    showText: Boolean = false,
    subtle: Boolean = false,
) {
    val label = platformLabel(platform)
    val mark = platformIconRes(platform)
    if (subtle && !showText) {
        val tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .72f)
        if (mark != null) {
            Glyph(mark, modifier.size(16.dp), label = label, tint = tint)
        } else {
            Box(modifier.size(16.dp).clearAndSetSemantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                Text("?", style = MaterialTheme.typography.labelSmall, color = tint, fontWeight = FontWeight.SemiBold)
            }
        }
        return
    }
    val swatch = if (showText) LocalChirpTones.current.blue else LocalChirpTones.current.neutral
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = swatch.container,
        contentColor = swatch.ink,
    ) {
        Row(
            Modifier.padding(horizontal = if (showText) 9.dp else 5.dp, vertical = 3.5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (mark != null) {
                Glyph(mark, Modifier.size(if (showText) 14.dp else 16.dp), label = if (showText) null else label, tint = swatch.ink)
            } else if (!showText) {
                Box(Modifier.size(16.dp).clearAndSetSemantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                    Text("?", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                }
            }
            if (showText) {
                Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun SectionHeading(title: String, modifier: Modifier = Modifier, trailing: String? = null) {
    Row(modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold)
        if (trailing != null) {
            StatusPill(trailing, ChirpTone.Neutral)
        }
    }
}

@Composable
internal fun Note(@DrawableRes icon: Int, text: String, modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, Modifier.size(17.dp), tint = color)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

@Composable
internal fun Notice(text: String, modifier: Modifier = Modifier, @DrawableRes icon: Int = R.drawable.ic_notice,
    isError: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val tones = LocalChirpTones.current
    val highContrast = LocalChirpPalette.current.highContrast
    val border = if (isError) tones.rose.border else tones.amber.border
    Surface(
        modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (isError) scheme.errorContainer else scheme.tertiaryContainer,
        border = if (highContrast) BorderStroke(1.dp, border) else null,
    ) {
        Note(icon, text, Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            color = if (isError) scheme.onErrorContainer else scheme.onTertiaryContainer)
    }
}

@Composable
internal fun EmptyState(
    @DrawableRes icon: Int,
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    gull: GullPose? = null,
) {
    val tones = LocalChirpTones.current
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (gull != null) {
            GullIllustration(gull, size = 120.dp)
        } else {
            Surface(
                shape = CircleShape,
                color = tones.blue.container,
            ) {
                Glyph(icon, Modifier.padding(18.dp).size(26.dp), tint = tones.blue.ink)
            }
        }
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(detail, Modifier.widthIn(max = 320.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

private fun avatarSwatchIndex(identity: String, count: Int): Int {
    val raw = identity.take(2).toIntOrNull(16) ?: identity.hashCode()
    return Math.floorMod(raw, count.coerceAtLeast(1))
}

@Composable
internal fun Avatar(
    identity: String,
    name: String,
    profile: Profile?,
    load: (suspend (Profile) -> android.graphics.Bitmap?)?,
    size: Dp,
    speaking: Boolean = false,
    padded: Boolean = true,
) {
    val palette = LocalChirpAvatarPalette.current
    val index = remember(identity, palette.size) { avatarSwatchIndex(identity, palette.size) }
    val swatch = palette[index]
    val liveRing = LocalChirpTones.current.mint.ink
    val bitmap = androidx.compose.runtime.key(profile?.id, profile?.avatarRevision) {
        produceState<android.graphics.Bitmap?>(null) {
            if (profile?.avatarRevision != null && load != null) try { value = load(profile) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { value = null }
        }.value
    }
    val mark = remember(name) {
        if (name.isEmpty()) "?" else String(Character.toChars(name.codePointAt(0))).uppercase()
    }
    val speakingProgress by animateFloatAsState(
        targetValue = if (speaking) 1f else 0f,
        animationSpec = spring(dampingRatio = .68f, stiffness = Spring.StiffnessMediumLow),
        label = "Avatar speaking halo",
    )
    val textStyle = when {
        size < 32.dp -> MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
        size < 40.dp -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
        size >= 58.dp -> MaterialTheme.typography.headlineSmall
        else -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
    }
    val haloModifier = if (!padded) Modifier else Modifier
        .drawWithCache {
            val radius = this.size.minDimension * .5f
            val scallop = RoundedPolygon.star(
                numVerticesPerRadius = 12,
                radius = radius,
                innerRadius = radius * .90f,
                rounding = CornerRounding(radius * .22f),
                centerX = this.size.width * .5f,
                centerY = this.size.height * .5f,
            ).toPath().asComposePath()
            val ringRadius = (radius - 2.dp.toPx()).coerceAtLeast(0f)
            val ringStroke = Stroke(width = 2.25.dp.toPx())
            onDrawBehind {
                if (speakingProgress > .01f) {
                    scale(scale = .88f + .12f * speakingProgress) {
                        drawPath(scallop, liveRing.copy(alpha = .22f * speakingProgress))
                    }
                    drawCircle(liveRing.copy(alpha = speakingProgress), ringRadius, style = ringStroke)
                }
            }
        }
        .padding(5.dp)

    Box(
        haloModifier
            .size(size)
            .clip(CircleShape)
            .background(swatch.fill)
            .border(.75.dp, swatch.ink.copy(alpha = .16f), CircleShape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val portrait = bitmap
        if (portrait != null) Image(portrait.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(mark, color = swatch.ink, style = textStyle)
    }
}

@Composable
internal fun AvatarStack(
    members: List<Pair<String, String>>,
    profiles: Map<String, Profile>,
    load: (suspend (Profile) -> android.graphics.Bitmap?)?,
    cutoutColor: Color,
    modifier: Modifier = Modifier,
) {
    if (members.isEmpty()) return
    val avatarSize = 26.dp
    val visible = members.take(4)
    val overflow = members.size - visible.size
    Row(
        modifier = modifier.clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy((-7).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        visible.forEach { (id, name) ->
            Box(Modifier.background(cutoutColor, CircleShape).padding(1.75.dp)) {
                Avatar(id, name, profiles[id], load, size = avatarSize, padded = false)
            }
        }
        if (overflow > 0) {
            Box(Modifier.background(cutoutColor, CircleShape).padding(1.75.dp)) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Box(Modifier.heightIn(min = avatarSize).padding(horizontal = 7.dp), contentAlignment = Alignment.Center) {
                        Text("+$overflow", style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChirpAppIcon(size: Dp = 36.dp) {
    // Both assets are the full-color gull. The splash vector includes Android's 54 dp safe inset on each side.
    if (size <= 48.dp) {
        Image(painterResource(R.drawable.ic_chirp_avatar), null, Modifier.size(size))
    } else {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.ic_chirp_splash), null, Modifier.requiredSize(size * (288f / 180f)))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScreenBar(
    title: String,
    onBack: (() -> Unit)? = null,
    brand: Boolean = false,
    scrollBehavior: TopAppBarScrollBehavior? = null,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    subtitle: String? = null,
    backEnabled: Boolean = true,
    largeTitle: Boolean = false,
    actions: @Composable () -> Unit = {},
) {
    if (largeTitle && onBack == null && !brand) {
        Surface(color = containerColor) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 20.dp, end = 12.dp, top = 14.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        title,
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle != null) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) { actions() }
            }
        }
        return
    }
    val titleContent: @Composable () -> Unit = {
        if (brand) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ChirpAppIcon()
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        } else if (title.isNotEmpty()) Column {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val navigation: @Composable () -> Unit = {
        if (onBack != null) IconButton(onBack, enabled = backEnabled) { Glyph(R.drawable.ic_back, label = stringResource(R.string.back)) }
    }
    TopAppBar(titleContent, navigationIcon = navigation, actions = { actions() }, scrollBehavior = scrollBehavior,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = containerColor,
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        expandedHeight = if (compactWindowHeight()) 48.dp else TopAppBarDefaults.TopAppBarExpandedHeight)
}

@OptIn(androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun compactWindowHeight(): Boolean = !currentWindowAdaptiveInfoV2().windowSizeClass
    .isHeightAtLeastBreakpoint(WindowSizeClass.HEIGHT_DP_MEDIUM_LOWER_BOUND)

/** Clean spring-animated toggle replacing heavy default bordered M3 Switch. */
@Composable
internal fun ChirpSwitch(
    checked: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) colors.primary else palette.switchTrackOff,
        animationSpec = tween(180),
        label = "Switch track",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 21.dp else 3.dp,
        animationSpec = spring(dampingRatio = .74f, stiffness = Spring.StiffnessMedium),
        label = "Switch thumb",
    )
    Box(
        modifier
            .alpha(if (enabled) 1f else .42f)
            .size(width = 46.dp, height = 28.dp)
            .clip(CircleShape)
            .background(trackColor),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = thumbOffset)
                .size(22.dp)
                .shadow(2.dp, CircleShape, ambientColor = palette.shadowColor.copy(alpha = .24f),
                    spotColor = palette.shadowColor.copy(alpha = .32f))
                .background(palette.switchThumb, CircleShape),
        )
    }
}

/** Refined pill-track slider with a crisp circular thumb and no industrial end stop-dot. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChirpSlider(
    state: SliderState,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val activeTrack = if (enabled) colors.primary else colors.onSurface.copy(alpha = .28f)
    val inactiveTrack = colors.surfaceContainerHighest
    val thumbBorder = if (enabled) colors.primary else colors.onSurfaceVariant.copy(alpha = .4f)
    val thumbFill = if (palette.dark) Color(0xFFF3F7FC) else Color.White
    Slider(
        state = state,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        thumb = {
            Box(
                Modifier
                    .size(22.dp)
                    .shadow(3.dp, CircleShape, ambientColor = palette.shadowColor.copy(alpha = .24f),
                        spotColor = palette.shadowColor.copy(alpha = .35f))
                    .background(thumbFill, CircleShape)
                    .border(2.5.dp, thumbBorder, CircleShape),
            )
        },
        track = { sliderState ->
            val range = (sliderState.trackRange.endInclusive - sliderState.trackRange.start).coerceAtLeast(1e-5f)
            val fraction = ((sliderState.value - sliderState.trackRange.start) / range).coerceIn(0f, 1f)
            androidx.compose.foundation.Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp),
            ) {
                val radius = CornerRadius(size.height * .5f)
                drawRoundRect(color = inactiveTrack, cornerRadius = radius)
                val fillWidth = (size.width * fraction).coerceAtLeast(if (fraction > 0f) size.height else 0f)
                if (fillWidth > 0f) {
                    drawRoundRect(
                        color = activeTrack,
                        topLeft = Offset.Zero,
                        size = Size(fillWidth, size.height),
                        cornerRadius = radius,
                    )
                }
            }
        },
    )
}

@Composable
internal fun SettingIcon(
    @DrawableRes icon: Int,
    destructive: Boolean = false,
    enabled: Boolean = true,
    tone: ChirpTone = ChirpTone.Blue,
) {
    val colors = MaterialTheme.colorScheme
    val tones = LocalChirpTones.current
    val swatch = if (destructive) tones.rose else tones[tone]
    Surface(
        modifier = Modifier.size(38.dp),
        shape = RoundedCornerShape(11.dp),
        color = if (enabled) swatch.container else colors.surfaceContainer,
        contentColor = if (enabled) swatch.ink else colors.onSurface.copy(alpha = .38f),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Glyph(icon, Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun SavedPortrait(
    identity: String,
    name: String,
    png: ByteArray?,
    size: Dp,
) {
    val palette = LocalChirpAvatarPalette.current
    val index = remember(identity, palette.size) { avatarSwatchIndex(identity, palette.size) }
    val swatch = palette[index]
    val bitmap = produceState<android.graphics.Bitmap?>(null, identity, png) {
        value = if (png == null) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            cn.youzifeile.chirp.media.PreparedAvatar.decodeStored(png)
        }
    }.value
    val mark = remember(name) {
        if (name.isEmpty()) "?" else String(Character.toChars(name.codePointAt(0))).uppercase()
    }
    val textStyle = when {
        size < 32.dp -> MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
        size < 40.dp -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
        size >= 58.dp -> MaterialTheme.typography.headlineSmall
        else -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
    }
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(swatch.fill)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(mark, color = swatch.ink, style = textStyle)
    }
}

@Composable
internal fun SettingSwitchRow(
    @DrawableRes icon: Int,
    title: String,
    checked: Boolean,
    change: (Boolean) -> Unit,
    supporting: String? = null,
    enabled: Boolean = true,
    tone: ChirpTone = ChirpTone.Blue,
    gull: SettingsGullPose? = null,
) {
    val view = LocalView.current
    val colors = MaterialTheme.colorScheme
    val disabledInk = colors.onSurface.copy(alpha = .38f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch) {
                view.chirpHaptic()
                change(it)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (gull != null) SettingsGullIcon(gull, size = 38.dp)
        else SettingIcon(icon, enabled = enabled, tone = tone)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) colors.onSurface else disabledInk,
            )
            if (supporting != null) {
                Text(
                    supporting,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) colors.onSurfaceVariant else disabledInk,
                )
            }
        }
        ChirpSwitch(checked = checked, enabled = enabled)
    }
}

@Composable
internal fun SettingRow(
    @DrawableRes icon: Int,
    title: String,
    supporting: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    expanded: Boolean? = null,
    destructive: Boolean = false,
    supportingColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClickLabel: String? = null,
    supportingSelectable: Boolean = false,
    fullColor: Boolean = false,
    supportingStyle: TextStyle = MaterialTheme.typography.bodySmall,
    tone: ChirpTone = ChirpTone.Blue,
    avatar: (@Composable () -> Unit)? = null,
    gull: SettingsGullPose? = null,
) {
    val colors = MaterialTheme.colorScheme
    val disabledInk = colors.onSurface.copy(alpha = .38f)
    val titleColor = if (destructive) colors.error else colors.onSurface
    val detailColor = if (enabled) supportingColor else disabledInk
    val expansionState = expanded?.let {
        stringResource(if (it) R.string.settings_expanded else R.string.settings_collapsed)
    }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded == true) 180f else 0f,
        animationSpec = tween(200),
        label = "Disclosure rotation",
    )
    val base = Modifier.fillMaxWidth().heightIn(min = 58.dp)
    val clickableRow = if (onClick == null) base else base.clickable(
        enabled = enabled, role = Role.Button, onClickLabel = onClickLabel, onClick = onClick,
    )
    Row(
        modifier = (if (expansionState == null) clickableRow else clickableRow.semantics { stateDescription = expansionState })
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (avatar != null) avatar()
        else if (gull != null) SettingsGullIcon(gull, size = 38.dp)
        else if (fullColor) Image(painterResource(icon), null, Modifier.size(38.dp))
        else SettingIcon(icon, destructive, enabled, tone)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) titleColor else disabledInk,
            )
            if (supporting != null) {
                val detail: @Composable () -> Unit = {
                    Text(supporting, style = supportingStyle, color = detailColor)
                }
                if (supportingSelectable) SelectionContainer(content = detail) else detail()
            }
        }
        if (onClick != null) {
            val chevronTint = if (enabled) colors.onSurfaceVariant.copy(alpha = .58f) else disabledInk
            if (expanded == null) Glyph(R.drawable.ic_chevron, Modifier.size(16.dp), tint = chevronTint)
            else Glyph(R.drawable.ic_expand_more, Modifier.size(18.dp).rotate(arrowRotation), tint = chevronTint)
        }
    }
}

@Composable
internal fun RadioSetting(label: String, selected: Boolean, onSelect: () -> Unit, enabled: Boolean = true) {
    val view = LocalView.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .selectable(selected, enabled = enabled, role = Role.RadioButton) {
            view.chirpHaptic()
            onSelect()
        }
        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f))
    }
}

@Composable
internal fun ErrorNote(code: String) = ErrorNote(ClientFailure(code))

@Composable
internal fun ErrorNote(failure: ClientFailure) {
    SelectionContainer {
        Notice(errorMessage(failure), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, isError = true)
    }
    if (failure.code == "MICROPHONE_PERMISSION") MicrophoneSettingsButton()
}

private fun android.content.Context.openChirpSettings(): Boolean = try {
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
    true
} catch (_: android.content.ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

@Composable
internal fun MicrophoneSettingsDialog(failure: ClientFailure, dismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    if (unavailable) {
        PermissionDialog(ChirpPermission.Microphone, PermissionPrompt.Unavailable, dismiss, dismiss)
    } else Decision(stringResource(R.string.microphone_access), stringResource(R.string.permission_settings), dismiss, {
        if (context.openChirpSettings()) dismiss() else unavailable = true
    }, icon = R.drawable.ic_mic_off, dismissLabel = stringResource(R.string.close)) {
        Text(errorMessage(failure))
    }
}

@Composable
internal fun MicrophoneSettingsButton() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    if (unavailable) Detail(stringResource(R.string.permission_mic_settings_detail))
    else TextButton({ unavailable = !context.openChirpSettings() }) { Text(stringResource(R.string.permission_settings)) }
}

@Composable
internal fun errorMessage(failure: ClientFailure): String {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val messages = remember(resources, androidx.compose.ui.platform.LocalConfiguration.current) {
        resources.getStringArray(R.array.client_error_messages).associate { it.substringBefore('=') to it.substringAfter('=') }
    }
    val message = messages[failure.code] ?: messages.getValue("CLIENT_UNEXPECTED")
    return failure.leftRoom?.let { message + "\n" + stringResource(R.string.rejoin_manually, it) } ?: message
}

@Composable
internal fun rememberPermission(
    activity: ComponentActivity,
    request: ChirpPermission,
    onRetryableDenial: () -> Unit = {},
    onGranted: () -> Unit,
): () -> Unit {
    val operation = when (request) {
        ChirpPermission.Microphone -> LogEvent.permissionMicrophone
        ChirpPermission.Camera -> LogEvent.permissionCamera
        ChirpPermission.LocalNetwork -> LogEvent.permissionNetwork
    }
    val permission = request.value
    var prompt by remember(activity, permission) { mutableStateOf<PermissionPrompt?>(null) }
    // Never transfer a permission result to a new request, entry or restored activity.
    // A grant may arrive while the system prompt still owns the foreground.
    var pending by remember(activity, permission) { mutableStateOf<(() -> Unit)?>(null) }
    var approved by remember(activity, permission) { mutableStateOf<(() -> Unit)?>(null) }
    fun allowed() = ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED
    approved?.let { run ->
        LaunchedEffect(run) {
            activity.lifecycle.withResumed {
                approved = null
                if (!activity.isFinishing && allowed()) run()
            }
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val continuation = pending ?: return@rememberLauncherForActivityResult
        pending = null
        operation.record(if (allowed) LogOutcome.succeeded else LogOutcome.cancelled)
        if (allowed) approved = continuation
        else if (!activity.shouldShowRequestPermissionRationale(permission)) prompt = PermissionPrompt.Settings
        else onRetryableDenial()
    }
    fun launch() {
        val continuation = pending ?: return
        if (allowed()) {
            pending = null
            return continuation()
        }
        operation.record(LogOutcome.started)
        try { launcher.launch(permission) }
        catch (_: Exception) {
            pending = null
            operation.record(LogOutcome.failed)
            prompt = PermissionPrompt.Settings
        }
    }
    val action: () -> Unit = {
        when {
            prompt != null || pending != null || approved != null -> Unit
            allowed() -> onGranted()
            else -> {
                // Capture the original tap even if an explanation precedes the
                // system dialog. Recomposition cannot replace its target.
                pending = onGranted
                if (activity.shouldShowRequestPermissionRationale(permission)) prompt = PermissionPrompt.Rationale
                else launch()
            }
        }
    }
    prompt?.let { current ->
        PermissionDialog(request, current, dismiss = { pending = null; prompt = null }) {
            if (prompt != current) return@PermissionDialog
            prompt = null
            when (current) {
                PermissionPrompt.Rationale -> launch()
                PermissionPrompt.Settings -> if (!activity.openChirpSettings()) prompt = PermissionPrompt.Unavailable
                PermissionPrompt.Unavailable -> Unit
            }
        }
    }
    return action
}

@Composable
internal fun PermissionDialog(
    request: ChirpPermission, prompt: PermissionPrompt, dismiss: () -> Unit, confirm: () -> Unit,
) {
    ChirpDialog(
        onDismissRequest = dismiss,
        icon = request.icon,
        title = { Text(stringResource(if (prompt == PermissionPrompt.Unavailable) R.string.settings_unavailable else request.title)) },
        text = { Text(stringResource(if (prompt == PermissionPrompt.Rationale) request.rationale else request.settingsHelp)) },
        confirmButton = {
            Button(onClick = confirm) {
                Text(stringResource(when (prompt) {
                    PermissionPrompt.Unavailable -> R.string.close
                    PermissionPrompt.Settings -> R.string.permission_settings
                    PermissionPrompt.Rationale -> R.string.continue_label
                }))
            }
        },
        dismissButton = {
            if (prompt != PermissionPrompt.Unavailable) TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

internal enum class ChirpPermission(
    val value: String,
    @DrawableRes val icon: Int,
    @StringRes val title: Int,
    @StringRes val rationale: Int,
    @StringRes val settingsHelp: Int,
) {
    Microphone(Manifest.permission.RECORD_AUDIO, R.drawable.ic_mic, R.string.permission_mic_title,
        R.string.permission_mic_help, R.string.permission_mic_settings_detail),
    Camera(Manifest.permission.CAMERA, R.drawable.ic_camera, R.string.permission_camera_title,
        R.string.permission_camera_purpose, R.string.permission_camera_settings_detail),
    LocalNetwork("android.permission.ACCESS_LOCAL_NETWORK", R.drawable.ic_link, R.string.permission_network_title,
        R.string.permission_network_purpose, R.string.permission_network_settings_detail),
}

internal enum class PermissionPrompt { Rationale, Settings, Unavailable }
