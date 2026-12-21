@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

@Composable
internal fun FileSelection(activity: ComponentActivity, call: CallState, controller: CallController, selection: AttachmentSelection,
                           enabled: Boolean) {
    val uris = call.selectedFiles
    key(selection.id, uris) {
        val result by produceState<Result<List<SelectedDocument>>?>(null) {
            value = try {
                Result.success(activity.contentResolver.reviewAttachments(uris))
            } catch (e: Exception) { ensureActive(); Result.failure(e) }
        }
        FileReview(call, selection, result, enabled, { controller.discardSelection(selection.id) }) {
            controller.sendFiles(selection, it)
        }
    }
}

@Composable
internal fun FileReview(call: CallState, selection: AttachmentSelection, result: Result<List<SelectedDocument>>?,
                        enabled: Boolean, discard: () -> Unit, send: (List<SelectedDocument>) -> Unit) {
    val files = result?.getOrNull()
    val changed = call.selecting != selection || call.entryID != selection.entry ||
        (call.audience != null && call.audience != selection.audience) ||
        (files != null && files.map { it.uri } != call.selectedFiles)
    val fits = files != null && call.files.canFit(files.map { it.size })
    Decision(stringResource(R.string.confirm_files), stringResource(R.string.send), discard,
        { if (files != null) send(files) },
        enabled = enabled && !changed && call.canSendFile && fits, icon = R.drawable.ic_attach) {
        if (result == null) {
            Detail(stringResource(R.string.file_reading))
            LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
        }
        (result?.exceptionOrNull() as? Exception)?.let { ErrorNote(it.clientFailure("DOCUMENT_UNAVAILABLE")) }
        files?.forEach { file ->
            FileHeading(file.name, file.mime.startsWith("image/"), if (file.size >= 0)
                fileSizeLabel(file.size) else stringResource(R.string.file_unknown_size))
        }
        if (files != null && !fits) {
            if (files.any { it.size > FILE_LIMIT }) ErrorNote("ATTACHMENT_TOO_LARGE")
            else Notice(stringResource(R.string.batch_exceeds_cache), isError = true)
        }
        when {
            changed -> Notice(stringResource(R.string.files_changed), isError = true)
            call.maintenance -> Detail(stringResource(R.string.pause_new_files))
            !call.dataReady -> Detail(stringResource(R.string.paused_for_keys))
            call.files.senderBusy || call.chat.pending -> Detail(stringResource(R.string.file_prepare_busy))
        }
        if (!changed && call.dataReady && call.files.senderBusy) TransferPolicyNotice(call.files)
        if (!changed && call.audience != null) {
            if (call.recipients.isNullOrEmpty()) AudienceList(call)
            else SettingsDisclosure(R.drawable.ic_group_outlined, stringResource(R.string.recipient_list), null, tone = ChirpTone.Blue) {
                AudienceList(call)
            }
        }
    }
}

internal fun attachmentSymbol(name: String, image: Boolean): Int {
    if (image) return R.drawable.ic_image
    return when (name.substringAfterLast('.', "").lowercase()) {
        "pdf" -> R.drawable.ic_file_pdf
        "zip", "gz", "tar", "7z", "rar" -> R.drawable.ic_file_archive
        "mp3", "m4a", "wav", "flac", "aac", "ogg", "opus" -> R.drawable.ic_waveform
        "mp4", "mov", "mkv", "webm" -> R.drawable.ic_file_movie
        "txt", "md", "json", "csv", "log" -> R.drawable.ic_file_note
        else -> R.drawable.ic_file_document
    }
}

@Composable
private fun FileHeading(name: String, image: Boolean, summary: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        SettingIcon(attachmentSymbol(name, image), tone = if (image) ChirpTone.Mint else ChirpTone.Blue)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            SensitiveSelection { Text(name, style = MaterialTheme.typography.titleSmall) }
            Detail(summary)
        }
    }
}

/** The transcript keeps verified metadata after the room's cache lease is revoked. */
@Composable
internal fun ClearedAttachment(info: AttachmentInfo) {
    val bytes = fileSizeLabel(info.size)
    Column(Modifier.fillMaxWidth().padding(14.dp)) {
        FileHeading(info.displayName, info.isImage, "$bytes · ${stringResource(R.string.file_gone)}")
    }
}

