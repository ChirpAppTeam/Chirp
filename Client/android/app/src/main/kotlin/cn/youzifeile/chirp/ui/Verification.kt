@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

@Composable
internal fun NewDevice(state: MainState, model: MainViewModel, back: () -> Unit) {
    LogScreen(LogEvent.pairingRequest)
    SettingsPage(stringResource(R.string.pair_this), back) {
        ClockNotice(state.clock, model::retryClock)
        val attempt = state.attempt
        if (state.accountsUnavailable) {
            AccountReadNotice(state, model)
        } else if (attempt != null) {
            AttemptNotice(attempt, state, model)
        } else {
            ItemHeading(stringResource(R.string.new_device_title), stringResource(R.string.pair_my_devices))
            SettingsCard {
                Note(R.drawable.ic_qr, stringResource(R.string.pair_step_one))
                Note(R.drawable.ic_fingerprint, stringResource(R.string.pair_step_two))
                Note(R.drawable.ic_lock, stringResource(R.string.pair_step_three))
            }
            WideButton(stringResource(R.string.create_pair_qr), R.drawable.ic_qr, state.idle && state.clock.ready, click = model::requestDevice)
        }
    }
}

@Composable
internal fun AttemptNotice(attempt: PairingAttempt, state: MainState, model: MainViewModel) {
    if (state.accountsUnavailable) return AccountReadNotice(state, model)
    val saved = attempt.savedIn(state.accounts)
    val site = state.site ?: return
    var dismiss by remember(site, attempt, saved) { mutableStateOf(false) }
    var login by remember(site, attempt, saved) { mutableStateOf(false) }
    val acknowledge = stringResource(if (saved == null) R.string.reviewed else R.string.clear_reminder_action)
    if (saved != null) {
        Banner(stringResource(R.string.paired_pending), stringResource(R.string.login_new_device), R.drawable.ic_check) {
            CopyValue(stringResource(R.string.account_id), attempt.account, share = true)
            CopyValue(stringResource(R.string.last_paired_device), attempt.device, share = true)
            Actions {
                Button({ login = true }, enabled = !state.blocking && state.clock.ready) { Text(stringResource(R.string.pair_login)) }
                TextButton({ dismiss = true }, enabled = !state.blocking) { Text(acknowledge) }
            }
        }
        if (login) Decision(stringResource(R.string.pair_login), stringResource(R.string.sign_in), { login = false }, {
            login = false
            model.loginPaired(attempt, saved)
        }, enabled = state.idle && state.clock.ready, icon = R.drawable.ic_fingerprint) {
            Text(stringResource(R.string.sign_in_effect))
            ReplacingActiveIdentity(state, saved)
            CopyValue(stringResource(R.string.account_id), saved.account)
            CopyValue(stringResource(R.string.device_fingerprint), saved.fingerprint)
        }
    } else Banner(stringResource(R.string.check_pairing), stringResource(R.string.check_pairing_detail), warning = true) {
        CopyValue(stringResource(R.string.account_id), attempt.account, share = true)
        CopyValue(stringResource(R.string.last_paired_device), attempt.device, share = true)
        TextButton({ dismiss = true }, enabled = !state.blocking) { Text(acknowledge) }
    }
    if (dismiss) Decision(stringResource(R.string.clear_reminder), acknowledge, { dismiss = false }, {
        dismiss = false
        model.dismissAttempt(site, attempt, saved)
    }, enabled = !state.blocking) {
        Text(stringResource(if (saved == null) R.string.clear_reminder_detail else R.string.clear_saved_reminder_detail))
        CopyValue(stringResource(R.string.last_paired_device), attempt.device)
    }
}

private data class VerificationTime(val remaining: Long, val roomSeconds: Long?, val expiring: Boolean) {
    val effective get() = minOf(remaining, roomSeconds ?: remaining)
    val active get() = effective > 0
}

/** An invitation may outlive its room reservation. Never offer to resume a different entry. */
@Composable
private fun Comparison.timeLeft(call: CallState): VerificationTime {
    val remaining = secondsUntil(deadline)
    val target = room
    if (target == null && kind != ComparisonKind.Room) return VerificationTime(remaining, null, false)
    val request = target?.let(call::requestFor)
    val valid = target != null && (peer == null || peer == target.peer) && call.phase != CallPhase.Leaving
    val seconds = if (valid && request != null) secondsUntil(request.expires) else 0
    return VerificationTime(remaining, seconds, request?.expiring == true)
}

