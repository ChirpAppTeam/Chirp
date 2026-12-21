@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*

private enum class WelcomeStep { Saved, Connect, Accounts }

@Composable
internal fun Welcome(activity: ComponentActivity, state: MainState, model: MainViewModel, open: (Page) -> Unit) {
    LogScreen(LogEvent.login)
    val site = state.site
    val available = state.siteReady
    val showSavedCard = !available && state.proposed == null && !state.choosingSite && state.lastLogin != null
    val showTide = state.proposed == null
    val sky = if (showTide) LocalTidePainting.current.sky else MaterialTheme.colorScheme.surface
    var confirmLogin by remember(site?.key, state.accounts) { mutableStateOf<IdentitySlot?>(null) }

    if (available) {
        BackHandler(state.idle && confirmLogin == null && state.receiptNotice == null &&
            state.discardReview == null && state.missingResubmit == null) {
            model.disconnect()
        }
    }

    val step = when {
        available && site != null -> WelcomeStep.Accounts
        showSavedCard -> WelcomeStep.Saved
        else -> WelcomeStep.Connect
    }

    FormPane {
        Scaffold(topBar = {
            ScreenBar("", brand = true, containerColor = sky, actions = {
                FilledTonalIconButton({ model.editSite(); open(Page.LocalSettings) }, enabled = state.idle,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = .84f),
                        contentColor = MaterialTheme.colorScheme.onSurface)) {
                    Glyph(R.drawable.ic_tune, label = stringResource(R.string.settings))
                }
                Spacer(Modifier.width(8.dp))
            })
        }) { padding ->
            // The connection dialog handles its own keyboard. Keep the artwork behind it still.
            val content = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            BoxWithConstraints(if (step == WelcomeStep.Connect) content else content.imePadding()) {
                val wide = maxWidth >= 840.dp && maxHeight >= 360.dp
                val cover = when {
                    wide || maxHeight < 460.dp || !showTide -> 0.dp
                    available -> minOf(120.dp, maxHeight * .15f)
                    showSavedCard -> minOf(240.dp, maxHeight * .30f)
                    else -> minOf(380.dp, maxWidth * .9f, maxHeight * .46f)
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
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                            .padding(horizontal = 24.dp, vertical = if (cover > 0.dp) 24.dp else 16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            ClockNotice(state.clock, model::retryClock)
                            AnimatedContent(
                                targetState = step,
                                transitionSpec = {
                                    (fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                                        slideInVertically(tween(200, easing = FastOutSlowInEasing)) { it / 16 }) togetherWith
                                        fadeOut(tween(140))
                                },
                                label = "Welcome step",
                            ) { current ->
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    when (current) {
                                        WelcomeStep.Accounts -> if (site != null) {
                                            ConnectedAccountPicker(site, state, model, open) { slot ->
                                                confirmLogin = slot
                                            }
                                        }
                                        WelcomeStep.Saved -> state.lastLogin?.let { saved ->
                                            SavedLoginView(activity, saved, state, model)
                                        }
                                        WelcomeStep.Connect -> Connect(activity, state, model)
                                    }
                                }
                            }
                        }
                    }) { children, constraints ->
                        // Measure the form once. Clock warnings and a saved site use
                        // the extra sky first, keeping all connection options in view.
                        val form = children.last().measure(constraints.copy(minHeight = 0))
                        val height = (viewport.roundToPx() - form.height)
                            .coerceIn(minOf(cover, 120.dp).roundToPx(), cover.roundToPx())
                        val artwork = if (cover > 0.dp) children.first().measure(
                            Constraints.fixed(form.width, height + 28.dp.roundToPx())) else null
                        layout(form.width, constraints.constrainHeight(height + form.height)) {
                            artwork?.placeRelative(0, 0)
                            form.placeRelative(0, height)
                        }
                    }
                }
            }
        }
    }

    if (site != null) {
        confirmLogin?.let { target ->
            LoginConfirmDialog(site, target, state, model) { confirmLogin = null }
        }
        state.receiptNotice?.takeIf { it.site == site && state.idle }?.let { notice ->
            ReceiptNoticeDialog(notice, state, onDismiss = model::dismissReceiptNotice) { slot ->
                model.dismissReceiptNotice()
                confirmLogin = slot
            }
        }
        state.missingResubmit?.takeIf { state.idle }?.let { missing ->
            MissingResubmitDialog(missing, state, model)
        }
        state.discardReview?.takeIf { it.site == site && state.idle }?.let { review ->
            DiscardReviewDialog(review, state, model)
        }
    }
}

