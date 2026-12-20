@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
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

@Composable
internal fun NewDevice(state: MainState, model: MainViewModel, back: () -> Unit) {
    LogScreen(LogEvent.pairingRequest)
    SettingsPage(stringResource(R.string.pair_this), back) {
        state.site?.let { Note(R.drawable.ic_lock, it.authority) }
        ClockNotice(state.clock, model::retryClock)
        val attempt = state.attempt
        val pickup = state.pickup
        if (state.accountsUnavailable) {
            AccountReadNotice(state, model)
        } else if (pickup != null || attempt != null) {
            if (pickup != null) PickupNotice(pickup, state, model)
            if (attempt != null) AttemptNotice(attempt, state, model)
        } else {
            ItemHeading(stringResource(R.string.new_device_title), stringResource(R.string.pair_my_devices))
            SettingsCard {
                Note(R.drawable.ic_qr, stringResource(R.string.pair_step_one))
                Note(R.drawable.ic_fingerprint, stringResource(R.string.pair_step_two))
                Note(R.drawable.ic_lock, stringResource(R.string.pair_step_three))
            }
            WideButton(stringResource(R.string.create_pair_qr), R.drawable.ic_qr, enabled = state.idle && state.clock.ready, click = model::requestDevice)
        }
    }
}

@Composable
internal fun PickupNotice(pickup: PairingPickupSummary, state: MainState, model: MainViewModel) {
    var discard by remember(pickup) { mutableStateOf(false) }
    Banner(stringResource(R.string.resume_pairing_title), stringResource(R.string.resume_pairing_detail), R.drawable.ic_qr) {
        CopyValue(stringResource(R.string.account_id), pickup.account, share = true)
        CopyValue(stringResource(R.string.last_paired_device), pickup.device, share = true)
        Actions {
            Button({ model.collectPickup(pickup) }, enabled = !state.blocking && state.clock.ready) {
                Text(stringResource(R.string.collect_certificate))
            }
            TextButton({ discard = true }, enabled = !state.blocking) {
                Text(stringResource(R.string.discard_pickup), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (discard) Decision(
        title = stringResource(R.string.discard_pickup_title),
        action = stringResource(R.string.discard),
        dismiss = { discard = false },
        confirm = {
            discard = false
            model.discardPickup(pickup)
        },
        enabled = !state.blocking,
        danger = true,
        icon = R.drawable.ic_delete,
    ) {
        Text(stringResource(R.string.discard_pickup_detail))
        CopyValue(stringResource(R.string.last_paired_device), pickup.device)
    }
}

@Composable
internal fun AttemptNotice(attempt: PairingAttempt, state: MainState, model: MainViewModel) {
    if (state.accountsUnavailable) return AccountReadNotice(state, model)
    val saved = attempt.savedIn(state.accounts)
    val site = state.site ?: return
    val hasPickup = state.pickup != null
    var dismiss by remember(site, attempt, saved) { mutableStateOf(false) }
    var login by remember(site, attempt, saved) { mutableStateOf(false) }
    var autoSignIn by remember(site, attempt, saved, state.lastLogin) {
        mutableStateOf(saved?.let { LaunchLoginGate.defaultFor(site, it, state.lastLogin) } ?: true)
    }
    val acknowledge = stringResource(if (saved == null) R.string.reviewed else R.string.clear_reminder_action)
    if (saved != null) {
        Banner(stringResource(R.string.paired_pending), stringResource(R.string.login_new_device), R.drawable.ic_check) {
            CopyValue(stringResource(R.string.account_id), attempt.account, share = true)
            CopyValue(stringResource(R.string.last_paired_device), attempt.device, share = true)
            Actions {
                Button({ login = true }, enabled = !state.blocking && state.clock.ready) { Text(stringResource(R.string.pair_login)) }
                if (!hasPickup) TextButton({ dismiss = true }, enabled = !state.blocking) { Text(acknowledge) }
            }
        }
        if (login) Decision(stringResource(R.string.pair_login), stringResource(R.string.sign_in), { login = false }, {
            login = false
            model.loginPaired(attempt, saved, autoSignIn)
        }, enabled = state.idle && state.clock.ready, icon = R.drawable.ic_fingerprint) {
            Text(stringResource(R.string.sign_in_effect))
            ReplacingActiveIdentity(state, saved)
            SettingsToggle(stringResource(R.string.auto_sign_in_next_time), autoSignIn, enabled = state.idle) {
                autoSignIn = it
            }
            Detail(stringResource(R.string.auto_sign_in_hint))
            CopyValue(stringResource(R.string.account_id), saved.account)
            CopyValue(stringResource(R.string.device_fingerprint), saved.fingerprint)
        }
    } else Banner(
        stringResource(R.string.check_pairing),
        stringResource(if (hasPickup) R.string.collect_certificate_above else R.string.check_pairing_detail),
        warning = !hasPickup,
    ) {
        CopyValue(stringResource(R.string.account_id), attempt.account, share = true)
        CopyValue(stringResource(R.string.last_paired_device), attempt.device, share = true)
        if (!hasPickup) TextButton({ dismiss = true }, enabled = !state.blocking) { Text(acknowledge) }
    }
    if (dismiss) Decision(stringResource(R.string.clear_reminder), acknowledge, { dismiss = false }, {
        dismiss = false
        model.dismissAttempt(site, attempt, saved)
    }, enabled = !state.blocking) {
        Text(stringResource(if (saved == null) R.string.clear_reminder_detail else R.string.clear_saved_reminder_detail))
        CopyValue(stringResource(R.string.last_paired_device), attempt.device)
    }
}

@Composable
internal fun VerificationStrip(session: Comparison, bottom: Boolean, cancel: () -> Unit, open: () -> Unit) {
    if (session.kind == ComparisonKind.Friend) return
    val palette = MaterialTheme.colorScheme
    val time = secondsUntil(session.deadline)
    val area = Modifier.then(if (bottom) Modifier.navigationBarsPadding() else Modifier)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        .heightIn(min = 52.dp)
    if (time <= 0) {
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
            Text(clockDuration(time), style = MaterialTheme.typography.labelLarge)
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

@Composable
private fun ComparisonDigits(code: String) {
    val groups = code.split('-')
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth / LocalDensity.current.fontScale < 260.dp
            val tiles: @Composable (Modifier) -> Unit = { tile ->
                groups.forEachIndexed { index, segment ->
                    val group = stringResource(R.string.sas_group, index + 1)
                    Surface(tile, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
                        Column(Modifier.padding(vertical = 8.dp).clearAndSetSemantics {
                            contentDescription = group + ", " + segment.toList().joinToString(" ")
                        }, horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(group, style = MaterialTheme.typography.labelMedium)
                            Text(segment, fontFamily = FontFamily.Monospace, fontSize = 28.sp, lineHeight = 34.sp,
                                fontWeight = FontWeight.Bold, letterSpacing = .5.sp, softWrap = false)
                        }
                    }
                }
            }
            if (stacked) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { tiles(Modifier.fillMaxWidth()) }
            else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { tiles(Modifier.weight(1f)) }
        }
    }
}

@Composable
internal fun CompareDevices(state: MainState, model: MainViewModel, minimize: (() -> Unit)? = null) {
    val session = state.comparison ?: return
    val code = session.code
    val title = when (session.kind) {
        ComparisonKind.Request -> stringResource(R.string.pair_this)
        ComparisonKind.Authorize -> stringResource(R.string.authorize_device)
        ComparisonKind.Friend -> return
    }
    val peer = session.peer
    val time = secondsUntil(session.deadline)
    val active = time > 0
    var agrees by remember(session.id, code, peer, session.replacing, active) { mutableStateOf(false) }
    var overwrite by remember(session.id, code, peer, session.replacing, active) { mutableStateOf(false) }
    var expanded by remember(session.id, code, peer) { mutableStateOf(false) }
    val locked = session.step == ComparisonStep.Confirming
    val cancel = { model.cancelComparison(session.id) }
    ChirpDialog(cancel, { Text(title) }, status = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ConfirmationDeadline(time)
            }
            if (minimize != null) TextButton(minimize) { Text(stringResource(R.string.minimize_verification)) }
        }
    }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ClockNotice(state.clock, model::retryClock)
            if (locked) {
                code?.let { ComparisonDigits(it) }
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.confirming))
            } else if (session.step == ComparisonStep.Waiting) {
                if (session.qr != null) {
                    Detail(stringResource(R.string.pair_only_myself))
                    ShowPairingQr(session.qr, session.deadline)
                }
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.waiting_other))
            } else if (code != null) {
                if (peer != null) {
                    Text(state.signed?.name(peer.account) ?: peer.account.shortID(), style = MaterialTheme.typography.titleMedium)
                }
                Detail(stringResource(R.string.compare_own))
                ComparisonDigits(code)
                SettingsToggle(stringResource(R.string.numbers_match), agrees, enabled = !locked && active) { agrees = it }
                if (session.kind == ComparisonKind.Authorize) {
                    Notice(stringResource(R.string.issue_consequence))
                } else {
                    Detail(stringResource(R.string.save_candidate))
                    if (session.replacing == null && peer != null && state.accounts.any { it.id == peer.account && it.active != null })
                        Notice(stringResource(R.string.active_identity_notice))
                }
                Detail(stringResource(R.string.keep_devices_online))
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
            model.confirmComparison(session)
        // The issuer is checking an unsigned candidate. It has no DeviceRef until issuance.
        }, colors = if (session.replacing == null) ButtonDefaults.buttonColors() else
            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            enabled = !locked && active && (peer != null || session.kind == ComparisonKind.Authorize) &&
            agrees && state.idle &&
            (session.replacing == null || overwrite) && state.clock.ready) {
            Text(stringResource(when {
                session.replacing != null -> R.string.unlock_replace
                session.kind == ComparisonKind.Request -> R.string.confirm_and_save
                else -> R.string.approve_device
            }))
        }
    }, dismissButton = {
        TextButton(cancel) { Text(if (code == null || locked || !active) stringResource(R.string.cancel) else stringResource(R.string.does_not_match)) }
    }, icon = R.drawable.ic_qr)
}

