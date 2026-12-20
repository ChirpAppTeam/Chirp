package cn.youzifeile.chirp.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.data.LogOutcome
import cn.youzifeile.chirp.media.CallMicrophone
import cn.youzifeile.chirp.media.MicrophoneAccess

/** Keyed by the original action, outside the independently recomposed chat and call decks. */
@Composable
internal fun CallPermission(
    activity: ComponentActivity, ticket: CallMicrophone.Permission, current: () -> Boolean,
    finish: (MicrophoneAccess) -> Unit,
) {
    val permission = Manifest.permission.RECORD_AUDIO
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var rationale by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Boolean?>(null) }
    fun granted() = ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        LogEvent.permissionMicrophone.record(if (it) LogOutcome.succeeded else LogOutcome.cancelled)
        result = it
    }
    fun ask() {
        if (!current() || activity.isFinishing) return finish(MicrophoneAccess.Cancelled)
        if (granted()) return finish(MicrophoneAccess.Granted)
        if (!ticket.launch()) return
        LogEvent.permissionMicrophone.record(LogOutcome.started)
        try { launcher.launch(permission) }
        catch (_: Exception) {
            LogEvent.permissionMicrophone.record(LogOutcome.failed)
            finish(MicrophoneAccess.Settings)
        }
    }
    LaunchedEffect(ticket) {
        if (ticket.launched) return@LaunchedEffect
        if (!granted() && activity.shouldShowRequestPermissionRationale(permission)) {
            // A previous refusal is never a reason to prompt automatically.
            if (ticket.automatic) finish(MicrophoneAccess.Denied) else rationale = true
        } else ask()
    }
    if (rationale) PermissionDialog(ChirpPermission.Microphone, PermissionPrompt.Rationale,
        dismiss = { finish(MicrophoneAccess.Cancelled) }) {
        rationale = false
        ask()
    }
    result?.let { approved ->
        LaunchedEffect(ticket, approved) {
            lifecycle.withResumed {
                finish(when {
                    !current() || activity.isFinishing -> MicrophoneAccess.Cancelled
                    approved && granted() -> MicrophoneAccess.Granted
                    !activity.shouldShowRequestPermissionRationale(permission) -> MicrophoneAccess.Settings
                    else -> MicrophoneAccess.Denied
                })
            }
        }
    }
}
