@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.os.SystemClock
import android.icu.text.ListFormatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

@Composable
internal fun CallState.status() = stringResource(phaseLabel)

@Composable
internal fun RoomScreen(
    activity: ComponentActivity, state: MainState, call: CallState, model: MainViewModel, chat: Boolean,
    navigate: (Page) -> Unit, back: () -> Unit, comparing: Boolean = false,
    snackbars: SnackbarHostState? = null,
    editComparison: (Comparison, String, Boolean) -> Unit = model::editComparison,
    hinges: List<HingeInfo> = displayHinges(),
) {
    val activeRoom = call.room ?: return
    val room = state.signed?.lobby?.rooms?.firstOrNull { it.id == activeRoom.id } ?: activeRoom
    LogScreen(LogEvent.room)
    if (call.phase == CallPhase.Leaving) {
        LeavingRoom(room, call, back)
        return
    }
    val entry = call.entryID ?: return
    var member by remember(entry) { mutableStateOf<RoomAuthor?>(null) }
    var history by remember(entry) { mutableStateOf<Pair<MessageScope, Boolean>?>(null) }
    var detail by remember(entry) { mutableStateOf(false) }
    var leave by remember(entry) { mutableStateOf(false) }
    val onClose = {
        if (call.admitted || call.chatVisible) leave = true
        else model.leave(entry, confirmed = false)
    }
    var showWaiting by remember(entry) { mutableStateOf(false) }
    var showSecurity by remember(entry) { mutableStateOf(false) }
    val ownRequest = call.waiting.singleOrNull { it.id == entry }
    val choices = state.roomChoices(call).takeUnless { call.security.level == SecurityLevel.Unsafe }.orEmpty()
    val review = state.roomReview?.takeIf { it in choices }
    val verification = state.comparison?.takeIf {
        val binding = it.room?.target
        call.admitted && binding != null && binding.login === state.signed?.verificationLogin && binding.site == state.site &&
            binding.room == room.id && binding.localEntry == entry &&
            (call.audience == null || binding.session == call.audience.session)
    }
    val incoming = choices.firstOrNull { it.invitation != null && it.invitation.id !in state.reviewedInvitations }
    val rows = call.security.verificationRows(call.members.map { it.author }, choices, verification?.room)
    val focus = LocalFocusManager.current
    val verify: (VerificationChoice) -> Unit = { choice ->
        focus.clearFocus()
        member = null
        history = null
        showSecurity = false
        if (verification?.room?.target == choice.target) editComparison(verification, verification.note, false)
        else model.reviewVerification(choice)
    }
    val checking = verification?.minimized == false || review != null
    fun hideCheck() {
        focus.clearFocus()
        if (review != null) model.reviewVerification(null)
        if (verification != null && !verification.minimized) editComparison(verification, verification.note, true)
    }
    BackHandler(checking, ::hideCheck)
    val memberWaiting = call.admitted && call.waiting.isNotEmpty() && ownRequest == null
    val manageWaiting = memberWaiting && state.signed?.admin == true
    LaunchedEffect(manageWaiting) { if (!manageWaiting) showWaiting = false }
    var collapsed by rememberSaveable(entry) { mutableStateOf(false) }
    val selected = member
    val target = call.members.singleOrNull {
        selected != null && it.person.entry == selected.entry && it.person.account == selected.account &&
            it.person.device == selected.device && (!it.author.confirmed || it.author.sameDevice(selected))
    }
    LaunchedEffect(target == null) { if (target == null) member = null }
    val documents = rememberRoomDocuments(model, call)
    val mic = {
        if (call.wantsMic) model.calls.mute(entry)
        else model.calls.openMicrophone(entry, call.microphoneRevision)
    }
    val obscured = comparing || detail || target != null || history != null || leave || showWaiting || showSecurity || checking
    val inChat = chat && call.chatVisible
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        AdaptivePair(showDetail = inChat && !checking, fraction = .48f, minSplitHeight = 0.dp, hinges = hinges,
            allowSplit = call.chatVisible && !checking && (!collapsed || chat),
            frame = { split, foldWidth, panes ->
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val compact = maxHeight < 450.dp || WindowInsets.isImeVisible
                    val bar = if (foldWidth == null) Modifier.fillMaxWidth() else Modifier.width(foldWidth)
                    Column(Modifier.fillMaxSize()) {
                        Column(bar) {
                            RoomHeader(room, call, compact, back = {
                                when {
                                    checking -> hideCheck()
                                    split -> navigate(Page.Home)
                                    else -> back()
                                }
                            }, audio = { hideCheck(); navigate(Page.Audio) }, details = { detail = true }) {
                                if (verification != null && !verification.minimized && WindowInsets.isImeVisible) {
                                    TextButton(::hideCheck) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text(stringResource(R.string.minimize_verification))
                                            ComparisonClock(verification)
                                        }
                                    }
                                } else if (verification?.minimized == true) {
                                    TextButton({ verify(checkNotNull(verification.room)) }) {
                                        Text(stringResource(R.string.sas_resume), maxLines = 2)
                                    }
                                } else if (incoming != null && state.comparison == null && review == null) {
                                    InvitationNotice(incoming, !state.blocking) { verify(incoming) }
                                }
                            }
                            if (call.admitted) SecurityBar(call.security) { showSecurity = true }
                        }
                        Box(Modifier.weight(1f)) { panes() }
                        if (snackbars != null && (!call.chatVisible || !split && !inChat || checking)) SnackbarHost(snackbars)
                        Box(bar) {
                            CallDeck(call, model.calls, mic, compact, inChat && !split && !checking, split, onClose) {
                                hideCheck()
                                collapsed = split
                                navigate(if (split || inChat && !checking) Page.Call else Page.Chat)
                            }
                        }
                    }
                }
            }, leading = {
                if (verification != null && !verification.minimized) key(verification.id) {
                    RoomComparison(verification, choices.any { it.target == verification.room?.target }, model, editComparison)
                } else if (review != null) {
                    ReviewVerification(review, state, model)
                } else LazyColumn(Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp, 10.dp, 16.dp, 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (memberWaiting) item("waiting") {
                        WaitingSummary(if (manageWaiting) ({ showWaiting = true }) else null)
                    }
                    if (call.held || call.showWarning && ownRequest == null)
                        item("status") { CallHelp(call) }
                    if (state.maintenance.active) item("maintenance") { MaintenanceNotice(state.maintenance) }
                    if (call.systemMuted) item("systemMuted") { Notice(stringResource(R.string.system_muted), icon = R.drawable.ic_mic_off) }
                    if (call.audioStartDelayed && !call.held) item("audioStart") {
                        val delayed = call.delayedAudio
                        val affected = call.members.filter { it.person.entry in delayed }.map { it.author }
                        val names = affected.map { it.deviceName() }
                        val locale = LocalConfiguration.current.locales[0]
                        val note = if (names.isEmpty()) stringResource(R.string.voice_start_help)
                        else stringResource(R.string.voice_start_members, ListFormatter.getInstance(locale).format(names))
                        Banner(stringResource(R.string.voice_start_delayed), note, R.drawable.ic_headphones, warning = true) {
                            if (names.isNotEmpty()) Button({ model.calls.retryReception(entry, affected) }) { Text(stringResource(R.string.retry_voice)) }
                            TextButton({ if (model.calls.admission?.entry == entry) model.calls.listen(false) }) { Text(stringResource(R.string.continue_without_listening)) }
                        }
                    }
                    if (ownRequest != null) item("own-request") {
                        WaitingCard(ownRequest, call)
                    }
                    if (ownRequest == null && call.members.isNotEmpty()) item("members") {
                        SectionHeading(stringResource(R.string.room_members), trailing = call.members.size.toString())
                    }
                    if (ownRequest == null) items(call.members, key = { "p-${it.person.entry}" }) { person ->
                        VoiceRow(person, call, state) { member = person.author }
                    }
                    if (ownRequest == null && call.members.size == 1 && call.live) item("solo") {
                        Detail(stringResource(R.string.solo_note), Modifier.padding(horizontal = 12.dp))
                    }
                }
            }, detail = {
                ChatPanel(state, call, model, documents, obscured, snackbars) { scope, unpublished ->
                    history = scope to unpublished
                }
            })
    }
    if (manageWaiting && showWaiting) WaitingSheet(state, call, model) { showWaiting = false }
    if (showSecurity && call.admitted) SecuritySheet(call, state, rows, verify, onClose) { showSecurity = false }
    if (detail) CallInformation(room, call, state) { detail = false }
    val snapshot = history
    val author = snapshot?.first?.author ?: target?.author
    if (author != null) MemberPanel(state, call, author, snapshot?.first, snapshot?.second == true, model, rows, verify) {
        member = null
        history = null
    }
    if (call.selectedFiles.isNotEmpty()) call.selecting?.let { selection ->
        key(selection.id) { FileSelection(activity, call, model.calls, selection, state.canUseChat(call, obscured)) }
    }
    if (leave) Decision(stringResource(R.string.leave_room), stringResource(R.string.leave_now), { leave = false }, {
        leave = false
        model.leave(entry, confirmed = true)
    }, danger = true, icon = R.drawable.ic_call_end) { Text(stringResource(R.string.leave_effect)) }
}

