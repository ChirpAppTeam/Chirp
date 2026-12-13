@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

private enum class Home(val label: Int, val outline: Int, val filled: Int) {
    Rooms(R.string.rooms_tab, R.drawable.ic_waveform, R.drawable.ic_waveform_filled),
    Friends(R.string.friends_tab, R.drawable.ic_group_outlined, R.drawable.ic_group),
    Account(R.string.my_tab, R.drawable.ic_account, R.drawable.ic_account_filled),
    Admin(R.string.admin_tab, R.drawable.ic_tune, R.drawable.ic_tune),
}

internal enum class Page { Home, Register, Recover, Pair, LocalSettings, Profile, Audio, Logs, Storage, Devices, Call, Chat }

// Secondary surfaces only ever turn the microphone off, even after the entry or mute state changes.
internal val LocalMuteCall = compositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun MuteCallButton() {
    val mute = LocalMuteCall.current ?: return
    val colors = MaterialTheme.colorScheme
    FilledTonalIconButton(mute, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = colors.errorContainer, contentColor = colors.onErrorContainer)) {
        Glyph(R.drawable.ic_mic_off, label = stringResource(R.string.mute))
    }
}

@Composable
internal fun ChirpApp(activity: ComponentActivity, state: MainState, call: CallState, model: MainViewModel) {
    val entry = call.entryID
    val needsVerification = call.verificationCount > 0
    LaunchedEffect(entry, needsVerification) {
        if (entry != null && needsVerification && activity.hasWindowFocus()) activity.window.decorView.chirpHaptic()
    }
    val mute: (() -> Unit)? = remember(model, entry, call.wantsMic) {
        if (entry != null && call.wantsMic) ({ model.calls.microphone(entry, false) }) else null
    }
    CompositionLocalProvider(LocalMuteCall provides mute) { ChirpContent(activity, state, call, model) }
}

