@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package cn.youzifeile.chirp.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.AdminAction
import cn.youzifeile.chirp.media.*

@Composable
internal fun MemberPanel(
    state: MainState, call: CallState, author: RoomAuthor, scope: MessageScope?, unpublished: Boolean,
    model: MainViewModel, rows: List<VerificationRow>, verify: (VerificationChoice) -> Unit, close: () -> Unit,
) {
    val s = state.signed ?: return
    val owner = if (scope == null) call.entryID else scope.recipients.singleOrNull { it.own }?.entry
    val live = call.admitted && call.currentRemote(owner, author) &&
        (scope == null || (scope.audience.sid == call.audience?.sid && scope.audience.session == call.audience.session))
    val row = rows.singleOrNull { it.author.sameDevice(author) }
    val mutual = live && author.identity == RoomIdentity.Verified && row?.status == PairStatus.Complete
    val hash = author.fingerprint?.takeIf { scope == null }
    // Keep a new invitation visible even for an already verified device. Only
    // a voluntary repeat belongs with the less frequent identity actions.
    val repeat = row?.takeIf { mutual && it.folded && hash != null }
    val content: @Composable ColumnScope.() -> Unit = {
        if (scope != null) SectionHeading(stringResource(if (unpublished) R.string.not_shared else R.string.message_author))
        if (author.confirmed) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                RoomAvatar(state, author, if (scope == null) 60 else 48)
                Column(Modifier.weight(1f)) { author.Summary(mutual) }
            }
        } else Detail(stringResource(R.string.identity_pending_note))
        if (scope != null) {
            author.IdentityDisclosure()
            SettingsDisclosure(R.drawable.ic_group,
                stringResource(if (unpublished) R.string.planned_recipients else R.string.message_recipients,
                    scope.recipients.size), null, tone = ChirpTone.Blue) {
                if (!unpublished) Detail(stringResource(R.string.message_scope_help))
                RecipientDetails(scope.recipients)
            }
        }
        if (live) {
            if (scope != null) SectionHeading(stringResource(R.string.current_playback))
            if (row != null && repeat == null) {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                    if (!mutual) row.status?.let { Detail(it.label()) }
                    VerificationAction(row, state, verify)
                }
            }
            SettingsCard { MemberPlayback(call, author, model.calls) }
        }
        if (live || hash != null) SettingsGroup {
            if (live) VoiceDetails(call, author)
            if (hash != null) {
                if (live) SettingsDivider()
                SettingsDisclosure(R.drawable.ic_fingerprint, stringResource(R.string.member_identity),
                    stringResource(R.string.fingerprint_prefix, hash.take(12)), tone = ChirpTone.Blue) {
                    if (repeat != null) VerificationAction(repeat, state, verify)
                    author.Identifiers()
                }
            }
        }
        val place = s.lobby.rooms.singleOrNull { it.id == call.room?.id }
        val person = place?.members?.singleOrNull { it.entry == author.entry && it.account == author.account }
        if (s.admin && live && scope == null && place != null && person != null) TextButton({
            model.prepareAdmin(AdminAction.Kick(place.id, author.entry, person))
            close()
        }, enabled = !state.blocking) { Text(stringResource(R.string.kick), color = MaterialTheme.colorScheme.error) }
    }
    if (scope == null) RoomDetailSheet(stringResource(R.string.member_details), close, content)
    else ReadOnlyDialog(stringResource(R.string.message_details), close, body = content)
}

@Composable
private fun VoiceDetails(call: CallState, author: RoomAuthor) {
    val sample = call.reception?.takeIf { !call.held && (call.live || call.audioStartDelayed) &&
        it.fresh(SystemClock.elapsedRealtime()) }
    val tracks = sample?.tracks.orEmpty().filter { it.identity == author.entry }.sortedBy { it.trackID }
    val voiceState = when {
        call.held -> stringResource(R.string.held_call)
        sample == null -> stringResource(R.string.no_sample)
        else -> memberAudioStatus(author.entry in sample.participants, tracks).label()
    }
    if (tracks.isEmpty()) {
        SettingRow(R.drawable.ic_waveform, stringResource(R.string.local_voice), voiceState, tone = ChirpTone.Neutral)
    } else {
        SettingsDisclosure(R.drawable.ic_waveform, stringResource(R.string.call_diagnostics), voiceState, tone = ChirpTone.Mint) {
            tracks.forEachIndexed { index, track ->
                TrackDetails(track, if (tracks.size > 1) index + 1 else null)
            }
            Detail(stringResource(R.string.listening_limits))
        }
    }
}