@Composable
private fun SavedLoginView(activity: ComponentActivity, saved: SavedLogin, state: MainState, model: MainViewModel) {
    val lan = rememberLocalNetwork(activity) { model.continueSaved(saved, automatic = false) }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = .55f))
                .padding(5.dp),
        ) {
            SavedPortrait(saved.slot.account, saved.slot.displayName, saved.avatarPng, size = 86.dp)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                saved.slot.displayName,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Glyph(R.drawable.ic_lock, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    saved.site.authority,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (lan.denied) Notice(stringResource(R.string.lan_connection_denied), icon = R.drawable.ic_link)
        Spacer(Modifier.height(4.dp))
        WideButton(
            stringResource(R.string.continue_saved_login),
            R.drawable.ic_lock,
            enabled = state.idle && state.clock.ready,
        ) {
            if (saved.site.needsLocalAccess && !activity.hasLocalAccess()) lan.ask()
            else model.continueSaved(saved, automatic = false)
        }
        TextButton({ model.showSiteChooser(true) }, enabled = state.idle) {
            Text(stringResource(R.string.switch_site_or_account))
        }
    }
}

@Composable
private fun ConnectedAccountPicker(
    site: Site,
    state: MainState,
    model: MainViewModel,
    open: (Page) -> Unit,
    onRequestLogin: (IdentitySlot) -> Unit,
) {
    val firstAccount = !state.accountsUnavailable && state.accounts.isEmpty() && state.attempt == null && state.pickup == null
    ItemHeading(
        stringResource(if (firstAccount) R.string.add_account_title else R.string.choose_account_title),
        null,
    )
    SiteRow(site)
    if (state.accountsUnavailable) {
        AccountReadNotice(state, model)
    } else if (firstAccount) {
        WideButton(stringResource(R.string.register_new_account), R.drawable.ic_person_add, enabled = state.idle) {
            open(Page.Register)
        }
        SectionHeading(stringResource(R.string.already_have_account))
        SettingsGroup {
            SettingRow(R.drawable.ic_qr, stringResource(R.string.pair_this), stringResource(R.string.pair_hint),
                onClick = { open(Page.Pair) }, enabled = state.idle, tone = ChirpTone.Mint)
            SettingsDivider()
            SettingRow(R.drawable.ic_key, stringResource(R.string.recover), stringResource(R.string.recover_hint),
                onClick = { open(Page.Recover) }, enabled = state.idle, tone = ChirpTone.Amber)
        }
    } else {
        SignIn(site, state, model, onRequestLogin)
        val canPair = state.pickup == null && state.attempt == null
        SettingsGroup(stringResource(R.string.account_actions)) {
            SettingRow(R.drawable.ic_person_add, stringResource(R.string.register_new_account), stringResource(R.string.register_hint),
                onClick = { open(Page.Register) }, enabled = state.idle, tone = ChirpTone.Blue)
            if (canPair) {
                SettingsDivider()
                SettingRow(R.drawable.ic_qr, stringResource(R.string.pair_this), stringResource(R.string.pair_hint),
                    onClick = { open(Page.Pair) }, enabled = state.idle, tone = ChirpTone.Mint)
            }
            SettingsDivider()
            SettingRow(R.drawable.ic_key, stringResource(R.string.recover), stringResource(R.string.recover_hint),
                onClick = { open(Page.Recover) }, enabled = state.idle, tone = ChirpTone.Amber)
        }
    }
    TextButton(model::disconnect, Modifier.fillMaxWidth(), enabled = state.idle) {
        Text(stringResource(R.string.other_site))
    }
}

