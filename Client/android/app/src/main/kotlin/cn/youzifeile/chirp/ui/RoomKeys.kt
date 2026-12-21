@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package cn.youzifeile.chirp.ui

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.*
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay

@Composable
internal fun CallInformation(call: CallState, close: () -> Unit) {
    RoomDetailSheet(stringResource(R.string.key_details), close) { KeyStatusPanel(call) }
}

@Composable
internal fun RoomDetailSheet(title: String, close: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        sheetMaxWidth = 560.dp,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            IconButton(close) { Glyph(R.drawable.ic_close, label = stringResource(R.string.close)) }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = body)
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
        strokeWidth = 2.dp, trackColor = LocalChirpPalette.current.hairline)
}

@Composable
internal fun KeyStatusPanel(call: CallState) {
    val schedule = call.visibleSchedule
    val sample = schedule?.sample
    val now = rotationTime(sample)
    if (schedule == null || sample == null || sample.remainingSeconds(now, call.members.size) == null) {
        val connecting = !call.chatVisible && call.phase in setOf(CallPhase.Joining, CallPhase.Securing)
        KeyBanner(stringResource(R.string.keys_current),
            stringResource(if (connecting) R.string.keys_connecting else R.string.keys_not_current)) {
            Detail(stringResource(if (connecting) R.string.keys_establishing else R.string.keys_unavailable))
        }
        return
    }

    KeyBanner(stringResource(if (schedule.previous) R.string.keys_previous else R.string.keys_current),
        stringResource(R.string.key_round, sample.number)) {
        val seconds = schedule.countdown(now)
        val fraction = schedule.ringFraction(now, call.members.size)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            if (seconds != null && fraction != null) {
                val estimate = stringResource(R.string.keys_estimate, seconds)
                Box(Modifier.size(88.dp).clearAndSetSemantics { contentDescription = estimate },
                    contentAlignment = Alignment.Center) {
                    CircularProgressIndicator({ fraction }, Modifier.fillMaxSize(), strokeWidth = 5.dp,
                        trackColor = MaterialTheme.colorScheme.primaryContainer)
                    Text(stringResource(R.string.key_seconds, seconds), Modifier.padding(10.dp),
                        color = MaterialTheme.colorScheme.primary, maxLines = 1,
                        autoSize = TextAutoSize.StepBased(10.sp, 22.sp),
                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.SemiBold)
                }
            } else SettingIcon(R.drawable.ic_key, tone = ChirpTone.Blue)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(when {
                    schedule.previous -> R.string.switching_keys
                    seconds == 0L -> R.string.keys_waiting
                    else -> R.string.next_rotation
                }), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val interval = (sample.interval / 1000).toInt()
                Detail(pluralStringResource(R.plurals.keys_interval, interval, interval))
            }
        }
        if (sample.candidate != null || schedule.mode == ScheduleMode.UpdatingReports) {
            HorizontalDivider(Modifier.padding(vertical = 10.dp), thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
            KeyReports(schedule)
        }
    }
    KeyHistory(sample)
}

@Composable
private fun KeyReports(schedule: KeySchedule) {
    val sample = schedule.sample
    val progress = schedule.progress
    val stage = when (progress) {
        KeyProgress.Preparing -> if (sample.kind == RoundKind.add) R.string.keys_adding else R.string.keys_preparing
        KeyProgress.Ready -> R.string.keys_ready
        KeyProgress.Confirming -> R.string.keys_confirming
        KeyProgress.Waiting -> R.string.keys_confirmed
        null -> R.string.keys_updating
    }
    val tones = LocalChirpTones.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(stage), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        // A joining member also reports readiness. The current roster can be
        // smaller than the next key's target. Stale samples have no live counts.
        KeyReport(stringResource(R.string.keys_ready_reports), sample.ready.takeIf { progress != null }, sample.count, tones.blue)
        KeyReport(stringResource(R.string.keys_accept_reports), sample.accepted.takeIf { progress != null }, sample.count, tones.mint)
    }
}

@Composable
private fun KeyReport(label: String, count: Int?, total: Int, tone: ToneSwatch) {
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(if (count == null) "—" else stringResource(R.string.keys_report_count, count, total),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), color = tone.ink)
        }
        val bar = Modifier.fillMaxWidth().height(5.dp).clearAndSetSemantics {}
        if (count == null) LinearProgressIndicator(modifier = bar, color = tone.ink, trackColor = tone.container)
        else LinearProgressIndicator(progress = { count.toFloat() / total }, modifier = bar,
            color = tone.ink, trackColor = tone.container, gapSize = 0.dp, drawStopIndicator = {})
    }
}

@Composable
private fun KeyHistory(sample: Rotation) {
    val reason = stringResource(when (sample.reason) {
        "initial_connection" -> R.string.first_connection
        "members_changed" -> R.string.member_change
        "scheduled_rotation" -> R.string.scheduled_rotation
        "recovery" -> R.string.key_recovery
        else -> R.string.unknown
    })
    SettingsCard {
        if (sample.number > 1) {
            KeyEvent(R.drawable.ic_refresh, ChirpTone.Iris, stringResource(R.string.keys_last), sample.switched, reason)
            HorizontalDivider(Modifier.padding(vertical = 2.dp), thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
        }
        KeyEvent(R.drawable.ic_link, ChirpTone.Mint, stringResource(R.string.keys_joined), sample.established,
            reason.takeIf { sample.number == 1L })
    }
}

@Composable
private fun KeyEvent(icon: Int, tone: ChirpTone, title: String, epochMS: Long, reason: String?) {
    val locale = LocalConfiguration.current.locales[0]
    val time = remember(epochMS, locale) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, locale).format(Date(epochMS))
    }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingIcon(icon, tone = tone)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Detail(time)
        }
        if (reason != null) StatusPill(reason, tone)
    }
}

@Composable
private fun KeyBanner(label: String, title: String, detail: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Surface(
        Modifier.fillMaxWidth().chirpShadow(shape),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = LocalChirpPalette.current.cardBorder,
    ) {
        Column {
            TideBanner(TidePlacement.Keys) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Glyph(R.drawable.ic_key, Modifier.size(16.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge)
                }
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp), content = detail)
        }
    }
}
