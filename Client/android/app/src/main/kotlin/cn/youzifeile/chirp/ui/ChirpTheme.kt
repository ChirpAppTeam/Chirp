package cn.youzifeile.chirp.ui

import android.app.UiModeManager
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontWeight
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

private val defaultLightAvatarPalette = listOf(
    AvatarSwatch(Color(0xFFD8ECFC), Color(0xFF114F85)),
    AvatarSwatch(Color(0xFFD5F2E6), Color(0xFF0E6242)),
    AvatarSwatch(Color(0xFFFDE8C4), Color(0xFF7A4E08)),
    AvatarSwatch(Color(0xFFE8E4FB), Color(0xFF4A3A9C)),
    AvatarSwatch(Color(0xFFFADFE1), Color(0xFF8E2E39)),
)

private val defaultLightTones = chirpTones(dark = false, contrast = 0f)

internal val LocalChirpAvatarPalette = staticCompositionLocalOf { defaultLightAvatarPalette }
internal val LocalChirpTones = staticCompositionLocalOf { defaultLightTones }

private fun chirpAvatarPalette(dark: Boolean, contrast: Float): List<AvatarSwatch> {
    val emphasis = contrast.coerceIn(0f, 1f)
    val strongestInk = if (dark) Color.White else Color.Black
    fun swatch(lightFill: Long, lightInk: Long, darkFill: Long, darkInk: Long): AvatarSwatch {
        val fill = Color(if (dark) darkFill else lightFill)
        val baseInk = Color(if (dark) darkInk else lightInk)
        return AvatarSwatch(fill, lerp(baseInk, strongestInk, emphasis * .65f))
    }
    return listOf(
        swatch(0xFFD8ECFC, 0xFF114F85, 0xFF193A57, 0xFF9BD1FA),
        swatch(0xFFD5F2E6, 0xFF0E6242, 0xFF163C30, 0xFF8AE5C1),
        swatch(0xFFFDE8C4, 0xFF7A4E08, 0xFF4D3918, 0xFFFFD386),
        swatch(0xFFE8E4FB, 0xFF4A3A9C, 0xFF2E2A54, 0xFFC5BEFB),
        swatch(0xFFFADFE1, 0xFF8E2E39, 0xFF4D282D, 0xFFF7B8BF),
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
        blue = swatch(0xFFE1EFFC, 0xFF0F5C9E, 0xFFBBD8F6, 0xFF163A59, 0xFF88C9FA, 0xFF27577E),
        mint = swatch(0xFFDCF5EA, 0xFF0E6B47, 0xFFAEE2CA, 0xFF133C2E, 0xFF6EE0B2, 0xFF23614B),
        amber = swatch(0xFFFEF1D6, 0xFF8A5200, 0xFFF6D698, 0xFF453315, 0xFFFFCE7A, 0xFF6E5223),
        iris = swatch(0xFFEBE8FC, 0xFF4E3FA8, 0xFFCFC8F7, 0xFF2A2750, 0xFFB9B2FA, 0xFF46417E),
        rose = swatch(0xFFFDE8E8, 0xFFB32630, 0xFFF6C1C4, 0xFF4A2024, 0xFFFFA8AD, 0xFF77363C),
        neutral = swatch(0xFFEAF0F6, 0xFF3E5366, 0xFFD2DEE9, 0xFF1E2F3E, 0xFFB5C7D8, 0xFF344A5E),
    )
}

