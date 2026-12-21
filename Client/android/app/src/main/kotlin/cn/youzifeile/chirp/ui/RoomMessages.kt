@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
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
    state: MainState, call: CallState, model: MainViewModel, documents: RoomDocumentActions,
    obscured: Boolean, snackbars: SnackbarHostState?, inspect: (MessageScope, Boolean) -> Unit,
) {
    LogScreen(LogEvent.roomChat)
    val controller = model.calls
    val entry = call.entryID ?: return
    val chat = call.chat
    val draftBytes = remember(chat.draft) { chat.draft.utf8Length(MAX_CHAT_TEXT) }
    val audience = call.audience
    var attach by remember(entry, audience) { mutableStateOf(false) }
    var transfers by remember(entry) { mutableStateOf(false) }
    var preview by remember(entry) { mutableStateOf<AttachmentInfo?>(null) }
    var warning by remember(entry, audience) { mutableStateOf<Pair<RoomAudience, String>?>(null) }
    val exporting = call.exporting
    val focus = LocalFocusManager.current
    val view = LocalView.current
    var editing by remember(entry) { mutableStateOf(false) }
    val keyboardVisible = editing && WindowInsets.isImeVisible
    fun pick(photo: Boolean) {
        attach = false
        focus.clearFocus()
        documents.pick(photo)
    }
    val save = documents.save
    val open: (AttachmentInfo) -> Unit = { preview = it }
    val targets = call.recipients
    var composing by remember(entry) { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    LifecycleResumeEffect(key1 = call.entryID) {
        visible = true
        onPauseOrDispose { visible = false }
    }
    val blocked = !state.canUseChat(call, obscured) || preview != null || transfers ||
        call.selecting != null || call.exportTarget != null
    val covered = blocked || attach || warning != null
    val canSend = call.canSendChat && visible && !covered && !composing
    fun send() {
        if (!canSend || audience == null) return
        view.chirpHaptic()
        if (chat.draftFor == audience) controller.sendDraft(entry, audience, chat.draft)
        else warning = audience to chat.draft
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 240.dp
        Scaffold(contentWindowInsets = WindowInsets(0), bottomBar = {
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                // Include feedback in the measured composer. An overlay could hide
                // the newest bubble while the transcript still marks it as read.
                if (snackbars != null) {
                    SnackbarHost(snackbars, Modifier.align(Alignment.CenterHorizontally)) { data ->
                        Snackbar(data, shape = RoundedCornerShape(16.dp))
                    }
                }
                val upload = call.files.upload
                if (!compact && (exporting || call.files.senderBusy)) Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val status = when {
                        exporting -> stringResource(R.string.saving)
                        upload == null -> stringResource(R.string.preparing_file)
                        upload.phase == TransferPhase.Sending -> "${upload.label()} · ${upload.progress}%"
                        else -> upload.label()
                    }
                    Text(status, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    if (!exporting && call.files.preparing) {
                        TextButton({ controller.cancelPreparation(call.files) }) { Text(stringResource(R.string.cancel)) }
                    }
                }
                val warningText = when {
                    chat.rejected -> R.string.message_too_long
                    chat.draft.isNotBlank() && !validChatText(chat.draft) -> R.string.invalid_chat_text
                    chat.draft.isNotEmpty() && call.dataReady && targets != null && chat.draftFor != audience ->
                        R.string.chat_check_scope
                    !call.switchingKeys && (!call.dataReady || targets == null) -> R.string.chat_waiting
                    call.maintenance -> R.string.pause_new_files
                    else -> null
                }
                if (warningText != null) {
                    Detail(stringResource(warningText), Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        error = warningText == R.string.message_too_long || warningText == R.string.invalid_chat_text)
                } else if (!compact && draftBytes > 3500) {
                    Text(stringResource(R.string.chat_bytes, draftBytes, MAX_CHAT_TEXT),
                        Modifier.align(Alignment.End).padding(end = 16.dp), style = MaterialTheme.typography.labelSmall)
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = if (compact) 2.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton({ attach = true }, enabled = call.canSelectFile && visible && !covered) {
                        Glyph(R.drawable.ic_attach, label = stringResource(R.string.attach))
                    }
                    if (call.files.items.isNotEmpty() || call.files.preparing) {
                        IconButton({ transfers = true }, enabled = visible && !covered) {
                            BadgedBox(badge = {
                                if (call.files.items.values.any { it.unpublished || it.phase == TransferPhase.Retryable }) Badge()
                            }) { Glyph(R.drawable.ic_file_document, label = stringResource(R.string.transfers)) }
                        }
                    }
                    ChatEditor(entry, chat, Modifier.weight(1f).onFocusChanged { editing = it.isFocused },
                        { controller.edit(entry, it) }, compact, { composing = it }, ::send)
                    FilledIconButton(
                        onClick = ::send,
                        enabled = canSend,
                        modifier = Modifier.size(44.dp),
                        shape = CircleShape,
                    ) {
                        Glyph(R.drawable.ic_send, Modifier.size(20.dp), label = stringResource(R.string.send))
                    }
                }
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                if (!compact || !WindowInsets.isImeVisible) {
                    if (call.dataReady) TransferPolicyNotice(call.files, Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
                }
                // Observe taps on the transcript without taking gestures away from selection or scrolling.
                Box(Modifier.weight(1f)
                    .pointerInput(editing) {
                        if (editing) awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            if (waitForUpOrCancellation() != null) focus.clearFocus()
                        }
                    }
                    .pointerInput(keyboardVisible) {
                        if (keyboardVisible) observeKeyboardPull { focus.clearFocus() }
                    }) {
                    MessageTranscript(entry, chat, visible && !covered, controller::markRead) { message, continuation, lastInGroup ->
                        MessageBubble(message, continuation, lastInGroup, state, call, controller, open, save, !composing && !covered) {
                            inspect(message.scope, false)
                        }
                    }
                }
            }
        }
    }
    warning?.let { (to, draft) ->
        Decision(stringResource(R.string.review_recipients), stringResource(R.string.send), { warning = null }, {
            warning = null
            controller.sendDraft(entry, to, draft, reviewed = true)
        }, enabled = visible && !blocked && !composing && call.canSendChat && call.audience == to && chat.draft == draft) {
            AudienceList(call)
            SensitiveSelection { Text(draft) }
        }
    }
    if (attach) ReadOnlyDialog(stringResource(R.string.attach), { attach = false }, R.drawable.ic_attach) {
        if (targets?.isEmpty() == true) {
            Detail(stringResource(R.string.attachment_needs_member))
        } else {
            val canPick = visible && !blocked && call.canSelectFile && !targets.isNullOrEmpty()
            SettingRow(R.drawable.ic_image, stringResource(R.string.pick_photos), onClick = { pick(true) }, enabled = canPick, tone = ChirpTone.Mint)
            SettingsDivider(inset = 66.dp)
            SettingRow(R.drawable.ic_attach, stringResource(R.string.choose_file), onClick = { pick(false) }, enabled = canPick, tone = ChirpTone.Blue)
        }
    }
    if (transfers) TransferList(call, controller, { transfers = false }, open, save, inspect)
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
internal fun AudienceList(call: CallState) {
    val recipients = call.recipients
    if (recipients == null) {
        Text(stringResource(R.string.paused_for_keys))
        return
    }
    if (recipients.isEmpty()) {
        Text(stringResource(if (call.selecting == null) R.string.chat_solo_visibility else R.string.solo_files))
        return
    }
    Text(pluralStringResource(R.plurals.send_to_devices, recipients.size, recipients.size), style = MaterialTheme.typography.titleSmall)
    RecipientDetails(recipients)
}

@Composable
internal fun ChatEditor(
    entry: String, chat: ChatState, modifier: Modifier, edit: (String) -> Unit,
    compact: Boolean = false, composition: (Boolean) -> Unit = {}, send: () -> Unit,
) {
    // Keep IME selection and composing spans through permit changes; never save content to instance state.
    var editor by remember(entry) { mutableStateOf(TextFieldValue(chat.draft, TextRange(chat.draft.length))) }
    val field = if (editor.text == chat.draft) editor else TextFieldValue(chat.draft, TextRange(chat.draft.length))
    SideEffect {
        if (editor != field) editor = field
        composition(field.composition != null)
    }
    val invalid = chat.draft.isNotBlank() && !validChatText(chat.draft)
    OutlinedTextField(field, { next ->
        if (next.text != field.text) edit(next.text)
        if (next.text.utf8Length(MAX_CHAT_TEXT) >= 0) {
            editor = next
            composition(next.composition != null)
        }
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
        compact -> 1
        compactWindowHeight() -> 2
        WindowInsets.isImeVisible -> 3
        else -> 5
    },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        shape = RoundedCornerShape(24.dp),
        colors = chirpInputColors(onCard = false),
        placeholder = { Text(stringResource(R.string.write_message), maxLines = 1) },
        isError = chat.rejected || invalid)
}

private class TranscriptPosition(var lastId: String, var followPending: Boolean = false)

@Composable
internal fun MessageTranscript(
    entry: String, chat: ChatState, visible: Boolean, markRead: (String) -> Unit,
    bubble: @Composable (ChatMessage, Boolean, Boolean) -> Unit,
) {
    val messages = chat.messages
    val last = messages.lastOrNull()
    if (last == null) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (maxHeight < 200.dp) Text(stringResource(R.string.first_message),
                style = MaterialTheme.typography.titleSmall)
            else EmptyState(R.drawable.ic_chat, stringResource(R.string.first_message), stringResource(R.string.ephemeral),
                gull = GullPose.Music)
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
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state = position, reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = endPadding),
            verticalArrangement = Arrangement.Bottom) {
            itemsIndexed(reversed, key = { _, item -> item.id }) { index, message ->
                val marker = message.id == first && chat.unread > 0
                val continuation = !marker && message.continues(reversed.getOrNull(index + 1))
                val next = reversed.getOrNull(index - 1)
                val lastInGroup = next == null || next.id == first || !next.continues(message)
                Column(Modifier.padding(top = if (continuation) 4.dp else 14.dp)) {
                    if (marker) Row(Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        HorizontalDivider(Modifier.weight(1f), thickness = 0.5.dp, color = MaterialTheme.colorScheme.primary.copy(alpha = .35f))
                        StatusPill(stringResource(R.string.unread_start), ChirpTone.Blue)
                        HorizontalDivider(Modifier.weight(1f), thickness = 0.5.dp, color = MaterialTheme.colorScheme.primary.copy(alpha = .35f))
                    }
                    if (index == reversed.lastIndex && chat.trimmed)
                        Detail(stringResource(R.string.chat_history_limit, MAX_CHAT_ITEMS))
                    bubble(message, continuation, lastInGroup)
                }
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = !latest,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
        ) {
            FilledTonalButton(
                onClick = { scope.launch { position.animateScrollToItem(0) } },
                shape = CircleShape,
                elevation = ButtonDefaults.filledTonalButtonElevation(defaultElevation = 2.dp),
            ) {
                Glyph(R.drawable.ic_expand_more, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (chat.unread > 0) stringResource(R.string.unread_count, chat.unread) else stringResource(R.string.latest))
            }
        }
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage, continuation: Boolean, lastInGroup: Boolean,
    state: MainState, call: CallState, controller: CallController,
    open: (AttachmentInfo) -> Unit, save: (AttachmentInfo) -> Unit, canRestore: Boolean, inspect: () -> Unit,
) {
    val own = message.own
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val context = LocalContext.current
    val stamp = DateFormat.getTimeFormat(context).format(Date(message.time))
    val author = message.author
    val align = if (own) Alignment.End else Alignment.Start
    val info = message.attachment
    val detailsLabel = stringResource(R.string.message_details)
    val top = if (continuation) 6.dp else 18.dp
    val bottom = if (lastInGroup) 18.dp else 6.dp
    val bubbleShape = if (own) RoundedCornerShape(18.dp, top, bottom, 18.dp)
        else RoundedCornerShape(top, 18.dp, 18.dp, bottom)
    val bubbleColor = when {
        info != null -> colors.surfaceContainerLow
        own -> palette.ownChatBubble
        else -> colors.surfaceContainerLow
    }
    val bubbleContentColor = when {
        info != null -> colors.onSurface
        own -> palette.onOwnChatBubble
        else -> colors.onSurface
    }
    val bubbleBorder = when {
        info != null || !own -> palette.cardBorder
        else -> null
    }
    val bubbleShadow = if (info != null || !own) palette.cardElevation else 0.dp
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        // Give every bubble the same text column. The opposite margin mirrors the avatar slot.
        Box(Modifier.width(34.dp).padding(top = 2.dp)) {
            if (!own && !continuation) RoomAvatar(state, author, size = 34, padded = false)
        }
        Column(Modifier.weight(1f), horizontalAlignment = align, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!continuation) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClickLabel = detailsLabel, onClick = inspect)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (own) stringResource(R.string.you) else author.shortName(),
                        Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (own) colors.primary else colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!own && author.confirmed) {
                        PlatformBadge(author.platform, subtle = true)
                    }
                    Text(stamp, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    Glyph(R.drawable.ic_info, Modifier.size(14.dp), label = detailsLabel,
                        tint = colors.onSurfaceVariant.copy(alpha = .5f))
                }
            }
            Surface(
                Modifier
                    .widthIn(max = 500.dp)
                    .chirpShadow(bubbleShape, elevation = bubbleShadow)
                    .clip(bubbleShape)
                    .clickable(onClickLabel = detailsLabel, onClick = inspect),
                shape = bubbleShape,
                color = bubbleColor,
                contentColor = bubbleContentColor,
                border = bubbleBorder,
            ) {
                if (info == null) SensitiveSelection {
                    Text(
                        message.text,
                        Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                } else key(call.cacheRevision, info.id) {
                    val item = call.files.items[info.id]?.takeIf { it.info == info }
                    if (item == null) ClearedAttachment(info)
                    else TransferCard(item, call, controller, open, save)
                }
            }
            when (message.delivery) {
                Delivery.Sending -> Text(stringResource(R.string.sending_message), style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant)
                Delivery.Failed -> {
                    Detail(stringResource(R.string.send_failed), error = true)
                    if (info == null) {
                        TextButton({ controller.restore(message.id) }, enabled = canRestore && call.chat.draft.isEmpty()) {
                            Text(stringResource(R.string.restore_message))
                        }
                        if (call.chat.draft.isNotEmpty()) Detail(stringResource(R.string.restore_draft_hint))
                    }
                }
                // Publishing an attachment descriptor is different from completing its upload.
                Delivery.Sent -> if (info == null && lastInGroup) Text(stringResource(R.string.sent),
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Delivery.Received -> Unit
            }
        }
        if (!own) Spacer(Modifier.width(8.dp))
    }
}
