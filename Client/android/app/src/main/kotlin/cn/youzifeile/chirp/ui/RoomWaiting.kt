@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.icu.text.ListFormatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*

@Composable
internal fun waitingStatus(call: CallState, invitations: List<Invitation>): String? {
    val incoming = invitations.any { invite ->
        call.targets.any { it.target.matches(invite) }
    }
    return when {
        incoming -> stringResource(R.string.invitation_title)
        call.verificationCount > 0 -> pluralStringResource(R.plurals.waiting_targets, call.verificationCount, call.verificationCount)
        call.waiting.any { it.status == WaitingStatus.verification } -> stringResource(R.string.waiting_for_others)
        else -> null
    }
}

@Composable
internal fun WaitingSummary(state: MainState, call: CallState, expanded: Boolean, open: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val attention = call.verificationCount > 0
    val status = waitingStatus(call, state.signed?.lobby?.invitations.orEmpty())
    val description = stringResource(if (expanded) R.string.settings_expanded else R.string.settings_collapsed)
    Surface(open, Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth()
        .semantics { stateDescription = description; liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium,
        color = if (attention) palette.tertiaryContainer else palette.secondaryContainer) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Glyph(if (attention) R.drawable.ic_fingerprint else R.drawable.ic_group_outlined)
            Text(listOfNotNull(stringResource(R.string.waiting_total, call.waiting.size), status).joinToString(" · "),
                Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Glyph(R.drawable.ic_expand_more, Modifier.rotate(if (expanded) 180f else 0f))
        }
    }
}

@Composable
internal fun WaitingSheet(state: MainState, call: CallState, model: MainViewModel,
                         resumeVerification: () -> Unit, close: () -> Unit) {
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet, sheetMaxWidth = 560.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.waiting_total, call.waiting.size), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            MuteCallButton()
            IconButton(close) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
        }
        LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (call.verificationCount > 0) item { Detail(stringResource(R.string.directory_warning)) }
            items(call.waiting, key = { it.id }) { request ->
                WaitingCard(request, state, call, model, resumeVerification, close)
            }
        }
    }
}

@Composable
internal fun WaitingCard(request: WaitingRequest, state: MainState, call: CallState, model: MainViewModel,
                        resumeVerification: () -> Unit, close: () -> Unit = {}) {
    val own = call.entryID == request.id
    val peer = request.applicant
    val account = state.signed ?: return
    val muted = request.id in call.mutedRequests
    val remaining = secondsUntil(request.expires)
    val active = remaining > 0 && call.phase != CallPhase.Leaving
    SettingsCard(containerColor = if (own) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface) {
        Text(if (own) stringResource(R.string.your_request) else stringResource(R.string.waiting_name, account.name(peer.account)),
            style = MaterialTheme.typography.titleMedium)
        Text(stringResource(when (request.status) {
            WaitingStatus.checking -> when {
                request.pairs.isEmpty() -> R.string.waiting_first_member
                request.pairs.any { it.memberResult == TrustResult.unavailable || it.waitingResult == TrustResult.unavailable } ->
                    R.string.waiting_for_authorization
                else -> R.string.checking_trust
            }
            WaitingStatus.verification -> R.string.pending_verification
            WaitingStatus.queued -> R.string.verified_queue
            WaitingStatus.preparing -> R.string.switching_keys
        }))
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
        if (own && request.status == WaitingStatus.verification) {
            val total = request.pairs.size
            val count = request.pairs.count { it.complete }
            val pending = request.pairs.filter { it.needsVerification }.map { account.name(it.member.account) }
            Text(stringResource(R.string.waiting_isolated))
            LinearProgressIndicator({ count.toFloat() / total.coerceAtLeast(1) }, Modifier.fillMaxWidth())
            val names = ListFormatter.getInstance(LocalConfiguration.current.locales[0]).format(pending)
            Text(if (pending.isEmpty()) stringResource(R.string.waiting_complete, count, total)
                else stringResource(R.string.waiting_progress, count, total, names),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Detail(stringResource(R.string.directory_warning))
        }
        if (call.retrying == request.id) Text(stringResource(R.string.reports_retry))
        for (pair in request.pairs.sortedByDescending { it.needsVerification }) key(pair.member.entry) {
            val other = if (own) pair.member else peer
            val target = call.targets.singleOrNull { it.peerEntry == other.entry && it.localEntry == call.entryID &&
                it.peer.account == other.account && it.peer.id == other.device }
            HorizontalDivider()
            if (own) Text(account.name(other.account), fontWeight = FontWeight.Medium)
            Text(stringResource(R.string.account_prefix, other.account.take(12)), style = MaterialTheme.typography.labelMedium)
            val mine = if (own) pair.waitingResult else pair.memberResult
            val theirs = if (own) pair.memberResult else pair.waitingResult
            Text(if (pair.complete) stringResource(if (!own && request.status == WaitingStatus.verification)
                R.string.waiting_others else R.string.checked_both)
                else stringResource(R.string.pair_progress, mine.label(), theirs.label()), style = MaterialTheme.typography.bodyMedium)
            if (target != null) {
                Text(stringResource(R.string.fingerprint_prefix, target.peer.fingerprint.take(12)),
                    style = MaterialTheme.typography.labelMedium)
                val invitations = account.lobby.invitations.filter { target.target.matches(it) }
                val current = state.comparison
                if (current?.room == target) {
                    OngoingVerification(current, call, { close(); resumeVerification() },
                        { close(); model.cancelComparison(current.id) })
                } else if (invitations.isEmpty()) {
                    Button({ close(); model.openFriend(target.target, target) }, enabled = active && !state.blocking) {
                        Text(stringResource(R.string.verify))
                    }
                } else for (invite in invitations) {
                    Text(stringResource(R.string.invitation_prefix, invite.id.take(12)), Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    }, style = MaterialTheme.typography.labelMedium)
                    Actions {
                        TextButton({ close(); model.decline(invite, target) }, enabled = active && !state.blocking) { Text(stringResource(R.string.decline)) }
                        Button({ close(); model.accept(invite, target) }, enabled = active && !state.blocking) { Text(stringResource(R.string.accept)) }
                    }
                }
            } else if (pair.needsVerification) Text(stringResource(R.string.waiting_for_authorization))
        }
        if (request.pairs.any { it.needsVerification }) Text(stringResource(R.string.save_both), style = MaterialTheme.typography.bodySmall)
        if (!own) {
            if (request.status == WaitingStatus.verification) TextButton({ model.calls.muteRequest(request.id, !muted) }, enabled = active) {
                Text(if (muted) stringResource(R.string.unmute_request) else stringResource(R.string.mute_request))
            }
            if (account.admin && call.entryID != null && call.room != null) TextButton({
                close()
                model.prepareAdmin(AdminAction.Kick(call.room.id, peer.entry,
                    RoomPerson(peer.entry, peer.account, account.name(peer.account)),
                    AdminAction.Kick.WaitingTarget(call.entryID, peer.device)))
            }, enabled = active && !state.blocking) { Text(stringResource(R.string.kick), color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun TrustResult?.label() = stringResource(when (this) {
    TrustResult.trusted -> R.string.pair_trusted
    TrustResult.missing -> R.string.pair_missing
    TrustResult.unavailable -> R.string.pair_unavailable
    null -> R.string.pair_unknown
})
