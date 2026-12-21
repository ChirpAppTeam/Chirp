@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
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

internal enum class Page { Home, Register, Recover, Pair, LocalSettings, Profile, Audio, Logs, Storage, Licenses, Devices, Call, Chat }

private fun pageDepth(page: Page): Int = when (page) {
    Page.Home -> 0
    Page.Call -> 1
    Page.Chat -> 2
    Page.Logs, Page.Storage, Page.Licenses -> 2
    else -> 1
}

private fun pageTransition(initial: Page, target: Page): ContentTransform {
    val duration = 220
    if (initial == Page.Home && target == Page.Call) {
        return (slideInVertically(tween(duration, easing = FastOutSlowInEasing)) { it / 6 } +
            fadeIn(tween(duration))) togetherWith fadeOut(tween(150))
    }
    if (initial == Page.Call && target == Page.Home) {
        return fadeIn(tween(duration)) togetherWith
            (slideOutVertically(tween(duration, easing = FastOutSlowInEasing)) { it / 6 } + fadeOut(tween(160)))
    }
    val forward = pageDepth(target) >= pageDepth(initial)
    return if (forward) {
        (slideInHorizontally(tween(duration, easing = FastOutSlowInEasing)) { it / 7 } +
            fadeIn(tween(duration))) togetherWith
            (slideOutHorizontally(tween(duration, easing = FastOutSlowInEasing)) { -it / 10 } + fadeOut(tween(150)))
    } else {
        (slideInHorizontally(tween(duration, easing = FastOutSlowInEasing)) { -it / 10 } +
            fadeIn(tween(duration))) togetherWith
            (slideOutHorizontally(tween(duration, easing = FastOutSlowInEasing)) { it / 7 } + fadeOut(tween(150)))
    }
}