// A send may wait for the voice budget before its first file appears in the panel.
internal val FilePanel.hasActiveTransfers: Boolean
    get() = senderBusy || items.values.any {
        when (it.phase) {
            TransferPhase.Reserving, TransferPhase.Sending, TransferPhase.Downloading,
            TransferPhase.Verifying -> true
            TransferPhase.Cancelling -> it.error == null
            else -> false
        }
    }

@Composable
internal fun TransferPolicyNotice(files: FilePanel, modifier: Modifier = Modifier) {
    if (files.policy == AttachmentPolicy.Normal || !files.hasActiveTransfers) return
    val label = if (files.policy == AttachmentPolicy.Paused) R.string.file_paused_audio else R.string.file_slow_audio
    Detail(stringResource(label), modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
internal fun TransferList(
    call: CallState, controller: CallController, close: () -> Unit, open: (AttachmentInfo) -> Unit, save: (AttachmentInfo) -> Unit,
    inspect: (MessageScope, Boolean) -> Unit,
) {
    val data = call.files.items.values.toList().asReversed()
    val palette = LocalChirpPalette.current
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val dialogShape = MaterialTheme.shapes.extraLarge
        Surface(
            Modifier
                .safeDrawingPadding()
                .widthIn(max = 610.dp)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 24.dp)
                .chirpShadow(dialogShape, elevation = 14.dp),
            shape = dialogShape,
            color = MaterialTheme.colorScheme.surface,
            border = palette.cardBorder,
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.transfers), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(close) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
                }
                if (call.dataReady) TransferPolicyNotice(call.files)
                else if (call.files.hasActiveTransfers) Detail(stringResource(R.string.paused_for_keys))
                if (call.exporting) Detail(stringResource(R.string.saving))
                if (call.files.preparing) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.preparing_file), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        TextButton({ controller.cancelPreparation(call.files) }) { Text(stringResource(R.string.cancel)) }
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (data.isEmpty() && !call.files.preparing) item { Detail(stringResource(R.string.no_files)) }
                    items(data, key = { it.info.id }) { row ->
                        val itemShape = MaterialTheme.shapes.large
                        Surface(
                            modifier = Modifier.chirpShadow(itemShape),
                            shape = itemShape,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = palette.cardBorder,
                        ) {
                            Column {
                                val author = row.scope.author
                                TextButton({ close(); inspect(row.scope, row.unpublished) }) {
                                    Glyph(R.drawable.ic_info, Modifier.size(18.dp), label = stringResource(R.string.message_details))
                                    Spacer(Modifier.width(8.dp))
                                    Text(author.title() + " · " + author.platformName(),
                                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                }
                                TransferCard(row, call, controller, open, save)
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class FileAction { Preview, Save }

/** Downloading can continue in the room. Opening a viewer or picker belongs only to this
 * foreground request and is cancelled by a pause, focus loss, cache reset or row disposal. */
@Composable
internal fun AwaitFileAction(prepare: suspend () -> Boolean, deliver: () -> Unit, clear: () -> Unit) {
    val window = LocalWindowInfo.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val onReady by rememberUpdatedState(deliver)
    val finish by rememberUpdatedState(clear)
    LifecycleResumeEffect(lifecycle) { onPauseOrDispose { finish() } }
    LaunchedEffect(lifecycle, window.isWindowFocused) {
        try {
            fun visible() = window.isWindowFocused && lifecycle.currentState == Lifecycle.State.RESUMED
            if (!visible()) return@LaunchedEffect
            val ready = prepare()
            ensureActive()
            if (ready && visible()) onReady()
        } finally { finish() }
    }
}

internal val TransferState.canOpen: Boolean
    get() = when (phase) {
        TransferPhase.Available -> cached
        TransferPhase.Waiting -> !isUpload && remote == FileState.completed
        else -> false
    }

@Composable
internal fun TransferCard(
    row: TransferState, call: CallState, controller: CallController, open: (AttachmentInfo) -> Unit,
    save: (AttachmentInfo) -> Unit,
) {
    val info = row.info
    val phase = row.phase
    val id = info.id
    val finished = phase in setOf(TransferPhase.Cancelled, TransferPhase.Expired, TransferPhase.Available)
    val thumb by produceState<Bitmap?>(null, id, call.cacheRevision, phase == TransferPhase.Expired || phase == TransferPhase.Cancelled) {
        value = if (!info.hasThumbnail || phase == TransferPhase.Expired || phase == TransferPhase.Cancelled) null
        else try { controller.image(info, true) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }
    var cancel by remember(id, finished) { mutableStateOf(false) }
    var pendingAction by remember(info, call.entryID, call.cacheRevision) { mutableStateOf<FileAction?>(null) }
    val enabled = row.canOpen && pendingAction == null && (row.cached || call.canQueueTransfer)
    val startPreview = { pendingAction = FileAction.Preview }
    pendingAction?.let { action ->
        key(info, call.entryID, call.cacheRevision, action) {
            AwaitFileAction(
                prepare = { row.cached && !call.dataReady || controller.ensureDownloaded(info) },
                deliver = {
                    if (pendingAction == action) when (action) {
                        FileAction.Preview -> open(info)
                        FileAction.Save -> if (call.canExport) save(info)
                    }
                },
                clear = { if (pendingAction == action) pendingAction = null },
            )
        }
    }
    val bytes = fileSizeLabel(info.size)
    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        thumb?.takeIf { info.isImage }?.let {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { AttachmentThumbnail(it, enabled, startPreview) }
        }
        FileHeading(info.displayName, info.isImage, "$bytes · ${row.label()}")
        if (phase == TransferPhase.Downloading && !row.waitingForUpload || phase == TransferPhase.Sending) {
            LinearProgressIndicator({ row.progress / 100f }, Modifier.fillMaxWidth().clip(CircleShape))
            Text("${row.progress}%", style = MaterialTheme.typography.labelSmall)
        } else if (phase in setOf(TransferPhase.Verifying, TransferPhase.Reserving)) {
            LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
        }
        if (row.unpublished && !finished) Detail(stringResource(R.string.not_shared))
        if (row.remote == FileState.expired && row.cached) Detail(stringResource(R.string.local_only))
        if (row.remote == FileState.delivered && row.cached) Detail(stringResource(R.string.delivery_complete_local))
        TransferReport(row, controller)
        if (row.pendingReceipt) Detail(stringResource(R.string.waiting_receipt))
        row.error?.let { Detail(errorMessage(ClientFailure(it)), error = true) }
        row.retryAtMillis?.let { deadline ->
            val left = wallSecondsUntil(deadline)
            if (left > 0) Detail(stringResource(R.string.file_retry_after, clockDuration(left)))
        }
        if (row.canOpen) Detail(stringResource(if (row.saved) R.string.saved_copy else R.string.save_copy_privacy))
        if (pendingAction != null && row.canOpen) Detail(stringResource(R.string.file_validating))
        Actions {
            if (row.isUpload && !finished && (phase != TransferPhase.Cancelling || row.error != null)) {
                if (phase == TransferPhase.Cancelling)
                    TextButton({ controller.cancelUpload(row) }) { Text(stringResource(R.string.retry_cancel)) }
                else TextButton({ cancel = true }) { Text(stringResource(R.string.stop_upload)) }
            }
            if (!row.isUpload && phase in setOf(TransferPhase.Waiting, TransferPhase.Downloading, TransferPhase.Verifying)) {
                TextButton({ controller.pause(row) }) {
                    Text(stringResource(if (phase == TransferPhase.Waiting) R.string.pause_automatic else R.string.pause_download))
                }
            }
            if (phase == TransferPhase.Retryable || phase == TransferPhase.Paused ||
                (!row.isUpload && phase == TransferPhase.Waiting && !row.canOpen) ||
                row.pendingReceipt && row.error != null) {
                val canRetry = if (row.pendingReceipt) call.dataReady else call.canQueueTransfer
                FilledTonalButton({ controller.retry(row) }, enabled = canRetry && (!row.isUpload || !call.files.senderBusy),
                    shape = RoundedCornerShape(12.dp)) {
                    Text(when {
                        row.pendingReceipt -> stringResource(R.string.retry_receipt)
                        row.isUpload -> stringResource(R.string.retry_upload)
                        phase == TransferPhase.Waiting -> stringResource(R.string.download_file)
                        else -> stringResource(R.string.resume_download)
                    })
                }
            }
            if (row.canOpen) {
                if (info.isImage) FilledTonalButton(startPreview, enabled = enabled, shape = RoundedCornerShape(12.dp)) {
                    Text(stringResource(if (row.cached) R.string.preview else R.string.preview_after_download))
                }
                ChirpSoftButton({
                    controller.prepareExport(info)
                    pendingAction = FileAction.Save
                }, enabled = enabled && call.canExport, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(stringResource(if (row.cached) R.string.save_as else R.string.save_after_download))
                }
            }
        }
    }
    if (cancel) Decision(stringResource(R.string.stop_upload), stringResource(R.string.stop_upload), { cancel = false },
        { cancel = false; controller.cancelUpload(row) }, enabled = row.isUpload && phase != TransferPhase.Cancelling,
        danger = true, dismissLabel = stringResource(R.string.back)) {
        Text(info.displayName)
        Text(stringResource(R.string.cancel_upload_effect))
    }
}

@Composable
internal fun AttachmentThumbnail(image: Bitmap, enabled: Boolean, open: () -> Unit) {
    val ratio = image.width.toFloat() / image.height
    Image(image.asImageBitmap(), stringResource(R.string.open_image),
        Modifier.sizeIn(maxWidth = 256.dp, maxHeight = 184.dp).aspectRatio(ratio)
            .clip(MaterialTheme.shapes.medium).clickable(enabled, role = Role.Button, onClick = open),
        contentScale = ContentScale.Fit)
}

@Composable
private fun wallSecondsUntil(epochMillis: Long): Long {
    fun left() = ((epochMillis - System.currentTimeMillis()).coerceAtLeast(0) + 999) / 1000
    var remaining by remember(epochMillis) { mutableLongStateOf(left()) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(epochMillis) {
        val ticker = scope.launch {
            remaining = left()
            while (remaining > 0) {
                delay(1000)
                remaining = left()
            }
        }
        onPauseOrDispose { ticker.cancel() }
    }
    return remaining
}

@Composable
private fun TransferReport(row: TransferState, controller: CallController) {
    val expires = row.expires
    if (expires != null && row.remote?.ended == false) {
        val left = wallSecondsUntil(expires * 1000)
        Detail(if (left <= 0) stringResource(R.string.file_expiry_wait)
            else stringResource(R.string.file_expiry, clockDuration(left)))
    }
    val report = row.delivery ?: return
    val colors = MaterialTheme.colorScheme
    var expanded by remember(row.info.id) { mutableStateOf(false) }
    val status = stringResource(if (expanded) R.string.settings_expanded else R.string.settings_collapsed)
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, tween(180), label = "Transfer report arrow")
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { expanded = !expanded }
        .semantics { stateDescription = status }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.receipt_summary, report.received, report.total, report.pending, report.skipped),
            Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.primary)
        Glyph(R.drawable.ic_expand_more, Modifier.size(18.dp).rotate(rotation), tint = colors.primary)
    }
    AnimatedVisibility(visible = expanded, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Detail(stringResource(R.string.receipt_limit))
            val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
            if (focused && row.remote?.ended == true) {
                val scope = rememberCoroutineScope()
                LifecycleResumeEffect(row.info.id) {
                    val read = scope.launch { controller.inspectDelivery(row.info) }
                    onPauseOrDispose { read.cancel() }
                }
            }
        }
    }
}

