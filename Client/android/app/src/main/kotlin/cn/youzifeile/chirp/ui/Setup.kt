@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.net.Uri
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.*

/**
 * Holds the generated 20-character registration password only in transient process memory
 * for the active screen. Never put the password in SavedState, a ViewModel state, logs,
 * clipboard, or filenames. Cleared on dispose, recreation, or as soon as read-back passes.
 */
internal class BackupRecheck {
    private var closed = false
    private var original: SetupState? = null
    private var password: ByteArray? = null

    fun bind(form: SetupState, pass: ByteArray) {
        if (closed) return
        clear()
        if (form.request.registering && !form.checked && isGeneratedPasswordBytes(pass)) {
            original = form
            password = pass.copyOf()
        }
    }

    fun matches(form: SetupState): Boolean {
        val owner = original ?: return false
        return !form.checked && owner.ref == form.ref && owner.request == form.request
    }

    fun canReadBackOnSave(form: SetupState): Boolean {
        val key = form.keyFile?.uri ?: return false
        val pass = form.passwordFile?.uri ?: return false
        return key != pass && !form.needsManualReadBack && matches(form)
    }

    fun copyForPasswordExport(form: SetupState): ByteArray {
        verify(form.request.registering && matches(form), "BACKUP_PASSWORD_LOST")
        return password?.copyOf() ?: invalid("BACKUP_PASSWORD_LOST")
    }

