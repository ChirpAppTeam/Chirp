package cn.youzifeile.chirp.ui

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import java.io.IOException
import kotlinx.coroutines.*

@Composable
internal fun LogScreen(event: LogEvent) {
    DisposableEffect(event) {
        val log = ClientLog.current
        val generation = log?.generation ?: 0
        if (generation != 0L) log?.record(event, details = LogDetails.Screen(true), expected = generation)
        onDispose {
            if (generation != 0L) log?.record(event, details = LogDetails.Screen(false), expected = generation)
        }
    }
}

@Composable
internal fun LogSettingsRow(open: () -> Unit) {
    SettingRow(R.drawable.ic_info, stringResource(R.string.log_management), stringResource(R.string.log_management_detail),
        open, tone = ChirpTone.Neutral, gull = SettingsGullPose.Journal)
}

/** Only the current process can deliver the exact private snapshot that opened the picker. */
private class LogActions(private val logs: ClientLog) : ViewModel() {
    enum class Step { Idle, Preparing, Ready, Choosing, Writing, Clearing }
    var step by mutableStateOf(Step.Idle)
        private set
    val busy get() = step != Step.Idle
    var notice by mutableStateOf<Int?>(null)
        private set
    private var preparation: Job? = null
    private var snapshot: String? = null

    fun toggle(enabled: Boolean) {
        notice = null
        logs.setEnabled(enabled)
    }

    fun prepare() {
        if (busy) return
        step = Step.Preparing
        notice = null
        preparation = viewModelScope.launch {
            try {
                val result = withContext(NonCancellable) { logs.prepareExport() }
                if (!isActive) {
                    result?.let(logs::abandonExport)
                    return@launch
                }
                snapshot = result
                if (result == null) {
                    notice = R.string.logs_empty
                    step = Step.Idle
                } else step = Step.Ready
            } catch (e: Exception) {
                ensureActive()
                notice = R.string.logs_export_failed
                step = Step.Idle
            }
        }
    }

    fun choose(open: (String) -> Unit) {
        if (step != Step.Ready) return
        step = Step.Choosing
        try { open(logExportFilename()) }
        catch (_: Exception) {
            snapshot?.let { logs.abandonExport(it, failed = true) }
            snapshot = null
            step = Step.Idle
            notice = R.string.logs_export_failed
        }
    }

    fun result(resolver: ContentResolver, uri: Uri?) {
        if (step != Step.Choosing) return
        val name = snapshot ?: return
        snapshot = null
        step = Step.Writing
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                logs.finishExport(name, uri?.let { target ->
                    {
                        if (target.scheme != ContentResolver.SCHEME_CONTENT) throw IOException()
                        resolver.openOutputStream(target, "wt") ?: throw IOException()
                    }
                })
                if (uri != null) notice = R.string.logs_exported
            } catch (e: Exception) {
                ensureActive()
                notice = R.string.logs_export_failed
            } finally { step = Step.Idle }
        }
    }

    fun clear() {
        if (busy) return
        step = Step.Clearing
        notice = null
        viewModelScope.launch {
            try { logs.clear(); notice = R.string.logs_cleared }
            catch (e: Exception) { ensureActive(); notice = R.string.logs_clear_failed }
            finally { step = Step.Idle }
        }
    }

    fun leave() {
        preparation?.cancel()
        preparation = null
        snapshot?.let(logs::abandonExport)
        snapshot = null
        notice = null
        if (step != Step.Writing && step != Step.Clearing) step = Step.Idle
    }

    override fun onCleared() = leave()
}

@Composable
internal fun LogSettings(activity: ComponentActivity, logs: ClientLog = (activity.application as ChirpApplication).logs, back: () -> Unit) {
    LogScreen(LogEvent.logSettings)
    val enabled by logs.enabled.collectAsStateWithLifecycle()
    val actions = viewModel { LogActions(logs) }
    var confirm by remember { mutableStateOf(false) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        actions.result(activity.applicationContext.contentResolver, uri)
    }
    DisposableEffect(activity, actions) {
        onDispose { if (!activity.isChangingConfigurations) actions.leave() }
    }
    LaunchedEffect(actions.step) {
        if (actions.step == LogActions.Step.Ready) actions.choose { create.launch(it) }
    }
    SettingsPage(stringResource(R.string.log_management), back) {
        SettingsCard {
            SettingsToggle(stringResource(R.string.log_recording), enabled, !actions.busy, actions::toggle)
            SettingsDescription(stringResource(R.string.log_retention))
        }
        SettingsGroup {
            SettingRow(R.drawable.ic_file_chirplog, stringResource(R.string.export_logs), stringResource(R.string.log_export_detail),
                enabled = !actions.busy, onClick = actions::prepare, fullColor = true)
            SettingsDivider()
            SettingRow(R.drawable.ic_delete, stringResource(R.string.clear_logs), onClick = { confirm = true },
                enabled = !actions.busy, destructive = true)
        }
        if (actions.busy) LinearProgressIndicator(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.CircleShape))
        actions.notice?.let { message ->
            val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            when (message) {
                R.string.logs_cleared, R.string.logs_exported ->
                    Note(R.drawable.ic_check, stringResource(message), feedback, color = LocalChirpTones.current.mint.ink)
                R.string.logs_empty -> Notice(stringResource(message), feedback)
                else -> Notice(stringResource(message), feedback, isError = true)
            }
        }
    }
    if (confirm) ConfirmDestructiveAction(R.string.clear_logs, stringResource(R.string.clear_logs_confirm), R.string.clear_logs,
        close = { confirm = false }, action = actions::clear, enabled = !actions.busy)
}
