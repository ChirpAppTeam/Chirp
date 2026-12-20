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

private val defaultLightAvatarPalette = listOf(
    AvatarSwatch(Color(0xFFFDE7BC), Color(0xFF76520A)),
    AvatarSwatch(Color(0xFFD5EAF3), Color(0xFF27566D)),
    AvatarSwatch(Color(0xFFD9ECE5), Color(0xFF2E5B54)),
    AvatarSwatch(Color(0xFFECE3E2), Color(0xFF815A55)),
)

internal val LocalChirpAvatarPalette = staticCompositionLocalOf { defaultLightAvatarPalette }

private fun chirpAvatarPalette(dark: Boolean, contrast: Float): List<AvatarSwatch> {
    val emphasis = contrast.coerceIn(0f, 1f)
    val strongestInk = if (dark) Color.White else Color.Black
    fun swatch(lightFill: Long, lightInk: Long, darkFill: Long, darkInk: Long): AvatarSwatch {
        val fill = Color(if (dark) darkFill else lightFill)
        val baseInk = Color(if (dark) darkInk else lightInk)
        return AvatarSwatch(fill, lerp(baseInk, strongestInk, emphasis * .65f))
    }
    return listOf(
        swatch(0xFFFDE7BC, 0xFF76520A, 0xFF513E1C, 0xFFFBD282),
        swatch(0xFFD5EAF3, 0xFF27566D, 0xFF233F51, 0xFFC1DCEB),
        swatch(0xFFD9ECE5, 0xFF2E5B54, 0xFF263F3D, 0xFFB6E3D4),
        swatch(0xFFECE3E2, 0xFF815A55, 0xFF4A3534, 0xFFDCBDB7),
    )
}

// Carry the icon’s salt blue, slate and amber through the system contrast and wallpaper schemes.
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
    val baseInk = tone(0xFF182B34, 0xFFE4EFF3)
    val baseMuted = tone(0xFF4B5F69, 0xFFB7C9D1)
    val card = tone(0xFFFFFFFF, 0xFF152B38)
    val subtle = tone(0xFFE4EFF3, 0xFF213845)
    val hero = tone(0xFFCFE7EF, 0xFF1A4558)
    val gold = tone(0xFF76520A, 0xFFFBD282)
    val sand = tone(0xFFFDE7BC, 0xFF513E1C)
    val border = tone(0xFFC5D5DC, 0xFF3D5561)

    fun blendAccent(chirpColor: Color, dynamicColor: Color?) =
        if (dynamicColor == null) chirpColor else lerp(dynamicColor, chirpColor, .34f)

    fun blendSurface(chirpColor: Color, dynamicColor: Color?) =
        if (dynamicColor == null) chirpColor else lerp(dynamicColor, chirpColor, .28f)

    // A wallpaper container can be a midtone. These cards also carry secondary
    // labels and action icons, so retain the lightness of our day/night surface.
    // Compose exposes the three Oklab channels (L, a, b) as red, green, blue.
    fun container(surface: Color, wallpaper: Color?): Color {
        if (wallpaper == null) return surface
        val tint = blendAccent(surface, wallpaper).convert(ColorSpaces.Oklab)
        return tint.copy(red = surface.convert(ColorSpaces.Oklab).red).convert(ColorSpaces.Srgb)
    }

    val ink = lerp(blendSurface(baseInk, dynamic?.onSurface), strongestInk, emphasis)
    val muted = lerp(blendSurface(baseMuted, dynamic?.onSurfaceVariant), ink, emphasis)
    val accent = lerp(blendAccent(brand, dynamic?.primary), strongestInk, emphasis * .5f)
    val onAccent = dynamic?.onPrimary?.let { lerp(it, tone(0xFFFFFFFF, 0xFF072F42), .25f) }
        ?: tone(0xFFFFFFFF, 0xFF072F42)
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
        surfaceContainerLowest = blendSurface(tone(0xFFFFFFFF, 0xFF0B171D), dynamic?.surfaceContainerLowest),
        surfaceContainerLow = blendSurface(card, dynamic?.surfaceContainerLow),
        surfaceContainer = blendSurface(subtle, dynamic?.surfaceContainer),
        surfaceContainerHigh = blendSurface(tone(0xFFDCEAF1, 0xFF27404C), dynamic?.surfaceContainerHigh),
        surfaceContainerHighest = blendSurface(tone(0xFFD1E2EA, 0xFF304A56), dynamic?.surfaceContainerHighest),
        surfaceDim = blendSurface(tone(0xFFC5D5DC, 0xFF0F1B22), dynamic?.surfaceDim),
        surfaceBright = blendSurface(tone(0xFFFFFFFF, 0xFF354B56), dynamic?.surfaceBright),
        outline = lerp(blendSurface(tone(0xFF6A7F8B, 0xFF8CABB8), dynamic?.outline), ink, emphasis),
        outlineVariant = lerp(blendSurface(border, dynamic?.outlineVariant), muted, emphasis),
        inverseSurface = blendSurface(tone(0xFF152B38, 0xFFE4EFF3), dynamic?.inverseSurface),
        inverseOnSurface = blendSurface(tone(0xFFE4EFF3, 0xFF182B34), dynamic?.inverseOnSurface),
        inversePrimary = blendAccent(tone(0xFF94D2ED, 0xFF165F7A), dynamic?.inversePrimary),
        error = lerp(tone(0xFFAF403D, 0xFFFFB4A8), strongestInk, emphasis * .35f),
        onError = tone(0xFFFFFFFF, 0xFF44211D),
        errorContainer = tone(0xFFFBE1DD, 0xFF42282B),
        onErrorContainer = lerp(tone(0xFF802B28, 0xFFFFD0C7), strongestInk, emphasis * .45f),
        primaryFixed = Color(0xFFCFE7EF),
        primaryFixedDim = Color(0xFF94D2ED),
        onPrimaryFixed = Color(0xFF072F42),
        onPrimaryFixedVariant = Color(0xFF165F7A),
        secondaryFixed = Color(0xFFDCEAF1),
        secondaryFixedDim = Color(0xFFB7C9D1),
        onSecondaryFixed = Color(0xFF152B38),
        onSecondaryFixedVariant = Color(0xFF394E59),
        tertiaryFixed = Color(0xFFFDE7BC),
        tertiaryFixedDim = Color(0xFFFBD282),
        onTertiaryFixed = Color(0xFF322206),
        onTertiaryFixedVariant = Color(0xFF76520A),
    )
}

private val chirpShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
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
            letterSpacing = (-0.25).sp,
        ),
        headlineSmall = defaults.headlineSmall.copy(
            fontWeight = FontWeight.SemiBold,
        ),
        titleLarge = defaults.titleLarge.copy(
            fontWeight = FontWeight.SemiBold,
        ),
        titleMedium = defaults.titleMedium.copy(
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
    val painting = remember(darkTheme) { TidePainting(darkTheme) }
    CompositionLocalProvider(LocalChirpAvatarPalette provides avatars, LocalTidePainting provides painting) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = chirpShapes,
            typography = chirpTypography,
            content = content,
        )
    }
}