/** No member, chat or audio actions survive withdrawal. Back never interrupts the receipt. */
@Composable
private fun LeavingRoom(room: LobbyRoom, call: CallState, back: () -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column {
                TideBanner(TidePlacement.Room) {
                    Glyph(R.drawable.ic_waveform)
                    Text(room.title(), style = MaterialTheme.typography.headlineSmall, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest)
                    Text(call.status(), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        TextButton(back) { Text(stringResource(R.string.return_to_directory)) }
    }
}

@Composable
private fun RoomHeader(
    room: LobbyRoom, call: CallState, compact: Boolean, back: () -> Unit, audio: () -> Unit, details: () -> Unit,
    notice: @Composable () -> Unit,
) {
    val focus = LocalFocusManager.current
    Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 0.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Glyph(R.drawable.ic_back, label = stringResource(R.string.back)) }
        Column(Modifier.weight(1f)) {
            Text(room.title(), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(call.status(), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.widthIn(max = 112.dp)) { notice() }
        if (WindowInsets.isImeVisible) IconButton({ focus.clearFocus() }) {
            Glyph(R.drawable.ic_keyboard_down, label = stringResource(R.string.hide_keyboard))
        } else {
            IconButton(audio) { Glyph(R.drawable.ic_tune, label = stringResource(R.string.audio_settings)) }
            IconButton(details) {
                RotationRing(call)
                Glyph(R.drawable.ic_key, Modifier.size(20.dp), label = stringResource(R.string.room_details))
            }
        }
    }
}

@Composable
private fun CallHelp(call: CallState) {
    if (call.held) {
        Detail(stringResource(if (call.listening) R.string.resume_explain else R.string.resume_keeps_paused))
        return
    }
    LinearProgressIndicator(Modifier.fillMaxWidth())
    Detail(stringResource(when {
        call.chatVisible -> R.string.paused_for_keys
        call.connectingMedia -> R.string.voice_connecting_hint
        else -> R.string.securing_help
    }))
}

@Composable
private fun CallDeck(
    call: CallState, control: CallController, mic: () -> Unit, compact: Boolean, inChat: Boolean, split: Boolean,
    leave: () -> Unit, toggleChat: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerLow, tonalElevation = 1.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = if (compact) 2.dp else 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (!call.chatVisible && (!call.admitted || !call.wantsMic && !call.held)) {
                Button(leave, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer)) {
                    Glyph(R.drawable.ic_call_end)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(if (call.admitted) R.string.leave_action else R.string.cancel_request))
                }
                return@Column
            }
            val wanted = call.wantsMic
            val pending = wanted && !call.micOn
            val audio by control.audio.state.collectAsStateWithLifecycle()
            val risk = call.microphoneNotice
            if (risk != null) Text(stringResource(risk),
                Modifier.padding(start = 6.dp, end = 6.dp, top = if (compact) 6.dp else 2.dp, bottom = 2.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelMedium,
                color = colors.error)
            val small = compact || LocalDensity.current.fontScale > 1.15f
            Row(Modifier.widthIn(max = 560.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                // Replacing the button also cancels an in-flight gesture if the system mutes first.
                key(wanted) {
                    DeckAction(
                        if (wanted) R.drawable.ic_mic_off else R.drawable.ic_mic,
                        if (pending) R.string.cancel_microphone else if (wanted) R.string.call_close_mic else R.string.call_open_mic,
                        if (pending) R.string.cancel_microphone else if (wanted) R.string.mute else R.string.unmute,
                        enabled = call.canToggleMic && (wanted || !audio.changingPreset),
                        fill = if (wanted) colors.primary else colors.primaryContainer,
                        busy = call.micChanging, compact = small, onClick = mic,
                        state = stringResource(when {
                            call.systemMuted -> R.string.system_muted
                            call.micOn && audio.activation -> if (audio.reading.open) R.string.audio_activation_open else R.string.audio_activation_wait
                            call.micOn -> R.string.microphone_on
                            wanted -> R.string.mic_starting
                            else -> R.string.microphone_off
                        }),
                    )
                }
                RoomAudioOutputButton(call, audio.changingPreset, observed = audio.actualOutput, compact = small, clearFailure = {
                    val latest = control.state.value
                    if (latest.entryID == call.entryID && latest.failure?.code == "AUDIO_ROUTE_UNAVAILABLE") control.clearError()
                }) { target, quickFrom ->
                    if (control.admission?.entry == call.entryID) control.route(target, quickFrom)
                }
                val listen = call.listening
                val action = when {
                    call.held -> R.string.resume_audio
                    listen -> R.string.pause_listening
                    else -> R.string.enable_listening
                }
                key(listen, call.held) {
                    DeckAction(if (listen && !call.held) R.drawable.ic_headphones else R.drawable.ic_speaker_off,
                        if (listen && !call.held) R.string.call_pause else R.string.call_listen, action,
                        enabled = call.canChooseListening && !call.resumingAudio, compact = small,
                        state = stringResource(if (listen && !call.held) R.string.listening_on else R.string.listening_paused)) {
                        if (control.admission?.entry == call.entryID) {
                            if (call.held) control.resume() else control.listen(!listen)
                        }
                    }
                }
                DeckAction(if (inChat) R.drawable.ic_group else R.drawable.ic_chat,
                    if (inChat) R.string.call_people else if (split) R.string.call_hide else R.string.call_chat,
                    if (inChat) R.string.room_members else if (split) R.string.hide_chat else R.string.room_chat,
                    enabled = call.chatVisible, compact = small, badge = if (inChat || split) 0 else call.chat.unread, onClick = toggleChat)
                DeckAction(R.drawable.ic_call_end, R.string.leave_now, R.string.leave_action,
                    enabled = true, compact = small, fill = colors.error, onClick = leave)
            }
        }
    }
}

