package cn.youzifeile.chirp.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import cn.youzifeile.chirp.R

/** An edge-to-edge dialog owns a different Window from the hosting activity. */
@Composable
internal fun FullScreenDialogBars() {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    val light = MaterialTheme.colorScheme.surface.luminance() > .5f
    SideEffect {
        window.isNavigationBarContrastEnforced = false
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ChirpDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    @DrawableRes icon: Int,
    destructive: Boolean = false,
    status: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val tones = LocalChirpTones.current
    val iconSwatch = if (destructive) tones.rose else tones.blue
    val compact = compactWindowHeight()
    BasicAlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = if (compact) 2.dp else 12.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BoxWithConstraints {
            val condensed = compact || WindowInsets.isImeVisible
            val side = compact && maxWidth >= 420.dp
            val actionWidth = maxWidth * .36f
            val actionHeight = maxHeight * .42f
            // The timer and its actions need a full row. Share the preceding
            // row with the icon so the checks below the code stay in view.
            val inlineTitle = status != null
            val symbol: @Composable (Modifier) -> Unit = { modifier ->
                Surface(
                    modifier = modifier,
                    shape = RoundedCornerShape(14.dp),
                    color = iconSwatch.container,
                    contentColor = iconSwatch.ink,
                ) { Glyph(icon, Modifier.padding(if (inlineTitle) 9.dp else 12.dp).size(22.dp)) }
            }
            // Always keep the decision title and its actions visible while reviewing
            // a long list of fingerprints. The editor stays mounted as the IME opens.
            val body: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier,
                    verticalArrangement = Arrangement.spacedBy(if (condensed) 6.dp else 12.dp)) {
                    if (!condensed && !inlineTitle) symbol(Modifier.align(Alignment.CenterHorizontally))
                    Row(Modifier.align(if (condensed || inlineTitle) Alignment.Start else Alignment.CenterHorizontally)
                        .semantics { heading() }, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!condensed && inlineTitle) symbol(Modifier)
                        val style = when {
                            condensed -> MaterialTheme.typography.titleMedium
                            inlineTitle -> MaterialTheme.typography.titleLarge
                            else -> MaterialTheme.typography.headlineSmall
                        }
                        ProvideTextStyle(style, title)
                    }
                    status?.invoke()
                    Column(Modifier.weight(1f, fill = false).fillMaxWidth().dialogScroll()) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                    }
                }
            }
            val actions: @Composable () -> Unit = {
                dismissButton?.invoke()
                confirmButton()
            }
            val palette = LocalChirpPalette.current
            val dialogShape = MaterialTheme.shapes.extraLarge
            Surface(
                Modifier
                    .widthIn(max = if (side) 560.dp else 420.dp)
                    .fillMaxWidth()
                    .chirpShadow(dialogShape, elevation = 14.dp),
                shape = dialogShape,
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
                border = palette.cardBorder,
            ) {
                val inset = Modifier.padding(horizontal = if (condensed) 16.dp else 24.dp, vertical = if (condensed) 6.dp else 22.dp)
                if (side) {
                    Row(inset, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        body(Modifier.weight(1f))
                        Column(
                            Modifier.widthIn(max = actionWidth).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            horizontalAlignment = Alignment.End,
                        ) { actions() }
                    }
                } else {
                    Column(inset) {
                        body(Modifier.fillMaxWidth().weight(1f, fill = false))
                        FlowRow(
                            Modifier.fillMaxWidth().heightIn(max = actionHeight)
                                .verticalScroll(rememberScrollState()).padding(top = if (condensed) 4.dp else 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) { actions() }
                    }
                }
            }
        }
    }
}

/** Keep the indicator in the dialog's inset so it never covers a digit or a control. */
@Composable
internal fun Modifier.dialogScroll(
    background: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
): Modifier {
    val scroll = rememberScrollState()
    val indicator = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .50f)
    return drawWithCache {
        val edge = minOf(10.dp.toPx(), size.height / 5)
        val clear = background.copy(alpha = 0f)
        val top = Brush.verticalGradient(listOf(background, clear), endY = edge)
        val bottom = Brush.verticalGradient(listOf(clear, background), startY = size.height - edge)
        val x = if (layoutDirection == LayoutDirection.Ltr) size.width + 9.dp.toPx() else -9.dp.toPx()
        onDrawWithContent {
            drawContent()
            val overflow = scroll.maxValue
            if (overflow <= 0 || overflow == Int.MAX_VALUE || size.height < 24.dp.toPx()) return@onDrawWithContent
            if (scroll.canScrollBackward) drawRect(top)
            if (scroll.canScrollForward) drawRect(bottom)
            val height = size.height
            val length = maxOf(20.dp.toPx(), height * height / (height + overflow))
            val y = (height - length) * scroll.value / overflow
            drawLine(indicator, Offset(x, y), Offset(x, y + length), 3.dp.toPx(), StrokeCap.Round)
        }
    }.verticalScroll(scroll)
}

@Composable
internal fun ConfirmDestructiveAction(
    @StringRes title: Int,
    text: String,
    @StringRes actionLabel: Int,
    close: () -> Unit,
    action: () -> Unit,
    enabled: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    ChirpDialog(
        onDismissRequest = close,
        title = { Text(stringResource(title)) },
        text = { Text(text) },
        confirmButton = {
            Button(
                onClick = { close(); action() },
                enabled = enabled,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
            ) { Text(stringResource(actionLabel)) }
        },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
        icon = R.drawable.ic_delete,
        destructive = true,
    )
}

@Composable
internal fun PasswordField(
    state: TextFieldState,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean,
    onDone: (() -> Unit)? = null,
    imeAction: ImeAction = if (onDone == null) ImeAction.Default else ImeAction.Done,
    supportingText: (@Composable () -> Unit)? = null,
) {
    var visible by remember(state, enabled) { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleResumeEffect(state) {
        onPauseOrDispose { visible = false }
    }
    OutlinedSecureTextField(
        state, modifier.fillMaxWidth(),
        enabled = enabled, isError = isError,
        shape = MaterialTheme.shapes.medium,
        colors = chirpInputColors(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = imeAction,
        ),
        onKeyboardAction = onDone?.let { done -> KeyboardActionHandler { done() } },
        textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        label = { Text(stringResource(label)) },
        supportingText = supportingText,
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, enabled = enabled) {
                Glyph(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                    label = stringResource(if (visible) R.string.password_hide else R.string.password_show))
            }
        },
    )
}