@Composable
private fun ChirpContent(activity: ComponentActivity, state: MainState, call: CallState, model: MainViewModel) {
    val signed = state.signed
    val controller = model.calls
    val continuing = signed != null || state.busy == Operation.Recovering
    var selected by rememberSaveable(continuing) { mutableStateOf(Home.Rooms) }
    val section = if (selected == Home.Admin && signed?.admin != true) Home.Rooms else selected
    var administration by rememberSaveable(state.sessionId) { mutableStateOf(AdminPage.Requests) }
    fun manage(tab: AdminPage) {
        if (signed?.admin != true) return
        administration = tab
        selected = Home.Admin
    }
    val browser = remember(continuing) { RoomBrowser() }
    val host = remember { SnackbarHostState() }
    val message = state.notice?.let { successLabel(it) }
    LaunchedEffect(message) {
        if (message != null) {
            host.showSnackbar(message, withDismissAction = true, duration = SnackbarDuration.Short)
            if (model.state.value.notice == state.notice) model.clearNotice()
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize()) {
            key(state.sessionId, signed != null) {
                var page by rememberSaveable { mutableStateOf(Page.Home) }
                var previous by rememberSaveable { mutableStateOf(Page.Home) }
                var previousAudio by rememberSaveable { mutableStateOf(Page.Home) }
                var audioEntry by rememberSaveable { mutableStateOf<String?>(null) }
                val releasing = call.phase == CallPhase.Leaving
                val expiredAudio = page == Page.Audio && (audioEntry != call.entryID || releasing)
                val changingPreset = if (page == Page.Audio && !expiredAudio) {
                    val audio = controller.audio.state.collectAsStateWithLifecycle()
                    remember(audio) { derivedStateOf { audio.value.changingPreset } }.value
                } else false
                fun navigate(next: Page) {
                    if (page == next || changingPreset || next == Page.Audio && releasing) return
                    if (next == Page.Call || next == Page.Chat) browser.selected.value = null
                    if (next == Page.Audio) {
                        previousAudio = page
                        audioEntry = call.entryID
                    }
                    if (next == Page.Logs || next == Page.Storage) previous = page
                    page = next
                }
                fun back() {
                    if (changingPreset) return
                    page = when (page) {
                        Page.Chat -> if (call.chatVisible) Page.Call else { selected = Home.Rooms; Page.Home }
                        Page.Logs, Page.Storage -> previous
                        Page.Audio -> previousAudio
                        Page.Call, Page.Home -> { selected = Home.Rooms; Page.Home }
                        else -> Page.Home
                    }
                }
                BackHandler(page != Page.Home || section != Home.Rooms, ::back)
                LaunchedEffect(state.openedEntry, call.entryID, call.phase, changingPreset, expiredAudio) {
                    // A tap on the ongoing-call notification can arrive while
                    // the selected capture preset is still being applied.
                    if (changingPreset) return@LaunchedEffect
                    if (state.openedEntry != null && state.openedEntry == call.entryID && signed != null && !releasing) {
                        selected = Home.Rooms
                        browser.selected.value = null
                        page = Page.Call
                        model.entryShown()
                    } else if (expiredAudio && releasing && audioEntry != null && audioEntry == call.entryID &&
                        previousAudio in setOf(Page.Call, Page.Chat)) {
                        // Keep the withdrawal page until the receipt selects the
                        // directory or the unfinished applicant's room preview.
                        page = Page.Call
                    } else if (expiredAudio || call.entryID == null && page in setOf(Page.Call, Page.Chat)) {
                        val source = if (expiredAudio) previousAudio else page
                        if (source == Page.Call || source == Page.Chat) {
                            selected = Home.Rooms
                            browser.selected.value = call.leftRoom?.takeIf { id ->
                                signed?.lobby?.rooms?.any { it.id == id } == true
                            }
                        }
                        page = Page.Home
                    }
                }
                val onboarding = page in setOf(Page.Register, Page.Recover, Page.Pair)
                LaunchedEffect(page, state.siteReady, state.accountsUnavailable, state.setup == null) {
                    if (onboarding && (!state.siteReady || state.accountsUnavailable && state.setup == null)) page = Page.Home
                }
                LaunchedEffect(state.receipt, state.notice) {
                    if (signed == null && (state.receipt != null || state.notice == Success.Paired)) page = Page.Home
                }
                // A link can arrive while diagnostics are being exported or a settings
                // dialog is open. Offer a way back without dropping that work or connecting.
                // Opening preferences from an existing preview must not announce that
                // same link again. Save only the prompt flag, never the invitation.
                val pendingSite = state.proposed?.takeIf { signed == null && !state.connected }
                var offerReview by rememberSaveable(pendingSite != null) {
                    mutableStateOf(pendingSite != null && page != Page.Home)
                }
                if (pendingSite != null && offerReview) {
                    val message = stringResource(R.string.review_incoming_site)
                    val review = stringResource(R.string.check_site)
                    LaunchedEffect(pendingSite, page == Page.Home) {
                        if (page != Page.Home) {
                            val result = host.showSnackbar(message, actionLabel = review, withDismissAction = true,
                                duration = SnackbarDuration.Long)
                            if (result == SnackbarResult.ActionPerformed) navigate(Page.Home)
                        }
                        offerReview = false
                    }
                }
                val comparison = state.comparison
                var minimized by remember(comparison?.id) { mutableStateOf(false) }
                val main = page == Page.Home && signed != null
                val showCall = call.room != null && signed != null && page !in setOf(Page.Call, Page.Chat)
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val rail = main && (maxWidth >= 680.dp || maxWidth >= 540.dp && maxHeight < 440.dp)
                    Row(Modifier.fillMaxSize()) {
                        if (rail) HomeNavigation(section, signed, rail = true) { selected = it }
                        // Let child screens consume the measured bars once. Their IME inset only
                        // covers the remaining distance from the top of the keyboard to the content.
                        Scaffold(Modifier.weight(1f).fillMaxHeight(), contentWindowInsets = WindowInsets(0),
                            bottomBar = {
                                // The keyboard may cover normal navigation, never a live mute
                                // action or a pending verification. Children consume this inset
                                // through the scaffold padding, including the chat composer.
                                val navigation = main && !rail && !WindowInsets.isImeVisible
                                val strip = comparison?.takeIf { minimized }
                                Column(if (showCall || strip != null) Modifier.imePadding() else Modifier) {
                                    if (strip != null) {
                                        VerificationStrip(strip, call, bottom = !showCall && !navigation &&
                                            page !in setOf(Page.Call, Page.Chat),
                                            cancel = { model.cancelComparison(strip.id) }) { minimized = false }
                                    }
                                    if (showCall) {
                                        ReturnToCall(call, bottom = !navigation, invitations = signed.lobby.invitations,
                                            navigationEnabled = !changingPreset, open = ::navigate)
                                    }
                                    if (navigation) HomeNavigation(section, signed, rail = false) { selected = it }
                                }
                            },
                        ) { bars ->
                            Box(Modifier.fillMaxSize().padding(bars).consumeWindowInsets(bars)) {
                                when (page) {
                                    Page.Home -> if (signed == null) Welcome(activity, state, model, ::navigate) else when (section) {
                                        Home.Rooms -> Rooms(state, call, model, browser, { manage(AdminPage.Rooms) }) { navigate(Page.Call) }
                                        Home.Friends -> Friends(activity, state, model, call) { minimized = false }
                                        Home.Account -> Account(activity, state, model, ::navigate, inCall = call.room != null,
                                            closingAudio = if (releasing) call.status() else null) {
                                            manage(AdminPage.Requests)
                                        }
                                        Home.Admin -> AdministrationScreen(state, model, administration, ::manage)
                                    }
                                    Page.Register, Page.Recover, Page.Pair -> if (state.siteReady) key(state.site?.key) {
                                        if (page == Page.Pair) NewDevice(state, model, ::back)
                                        else Setup(activity, page == Page.Register, state, model, back = ::back)
                                    }
                                    Page.LocalSettings -> LocalPreferences(activity, state, model, ::navigate, ::back)
                                    Page.Profile -> EditProfile(activity, state, model, ::back)
                                    Page.Devices -> Devices(activity, state, model, ::back)
                                    Page.Logs -> LogSettings(activity, back = ::back)
                                    Page.Storage -> StorageSettings(model, ::back)
                                    Page.Audio -> if (!expiredAudio) AudioSettings(activity, call, model, ::back)
                                    Page.Call, Page.Chat -> if (call.room != null && signed != null) key(call.entryID) {
                                        RoomScreen(activity, state, call, model, page == Page.Chat, ::navigate, ::back,
                                            comparing = comparison != null && !minimized, resumeVerification = { minimized = false },
                                            snackbars = host)
                                    }
                                }
                                // Keep messages above the measured home, call and verification bars.
                                // The two in-room scaffolds own their composer and call controls.
                                if (page != Page.Call && page != Page.Chat) {
                                    SnackbarHost(host, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().imePadding())
                                }
                            }
                        }
                    }
                }
                val showsRefresh = page == Page.Devices || main && section == Home.Admin
                if (state.busy == Operation.Loading && !state.checkingOnWake && !showsRefresh)
                    LinearProgressIndicator(Modifier.align(Alignment.TopCenter).statusBarsPadding().fillMaxWidth())
                state.reviewTarget?.takeIf { state.idle }?.let { target ->
                    val site = checkNotNull(state.site)
                    val application = checkNotNull(target.application)
                    val title = if (state.failure?.code == "STAGED_NOT_SELECTED") R.string.application_saved else R.string.pending_registration
                    Decision(stringResource(title), stringResource(R.string.show_registration),
                        model::clearFeedback, {
                            model.reviewApplication(site, target)
                            navigate(Page.Home)
                        }, enabled = !state.blocking, icon = R.drawable.ic_account) {
                        Note(R.drawable.ic_link, site.authority)
                        Text(errorMessage(checkNotNull(state.failure)))
                        application.name?.let { name -> SensitiveSelection { Text(name, style = MaterialTheme.typography.titleMedium) } }
                        CopyValue(stringResource(R.string.account_id), target.account)
                        CopyValue(stringResource(R.string.request_id), application.id)
                        Detail(stringResource(R.string.review_only_no_login))
                    }
                }
                if (state.switching != null) SwitchPrompt(state.switching, state, call, model)
                if (state.intent != null) AdminConfirmation(state.intent, state, call, model)
                if (comparison != null && !minimized) key(comparison.id) {
                    CompareDevices(state, model, if (signed != null) ({ minimized = true }) else null, call)
                }
                state.conflict?.let { conflict ->
                    val invitation = conflict.continuation
                    Decision(stringResource(R.string.verification_invitation),
                        stringResource(if (invitation != null) R.string.accept_invitation else R.string.invite_again),
                        model::dismissInvitation, {
                            if (invitation != null) model.accept(invitation, conflict.request.room)
                            else model.openFriend(conflict.request.target, conflict.request.room)
                        }, enabled = state.idle, icon = R.drawable.ic_person_add, dismissLabel = stringResource(R.string.back)) {
                        Text(stringResource(when {
                            invitation != null -> R.string.matching_invitation
                            conflict.matches.isEmpty() -> R.string.no_matching_invitation
                            else -> R.string.multiple_invitations
                        }))
                        CopyValue(stringResource(R.string.account_id), conflict.request.target.account)
                        if (invitation != null) {
                            CopyValue(stringResource(R.string.device_fingerprint), invitation.fingerprint)
                            CopyValue(stringResource(R.string.invitation_id), invitation.id)
                        }
                    }
                }
                // A failed switch in the room opens the picker with a retry message.
                // Only one surface should ask the user to deal with the route.
                val retryInPicker = page == Page.Call && signed != null && call.room != null &&
                    call.entryID != null && call.chatVisible && call.phase != CallPhase.Leaving
                val inlineError = page == Page.Home && section == Home.Rooms &&
                    state.entryDenialFor(browser.selected.value, call) != null
                val failure = if (inlineError) null else state.failure ?:
                    call.failure?.takeUnless { retryInPicker && it.code == "AUDIO_ROUTE_UNAVAILABLE" }
                if (failure != null && state.idle && state.reviewTarget == null) {
                    val dismiss = { if (state.failure != null) model.clearFeedback() else controller.clearError() }
                    if (failure.code == "MICROPHONE_PERMISSION") {
                        MicrophoneSettingsDialog(failure, dismiss)
                    } else ReadOnlyDialog(stringResource(R.string.attention), dismiss, icon = R.drawable.ic_notice) {
                        val clockIssue = failure.code == "CLOCK_OFFSET" || failure.code == "CLOCK_UNAVAILABLE"
                        if (clockIssue && !state.clock.ready) {
                            ClockNotice(state.clock, model::retryClock)
                        } else {
                            SelectionContainer {
                                Text(if (clockIssue) stringResource(R.string.clock_recovered) else errorMessage(failure),
                                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            }
                        }
                    }
                }
            }

            val restoring = state.busy == Operation.Recovering || state.busy == Operation.OpeningSavedSite
            state.busy?.takeUnless { state.checkingOnWake || restoring || it == Operation.Loading }?.let { action ->
                if (action == Operation.Confirming && state.comparison != null) LinearProgressIndicator(Modifier.align(Alignment.TopCenter)
                    .statusBarsPadding().fillMaxWidth())
                else key(state.ticket) { Progress(action, state.cancellingJoin) { model.cancelOperation(state.ticket) } }
            }
            if (state.checkingOnWake || restoring)
                ResumeScreen(activity, state.busy == null || restoring, { model.signInManually(state.ticket) },
                    openingSite = state.busy == Operation.OpeningSavedSite)
        }
    }
}