@Composable
internal fun RowScope.DeckAction(
    icon: Int, caption: Int, action: Int, enabled: Boolean, badge: Int = 0, compact: Boolean = false,
    fill: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.secondaryContainer,
    state: String? = null, busy: Boolean = false, longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(action)
    val shape = MaterialTheme.shapes.large
    Surface(Modifier.weight(1f).heightIn(min = if (compact) 48.dp else 64.dp).clip(shape)
        .combinedClickable(enabled = enabled, role = Role.Button, onLongClickLabel = longClickLabel,
            onLongClick = onLongClick, onClick = onClick)
        .semantics {
            contentDescription = description
            if (state != null) stateDescription = state
        },
        shape = shape,
        color = if (enabled || busy) fill else colors.surfaceContainer,
        contentColor = if (enabled || busy) contentColorFor(fill) else colors.onSurface.copy(alpha = .38f)) {
        Column(Modifier.padding(horizontal = 2.dp, vertical = if (compact) 4.dp else 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 3.dp, Alignment.CenterVertically)) {
            BadgedBox(badge = {
                if (badge > 0) Badge { Text(if (badge > 99) "99+" else badge.toString()) }
            }) {
                if (busy) {
                    // A pending microphone can still be muted. Keep the action
                    // visible even on a primary-colored button and between frames.
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        val ink = LocalContentColor.current
                        CircularProgressIndicator(Modifier.fillMaxSize(), color = ink, strokeWidth = 2.dp,
                            trackColor = ink.copy(alpha = .24f))
                        Glyph(icon, Modifier.size(14.dp))
                    }
                } else Glyph(icon)
            }
            val cancelling = action == R.string.cancel_microphone
            if (!compact || cancelling || action == R.string.mute || action == R.string.unmute) {
                Text(stringResource(caption), Modifier.clearAndSetSemantics {},
                    maxLines = if (cancelling) 2 else 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun VoiceRow(member: MemberView, call: CallState, state: MainState, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val person = member.person
    val author = member.author
    val mine = author.own
    val feedback = if (mine) call.reportedAudio(call.micOn) else member.audio
    val speaking = author.confirmed && call.live && (if (mine) feedback?.microphone == true else call.listening) &&
        person.entry in call.speaking
    val title = author.title()
    val level = call.volumes[person.entry] ?: 1f
    Surface(open, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = if (speaking) colors.secondaryContainer else colors.surfaceContainerLow) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (author.confirmed) RoomAvatar(state, author, 52, speaking)
            else Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Glyph(R.drawable.ic_fingerprint, tint = colors.onSurfaceVariant)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (author.confirmed) {
                    Text(if (mine) author.platformName() else author.platformName() + " · " + author.statusLabel(),
                        style = MaterialTheme.typography.labelMedium, color = colors.primary)
                    if (call.members.any { it.author.entry != author.entry && it.author.shortName() == author.shortName() }) {
                        author.fingerprint?.let {
                            Text(stringResource(R.string.fingerprint_prefix, it.take(12)),
                                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        }
                    }
                }
                val ear = when (feedback?.listening) {
                    true -> stringResource(R.string.listening_on)
                    false -> stringResource(R.string.listening_paused)
                    null -> stringResource(R.string.audio_unknown)
                }
                val volume = when {
                    !author.remote || level == 1f -> null
                    level == 0f -> stringResource(R.string.member_muted)
                    else -> stringResource(R.string.member_volume, (level * 100f + .5f).toInt())
                }
                Text(listOfNotNull(ear, volume).joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
                if (person.entry in call.delayedAudio) Detail(stringResource(R.string.voice_delayed), error = true)
            }
            if (feedback != null || speaking) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (feedback != null) Glyph(if (feedback.microphone) R.drawable.ic_mic else R.drawable.ic_mic_off,
                    label = if (feedback.microphone) stringResource(R.string.microphone_on) else stringResource(R.string.microphone_off),
                    tint = if (speaking) colors.primary else colors.onSurfaceVariant)
                if (feedback != null) Glyph(if (feedback.listening) R.drawable.ic_headphones else R.drawable.ic_speaker_off,
                    Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                if (speaking) {
                    val speakingLabel = stringResource(R.string.voice_activity)
                    SpeechSignal(colors.primary, Modifier.size(24.dp).semantics { contentDescription = speakingLabel })
                }
            }
            Glyph(R.drawable.ic_chevron)
        }
    }
}

@Composable
private fun MemberPanel(
    state: MainState, call: CallState, author: RoomAuthor, scope: MessageScope?, unpublished: Boolean,
    model: MainViewModel, rows: List<VerificationRow>, verify: (VerificationChoice) -> Unit, close: () -> Unit,
) {
    val s = state.signed ?: return
    val owner = if (scope == null) call.entryID else scope.recipients.singleOrNull { it.own }?.entry
    val live = call.admitted && call.currentRemote(owner, author) &&
        (scope == null || (scope.audience.sid == call.audience?.sid && scope.audience.session == call.audience.session))
    val row = rows.singleOrNull { it.author.sameDevice(author) }
    val title = if (scope == null) R.string.member_details else R.string.message_details
    ReadOnlyDialog(stringResource(title), close) {
        if (scope != null) SectionHeading(stringResource(if (unpublished) R.string.not_shared else R.string.message_author))
        if (author.confirmed) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RoomAvatar(state, author, 44)
                Column(Modifier.weight(1f)) { author.Summary() }
            }
        } else Detail(stringResource(R.string.identity_pending_note))
        if (scope != null) {
            author.IdentityDisclosure()
            SettingsDisclosure(R.drawable.ic_group,
                stringResource(if (unpublished) R.string.planned_recipients else R.string.message_recipients,
                    scope.recipients.size), null) {
                if (!unpublished) Detail(stringResource(R.string.message_scope_help))
                RecipientDetails(scope.recipients)
            }
        }
        if (live) {
            if (scope != null) SectionHeading(stringResource(R.string.current_playback))
            row?.status?.let { Detail(it.label()) }
            if (row != null) VerificationAction(row, state, verify)
            MemberPlayback(call, author, model.calls)
            val sample = call.reception?.takeIf { call.listening && !call.held &&
                (call.live || call.audioStartDelayed) && it.fresh(SystemClock.elapsedRealtime()) }
            val tracks = sample?.tracks.orEmpty().filter { it.identity == author.entry }.sortedBy { it.trackID }
            val status = memberAudioStatus(sample?.participants?.contains(author.entry) == true, tracks)
            HorizontalDivider()
            SectionHeading(stringResource(R.string.local_voice))
            Detail(when {
                call.held -> stringResource(R.string.held_call)
                !call.listening -> stringResource(R.string.listening_paused)
                sample == null -> stringResource(R.string.no_sample)
                else -> status.label()
            })
            if (tracks.isNotEmpty()) {
                SettingsDisclosure(R.drawable.ic_waveform, stringResource(R.string.call_diagnostics), null) {
                    tracks.forEachIndexed { index, track ->
                        TrackDetails(track, if (tracks.size > 1) index + 1 else null)
                    }
                    Detail(stringResource(R.string.listening_limits))
                }
            }
        }
        if (scope == null) author.IdentityDisclosure()
        val place = s.lobby.rooms.singleOrNull { it.id == call.room?.id }
        val person = place?.members?.singleOrNull { it.entry == author.entry && it.account == author.account }
        if (s.admin && live && scope == null && place != null && person != null) TextButton({
            model.prepareAdmin(AdminAction.Kick(place.id, author.entry, person))
            close()
        }, enabled = !state.blocking) { Text(stringResource(R.string.kick), color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
internal fun MemberPlayback(call: CallState, author: RoomAuthor, controller: CallController) {
    val level = call.volumes[author.entry] ?: 1f
    val locale = LocalConfiguration.current.locales[0]
    val percent = remember(locale) { java.text.NumberFormat.getPercentInstance(locale) }.format(level)
    SectionHeading(stringResource(R.string.listen_volume), trailing = percent)
    val slider = rememberSliderState(value = level, steps = 39, trackRange = 0f..2f)
    slider.value = level
    Slider(slider, { controller.setVolume(call.entryID, author, it) }, colors = audioSliderColors(),
        modifier = Modifier.semantics {
            contentDescription = author.deviceName()
            // The midpoint of a 0–200% gain control is normal playback.
            stateDescription = percent
        })
    Detail(stringResource(if (call.listening) R.string.volume_local_only else R.string.volume_when_listening))
    Actions {
        val toggled = call.toggledVolume(author.entry)
        if (level != 1f && toggled != 1f) {
            TextButton({ controller.setVolume(call.entryID, author, 1f) }) { Text(stringResource(R.string.reset_volume)) }
        }
        FilledTonalButton({ controller.setVolume(call.entryID, author, toggled) }) {
            Text(if (level == 0f) stringResource(R.string.unmute_member, (toggled * 100f + .5f).toInt())
                else stringResource(R.string.mute_member))
        }
    }
    if (author.entry in call.delayedAudio) FilledTonalButton({
        controller.retryReception(call.entryID, listOf(author))
    }) { Text(stringResource(R.string.retry_voice)) }
}

@Composable
private fun MemberAudioStatus.label() = stringResource(when (this) {
    MemberAudioStatus.NoTransport -> R.string.track_no_transport
    MemberAudioStatus.NoTrack -> R.string.track_not_published
    MemberAudioStatus.Muted -> R.string.microphone_off
    MemberAudioStatus.NetworkLost -> R.string.track_network_lost
    MemberAudioStatus.SubscriptionFailed -> R.string.track_subscription_failed
    MemberAudioStatus.Unsubscribed -> R.string.track_unsubscribed
    MemberAudioStatus.NotPlayable -> R.string.track_not_playable
    MemberAudioStatus.DecryptionFailed -> R.string.track_decrypt_failed
    MemberAudioStatus.Verified -> R.string.track_verified
    MemberAudioStatus.Waiting -> R.string.track_waiting
})

@Composable
private fun TrackDetails(value: TrackDiagnostic, index: Int?) {
    val unknown = stringResource(R.string.unknown)
    val quality = stringResource(when (value.quality) {
        "EXCELLENT" -> R.string.quality_excellent
        "GOOD" -> R.string.quality_good
        "POOR" -> R.string.quality_poor
        "LOST" -> R.string.quality_lost
        else -> R.string.unknown
    })
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { java.text.NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 } }
    fun ms(value: Double?) = value?.takeIf { it.isFinite() && it >= 0 }?.let { "${formatter.format(it)}\u00a0ms" } ?: unknown
    val ago = value.authenticatedAgeMS(SystemClock.elapsedRealtime())
    val subscription = stringResource(when {
        // The member summary already identifies a single failed subscription.
        value.subscriptionFailed && index != null -> R.string.track_subscription_failed
        value.subscribed -> R.string.subscribed
        else -> R.string.track_unsubscribed
    })
    val playback = when {
        value.muted -> stringResource(R.string.microphone_off)
        !value.subscribed || value.subscriptionFailed -> null
        value.decryptionFailed -> stringResource(R.string.track_decrypt_failed)
        value.playable -> stringResource(R.string.track_playable)
        else -> stringResource(R.string.track_not_playable)
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (index != null) SectionHeading(stringResource(R.string.track_index, index))
            Text(stringResource(R.string.quality_now, quality), style = MaterialTheme.typography.titleSmall)
            Detail(listOfNotNull(subscription, playback).joinToString(" · "))
            Detail(if (ago != null) stringResource(R.string.last_verified, ago / 1_000)
                else stringResource(R.string.no_verified_frame))
            HorizontalDivider(Modifier.padding(vertical = 2.dp))
            Detail(stringResource(R.string.track_packets, value.received?.let { formatter.format(it) } ?: unknown,
                value.lost?.let { formatter.format(it) } ?: unknown))
            Detail(stringResource(R.string.track_timing, ms(value.jitterMS), ms(value.roundTripMS), ms(value.averageJitterBufferMS)))
        }
    }
}
