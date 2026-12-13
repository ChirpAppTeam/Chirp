@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.os.SystemClock
import android.icu.text.ListFormatter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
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
    resumeVerification: () -> Unit = {},
    snackbars: SnackbarHostState? = null,
) {
    val activeRoom = call.room ?: return
    val room = state.signed?.lobby?.rooms?.firstOrNull { it.id == activeRoom.id } ?: activeRoom
    LogScreen(LogEvent.room)
    if (call.phase == CallPhase.Leaving) {
        LeavingRoom(room, call, back)
        return
    }
    var member by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf(false) }
    var leave by remember { mutableStateOf(false) }
    val onClose = {
        if (call.chat.messages.isNotEmpty() || call.chat.draft.isNotEmpty() ||
            call.files.items.isNotEmpty() || call.files.senderBusy) leave = true else model.leave()
    }
    val entry = call.entryID ?: return
    var showWaiting by remember(entry) { mutableStateOf(false) }
    val ownRequest = call.waiting.singleOrNull { it.id == entry }
    val memberWaiting = call.waiting.isNotEmpty() && ownRequest == null
    LaunchedEffect(memberWaiting) { if (!memberWaiting) showWaiting = false }
    val waiting: (@Composable () -> Unit)? = if (memberWaiting) ({
        WaitingSummary(state, call, showWaiting) { showWaiting = true }
    }) else null
    var collapsed by rememberSaveable(entry) { mutableStateOf(false) }
    val target = call.members.firstOrNull { it.person.entry == member }
    LaunchedEffect(target == null) { if (target == null) member = null }
    val documents = rememberRoomDocuments(model)
    val requestMic = key(entry, call.microphoneRevision) {
        val scope = rememberCoroutineScope()
        val denied = stringResource(R.string.microphone_denied_muted)
        rememberPermission(activity, ChirpPermission.Microphone, onRetryableDenial = {
            scope.launch { snackbars?.showSnackbar(denied) }
        }) {
            model.calls.microphone(entry, true, call.microphoneRevision)
        }
    }
    val mic = { if (call.wantsMic) model.calls.microphone(entry, false) else requestMic() }
    val obscured = comparing || detail || target != null || leave || showWaiting
    AdaptivePair(showDetail = chat && call.chatVisible, fraction = .48f, allowSplit = !collapsed || chat, leading = { split ->
        Scaffold(snackbarHost = {
            if (snackbars != null && (!split || !chat || !call.chatVisible)) SnackbarHost(snackbars)
        }, topBar = {
            Column {
                ScreenBar(room.title(), if (chat && split) ({ navigate(Page.Home) }) else back, actions = {
                    IconButton({ navigate(Page.Audio) }) { Glyph(R.drawable.ic_tune, label = stringResource(R.string.audio_settings)) }
                    IconButton({ detail = true }) { Glyph(R.drawable.ic_notice, label = stringResource(R.string.room_details)) }
                })
                waiting?.invoke()
            }
        }, bottomBar = {
            CallDeck(call, model.calls, mic, if (split) null else ({ collapsed = false; navigate(Page.Chat) }), onClose)
        }) { inner ->
            LazyColumn(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner),
                contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (ownRequest == null || call.held) item("status") { CallHeader(call, model.calls, { detail = true }) }
                if (state.maintenance.active) item("maintenance") { MaintenanceNotice(state.maintenance) }
                if (call.systemMuted) item("systemMuted") { Notice(stringResource(R.string.system_muted), icon = R.drawable.ic_mic_off) }
                if (call.audioStartDelayed && !call.held) item("audioStart") {
                    val delayed = call.delayedAudio
                    val names = call.members.mapNotNull { member ->
                        member.author?.friend?.label?.takeIf { member.person.entry in delayed }
                    }
                    val locale = LocalConfiguration.current.locales[0]
                    val note = if (names.isEmpty()) stringResource(R.string.voice_start_help)
                    else stringResource(R.string.voice_start_members, ListFormatter.getInstance(locale).format(names))
                    Banner(stringResource(R.string.voice_start_delayed), note, R.drawable.ic_headphones, warning = true) {
                        if (names.isNotEmpty()) Button({ model.calls.retryReception() }) { Text(stringResource(R.string.retry_voice)) }
                        TextButton({ model.calls.listen(false) }) { Text(stringResource(R.string.continue_without_listening)) }
                    }
                }
                if (ownRequest != null) item("own-request") {
                    WaitingCard(ownRequest, state, call, model, resumeVerification)
                }
                if (ownRequest == null && call.members.isNotEmpty()) item("members") {
                    SectionHeading(stringResource(R.string.room_members), trailing = call.members.size.toString())
                }
                if (ownRequest == null) items(call.members, key = { "p-${it.person.entry}" }) { person ->
                    VoiceRow(person, call, state) { member = person.person.entry }
                }
                if (ownRequest == null && call.members.size == 1 && call.live) item("solo") {
                    Detail(stringResource(R.string.solo_note), Modifier.padding(horizontal = 12.dp))
                }
            }
        }
    }, detail = { split ->
        if (call.chatVisible) ChatPanel(state, call, model, if (split) null else back, documents,
            snackbars = snackbars?.takeIf { !split || chat },
            details = if (split) null else ({ detail = true }),
            obscured = obscured,
            waiting = if (split) null else waiting, hide = if (!split) null else ({
                collapsed = true
                if (chat) navigate(Page.Call)
            }))
        else Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            EmptyState(R.drawable.ic_lock, stringResource(R.string.room_chat), stringResource(R.string.chat_when_ready))
        }
    })
    if (memberWaiting && showWaiting) {
        WaitingSheet(state, call, model, resumeVerification) { showWaiting = false }
    }
    if (detail) CallInformation(room, call, state) { detail = false }
    if (target != null) MemberPanel(state, call, target, model) { member = null }
    if (call.selectedFiles.isNotEmpty()) call.selecting?.let { selection ->
        key(selection.id) { FileSelection(activity, call, model.calls, selection, state.canUseChat(call, obscured)) }
    }
    if (leave) Decision(stringResource(R.string.leave_room), stringResource(R.string.leave_now), { leave = false }, {
        leave = false
        model.leave()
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
private fun CallHeader(call: CallState, control: CallController, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    if (call.held) {
        Banner(stringResource(R.string.held_call),
            stringResource(if (call.listening) R.string.resume_explain else R.string.resume_keeps_paused),
            R.drawable.ic_headphones, warning = true) {
            Button(control::resume, enabled = !call.resumingAudio) {
                Text(stringResource(if (call.resumingAudio) R.string.resuming_audio else R.string.resume_audio))
            }
        }
        return
    }
    val audio by control.audio.state.collectAsStateWithLifecycle()
    Surface(open, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = if (call.showWarning) colors.secondaryContainer else colors.primaryContainer) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(when {
                    call.switchingKeys -> R.drawable.ic_key
                    call.live -> R.drawable.ic_lock
                    else -> R.drawable.ic_waveform
                })
                Text(call.status(), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Glyph(R.drawable.ic_chevron, label = stringResource(R.string.key_details))
            }
            if (call.showWarning) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(when {
                    call.recoveringVoice -> R.string.paused_for_keys
                    call.chatVisible -> R.string.paused_for_keys
                    call.connectingMedia -> R.string.voice_connecting_hint
                    else -> R.string.securing_help
                }), style = MaterialTheme.typography.bodyMedium)
                if (call.wantsMic) Text(stringResource(R.string.mic_return_notice), style = MaterialTheme.typography.labelLarge)
            } else {
                Text(when {
                    call.switchingKeys && call.micRequested -> stringResource(R.string.mic_waiting_for_key)
                    call.micOn && audio.activation -> if (audio.reading.open) stringResource(R.string.audio_activation_open) else stringResource(R.string.audio_activation_wait)
                    call.micOn -> stringResource(R.string.microphone_on)
                    call.micRequested -> stringResource(R.string.mic_starting)
                    else -> stringResource(R.string.microphone_off)
                } + "  ·  " + when {
                    !call.listening -> stringResource(R.string.listening_paused)
                    else -> call.outputName(audio.actualOutput) ?: stringResource(R.string.listening_on)
                }, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                call.keys?.let { keys ->
                    Text(if (keys.previous) stringResource(R.string.keys_previous_number, keys.sample.number)
                        else pluralStringResource(R.plurals.round_members, keys.sample.members, keys.sample.number, keys.sample.members),
                        style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun CallDeck(call: CallState, control: CallController, mic: () -> Unit, chat: (() -> Unit)?, leave: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerLow, tonalElevation = 1.dp,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal +
            WindowInsetsSides.Bottom)).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!call.chatVisible && !call.wantsMic) {
                Button(leave, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer)) {
                    Glyph(R.drawable.ic_call_end)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(if (call.admitted) R.string.leave_action else R.string.cancel_request))
                }
                return@Column
            }
            val wanted = call.wantsMic
            val audio by control.audio.state.collectAsStateWithLifecycle()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Replacing the button also cancels an in-flight gesture if the system mutes first.
                key(wanted) {
                    DeckAction(
                        if (wanted) R.drawable.ic_mic_off else R.drawable.ic_mic,
                        if (wanted) R.string.call_close_mic else R.string.call_open_mic,
                        if (wanted) R.string.mute else R.string.unmute,
                        enabled = call.canToggleMic && (wanted || !audio.changingPreset),
                        fill = if (wanted) colors.primary else colors.primaryContainer,
                        busy = call.micChanging, onClick = mic,
                    )
                }
                RoomAudioOutputButton(call, audio.changingPreset, observed = audio.actualOutput, clearFailure = {
                    val latest = control.state.value
                    if (latest.entryID == call.entryID && latest.failure?.code == "AUDIO_ROUTE_UNAVAILABLE") control.clearError()
                }) { target, quickFrom ->
                    if (control.admission?.entry == call.entryID) control.route(target, quickFrom)
                }
                if (chat != null) DeckAction(R.drawable.ic_chat, R.string.call_chat, R.string.room_chat,
                    enabled = call.chatVisible, badge = call.chat.unread, onClick = chat)
                DeckAction(R.drawable.ic_call_end, R.string.leave_now, R.string.leave_action,
                    enabled = true, fill = colors.error, onClick = leave)
            }
            if (!call.listening) call.microphoneNotice?.let { Detail(stringResource(it)) }
        }
    }
}