@Composable
private fun Progress(action: Operation, cancelling: Boolean, cancel: () -> Unit) {
    val label = stringResource(if (cancelling) R.string.cancelling_join else when (action) {
        Operation.Loading -> R.string.loading
        Operation.Connecting, Operation.OpeningSavedSite -> R.string.connecting_site
        Operation.Unlocking -> R.string.unlocking
        Operation.Recovering -> R.string.restoring_login
        Operation.Backup -> R.string.preparing_backup
        Operation.Reading -> R.string.checking_file
        Operation.Saving -> R.string.saving
        Operation.Submitting -> R.string.submitting
        Operation.Checking -> R.string.checking_original
        Operation.Joining -> R.string.requesting_place
        Operation.CheckingRoom -> R.string.check_destination
        Operation.Switching -> R.string.switching_rooms
        Operation.SigningOut -> R.string.signing_out
        Operation.Preparing -> R.string.preparing
        Operation.Confirming -> R.string.confirming
        Operation.Clearing -> R.string.clearing
        Operation.ClearingFiles -> R.string.cache_clearing
    })
    val cancellable = !cancelling && (action.joining || action == Operation.Unlocking || action == Operation.Connecting)
    ChirpDialog(
        onDismissRequest = { if (cancellable) cancel() },
        title = { Text(label, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) },
        text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
        confirmButton = { if (cancellable) TextButton(cancel) { Text(stringResource(R.string.cancel)) } },
        icon = when (action) {
            Operation.Connecting, Operation.OpeningSavedSite -> R.drawable.ic_link
            Operation.Unlocking, Operation.Recovering, Operation.Confirming -> R.drawable.ic_fingerprint
            Operation.Backup, Operation.Reading -> R.drawable.ic_key
            Operation.ClearingFiles -> R.drawable.ic_attach
            Operation.Checking -> R.drawable.ic_search
            Operation.Submitting -> R.drawable.ic_send
            Operation.SigningOut -> R.drawable.ic_logout
            Operation.Clearing -> R.drawable.ic_account
            Operation.Joining, Operation.CheckingRoom, Operation.Switching -> R.drawable.ic_waveform
            Operation.Loading, Operation.Preparing, Operation.Saving -> R.drawable.ic_tune
        },
    )
}

