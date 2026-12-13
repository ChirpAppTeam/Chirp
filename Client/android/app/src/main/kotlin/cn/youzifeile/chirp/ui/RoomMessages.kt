@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.text.format.DateFormat
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import java.util.Date
import kotlin.math.abs
import kotlinx.coroutines.*

@Composable
internal fun ChatPanel(
    state: MainState, call: CallState, model: MainViewModel, back: (() -> Unit)?,
    documents: RoomDocumentActions = rememberRoomDocuments(model), obscured: Boolean = false, hide: (() -> Unit)? = null,
    waiting: (@Composable () -> Unit)? = null, details: (() -> Unit)? = null,
    snackbars: SnackbarHostState? = null,
) {
    LogScreen(LogEvent.roomChat)
    val controller = model.calls
    val entry = call.entryID ?: return
    val chat = call.chat
    val audience = call.audience
    var attach by remember { mutableStateOf(false) }
    var recipients by remember(audience) { mutableStateOf(false) }
    var transfers by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<AttachmentInfo?>(null) }
    var warning by remember { mutableStateOf<Pair<RoomAudience, String>?>(null) }
    val exporting = call.exporting
    val focus = LocalFocusManager.current
    var editing by remember(entry) { mutableStateOf(false) }
    val keyboardVisible = editing && WindowInsets.isImeVisible
    fun pick(photo: Boolean) {
        attach = false
        focus.clearFocus()
        documents.pick(photo)
    }
    val save = documents.save
    val open: (AttachmentInfo) -> Unit = { preview = it }
    val count = call.members.count { it.author?.own == false }
    var visible by remember { mutableStateOf(false) }
    LifecycleResumeEffect(key1 = call.entryID) {
        visible = true
        onPauseOrDispose { visible = false }
    }
    val blocked = !state.canUseChat(call, obscured) || preview != null || transfers ||
        call.selecting != null || call.exportTarget != null
    val covered = blocked || attach || recipients || warning != null
    val canSend = call.canSendChat && visible && !covered
    fun send() {
        if (!canSend || audience == null) return
        if (chat.draftFor == audience) controller.sendDraft(entry, audience, chat.draft)
        else warning = audience to chat.draft
    }
    Scaffold(topBar = {
        ScreenBar(stringResource(R.string.room_chat), back, actions = {
            if (back != null) {
                if (keyboardVisible && !call.wantsMic) {
                    Glyph(R.drawable.ic_mic_off, Modifier.padding(12.dp),
                        label = stringResource(R.string.microphone_off), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                } else MuteCallButton()
            }
            IconButton({ transfers = true }) {
                BadgedBox(badge = {
                    if (call.files.items.values.any { it.unpublished || it.phase == TransferPhase.Retryable }) Badge()
                }) { Glyph(R.drawable.ic_attach, label = stringResource(R.string.transfers)) }
            }
            if (keyboardVisible) IconButton({ focus.clearFocus() }) {
                Glyph(R.drawable.ic_keyboard_down, label = stringResource(R.string.hide_keyboard))
            } else if (details != null) IconButton(details) {
                Glyph(R.drawable.ic_notice, label = stringResource(R.string.room_details))
            }
            if (hide != null) IconButton(hide) { Glyph(R.drawable.ic_close, label = stringResource(R.string.hide_chat)) }
        })
    }, bottomBar = {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            // Include feedback in the measured composer. An overlay could hide
            // the newest bubble while the transcript still marks it as read.
            if (snackbars != null) SnackbarHost(snackbars, Modifier.align(Alignment.CenterHorizontally))
            val upload = call.files.upload
            if (exporting || call.files.senderBusy) Row(Modifier.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val status = when {
                    exporting -> stringResource(R.string.saving)
                    upload == null -> stringResource(R.string.preparing_file)
                    upload.phase == TransferPhase.Sending -> "${upload.label()} · ${upload.progress}%"
                    else -> upload.label()
                }
                Text(status, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                if (!exporting && call.files.preparing) {
                    TextButton(controller::cancelPreparation) { Text(stringResource(R.string.cancel)) }
                } else if (!exporting && upload != null) {
                    TextButton({ transfers = true }) { Text(stringResource(R.string.transfers)) }
                }
            }
            if (chat.rejected) Detail(stringResource(R.string.message_too_long), Modifier.padding(horizontal = 16.dp), error = true)
            else if (chat.draft.isNotBlank() && !validChatText(chat.draft))
                Detail(stringResource(R.string.invalid_chat_text), Modifier.padding(horizontal = 16.dp), error = true)
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton({ attach = true }, enabled = call.canSelectFile && visible && !covered) {
                    Glyph(R.drawable.ic_attach, label = stringResource(R.string.attach))
                }
                ChatEditor(entry, chat, Modifier.weight(1f).onFocusChanged { editing = it.isFocused },
                    { controller.edit(entry, it) }, ::send)
                Spacer(Modifier.width(6.dp))
                FilledIconButton(::send, enabled = canSend) { Glyph(R.drawable.ic_send, label = stringResource(R.string.send)) }
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            waiting?.invoke()
            ChatAudioStatus(call, controller)
            Surface({ recipients = true }, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.secondaryContainer) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp).heightIn(min = 28.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Glyph(R.drawable.ic_group_outlined)
                    Text(when {
                        call.switchingKeys -> stringResource(R.string.switching_keys)
                        !call.dataReady -> stringResource(R.string.paused_for_keys)
                        count == 0 -> stringResource(R.string.chat_solo_visibility)
                        else -> (listOf(pluralStringResource(R.plurals.send_to_devices, count, count)) +
                            call.members.mapNotNull { it.author?.friend?.label }).joinToString(" · ")
                    }, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    Glyph(R.drawable.ic_chevron, label = stringResource(R.string.recipient_list))
                }
            }
            if (call.maintenance) Detail(stringResource(R.string.pause_new_files), Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
            if (call.dataReady) TransferPolicyNotice(call.files, Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
            // Observe taps on the transcript without taking gestures away from selection or scrolling.
            Box(Modifier.weight(1f)
                .then(if (editing) Modifier.imeNestedScroll() else Modifier)
                .pointerInput(editing) {
                    if (editing) awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        if (waitForUpOrCancellation() != null) focus.clearFocus()
                    }
                }
                .pointerInput(keyboardVisible) {
                    if (keyboardVisible) observeKeyboardPull { focus.clearFocus() }
                }) {
                MessageTranscript(entry, chat, visible && !covered, controller::markRead) { message, continuation ->
                    MessageBubble(message, continuation, state, call, controller, open, save)
                }
            }
        }
    }
    if (recipients) ReadOnlyDialog(stringResource(R.string.recipient_list), { recipients = false }, R.drawable.ic_group) { AudienceList(call) }
    warning?.let { (to, draft) ->
        Decision(stringResource(R.string.review_recipients), stringResource(R.string.send), { warning = null }, {
            warning = null
            controller.sendDraft(entry, to, draft, reviewed = true)
        }, enabled = visible && !blocked && call.canSendChat && call.audience == to && chat.draft == draft) {
            Text(stringResource(R.string.roster_changed))
            AudienceList(call)
        }
    }
    if (attach) ReadOnlyDialog(stringResource(R.string.attach), { attach = false }, R.drawable.ic_attach) {
        Detail(stringResource(R.string.attachment_limits))
        val canPick = visible && !blocked && call.canSelectFile
        SettingRow(R.drawable.ic_image, stringResource(R.string.pick_photos), onClick = { pick(true) }, enabled = canPick)
        SettingRow(R.drawable.ic_attach, stringResource(R.string.choose_file), onClick = { pick(false) }, enabled = canPick)
    }
    if (transfers) TransferList(call, controller, { transfers = false }, open, save)
    preview?.let { info ->
        val row = call.files.items[info.id]
        if (row?.cached == true && row.info == info) key(call.cacheRevision, info.id) {
            ImageViewer(row, call, controller, { preview = null }, save)
        } else LaunchedEffect(info) { preview = null }
    }
}

/** A tall IME can need more travel than the visible history. Empty chats have no nested scroll at all. */
private suspend fun PointerInputScope.observeKeyboardPull(dismiss: () -> Unit) {
    awaitEachGesture {
        // Observe the release without taking events from the list, selection or attachments.
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (down.type != PointerType.Touch) return@awaitEachGesture
        val slop = viewConfiguration.touchSlop
        val distance = minOf(96.dp.toPx(), size.height * .5f).coerceAtLeast(slop * 3)
        var dragging = false
        while (true) {
            val point = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
            if (point.id != down.id) break
            if (!dragging && point.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
            val delta = point.position - down.position
            if (delta.getDistance() > slop) dragging = true
            if (!point.pressed) {
                if (delta.y >= distance && delta.y > abs(delta.x)) dismiss()
                break
            }
        }
    }
}

@Composable
private fun ChatAudioStatus(call: CallState, controller: CallController) {
    val colors = MaterialTheme.colorScheme
    val label = call.microphoneNotice ?: when {
        call.held -> if (call.listening) R.string.held_call else R.string.held_paused
        call.recoveringVoice -> R.string.recovering_voice
        call.micOn -> R.string.chat_mic_alert
        call.micRequested -> R.string.mic_starting
        !call.listening -> R.string.listening_paused
        else -> return
    }
    Surface(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        color = if (call.wantsMic && !call.listening) colors.errorContainer else colors.tertiaryContainer) {
        Row(Modifier.padding(horizontal = 16.dp).heightIn(min = 40.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(if (call.wantsMic) R.drawable.ic_mic else R.drawable.ic_speaker_off, Modifier.size(20.dp))
            Text(stringResource(label), Modifier.weight(1f).padding(vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
            if (call.held) TextButton(controller::resume, enabled = !call.resumingAudio) {
                Text(stringResource(if (call.resumingAudio) R.string.resuming_audio else R.string.resume_audio))
            } else if (!call.listening) TextButton({ controller.listen(true) }, enabled = call.phase != CallPhase.Leaving) {
                Text(stringResource(R.string.enable_listening))
            }
        }
    }
}

@Composable
internal fun AudienceList(call: CallState) {
    if (call.audience == null) {
        Text(stringResource(R.string.paused_for_keys))
        return
    }
    val recipients = call.members.filter { it.author?.own == false }
    if (recipients.isEmpty()) {
        Text(stringResource(if (call.selecting == null) R.string.chat_solo_visibility else R.string.solo_files))
        return
    }
    Text(pluralStringResource(R.plurals.send_to_devices, recipients.size, recipients.size), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.recipient_help))
    for (member in recipients) {
        val friend = member.author?.friend ?: continue
        HorizontalDivider()
        Text(friend.label, style = MaterialTheme.typography.titleMedium)
        IdentityDetails(friend.ref)
    }
}

@Composable
internal fun ChatEditor(entry: String, chat: ChatState, modifier: Modifier, edit: (String) -> Unit, send: () -> Unit) {
    // Keep IME selection and composing spans through permit changes; never save content to instance state.
    var editor by remember(entry) { mutableStateOf(TextFieldValue(chat.draft, TextRange(chat.draft.length))) }
    val field = if (editor.text == chat.draft) editor else TextFieldValue(chat.draft, TextRange(chat.draft.length))
    SideEffect { if (editor != field) editor = field }
    val invalid = chat.draft.isNotBlank() && !validChatText(chat.draft)
    OutlinedTextField(field, { next ->
        if (next.text != field.text) edit(next.text)
        if (next.text.utf8Length(MAX_CHAT_TEXT) >= 0) editor = next
    }, modifier.onPreviewKeyEvent { event ->
        // Return can commit an IME candidate or insert a newline. Sending requires an explicit shortcut.
        val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
        val shortcut = (event.isCtrlPressed || event.isMetaPressed) && !event.isShiftPressed && !event.isAltPressed
        val softKey = event.nativeKeyEvent.flags and android.view.KeyEvent.FLAG_SOFT_KEYBOARD != 0
        if (!enter || !shortcut || softKey) false
        else {
            // Letting a shortcut reach the text field would commit the literal
            // composing text and insert a newline before the IME supplies its candidate.
            if (field.composition == null && event.type == KeyEventType.KeyDown &&
                event.nativeKeyEvent.repeatCount == 0) send()
            true
        }
    }, maxLines = when {
        compactWindowHeight() -> 2
        WindowInsets.isImeVisible -> 3
        else -> 5
    },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        shape = RoundedCornerShape(24.dp), placeholder = { Text(stringResource(R.string.write_message), maxLines = 1) },
        isError = chat.rejected || invalid)
}

private class TranscriptPosition(var lastId: String, var followPending: Boolean = false)

@Composable
internal fun MessageTranscript(
    entry: String, chat: ChatState, visible: Boolean, markRead: (String) -> Unit,
    bubble: @Composable (ChatMessage, Boolean) -> Unit,
) {
    val messages = chat.messages
    val last = messages.lastOrNull()
    if (last == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            EmptyState(R.drawable.ic_chat, stringResource(R.string.first_message), stringResource(R.string.ephemeral))
        }
        return
    }
    // Reversed layout keeps the newest bubble at the bottom as the keyboard changes height.
    val reversed = remember(messages) { messages.asReversed() }
    val first = remember(messages, chat.unread) { chat.firstUnreadID }
    val position = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // Reverse layout starts with the bottom padding. Moving within that gap
    // still leaves the entire end of the last bubble visible.
    val endPadding = 12.dp
    val gap = with(LocalDensity.current) { endPadding.roundToPx() }
    val readable = with(LocalDensity.current) { 48.dp.roundToPx() }
    val latest by remember(position, gap) { derivedStateOf {
        position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset <= gap
    } }
    val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val atEnd by remember(position, last.id, readable) { derivedStateOf {
        val info = position.layoutInfo
        // A keyboard, transfer, or incoming verification can temporarily
        // leave only a sliver of the last row. Wait for at least one line.
        info.visibleItemsInfo.any {
            it.key == last.id && it.size > 0 && it.offset >= info.viewportStartOffset &&
                info.viewportEndOffset - it.offset >= minOf(readable, it.size)
        }
    } }
    // Sample the old end before LazyColumn anchors its previous last row.
    // A modal may belong to that row, so defer the scroll until it is closed.
    // Keep the first decision across a burst of messages while covered.
    val anchor = remember(entry) { TranscriptPosition(last.id) }
    SideEffect {
        if (anchor.lastId != last.id) {
            if (last.own || latest) anchor.followPending = true
            anchor.lastId = last.id
        }
        if (anchor.followPending && visible && focused) {
            position.requestScrollToItem(0)
            anchor.followPending = false
        }
    }
    LaunchedEffect(visible, focused, atEnd, latest, last.id, chat.unread) {
        if (visible && focused && latest && atEnd && chat.unread > 0) markRead(last.id)
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = position, reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = endPadding),
            verticalArrangement = Arrangement.Bottom) {
            itemsIndexed(reversed, key = { _, item -> item.id }) { index, message ->
                val marker = message.id == first && chat.unread > 0
                val continuation = !marker && message.continues(reversed.getOrNull(index + 1))
                Column(Modifier.padding(top = if (continuation) 4.dp else 12.dp)) {
                    if (marker) Row(Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        HorizontalDivider(Modifier.weight(1f))
                        Text(stringResource(R.string.unread_start), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                        HorizontalDivider(Modifier.weight(1f))
                    }
                    bubble(message, continuation)
                }
            }
        }
        if (!latest) FilledTonalButton({ scope.launch { position.scrollToItem(0) } }, Modifier.padding(vertical = 4.dp)) {
            Glyph(R.drawable.ic_expand_more)
            Text(if (chat.unread > 0) stringResource(R.string.unread_count, chat.unread) else stringResource(R.string.latest))
        }
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage, continuation: Boolean, state: MainState, call: CallState, controller: CallController,
    open: (AttachmentInfo) -> Unit, save: (AttachmentInfo) -> Unit,
) {
    val own = message.own
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val stamp = DateFormat.getTimeFormat(context).format(Date(message.time))
    val friend = message.author.friend
    var showIdentity by remember(message.id) { mutableStateOf(false) }
    if (showIdentity && friend != null) {
        ReadOnlyDialog(friend.label, { showIdentity = false }) {
            Detail(stringResource(R.string.message_author))
            IdentityDetails(friend.ref)
        }
    }
    val align = if (own) Alignment.End else Alignment.Start
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!own) {
            if (continuation) Spacer(Modifier.width(32.dp)) else UserAvatar(state, message.author.account, size = 32)
        }
        Column(Modifier.weight(1f), horizontalAlignment = align, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (friend != null) {
                // The preceding bubble may already be off screen. Keep every peer identity inspectable.
                Row(Modifier.clip(MaterialTheme.shapes.small)
                    .clickable(onClickLabel = stringResource(R.string.device_fingerprint)) { showIdentity = true }
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(friend.label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, color = colors.primary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(friend.ref.fingerprint.take(12) + if (continuation) "" else "  ·  $stamp",
                        style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
                }
            } else if (!continuation) Text(stringResource(R.string.you) + "  ·  $stamp",
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            val info = message.attachment
            val shape = if (own) RoundedCornerShape(20.dp, 6.dp, 20.dp, 20.dp) else RoundedCornerShape(6.dp, 20.dp, 20.dp, 20.dp)
            Surface(Modifier.widthIn(max = 500.dp), shape = shape,
                color = if (own) colors.primaryContainer else colors.surfaceContainerLow) {
                if (info == null) SensitiveSelection {
                    Text(message.text, Modifier.padding(horizontal = 15.dp, vertical = 11.dp), style = MaterialTheme.typography.bodyLarge)
                } else key(call.cacheRevision, info.id) {
                    val item = call.files.items[info.id]?.takeIf { it.info == info }
                    if (item == null) ClearedAttachment(info)
                    else TransferCard(item, call, controller, open, save)
                }
            }
            when (message.delivery) {
                Delivery.Sending -> Text(stringResource(R.string.sending_message), style = MaterialTheme.typography.labelSmall)
                Delivery.Failed -> {
                    Detail(stringResource(R.string.send_failed), error = true)
                    if (info == null) {
                        TextButton({ controller.restore(message.id) }, enabled = call.chat.draft.isEmpty()) {
                            Text(stringResource(R.string.restore_message))
                        }
                        if (call.chat.draft.isNotEmpty()) Detail(stringResource(R.string.restore_draft_hint))
                    }
                }
                // Publishing an attachment descriptor is different from completing its upload.
                Delivery.Sent -> if (info == null) Text(stringResource(R.string.sent),
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Delivery.Received -> Unit
            }
        }
        if (!own) Spacer(Modifier.width(8.dp))
    }
}