@Composable
internal fun ChirpApp(activity: ComponentActivity, state: MainState, call: CallState, model: MainViewModel) {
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
    val roomSelection = remember(state.sessionId) { mutableStateOf<String?>(null) }
    val host = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val muted = stringResource(R.string.microphone_denied_muted)
    call.permission?.let { ticket ->
        key(ticket) {
            CallPermission(activity, ticket, { controller.mayAsk(ticket) }) { result ->
                if (controller.state.value.permission === ticket) {
                    controller.permissionResult(ticket, result)
                    if (result == MicrophoneAccess.Denied || ticket.automatic && result == MicrophoneAccess.Settings)
                        scope.launch { host.showSnackbar(muted) }
                }
            }
        }
    }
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
                // Keep call admission identifiers process-local; never write them to savedInstanceState.
                var audioEntry by remember(state.sessionId) { mutableStateOf(model.audioPageEntry) }
                val releasing = call.phase == CallPhase.Leaving
                val expiredAudio = page == Page.Audio && (audioEntry != call.entryID || releasing)
                val changingPreset = if (page == Page.Audio && !expiredAudio) {
                    val audio = controller.audio.state.collectAsStateWithLifecycle()
                    remember(audio) { derivedStateOf { audio.value.changingPreset } }.value
                } else false
                fun navigate(next: Page) {
                    if (page == next || changingPreset || next == Page.Audio && releasing) return
                    if (next == Page.Call || next == Page.Chat) roomSelection.value = null
                    if (next == Page.Audio) {
                        previousAudio = page
                        audioEntry = call.entryID
                        model.audioPageEntry = call.entryID
                    }
                    if (next == Page.Logs || next == Page.Storage || next == Page.Licenses) previous = page
                    page = next
                }
                fun back() {
                    if (changingPreset) return
                    page = when (page) {
                        Page.Chat -> if (call.chatVisible) Page.Call else { selected = Home.Rooms; Page.Home }
                        Page.Logs, Page.Storage, Page.Licenses -> previous
                        Page.Audio -> {
                            audioEntry = null
                            model.audioPageEntry = null
                            previousAudio
                        }
                        Page.Call, Page.Home -> { selected = Home.Rooms; Page.Home }
                        else -> Page.Home
                    }
                }
                val selectedRoom = roomSelection.value.takeIf { page == Page.Home && section == Home.Rooms }
                LaunchedEffect(state.sessionId, selectedRoom) { model.roomSelection(state.sessionId, selectedRoom) }
                BackHandler(page != Page.Home || section != Home.Rooms, ::back)
                LaunchedEffect(state.openedEntry, call.entryID, call.phase, changingPreset, expiredAudio) {
                    // A tap on the ongoing-call notification can arrive while
                    // the selected capture preset is still being applied.
                    if (changingPreset) return@LaunchedEffect
                    if (state.openedEntry != null && state.openedEntry == call.entryID && signed != null && !releasing) {
                        selected = Home.Rooms
                        roomSelection.value = null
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
                            roomSelection.value = call.leftRoom?.takeIf { id ->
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
                LaunchedEffect(state.receiptNotice, state.notice) {
                    if (signed == null && (state.receiptNotice != null || state.notice == Success.Paired)) page = Page.Home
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
                    val incomingText = stringResource(R.string.review_incoming_site)
                    val review = stringResource(R.string.check_site)
                    LaunchedEffect(pendingSite, page == Page.Home) {
                        if (page != Page.Home) {
                            val result = host.showSnackbar(incomingText, actionLabel = review, withDismissAction = true,
                                duration = SnackbarDuration.Long)
                            if (result == SnackbarResult.ActionPerformed) navigate(Page.Home)
                        }
                        offerReview = false
                    }
                }
                // Friend comparisons and invitations live exclusively on Call and Chat.
                val comparison = state.comparison?.takeUnless { it.kind == ComparisonKind.Friend }
                var minimized by remember(comparison?.id) { mutableStateOf(false) }
                val main = page == Page.Home && signed != null
                val showCall = call.room != null && signed != null && page !in setOf(Page.Call, Page.Chat)
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val rail = main && (maxWidth >= 680.dp || maxWidth >= 540.dp && maxHeight < 440.dp)
                    Row(Modifier.fillMaxSize()) {
                        if (rail) HomeNavigation(section, signed, rail = true) { selected = it }
                        val navigation = main && !rail && !WindowInsets.isImeVisible
                        val strip = comparison?.takeIf { minimized }
                        val hasOverlay = strip != null || showCall || navigation
                        val density = LocalDensity.current
                        var overlayHeightPx by remember { mutableIntStateOf(0) }
                        val floatingInset = if (hasOverlay) with(density) { overlayHeightPx.toDp() } else 0.dp
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            CompositionLocalProvider(LocalFloatingBottomInset provides floatingInset) {
                                AnimatedContent(
                                    targetState = page,
                                    transitionSpec = { pageTransition(initialState, targetState) },
                                    label = "Chirp page",
                                ) { activePage ->
                                    when (activePage) {
                                        Page.Home -> if (signed == null) Welcome(activity, state, model, ::navigate) else {
                                            AnimatedContent(
                                                targetState = section,
                                                transitionSpec = {
                                                    (fadeIn(tween(180)) + scaleIn(tween(180), initialScale = .985f)) togetherWith
                                                        fadeOut(tween(130))
                                                },
                                                label = "Home tab",
                                            ) { activeTab ->
                                                when (activeTab) {
                                                    Home.Rooms -> Rooms(state, call, model, roomSelection, { manage(AdminPage.Rooms) }) { navigate(Page.Call) }
                                                    Home.Friends -> Friends(state, model, inCall = call.room != null) { selected = Home.Rooms }
                                                    Home.Account -> Account(activity, state, model, ::navigate, inCall = call.room != null,
                                                        closingAudio = if (releasing) call.status() else null)
                                                    Home.Admin -> AdministrationScreen(state, model, administration, ::manage)
                                                }
                                            }
                                        }
                                        Page.Register, Page.Recover, Page.Pair -> if (state.siteReady) key(state.site?.key) {
                                            if (activePage == Page.Pair) NewDevice(state, model, ::back)
                                            else Setup(activity, activePage == Page.Register, state, model, back = ::back)
                                        }
                                        Page.LocalSettings -> LocalPreferences(activity, state, model, ::navigate, ::back)
                                        Page.Profile -> EditProfile(activity, state, model, ::back)
                                        Page.Devices -> Devices(activity, state, model, ::back)
                                        Page.Logs -> LogSettings(activity, back = ::back)
                                        Page.Storage -> StorageSettings(model, ::back)
                                        Page.Licenses -> LicensesScreen(::back)
                                        Page.Audio -> if (!expiredAudio) AudioSettings(activity, call, model, ::back)
                                        Page.Call, Page.Chat -> if (call.room != null && signed != null) key(call.entryID) {
                                            RoomScreen(activity, state, call, model, activePage == Page.Chat, ::navigate, ::back,
                                                comparing = comparison != null && !minimized,
                                                snackbars = host)
                                        }
                                    }
                                }
                            }
                            // True floating overlay: only the capsules themselves occupy area; everything
                            // around their rounded corners and margins reveals the live scrolling content underneath.
                            Column(
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .then(if (showCall || strip != null || !navigation) Modifier.imePadding() else Modifier),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                if (page != Page.Call && page != Page.Chat) {
                                    SnackbarHost(
                                        hostState = host,
                                        modifier = if (hasOverlay) Modifier.padding(bottom = 4.dp)
                                            else Modifier.navigationBarsPadding().padding(bottom = 8.dp),
                                    ) { data ->
                                        Snackbar(data, shape = RoundedCornerShape(16.dp))
                                    }
                                }
                                if (hasOverlay) {
                                    Column(
                                        Modifier
                                            .fillMaxWidth()
                                            .onSizeChanged { overlayHeightPx = it.height },
                                    ) {
                                        if (strip != null) {
                                            VerificationStrip(strip, bottom = !showCall && !navigation &&
                                                page !in setOf(Page.Call, Page.Chat),
                                                cancel = { model.cancelComparison(strip.id) }) { minimized = false }
                                        }
                                        if (showCall) {
                                            ReturnToCall(call, bottom = !navigation,
                                                navigationEnabled = !changingPreset) { navigate(Page.Call) }
                                        }
                                        if (navigation) HomeNavigation(section, signed, rail = false) { selected = it }
                                    }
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
                    CompareDevices(state, model, if (signed != null) ({ minimized = true }) else null)
                }
                // A failed switch in the room opens the picker with a retry message.
                // Only one surface should ask the user to deal with the route.
                val retryInPicker = page in setOf(Page.Call, Page.Chat) && signed != null && call.room != null &&
                    call.entryID != null && call.chatVisible && call.phase != CallPhase.Leaving
                val inlineError = page == Page.Home && section == Home.Rooms &&
                    state.entryDenialFor(roomSelection.value, call) != null
                val failure = if (inlineError) null else state.failure ?:
                    call.failure?.takeUnless { retryInPicker && it.code == "AUDIO_ROUTE_UNAVAILABLE" }
                if (failure != null && state.idle && state.reviewTarget == null) {
                    val dismiss = { if (state.failure != null) model.clearFeedback() else controller.clearError() }
                    val saved = state.savedSignInTarget
                    if (saved != null) {
                        LoginConfirmDialog(saved.site, saved.slot, state, model, dismiss)
                    } else if (failure.code == "MICROPHONE_PERMISSION") {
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
        Operation.RefreshingRooms -> R.string.refreshing_rooms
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
        onDismissRequest = { if (cancellable && !action.joining) cancel() },
        title = { Text(label, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) },
        text = { LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape)) },
        confirmButton = { if (cancellable) TextButton(cancel) { Text(stringResource(R.string.cancel)) } },
        icon = when (action) {
            Operation.Connecting, Operation.OpeningSavedSite -> R.drawable.ic_link
            Operation.Unlocking, Operation.Recovering, Operation.Confirming -> R.drawable.ic_lock
            Operation.Backup, Operation.Reading -> R.drawable.ic_key
            Operation.ClearingFiles -> R.drawable.ic_attach
            Operation.RefreshingRooms, Operation.Checking -> R.drawable.ic_refresh
            Operation.Submitting -> R.drawable.ic_send
            Operation.SigningOut -> R.drawable.ic_logout
            Operation.Clearing -> R.drawable.ic_account
            Operation.Joining, Operation.CheckingRoom, Operation.Switching -> R.drawable.ic_waveform
            Operation.Loading, Operation.Preparing, Operation.Saving -> R.drawable.ic_tune
        },
    )
}

@Composable
private fun HomeIcon(item: Home, selected: Boolean, renewal: Boolean, size: androidx.compose.ui.unit.Dp = 24.dp) {
    BadgedBox(badge = {
        if (item == Home.Admin && renewal) Badge()
    }) {
        Glyph(if (selected) item.filled else item.outline, Modifier.size(size))
    }
}

@Composable
private fun HomeNavigation(section: Home, user: SignedIn, rail: Boolean, choose: (Home) -> Unit) {
    val items = Home.entries.filter { it != Home.Admin || user.admin }
    val renewal = certificateReminder(user) != null
    val scheme = MaterialTheme.colorScheme
    val chirpPalette = LocalChirpPalette.current
    val view = LocalView.current
    // A labeled Material destination can clear the icon's semantics. Announce the
    // status on the selectable item so it is also read when a keyboard focuses it.
    val certificate = stringResource(R.string.cert_renew)
    fun badgeState(item: Home) = Modifier.semantics {
        if (item == Home.Admin && renewal) stateDescription = certificate
    }
    fun select(item: Home) {
        if (item != section) view.chirpHaptic()
        choose(item)
    }
    if (!rail) {
        val selectedIndex = items.indexOf(section).coerceAtLeast(0)
        val dockInset = if (items.size >= 4) 14.dp else 20.dp
        val activeFill = if (chirpPalette.dark) {
            scheme.primary.copy(alpha = .18f)
        } else {
            scheme.primary.copy(alpha = .10f)
        }
        val activeBorder = when {
            chirpPalette.highContrast -> BorderStroke(1.dp, scheme.primary.copy(alpha = .55f))
            chirpPalette.dark -> BorderStroke(0.5.dp, Color(0x24FFFFFF))
            else -> null
        }
        val capsuleFill = if (chirpPalette.dark) Color(0xE0142233) else Color(0xEAFFFFFF)
        val capsuleBorder = when {
            chirpPalette.highContrast -> BorderStroke(1.dp, scheme.outlineVariant)
            chirpPalette.dark -> BorderStroke(0.75.dp, Color(0x32A9D0FF))
            else -> BorderStroke(0.75.dp, Color(0x2219385C))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(start = dockInset, end = dockInset, top = 4.dp, bottom = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .chirpShadow(CircleShape, elevation = 12.dp),
                shape = CircleShape,
                color = capsuleFill,
                border = capsuleBorder,
            ) {
                BoxWithConstraints(Modifier.fillMaxWidth().padding(5.dp)) {
                    val slotWidth = maxWidth / items.size
                    val pillOffset by animateDpAsState(
                        targetValue = slotWidth * selectedIndex,
                        animationSpec = spring(dampingRatio = .78f, stiffness = 420f),
                        label = "Home nav indicator",
                    )
                    // Sliding concentric glass pill wrapping both icon and label together.
                    Box(
                        Modifier
                            .offset(x = pillOffset)
                            .width(slotWidth)
                            .height(54.dp)
                            .clip(CircleShape)
                            .background(activeFill)
                            .then(if (activeBorder != null) Modifier.border(activeBorder, CircleShape) else Modifier)
                            .clearAndSetSemantics {},
                    )
                    Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
                        for (item in items) {
                            val isSelected = section == item
                            val tint by animateColorAsState(
                                targetValue = if (isSelected) scheme.primary else scheme.onSurfaceVariant.copy(alpha = .78f),
                                animationSpec = tween(180),
                                label = "Home nav tint",
                            )
                            val iconScale by animateFloatAsState(
                                targetValue = if (isSelected) 1.05f else 1f,
                                animationSpec = spring(dampingRatio = .62f, stiffness = Spring.StiffnessMedium),
                                label = "Home nav scale",
                            )
                            val interaction = remember(item) { MutableInteractionSource() }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(54.dp)
                                    .clip(CircleShape)
                                    .selectable(
                                        selected = isSelected,
                                        interactionSource = interaction,
                                        indication = null,
                                        role = Role.Tab,
                                        onClick = { select(item) },
                                    )
                                    .then(badgeState(item))
                                    .padding(horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                            ) {
                                CompositionLocalProvider(LocalContentColor provides tint) {
                                    Box(Modifier.scale(iconScale)) {
                                        HomeIcon(item, isSelected, renewal, size = 22.dp)
                                    }
                                    Text(
                                        stringResource(item.label),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return
    }
    val container = scheme.surfaceContainerLow
    val colors = NavigationRailItemDefaults.colors(
        indicatorColor = scheme.primary.copy(alpha = if (chirpPalette.dark) .18f else .10f),
        selectedIconColor = scheme.primary,
        selectedTextColor = scheme.primary,
        unselectedIconColor = scheme.onSurfaceVariant,
        unselectedTextColor = scheme.onSurfaceVariant,
    )
    Row {
        NavigationRail(containerColor = container) {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!compactWindowHeight()) {
                    Spacer(Modifier.height(20.dp))
                    ChirpAppIcon()
                    Spacer(Modifier.height(36.dp))
                }
                for (item in items) NavigationRailItem(
                    selected = section == item,
                    onClick = { select(item) },
                    icon = { HomeIcon(item, section == item, renewal) },
                    modifier = badgeState(item),
                    label = {
                        Text(
                            stringResource(item.label),
                            fontWeight = if (section == item) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    },
                    colors = colors,
                )
            }
        }
        VerticalDivider(thickness = 0.5.dp, color = chirpPalette.hairline)
    }
}

@Composable
internal fun ReturnToCall(call: CallState, bottom: Boolean, navigationEnabled: Boolean = true, open: () -> Unit) {
    val room = call.room ?: return
    val tones = LocalChirpTones.current
    val palette = LocalChirpPalette.current
    val highlight = call.highlightReturn
    val bg = if (highlight) roomCaution().first else tones.mint.container
    val fg = if (highlight) roomCaution().second else tones.mint.ink
    val border = if (highlight) tones.amber.border else tones.mint.border
    val pillShape = CircleShape
    val actionLabel = stringResource(if (call.chatVisible) R.string.back_to_room else call.returnLabel)
    Box(
        Modifier
            .fillMaxWidth()
            .then(if (bottom) Modifier.navigationBarsPadding() else Modifier)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = 18.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            onClick = open,
            enabled = navigationEnabled,
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .chirpShadow(pillShape, elevation = if (palette.dark) 0.dp else 4.dp),
            shape = pillShape,
            color = bg,
            contentColor = fg,
            border = if (palette.highContrast) BorderStroke(1.dp, border) else null,
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(fg))
                Glyph(R.drawable.ic_waveform, Modifier.size(18.dp), tint = fg)
                Text(
                    room.title(),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                )
                Glyph(R.drawable.ic_chevron, Modifier.size(16.dp), tint = fg)
            }
        }
    }
}

@Composable
private fun successLabel(result: Success) = stringResource(when (result) {
    Success.Issued -> R.string.device_issued
    Success.Paired -> R.string.device_saved
    Success.VerifiedLocally -> R.string.verified_locally
    Success.Forgotten -> R.string.forgotten_devices
    Success.Updated -> R.string.updated
    Success.Revoked -> R.string.revoked_done
    Success.Cleared -> R.string.local_cleared
    Success.FilesCleared -> R.string.cache_cleared
    Success.SignedOut -> R.string.signed_out
    Success.LoginRestored -> R.string.login_restored
    Success.Exported -> R.string.file_exported
    Success.Submitted -> R.string.admin_done
})
