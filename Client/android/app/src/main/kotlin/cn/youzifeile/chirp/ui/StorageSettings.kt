package cn.youzifeile.chirp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.CACHE_LIMIT
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.media.MAX_CHAT_ITEMS
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun StorageSettings(model: MainViewModel, back: () -> Unit) {
    LogScreen(LogEvent.storageSettings)
    val state by model.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val usage = remember(model) {
        model.calls.state.map { call ->
            if (call.room != null) call.files.reserved to call.files.items.size else null
        }.distinctUntilChanged()
    }
    val budget by usage.collectAsStateWithLifecycle(null)
    var bytes by remember { mutableStateOf<Long?>(null) }
    var failed by remember { mutableStateOf(false) }
    val busy = state.busy == Operation.ClearingFiles
    LaunchedEffect(model, lifecycle, busy) {
        if (busy) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    bytes = model.calls.cache.bytes()
                    failed = false
                } catch (e: Exception) {
                    ensureActive()
                    failed = true
                    bytes = null
                }
                delay(1_000)
            }
        }
    }
    StorageSettingsForm(bytes, budget, failed, state.idle, model::clearFiles, back)
}

@Composable
internal fun StorageSettingsForm(
    bytes: Long?, budget: Pair<Long, Int>?, failed: Boolean, enabled: Boolean, clear: () -> Unit, back: () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    SettingsPage(stringResource(R.string.storage_cache), back) {
        SettingsCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                SettingsGullIcon(SettingsGullPose.Folder, size = 44.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(stringResource(R.string.cache_size), style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant)
                    Text(bytes?.let { fileSizeLabel(it) }
                        ?: stringResource(if (failed) R.string.unknown else R.string.loading),
                        style = MaterialTheme.typography.headlineMedium)
                }
            }
            budget?.let { (reserved, count) ->
                HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                Text(stringResource(R.string.cache_reserved, fileSizeLabel(reserved),
                    fileSizeLabel(CACHE_LIMIT)), style = MaterialTheme.typography.titleSmall)
                LinearProgressIndicator(
                    progress = { reserved.toFloat() / CACHE_LIMIT },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
                Detail(stringResource(R.string.cache_quota_help, count, MAX_CHAT_ITEMS))
            }
            if (failed) ErrorNote("ATTACHMENT_CACHE_FAILED")
        }
        // A reservation or an encryption key can still exist when disk usage is zero.
        SettingsGroup {
            SettingRow(R.drawable.ic_delete, stringResource(R.string.cache_clear), stringResource(R.string.cache_auto_clear),
                onClick = { confirm = true }, enabled = enabled, destructive = true)
        }
    }
    if (confirm) ConfirmDestructiveAction(
        R.string.cache_clear_question, stringResource(R.string.cache_clear_effects), R.string.cache_clear,
        close = { confirm = false }, action = clear, enabled = enabled,
    )
}
