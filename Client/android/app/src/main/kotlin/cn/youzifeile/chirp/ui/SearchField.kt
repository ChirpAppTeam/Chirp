package cn.youzifeile.chirp.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R

@Composable
internal fun SearchField(value: String, hint: String, change: (String) -> Unit) {
    val clear = androidx.compose.ui.graphics.Color.Transparent
    val palette = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    TextField(value, { if (it.length <= 256) change(it) }, Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        shape = RoundedCornerShape(28.dp), label = { Text(hint) },
        colors = TextFieldDefaults.colors(unfocusedContainerColor = palette.surfaceContainerHigh,
            focusedContainerColor = palette.secondaryContainer, unfocusedIndicatorColor = clear, focusedIndicatorColor = clear),
        leadingIcon = { Glyph(R.drawable.ic_search) },
        trailingIcon = { if (value.isNotEmpty()) IconButton({ change("") }) { Glyph(R.drawable.ic_close, label = stringResource(R.string.clear_search)) } })
}
