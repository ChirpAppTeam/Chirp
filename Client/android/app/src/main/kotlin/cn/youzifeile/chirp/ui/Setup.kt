@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

/**
 * A single registration screen can reopen its own backup without asking for a
 * third password entry. Never put the password in SavedState, a model or a URI.
 * The native verifier still checks the selected file and all account keys.
 */
internal class BackupRecheck {
    private var closed = false
    private var original: SetupState? = null
    private var password: ByteArray? = null

    fun bind(form: SetupState, pass: ByteArray) {
        // Registration can finish after a configuration change.
        if (closed) return
        clear()
        if (form.request.registering && !form.checked) {
            original = form
            password = pass.copyOf()
        }
    }

    fun matches(form: SetupState): Boolean {
        val owner = original ?: return false
        return !form.checked && owner.ref == form.ref && owner.request == form.request
    }

    fun copyFor(form: SetupState): ByteArray {
        verify(form.exported && matches(form), "BACKUP_REQUIRED")
        return password?.copyOf() ?: invalid("BACKUP_REQUIRED")
    }

    fun clear() {
        password?.fill(0)
        password = null
        original = null
    }

    fun close() { closed = true; clear() }
}

@Composable
internal fun Setup(
    activity: ComponentActivity, registering: Boolean, state: MainState, model: MainViewModel,
    recheck: BackupRecheck = remember(activity, registering, state.site?.key) { BackupRecheck() },
    back: () -> Unit,
) {
    LogScreen(LogEvent.identitySetup)
    val draft = state.setup
    DisposableEffect(recheck) { onDispose { recheck.close() } }
    LaunchedEffect(draft?.request?.id, draft?.checked, state.accountsUnavailable) {
        if (state.accountsUnavailable || draft == null || !recheck.matches(draft)) recheck.clear()
    }
    val backupName = remember(draft?.request?.id) { recoveryFilename(draft?.request?.name.orEmpty()) }
    var name by remember { mutableStateOf("") }
    var file by remember(draft?.request?.id) { mutableStateOf<Uri?>(null) }
    val password = remember(draft?.ref, draft?.exported) { TextFieldState() }
    val repeated = remember(draft?.ref) { TextFieldState() }
    var submit by remember { mutableStateOf(false) }
    var cancel by remember { mutableStateOf(false) }
    var staged by rememberSaveable { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(draft?.ref, draft?.request?.id, state.accounts) {
        if (draft != null) staged = listOf(draft.ref.account, draft.ref.id, draft.ref.fingerprint, draft.request.id)
        else if (staged != null && state.accounts.any { choice ->
            val slot = choice.pending ?: return@any false
            staged == listOf(slot.account, slot.device, slot.fingerprint, slot.application?.id)
        }) {
            staged = null
            back()
        }
    }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    var checking by rememberSaveable { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val request = exporting
        exporting = null
        if (uri != null && draft != null && draft.request.id == request && !draft.checked) model.exportBackup(uri, draft.ref)
    }
    val save = {
        if (draft != null && !draft.checked && exporting == null && checking == null) {
            exporting = draft.request.id
            try { export.launch(backupName) }
            catch (_: Exception) {
                exporting = null
                model.report("DOCUMENT_UNAVAILABLE")
            }
        }
    }
    val read = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = checking
        checking = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (!registering && draft == null) file = uri
        else if (registering && draft != null && draft.request.id == request && draft.exported && !draft.checked) {
            if (recheck.matches(draft) && state.idle && !state.accountsUnavailable) {
                model.readBack(uri, draft) { recheck.copyFor(draft) }
            } else {
                recheck.clear()
                file = uri
            }
        }
    }
    val close = {
        if (state.idle) {
            if (draft == null) back() else cancel = true
        }
    }
    BackHandler(onBack = close)
    val bytes = password.text.utf8Length(1024)
    val valid = bytes in 16..1024
    val match = password.text.contentEquals(repeated.text)
    val select = {
        if (checking == null && exporting == null && state.idle) {
            checking = draft?.request?.id
            try { read.launch(arrayOf("*/*")) } catch (_: Exception) {
                checking = null
                model.report("DOCUMENT_UNAVAILABLE")
            }
        }
    }
    SettingsPage(if (registering) stringResource(R.string.register) else stringResource(R.string.recover), close) {
        if (state.accountsUnavailable) {
            AccountReadNotice(state, model)
            return@SettingsPage
        }
        if (registering) {
            val current = when {
                draft == null -> 1
                !draft.exported -> 2
                !draft.checked -> 3
                else -> 4
            }
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.step_number, current, 4), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(4) { index ->
                        Surface(Modifier.weight(1f).height(6.dp), shape = MaterialTheme.shapes.extraSmall,
                            color = if (index < current) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceContainerHighest) {}
                    }
                }
            }
        }
        if (draft == null) {
            ItemHeading(if (registering) stringResource(R.string.new_identity) else stringResource(R.string.choose_recovery),
                if (registering) stringResource(R.string.backup_intro) else stringResource(R.string.recovery_intro))
            FieldsWithActions(14.dp) {
                SettingsCard {
                    if (registering) {
                        NicknameField(name, imeAction = ImeAction.Next, visibilityHint = true) { name = it }
                    } else BackupChoice(file, select)
                    RecoveryPassword(password, bytes, creating = registering)
                    if (registering) PasswordField(repeated, R.string.repeat_password, isError = repeated.text.isNotEmpty() && !match,
                        supportingText = { if (!match && repeated.text.isNotEmpty()) Text(stringResource(R.string.different_passwords)) })
                }
                WideButton(if (registering) stringResource(R.string.make_backup) else stringResource(R.string.read_recovery), R.drawable.ic_key,
                    state.idle && valid && if (registering) match && validName(name.trim()) else file != null) {
                    val value = password.text.toString()
                    if (registering) model.register(name, value, recheck) else file?.let { model.recover(it, value) }
                    password.clearText()
                    repeated.clearText()
                }
            }
        } else {
            if (registering && !draft.checked) {
                if (!draft.exported) {
                    ItemHeading(stringResource(R.string.save_backup), stringResource(R.string.save_backup_help))
                    SettingsCard {
                        Image(painterResource(R.drawable.ic_file_chirpkey), null, Modifier.size(80.dp).align(Alignment.CenterHorizontally))
                        Text(backupName, Modifier.align(Alignment.CenterHorizontally))
                        Detail(stringResource(R.string.backup_filename_hint))
                    }
                    WideButton(stringResource(R.string.save_backup), R.drawable.ic_key, state.idle && exporting == null, click = save)
                } else {
                    Note(R.drawable.ic_check, stringResource(R.string.backup_exported), color = MaterialTheme.colorScheme.primary)
                    val quick = recheck.matches(draft)
                    ItemHeading(stringResource(R.string.read_again), stringResource(
                        if (quick) R.string.verify_saved_file_detail else R.string.read_again_detail))
                    if (quick) {
                        SettingsCard {
                            Image(painterResource(R.drawable.ic_file_chirpkey), null, Modifier.size(64.dp).align(Alignment.CenterHorizontally))
                            Text(stringResource(R.string.select_backup), Modifier.align(Alignment.CenterHorizontally))
                            WideButton(stringResource(R.string.verify_saved_file), R.drawable.ic_check,
                                state.idle && checking == null && exporting == null, click = select)
                        }
                    } else FieldsWithActions(14.dp) {
                        SettingsCard {
                            BackupChoice(file, select)
                            RecoveryPassword(password, bytes)
                        }
                        WideButton(stringResource(R.string.check_file), R.drawable.ic_check, state.idle && valid && file != null) {
                            val value = password.text.toString()
                            file?.let { model.readBack(it, draft) { value.utf8() } }
                            password.clearText()
                        }
                    }
                    TextButton(save, enabled = state.idle && exporting == null && checking == null) {
                        Text(stringResource(R.string.save_another))
                    }
                }
            } else {
                ItemHeading(if (registering) stringResource(R.string.backup_verified) else stringResource(R.string.recovery_verified), stringResource(R.string.before_submit))
                SettingsCard {
                    draft.request.name?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
                    CopyValue(stringResource(R.string.request_id), draft.request.id)
                    IdentityDetails(draft.ref)
                }
                if (draft.replacing != null) Banner(stringResource(R.string.pending_here), stringResource(R.string.replace_local), warning = true)
                WideButton(stringResource(R.string.submit_review), R.drawable.ic_fingerprint, state.idle) { submit = true }
            }
        }
    }
    if (cancel) Decision(stringResource(R.string.drop_setup), stringResource(R.string.abandon_setup), { cancel = false }, {
        cancel = false
        model.dropDraft()
        back()
    }, enabled = state.idle, danger = true) {
        Text(stringResource(when {
            !registering -> R.string.discard_recovery
            draft?.exported == true -> R.string.registration_exported_exit
            else -> R.string.discard_registration
        }))
    }
    if (submit && draft != null && !state.accountsUnavailable) Decision(stringResource(R.string.submit_review),
        stringResource(if (draft.replacing == null) R.string.submit else R.string.replace_and_submit), { submit = false }, {
        submit = false
        model.submit(draft)
    }, enabled = state.idle, danger = draft.replacing != null, icon = R.drawable.ic_fingerprint) {
        Text(stringResource(R.string.stage_first))
        draft.replacing?.let {
            Text(stringResource(R.string.replace_local))
            CopyValue(stringResource(R.string.old_fingerprint), it.fingerprint)
        }
        CopyValue(stringResource(R.string.new_fingerprint), draft.ref.fingerprint)
    }
}

