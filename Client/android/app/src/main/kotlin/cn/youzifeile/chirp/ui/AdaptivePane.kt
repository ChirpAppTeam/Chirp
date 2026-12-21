package cn.youzifeile.chirp.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun displayHinges() = currentWindowAdaptiveInfoV2().windowPosture.hingeList
    .filter { it.isSeparating || it.isOccluding }

/** Keeps a single screen on one display region, including when a navigation rail precedes it. */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun FormPane(hinges: List<HingeInfo> = displayHinges(), content: @Composable () -> Unit) {
    var origin by remember { mutableStateOf(IntOffset.Zero) }
    val frame = if (hinges.isEmpty()) Modifier else Modifier.onGloballyPositioned { origin = it.positionInWindow().round() }
    Layout(content = { Box(Modifier.fillMaxSize()) { content() } }, modifier = Modifier.fillMaxSize().then(frame)) { children, bounds ->
        val width = bounds.maxWidth
        val height = bounds.maxHeight
        var left = 0
        var top = 0
        var right = width
        var bottom = height
        val gap = 8.dp.roundToPx()
        for (hinge in hinges) {
            val x1 = hinge.bounds.left.roundToInt() - origin.x
            val x2 = hinge.bounds.right.roundToInt() - origin.x
            val y1 = hinge.bounds.top.roundToInt() - origin.y
            val y2 = hinge.bounds.bottom.roundToInt() - origin.y
            if (x1 >= right || x2 <= left || y1 >= bottom || y2 <= top) continue
            if (hinge.isVertical) {
                if (x1 - left >= right - x2) right = (x1 - gap).coerceAtLeast(left)
                else left = (x2 + gap).coerceAtMost(right)
            } else {
                if (y1 - top >= bottom - y2) bottom = (y1 - gap).coerceAtLeast(top)
                else top = (y2 + gap).coerceAtMost(bottom)
            }
        }
        val pane = children.single().measure(Constraints.fixed(right - left, bottom - top))
        layout(width, height) { pane.place(left, top) }
    }
}

/** Prefer two useful panes. In book posture each side of the fold owns its own scroll area. */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun AdaptivePair(
    showDetail: Boolean,
    fraction: Float = .45f,
    allowSplit: Boolean = true,
    minSplitHeight: Dp = 360.dp,
    hinges: List<HingeInfo> = displayHinges(),
    // The frame owns shared controls. Keep them off the physical seam in book posture.
    frame: @Composable (Boolean, Dp?, @Composable () -> Unit) -> Unit = { _, _, panes -> panes() },
    leading: @Composable (Boolean) -> Unit,
    detail: @Composable (Boolean) -> Unit,
) {
    var x by remember { mutableFloatStateOf(0f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.foundation.layout.BoxWithConstraints(
        Modifier.fillMaxSize().onGloballyPositioned { x = it.positionInWindow().x },
    ) {
        val fold = hinges.singleOrNull()?.takeIf { it.isVertical }
        val first = if (fold == null) maxWidth * fraction else with(density) { (fold.bounds.left - x).toDp() } - 8.dp
        val gap = if (fold == null) 12.dp else with(density) { fold.bounds.width.toDp() } + 16.dp
        val threshold = if (density.fontScale > 1.4f) 420.dp else 320.dp
        val split = allowSplit && maxHeight >= minSplitHeight && (hinges.isEmpty() || fold != null) &&
            (maxWidth >= 800.dp || fold != null) && first >= threshold && maxWidth - first - gap >= threshold
        if (!split) {
            val motionEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
            FormPane(hinges) {
                frame(false, null) {
                    AnimatedContent(
                        targetState = showDetail,
                        transitionSpec = {
                            if (targetState) {
                                ContentTransform(
                                    targetContentEnter = slideInHorizontally(tween(260, easing = motionEasing)) { it / 4 } +
                                        fadeIn(tween(220, easing = motionEasing)),
                                    initialContentExit = slideOutHorizontally(tween(260, easing = motionEasing)) { -it / 10 } +
                                        fadeOut(tween(160)),
                                    targetContentZIndex = 1f,
                                )
                            } else {
                                ContentTransform(
                                    targetContentEnter = slideInHorizontally(tween(240, easing = motionEasing)) { -it / 10 } +
                                        fadeIn(tween(200, easing = motionEasing)),
                                    initialContentExit = slideOutHorizontally(tween(240, easing = motionEasing)) { it / 4 } +
                                        fadeOut(tween(180)),
                                    targetContentZIndex = 0f,
                                )
                            }
                        },
                        label = "Adaptive pair",
                    ) { showingDetail ->
                        if (showingDetail) detail(false) else leading(false)
                    }
                }
            }
        } else {
            frame(true, first.takeIf { fold != null }) {
                androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
                    Box(Modifier.width(first).fillMaxHeight()) { leading(true) }
                    androidx.compose.foundation.layout.Spacer(Modifier.width(gap))
                    Box(Modifier.weight(1f).fillMaxHeight()) { detail(true) }
                }
            }
        }
    }
}
