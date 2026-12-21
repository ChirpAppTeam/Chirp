@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*

@Composable
internal fun WaitingSummary(manage: (() -> Unit)?) {
    val label = stringResource(R.string.someone_joining)
    val amber = LocalChirpTones.current.amber
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = amber.container,
        contentColor = amber.ink,
        border = if (LocalChirpPalette.current.highContrast) BorderStroke(1.dp, amber.border) else null,
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth().heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Glyph(R.drawable.ic_clock, Modifier.size(18.dp), tint = amber.ink)
            Text(label, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleSmall, color = amber.ink)
            if (manage != null) TextButton(manage) { Text(stringResource(R.string.manage_waiting)) }
        }
    }
}

@Composable
internal fun WaitingSheet(state: MainState, call: CallState, model: MainViewModel, close: () -> Unit) {
    val account = state.signed?.takeIf { it.admin } ?: return
    val room = call.room ?: return
    val entry = call.entryID ?: return
    if (!call.admitted || call.phase == CallPhase.Leaving) return
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        sheetMaxWidth = 560.dp,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.manage_waiting), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            IconButton(close) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
        }
        LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(call.waiting, key = { it.id }) { request ->
                val peer = request.applicant
                val target = AdminAction.Kick(room.id, peer.entry, RoomPerson(peer.entry, peer.account, account.name(peer.account)),
                    AdminAction.Kick.WaitingTarget(entry, peer.device))
                val remaining = secondsUntil(request.expires)
                SettingsCard {
                    Text(account.name(peer.account), style = MaterialTheme.typography.titleMedium)
                    CopyValue(stringResource(R.string.device_id), peer.device, false)
                    TextButton({
                        close()
                        model.prepareAdmin(target)
                    }, enabled = remaining > 0 && !state.blocking && state.currentTarget(target, call, android.os.SystemClock.elapsedRealtime())) {
                        Text(stringResource(R.string.remove_waiting), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
internal fun WaitingCard(request: WaitingRequest, call: CallState) {
    if (call.entryID != request.id || call.admitted) return
    val remaining = secondsUntil(request.expires)
    SettingsCard(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(stringResource(R.string.your_request), style = MaterialTheme.typography.titleMedium)
        if (remaining > 0L) {
            LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
            Text(stringResource(when (request.status) {
                WaitingStatus.checking -> when {
                    request.pairs.isEmpty() -> R.string.waiting_first_member
                    request.pairs.any { it.memberResult == TrustResult.unavailable || it.waitingResult == TrustResult.unavailable } ->
                        R.string.waiting_for_authorization
                    else -> R.string.checking_eligibility
                }
                WaitingStatus.queued -> R.string.waiting_queued
                WaitingStatus.preparing -> R.string.waiting_preparing
            }))
            if (call.retrying == request.id) Detail(stringResource(R.string.reports_retry))
        }
        Detail(stringResource(R.string.waiting_isolation))
        if (request.expiring || remaining == 0L) {
            // Announce the boundary once. Keep the ticking clock readable on demand.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val warning = if (remaining == 0L) R.string.place_elapsed else R.string.place_expiry
                Text(stringResource(warning), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                if (remaining > 0L) Text(stringResource(R.string.expires_in, clockDuration(remaining)),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
            }
        }
    }
}
