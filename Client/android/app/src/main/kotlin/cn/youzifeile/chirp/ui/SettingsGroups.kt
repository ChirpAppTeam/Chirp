package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.ClientLog
import cn.youzifeile.chirp.data.LogEvent
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private const val SegmentBreakId = "chirp_settings_segment_break"

@Composable
private fun SettingsHeading(title: String?) {
    if (title != null) Text(
        title,
        Modifier.padding(start = 14.dp, top = 10.dp, bottom = 2.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
internal fun SettingsCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    SettingsHeading(title)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        contentColor = contentColorFor(containerColor),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
        }
    }
}

@Composable
internal fun SettingsGroup(title: String? = null, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val containerColor = colors.surfaceContainerLow
    SettingsHeading(title)
    var segments by remember { mutableStateOf<List<IntRange>>(emptyList()) }
    val outerShape = RoundedCornerShape(24.dp)
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
            Layout(
                content = content,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(outerShape)
                    .drawBehind {
                        if (segments.isEmpty()) return@drawBehind
                        val outerRadius = CornerRadius(24.dp.toPx())
                        val innerRadius = CornerRadius(6.dp.toPx())
                        val seamInset = 0.85.dp.toPx()
                        val path = Path()
                        segments.forEachIndexed { index, range ->
                            val isFirst = index == 0
                            val isLast = index == segments.lastIndex
                            val top = range.first.toFloat() + if (isFirst) 0f else seamInset
                            val bottom = range.last.toFloat() - if (isLast) 0f else seamInset
                            if (bottom <= top) return@forEachIndexed
                            path.reset()
                            path.addRoundRect(
                                RoundRect(
                                    left = 0f,
                                    top = top,
                                    right = size.width,
                                    bottom = bottom,
                                    topLeftCornerRadius = if (isFirst) outerRadius else innerRadius,
                                    topRightCornerRadius = if (isFirst) outerRadius else innerRadius,
                                    bottomRightCornerRadius = if (isLast) outerRadius else innerRadius,
                                    bottomLeftCornerRadius = if (isLast) outerRadius else innerRadius,
                                ),
                            )
                            drawPath(path, containerColor)
                        }
                    },
            ) { measurables, constraints ->
                val childConstraints = constraints.copy(minHeight = 0)
                val placeables = measurables.map { it.measure(childConstraints) }
                var y = 0
                var segStart = 0
                val computed = mutableListOf<IntRange>()
                val positions = IntArray(placeables.size)
                measurables.forEachIndexed { index, measurable ->
                    val placeable = placeables[index]
                    positions[index] = y
                    if (measurable.layoutId == SegmentBreakId) {
                        if (y > segStart) computed += segStart..y
                        y += placeable.height
                        segStart = y
                    } else {
                        y += placeable.height
                    }
                }
                if (y > segStart) computed += segStart..y
                if (segments != computed) segments = computed
                val width = if (constraints.hasBoundedWidth) constraints.maxWidth else (placeables.maxOfOrNull { it.width } ?: 0)
                layout(width, y) {
                    placeables.forEachIndexed { index, placeable ->
                        placeable.placeRelative(0, positions[index])
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsDivider() {
    Spacer(Modifier.layoutId(SegmentBreakId).fillMaxWidth().height(1.dp))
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
    summaryColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    logEvent: LogEvent = LogEvent.disclosure,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingRow(
        icon,
        title,
        summary,
        onClick = {
            expanded = !expanded
            ClientLog.current?.screen(logEvent, expanded)
        },
        expanded = expanded,
        supportingColor = summaryColor,
    )
    AnimatedVisibility(visible = expanded) {
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
            ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
        }
    }
}
