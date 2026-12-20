package cn.youzifeile.chirp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.CallState
import cn.youzifeile.chirp.data.AdminAction.Member.Operation as MemberOp
import cn.youzifeile.chirp.data.AdminAction.Room.Operation as RoomOp

@Composable
internal fun RoomOp.title() = stringResource(when (this) {
    RoomOp.Create -> R.string.create_room
    RoomOp.Rename -> R.string.rename_room
    RoomOp.Describe -> R.string.save_description
    RoomOp.Password -> R.string.set_password
    RoomOp.Clear -> R.string.clear_password
    RoomOp.Delete -> R.string.delete_room
})

@Composable
internal fun MemberOp.title() = stringResource(when (this) {
    MemberOp.Reset -> R.string.reset_name
    MemberOp.Ban -> R.string.ban_account
    MemberOp.BanDevice -> R.string.ban_device
})

@Composable
internal fun AdminConfirmation(ticket: Administration.Intent, state: MainState, call: CallState, model: MainViewModel) {
    val action = ticket.action
    val title = when (action) {
        is AdminAction.Decision -> if (action.approve) stringResource(R.string.approve) else stringResource(R.string.reject)
        is AdminAction.Registration -> if (action.open) stringResource(R.string.open_registration) else stringResource(R.string.close_registration)
        is AdminAction.Window -> stringResource(when {
            action.minutes == 0 -> R.string.maintenance_end
            state.maintenance.active -> R.string.maintenance_update
            else -> R.string.maintenance_change
        })
        is AdminAction.Room -> action.operation.title()
        is AdminAction.Member -> action.operation.title()
        is AdminAction.Kick -> stringResource(if (action.waiting == null) R.string.kick else R.string.remove_waiting)
    }
    val destructive = when (action) {
        is AdminAction.Member -> action.operation != MemberOp.Reset
        is AdminAction.Kick -> true
        is AdminAction.Room -> action.operation in setOf(RoomOp.Clear, RoomOp.Delete)
        is AdminAction.Decision -> !action.approve
        is AdminAction.Registration -> !action.open
        is AdminAction.Window -> action.minutes > 0
    }
    val symbol = when (action) {
        is AdminAction.Decision -> if (action.approve) R.drawable.ic_check else R.drawable.ic_close
        is AdminAction.Registration -> if (action.open) R.drawable.ic_person_add else R.drawable.ic_lock
        is AdminAction.Window -> R.drawable.ic_clock
        is AdminAction.Room -> when (action.operation) {
            RoomOp.Password, RoomOp.Clear -> R.drawable.ic_key
            RoomOp.Create, RoomOp.Rename -> R.drawable.ic_waveform
            RoomOp.Describe -> R.drawable.ic_file_note
            RoomOp.Delete -> R.drawable.ic_delete
        }
        is AdminAction.Member -> if (action.operation == MemberOp.BanDevice) R.drawable.ic_fingerprint else R.drawable.ic_account
        is AdminAction.Kick -> R.drawable.ic_group
    }
    val remaining = secondsUntil(ticket.deadline)
    val stale = !state.currentTarget(action, call, android.os.SystemClock.elapsedRealtime())
    val own = state.signed?.ref
    var checked by remember(ticket, stale) { mutableStateOf(false) }
    val verifyRequest = action is AdminAction.Decision && action.approve
    Decision(title, title, model::cancelAdmin, { model.confirmAdmin(ticket) },
        enabled = remaining > 0 && !stale && state.idle && (!verifyRequest || checked), danger = destructive,
        icon = symbol, status = { ConfirmationDeadline(remaining, stale) }) {
        state.site?.let { SensitiveSelection { Note(R.drawable.ic_link, it.authority) } }
        when (action) {
            is AdminAction.Registration -> Text(stringResource(if (action.open) R.string.registration_enable_effect
                else R.string.registration_disable_effect))
            is AdminAction.Decision -> {
                val row = action.receipt
                SensitiveSelection { Text(row.name, fontWeight = FontWeight.Bold) }
                Text(if (row.kind == "recover") stringResource(R.string.recovery_request) else stringResource(R.string.registration_request))
                CopyValue(stringResource(R.string.account_id), row.account)
                CopyValue(stringResource(R.string.request_id), row.id)
                CopyValue(stringResource(R.string.device_fingerprint), row.fingerprint)
                if (verifyRequest) {
                    if (row.kind == "recover") Text(stringResource(R.string.approve_recovery))
                    SettingsToggle(stringResource(R.string.checked_request), checked, enabled = !stale && remaining > 0 && state.idle) { checked = it }
                } else Detail(stringResource(R.string.reject_effect))
            }
            is AdminAction.Member -> {
                SensitiveSelection { Text(action.row.name) }
                CopyValue(stringResource(R.string.account_id), action.row.account)
                if (action.operation == MemberOp.BanDevice) {
                    CopyValue(stringResource(R.string.device_id), action.row.id)
                    CopyValue(stringResource(R.string.device_fingerprint), action.row.fingerprint)
                }
                Text(stringResource(when (action.operation) {
                    MemberOp.Reset -> R.string.reset_name_effect
                    MemberOp.Ban -> if (action.row.account == own?.account) R.string.ban_self else R.string.ban_effect
                    MemberOp.BanDevice -> if (action.row.id == own?.id) R.string.ban_this_device else R.string.ban_device_effect
                }))
                if (action.operation != MemberOp.Reset && action.row.account == own?.account) {
                    Detail(stringResource(R.string.keep_admin_device))
                }
            }
            is AdminAction.Window -> {
                if (action.minutes == 0) Text(stringResource(R.string.maintenance_end_effect))
                else {
                    SensitiveSelection { Text(pluralStringResource(R.plurals.minutes_value, action.minutes, action.minutes)) }
                    Text(stringResource(if (state.maintenance.active) R.string.maintenance_update_effect else R.string.maintenance_effect))
                }
            }
            is AdminAction.Kick -> {
                state.signed?.lobby?.rooms?.singleOrNull { it.id == action.room }?.let { SensitiveSelection { Text(it.title()) } }
                action.target?.let {
                    SensitiveSelection { Text(it.name) }
                    CopyValue(stringResource(R.string.account_id), it.account)
                }
                CopyValue(stringResource(R.string.room_id), action.room, false)
                CopyValue(stringResource(R.string.entry_id), action.entry)
                if (action.waiting != null) CopyValue(stringResource(R.string.device_id), action.waiting.device)
                Text(stringResource(if (action.waiting == null) R.string.kick_effect else R.string.remove_waiting_effect))
            }
            is AdminAction.Room -> {
                action.room?.let { SensitiveSelection { Text(it.title()) }; CopyValue(stringResource(R.string.room_id), it.id, false) }
                when (action.operation) {
                    RoomOp.Create, RoomOp.Rename -> {
                        if (action.operation == RoomOp.Create) Text(stringResource(R.string.room_create_help))
                        RoomValue(stringResource(R.string.new_room_name), action.body().text("name"))
                    }
                    RoomOp.Describe -> RoomValue(stringResource(R.string.new_room_description),
                        action.body().text("description").ifBlank { stringResource(R.string.default_description) })
                    RoomOp.Clear -> Text(stringResource(R.string.clear_password_effect))
                    RoomOp.Password -> Text(stringResource(R.string.password_effect))
                    RoomOp.Delete -> Text(stringResource(R.string.delete_effect))
                }
            }
        }
    }
}

@Composable
private fun RoomValue(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        SensitiveSelection { Text(value, style = MaterialTheme.typography.titleMedium) }
    }
}
