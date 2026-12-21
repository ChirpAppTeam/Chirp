package cn.youzifeile.chirp.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.*

@Composable
internal fun RoomAuthor.statusLabel() = stringResource(when (identity) {
    RoomIdentity.Self -> R.string.you
    RoomIdentity.Verified -> R.string.room_verified
    RoomIdentity.Unverified -> R.string.room_unverified
    RoomIdentity.NewDevice -> R.string.room_new_device
    RoomIdentity.Unavailable -> R.string.confirming_room_identity
})

internal fun RoomAuthor.statusTone(): ChirpTone = when (identity) {
    RoomIdentity.Self -> ChirpTone.Blue
    RoomIdentity.Verified -> ChirpTone.Mint
    RoomIdentity.Unverified, RoomIdentity.NewDevice -> ChirpTone.Amber
    RoomIdentity.Unavailable -> ChirpTone.Neutral
}

@Composable
internal fun RoomAuthor.title(): String {
    val name = nickname.ifEmpty { account.shortID() }
    return when {
        own -> stringResource(R.string.you_name, name)
        !confirmed -> statusLabel()
        label != null -> label
        else -> name
    }
}

internal fun RoomAuthor.shortName() = label ?: nickname.ifEmpty { account.shortID() }
internal fun RoomAuthor.deviceName() = shortName() + " · " + device.take(8)

@Composable
internal fun RoomAvatar(state: MainState, person: RoomAuthor, size: Int, speaking: Boolean = false, padded: Boolean = true) {
    // Do not show a replacement avatar on an earlier message.
    val profile = state.signed?.profiles?.get(person.account)?.takeIf { it.avatarRevision == person.avatarRevision }
    Avatar(person.account, person.nickname.ifEmpty { person.account.take(1) }, profile,
        state.images?.let { it::forDisplay }, size.dp, speaking, padded = padded)
}

@Composable
internal fun RoomAuthor.platformName() = platformLabel(platform)

@Composable
internal fun RoomAuthor.Summary(mutual: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            if (own) stringResource(R.string.you_name, nickname.ifEmpty { account.shortID() }) else shortName(),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        if (label != null && nickname.isNotEmpty() && nickname != label) {
            Detail(stringResource(R.string.site_nickname, nickname))
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            StatusPill(if (mutual) PairStatus.Complete.label() else statusLabel(), statusTone())
            PlatformBadge(platform, showText = true)
        }
    }
}

@Composable
internal fun RoomAuthor.Identifiers() {
    fingerprint?.let { CopyValue(stringResource(R.string.device_fingerprint), it) }
    CopyValue(stringResource(R.string.account_id), account)
    CopyValue(stringResource(R.string.device_id), device)
    CopyValue(stringResource(R.string.entry_id), entry)
}

/** Keep the rest of the audience visible until a user asks for all four identifiers. */
@Composable
internal fun RoomAuthor.IdentityDisclosure() {
    val hash = fingerprint ?: return
    var expanded by remember(entry, hash) { mutableStateOf(false) }
    val status = stringResource(if (expanded) R.string.settings_expanded else R.string.settings_collapsed)
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, tween(180), label = "Identity arrow")
    TextButton({ expanded = !expanded }, Modifier.fillMaxWidth().semantics { stateDescription = status }) {
        Glyph(R.drawable.ic_info, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.fingerprint_prefix, hash.take(12)), Modifier.weight(1f))
        Glyph(R.drawable.ic_expand_more, Modifier.size(18.dp).rotate(rotation))
    }
    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Identifiers()
        }
    }
}

@Composable
internal fun RecipientDetails(recipients: List<RoomAuthor>) {
    for (person in recipients) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
        person.Summary()
        person.IdentityDisclosure()
    }
}