@Composable
internal fun TransferState.label() = stringResource(when (phase) {
    TransferPhase.Waiting -> when (remote) {
        FileState.completed -> R.string.download_ready
        FileState.paused -> R.string.upload_paused_remote
        else -> R.string.waiting_upload
    }
    TransferPhase.Reserving -> R.string.file_reserving
    TransferPhase.Sending -> R.string.file_uploading
    TransferPhase.Downloading -> when {
        !waitingForUpload -> R.string.file_downloading
        remote == FileState.paused -> R.string.upload_paused_remote
        else -> R.string.waiting_upload
    }
    TransferPhase.Verifying -> R.string.file_verifying
    TransferPhase.Paused -> R.string.file_paused
    TransferPhase.Retryable -> R.string.transfer_interrupted
    TransferPhase.Available -> if (outgoing) R.string.upload_done else R.string.download_done
    TransferPhase.Cancelling -> R.string.stopping_upload
    TransferPhase.Cancelled -> R.string.file_cancelled
    TransferPhase.Expired -> R.string.file_expired
    TransferPhase.Failed -> R.string.transfer_failed
})

@Composable
internal fun ImageViewer(row: TransferState, call: CallState, controller: CallController, close: () -> Unit,
                        save: (AttachmentInfo) -> Unit) {
    val info = row.info
    var error by remember { mutableStateOf(false) }
    val image by produceState<Bitmap?>(null, info) {
        try { value = controller.image(info, false) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    ImageViewerContent(row, image, error, call.canExport, close) { save(info) }
}

@Composable
internal fun ImageViewerContent(row: TransferState, image: Bitmap?, error: Boolean, canExport: Boolean,
                                close: () -> Unit, save: () -> Unit) {
    val info = row.info
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var transform by remember(viewport) { mutableStateOf(PreviewTransform()) }
    fun move(factor: Float, pan: Offset = Offset.Zero, center: Offset = Offset.Zero) {
        val bitmap = image ?: return
        transform = transform.move(viewport.width, viewport.height, bitmap.width, bitmap.height,
            factor, pan.x, pan.y, center.x, center.y)
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenDialogBars()
        Scaffold(topBar = { ScreenBar(info.displayName, close, actions = {
            TextButton(save, enabled = canExport) { Text(stringResource(R.string.save_as)) }
        }) }, bottomBar = {
            if (image != null) Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                    HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                    Spacer(Modifier.height(6.dp))
                    Detail(stringResource(if (row.saved) R.string.saved_copy else R.string.save_copy_privacy), Modifier.padding(horizontal = 16.dp))
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)
                        .horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                        val smaller = stringResource(R.string.zoom_out)
                        val larger = stringResource(R.string.zoom_in)
                        IconButton({ move(.5f) }, Modifier.semantics { contentDescription = smaller }, enabled = transform.zoom > 1f) {
                            Text("−", style = MaterialTheme.typography.headlineSmall)
                        }
                        Text("${(transform.zoom * 100).toInt()}%", style = MaterialTheme.typography.labelLarge)
                        TextButton({ transform = PreviewTransform() }, enabled = transform.zoom > 1f) {
                            Text(stringResource(R.string.fit_image))
                        }
                        IconButton({ move(2f) }, Modifier.semantics { contentDescription = larger }, enabled = transform.zoom < 6f) {
                            Text("+", style = MaterialTheme.typography.headlineSmall)
                        }
                    }
                }
            }
        }) { inset ->
            Box(Modifier.fillMaxSize().padding(inset).clipToBounds().onSizeChanged { viewport = it },
                contentAlignment = Alignment.Center) {
                val bitmap = image
                if (error) Box(Modifier.padding(20.dp)) { ErrorNote("ATTACHMENT_PREVIEW_FAILED") }
                else if (bitmap == null) CircularProgressIndicator()
                else {
                    Image(bitmap.asImageBitmap(), info.displayName, Modifier.fillMaxSize().pointerInput(bitmap, viewport) {
                        detectTapGestures(onDoubleTap = { point ->
                            if (transform.zoom > 1f) transform = PreviewTransform()
                            else move(2f, center = point - Offset(size.width * .5f, size.height * .5f))
                        })
                    }.pointerInput(bitmap, viewport) {
                        detectTransformGestures { center, pan, zoom, _ ->
                            move(zoom, pan, center - Offset(size.width * .5f, size.height * .5f))
                        }
                    }.graphicsLayer {
                        scaleX = transform.zoom
                        scaleY = transform.zoom
                        translationX = transform.x
                        translationY = transform.y
                    })
                }
            }
        }
    }
}