@Composable
internal fun RowScope.DeckAction(
    icon: Int, caption: Int, action: Int, enabled: Boolean, badge: Int = 0,
    fill: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.secondaryContainer,
    state: String? = null, busy: Boolean = false, longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(action)
    val shape = MaterialTheme.shapes.large
    Surface(Modifier.weight(1f).heightIn(min = 64.dp).clip(shape)
        .combinedClickable(enabled = enabled, role = Role.Button, onLongClickLabel = longClickLabel,
            onLongClick = onLongClick, onClick = onClick)
        .semantics {
            contentDescription = description
            if (state != null) stateDescription = state
        },
        shape = shape,
        color = if (enabled || busy) fill else colors.surfaceContainer,
        contentColor = if (enabled || busy) contentColorFor(fill) else colors.onSurface.copy(alpha = .38f)) {
        Column(Modifier.padding(horizontal = 3.dp, vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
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
            Text(stringResource(caption), Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun VoiceRow(member: MemberView, call: CallState, state: MainState, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val person = member.person
    val mine = person.entry == call.entryID
    val name = state.signed?.name(person.account) ?: person.account.shortID()
    val feedback = if (mine) call.reportedAudio(call.micOn) else member.audio
    val speaking = call.live && (if (mine) feedback?.microphone == true else call.listening) && person.entry in call.speaking
    val friend = member.author?.friend
    val title = when {
        mine -> stringResource(R.string.you_name, name)
        friend != null -> friend.label
        call.targets.any { it.peerEntry == person.entry } -> stringResource(R.string.pending_verification)
        else -> stringResource(R.string.confirming_room_identity)
    }
    val level = call.volumes[person.entry] ?: 1f
    Surface(open, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = if (speaking) colors.secondaryContainer else colors.surfaceContainerLow) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (mine || friend != null) UserAvatar(state, person.account, 52, speaking)
            else Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Glyph(R.drawable.ic_fingerprint, tint = colors.onSurfaceVariant)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (!mine) Text(if (friend != null) stringResource(R.string.fingerprint_prefix, friend.ref.fingerprint.take(12))
                    else stringResource(R.string.account_prefix, person.account.take(12)),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                val ear = when (feedback?.listening) {
                    true -> stringResource(R.string.listening_on)
                    false -> stringResource(R.string.listening_paused)
                    null -> stringResource(R.string.audio_unknown)
                }
                val volume = when {
                    mine || friend == null -> null
                    level == 0f -> stringResource(R.string.member_muted)
                    else -> stringResource(R.string.member_volume, (level * 100f + .5f).toInt())
                }
                Detail(listOfNotNull(ear, volume).joinToString(" · "))
                if (person.entry in call.delayedAudio) Detail(stringResource(R.string.voice_delayed), error = true)
            }
            if (feedback != null || speaking) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (feedback != null) Glyph(if (feedback.microphone) R.drawable.ic_mic else R.drawable.ic_mic_off,
                    label = if (feedback.microphone) stringResource(R.string.microphone_on) else stringResource(R.string.microphone_off),
                    tint = if (speaking) colors.primary else colors.onSurfaceVariant)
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
private fun MemberPanel(state: MainState, call: CallState, target: MemberView, model: MainViewModel, close: () -> Unit) {
    val s = state.signed ?: return
    val p = target.person
    val name = s.name(p.account)
    val own = p.entry == call.entryID
    var more by remember { mutableStateOf(false) }
    ReadOnlyDialog(target.author?.friend?.label ?: if (own) name else stringResource(R.string.confirming_room_identity),
        close, R.drawable.ic_tune) {
        if (!own && target.author?.friend != null) Text(name, style = MaterialTheme.typography.titleMedium)
        if (!own && target.author == null) Detail(stringResource(R.string.identity_pending_note))
        if (!own) {
            val level = call.volumes[p.entry] ?: 1f
            if (target.author != null) {
                val locale = LocalConfiguration.current.locales[0]
                val percent = remember(locale) { java.text.NumberFormat.getPercentInstance(locale) }.format(level)
                SectionHeading(stringResource(R.string.listen_volume), trailing = percent)
                val slider = rememberSliderState(value = level, steps = 39, trackRange = 0f..2f)
                slider.value = level
                Slider(slider, { model.calls.setVolume(p.entry, it) }, colors = audioSliderColors(),
                    modifier = Modifier.semantics {
                        contentDescription = name
                        // The midpoint of a 0–200% gain control is normal playback.
                        stateDescription = percent
                    })
                Detail(stringResource(if (call.listening) R.string.volume_local_only else R.string.volume_when_listening))
                Actions {
                    val toggled = call.toggledVolume(p.entry)
                    if (level != 1f && toggled != 1f) {
                        TextButton({ model.calls.setVolume(p.entry, 1f) }) { Text(stringResource(R.string.reset_volume)) }
                    }
                    FilledTonalButton({ model.calls.setVolume(p.entry, toggled) }) {
                        Text(if (level == 0f) stringResource(R.string.unmute_member, (toggled * 100f + .5f).toInt())
                            else stringResource(R.string.mute_member))
                    }
                }
            }
            val sample = call.reception?.takeIf { target.author != null && call.listening && !call.held &&
                (call.live || call.audioStartDelayed) && it.fresh(SystemClock.elapsedRealtime()) }
            val tracks = sample?.tracks.orEmpty().filter { it.identity == p.entry }.sortedBy { it.trackID }
            val status = memberAudioStatus(sample?.participants?.contains(p.entry) == true, tracks)
            HorizontalDivider()
            SectionHeading(stringResource(R.string.local_voice))
            Detail(when {
                call.held -> stringResource(R.string.held_call)
                !call.listening -> stringResource(R.string.listening_paused)
                sample == null -> stringResource(R.string.no_sample)
                else -> status.label()
            })
            if (p.entry in call.delayedAudio) FilledTonalButton({ model.calls.retryReception(p.entry) }) {
                Text(stringResource(R.string.retry_voice))
            }
            if (tracks.isNotEmpty()) {
                TextButton({ more = !more }) { Text(if (more) stringResource(R.string.collapse) else stringResource(R.string.call_diagnostics)) }
                if (more) tracks.forEachIndexed { index, track ->
                    TrackDetails(track, if (tracks.size > 1) index + 1 else null)
                }
            }
            Detail(stringResource(R.string.listening_limits))
        }
        CopyValue(stringResource(R.string.account_id), p.account)
        CopyValue(stringResource(R.string.device_id), p.device)
        val ref = target.author?.friend?.ref ?: s.allowed[p.device]?.takeIf { own && it.account == p.account }
        if (ref != null) CopyValue(stringResource(R.string.device_fingerprint), ref.fingerprint)
        CopyValue(stringResource(R.string.entry_id), p.entry)
        val place = s.lobby.rooms.singleOrNull { it.id == call.room?.id }
        val person = place?.members?.singleOrNull { it.entry == p.entry && it.account == p.account }
        if (s.admin && !own && place != null && person != null) TextButton({
            model.prepareAdmin(AdminAction.Kick(place.id, p.entry, person))
            close()
        }, enabled = !state.blocking) { Text(stringResource(R.string.kick), color = MaterialTheme.colorScheme.error) }
    }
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
        value.decryptionFailure != null -> stringResource(R.string.track_decrypt_failed)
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
