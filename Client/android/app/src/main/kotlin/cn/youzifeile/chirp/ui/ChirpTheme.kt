package cn.youzifeile.chirp.ui

import android.app.UiModeManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.ThemeMode

@Composable
internal fun ThemeMode.isDark(): Boolean = when (this) {
    ThemeMode.System -> isSystemInDarkTheme()
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

@Immutable
internal data class AvatarSwatch(val fill: Color, val ink: Color)

@Immutable
internal data class ToneSwatch(val container: Color, val ink: Color, val border: Color)

internal enum class ChirpTone { Blue, Mint, Amber, Iris, Rose, Neutral }

@Immutable
internal data class ChirpTones(
    val blue: ToneSwatch,
    val mint: ToneSwatch,
    val amber: ToneSwatch,
    val iris: ToneSwatch,
    val rose: ToneSwatch,
    val neutral: ToneSwatch,
) {
    operator fun get(tone: ChirpTone): ToneSwatch = when (tone) {
        ChirpTone.Blue -> blue
        ChirpTone.Mint -> mint
        ChirpTone.Amber -> amber
        ChirpTone.Iris -> iris
        ChirpTone.Rose -> rose
        ChirpTone.Neutral -> neutral
    }
}

/** Salt surface, hairline, shadow, and semantic tokens shared across every Android screen. */
@Immutable
internal data class ChirpPalette(
    val dark: Boolean,
    val contrast: Float,
    val hairline: Color,
    val cardBorder: BorderStroke?,
    val cardElevation: Dp,
    val shadowColor: Color,
    val ownChatBubble: Color,
    val onOwnChatBubble: Color,
    val softDangerFill: Color,
    val softDangerInk: Color,
    val heroStart: Color,
    val heroEnd: Color,
    val glassOverlay: Color,
    val glassRim: Color,
    val dockFill: Color,
    val dockBorder: BorderStroke,
    val switchTrackOff: Color,
    val switchThumb: Color,
) {
    val highContrast: Boolean get() = contrast > .05f
}

private val defaultLightAvatarPalette = listOf(
    AvatarSwatch(Color(0xFFDCEEFD), Color(0xFF13528F)),
    AvatarSwatch(Color(0xFFD7F3E8), Color(0xFF0C6848)),
    AvatarSwatch(Color(0xFFFEEBD0), Color(0xFF814C0E)),
    AvatarSwatch(Color(0xFFEBE7FC), Color(0xFF51409E)),
    AvatarSwatch(Color(0xFFFDE3E8), Color(0xFF98324B)),
)

private val defaultLightTones = chirpTones(dark = false, contrast = 0f)
private val defaultLightPalette = chirpPalette(dark = false, contrast = 0f, scheme = lightColorScheme(), dynamic = false)

internal val LocalChirpAvatarPalette = staticCompositionLocalOf { defaultLightAvatarPalette }
internal val LocalChirpTones = staticCompositionLocalOf { defaultLightTones }
internal val LocalChirpPalette = staticCompositionLocalOf { defaultLightPalette }

private fun contrastRatio(a: Color, b: Color): Float {
    val la = a.luminance() + .05f
    val lb = b.luminance() + .05f
    return maxOf(la, lb) / minOf(la, lb)
}

private fun ensureContrast(
    ink: Color,
    backgrounds: List<Color>,
    target: Color,
    minRatio: Float = 4.65f,
): Color {
    if (backgrounds.all { contrastRatio(ink, it) >= minRatio }) return ink
    var low = 0f
    var high = 1f
    repeat(12) {
        val mid = (low + high) * .5f
        val candidate = lerp(ink, target, mid)
        if (backgrounds.all { contrastRatio(candidate, it) >= minRatio }) high = mid else low = mid
    }
    return lerp(ink, target, high)
}

private fun chirpAvatarPalette(dark: Boolean, contrast: Float): List<AvatarSwatch> {
    val emphasis = contrast.coerceIn(0f, 1f)
    val strongestInk = if (dark) Color.White else Color.Black
    fun swatch(lightFill: Long, lightInk: Long, darkFill: Long, darkInk: Long): AvatarSwatch {
        val fill = Color(if (dark) darkFill else lightFill)
        val baseInk = Color(if (dark) darkInk else lightInk)
        return AvatarSwatch(fill, lerp(baseInk, strongestInk, emphasis * .65f))
    }
    return listOf(
        swatch(0xFFDCEEFD, 0xFF13528F, 0xFF1A3A58, 0xFF98CEFF),
        swatch(0xFFD7F3E8, 0xFF0C6848, 0xFF143C33, 0xFF81E4C3),
        swatch(0xFFFEEBD0, 0xFF814C0E, 0xFF4A3720, 0xFFFFD38C),
        swatch(0xFFEBE7FC, 0xFF51409E, 0xFF312E58, 0xFFCEC7FF),
        swatch(0xFFFDE3E8, 0xFF98324B, 0xFF4C2837, 0xFFFFBCD0),
    )
}

internal fun chirpTones(dark: Boolean, contrast: Float): ChirpTones {
    val emphasis = contrast.coerceIn(0f, 1f)
    val strongestInk = if (dark) Color.White else Color.Black
    fun swatch(
        lightBg: Long, lightInk: Long, lightBorder: Long,
        darkBg: Long, darkInk: Long, darkBorder: Long,
    ): ToneSwatch {
        val bg = Color(if (dark) darkBg else lightBg)
        val ink = lerp(Color(if (dark) darkInk else lightInk), strongestInk, emphasis * .5f)
        val border = lerp(Color(if (dark) darkBorder else lightBorder), ink, emphasis * .35f)
        return ToneSwatch(bg, ink, border)
    }
    return ChirpTones(
        blue = swatch(0xFFE5F0FE, 0xFF155EB2, 0xFFBBD7F6, 0xFF173858, 0xFF8EC8FF, 0xFF2B567D),
        mint = swatch(0xFFDDF6EC, 0xFF0B6D52, 0xFFAEE2CE, 0xFF133A32, 0xFF7AE3BF, 0xFF235D4F),
        amber = swatch(0xFFFFF2DB, 0xFF854B0D, 0xFFF2D29B, 0xFF42311A, 0xFFFFD085, 0xFF6B5129),
        iris = swatch(0xFFECE9FE, 0xFF5441A2, 0xFFD2CCF7, 0xFF2F2C56, 0xFFC8BFFF, 0xFF4B477D),
        rose = swatch(0xFFFDECEF, 0xFFB8263D, 0xFFF5C1CB, 0xFF43212D, 0xFFFFB0C0, 0xFF723A4A),
        neutral = swatch(0xFFEAF0F7, 0xFF475C72, 0xFFD2DCE8, 0xFF1D2D3F, 0xFFB1C4D8, 0xFF33485E),
    )
}

private fun chirpPalette(
    dark: Boolean,
    contrast: Float,
    scheme: ColorScheme,
    dynamic: Boolean,
): ChirpPalette {
    val highContrast = contrast > .05f
    val hairline = when {
        highContrast -> scheme.outlineVariant
        dark -> Color(0x24A1C5EE)
        else -> Color(0x1819385C)
    }
    val cardBorder = when {
        highContrast -> BorderStroke(1.dp, scheme.outlineVariant)
        dark -> BorderStroke(0.5.dp, Color(0x18FFFFFF))
        else -> null
    }
    val ownBubble = when {
        !dark -> scheme.primary
        dynamic -> ensureContrast(
            lerp(scheme.primaryContainer, scheme.primary, .35f),
            listOf(Color.White),
            Color(0xFF0E2947),
            minRatio = 5.2f,
        )
        else -> Color(0xFF21528D)
    }
    return ChirpPalette(
        dark = dark,
        contrast = contrast,
        hairline = hairline,
        cardBorder = cardBorder,
        cardElevation = if (dark || highContrast) 0.dp else 1.5.dp,
        shadowColor = if (dark) Color.Black else Color(0xFF122C4D),
        ownChatBubble = ownBubble,
        onOwnChatBubble = Color.White,
        softDangerFill = if (dark) Color(0xFF3E202B) else Color(0xFFFDECEF),
        softDangerInk = if (dark) Color(0xFFFFB3C1) else Color(0xFFB8263D),
        heroStart = when {
            dynamic -> scheme.primaryContainer.copy(alpha = if (dark) .45f else .52f)
            dark -> Color(0xFF1A314A)
            else -> Color(0xFFE7F2FD)
        },
        heroEnd = scheme.surfaceContainerLow,
        glassOverlay = if (dark) Color(0x26FFFFFF) else Color(0x2EFFFFFF),
        glassRim = if (dark) Color(0x42FFFFFF) else Color(0x52FFFFFF),
        dockFill = if (dark) Color(0xF5162435) else Color(0xFAFFFFFF),
        dockBorder = if (highContrast) BorderStroke(1.dp, scheme.outlineVariant)
            else BorderStroke(0.5.dp, if (dark) Color(0x26FFFFFF) else Color(0x1819385C)),
        switchTrackOff = if (dark) Color(0xFF2A3D52) else Color(0xFFD5DFEB),
        switchThumb = if (dark) Color(0xFFF3F7FC) else Color.White,
    )
}

/** Soft coastal shadow on light surfaces; zero blur overhead in dark or high-contrast mode. */
@Composable
internal fun Modifier.chirpShadow(shape: Shape, elevation: Dp = LocalChirpPalette.current.cardElevation): Modifier {
    val palette = LocalChirpPalette.current
    if (elevation <= 0.dp || palette.highContrast) return this
    val tint = palette.shadowColor
    return shadow(
        elevation = elevation,
        shape = shape,
        ambientColor = tint.copy(alpha = if (palette.dark) .55f else .14f),
        spotColor = tint.copy(alpha = if (palette.dark) .65f else .22f),
    )
}

// Carry the coastal Salt palette cleanly through light, dark, system contrast, and dynamic wallpaper schemes.
internal fun chirpColors(
    dark: Boolean,
    canvas: Color,
    brand: Color,
    contrast: Float,
    dynamic: ColorScheme?,
): ColorScheme {
    fun tone(light: Long, night: Long) = Color(if (dark) night else light)
    val emphasis = contrast.coerceIn(0f, 1f)
    val strongestInk = if (dark) Color.White else Color.Black
    val baseInk = tone(0xFF122338, 0xFFECF3FC)
    val baseMuted = tone(0xFF4A5E75, 0xFFA6BDD4)
    val card = tone(0xFFFFFFFF, 0xFF152232)
    val subtle = tone(0xFFE4ECF5, 0xFF1B2B3F)
    val raised = tone(0xFFFFFFFF, 0xFF1A293B)
    val hero = tone(0xFFE3EEFC, 0xFF183B5E)
    val gold = tone(0xFF854B0D, 0xFFFFD085)
    val sand = tone(0xFFFFF2DB, 0xFF3F2E14)
    val border = tone(0xFFD0DCE9, 0xFF2B4057)

    // Keep wallpaper hues clean rather than muddying them with fixed coastal blending, while
    // anchoring container lightness in Oklab so secondary labels remain effortlessly legible.
    fun container(surface: Color, wallpaper: Color?): Color {
        if (wallpaper == null) return surface
        val tint = wallpaper.convert(ColorSpaces.Oklab)
        return tint.copy(red = surface.convert(ColorSpaces.Oklab).red).convert(ColorSpaces.Srgb)
    }

    fun surfaceTone(coastal: Color, wallpaper: Color?): Color =
        if (wallpaper == null) coastal else lerp(wallpaper, coastal, .14f)

    val resolvedCanvas = surfaceTone(canvas, dynamic?.surface)
    val resolvedCard = surfaceTone(card, dynamic?.surfaceContainerLow)
    val resolvedSubtle = surfaceTone(subtle, dynamic?.surfaceContainer)
    val resolvedRaised = surfaceTone(raised, dynamic?.surfaceContainerHigh)
    val resolvedPrimaryContainer = container(hero, dynamic?.primaryContainer)
    val resolvedSecondaryContainer = container(tone(0xFFE9F0F8, 0xFF1C2E42), dynamic?.secondaryContainer)
    val resolvedTertiaryContainer = container(sand, dynamic?.tertiaryContainer)

    val rawInk = lerp(if (dynamic == null) baseInk else dynamic.onSurface, strongestInk, emphasis)
    val ink = ensureContrast(
        rawInk,
        listOf(resolvedCanvas, resolvedCard, resolvedPrimaryContainer, resolvedSecondaryContainer, resolvedTertiaryContainer, resolvedRaised),
        strongestInk,
    )
    val rawMuted = lerp(if (dynamic == null) baseMuted else dynamic.onSurfaceVariant, ink, emphasis)
    val muted = ensureContrast(
        rawMuted,
        listOf(resolvedCanvas, resolvedCard, resolvedPrimaryContainer, resolvedSecondaryContainer, resolvedRaised),
        strongestInk,
    )
    val rawAccent = lerp(if (dynamic == null) brand else dynamic.primary, strongestInk, emphasis * .5f)
    val accent = ensureContrast(
        rawAccent,
        listOf(resolvedCanvas, resolvedCard, resolvedPrimaryContainer, resolvedSecondaryContainer, resolvedTertiaryContainer, resolvedRaised),
        strongestInk,
    )
    val rawOnAccent = if (dynamic == null) tone(0xFFFFFFFF, 0xFF062440) else dynamic.onPrimary
    val onAccent = ensureContrast(rawOnAccent, listOf(accent), if (dark) Color.Black else Color.White)

    val rawTertiary = lerp(if (dynamic == null) gold else dynamic.tertiary, strongestInk, emphasis * .45f)
    val tertiary = ensureContrast(rawTertiary, listOf(resolvedCard, resolvedCanvas), strongestInk)

    val error = ensureContrast(
        lerp(tone(0xFFB8263D, 0xFFFFAAB8), strongestInk, emphasis * .35f),
        listOf(resolvedRaised, resolvedCard, resolvedCanvas),
        strongestInk,
    )
    val onError = ensureContrast(tone(0xFFFFFFFF, 0xFF4B121D), listOf(error), if (dark) Color.Black else Color.White)
    val errorContainer = tone(0xFFFDECEF, 0xFF44202C)
    val onErrorContainer = ensureContrast(
        lerp(tone(0xFF8C1B2E, 0xFFFFD6DD), strongestInk, emphasis * .45f),
        listOf(errorContainer),
        strongestInk,
    )

    val inverseSurface = surfaceTone(tone(0xFF152232, 0xFFECF3FC), dynamic?.inverseSurface)
    val inverseOnSurface = ensureContrast(
        surfaceTone(tone(0xFFECF3FC, 0xFF122338), dynamic?.inverseOnSurface),
        listOf(inverseSurface),
        if (dark) Color.Black else Color.White,
    )

    return (dynamic ?: if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = resolvedPrimaryContainer,
        onPrimaryContainer = ink,
        secondary = muted,
        onSecondary = onAccent,
        secondaryContainer = resolvedSecondaryContainer,
        onSecondaryContainer = ink,
        tertiary = tertiary,
        onTertiary = onAccent,
        tertiaryContainer = resolvedTertiaryContainer,
        onTertiaryContainer = ink,
        background = resolvedCanvas,
        onBackground = ink,
        surface = resolvedCanvas,
        onSurface = ink,
        surfaceVariant = resolvedSubtle,
        onSurfaceVariant = muted,
        surfaceTint = accent,
        surfaceContainerLowest = surfaceTone(tone(0xFFFFFFFF, 0xFF09111A), dynamic?.surfaceContainerLowest),
        surfaceContainerLow = resolvedCard,
        surfaceContainer = resolvedSubtle,
        surfaceContainerHigh = resolvedRaised,
        surfaceContainerHighest = surfaceTone(tone(0xFFDCE6F2, 0xFF263B52), dynamic?.surfaceContainerHighest),
        surfaceDim = surfaceTone(tone(0xFFD3DFEC, 0xFF09111A), dynamic?.surfaceDim),
        surfaceBright = surfaceTone(tone(0xFFFFFFFF, 0xFF2F4761), dynamic?.surfaceBright),
        outline = lerp(surfaceTone(tone(0xFF6B8096, 0xFF7F99B3), dynamic?.outline), ink, emphasis),
        outlineVariant = lerp(surfaceTone(border, dynamic?.outlineVariant), muted, emphasis),
        inverseSurface = inverseSurface,
        inverseOnSurface = inverseOnSurface,
        inversePrimary = if (dynamic == null) tone(0xFF8AC5FF, 0xFF155EB2) else dynamic.inversePrimary,
        error = error,
        onError = onError,
        errorContainer = errorContainer,
        onErrorContainer = onErrorContainer,
        primaryFixed = Color(0xFFE3EEFC),
        primaryFixedDim = Color(0xFF8AC5FF),
        onPrimaryFixed = Color(0xFF062440),
        onPrimaryFixedVariant = Color(0xFF155EB2),
        secondaryFixed = Color(0xFFE4ECF5),
        secondaryFixedDim = Color(0xFFA6BDD4),
        onSecondaryFixed = Color(0xFF122338),
        onSecondaryFixedVariant = Color(0xFF3F5368),
        tertiaryFixed = Color(0xFFFFF2DB),
        tertiaryFixedDim = Color(0xFFFFD085),
        onTertiaryFixed = Color(0xFF362105),
        onTertiaryFixedVariant = Color(0xFF854B0D),
    )
}

private val chirpShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

private val chirpTypography = Typography().let { defaults ->
    defaults.copy(
        displaySmall = defaults.displaySmall.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.5).sp,
            fontFeatureSettings = "tnum",
        ),
        headlineLarge = defaults.headlineLarge.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.45).sp,
        ),
        headlineMedium = defaults.headlineMedium.copy(
            fontSize = 26.sp,
            lineHeight = 32.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.35).sp,
        ),
        headlineSmall = defaults.headlineSmall.copy(
            fontSize = 21.sp,
            lineHeight = 27.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.2).sp,
        ),
        titleLarge = defaults.titleLarge.copy(
            fontSize = 19.sp,
            lineHeight = 25.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.15).sp,
        ),
        titleMedium = defaults.titleMedium.copy(
            fontSize = 15.5.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        titleSmall = defaults.titleSmall.copy(
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        bodyLarge = defaults.bodyLarge.copy(
            fontSize = 15.5.sp,
            lineHeight = 22.5.sp,
            fontWeight = FontWeight.Normal,
        ),
        bodyMedium = defaults.bodyMedium.copy(
            fontSize = 13.5.sp,
            lineHeight = 19.5.sp,
            fontWeight = FontWeight.Normal,
        ),
        bodySmall = defaults.bodySmall.copy(
            fontSize = 12.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.Normal,
        ),
        labelLarge = defaults.labelLarge.copy(
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        labelMedium = defaults.labelMedium.copy(
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            fontFeatureSettings = "tnum",
        ),
        labelSmall = defaults.labelSmall.copy(
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        ),
    )
}

@Composable
internal fun ChirpTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val manager = context.getSystemService(UiModeManager::class.java)
    var contrast by remember(manager) { mutableFloatStateOf(manager.contrast) }
    DisposableEffect(context, manager) {
        val listener = UiModeManager.ContrastChangeListener { contrast = it }
        manager.addContrastChangeListener(context.mainExecutor, listener)
        contrast = manager.contrast
        onDispose { manager.removeContrastChangeListener(listener) }
    }
    val canvas = colorResource(if (darkTheme) R.color.chirp_canvas_dark else R.color.chirp_canvas_light)
    val brand = colorResource(if (darkTheme) R.color.chirp_accent_dark else R.color.chirp_accent_light)
    val dynamicScheme = remember(context, darkTheme, dynamicColor) {
        if (!dynamicColor) null
        else if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    val colorScheme = remember(darkTheme, canvas, brand, contrast, dynamicScheme) {
        chirpColors(darkTheme, canvas, brand, contrast, dynamicScheme)
    }
    val avatars = remember(darkTheme, contrast) { chirpAvatarPalette(darkTheme, contrast) }
    val tones = remember(darkTheme, contrast) { chirpTones(darkTheme, contrast) }
    val palette = remember(darkTheme, contrast, colorScheme, dynamicColor) {
        chirpPalette(darkTheme, contrast, colorScheme, dynamicColor)
    }
    val painting = remember(darkTheme) { TidePainting(darkTheme) }
    val coastalArt = remember { CoastalArtStore() }
    CompositionLocalProvider(
        LocalChirpAvatarPalette provides avatars,
        LocalChirpTones provides tones,
        LocalChirpPalette provides palette,
        LocalTidePainting provides painting,
        LocalCoastalArt provides coastalArt,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = chirpShapes,
            typography = chirpTypography,
            content = content,
        )
    }
}
