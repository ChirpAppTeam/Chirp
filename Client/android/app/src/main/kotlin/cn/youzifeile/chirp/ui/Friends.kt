@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package cn.youzifeile.chirp.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*

@Composable
internal fun Friends(state: MainState, model: MainViewModel, rooms: () -> Unit) {
    val signed = state.signed ?: return
    LogScreen(LogEvent.friends)
    var blacklist by remember(state.sessionId) { mutableStateOf(false) }
    var expanded by remember(state.sessionId, blacklist) { mutableStateOf(emptySet<String>()) }
    var editing by remember(state.sessionId) { mutableStateOf<Friend?>(null) }
    var removing by remember(state.sessionId) { mutableStateOf<Friend?>(null) }
    var usage by remember(state.sessionId) { mutableStateOf<TrustUsage?>(null) }
    val accounts = remember(signed.friends, signed.allowed) { signed.friendAccounts() }
    val blocked = remember(signed.blocked) {
        signed.blocked.values.sortedWith(compareByDescending<BlockedDevice> { it.banned }
            .thenBy { it.ref.account }.thenBy { it.ref.id }).groupBy { it.ref.account }
    }
    fun toggle(id: String) { expanded = if (id in expanded) expanded - id else expanded + id }
    val current = usage
    if (current != null) {
        ManageSeen(state, current, model::previewForget, model::forgetSeen) { usage = null }
        return
    }
    FormPane {
        Scaffold(topBar = {
            Column {
                ScreenBar(stringResource(R.string.friends_tab))
                SecondaryTabRow(if (blacklist) 1 else 0) {
                    Tab(!blacklist, { blacklist = false }, text = { Text(stringResource(R.string.verified_devices)) })
                    Tab(blacklist, { blacklist = true }, text = { Text(stringResource(R.string.blacklist)) })
                }
            }
        }) { inner ->
            key(blacklist) {
                LazyColumn(Modifier.padding(inner).consumeWindowInsets(inner).fillMaxSize(),
                    contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (state.maintenance.active) item { MaintenanceNotice(state.maintenance) }
                    if (blacklist) {
                        item {
                            Detail(stringResource(R.string.blacklist_description, blocked.size, signed.blocked.size))
                        }
                        if (blocked.isEmpty()) item {
                            EmptyState(R.drawable.ic_group_outlined, stringResource(R.string.blacklist_empty),
                                stringResource(R.string.no_denials))
                        }
                        for ((id, rows) in blocked) {
                            item(id) {
                                val reasons = rows.flatMap { it.reasons() }.distinct().joinToString(" · ")
                                AccountHeader(state, id, signed.name(id), reasons, rows.size, id in expanded) { toggle(id) }
                            }
                            if (id in expanded) items(rows, key = { "blocked-${it.ref.id}" }) { row ->
                                SettingsCard {
                                    Detail(row.reasons().joinToString(" · "), error = true)
                                    IdentityDetails(row.ref)
                                }
                            }
                        }
                    } else {
                        item { Detail(stringResource(R.string.friend_count, accounts.size, signed.friends.entries.size)) }
                        if (accounts.isEmpty()) item {
                            EmptyState(R.drawable.ic_group_outlined, stringResource(R.string.no_friends),
                                stringResource(R.string.trust_explanation))
                            OutlinedButton(rooms, Modifier.fillMaxWidth()) { Text(stringResource(R.string.browse_rooms)) }
                        }
                        item {
                            SettingsCard {
                                Detail(stringResource(R.string.trust_usage, signed.trustUsed, TRUST_LIMIT),
                                    error = signed.trustUsed >= TRUST_LIMIT)
                                TextButton({ model.loadTrustUsage { usage = it } }, enabled = !state.blocking) {
                                    Text(stringResource(R.string.manage_seen))
                                }
                            }
                        }
                        for (account in accounts) {
                            val id = account.account
                            item(id) {
                                AccountHeader(state, id, account.label,
                                    stringResource(R.string.site_nickname, signed.name(id)), account.devices.size,
                                    id in expanded) { toggle(id) }
                            }
                            if (id in expanded) {
                                item("edit-$id") {
                                    TextButton({ editing = account.devices.first() }, enabled = !state.blocking) {
                                        Text(stringResource(R.string.edit_note))
                                    }
                                }
                                items(account.devices, key = { "device-${it.ref.id}" }) { friend ->
                                    SettingsCard {
                                        val valid = signed.allowed[friend.ref.id] == friend.ref
                                        Text(when (friend.platform) {
                                            "android" -> "Android"
                                            "windows" -> "Windows"
                                            "macos" -> "macOS"
                                            "ios" -> "iOS"
                                            else -> stringResource(R.string.unknown_platform)
                                        }, style = MaterialTheme.typography.titleMedium)
                                        Detail(stringResource(if (valid) R.string.authorized else R.string.unauthorized),
                                            error = !valid)
                                        CopyValue(stringResource(R.string.device_id), friend.ref.id)
                                        CopyValue(stringResource(R.string.device_fingerprint), friend.ref.fingerprint)
                                        TextButton({ removing = friend }, enabled = !state.blocking) {
                                            Text(stringResource(R.string.remove_trust), color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    editing?.let { friend ->
        var text by remember(friend) { mutableStateOf(friend.label) }
        val next = text.trim()
        val valid = Friend.validLabel(next)
        val focus = remember(friend) { FocusRequester() }
        val known = signed.friends.known(friend.ref) == friend
        Decision(stringResource(R.string.edit_note), stringResource(R.string.save), { editing = null }, {
            editing = null
            model.editFriend(friend, next)
        }, enabled = known && !state.blocking && valid && next != friend.label) {
            Text(stringResource(R.string.site_nickname, signed.name(friend.ref.account)))
            Detail(stringResource(R.string.note_sync))
            LaunchedEffect(friend) { focus.requestFocus() }
            OutlinedTextField(text, { if (it.length <= NOTE_DRAFT_LIMIT) text = it }, Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(stringResource(R.string.private_label)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                isError = text.isNotEmpty() && !valid, supportingText = { Text(stringResource(R.string.label_help)) })
            if (!known) ErrorNote("TRUST_CHANGED")
        }
    }
    removing?.let { friend ->
        val known = signed.friends.known(friend.ref) == friend
        Decision(stringResource(R.string.remove_trust), stringResource(R.string.remove_trust), { removing = null }, {
            removing = null
            model.editFriend(friend, null)
        }, enabled = known && !state.blocking, danger = true) {
            Text(friend.label)
            Text(stringResource(R.string.remove_effect))
            IdentityDetails(friend.ref)
            if (!known) ErrorNote("TRUST_CHANGED")
        }
    }
}

@Composable
private fun BlockedDevice.reasons() = listOfNotNull(
    if (banned) stringResource(R.string.banned) else null,
    if (revoked) stringResource(R.string.revoked) else null,
)

@Composable
private fun AccountHeader(state: MainState, id: String, title: String, subtitle: String, devices: Int,
                          expanded: Boolean, toggle: () -> Unit) {
    val description = stringResource(if (expanded) R.string.settings_expanded else R.string.settings_collapsed)
    Surface(toggle, Modifier.fillMaxWidth().semantics { stateDescription = description },
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            UserAvatar(state, id)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Detail(subtitle)
                Detail(stringResource(R.string.friend_devices, devices, id.take(12)))
            }
            Glyph(R.drawable.ic_expand_more, Modifier.rotate(if (expanded) 180f else 0f))
        }
    }
}

@Composable
internal fun ManageSeen(
    state: MainState, usage: TrustUsage, reviewSelection: (Long, List<SeenDevice>, (ForgetPreview) -> Unit) -> Unit,
    forget: (ForgetPreview) -> Unit, close: () -> Unit,
) {
    val signed = state.signed ?: return
    var selected by remember(usage) { mutableStateOf(emptySet<SeenDevice>()) }
    var preview by remember(usage) { mutableStateOf<ForgetPreview?>(null) }
    val review = preview
    val stale = signed.friends.version != usage.version || state.failure?.code == "TRUST_CHANGED"
    LaunchedEffect(stale) {
        if (stale) {
            selected = emptySet()
            preview = null
        }
    }
    val enabled = !state.blocking && !stale
    fun back() { if (review == null || stale) close() else preview = null }
    BackHandler(onBack = ::back)
    FormPane {
        Scaffold(topBar = { ScreenBar(stringResource(R.string.manage_seen), ::back) },
            bottomBar = {
                if (usage.devices.isNotEmpty() && !stale) Surface {
                    WideButton(stringResource(if (review == null) R.string.review_seen else R.string.confirm_forget,
                        selected.size), R.drawable.ic_fingerprint, enabled = enabled && selected.isNotEmpty(), danger = review != null,
                        modifier = Modifier.padding(16.dp)) {
                        if (review == null) reviewSelection(usage.version, selected.toList()) { preview = it }
                        else {
                            close()
                            forget(review)
                        }
                    }
                }
            }) { inner ->
            key(review) {
                LazyColumn(Modifier.padding(inner).consumeWindowInsets(inner).fillMaxSize(),
                    contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { Text(stringResource(R.string.trust_usage, if (stale) signed.trustUsed else usage.used, TRUST_LIMIT)) }
                    when {
                        stale -> item { ErrorNote("TRUST_CHANGED") }
                        usage.devices.isEmpty() -> item { Detail(stringResource(R.string.no_seen)) }
                        review == null -> {
                            item { Detail(stringResource(R.string.select_seen)) }
                            items(usage.devices, key = { it.id }) { row ->
                                val checked = row in selected
                                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                    Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Checkbox) {
                                        selected = if (it) selected + row else selected - row
                                    }.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Checkbox(checked, null, enabled = enabled)
                                        Column {
                                            Text(signed.name(row.account), style = MaterialTheme.typography.titleMedium)
                                            Detail(stringResource(R.string.seen_device, row.id.take(16)))
                                            Detail(stringResource(R.string.fingerprint_prefix, row.fingerprint.take(24)))
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            item {
                                Text(stringResource(R.string.released_bytes, review.released),
                                    style = MaterialTheme.typography.titleMedium)
                                Text(stringResource(R.string.forget_effect))
                                if (review.lostRoots.isNotEmpty()) Notice(stringResource(R.string.forget_root,
                                    review.lostRoots.size))
                            }
                            items(review.selected, key = { it.id }) { row ->
                                SettingsCard {
                                    Text(signed.name(row.account), style = MaterialTheme.typography.titleMedium)
                                    if (row.account in review.lostRoots) Detail(stringResource(R.string.root_lost), error = true)
                                    CopyValue(stringResource(R.string.account_id), row.account)
                                    CopyValue(stringResource(R.string.device_id), row.id)
                                    CopyValue(stringResource(R.string.device_fingerprint), row.fingerprint)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