@Composable
private fun SiteRow(site: Site) {
    var details by remember { mutableStateOf(false) }
    val mint = LocalChirpTones.current.mint
    val palette = LocalChirpPalette.current
    Surface(
        onClick = { details = true },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = mint.container.copy(alpha = if (palette.dark) .65f else .78f),
        border = if (palette.highContrast) BorderStroke(1.dp, mint.border) else null,
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(shape = CircleShape, color = mint.ink.copy(alpha = .14f), contentColor = mint.ink) {
                Glyph(R.drawable.ic_shield, Modifier.padding(6.dp).size(16.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(site.authority, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.verified_site), style = MaterialTheme.typography.labelSmall, color = mint.ink)
            }
            Glyph(R.drawable.ic_info, Modifier.size(18.dp), label = stringResource(R.string.server_details), tint = mint.ink)
        }
    }
    if (details) ChirpDialog({ details = false }, { Text(stringResource(R.string.server_details)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { SiteDetails(site) }
    }, confirmButton = { TextButton({ details = false }) { Text(stringResource(R.string.close)) } },
        icon = R.drawable.ic_shield)
}

@Composable
internal fun AccountReadNotice(state: MainState, model: MainViewModel) {
    val site = state.site ?: return
    Banner(stringResource(R.string.accounts_unavailable), stringResource(R.string.accounts_unavailable_detail), warning = true) {
        Button({ model.retryAccounts(site) }, enabled = !state.blocking) { Text(stringResource(R.string.reread_accounts)) }
    }
}

@Composable
private fun SignIn(site: Site, state: MainState, model: MainViewModel, onRequestLogin: (IdentitySlot) -> Unit) {
    if (state.accountsUnavailable) return AccountReadNotice(state, model)
    if (state.interrupted) {
        Banner(stringResource(R.string.resume_title), stringResource(R.string.resume_help), R.drawable.ic_lock) {
            Button(model::resumeLogin, enabled = state.clock.ready && state.idle) { Text(stringResource(R.string.resume_unlock)) }
        }
    }
    state.pickup?.let { pickup ->
        PickupNotice(pickup, state, model)
    }
    state.attempt?.let { attempt ->
        AttemptNotice(attempt, state, model)
    }
    // Prioritize the last signed-in identity and any pending tasks at the top.
    val ordered = state.accounts.sortedWith(
        compareByDescending<AccountChoice> { row ->
            val saved = state.lastLogin
            saved != null && row.active != null && saved.matches(site, row.active)
        }.thenByDescending { it.id == state.selected }
            .thenByDescending { it.pending != null },
    )
    for (row in ordered) {
        row.pending?.let { pending ->
            key("pending-${pending.account}-${pending.device}") {
                PendingIdentity(pending, state, model, onRequestLogin)
            }
        }
        row.active?.let { active ->
            key("active-${active.account}-${active.device}") {
                ActiveIdentityCard(site, active, hasPending = row.pending != null, state, onRequestLogin)
            }
        }
    }
}

@Composable
private fun ActiveIdentityCard(
    site: Site,
    slot: IdentitySlot,
    hasPending: Boolean,
    state: MainState,
    onRequestLogin: (IdentitySlot) -> Unit,
) {
    var details by remember(slot) { mutableStateOf(false) }
    val isLastLogin = state.lastLogin?.matches(site, slot) == true
    SettingsCard {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SavedPortrait(slot.account, slot.displayName, state.savedAvatarFor(slot), size = 48.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(slot.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (isLastLogin) {
                    StatusPill(stringResource(R.string.last_sign_in_badge), ChirpTone.Mint)
                }
            }
            IconButton({ details = true }) {
                Glyph(R.drawable.ic_info, Modifier.size(20.dp), label = stringResource(R.string.identity_details),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f))
            }
        }
        if (state.promoted?.sameIdentity(slot) == true) {
            Notice(stringResource(R.string.sign_in_saved_identity))
        }
        val label = stringResource(if (hasPending) R.string.use_active else R.string.unlock_sign_in)
        if (!hasPending) {
            WideButton(label, R.drawable.ic_lock, enabled = state.clock.ready && state.idle) { onRequestLogin(slot) }
        } else {
            ChirpSoftButton({ onRequestLogin(slot) }, Modifier.fillMaxWidth(), enabled = state.clock.ready && state.idle) {
                Glyph(R.drawable.ic_lock, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(label)
            }
        }
    }
    if (details) ReadOnlyDialog(stringResource(R.string.identity_details), { details = false }, R.drawable.ic_info) {
        Text(slot.displayName, style = MaterialTheme.typography.titleMedium)
        CopyValue(stringResource(R.string.account_id), slot.account)
        CopyValue(stringResource(R.string.device_id), slot.device)
        CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
    }
}

@Composable
internal fun LoginConfirmDialog(
    site: Site,
    slot: IdentitySlot,
    state: MainState,
    model: MainViewModel,
    onDismiss: () -> Unit,
) {
    val form = slot.application?.takeIf { slot.pending }
    val registering = form?.registering == true
    var autoSignIn by remember(site.key, slot, state.lastLogin) {
        mutableStateOf(LaunchLoginGate.defaultFor(site, slot, state.lastLogin))
    }
    var showTechDetails by remember(slot) { mutableStateOf(false) }
    val actionLabel = stringResource(when {
        registering -> R.string.activate
        else -> R.string.sign_in
    })
    Decision(
        title = stringResource(R.string.confirm_sign_in_title),
        action = actionLabel,
        dismiss = onDismiss,
        confirm = {
            onDismiss()
            model.login(slot, autoSignIn)
        },
        enabled = state.idle && state.clock.ready,
        icon = R.drawable.ic_lock,
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SavedPortrait(slot.account, slot.displayName, state.savedAvatarFor(slot), size = 64.dp)
            Text(slot.displayName, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Glyph(R.drawable.ic_lock, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(site.authority, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (state.savedSignInTarget != null) Text(errorMessage(checkNotNull(state.failure)))
        if (form != null && state.receiptFor(slot)?.state != "approved") {
            Text(stringResource(if (form.registering) R.string.check_activation_effect else R.string.check_recovery_effect))
        }
        if (!registering) Text(stringResource(R.string.sign_in_effect))
        ReplacingActiveIdentity(state, slot)
        SettingsToggle(stringResource(R.string.auto_sign_in_next_time), autoSignIn, enabled = state.idle) {
            autoSignIn = it
        }
        TextButton(
            onClick = { showTechDetails = !showTechDetails },
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
        ) {
            Glyph(R.drawable.ic_info, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.identity_details))
        }
        AnimatedVisibility(
            visible = showTechDetails,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (form != null) CopyValue(stringResource(R.string.request_id), form.id)
                CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
            }
        }
    }
}

@Composable
internal fun PendingIdentity(
    slot: IdentitySlot,
    state: MainState,
    model: MainViewModel,
    onRequestLogin: (IdentitySlot) -> Unit,
) {
    val request = slot.application
    val receipt = state.receiptFor(slot)
    val missing = state.missing?.sameIdentity(slot) == true
    var details by remember(slot) { mutableStateOf(false) }
    var newName by remember(slot) { mutableStateOf(request?.name.orEmpty()) }
    var correction by remember(slot) { mutableStateOf<String?>(null) }
    val correcting = request?.correcting == true
    val kindLabel = when {
        request == null -> stringResource(R.string.paired_pending)
        request.registering -> stringResource(R.string.registration_request)
        else -> stringResource(R.string.recovery_request)
    }
    val statusText = when {
        request == null -> stringResource(R.string.paired_pending)
        correcting -> stringResource(R.string.correct_registration)
        missing -> stringResource(R.string.not_found_request)
        receipt?.state == "pending" -> stringResource(R.string.pending_review)
        receipt?.state == "approved" -> stringResource(R.string.request_approved)
        receipt?.state == "rejected" -> stringResource(R.string.request_rejected)
        else -> stringResource(R.string.request_unconfirmed)
    }
    val statusTone = when {
        receipt?.state == "approved" -> ChirpTone.Mint
        receipt?.state == "rejected" || correcting || missing -> ChirpTone.Rose
        else -> ChirpTone.Amber
    }
    SettingsCard {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SavedPortrait(slot.account, slot.displayName, null, size = 46.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(slot.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                StatusPill(
                    text = if (request == null) statusText else "$kindLabel · $statusText",
                    tone = statusTone,
                    modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                )
            }
            IconButton({ details = true }) {
                Glyph(R.drawable.ic_info, Modifier.size(20.dp), label = stringResource(R.string.identity_details),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f))
            }
        }
        if (receipt?.state == "pending") Detail(stringResource(R.string.pending_instructions))
        if (receipt?.state == "approved") Detail(stringResource(R.string.approved_instructions))
        if (request != null && !correcting && receipt == null && !missing) Detail(stringResource(R.string.check_before_retry))
        when {
            request == null -> {
                WideButton(stringResource(R.string.pair_login), R.drawable.ic_lock, enabled = state.idle && state.clock.ready) {
                    onRequestLogin(slot)
                }
                TextButton({ model.prepareDiscard(slot) }, enabled = state.idle) {
                    Text(stringResource(R.string.discard_staged), color = MaterialTheme.colorScheme.error)
                }
            }
            correcting -> {
                Detail(stringResource(R.string.correct_registration_help))
                FieldsWithActions {
                    NicknameField(newName) { newName = it }
                    Button({ correction = newName.trim() },
                        enabled = state.idle && validName(newName.trim()) && newName.trim() != request.name) {
                        Text(stringResource(R.string.confirm_nickname))
                    }
                }
                TextButton({ model.prepareDiscard(slot) }, enabled = state.idle) {
                    Text(stringResource(R.string.discard_application), color = MaterialTheme.colorScheme.error)
                }
            }
            receipt?.state == "approved" -> {
                WideButton(
                    stringResource(if (request.registering) R.string.activate else R.string.unlock_sign_in),
                    R.drawable.ic_lock,
                    enabled = state.idle && state.clock.ready,
                ) { onRequestLogin(slot) }
            }
            receipt?.state == "rejected" -> {
                Button(
                    { model.prepareDiscard(slot) },
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    enabled = state.idle,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) { Text(stringResource(R.string.discard_application)) }
            }
            missing -> {
                WideButton(stringResource(R.string.retry_original), R.drawable.ic_send, enabled = state.idle) {
                    model.checkRequest(slot)
                }
                Actions {
                    ChirpSoftButton({ model.checkRequest(slot) }, enabled = state.idle) {
                        Text(stringResource(R.string.check_status))
                    }
                    TextButton({ model.prepareDiscard(slot) }, enabled = state.idle) {
                        Text(stringResource(R.string.discard_application), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            else -> {
                // Highlight checking progress as the primary step before approval.
                WideButton(stringResource(R.string.check_status), R.drawable.ic_refresh, enabled = state.idle) {
                    model.checkRequest(slot)
                }
                TextButton({ model.prepareDiscard(slot) }, enabled = state.idle) {
                    Text(stringResource(R.string.discard_application), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (details) ReadOnlyDialog(kindLabel, { details = false }, R.drawable.ic_info) {
        Text(slot.displayName, style = MaterialTheme.typography.titleMedium)
        CopyValue(stringResource(R.string.account_id), slot.account)
        if (request != null) CopyValue(stringResource(R.string.request_id), request.id, share = receipt != null)
        CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint, share = receipt != null)
    }
    correction?.let { name ->
        Decision(stringResource(R.string.submit_correction), stringResource(R.string.submit), { correction = null }, {
            correction = null
            model.correctName(slot, name)
        }, enabled = state.idle && correcting, icon = R.drawable.ic_info) {
            Text(name, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.correct_registration_help))
            request?.let { CopyValue(stringResource(R.string.request_id), it.id) }
            CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
        }
    }
}

@Composable
private fun ReceiptNoticeDialog(
    notice: ReceiptNotice,
    state: MainState,
    onDismiss: () -> Unit,
    onSignIn: (IdentitySlot) -> Unit,
) {
    val receipt = notice.receipt
    val registering = receipt.kind == "register"
    val approved = receipt.state == "approved"
    val rejected = receipt.state == "rejected"
    val offerLogin = approved && notice.slot != null && state.clock.ready
    var showIds by remember(receipt) { mutableStateOf(!approved) }
    val title = stringResource(when {
        registering && approved -> R.string.registration_approved_title
        registering && rejected -> R.string.registration_rejected_title
        registering && notice.checked -> R.string.registration_pending_title
        registering -> R.string.registration_submitted_title
        approved -> R.string.request_approved
        rejected -> R.string.request_rejected
        else -> R.string.application_receipt_title
    })
    val detail = stringResource(when {
        registering && approved -> R.string.registration_approved_detail
        registering && rejected -> R.string.registration_rejected_detail
        registering && notice.checked -> R.string.registration_pending_detail
        registering -> R.string.registration_submitted_detail
        approved -> R.string.recovery_approved_detail
        rejected -> R.string.recovery_rejected_detail
        else -> R.string.pending_instructions
    })
    ChirpDialog(
        onDismissRequest = onDismiss,
        icon = if (approved) R.drawable.ic_check else R.drawable.ic_notice,
        destructive = rejected,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(detail)
                if (approved) {
                    TextButton(
                        onClick = { showIds = !showIds },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Glyph(R.drawable.ic_info, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.identity_details))
                    }
                }
                AnimatedVisibility(visible = showIds, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CopyValue(stringResource(R.string.request_id), receipt.id, share = true)
                        CopyValue(stringResource(R.string.device_fingerprint), receipt.fingerprint, share = true)
                    }
                }
            }
        },
        confirmButton = {
            if (offerLogin) {
                Button({ onSignIn(checkNotNull(notice.slot)) }, enabled = state.idle, shape = RoundedCornerShape(14.dp)) {
                    Text(stringResource(if (registering) R.string.activate else R.string.sign_in))
                }
            } else {
                TextButton(onDismiss) { Text(stringResource(R.string.ok)) }
            }
        },
        dismissButton = if (offerLogin) ({ TextButton(onDismiss) { Text(stringResource(R.string.later)) } }) else null,
    )
}

@Composable
private fun MissingResubmitDialog(slot: IdentitySlot, state: MainState, model: MainViewModel) {
    Decision(
        title = stringResource(R.string.application_not_received_title),
        action = stringResource(R.string.retry_original),
        dismiss = model::dismissMissingResubmit,
        confirm = { model.resubmitRequest(slot) },
        enabled = state.idle && slot.application?.correcting == false,
        icon = R.drawable.ic_send,
    ) {
        Text(stringResource(R.string.retry_original_effect))
        slot.application?.let { CopyValue(stringResource(R.string.request_id), it.id) }
        CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
    }
}

@Composable
private fun DiscardReviewDialog(review: DiscardReview, state: MainState, model: MainViewModel) {
    val slot = review.slot
    val registering = slot.application?.registering == true
    val title = stringResource(when {
        registering -> R.string.discard_registration_title
        slot.application != null -> R.string.discard_recovery_title
        else -> R.string.discard_staged
    })
    val confirmLabel = stringResource(if (slot.application != null) R.string.discard_application else R.string.discard)
    val keep = stringResource(if (slot.application != null) R.string.keep_application else R.string.cancel)
    Decision(
        title = title,
        action = confirmLabel,
        dismiss = model::dismissDiscardReview,
        confirm = { model.confirmDiscard(review) },
        enabled = state.idle,
        danger = true,
        dismissLabel = keep,
        icon = R.drawable.ic_delete,
    ) {
        when (review.status) {
            DiscardStatus.Pending -> {
                Notice(stringResource(R.string.discard_pending_registration_warning), isError = true)
                Detail(stringResource(R.string.contact_admin_if_needed))
            }
            DiscardStatus.Rejected -> Text(stringResource(R.string.discard_rejected_registration_detail))
            DiscardStatus.Missing -> Text(stringResource(R.string.discard_missing_registration_detail))
            DiscardStatus.NonRegistration -> Text(stringResource(R.string.discard_staged_effect))
        }
        slot.application?.let { CopyValue(stringResource(R.string.request_id), it.id) }
        CopyValue(stringResource(R.string.device_fingerprint), slot.fingerprint)
    }
}