@Composable
private fun HomeIcon(item: Home, selected: Boolean, invitations: Int, renewal: Boolean) {
    BadgedBox(badge = {
        when {
            item == Home.Friends && invitations > 0 -> Badge(Modifier.clearAndSetSemantics {}) { Text(invitations.toString()) }
            item == Home.Admin && renewal -> Badge()
        }
    }) {
        Glyph(if (selected) item.filled else item.outline)
    }
}

@Composable
private fun HomeNavigation(section: Home, user: SignedIn, rail: Boolean, choose: (Home) -> Unit) {
    val items = Home.entries.filter { it != Home.Admin || user.admin }
    val renewal = certificateReminder(user) != null
    val invitations = user.lobby.invitations.size
    val palette = MaterialTheme.colorScheme
    val container = palette.surfaceContainerLow
    // A labeled Material destination can clear the icon's semantics. Announce the
    // status on the selectable item so it is also read when a keyboard focuses it.
    val requests = stringResource(R.string.invitation_count, invitations)
    val certificate = stringResource(R.string.cert_renew)
    fun badgeState(item: Home) = Modifier.semantics {
        if (item == Home.Friends && invitations > 0) stateDescription = requests
        if (item == Home.Admin && renewal) stateDescription = certificate
    }
    if (!rail) {
        val colors = NavigationBarItemDefaults.colors(
            indicatorColor = palette.primary, selectedIconColor = palette.onPrimary, selectedTextColor = palette.primary)
        NavigationBar(tonalElevation = 0.dp, containerColor = container) {
            for (item in items) NavigationBarItem(section == item, { choose(item) },
                { HomeIcon(item, section == item, invitations, renewal) }, modifier = badgeState(item),
                label = { Text(stringResource(item.label)) }, colors = colors)
        }
        return
    }
    val colors = NavigationRailItemDefaults.colors(
        indicatorColor = palette.primary, selectedIconColor = palette.onPrimary, selectedTextColor = palette.primary)
    NavigationRail(containerColor = container) {
        Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!compactWindowHeight()) {
                Spacer(Modifier.height(20.dp))
                ChirpAppIcon()
                Spacer(Modifier.height(36.dp))
            }
            for (item in items) NavigationRailItem(section == item, { choose(item) },
                { HomeIcon(item, section == item, invitations, renewal) }, modifier = badgeState(item),
                label = { Text(stringResource(item.label)) }, colors = colors)
        }
    }
}

