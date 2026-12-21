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
    val palette = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        color = palette.surfaceContainerLow,
        border = BorderStroke(1.dp, palette.outlineVariant.copy(alpha = .75f)),
    ) {
        TextField(
            value = value,
            onValueChange = { if (it.length <= 256) change(it) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            shape = RoundedCornerShape(26.dp),
            placeholder = { Text(hint, color = palette.onSurfaceVariant) },
            colors = TextFieldDefaults.colors(
                unfocusedContainerColor = clear,
                focusedContainerColor = clear,
                unfocusedIndicatorColor = clear,
                focusedIndicatorColor = clear,
                disabledIndicatorColor = clear,
            ),
            leadingIcon = { Glyph(R.drawable.ic_search, tint = palette.onSurfaceVariant) },
            trailingIcon = {
                if (value.isNotEmpty()) IconButton({ change("") }) {
                    Glyph(R.drawable.ic_close, label = stringResource(R.string.clear_search), tint = palette.onSurfaceVariant)
                }
            },
        )
    }
}