    fun copyForVerify(form: SetupState): ByteArray {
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

private const val REGISTRATION_REMINDER_SECONDS = 5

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
    val passwordName = remember(draft?.request?.id) { recoveryPasswordFilename(draft?.request?.name.orEmpty()) }
    var name by remember { mutableStateOf("") }
    var recoveryFile by remember(draft?.request?.id) { mutableStateOf<Uri?>(null) }
    var manualKeyUri by remember(draft?.request?.id) { mutableStateOf<Uri?>(null) }
    var manualPasswordUri by remember(draft?.request?.id) { mutableStateOf<Uri?>(null) }
    var manualMode by remember(draft?.request?.id) { mutableStateOf(false) }
    var typePasswordMode by remember(draft?.request?.id) { mutableStateOf(false) }
    val password = remember(draft?.ref, draft?.exported, typePasswordMode) { TextFieldState() }
    var warnPasswordExport by remember(draft?.request?.id) { mutableStateOf(false) }
    var submit by remember(draft?.request?.id, draft?.ref) { mutableStateOf(false) }
    var cancel by remember { mutableStateOf(false) }
    // Keep account/device/request identifiers process-local in ViewModel; never write them to savedInstanceState.
    val ui = model.setupUi
    var busyPicker by remember(draft?.request?.id) {
        mutableStateOf(ui.exportingKey != null || ui.exportingPassword != null || ui.pickingKind != null)
    }
    fun syncBusy() {
        busyPicker = ui.exportingKey != null || ui.exportingPassword != null || ui.pickingKind != null
    }
    LaunchedEffect(draft?.ref, draft?.request?.id, state.accounts) {
        if (draft != null) ui.staged = listOf(draft.ref.account, draft.ref.id, draft.ref.fingerprint, draft.request.id)
        else if (ui.staged != null && state.accounts.any { choice ->
            val slot = choice.pending ?: return@any false
            ui.staged == listOf(slot.account, slot.device, slot.fingerprint, slot.application?.id)
        }) {
            ui.staged = null
            back()
        }
    }

    val createKey = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val request = ui.exportingKey
        ui.exportingKey = null
        syncBusy()
        if (uri != null && draft != null && draft.request.id == request && !draft.checked) {
            model.exportKeyBackup(uri, backupName, draft, recheck)
        }
    }
    val createPassword = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val request = ui.exportingPassword
        ui.exportingPassword = null
        syncBusy()
        if (uri != null && draft != null && draft.request.id == request && !draft.checked) {
            model.exportPasswordBackup(uri, passwordName, draft, recheck)
        }
    }
    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val kind = ui.pickingKind
        ui.pickingKind = null
        syncBusy()
        if (uri == null) return@rememberLauncherForActivityResult
        when (kind) {
            "recover" -> if (!registering && draft == null) recoveryFile = uri
            "key" -> if (registering && draft != null && draft.exported && !draft.checked) manualKeyUri = uri
            "password" -> if (registering && draft != null && draft.exported && !draft.checked) manualPasswordUri = uri
        }
    }

    val saveKey = {
        if (draft != null && !draft.checked && state.idle && !busyPicker) {
            ui.exportingKey = draft.request.id
            syncBusy()
            try { createKey.launch(backupName) }
            catch (_: Exception) {
                ui.exportingKey = null
                syncBusy()
                model.report("DOCUMENT_UNAVAILABLE")
            }
        }
    }
    val launchSavePassword = {
        if (draft != null && !draft.checked && state.idle && !busyPicker) {
            if (!recheck.matches(draft)) {
                model.report("BACKUP_PASSWORD_LOST")
            } else {
                ui.exportingPassword = draft.request.id
                syncBusy()
                try { createPassword.launch(passwordName) }
                catch (_: Exception) {
                    ui.exportingPassword = null
                    syncBusy()
                    model.report("DOCUMENT_UNAVAILABLE")
                }
            }
        }
    }
    fun pickFile(kind: String, mime: String = "*/*") {
        if (!state.idle || busyPicker) return
        ui.pickingKind = kind
        syncBusy()
        try { openDocument.launch(arrayOf(mime)) }
        catch (_: Exception) {
            ui.pickingKind = null
            syncBusy()
            model.report("DOCUMENT_UNAVAILABLE")
        }
    }

    val close = {
        if (state.idle) {
            if (draft == null) back() else cancel = true
        }
    }
    BackHandler(onBack = close)
    val bytes = password.text.utf8Length(1024)
    val validRecoveryPassword = bytes in 16..1024

    // Start the reminder after both saved files have been verified.
    var countdown by remember(draft?.request?.id, draft?.checked) {
        mutableIntStateOf(if (registering && draft?.checked == true) REGISTRATION_REMINDER_SECONDS else 0)
    }
    if (registering && draft?.checked == true && countdown > 0) {
        LaunchedEffect(draft.request.id, draft.checked) {
            val start = SystemClock.elapsedRealtime()
            while (true) {
                val elapsedSeconds = ((SystemClock.elapsedRealtime() - start) / 1000L).toInt()
                val next = (REGISTRATION_REMINDER_SECONDS - elapsedSeconds).coerceAtLeast(0)
                countdown = next
                if (next == 0) break
                delay(100)
            }
        }
    }

    val currentStep = when {
        !registering -> 0
        draft == null -> 1
        !draft.exported -> 2
        !draft.checked -> 3
        else -> 4
    }

    SettingsPage(if (registering) stringResource(R.string.register) else stringResource(R.string.recover), close) {
        state.site?.let { site ->
            Row(
                Modifier.padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Glyph(R.drawable.ic_lock, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(site.authority, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (registering && !state.accountsUnavailable) {
            RegistrationStepBar(currentStep)
        }
        if (state.accountsUnavailable) {
            AccountReadNotice(state, model)
            return@SettingsPage
        }
        if (draft == null) {
            if (registering) {
                FieldsWithActions(14.dp) {
                    SettingsCard {
                        NicknameField(name, visibilityHint = true) { name = it }
                        Note(R.drawable.ic_shield, stringResource(R.string.registration_two_file_hint))
                    }
                    WideButton(stringResource(R.string.make_backup), R.drawable.ic_key, enabled = state.idle && validName(name.trim())) {
                        model.register(name, recheck)
                    }
                }
            } else {
                Notice(stringResource(R.string.recovery_prefer_pairing), icon = R.drawable.ic_qr)
                FieldsWithActions(14.dp) {
                    SettingsCard {
                        BackupChoice(recoveryFile) { pickFile("recover") }
                        RecoveryPassword(password, bytes)
                    }
                    WideButton(stringResource(R.string.read_recovery), R.drawable.ic_key,
                        enabled = state.idle && validRecoveryPassword && recoveryFile != null) {
                        val value = password.text.toString()
                        recoveryFile?.let { model.recover(it, value) }
                        password.clearText()
                    }
                }
            }
        } else if (registering && !draft.checked) {
            if (!draft.exported) {
                ItemHeading(stringResource(R.string.save_two_backups_title), stringResource(R.string.save_two_backups_help))
                val lostTempPassword = draft.passwordFile == null && !recheck.matches(draft)
                if (lostTempPassword) {
                    Banner(
                        stringResource(R.string.backup_password_lost_title),
                        stringResource(R.string.backup_password_lost_detail),
                        warning = true,
                    ) {
                        Button({
                            recheck.clear()
                            model.dropDraft()
                        }, enabled = state.idle) {
                            Text(stringResource(R.string.restart_registration))
                        }
                    }
                } else {
                    val savedCount = (if (draft.keyFile != null) 1 else 0) + (if (draft.passwordFile != null) 1 else 0)
                    Detail(stringResource(R.string.backup_files_progress, savedCount, 2))
                    SettingsCard {
                        BackupFileRow(
                            icon = R.drawable.ic_key,
                            title = stringResource(R.string.recovery_key_file_label),
                            filename = draft.keyFile?.name ?: backupName,
                            saved = draft.keyFile != null,
                            tone = ChirpTone.Blue,
                        )
                        if (draft.keyFile == null) {
                            WideButton(stringResource(R.string.save_key_file), R.drawable.ic_key, enabled = state.idle && !busyPicker, click = saveKey)
                        } else {
                            ChirpSoftButton(saveKey, Modifier.fillMaxWidth(), enabled = state.idle && !busyPicker) {
                                Text(stringResource(R.string.save_key_again))
                            }
                        }
                    }
                    SettingsCard {
                        BackupFileRow(
                            icon = R.drawable.ic_shield,
                            title = stringResource(R.string.recovery_password_file_label),
                            filename = draft.passwordFile?.name ?: passwordName,
                            saved = draft.passwordFile != null,
                            tone = ChirpTone.Amber,
                        )
                        Detail(stringResource(R.string.password_file_separate_hint))
                        val openWarning = { warnPasswordExport = true }
                        if (draft.passwordFile == null) {
                            WideButton(stringResource(R.string.save_password_file), R.drawable.ic_shield, enabled = state.idle && !busyPicker, click = openWarning)
                        } else {
                            ChirpSoftButton(openWarning, Modifier.fillMaxWidth(), enabled = state.idle && !busyPicker) {
                                Text(stringResource(R.string.save_password_again))
                            }
                        }
                    }
                    if (savedCount == 1) {
                        Notice(stringResource(R.string.save_both_before_verify))
                    }
                }
            } else {
                val needManual = manualMode || draft.needsManualReadBack ||
                    draft.keyFile?.uri == null || draft.passwordFile?.uri == null
                ItemHeading(
                    stringResource(R.string.read_again),
                    stringResource(if (needManual) R.string.verify_manual_detail else R.string.verify_saved_file_detail),
                )
                SettingsCard {
                    BackupFileRow(R.drawable.ic_key, stringResource(R.string.recovery_key_file_label),
                        draft.keyFile?.name ?: backupName, saved = true, tone = ChirpTone.Blue)
                    HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                    BackupFileRow(R.drawable.ic_shield, stringResource(R.string.recovery_password_file_label),
                        draft.passwordFile?.name ?: passwordName, saved = true, tone = ChirpTone.Amber)
                }
                if (draft.needsManualReadBack) {
                    Notice(stringResource(R.string.provider_no_readback_notice))
                }
                if (!needManual) {
                    WideButton(stringResource(R.string.verify_saved_files), R.drawable.ic_check, enabled = state.idle && !busyPicker) {
                        model.verifyBackups(draft, recheck)
                    }
                    TextButton({ manualMode = true }, Modifier.fillMaxWidth(), enabled = state.idle && !busyPicker) {
                        Text(stringResource(R.string.choose_saved_files_manually))
                    }
                } else {
                    SettingsCard {
                        BackupChoice(manualKeyUri) { pickFile("key") }
                        if (!typePasswordMode) {
                            HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                            PasswordFileChoice(manualPasswordUri) { pickFile("password", "text/*") }
                        } else {
                            HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                            PasswordField(
                                password,
                                R.string.backup_password,
                                isError = password.text.isNotEmpty() && password.text.length != GENERATED_PASSWORD_LENGTH,
                                supportingText = { Text(stringResource(R.string.generated_password_length_hint)) },
                            )
                        }
                    }
                    if (!typePasswordMode) {
                        WideButton(
                            stringResource(R.string.verify_selected_files),
                            R.drawable.ic_check,
                            enabled = state.idle && !busyPicker && manualKeyUri != null && manualPasswordUri != null,
                        ) {
                            model.verifyBackups(draft, recheck, manualKeyUri, manualPasswordUri)
                        }
                        TextButton({ typePasswordMode = true }, Modifier.fillMaxWidth(), enabled = state.idle) {
                            Text(stringResource(R.string.enter_saved_password_instead))
                        }
                    } else {
                        WideButton(
                            stringResource(R.string.check_file),
                            R.drawable.ic_check,
                            enabled = state.idle && !busyPicker && manualKeyUri != null && password.text.length == GENERATED_PASSWORD_LENGTH,
                        ) {
                            val value = password.text.toString()
                            manualKeyUri?.let { model.verifyBackupsWithTypedPassword(it, draft, value, recheck) }
                            password.clearText()
                        }
                        TextButton({ typePasswordMode = false }, Modifier.fillMaxWidth(), enabled = state.idle) {
                            Text(stringResource(R.string.pick_password_file_instead))
                        }
                    }
                }
                Actions {
                    TextButton(saveKey, enabled = state.idle && !busyPicker) {
                        Text(stringResource(R.string.save_key_again))
                    }
                    if (recheck.matches(draft)) {
                        TextButton({ warnPasswordExport = true }, enabled = state.idle && !busyPicker) {
                            Text(stringResource(R.string.save_password_again))
                        }
                    }
                }
            }
        } else {
            ItemHeading(
                if (registering) stringResource(R.string.backup_ready_title) else stringResource(R.string.recovery_verified),
                if (registering) stringResource(R.string.backup_ready_verified) else stringResource(R.string.before_submit),
            )
            if (registering) {
                SettingsCard {
                    BackupFileRow(R.drawable.ic_key, stringResource(R.string.recovery_key_file_label),
                        draft.keyFile?.name ?: backupName, saved = true, tone = ChirpTone.Blue)
                    HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                    BackupFileRow(R.drawable.ic_shield, stringResource(R.string.recovery_password_file_label),
                        draft.passwordFile?.name ?: passwordName, saved = true, tone = ChirpTone.Amber)
                }
                Notice(
                    stringResource(R.string.keep_both_files_safe_title) + "\n" +
                        stringResource(R.string.keep_both_files_safe_detail),
                    icon = R.drawable.ic_shield,
                )
            }
            if (!registering) SettingsCard {
                CopyValue(stringResource(R.string.request_id), draft.request.id)
                IdentityDetails(draft.ref)
            }
            val submitLabel = if (registering) {
                if (countdown > 0) stringResource(R.string.submit_registration_countdown, countdown)
                else stringResource(R.string.submit_registration)
            } else {
                stringResource(R.string.submit_review)
            }
            WideButton(submitLabel, R.drawable.ic_send, enabled = state.idle && (!registering || countdown == 0)) {
                if (draft.replacing != null || draft.replacingActive != null) submit = true
                else model.submit(draft)
            }
        }
    }

    if (warnPasswordExport && draft != null) Decision(
        title = stringResource(R.string.password_export_warning_title),
        action = stringResource(R.string.choose_separate_location),
        dismiss = { warnPasswordExport = false },
        confirm = {
            warnPasswordExport = false
            launchSavePassword()
        },
        enabled = state.idle && !busyPicker,
        icon = R.drawable.ic_shield,
    ) {
        Notice(stringResource(R.string.password_export_warning_detail))
        Detail(stringResource(R.string.password_export_no_overwrite_hint))
    }

    if (cancel) Decision(stringResource(R.string.drop_setup), stringResource(R.string.abandon_setup), { cancel = false }, {
        cancel = false
        recheck.clear()
        model.dropDraft()
        back()
    }, enabled = state.idle, danger = true) {
        Text(stringResource(when {
            !registering -> R.string.discard_recovery
            draft?.anySaved == true -> R.string.registration_exported_exit
            else -> R.string.discard_registration
        }))
    }

    if (submit && draft != null && !state.accountsUnavailable) Decision(
        stringResource(if (registering) R.string.submit_registration else R.string.submit_review),
        stringResource(if (draft.replacing == null) R.string.submit else R.string.replace_and_submit),
        { submit = false },
        {
            submit = false
            model.submit(draft)
        },
        enabled = state.idle && (!registering || countdown == 0),
        danger = draft.replacing != null,
        icon = R.drawable.ic_send,
    ) {
        Text(stringResource(R.string.stage_first))
        draft.replacingActive?.let {
            Text(stringResource(R.string.active_identity_notice))
            CopyValue(stringResource(R.string.old_fingerprint), it.fingerprint)
        }
        draft.replacing?.let {
            Text(stringResource(R.string.replace_local))
            CopyValue(stringResource(R.string.old_fingerprint), it.fingerprint)
        }
        CopyValue(stringResource(R.string.new_fingerprint), draft.ref.fingerprint)
    }
}

@Composable
private fun RegistrationStepBar(step: Int) {
    val tones = LocalChirpTones.current
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 1..4) {
            val active = i == step
            val completed = i < step
            Box(
                Modifier
                    .weight(1f)
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            completed -> tones.mint.ink
                            active -> colors.primary
                            else -> colors.surfaceContainerHighest
                        },
                    ),
            )
        }
    }
}

