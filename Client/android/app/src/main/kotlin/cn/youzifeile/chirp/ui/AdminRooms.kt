package cn.youzifeile.chirp.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.data.AdminAction.Room.Operation as RoomOp

@Composable
internal fun RoomEditor(room: LobbyRoom?, state: MainState, model: MainViewModel) {
    val id = room?.id.orEmpty()
    val draft = state.roomDrafts[id] ?: RoomDraft()
    var expanded by remember(id) { mutableStateOf(room == null) }
    val view = state.signed?.lobby?.rooms?.singleOrNull { it.id == id }
    val fresh = room == null || view?.sameSettings(room) == true
    val enabled = state.canManage && fresh
    val name = draft.name ?: room?.name.orEmpty()
    val nextName = RoomInput.name(name)
    val nameError = nextName == null && (room != null || name.isNotEmpty())
    fun edit(value: RoomDraft) = model.editRoom(state.sessionId, id, value)
    fun prepare(op: RoomOp, value: String = "") = model.prepareAdmin(AdminAction.Room(room, op, value))
    SettingsGroup {
        if (room != null) SettingRow(
            if (room.passwordRequired) R.drawable.ic_lock else R.drawable.ic_waveform,
            room.title(),
            listOfNotNull(if (room.isDefault) stringResource(R.string.default_room_label) else null, room.id).joinToString(" · "),
            onClick = { expanded = !expanded },
            expanded = expanded,
            avatar = { RoomThumbnail(coastSceneFor(room.id), size = 40.dp) },
        )
        AnimatedVisibility(visible = expanded, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!fresh) Detail(stringResource(R.string.refresh_required), error = true)
            if (room == null) Detail(stringResource(R.string.room_create_help))
            val op = if (room == null) RoomOp.Create else RoomOp.Rename
            FieldsWithActions(12.dp) {
                OutlinedTextField(name, { value ->
                    if (value.length <= 512) edit(draft.copy(name = value.takeUnless { it == room?.name.orEmpty() }))
                }, Modifier.fillMaxWidth(), singleLine = true, isError = nameError, enabled = state.idle,
                    shape = MaterialTheme.shapes.medium, colors = chirpInputColors(),
                    label = { Text(stringResource(if (room == null) R.string.new_room_name else R.string.room_name)) })
                if (nameError) Detail(stringResource(R.string.room_name_hint), error = true)
                Button({ nextName?.let { prepare(op, it) } }, Modifier.align(Alignment.End).heightIn(min = 48.dp),
                    enabled = enabled && nextName != null && room?.name != nextName) { Text(op.title()) }
            }
            if (room != null) {
                val description = draft.description ?: room.description
                val next = RoomInput.description(description)
                FieldsWithActions(12.dp) {
                    OutlinedTextField(description, { value ->
                        if (value.length <= 1120) edit(draft.copy(description = value.takeUnless { it == room.description }))
                    }, Modifier.fillMaxWidth(), isError = next == null, enabled = state.idle,
                        shape = MaterialTheme.shapes.medium, colors = chirpInputColors(),
                        label = { Text(stringResource(R.string.room_description)) }, minLines = 2, maxLines = 6)
                    if (next == null) Detail(errorMessage(ClientFailure("INVALID_DESCRIPTION")), error = true)
                    else if (next.isEmpty()) Detail(stringResource(R.string.default_description))
                    ChirpSoftButton({ next?.let { prepare(RoomOp.Describe, it) } }, Modifier.align(Alignment.End),
                        enabled = enabled && next != null && next != room.description) { Text(RoomOp.Describe.title()) }
                }
                HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                key(room.id, room.name, room.passwordRequired, fresh) {
                    RoomPassword(room, state.passwordChange, enabled, ::prepare)
                }
                HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                val people = view?.members.orEmpty()
                SectionHeading(stringResource(R.string.room_members), trailing = people.size.toString())
                if (people.isEmpty()) Detail(stringResource(R.string.no_current_members))
                for (person in people) key(person.entry) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        UserAvatar(state, person.account)
                        Column(Modifier.weight(1f)) {
                            Text(person.name, style = MaterialTheme.typography.titleMedium)
                            Detail(person.entry.shortID())
                        }
                        TextButton({ model.prepareAdmin(AdminAction.Kick(room.id, person.entry, person)) },
                            Modifier.heightIn(min = 48.dp),
                            enabled = enabled) { Text(stringResource(R.string.kick), color = MaterialTheme.colorScheme.error) }
                    }
                }
                CopyValue(stringResource(R.string.room_id), room.id, false)
                if (!room.isDefault) TextButton({ prepare(RoomOp.Delete) }, Modifier.heightIn(min = 48.dp), enabled = enabled) {
                    Text(RoomOp.Delete.title(), color = MaterialTheme.colorScheme.error)
                }
            }
            }
        }
    }
}

@Composable
private fun RoomPassword(room: LobbyRoom, changed: RoomPasswordChange?, enabled: Boolean, prepare: (RoomOp, String) -> Unit) {
    var editing by remember(room.id) { mutableStateOf(false) }
    val password = remember(room.id) { TextFieldState() }
    val repeat = remember(room.id) { TextFieldState() }
    fun clear() {
        password.edit { replace(0, length, "") }
        repeat.edit { replace(0, length, "") }
    }
    LaunchedEffect(changed) { if (changed?.room == room.id) clear() }
    DisposableEffect(password, repeat) { onDispose { clear() } }
    SettingRow(R.drawable.ic_lock, stringResource(R.string.room_password),
        stringResource(if (room.passwordRequired) R.string.password_present else R.string.no_password),
        onClick = { if (editing) clear(); editing = !editing }, enabled = enabled || editing, expanded = editing)
    if (!editing) return
    val valid = RoomInput.password(password.text)
    val match = password.text.contentEquals(repeat.text)
    FieldsWithActions(12.dp) {
        PasswordField(password, R.string.room_password, enabled = enabled, isError = password.text.isNotEmpty() && !valid)
        PasswordField(repeat, R.string.repeat_room_password, enabled = enabled, isError = !match && repeat.text.isNotEmpty())
        Detail(stringResource(R.string.room_password_rules), error = password.text.isNotEmpty() && !valid)
        if (!match && repeat.text.isNotEmpty()) Detail(stringResource(R.string.different_passwords), error = true)
        Actions {
            if (room.passwordRequired) TextButton({ prepare(RoomOp.Clear, "") }, Modifier.heightIn(min = 48.dp), enabled = enabled) {
                Text(RoomOp.Clear.title(), color = MaterialTheme.colorScheme.error)
            }
            ChirpSoftButton({ prepare(RoomOp.Password, password.text.toString()) },
                enabled = enabled && valid && match) { Text(RoomOp.Password.title()) }
        }
    }
}
