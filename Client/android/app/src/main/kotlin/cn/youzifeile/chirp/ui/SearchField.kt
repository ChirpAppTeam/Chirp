package cn.youzifeile.chirp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R

@Composable
internal fun SearchField(value: String, hint: String, change: (String) -> Unit) {
    val clear = Color.Transparent
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val focus = LocalFocusManager.current
    val shape = RoundedCornerShape(24.dp)
    Surface(
        Modifier.fillMaxWidth().chirpShadow(shape, elevation = if (palette.dark) 0.dp else 1.dp),
        shape = shape,
        color = colors.surfaceContainerLow,
        border = palette.cardBorder,
    ) {
        TextField(
            value = value,
            onValueChange = { if (it.length <= 256) change(it) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            shape = shape,
            placeholder = { Text(hint, color = colors.onSurfaceVariant) },
            colors = TextFieldDefaults.colors(
                unfocusedContainerColor = clear,
                focusedContainerColor = clear,
                unfocusedIndicatorColor = clear,
                focusedIndicatorColor = clear,
                disabledIndicatorColor = clear,
            ),
            leadingIcon = { Glyph(R.drawable.ic_search, tint = colors.onSurfaceVariant) },
            trailingIcon = {
                if (value.isNotEmpty()) IconButton({ change("") }) {
                    Glyph(R.drawable.ic_close, label = stringResource(R.string.clear_search), tint = colors.onSurfaceVariant)
                }
            },
        )
    }
}