@Composable
internal fun OngoingVerification(session: Comparison, call: CallState, resume: () -> Unit, cancel: () -> Unit) {
    val valid = session.timeLeft(call).active
    Text(stringResource(if (!valid) R.string.expired_confirmation else when (session.step) {
        ComparisonStep.Waiting -> if (session.target?.invitation == null) R.string.invitation_sent else R.string.invitation_accepted
        ComparisonStep.Compare -> R.string.verification_ready
        ComparisonStep.Confirming -> R.string.verification_confirming
    }), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    Actions {
        TextButton(cancel) { Text(stringResource(R.string.cancel_verification)) }
        Button(resume, enabled = valid) { Text(stringResource(R.string.continue_verification)) }
    }
}

@Composable
internal fun VerificationStrip(session: Comparison, call: CallState, bottom: Boolean, cancel: () -> Unit, open: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val time = session.timeLeft(call)
    val area = Modifier.then(if (bottom) Modifier.navigationBarsPadding() else Modifier)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        .heightIn(min = 52.dp)
    if (!time.active) {
        Surface(color = palette.surfaceContainerHigh) {
            Row(area.fillMaxWidth().padding(start = 18.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Glyph(R.drawable.ic_notice)
                Text(stringResource(R.string.verification_ended), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelLarge)
                TextButton(cancel) { Text(stringResource(R.string.close)) }
            }
        }
        return
    }
    Surface(open, Modifier.fillMaxWidth(), color = palette.tertiaryContainer, contentColor = palette.onTertiaryContainer) {
        Row(area.padding(horizontal = 18.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Glyph(R.drawable.ic_fingerprint)
            Text(stringResource(when (session.step) {
                ComparisonStep.Waiting -> R.string.verification_pending
                ComparisonStep.Compare -> R.string.verification_ready
                ComparisonStep.Confirming -> R.string.confirming
            }), modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelLarge)
            Text(clockDuration(time.effective), style = MaterialTheme.typography.labelLarge)
            Glyph(R.drawable.ic_chevron)
        }
    }
}

@Composable
internal fun ReplacingActiveIdentity(state: MainState, slot: IdentitySlot) {
    val previous = state.accounts.find { it.id == slot.account }?.active
    if (slot.pending && previous != null && previous.device != slot.device) {
        Notice(stringResource(R.string.active_identity_notice))
    }
}

/** Bind the shorter room timer to the two entries in this exchange. */
internal fun CallState.requestFor(target: RoomVerification): WaitingRequest? {
    if (entryID != target.localEntry || target !in targets) return null
    return waiting.singleOrNull { request ->
        if (request.id == target.localEntry) request.pairs.any { it.member.entry == target.peerEntry && it.needsVerification }
        else request.id == target.peerEntry && request.pairs.any { it.member.entry == target.localEntry && it.needsVerification }
    }
}

@Composable
private fun ComparisonDigits(code: String) {
    key(code) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                code.split('-').forEachIndexed { index, segment ->
                    val group = stringResource(R.string.sas_group, index + 1)
                    Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer) {
                        Column(Modifier.padding(vertical = 10.dp).semantics(mergeDescendants = true) {
                            contentDescription = group + ", " + segment.toList().joinToString(" ")
                        }, horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(group, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelMedium)
                            SensitiveSelection {
                                Text(segment, Modifier.clearAndSetSemantics {}, fontFamily = FontFamily.Monospace,
                                    fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = .5.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CompareDevices(state: MainState, model: MainViewModel, minimize: (() -> Unit)? = null, call: CallState = CallState()) {
    val session = state.comparison ?: return
    val code = session.code
    val friend = session.kind in listOf(ComparisonKind.Room, ComparisonKind.Friend)
    val title = when (session.kind) {
        ComparisonKind.Friend -> stringResource(R.string.verify_friend)
        ComparisonKind.Room -> stringResource(R.string.verify_room)
        ComparisonKind.Request -> stringResource(R.string.pair_this)
        ComparisonKind.Authorize -> stringResource(R.string.authorize_device)
    }
    val peer = session.peer
    var label by remember(session.id, peer) {
        mutableStateOf(session.labelDraft ?: peer?.let { state.signed?.friends?.known(it)?.label }.orEmpty())
    }
    fun changeLabel(value: String) {
        if (value.length <= NOTE_DRAFT_LIMIT) {
            label = value
            model.editComparisonLabel(session.id, value)
        }
    }
    val time = session.timeLeft(call)
    val active = time.active
    var agrees by remember(session.id, code, peer, session.room, session.replacing, active) { mutableStateOf(false) }
    var overwrite by remember(session.id, code, peer, session.replacing, active) { mutableStateOf(false) }
    var expanded by remember(session.id, code, peer) { mutableStateOf(false) }
    val valid = !friend || Friend.validLabel(label.trim())
    val locked = session.step == ComparisonStep.Confirming
    val cancel = { model.cancelComparison(session.id) }
    ChirpDialog(cancel, { Text(title) }, status = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (active && time.expiring && time.roomSeconds != null) {
                    ConfirmationDeadline(time.remaining)
                    Text(stringResource(R.string.verification_place_time, clockDuration(time.roomSeconds)),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
                } else ConfirmationDeadline(time.effective)
            }
            if (minimize != null) TextButton(minimize) { Text(stringResource(R.string.minimize_verification)) }
        }
    }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!friend) ClockNotice(state.clock, model::retryClock)
            if (locked) {
                code?.let { ComparisonDigits(it) }
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.confirming))
            } else if (session.step == ComparisonStep.Waiting) {
                if (session.qr != null) {
                    Detail(stringResource(R.string.pair_only_myself))
                    ShowQr(session.qr, QrPurpose.Pairing(session.deadline))
                }
                session.target?.let { target ->
                    Text(state.signed?.name(target.account) ?: target.account.shortID(), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.account_prefix, target.account.take(12)))
                    Text(stringResource(R.string.invitation_prefix, session.id.take(12)))
                    Detail(stringResource(if (target.invitation == null) R.string.invitation_wait_help else R.string.invitation_accepted))
                    target.fingerprint?.let { CopyValue(stringResource(R.string.device_fingerprint), it) }
                }
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.waiting_other))
            } else if (code != null) {
                if (peer != null) {
                    Text(state.signed?.name(peer.account) ?: peer.account.shortID(), style = MaterialTheme.typography.titleMedium)
                }
                Detail(if (friend) stringResource(R.string.compare_friend) else stringResource(R.string.compare_own))
                ComparisonDigits(code)
                SettingsToggle(stringResource(R.string.numbers_match), agrees, enabled = !locked && active) { agrees = it }
                if (friend) {
                    if (peer != null) {
                        Text(stringResource(R.string.fingerprint_prefix, peer.fingerprint.take(12)), fontFamily = FontFamily.Monospace)
                        Text(stringResource(R.string.account_prefix, peer.account.take(12)), fontFamily = FontFamily.Monospace)
                    }
                    Detail(stringResource(R.string.note_sync))
                    OutlinedTextField(label, ::changeLabel, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.private_label)) }, supportingText = { Text(stringResource(R.string.label_help)) },
                        keyboardOptions = friendLabelKeyboardOptions,
                        singleLine = true, enabled = !locked && active, isError = label.isNotEmpty() && !valid)
                    peer?.let { state.signed?.profiles?.get(it.account)?.name }?.takeIf { it.isNotBlank() }?.let { nickname ->
                        if (!Friend.validLabel(nickname.trim())) Detail(stringResource(R.string.shorten_private_note))
                        TextButton({ changeLabel(nickname) }, enabled = state.idle && label != nickname && active) {
                            Text(stringResource(R.string.use_nickname))
                        }
                    }
                    if (session.room != null) Detail(stringResource(R.string.save_both))
                } else {
                    if (session.kind == ComparisonKind.Authorize) {
                        Notice(stringResource(R.string.issue_consequence))
                    } else {
                        Detail(stringResource(R.string.save_candidate))
                        if (session.replacing == null && peer != null && state.accounts.any { it.id == peer.account && it.active != null })
                            Notice(stringResource(R.string.active_identity_notice))
                    }
                    Detail(stringResource(R.string.keep_devices_online))
                }
                session.replacing?.let { old ->
                    Notice(stringResource(R.string.replace_local))
                    CopyValue(stringResource(R.string.old_fingerprint), old.fingerprint)
                    SettingsToggle(stringResource(R.string.replace_staged), overwrite, enabled = !locked && active) { overwrite = it }
                }
                if (peer != null) {
                    TextButton({ expanded = !expanded }) {
                        Text(stringResource(if (expanded) R.string.collapse else R.string.details))
                    }
                    if (expanded) IdentityDetails(peer)
                }
            }
        }
    }, confirmButton = {
        if (code != null && !locked) Button({
            model.confirmComparison(session, label)
        // The issuer is checking an unsigned candidate. It has no DeviceRef until issuance.
        }, colors = if (session.replacing == null) ButtonDefaults.buttonColors() else
            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            enabled = !locked && active && (peer != null || session.kind == ComparisonKind.Authorize) &&
            agrees && state.idle && valid &&
            (session.replacing == null || overwrite) && (friend || state.clock.ready)) {
            Text(stringResource(when {
                friend -> R.string.verify_save
                session.replacing != null -> R.string.unlock_replace
                session.kind == ComparisonKind.Request -> R.string.confirm_and_save
                else -> R.string.approve_device
            }))
        }
    }, dismissButton = {
        TextButton(cancel) { Text(if (code == null || locked || !active) stringResource(R.string.cancel) else stringResource(R.string.does_not_match)) }
    }, icon = if (friend) R.drawable.ic_group else R.drawable.ic_qr)
}