@Composable
internal fun ReturnToCall(call: CallState, bottom: Boolean, invitations: List<Invitation> = emptyList(),
                          navigationEnabled: Boolean = true, open: (Page) -> Unit) {
    val room = call.room ?: return
    val attention = call.wantsMic && (!call.listening || !call.live)
    val pending = waitingStatus(call, invitations)
    val status = call.microphoneNotice?.let { stringResource(it) } ?: when {
        call.held -> stringResource(R.string.held_call)
        pending != null -> pending
        call.admitted && !call.chatVisible && call.phase != CallPhase.Leaving -> stringResource(R.string.connecting_media)
        !call.chatVisible -> stringResource(call.returnLabel)
        !call.live -> call.status()
        !call.listening -> stringResource(R.string.listening_paused)
        call.micOn -> stringResource(R.string.microphone_on)
        call.micRequested -> stringResource(R.string.mic_starting)
        else -> stringResource(R.string.microphone_off)
    }
    val colors = MaterialTheme.colorScheme
    Surface(color = if (attention) colors.errorContainer else colors.primaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.then(if (bottom) Modifier.navigationBarsPadding() else Modifier)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(enabled = navigationEnabled, onClickLabel = stringResource(call.returnLabel)) { open(Page.Call) }
                .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Glyph(when {
                    attention -> R.drawable.ic_notice
                    !call.live -> R.drawable.ic_waveform
                    call.wantsMic -> R.drawable.ic_mic
                    else -> R.drawable.ic_mic_off
                })
                Column(Modifier.weight(1f)) {
                    Text(room.title(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Text(status, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (call.chatVisible && call.chat.unread > 0) {
                val unread = stringResource(R.string.unread_count, call.chat.unread)
                IconButton({ open(Page.Chat) }, Modifier.semantics { stateDescription = unread }, enabled = navigationEnabled) {
                    BadgedBox(badge = { Badge { Text(call.chat.unread.toString()) } }) {
                        Glyph(R.drawable.ic_chat, label = stringResource(R.string.room_chat))
                    }
                }
            }
            MuteCallButton()
        }
    }
}

@Composable
private fun successLabel(result: Success) = stringResource(when (result) {
    Success.Issued -> R.string.device_issued
    Success.Paired -> R.string.device_saved
    Success.FriendSaved -> R.string.saved_friend
    Success.Updated -> R.string.updated
    Success.Revoked -> R.string.revoked_done
    Success.Cleared -> R.string.local_cleared
    Success.FilesCleared -> R.string.cache_cleared
    Success.SignedOut -> R.string.signed_out
    Success.LoginRestored -> R.string.login_restored
    Success.Exported -> R.string.file_exported
    Success.Submitted -> R.string.admin_done
})