@Composable
internal fun NicknameField(
    name: String, enabled: Boolean = true, imeAction: ImeAction = ImeAction.Done, visibilityHint: Boolean = false,
    requireName: Boolean = false, change: (String) -> Unit,
) {
    val invalid = (requireName || name.isNotEmpty()) && !validName(name.trim())
    OutlinedTextField(name, { if (it.length <= 320) change(it) }, Modifier.fillMaxWidth(),
        enabled = enabled, singleLine = true, shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = imeAction),
        label = { Text(stringResource(R.string.nickname)) }, isError = invalid,
        supportingText = {
            if (invalid) Text(stringResource(R.string.nickname_invalid))
            else if (visibilityHint) Text(stringResource(R.string.nickname_visibility))
        })
}

@Composable
private fun RecoveryPassword(value: TextFieldState, bytes: Int, creating: Boolean = false) {
    PasswordField(value, R.string.backup_password, isError = value.text.isNotEmpty() && bytes !in 16..1024,
        imeAction = if (creating) ImeAction.Next else ImeAction.Done,
        supportingText = {
            Text(stringResource(when {
                bytes < 0 -> R.string.password_long
                bytes in 1..15 -> R.string.password_short
                else -> R.string.password_limit
            }))
        })
}

@Composable
private fun BackupChoice(file: Uri?, select: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Image(painterResource(R.drawable.ic_file_chirpkey), null, Modifier.size(54.dp))
        Text(if (file != null) stringResource(R.string.file_selected) else stringResource(R.string.select_backup), Modifier.weight(1f))
    }
    OutlinedButton(select, Modifier.fillMaxWidth()) { Text(if (file == null) stringResource(R.string.choose_file) else stringResource(R.string.choose_again)) }
}
