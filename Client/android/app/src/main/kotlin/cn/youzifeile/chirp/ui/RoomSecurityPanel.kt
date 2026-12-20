@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package cn.youzifeile.chirp.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.delay

@Composable
private fun RoomSecurity.title() = stringResource(when (level) {
    SecurityLevel.Connecting -> R.string.security_connecting
    SecurityLevel.Solo -> R.string.security_solo
    SecurityLevel.Pending -> if (rosterChanged) R.string.security_changed else R.string.security_pending
    SecurityLevel.Limited -> R.string.security_limited
    SecurityLevel.Verified -> R.string.security_verified
    SecurityLevel.Unsafe -> R.string.security_unsafe
})

@Composable
internal fun PairStatus.label() = stringResource(when (this) {
    PairStatus.CheckDevice -> R.string.pair_check
    PairStatus.WaitingForPeer -> R.string.pair_waiting
    PairStatus.Pending -> R.string.pair_pending
    PairStatus.Complete -> R.string.pair_complete
    PairStatus.Incomplete -> R.string.pair_incomplete
})

@Composable
internal fun roomCaution() = if (MaterialTheme.colorScheme.surface.luminance() > .5f)
    Color(0xFFFFEDBE) to Color(0xFF573B00) else Color(0xFF503B10) to Color(0xFFFFE4A2)

@Composable
internal fun SecurityBar(view: RoomSecurity, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (background, ink) = when {
        view.level == SecurityLevel.Verified -> if (colors.surface.luminance() > .5f)
            Color(0xFFD9ECE5) to Color(0xFF145340) else Color(0xFF173E35) to Color(0xFFB6EBD4)
        view.level == SecurityLevel.Limited || view.level == SecurityLevel.Pending && view.rosterChanged -> roomCaution()
        view.level == SecurityLevel.Unsafe -> colors.errorContainer to colors.onErrorContainer
        else -> colors.surfaceContainer to colors.onSurfaceVariant
    }
    val icon = when (view.level) {
        SecurityLevel.Unsafe, SecurityLevel.Limited -> R.drawable.ic_notice
        SecurityLevel.Pending -> if (view.rosterChanged) R.drawable.ic_notice else R.drawable.ic_clock
        SecurityLevel.Solo -> R.drawable.ic_account
        else -> R.drawable.ic_shield
    }
    val action = stringResource(R.string.security_details)
    Surface(open, Modifier.fillMaxWidth().semantics {
        liveRegion = LiveRegionMode.Polite
        role = Role.Button
    }, color = background, contentColor = ink) {
        BoxWithConstraints {
            val narrow = maxWidth / LocalDensity.current.fontScale < 295.dp
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(icon, Modifier.size(20.dp))
                Text(view.title(), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (!narrow) Text(action, style = MaterialTheme.typography.labelMedium)
                Glyph(R.drawable.ic_chevron, Modifier.size(16.dp), label = if (narrow) action else null)
            }
        }
    }
}

@Composable
private fun CallState.showEncryption(): Boolean {
    val deadline = permitUntil ?: return false
    var expired by remember(deadline) { mutableStateOf(false) }
    LaunchedEffect(deadline) {
        delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        expired = true
    }
    return !expired && encryptedHere(SystemClock.elapsedRealtime())
}

@Composable
internal fun SecuritySheet(call: CallState, state: MainState, rows: List<VerificationRow>,
                          verify: (VerificationChoice) -> Unit, leave: () -> Unit, close: () -> Unit) {
    val view = call.security
    val authors = call.members.associate { it.person.entry to it.author }
    val duplicates = authors.values.groupingBy { it.shortName() }.eachCount()
    fun name(person: RoomAuthor) = if (duplicates[person.shortName()] == 1) person.shortName() else person.deviceName()
    val (verified, tasks) = rows.filter {
        it.status != null || it.action == CheckAction.Accept || it.action == CheckAction.Resume
    }.partition { it.folded }
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val list = rememberLazyListState()
    val firstOffer = tasks.firstOrNull { it.action == CheckAction.Accept }?.choice?.invitation?.id
    LaunchedEffect(firstOffer, view.level == SecurityLevel.Unsafe) {
        if (firstOffer != null || view.level == SecurityLevel.Unsafe) list.scrollToItem(0)
    }
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet, sheetMaxWidth = 560.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(view.title(), Modifier.weight(1f).semantics { heading(); liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleLarge)
            MuteCallButton()
            IconButton(close) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
        }
        LazyColumn(state = list, contentPadding = PaddingValues(20.dp, 8.dp, 20.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                if (view.level == SecurityLevel.Limited && call.showEncryption()) {
                    Note(R.drawable.ic_lock, stringResource(R.string.protected_call))
                }
                Detail(stringResource(when (view.level) {
                    SecurityLevel.Solo -> R.string.solo_note
                    SecurityLevel.Pending, SecurityLevel.Connecting ->
                        if (view.rosterChanged) R.string.security_changed_hint else R.string.security_pending_hint
                    SecurityLevel.Limited -> R.string.security_limited_hint
                    SecurityLevel.Verified -> R.string.security_verified_hint
                    SecurityLevel.Unsafe -> R.string.security_unsafe_hint
                }), error = view.level == SecurityLevel.Unsafe)
            }
            if (view.level == SecurityLevel.Unsafe) {
                item {
                    Button({ close(); leave() }, colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.leave_action)) }
                }
                return@LazyColumn
            }
            if (view.total > 0) item {
                Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                    SectionHeading(stringResource(R.string.security_pairs),
                        trailing = stringResource(R.string.security_progress, view.done, view.total))
                }
            }
            items(tasks, key = { it.author.entry }) { row ->
                CheckRow(row, name(row.author), state, verify)
            }
            if (tasks.isEmpty() && view.allMine && view.level != SecurityLevel.Verified) item {
                Text(stringResource(R.string.security_all_mine), style = MaterialTheme.typography.bodyMedium)
            }
            if (verified.isNotEmpty()) item("verified") {
                SettingsDisclosure(R.drawable.ic_check, stringResource(R.string.security_completed, verified.size), null) {
                    verified.forEach { CheckRow(it, name(it.author), state, verify) }
                }
            }
            if (view.others.isNotEmpty()) item("others") {
                SettingsDisclosure(R.drawable.ic_group, stringResource(R.string.security_others),
                    stringResource(R.string.security_others_counts, view.othersIncomplete, view.othersPending)) {
                    view.others.sortedBy { it.status == PairStatus.Complete }.forEach { pair ->
                        val a = authors[pair.first] ?: return@forEach
                        val b = authors[pair.second] ?: return@forEach
                        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
                            Text(name(a) + " ↔ " + name(b), style = MaterialTheme.typography.titleSmall)
                            Detail(pair.status.label())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckRow(row: VerificationRow, name: String, state: MainState, verify: (VerificationChoice) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RoomAvatar(state, row.author, 36)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val detail = when (row.action) {
                CheckAction.Accept -> stringResource(R.string.sas_invite_received)
                CheckAction.Resume -> stringResource(R.string.sas_in_progress)
                else -> (row.status ?: PairStatus.Pending).label()
            }
            Detail(row.author.platformName() + " · " + detail)
            VerificationAction(row, state, verify)
        }
    }
}
