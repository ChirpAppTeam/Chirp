@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
        state.site?.let { StatusPill(it.authority, ChirpTone.Neutral, icon = R.drawable.ic_lock) }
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
                Note(R.drawable.ic_shield, stringResource(R.string.pair_step_two))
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
private fun ComparisonDigits(code: String, inRoom: Boolean = false) {
    val groups = code.split('-')
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = maxWidth / LocalDensity.current.fontScale
            val stacked = width < if (inRoom) 208.dp else 260.dp
            val size = if (inRoom && !stacked && width < 260.dp) 23.sp else 28.sp
            val tiles: @Composable (Modifier) -> Unit = { tile ->
                groups.forEachIndexed { index, segment ->
                    val group = stringResource(R.string.sas_group, index + 1)
                    val highContrast = LocalChirpPalette.current.highContrast
                    Surface(
                        tile,
                        shape = RoundedCornerShape(if (inRoom) 14.dp else 16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        border = if (highContrast) BorderStroke(1.dp, LocalChirpTones.current.blue.border) else null,
                    ) {
                        Column(Modifier.padding(vertical = if (inRoom) 12.dp else 8.dp).clearAndSetSemantics {
                            contentDescription = group + ", " + segment.toList().joinToString(" ")
                        }, horizontalAlignment = Alignment.CenterHorizontally) {
                            if (!inRoom) Text(group, style = MaterialTheme.typography.labelMedium)
                            Text(segment, fontFamily = FontFamily.Monospace, fontSize = size, lineHeight = 34.sp,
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
                LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
                Text(stringResource(R.string.confirming))
            } else if (session.step == ComparisonStep.Waiting) {
                if (session.qr != null) {
                    Detail(stringResource(R.string.pair_only_myself))
                    ShowPairingQr(session.qr, session.deadline)
                }
                LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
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
internal fun VerificationAction(
    row: VerificationRow, state: MainState, open: (VerificationChoice) -> Unit, modifier: Modifier = Modifier,
) {
    val choice = row.choice ?: return
    val resume = row.action == CheckAction.Resume
    if (state.comparison != null && !resume) return
    val enabled = if (resume) state.comparison?.minimized == true && secondsUntil(state.comparison.deadline) > 0
        else !state.blocking
    val select = { open(choice) }
    val label = when (row.action) {
        CheckAction.Review -> return InvitationNotice(choice, enabled, modifier, select)
        CheckAction.Repeat -> R.string.sas_again
        CheckAction.Resume -> R.string.sas_resume
        CheckAction.Start -> R.string.sas_start
    }
    key(choice.target, choice.invitation?.id, row.action) {
        val colors = MaterialTheme.colorScheme
        Button(
            select, modifier.semantics { stateDescription = choice.author.deviceName() }, enabled,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            colors = if (row.action == CheckAction.Repeat) ButtonDefaults.buttonColors(
                containerColor = colors.secondaryContainer, contentColor = colors.primary,
            ) else ButtonDefaults.buttonColors(),
        ) {
            Text(stringResource(label))
        }
    }
}

@Composable
internal fun InvitationNotice(
    choice: VerificationChoice, enabled: Boolean, modifier: Modifier = Modifier, open: () -> Unit,
) {
    val invitation = stringResource(R.string.sas_invited, choice.author.deviceName())
    val colors = MaterialTheme.colorScheme
    key(choice.target, choice.invitation?.id) {
        Button(
            onClick = open,
            enabled = enabled,
            modifier = modifier.semantics { stateDescription = invitation },
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.tertiaryFixedDim,
                contentColor = colors.onTertiaryFixed,
            ),
            shape = MaterialTheme.shapes.small,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Glyph(R.drawable.ic_invitation, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.sas_review), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Cover just the room panes. Outside taps postpone the check and never accept or reject it. */
@Composable
internal fun VerificationOverlay(hinges: List<HingeInfo>, dismiss: () -> Unit, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val hide by rememberUpdatedState(dismiss)
    val overlayShape = RoundedCornerShape(26.dp)
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().background(colors.scrim.copy(alpha = .32f))
            .pointerInput(Unit) { detectTapGestures { hide() } })
        FormPane(hinges) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val compact = maxHeight < 340.dp
                val inset = if (maxWidth < 360.dp) 12.dp else 20.dp
                Surface(
                    modifier = Modifier
                        .padding(horizontal = inset, vertical = if (compact) 4.dp else 16.dp)
                        .widthIn(max = 432.dp)
                        .fillMaxWidth()
                        .chirpShadow(overlayShape, elevation = 14.dp)
                        .semantics { isTraversalGroup = true },
                    shape = overlayShape,
                    color = colors.surfaceContainerLow,
                    contentColor = colors.onSurface,
                    border = palette.cardBorder,
                ) {
                    Column(
                        Modifier.padding(horizontal = inset).dialogScroll(colors.surfaceContainerLow)
                            .padding(vertical = if (compact) 8.dp else 18.dp),
                        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp),
                    ) { content() }
                }
            }
        }
    }
}

@Composable
private fun VerificationPeer(
    author: RoomAuthor, state: MainState, invitation: String?, actions: (@Composable RowScope.() -> Unit)? = null,
) {
    var expanded by remember(author.entry, author.fingerprint) { mutableStateOf(false) }
    val disclosure = stringResource(if (expanded) R.string.settings_expanded else R.string.settings_collapsed)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clip(MaterialTheme.shapes.medium)
                .clickable(onClickLabel = stringResource(R.string.member_details)) { expanded = !expanded }
                .semantics { stateDescription = disclosure }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RoomAvatar(state, author, 42)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(author.shortName(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                if (author.label != null && author.nickname.isNotEmpty() && author.nickname != author.label) {
                    Text(stringResource(R.string.site_nickname, author.nickname), style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant, maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(author.platformName(), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    if (actions == null) author.fingerprint?.let { hash ->
                        Text(" · " + stringResource(R.string.fingerprint_prefix, hash.take(12)),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Glyph(R.drawable.ic_expand_more, Modifier.size(18.dp).rotate(if (expanded) 180f else 0f), tint = colors.onSurfaceVariant)
        }
        actions?.invoke(this)
    }
    if (expanded) {
        StatusPill(author.statusLabel(), author.statusTone())
        author.Identifiers()
        if (invitation != null) CopyValue(stringResource(R.string.sas_invitation_id), invitation)
        if (actions == null) HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
    }
}

@Composable
internal fun ReviewVerification(choice: VerificationChoice, state: MainState, model: MainViewModel, dismiss: () -> Unit) {
    val invite = choice.invitation
    val title = stringResource(if (invite == null) R.string.sas_invite else R.string.sas_accept_question)
    Text(title, Modifier.semantics { heading(); paneTitle = title }, style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold)
    VerificationPeer(choice.author, state, invite?.id)
    Note(R.drawable.ic_clock, stringResource(R.string.sas_ten_minutes))
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically) {
        if (invite != null) TextButton({ model.startVerification(choice, decline = true) }, enabled = state.idle,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
            Text(stringResource(R.string.sas_decline))
        }
        TextButton(dismiss) {
            Text(stringResource(if (invite == null) R.string.cancel else R.string.sas_later))
        }
        Button({ model.startVerification(choice) }, enabled = !state.blocking, shape = MaterialTheme.shapes.medium,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(if (invite == null) R.string.sas_start else R.string.sas_accept))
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

@Composable
internal fun RoomComparison(
    shown: Comparison, ready: Boolean, state: MainState, model: MainViewModel, edit: (Comparison, String, Boolean) -> Unit,
) {
    val choice = shown.room ?: return
    val time = secondsUntil(shown.deadline)
    val compare = shown.step == ComparisonStep.Compare && shown.code != null && time > 0
    val valid = Friend.validLabel(shown.note.trim())
    val typing = WindowInsets.isImeVisible
    val title = stringResource(when {
        time <= 0 -> R.string.verification_ended
        !ready -> R.string.sas_rebuilding
        compare -> R.string.verification_ready
        shown.step == ComparisonStep.Waiting -> R.string.verification_pending
        else -> R.string.sas_wait_confirm
    })
    // Keep the scroll position and editing focus while the IME animates. The room header takes over Hide.
    VerificationPeer(choice.author, state, shown.id) {
        if (!typing) {
            TextButton({ edit(shown, shown.note, true) }) { Text(stringResource(R.string.minimize_verification)) }
            IconButton({ model.cancelComparison(shown.id) }) {
                Glyph(R.drawable.ic_close, Modifier.size(20.dp), label = stringResource(R.string.sas_cancel))
            }
        }
    }
    HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.weight(1f).semantics { heading(); liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (!typing && time > 0) {
            Glyph(R.drawable.ic_clock, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            ComparisonClock(shown, time)
        }
    }
    if (compare && ready) {
        ComparisonDigits(checkNotNull(shown.code), inRoom = true)
        Detail(stringResource(R.string.sas_compare))
        OutlinedTextField(
            shown.note, { edit(shown, it, false) }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(stringResource(R.string.private_label)) }, isError = !valid,
            shape = MaterialTheme.shapes.medium,
            colors = chirpInputColors(),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
            supportingText = if (valid) null else ({ Text(stringResource(R.string.label_help)) }),
        )
    } else if (time > 0) LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
    if (compare) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            ChirpSoftButton({ model.mismatch(shown) }, enabled = ready, danger = true,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                Text(stringResource(R.string.sas_mismatch))
            }
            Button({ model.confirmFriend(shown) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.medium, enabled = ready && valid,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                Glyph(R.drawable.ic_check, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.sas_match))
            }
        }
    }
    if (choice.invitation != null) Detail(stringResource(R.string.sas_ten_minutes))
}