@Composable
internal fun MemberPlayback(call: CallState, author: RoomAuthor, controller: CallController) {
    val level = call.volumes[author.entry] ?: 1f
    val locale = LocalConfiguration.current.locales[0]
    val percent = remember(locale) { java.text.NumberFormat.getPercentInstance(locale) }.format(level)
    SectionHeading(stringResource(R.string.listen_volume), trailing = percent)
    val slider = rememberSliderState(value = level, steps = 39, trackRange = 0f..2f)
    slider.value = level
    ChirpSlider(
        state = slider,
        onValueChange = { controller.setVolume(call.entryID, author, it) },
        modifier = Modifier.semantics {
            contentDescription = author.deviceName()
            // The midpoint of a 0–200% gain control is normal playback.
            stateDescription = percent
        },
    )
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically) {
        if (level == 1f) Text(stringResource(R.string.volume_local_only), Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val toggled = call.toggledVolume(author.entry)
        if (level != 1f && toggled != 1f) {
            TextButton({ controller.setVolume(call.entryID, author, 1f) }) { Text(stringResource(R.string.reset_volume)) }
        }
        ChirpSoftButton({ controller.setVolume(call.entryID, author, toggled) },
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
            Glyph(if (level == 0f) R.drawable.ic_speaker else R.drawable.ic_speaker_off, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (level == 0f) stringResource(R.string.unmute_member, (toggled * 100f + .5f).toInt())
                else stringResource(R.string.mute_member))
        }
    }
    if (author.entry in call.delayedAudio) ChirpSoftButton({
        controller.retryReception(call.entryID, listOf(author))
    }) { Text(stringResource(R.string.retry_voice)) }
}

@Composable
private fun MemberAudioStatus.label() = stringResource(when (this) {
    MemberAudioStatus.NoTransport -> R.string.track_no_transport
    MemberAudioStatus.NoTrack -> R.string.track_not_published
    MemberAudioStatus.Muted -> R.string.microphone_off
    MemberAudioStatus.NetworkLost -> R.string.track_network_lost
    MemberAudioStatus.SubscriptionFailed -> R.string.track_subscription_failed
    MemberAudioStatus.Unsubscribed -> R.string.track_unsubscribed
    MemberAudioStatus.NotPlayable -> R.string.track_not_playable
    MemberAudioStatus.DecryptionFailed -> R.string.track_decrypt_failed
    MemberAudioStatus.Verified -> R.string.track_verified
    MemberAudioStatus.Waiting -> R.string.track_waiting
})

@Composable
private fun TrackDetails(value: TrackDiagnostic, index: Int?) {
    val unknown = stringResource(R.string.unknown)
    val quality = stringResource(when (value.quality) {
        "EXCELLENT" -> R.string.quality_excellent
        "GOOD" -> R.string.quality_good
        "POOR" -> R.string.quality_poor
        "LOST" -> R.string.quality_lost
        else -> R.string.unknown
    })
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { java.text.NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 } }
    fun ms(value: Double?) = value?.takeIf { it.isFinite() && it >= 0 }?.let { "${formatter.format(it)}\u00a0ms" } ?: unknown
    val ago = value.authenticatedAgeMS(SystemClock.elapsedRealtime())
    val subscription = stringResource(when {
        // The member summary already identifies a single failed subscription.
        value.subscriptionFailed && index != null -> R.string.track_subscription_failed
        value.subscribed -> R.string.subscribed
        else -> R.string.track_unsubscribed
    })
    val playback = when {
        value.muted -> stringResource(R.string.microphone_off)
        !value.subscribed || value.subscriptionFailed -> null
        value.decryptionFailed -> stringResource(R.string.track_decrypt_failed)
        value.playable -> stringResource(R.string.track_playable)
        else -> stringResource(R.string.track_not_playable)
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (index != null) SectionHeading(stringResource(R.string.track_index, index))
            Text(stringResource(R.string.quality_now, quality), style = MaterialTheme.typography.titleSmall)
            Detail(listOfNotNull(subscription, playback).joinToString(" · "))
            Detail(if (ago != null) stringResource(R.string.last_verified, ago / 1_000)
                else stringResource(R.string.no_verified_frame))
            HorizontalDivider(Modifier.padding(vertical = 2.dp), thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
            Metric(R.string.track_received, value.received?.let { formatter.format(it) } ?: unknown)
            Metric(R.string.track_lost, value.lost?.let { formatter.format(it) } ?: unknown)
            Metric(R.string.track_rtt, ms(value.roundTripMS))
            Metric(R.string.track_jitter, ms(value.jitterMS))
            Metric(R.string.track_buffer, ms(value.averageJitterBufferMS))
        }
    }
}

@Composable
private fun Metric(label: Int, value: String) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1f), textAlign = TextAlign.End, fontWeight = FontWeight.Medium,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
    }
}
