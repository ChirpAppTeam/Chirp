@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

@Composable
internal fun Welcome(activity: ComponentActivity, state: MainState, model: MainViewModel, open: (Page) -> Unit) {
    LogScreen(LogEvent.login)
    val site = state.site
    val available = state.siteReady
    val showTide = state.siteInput == null && state.proposed == null
    val sky = if (showTide) LocalTidePainting.current.sky else MaterialTheme.colorScheme.surface
    FormPane {
        Scaffold(topBar = {
            ScreenBar("", brand = true, containerColor = sky, actions = {
                FilledTonalIconButton({ model.editSite(); open(Page.LocalSettings) }, enabled = state.idle,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = .8f),
                        contentColor = MaterialTheme.colorScheme.onSurface)) {
                    Glyph(R.drawable.ic_tune, label = stringResource(R.string.settings))
                }
                Spacer(Modifier.width(8.dp))
            })
        }) { padding ->
            BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
                val wide = maxWidth >= 840.dp && maxHeight >= 360.dp
                val cover = when {
                    wide || maxHeight < 460.dp || !showTide -> 0.dp
                    available -> minOf(136.dp, maxHeight * .18f)
                    site != null -> minOf(308.dp, maxHeight * .36f)
                    else -> minOf(396.dp, maxHeight * .47f)
                }
                val viewport = maxHeight
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    if (wide) {
                        TideArtwork(TidePlacement.Welcome, Modifier.weight(1f).widthIn(max = 560.dp)
                            .fillMaxHeight().padding(24.dp).clip(MaterialTheme.shapes.extraLarge))
                    }
                    // Keep every form and picker at the same composition position while the
                    // keyboard appears, the last site changes or a connection is reviewed.
                    Layout(modifier = Modifier.then(if (wide) Modifier.weight(1.2f) else Modifier).widthIn(max = 560.dp)
                        .fillMaxHeight().verticalScroll(rememberScrollState()), content = {
                        if (cover > 0.dp) TideArtwork(TidePlacement.Welcome)
                        Column(Modifier.fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp))
                            .padding(horizontal = 24.dp, vertical = if (cover > 0.dp) 24.dp else 16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            ClockNotice(state.clock, model::retryClock)
                            if (!available || site == null) {
                                Connect(activity, state, model)
                            } else {
                                val returning = state.accountsUnavailable || state.accounts.isNotEmpty() || state.attempt != null
                                if (!returning) ItemHeading(stringResource(R.string.first_visit), stringResource(R.string.first_visit_help))
                                SiteRow(site, model::disconnect, state.idle)
                                SignIn(state, model)
                                var more by remember(site.key, returning) { mutableStateOf(!returning) }
                                if (!state.accountsUnavailable) SettingsGroup {
                                    if (returning) SettingRow(R.drawable.ic_account, stringResource(R.string.account_actions),
                                        onClick = { more = !more }, expanded = more)
                                    if (more) {
                                        if (returning) SettingsDivider()
                                        SettingRow(R.drawable.ic_person_add, stringResource(R.string.register), stringResource(R.string.register_hint),
                                            onClick = { open(Page.Register) }, enabled = state.idle)
                                        SettingsDivider()
                                        SettingRow(R.drawable.ic_qr, stringResource(R.string.pair_this), stringResource(R.string.pair_hint),
                                            onClick = { open(Page.Pair) }, enabled = state.idle)
                                        SettingsDivider()
                                        SettingRow(R.drawable.ic_key, stringResource(R.string.recover), stringResource(R.string.recover_hint),
                                            onClick = { open(Page.Recover) }, enabled = state.idle)
                                    }
                                }
                                TextButton(model::disconnect, Modifier.align(Alignment.CenterHorizontally), enabled = state.idle) {
                                    Text(stringResource(R.string.other_site))
                                }
                            }
                        }
                    }) { children, constraints ->
                        // Measure the form once. Clock warnings and a saved site use
                        // the extra sky first, keeping all connection options in view.
                        val form = children.last().measure(constraints.copy(minHeight = 0))
                        val height = (viewport.roundToPx() - form.height)
                            .coerceIn(minOf(cover, 136.dp).roundToPx(), cover.roundToPx())
                        val artwork = if (cover > 0.dp) children.first().measure(
                            Constraints.fixed(form.width, height + 32.dp.roundToPx())) else null
                        layout(form.width, constraints.constrainHeight(height + form.height)) {
                            artwork?.placeRelative(0, 0)
                            form.placeRelative(0, height)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SiteRow(site: Site, disconnect: () -> Unit, enabled: Boolean) {
    var details by remember { mutableStateOf(false) }
    SettingsGroup {
        SettingRow(R.drawable.ic_lock, site.authority, stringResource(R.string.verified_site), onClick = { details = true })
    }
    if (details) ChirpDialog({ details = false }, { Text(stringResource(R.string.server_details)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { SiteDetails(site) }
    }, confirmButton = { TextButton({ details = false }) { Text(stringResource(R.string.close)) } },
        dismissButton = { TextButton({ details = false; disconnect() }, enabled = enabled) { Text(stringResource(R.string.other_site)) } },
        icon = R.drawable.ic_lock)
}

@Composable
internal fun AccountReadNotice(state: MainState, model: MainViewModel) {
    val site = state.site ?: return
    Banner(stringResource(R.string.accounts_unavailable), stringResource(R.string.accounts_unavailable_detail), warning = true) {
        Button({ model.retryAccounts(site) }, enabled = !state.blocking) { Text(stringResource(R.string.reread_accounts)) }
    }
}

@Composable
private fun SignIn(state: MainState, model: MainViewModel) {
    if (state.accountsUnavailable) return AccountReadNotice(state, model)
    var select by remember { mutableStateOf(false) }
    val choice = state.choice
    if (state.interrupted) {
        Banner(stringResource(R.string.resume_title), stringResource(R.string.resume_help), R.drawable.ic_fingerprint) {
            Button(model::resumeLogin, enabled = state.clock.ready && state.idle) { Text(stringResource(R.string.resume_unlock)) }
        }
    }
    if (state.accounts.isNotEmpty()) {
        ItemHeading(stringResource(R.string.this_account))
        SettingsGroup {
            SettingRow(R.drawable.ic_account, choice?.id?.shortID() ?: stringResource(R.string.choose_local),
                when {
                    choice == null -> stringResource(R.string.choose_before_unlock)
                    choice.pending != null -> stringResource(R.string.pending_here)
                    else -> stringResource(R.string.choose_local)
                }, onClick = { select = true }, enabled = state.idle)
        }
        if (select) ReadOnlyDialog(stringResource(R.string.choose_local), { select = false }, R.drawable.ic_account) {
            val colors = MaterialTheme.colorScheme
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (row in state.accounts) {
                    val chosen = row.id == state.selected
                    Row(
                        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                            .background(if (chosen) colors.primaryContainer else colors.surface)
                            .selectable(chosen, enabled = state.idle, role = Role.RadioButton) {
                                select = false
                                if (!chosen) model.selectAccount(row.id)
                            }.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(chosen, onClick = null, enabled = state.idle)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(if (row.pending != null) R.string.pending_here else R.string.saved_identity),
                                style = MaterialTheme.typography.labelLarge, color = colors.primary)
                            Text(row.id.groupedID(), fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
                        }
                    }
                }
            }
        }
        val pending = choice?.pending
        if (pending != null) PendingIdentity(pending, state, model)
        choice?.active?.let { slot ->
            if (slot == state.promoted) Notice(stringResource(R.string.sign_in_saved_identity))
            if (state.attempt?.savedIn(state.accounts) == slot)
                CopyValue(stringResource(R.string.last_paired_device), slot.device, share = true)
            LoginButton(if (pending != null) stringResource(R.string.use_active) else stringResource(R.string.unlock_sign_in), state, model, slot)
        }
    }
    state.attempt?.let {
        if (it.savedIn(state.accounts)?.account != state.selected || state.selected == null) AttemptNotice(it, state, model)
    }
}

@Composable
private fun LoginButton(label: String, state: MainState, model: MainViewModel, slot: IdentitySlot) {
    var confirm by remember(slot) { mutableStateOf(false) }
    val launch = state.launchConfirmation == slot
    val close = { confirm = false; if (launch) model.dismissLaunch() }
    WideButton(label, R.drawable.ic_fingerprint, state.clock.ready && state.idle) { confirm = true }
    if (confirm || launch) Decision(label, stringResource(R.string.sign_in), close, {
        close()
        model.login(slot)
    }, enabled = state.idle && state.clock.ready, icon = R.drawable.ic_fingerprint) {
        val form = slot.application?.takeIf { slot.pending }
        if (form != null && (state.receipt?.id != form.id || state.receipt.state != "approved")) {
            Text(stringResource(if (form.registering) R.string.check_activation_effect else R.string.check_recovery_effect))
        }
        Text(stringResource(R.string.sign_in_effect))
        ReplacingActiveIdentity(state, slot)
        if (form != null) CopyValue(stringResource(R.string.request_id), form.id)
        CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
    }
}

@Composable
internal fun PendingIdentity(slot: IdentitySlot, state: MainState, model: MainViewModel) {
    val request = slot.application
    val receipt = state.receipt?.takeIf { it.id == request?.id }
    val missing = state.missing == slot
    var discard by remember(slot) { mutableStateOf(false) }
    var retry by remember(slot) { mutableStateOf(false) }
    var newName by remember(slot) { mutableStateOf(request?.name.orEmpty()) }
    var correction by remember(slot) { mutableStateOf<String?>(null) }
    val correcting = request?.correcting == true
    SettingsCard {
        val status = when {
            request == null -> stringResource(R.string.paired_pending)
            correcting -> stringResource(R.string.correct_registration)
            missing -> stringResource(R.string.not_found_request)
            receipt?.state == "pending" -> stringResource(R.string.pending_review)
            receipt?.state == "approved" -> stringResource(R.string.request_approved)
            receipt?.state == "rejected" -> stringResource(R.string.request_rejected)
            else -> stringResource(R.string.request_unconfirmed)
        }
        Text(status, style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
        if (receipt?.state == "pending") Detail(stringResource(R.string.pending_instructions))
        if (receipt?.state == "approved") Detail(stringResource(R.string.approved_instructions))
        if (request != null && !correcting && receipt == null && !missing)
            Detail(stringResource(R.string.check_before_retry))
        if (request != null) {
            val name = receipt?.name ?: request.name
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Detail(stringResource(if (request.registering) R.string.registration_request else R.string.recovery_request))
                if (name != null) Text(name, style = MaterialTheme.typography.titleSmall)
            }
        }
        if (request == null && state.attempt?.savedIn(state.accounts) == slot)
            CopyValue(stringResource(R.string.last_paired_device), slot.device, share = true)
        // Put the next action above the full identifiers. The login and correction
        // confirmations still present the device fingerprint before submission.
        if (state.canSignIn(slot))
            LoginButton(stringResource(when {
                request != null && receipt?.state != "approved" -> R.string.check_and_sign_in
                request?.registering == true -> R.string.activate
                state.attempt?.savedIn(state.accounts) == slot -> R.string.pair_login
                else -> R.string.use_saved_device
            }), state, model, slot)
        if (correcting) {
            Detail(stringResource(R.string.correct_registration_help))
            FieldsWithActions {
                NicknameField(newName) { newName = it }
                Button({ correction = newName.trim() },
                    enabled = state.idle && validName(newName.trim()) && newName.trim() != request.name) {
                    Text(stringResource(R.string.confirm_nickname))
                }
            }
        } else if (request != null && receipt?.state != "rejected") {
            Actions {
                if (missing) TextButton({ retry = true }, enabled = state.idle) { Text(stringResource(R.string.retry_original)) }
                OutlinedButton({ model.checkRequest(slot) }, enabled = state.idle) { Text(stringResource(R.string.check_original)) }
            }
        }
        if (request != null) CopyValue(stringResource(R.string.request_id), request.id, share = receipt != null)
        CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint, share = receipt != null)
        if (request?.registering != true || missing || correcting || receipt?.state == "rejected") {
            TextButton({ discard = true }, enabled = state.idle) { Text(stringResource(R.string.discard_staged), color = MaterialTheme.colorScheme.error) }
        }
    }
    correction?.let { name ->
        Decision(stringResource(R.string.submit_correction), stringResource(R.string.submit), { correction = null }, {
            correction = null
            model.correctName(slot, name)
        }, enabled = state.idle && correcting, icon = R.drawable.ic_fingerprint) {
            Text(name, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.correct_registration_help))
            request?.let { CopyValue(stringResource(R.string.request_id), it.id) }
            CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
        }
    }
    if (retry) Decision(stringResource(R.string.retry_original), stringResource(R.string.submit), { retry = false },
        { retry = false; model.checkRequest(slot, true) }, enabled = state.idle && missing && !correcting) {
        Text(stringResource(R.string.retry_original_effect))
        request?.let { CopyValue(stringResource(R.string.request_id), it.id) }
    }
    if (discard) Decision(stringResource(R.string.discard_staged), stringResource(R.string.discard), { discard = false }, {
        discard = false
        model.forget(slot)
    }, enabled = state.idle && (request?.registering != true || missing || correcting || receipt?.state == "rejected"), danger = true) {
        Text(stringResource(R.string.discard_staged_effect))
        CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
    }
}
