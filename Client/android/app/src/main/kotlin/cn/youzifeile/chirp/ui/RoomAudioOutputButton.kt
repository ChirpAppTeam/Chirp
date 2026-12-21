package cn.youzifeile.chirp.ui

import android.media.AudioDeviceInfo
import android.os.ParcelUuid
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.telecom.CallEndpointCompat
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.AudioDevice
import cn.youzifeile.chirp.media.CallState

internal fun CallEndpointCompat.endpointIcon(): Int = when (type) {
    CallEndpointCompat.TYPE_EARPIECE -> R.drawable.ic_earpiece
    CallEndpointCompat.TYPE_BLUETOOTH, CallEndpointCompat.TYPE_WIRED_HEADSET -> R.drawable.ic_headphones
    else -> R.drawable.ic_speaker
}

private fun AudioDevice?.outputIcon(): Int = when (this?.type) {
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.drawable.ic_earpiece
    null, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> R.drawable.ic_speaker
    else -> R.drawable.ic_headphones
}

@Composable
internal fun CallOutputOptions(
    call: CallState, changingPreset: Boolean, observed: AudioDevice?, choose: (CallEndpointCompat) -> Unit,
) {
    if (call.endpoints.isEmpty()) {
        val detail = if (call.chatVisible) R.string.audio_managed_detail else R.string.output_pending_detail
        Detail(stringResource(detail), Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
        return
    }
    val colors = MaterialTheme.colorScheme
    val current = call.reportedEndpoint(observed)
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Telecom can report several same-name Bluetooth devices under one identifier.
        // Show one explanation in place of several indistinguishable radio buttons.
        val routes = remember(call.endpoints) { call.endpoints.groupBy { it.identifier } }
        routes.forEach { (id, matches) ->
            val endpoint = matches.first()
            val ambiguous = matches.size != 1
            val selected = !ambiguous && current?.identifier == id && current.type == endpoint.type
            val enabled = !ambiguous && call.canChangeOutput(changingPreset)
            val routeShape = RoundedCornerShape(16.dp)
            Surface(
                modifier = Modifier.chirpShadow(routeShape),
                shape = routeShape,
                color = if (selected) colors.primaryContainer.copy(alpha = .75f) else colors.surfaceContainerLow,
                contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface,
                border = if (selected) null else LocalChirpPalette.current.cardBorder,
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = { choose(endpoint) })
                        .heightIn(min = 52.dp)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) colors.primary else colors.surfaceContainer,
                        contentColor = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                    ) {
                        Glyph(endpoint.endpointIcon(), Modifier.padding(7.dp).size(18.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            endpoint.outputLabel(),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        if (ambiguous) Detail(stringResource(R.string.audio_duplicate_endpoint))
                    }
                    RadioButton(selected, onClick = null, enabled = enabled)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RowScope.RoomAudioOutputButton(
    call: CallState, changingPreset: Boolean, observed: AudioDevice? = null, compact: Boolean = false, clearFailure: () -> Unit = {},
    choose: (CallEndpointCompat, CallEndpointCompat?) -> Unit,
) {
    var showDevices by rememberSaveable(call.entryID) { mutableStateOf(false) }
    var requested by remember(call.entryID) { mutableStateOf<ParcelUuid?>(null) }
    val view = LocalView.current
    val current = call.reportedEndpoint(observed)
    val failed = call.failure?.code == "AUDIO_ROUTE_UNAVAILABLE"
    val alternate = call.alternateBuiltInOutput(observed)
    val pickerTitle = stringResource(R.string.audio_output_device)
    val currentName = call.outputName(observed)
    val (action, caption) = when (alternate?.type) {
        CallEndpointCompat.TYPE_SPEAKER -> R.string.audio_use_speaker to R.string.call_to_speaker
        CallEndpointCompat.TYPE_EARPIECE -> R.string.audio_use_earpiece to R.string.call_to_earpiece
        else -> R.string.audio_output_device to R.string.call_output
    }
    val dismiss = {
        showDevices = false
        requested = null
        if (failed) clearFailure()
    }
    val select: (CallEndpointCompat, CallEndpointCompat?) -> Unit = { endpoint, quickFrom ->
        view.chirpHaptic()
        if (endpoint.identifier == current?.identifier && endpoint.type == current.type) dismiss()
        else {
            if (failed) clearFailure()
            requested = endpoint.identifier
            choose(endpoint, quickFrom)
        }
    }
    LaunchedEffect(requested, current, call.routeChanging, failed, call.endpoints) {
        if (failed && !call.routeChanging) {
            requested = null
            showDevices = true
        } else if (requested != null && !call.routeChanging) {
            val target = call.endpoints.singleOrNull { it.identifier == requested }
            if (target != null && target.identifier == current?.identifier && target.type == current.type) dismiss()
            else if (target == null || current == null) {
                requested = null
                showDevices = true
            }
        }
    }

    val enabled = call.canChangeOutput(changingPreset) && (call.chatVisible || call.endpoints.isNotEmpty())
    val scheme = MaterialTheme.colorScheme
    // The icon and label describe the destination. A changed route cancels any tap in progress.
    key(call.entryID, current?.identifier, current?.type, alternate?.identifier, alternate?.type) {
        DeckAction(
            icon = (alternate ?: current)?.endpointIcon() ?: observed.outputIcon(),
            caption = caption, compact = compact,
            action = action,
            enabled = enabled,
            busy = call.routeChanging,
            state = if (call.routeChanging) stringResource(R.string.audio_route_changing) else currentName,
            longClickLabel = pickerTitle,
            onLongClick = { showDevices = true },
        ) {
            if (alternate == null || current == null) showDevices = true else select(alternate, current)
        }
    }
    if (showDevices) {
        val sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        ModalBottomSheet(
            onDismissRequest = dismiss,
            sheetState = sheetState,
            sheetMaxWidth = 520.dp,
            containerColor = scheme.surface,
            contentColor = scheme.onSurface,
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(shape = CircleShape, color = scheme.primaryContainer, contentColor = scheme.primary) {
                        Glyph(R.drawable.ic_speaker, Modifier.padding(10.dp).size(20.dp))
                    }
                    Text(
                        pickerTitle,
                        Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    IconButton(onClick = dismiss) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
                }
                if (call.routeChanging) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(stringResource(R.string.audio_route_changing), style = MaterialTheme.typography.bodyMedium)
                }
                if (failed) ErrorNote("AUDIO_ROUTE_UNAVAILABLE")
                if (call.endpoints.isEmpty() && currentName != null) {
                    Text(currentName, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
                } else if (current == null && currentName != null) {
                    Detail(stringResource(R.string.audio_actual_output, currentName), Modifier.padding(horizontal = 16.dp))
                }
                CallOutputOptions(call, changingPreset, observed) { select(it, null) }
            }
        }
    }
}