@Composable
internal fun VerificationAction(row: VerificationRow, state: MainState, open: (VerificationChoice) -> Unit) {
    val choice = row.choice ?: return
    val resume = row.action == CheckAction.Resume
    if (state.comparison != null && !resume) return
    val enabled = if (resume) state.comparison?.minimized == true && secondsUntil(state.comparison.deadline) > 0
        else !state.blocking
    key(choice.target, choice.invitation?.id, row.action) {
        val select = { open(choice) }
        val modifier = Modifier.semantics { stateDescription = choice.author.deviceName() }
        when (row.action) {
            CheckAction.Accept -> Button(select, modifier, enabled, colors = ButtonDefaults.buttonColors(
                containerColor = roomCaution().first, contentColor = roomCaution().second)) { Text(stringResource(R.string.sas_accept)) }
            CheckAction.Repeat -> OutlinedButton(select, modifier, enabled) { Text(stringResource(R.string.sas_again)) }
            CheckAction.Resume -> Button(select, modifier, enabled) { Text(stringResource(R.string.sas_resume)) }
            CheckAction.Start -> Button(select, modifier, enabled) { Text(stringResource(R.string.sas_start)) }
        }
    }
}

@Composable
internal fun InvitationNotice(choice: VerificationChoice, enabled: Boolean, open: () -> Unit) {
    val invitation = stringResource(R.string.sas_invited, choice.author.deviceName())
    key(choice.invitation?.id) {
        FilledTonalButton(open, enabled = enabled, modifier = Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
            stateDescription = invitation
        }, contentPadding = PaddingValues(horizontal = 8.dp), colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = roomCaution().first, contentColor = roomCaution().second)) {
            Text(stringResource(R.string.sas_review), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun ReviewVerification(choice: VerificationChoice, state: MainState, model: MainViewModel) {
    val invite = choice.invitation
    val later = { model.reviewVerification(null) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(if (invite == null) R.string.sas_invite else R.string.sas_accept_question),
                Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            choice.author.Summary()
            Detail(stringResource(R.string.sas_ten_minutes))
            choice.author.IdentityDisclosure()
            Actions {
                Button({ model.startVerification(choice) }, enabled = !state.blocking) {
                    Text(stringResource(if (invite == null) R.string.sas_start else R.string.sas_accept))
                }
                TextButton(later) { Text(stringResource(if (invite == null) R.string.cancel else R.string.sas_later)) }
                if (invite != null) TextButton({ model.startVerification(choice, decline = true) }, enabled = state.idle) {
                    Text(stringResource(R.string.sas_decline))
                }
            }
            if (invite != null) CopyValue(stringResource(R.string.sas_invitation_id), invite.id)
        }
    }
}

// A received invitation exposes no server start time. Label the local upper bound.
@Composable
internal fun ComparisonClock(shown: Comparison, remaining: Long = secondsUntil(shown.deadline)) {
    Text(if (shown.room?.invitation == null) clockDuration(remaining)
        else stringResource(R.string.sas_at_most, clockDuration(remaining)),
        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
}

/** This replaces just the scrollable pane, leaving the live risk and the call deck in place. */
@Composable
internal fun RoomComparison(
    shown: Comparison, ready: Boolean, model: MainViewModel, edit: (Comparison, String, Boolean) -> Unit,
) {
    val choice = shown.room ?: return
    val time = secondsUntil(shown.deadline)
    val compare = shown.step == ComparisonStep.Compare && shown.code != null && time > 0
    val valid = Friend.validLabel(shown.note.trim())
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val typing = WindowInsets.isImeVisible
        Column(Modifier.widthIn(max = 540.dp).fillMaxWidth().padding(horizontal = 16.dp)) {
            // While editing on a short screen the room header takes over Hide.
            // Leave the whole remaining viewport to the focused field.
            if (!typing) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(choice.author.shortName(), Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(choice.author.platformName(), style = MaterialTheme.typography.labelMedium)
                }
                ComparisonClock(shown, time)
                TextButton({ edit(shown, shown.note, true) }) { Text(stringResource(R.string.minimize_verification)) }
                IconButton({ model.cancelComparison(shown.id) }) {
                    Glyph(R.drawable.ic_close, label = stringResource(R.string.sas_cancel))
                }
            }
            HorizontalDivider()
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val step = when {
                    time <= 0 -> R.string.verification_ended
                    !ready -> R.string.sas_rebuilding
                    compare -> R.string.verification_ready
                    shown.step == ComparisonStep.Waiting -> R.string.waiting_other
                    else -> R.string.sas_wait_confirm
                }
                Text(stringResource(step), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleMedium)
                if (ready && compare) {
                    ComparisonDigits(checkNotNull(shown.code))
                    Detail(stringResource(R.string.sas_compare))
                    OutlinedTextField(shown.note, { edit(shown, it, false) }, Modifier.fillMaxWidth(),
                        singleLine = true, label = { Text(stringResource(R.string.private_label)) }, isError = !valid,
                        supportingText = if (typing && valid) null else ({ Text(stringResource(R.string.label_help)) }))
                } else if (time > 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (compare) {
                    Button({ model.confirmFriend(shown) }, Modifier.fillMaxWidth(), enabled = ready && valid) {
                        Text(stringResource(R.string.sas_match))
                    }
                    OutlinedButton({ model.mismatch(shown) }, Modifier.fillMaxWidth(), enabled = ready) {
                        Text(stringResource(R.string.sas_mismatch), color = MaterialTheme.colorScheme.error)
                    }
                }
                if (choice.invitation != null) Detail(stringResource(R.string.sas_ten_minutes))
                SettingsDisclosure(R.drawable.ic_fingerprint, stringResource(R.string.member_details), null) {
                    choice.author.Summary()
                    IdentityDetails(choice.target.peer)
                    CopyValue(stringResource(R.string.sas_invitation_id), shown.id)
                }
            }
        }
    }
}
