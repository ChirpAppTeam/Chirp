@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package cn.youzifeile.chirp.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.LobbyRoom
import cn.youzifeile.chirp.media.*
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay

@Composable
internal fun CallInformation(room: LobbyRoom, call: CallState, state: MainState, close: () -> Unit) {
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet, sheetMaxWidth = 560.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.room_details), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            MuteCallButton()
            IconButton(close) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(room.title(), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    state.site?.let { site -> Note(R.drawable.ic_link, site.authority) }
                }
            }
            val current = state.signed?.lobby?.rooms?.firstOrNull { it.id == room.id }
            current?.let { RoomOccupancy(it) }
            KeyStatusPanel(call)
            if (room.description.isNotBlank()) {
                SectionHeading(stringResource(R.string.room_description))
                SelectionContainer { Text(room.description) }
            }
            SettingsGroup {
                SettingsDisclosure(R.drawable.ic_notice, stringResource(R.string.call_tips), null) {
                    Note(R.drawable.ic_waveform, stringResource(R.string.call_tip_background))
                    Note(R.drawable.ic_chat, stringResource(R.string.call_tip_history))
                    Note(R.drawable.ic_fingerprint, stringResource(R.string.call_tip_identity))
                }
            }
            CopyValue(stringResource(R.string.room_id), room.id, false)
        }
    }
}

@Composable
private fun rotationTime(sample: Rotation?): Long {
    var now by remember(sample) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(sample) {
        if (sample == null) return@LaunchedEffect
        while (now < sample.expires) {
            delay((sample.expires - now).coerceIn(1, 250))
            now = SystemClock.elapsedRealtime()
        }
    }
    return now
}

private val CallState.visibleSchedule get() = keys?.takeIf {
    if (it.previous) switchingKeys else dataReady && !recoveringVoice &&
        (!held || it.mode == ScheduleMode.Confirmed)
}

@Composable
internal fun RotationRing(call: CallState) {
    val schedule = call.visibleSchedule ?: return
    val now = rotationTime(schedule.sample)
    val fraction = schedule.ringFraction(now, call.members.size) ?: return
    CircularProgressIndicator({ fraction }, Modifier.size(30.dp).clearAndSetSemantics {},
        strokeWidth = 2.dp, trackColor = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun KeyStatusPanel(call: CallState) {
    val schedule = call.visibleSchedule
    val sample = schedule?.sample
    val now = rotationTime(sample)
    if (schedule == null || sample == null || sample.remainingSeconds(now, call.members.size) == null) {
        val detail = when {
            !call.chatVisible && call.phase in setOf(CallPhase.Joining, CallPhase.Securing) -> R.string.keys_establishing
            else -> R.string.keys_unavailable
        }
        val status = when (detail) {
            R.string.keys_establishing -> R.string.keys_connecting
            else -> R.string.keys_not_current
        }
        KeyBanner(stringResource(R.string.key_details), stringResource(status)) {
            Detail(stringResource(detail))
        }
    } else {
        SectionHeading(stringResource(R.string.key_details))
        val seconds = schedule.countdown(now)
        KeyBanner(stringResource(if (schedule.previous) R.string.keys_previous else R.string.keys_current),
            pluralStringResource(R.plurals.round_members, sample.members, sample.number, sample.members)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                schedule.ringFraction(now, call.members.size)?.let { fraction ->
                    CircularProgressIndicator({ fraction }, Modifier.size(36.dp).clearAndSetSemantics {},
                        strokeWidth = 4.dp, trackColor = MaterialTheme.colorScheme.outlineVariant)
                }
                Text(when {
                    seconds == null -> stringResource(R.string.switching_keys)
                    seconds == 0L -> stringResource(R.string.keys_waiting)
                    else -> stringResource(R.string.keys_estimate, seconds)
                }, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
            }
            Detail(pluralStringResource(R.plurals.keys_interval, (sample.interval / 1000).toInt(), sample.interval / 1000))
        }
        if (sample.kind == RoundKind.add) Detail(stringResource(R.string.someone_joining))
        else if (sample.candidate != null || schedule.mode != ScheduleMode.Confirmed) ReportProgress(schedule)
        val reason = stringResource(when (sample.reason) {
            "members_changed" -> R.string.member_change
            "scheduled_rotation" -> R.string.scheduled_rotation
            "recovery" -> R.string.key_recovery
            else -> R.string.first_connection
        })
        if (sample.number > 1) KeyEvent(R.drawable.ic_key, stringResource(R.string.keys_last), reason, sample.switched)
        KeyEvent(R.drawable.ic_link, stringResource(R.string.keys_joined),
            if (sample.number > 1) stringResource(R.string.keys_reset) else reason, sample.established)
        if (!schedule.previous) Detail(stringResource(R.string.renewing_lease, remainingTime(sample.expires)))
    }
    SettingsCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
        SectionHeading(stringResource(R.string.keys_coverage))
        Text(stringResource(R.string.keys_contents))
        Detail(stringResource(R.string.keys_authentication))
        Detail(stringResource(R.string.lease_help))
    }
}

@Composable
private fun KeyBanner(label: String, title: String, detail: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column {
            TideBanner(TidePlacement.Keys) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Glyph(R.drawable.ic_key, Modifier.size(18.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge)
                }
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp), content = detail)
        }
    }
}

@Composable
private fun ReportProgress(schedule: KeySchedule) {
    val sample = schedule.sample
    val progress = schedule.progress
    Text(stringResource(when (progress) {
        KeyProgress.Preparing -> R.string.keys_preparing
        KeyProgress.Ready -> R.string.keys_ready
        KeyProgress.Confirming -> R.string.keys_confirming
        KeyProgress.Waiting -> R.string.keys_confirmed
        null -> R.string.keys_updating
    }), style = MaterialTheme.typography.titleSmall)
    ReportBar(stringResource(R.string.keys_ready_reports), sample.ready.takeIf { progress != null }, sample.count)
    ReportBar(stringResource(R.string.keys_accept_reports), sample.accepted.takeIf { progress != null }, sample.count)
    Detail(stringResource(R.string.keys_reports_note))
}

@Composable
private fun ReportBar(label: String, count: Int?, total: Int) {
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(if (count == null) "—" else "$count / $total", style = MaterialTheme.typography.labelLarge)
        }
        if (count == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LinearProgressIndicator({ count.toFloat() / total }, Modifier.fillMaxWidth())
    }
}

@Composable
private fun KeyEvent(icon: Int, label: String, reason: String, epochMS: Long) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Glyph(icon, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(reason, style = MaterialTheme.typography.bodyMedium)
            Detail(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(epochMS)))
        }
    }
}