// Carry the coastal ocean cerulean, crisp alabaster, and lantern amber through system contrast and wallpaper schemes.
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
    val baseInk = tone(0xFF112233, 0xFFE8F1F8)
    val baseMuted = tone(0xFF4A5F73, 0xFFA5BCD0)
    val card = tone(0xFFFFFFFF, 0xFF13212E)
    val subtle = tone(0xFFEAF1F8, 0xFF1B2E40)
    val hero = tone(0xFFDCECFB, 0xFF163C5B)
    val gold = tone(0xFF8A5200, 0xFFFFCE7A)
    val sand = tone(0xFFFEF0D5, 0xFF473517)
    val border = tone(0xFFD7E2ED, 0xFF263B4F)

    fun blendAccent(chirpColor: Color, dynamicColor: Color?) =
        if (dynamicColor == null) chirpColor else lerp(dynamicColor, chirpColor, .38f)

    fun blendSurface(chirpColor: Color, dynamicColor: Color?) =
        if (dynamicColor == null) chirpColor else lerp(dynamicColor, chirpColor, .32f)

    // Retain day/night surface lightness when blending dynamic wallpaper containers so secondary labels stay legible.
    // Compose exposes the three Oklab channels (L, a, b) as red, green, blue.
    fun container(surface: Color, wallpaper: Color?): Color {
        if (wallpaper == null) return surface
        val tint = blendAccent(surface, wallpaper).convert(ColorSpaces.Oklab)
        return tint.copy(red = surface.convert(ColorSpaces.Oklab).red).convert(ColorSpaces.Srgb)
    }

    val ink = lerp(blendSurface(baseInk, dynamic?.onSurface), strongestInk, emphasis)
    val muted = lerp(blendSurface(baseMuted, dynamic?.onSurfaceVariant), ink, emphasis)
    val accent = lerp(blendAccent(brand, dynamic?.primary), strongestInk, emphasis * .5f)
    val onAccent = dynamic?.onPrimary?.let { lerp(it, tone(0xFFFFFFFF, 0xFF042742), .25f) }
        ?: tone(0xFFFFFFFF, 0xFF042742)
    val resolvedCanvas = blendSurface(canvas, dynamic?.surface)

    return (dynamic ?: if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = container(hero, dynamic?.primaryContainer),
        onPrimaryContainer = ink,
        secondary = muted,
        onSecondary = onAccent,
        secondaryContainer = container(subtle, dynamic?.secondaryContainer),
        onSecondaryContainer = ink,
        tertiary = lerp(blendAccent(gold, dynamic?.tertiary), strongestInk, emphasis * .45f),
        onTertiary = onAccent,
        tertiaryContainer = container(sand, dynamic?.tertiaryContainer),
        onTertiaryContainer = ink,
        background = resolvedCanvas,
        onBackground = ink,
        surface = resolvedCanvas,
        onSurface = ink,
        surfaceVariant = blendSurface(subtle, dynamic?.surfaceVariant),
        onSurfaceVariant = muted,
        surfaceTint = accent,
        surfaceContainerLowest = blendSurface(tone(0xFFFFFFFF, 0xFF09121B), dynamic?.surfaceContainerLowest),
        surfaceContainerLow = blendSurface(card, dynamic?.surfaceContainerLow),
        surfaceContainer = blendSurface(subtle, dynamic?.surfaceContainer),
        surfaceContainerHigh = blendSurface(tone(0xFFE3ECF5, 0xFF21374B), dynamic?.surfaceContainerHigh),
        surfaceContainerHighest = blendSurface(tone(0xFFD6E4F1, 0xFF294259), dynamic?.surfaceContainerHighest),
        surfaceDim = blendSurface(tone(0xFFCBD9E6, 0xFF0A131C), dynamic?.surfaceDim),
        surfaceBright = blendSurface(tone(0xFFFFFFFF, 0xFF304B63), dynamic?.surfaceBright),
        outline = lerp(blendSurface(tone(0xFF697E92, 0xFF819AB0), dynamic?.outline), ink, emphasis),
        outlineVariant = lerp(blendSurface(border, dynamic?.outlineVariant), muted, emphasis),
        inverseSurface = blendSurface(tone(0xFF13212E, 0xFFE8F1F8), dynamic?.inverseSurface),
        inverseOnSurface = blendSurface(tone(0xFFE8F1F8, 0xFF112233), dynamic?.inverseOnSurface),
        inversePrimary = blendAccent(tone(0xFF7EC4FA, 0xFF0F62A5), dynamic?.inversePrimary),
        error = lerp(tone(0xFFB5282F, 0xFFFFB4B0), strongestInk, emphasis * .35f),
        onError = tone(0xFFFFFFFF, 0xFF4F1418),
        errorContainer = tone(0xFFFDE8E8, 0xFF4A2024),
        onErrorContainer = lerp(tone(0xFF8C1D24, 0xFFFFD6D4), strongestInk, emphasis * .45f),
        primaryFixed = Color(0xFFDCECFB),
        primaryFixedDim = Color(0xFF7EC4FA),
        onPrimaryFixed = Color(0xFF042742),
        onPrimaryFixedVariant = Color(0xFF0F62A5),
        secondaryFixed = Color(0xFFE3ECF5),
        secondaryFixedDim = Color(0xFFA5BCD0),
        onSecondaryFixed = Color(0xFF13212E),
        onSecondaryFixedVariant = Color(0xFF3B4F62),
        tertiaryFixed = Color(0xFFFEF0D5),
        tertiaryFixedDim = Color(0xFFFFCE7A),
        onTertiaryFixed = Color(0xFF332004),
        onTertiaryFixedVariant = Color(0xFF8A5200),
    )
}

private val chirpShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private val chirpTypography = Typography().let { defaults ->
    defaults.copy(
        displaySmall = defaults.displaySmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.5).sp,
            fontFeatureSettings = "tnum",
        ),
        headlineLarge = defaults.headlineLarge.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.4).sp,
        ),
        headlineMedium = defaults.headlineMedium.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.3).sp,
        ),
        headlineSmall = defaults.headlineSmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.2).sp,
        ),
        titleLarge = defaults.titleLarge.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.15).sp,
        ),
        titleMedium = defaults.titleMedium.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.sp,
        ),
        titleSmall = defaults.titleSmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.05.sp,
        ),
        bodyLarge = defaults.bodyLarge.copy(
            lineHeight = 23.sp,
        ),
        bodyMedium = defaults.bodyMedium.copy(
            lineHeight = 20.sp,
        ),
        labelLarge = defaults.labelLarge.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.05.sp,
        ),
        labelMedium = defaults.labelMedium.copy(
            fontWeight = FontWeight.Medium,
            fontFeatureSettings = "tnum",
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
    val painting = remember(darkTheme) { TidePainting(darkTheme) }
    CompositionLocalProvider(
        LocalChirpAvatarPalette provides avatars,
        LocalChirpTones provides tones,
        LocalTidePainting provides painting,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = chirpShapes,
            typography = chirpTypography,
            content = content,
        )
    }
}
