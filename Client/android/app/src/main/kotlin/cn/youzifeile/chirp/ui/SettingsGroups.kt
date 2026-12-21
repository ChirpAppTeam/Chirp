package cn.youzifeile.chirp.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.youzifeile.chirp.data.ClientLog
import cn.youzifeile.chirp.data.LogEvent

@Composable
private fun SettingsHeading(title: String?) {
    if (title != null) Text(
        title,
        Modifier
            .padding(start = 14.dp, top = 8.dp, bottom = 2.dp)
            .semantics { heading() },
        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun SettingsCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    border: BorderStroke? = if (containerColor == MaterialTheme.colorScheme.surfaceContainerLow) {
        LocalChirpPalette.current.cardBorder
    } else null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    val elevated = containerColor == MaterialTheme.colorScheme.surfaceContainerLow
    SettingsHeading(title)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (elevated) Modifier.chirpShadow(shape) else Modifier),
        shape = shape,
        color = containerColor,
        contentColor = contentColorFor(containerColor),
        border = border,
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
        }
    }
}

/** Unified borderless rounded card with indented hairline dividers, aligned with Windows & Apple Salt. */
@Composable
internal fun SettingsGroup(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val shape = MaterialTheme.shapes.large
    SettingsHeading(title)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .chirpShadow(shape),
        shape = shape,
        color = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        border = palette.cardBorder,
    ) {
        Column(Modifier.fillMaxWidth()) {
            ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
        }
    }
}

@Composable
internal fun SettingsDivider(inset: Dp = 66.dp) {
    HorizontalDivider(
        modifier = Modifier.padding(start = inset, end = 16.dp),
        thickness = 0.5.dp,
        color = LocalChirpPalette.current.hairline,
    )
}

@Composable
internal fun SettingsDescription(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SettingsDisclosure(
    @DrawableRes icon: Int,
    title: String,
    summary: String?,
    tone: ChirpTone = ChirpTone.Blue,
    gull: SettingsGullPose? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingRow(
        icon,
        title,
        summary,
        onClick = {
            expanded = !expanded
            ClientLog.current?.screen(LogEvent.disclosure, expanded)
        },
        expanded = expanded,
        tone = tone,
        gull = gull,
    )
    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
            ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
        }
    }
}
