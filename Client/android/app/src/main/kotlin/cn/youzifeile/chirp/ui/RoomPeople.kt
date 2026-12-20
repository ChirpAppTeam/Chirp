package cn.youzifeile.chirp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.stringResource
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

@Composable
internal fun RoomAuthor.title(): String {
    val name = nickname.ifEmpty { account.shortID() }
    return when {
        own -> stringResource(R.string.you_name, name)
        !confirmed -> statusLabel()
        label != null -> label
        nickname.isNotEmpty() -> stringResource(R.string.site_nickname, nickname)
        else -> name
    }
}

internal fun RoomAuthor.shortName() = label ?: nickname.ifEmpty { account.shortID() }
internal fun RoomAuthor.deviceName() = shortName() + " · " + device.take(8)

@Composable
internal fun RoomAvatar(state: MainState, person: RoomAuthor, size: Int, speaking: Boolean = false) {
    // Do not show a replacement avatar on an earlier message.
    val profile = state.signed?.profiles?.get(person.account)?.takeIf { it.avatarRevision == person.avatarRevision }
    Avatar(person.account, person.nickname.ifEmpty { person.account.take(1) }, profile,
        state.images?.let { it::forDisplay }, size.dp, speaking)
}

@Composable
internal fun RoomAuthor.platformName() = when (platform) {
    "android" -> "Android"
    "windows" -> "Windows"
    "macos" -> "macOS"
    "ios" -> "iOS"
    else -> stringResource(R.string.unknown_platform)
}

@Composable
internal fun RoomAuthor.Summary() {
    Text(statusLabel() + " · " + platformName(), style = MaterialTheme.typography.labelLarge)
    if (label != null) Text(stringResource(R.string.room_label, label))
    if (nickname.isNotEmpty()) Text(stringResource(R.string.site_nickname, nickname))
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
    TextButton({ expanded = !expanded }, Modifier.fillMaxWidth().semantics { stateDescription = status }) {
        Glyph(R.drawable.ic_fingerprint, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.fingerprint_prefix, hash.take(12)), Modifier.weight(1f))
        Glyph(R.drawable.ic_expand_more, Modifier.rotate(if (expanded) 180f else 0f))
    }
    if (expanded) Identifiers()
}

@Composable
internal fun RecipientDetails(recipients: List<RoomAuthor>) {
    for (person in recipients) {
        HorizontalDivider()
        person.Summary()
        person.IdentityDisclosure()
    }
}
