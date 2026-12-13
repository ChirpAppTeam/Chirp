package cn.youzifeile.chirp.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap

private val speechPeaks = floatArrayOf(.72f, 1f, .61f, .32f, .48f)

@Composable
internal fun SpeechSignal(ink: Color, modifier: Modifier = Modifier) {
    val amplitude = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        amplitude.animateTo(1f, spring(dampingRatio = .55f, stiffness = Spring.StiffnessMediumLow))
    }
    Canvas(modifier) {
        val step = size.width / speechPeaks.size
        for ((index, peak) in speechPeaks.withIndex()) {
            val x = step * (index + .5f)
            val half = size.height * (.10f + .33f * peak * amplitude.value.coerceIn(0f, 1.12f))
            drawLine(ink, Offset(x, center.y - half), Offset(x, center.y + half), step * .55f, StrokeCap.Round)
        }
    }
}