@Composable
private fun BackupFileRow(
    icon: Int,
    title: String,
    filename: String,
    saved: Boolean,
    tone: ChirpTone = ChirpTone.Blue,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingIcon(if (saved) R.drawable.ic_check else icon, tone = if (saved) ChirpTone.Mint else tone)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(filename, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (saved) {
            StatusPill(stringResource(R.string.file_saved_badge), ChirpTone.Mint)
        }
    }
}

@Composable
internal fun NicknameField(
    name: String, enabled: Boolean = true, visibilityHint: Boolean = false,
    requireName: Boolean = false, change: (String) -> Unit,
) {
    val invalid = (requireName || name.isNotEmpty()) && !validName(name.trim())
    OutlinedTextField(name, { if (it.length <= 320) change(it) }, Modifier.fillMaxWidth(),
        enabled = enabled, singleLine = true, shape = MaterialTheme.shapes.medium,
        colors = chirpInputColors(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
        label = { Text(stringResource(R.string.nickname)) }, isError = invalid,
        supportingText = {
            if (invalid) Text(stringResource(R.string.nickname_invalid))
            else if (visibilityHint) Text(stringResource(R.string.nickname_visibility))
        })
}

@Composable
private fun RecoveryPassword(value: TextFieldState, bytes: Int) {
    PasswordField(value, R.string.backup_password, isError = value.text.isNotEmpty() && bytes !in 16..1024,
        imeAction = ImeAction.Done,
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
        Image(painterResource(R.drawable.ic_file_chirpkey), null, Modifier.size(48.dp))
        Text(
            if (file != null) stringResource(R.string.file_selected) else stringResource(R.string.select_backup),
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium,
        )
        if (file != null) StatusPill(stringResource(R.string.file_saved_badge), ChirpTone.Mint)
    }
    ChirpSoftButton(select, Modifier.fillMaxWidth()) {
        Text(if (file == null) stringResource(R.string.choose_file) else stringResource(R.string.choose_again))
    }
}

@Composable
private fun PasswordFileChoice(file: Uri?, select: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingIcon(R.drawable.ic_key, tone = if (file != null) ChirpTone.Mint else ChirpTone.Amber)
        Text(
            if (file != null) stringResource(R.string.password_file_selected) else stringResource(R.string.select_password_file),
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium,
        )
    }
    ChirpSoftButton(select, Modifier.fillMaxWidth()) {
        Text(if (file == null) stringResource(R.string.choose_password_file) else stringResource(R.string.choose_again))
    }
}
