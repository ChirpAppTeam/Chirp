@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package cn.youzifeile.chirp.ui

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    Color(0xFFFEF1D6) to Color(0xFF754500) else Color(0xFF453315) to Color(0xFFFFCE7A)

@Composable
private fun RoomSecurity.swatch(): ToneSwatch {
    val tones = LocalChirpTones.current
    return when {
        level == SecurityLevel.Verified -> tones.mint
        level == SecurityLevel.Limited || level == SecurityLevel.Pending && rosterChanged -> tones.amber
        level == SecurityLevel.Unsafe -> tones.rose
        else -> tones.neutral
    }
}

private fun RoomSecurity.icon() = when (level) {
    SecurityLevel.Unsafe, SecurityLevel.Limited -> R.drawable.ic_notice
    SecurityLevel.Pending -> if (rosterChanged) R.drawable.ic_notice else R.drawable.ic_clock
    SecurityLevel.Solo -> R.drawable.ic_account
    else -> R.drawable.ic_shield
}

@Composable
internal fun SecurityBar(view: RoomSecurity, open: () -> Unit) {
    val swatch = view.swatch()
    val highContrast = LocalChirpPalette.current.highContrast
    val background by animateColorAsState(swatch.container, tween(220), label = "Security bar bg")
    val ink by animateColorAsState(swatch.ink, tween(220), label = "Security bar ink")
    val border by animateColorAsState(swatch.border, tween(220), label = "Security bar border")
    val action = stringResource(R.string.security_details)
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Surface(
            onClick = open,
            modifier = Modifier.fillMaxWidth().semantics {
                liveRegion = LiveRegionMode.Polite
                role = Role.Button
            },
            shape = RoundedCornerShape(14.dp),
            color = background,
            contentColor = ink,
            border = if (highContrast) BorderStroke(1.dp, border) else null,
        ) {
            BoxWithConstraints {
                val narrow = maxWidth / LocalDensity.current.fontScale < 285.dp
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(view.icon(), Modifier.size(17.dp))
                    Text(view.title(), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                    if (!narrow) Text(action, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                    Glyph(R.drawable.ic_chevron, Modifier.size(14.dp), label = if (narrow) action else null)
                }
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
        it.status != null || it.action == CheckAction.Review || it.action == CheckAction.Resume
    }.partition { it.folded }
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val list = rememberLazyListState()
    val firstOffer = tasks.firstOrNull { it.action == CheckAction.Review }?.choice?.invitation?.id
    LaunchedEffect(firstOffer, view.level == SecurityLevel.Unsafe) {
        if (firstOffer != null || view.level == SecurityLevel.Unsafe) list.scrollToItem(0)
    }
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        sheetMaxWidth = 560.dp,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        val swatch = view.swatch()
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = MaterialTheme.shapes.medium, color = swatch.container, contentColor = swatch.ink) {
                Glyph(view.icon(), Modifier.padding(9.dp).size(22.dp))
            }
            Text(view.title(), Modifier.weight(1f).semantics { heading(); liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            IconButton(close) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
        }
        LazyColumn(state = list, contentPadding = PaddingValues(20.dp, 8.dp, 20.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Detail(stringResource(when (view.level) {
                        SecurityLevel.Solo -> R.string.solo_note
                        SecurityLevel.Pending, SecurityLevel.Connecting ->
                            if (view.rosterChanged) R.string.security_changed_hint else R.string.security_pending_hint
                        SecurityLevel.Limited -> R.string.security_limited_hint
                        SecurityLevel.Verified -> R.string.security_verified_hint
                        SecurityLevel.Unsafe -> R.string.security_unsafe_hint
                    }), error = view.level == SecurityLevel.Unsafe)
                    if (view.level == SecurityLevel.Limited && call.showEncryption()) {
                        Note(R.drawable.ic_lock, stringResource(R.string.protected_call), color = LocalChirpTones.current.mint.ink)
                    }
                }
            }
            if (view.level == SecurityLevel.Unsafe) {
                item {
                    Button({ close(); leave() }, shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.leave_action)) }
                }
                return@LazyColumn
            }
            if (view.total > 0) item {
                val tone = if (view.level == SecurityLevel.Verified) LocalChirpTones.current.mint else LocalChirpTones.current.blue
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.security_pairs), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.security_progress, view.done, view.total), color = tone.ink,
                            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"))
                    }
                    LinearProgressIndicator(progress = { view.done.toFloat() / view.total },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clearAndSetSemantics {},
                        color = tone.ink, trackColor = tone.container, gapSize = 0.dp, drawStopIndicator = {})
                }
            }
            items(tasks, key = { it.author.entry }) { row ->
                val itemShape = RoundedCornerShape(18.dp)
                Surface(
                    modifier = Modifier.chirpShadow(itemShape),
                    shape = itemShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = LocalChirpPalette.current.cardBorder,
                ) {
                    Box(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        CheckRow(row, name(row.author), state, verify)
                    }
                }
            }
            if (tasks.isEmpty() && view.allMine && view.level != SecurityLevel.Verified) item {
                Text(stringResource(R.string.security_all_mine), style = MaterialTheme.typography.bodyMedium)
            }
            if (verified.isNotEmpty()) item("verified") {
                SettingsGroup {
                    SettingsDisclosure(R.drawable.ic_check, stringResource(R.string.security_completed, verified.size), null, tone = ChirpTone.Mint) {
                        verified.forEachIndexed { index, row ->
                            if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                            CheckRow(row, name(row.author), state, verify)
                        }
                    }
                }
            }
            if (view.others.isNotEmpty()) item("others") {
                SettingsGroup {
                    SettingsDisclosure(R.drawable.ic_group, stringResource(R.string.security_others),
                        stringResource(R.string.security_others_counts, view.othersIncomplete, view.othersPending), tone = ChirpTone.Neutral) {
                        view.others.sortedBy { it.status == PairStatus.Complete }.forEach { pair ->
                            val a = authors[pair.first] ?: return@forEach
                            val b = authors[pair.second] ?: return@forEach
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics(mergeDescendants = true) {},
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(name(a) + " ↔ " + name(b), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Text(pair.status.label(), style = MaterialTheme.typography.labelMedium,
                                    color = if (pair.status == PairStatus.Complete) LocalChirpTones.current.mint.ink
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckRow(row: VerificationRow, name: String, state: MainState, verify: (VerificationChoice) -> Unit) {
    val detail = when (row.action) {
        CheckAction.Review -> stringResource(R.string.sas_invite_received)
        CheckAction.Resume -> stringResource(R.string.sas_in_progress)
        else -> (row.status ?: PairStatus.Pending).label()
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth / LocalDensity.current.fontScale < 284.dp
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RoomAvatar(state, row.author, 42)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        PlatformBadge(row.author.platform, subtle = true)
                    }
                    Text(detail, style = MaterialTheme.typography.bodySmall,
                        color = if (row.folded) LocalChirpTones.current.mint.ink else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!stacked) VerificationAction(row, state, verify)
            }
            if (stacked) VerificationAction(row, state, verify, Modifier.fillMaxWidth())
        }
    }
}
