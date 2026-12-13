@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

private enum class FriendAction { Add, MyCode, Inspect, Remove, Edit, Invite }

internal val friendLabelKeyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done)

@Composable
internal fun Friends(activity: ComponentActivity, state: MainState, model: MainViewModel,
                     call: CallState = CallState(), resumeVerification: () -> Unit = {}) {
    val signed = state.signed ?: return
    val site = state.site ?: return
    LogScreen(LogEvent.friends)
    var search by remember { mutableStateOf("") }
    var panel by remember { mutableStateOf<FriendAction?>(null) }
    var selected by remember { mutableStateOf<Friend?>(null) }
    var candidate by remember { mutableStateOf<Profile?>(null) }
    var invitation by remember { mutableStateOf<Invitation?>(null) }
    var room by remember { mutableStateOf<RoomVerification?>(null) }
    val dismiss = { panel = null; selected = null; candidate = null; invitation = null; room = null }
    val targets = call.targets
    val comparison = state.comparison
    val ongoing = comparison?.room
    val options = remember(targets, signed.lobby.invitations) { VerificationOptions(targets, signed.lobby.invitations) }
    val directory = remember(signed.profiles, search) { signed.directory(search) }
    val list = remember(signed.friends, signed.profiles, search) {
        val q = DirectorySearch(search)
        signed.friends.entries.filter { friend ->
            q.label(friend.label) || q.label(signed.name(friend.ref.account)) || q.identifier(friend.ref.account) ||
                q.identifier(friend.ref.id) || q.identifier(friend.ref.fingerprint)
        }.sortedBy { it.label.lowercase() }
    }
    val position = rememberLazyListState()
    LaunchedEffect(ongoing) { if (ongoing != null) position.requestScrollToItem(0) }
    val (verified, unavailable) = remember(list, signed.allowed) { list.partition(signed::trusted) }
    FormPane {
        Scaffold(topBar = { ScreenBar(stringResource(R.string.friends_tab), actions = {
            IconButton({ panel = FriendAction.MyCode }) { Glyph(R.drawable.ic_qr, label = stringResource(R.string.my_friend_qr)) }
            IconButton({ panel = FriendAction.Add }, enabled = !state.blocking) { Glyph(R.drawable.ic_person_add, label = stringResource(R.string.add_friend)) }
        }) }) { inner ->
            Box(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner).imePadding(), contentAlignment = Alignment.TopCenter) {
                LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxWidth(), state = position, contentPadding = PaddingValues(18.dp, 8.dp, 18.dp, 26.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.maintenance.active) item("maintenance") { MaintenanceNotice(state.maintenance) }
                    if (ongoing != null) {
                        item("room-verification") { SectionHeading(stringResource(R.string.room_pending)) }
                        item("ongoing-${comparison.id}") {
                            SettingsCard {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    UserAvatar(state, ongoing.peer.account)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(signed.name(ongoing.peer.account), style = MaterialTheme.typography.titleMedium)
                                        Detail(stringResource(R.string.fingerprint_prefix, ongoing.peer.fingerprint.take(12)))
                                    }
                                }
                                OngoingVerification(comparison, call, resumeVerification) { model.cancelComparison(comparison.id) }
                            }
                        }
                    }
                    if (ongoing == null && options.incoming.isNotEmpty()) {
                        item("inbox") { SectionHeading(stringResource(R.string.invitations)) }
                        items(options.incoming, key = { "invite-${it.first.id}" }) { (invite, target) ->
                            PersonRow(state, invite.account, signed.name(invite.account),
                                stringResource(R.string.invitation_summary, invite.fingerprint.take(12), invite.id.take(12)) +
                                    if (target == null) "" else "\n" + stringResource(R.string.room_pending), featured = true,
                                enabled = !state.blocking) {
                                invitation = invite
                                room = target
                                panel = FriendAction.Invite
                            }
                        }
                    }
                    if (ongoing == null && options.outgoing.isNotEmpty()) {
                        item("room-verification") { SectionHeading(stringResource(R.string.room_pending)) }
                        items(options.outgoing, key = { "room-${it.peerEntry}" }) { target ->
                            PersonRow(state, target.peer.account, signed.name(target.peer.account),
                                stringResource(R.string.fingerprint_prefix, target.peer.fingerprint.take(12)),
                                featured = true, enabled = !state.blocking) {
                                room = target
                                panel = FriendAction.Invite
                            }
                        }
                    }
                    if (signed.friends.entries.isNotEmpty() || signed.profiles.size > 1 || search.isNotEmpty()) item("search") {
                        SearchField(search, stringResource(R.string.find_friend)) { search = it }
                    }
                    if (list.isEmpty() && directory.isEmpty()) item("empty") {
                        if (search.isNotBlank()) EmptyState(R.drawable.ic_search, stringResource(R.string.no_match), stringResource(R.string.change_search))
                        else {
                            EmptyState(R.drawable.ic_group_outlined, stringResource(R.string.no_friends), stringResource(R.string.trust_explanation))
                            WideButton(stringResource(R.string.add_friend), R.drawable.ic_person_add, !state.blocking) { panel = FriendAction.Add }
                        }
                    }
                    for ((title, devices) in listOf(R.string.verified_devices to verified, R.string.unavailable_devices to unavailable)) {
                        if (devices.isEmpty()) continue
                        item("heading-$title") {
                            SectionHeading(stringResource(title), Modifier.padding(top = 10.dp), devices.size.toString())
                        }
                        items(devices, key = { "friend-${it.ref.id}" }) { friend ->
                            PersonRow(state, friend.ref.account, friend.label, signed.name(friend.ref.account) + " · " +
                                stringResource(R.string.fingerprint_prefix, friend.ref.fingerprint.take(12)),
                                warning = title == R.string.unavailable_devices) { selected = friend; panel = FriendAction.Inspect }
                        }
                    }
                    if (directory.isNotEmpty()) {
                        item("directory") {
                            SectionHeading(stringResource(R.string.from_directory), Modifier.padding(top = 12.dp), directory.size.toString())
                            Detail(stringResource(R.string.directory_warning), Modifier.padding(top = 6.dp))
                        }
                        items(directory, key = { "directory-${it.id}" }) { profile ->
                            PersonRow(state, profile.id, profile.name, stringResource(R.string.account_prefix, profile.id.take(12)),
                                enabled = !state.blocking) {
                                candidate = profile
                                panel = FriendAction.Invite
                            }
                        }
                    }
                }
            }
        }
    }
    when (panel) {
        FriendAction.MyCode -> ReadOnlyDialog(stringResource(R.string.my_friend_qr), dismiss, R.drawable.ic_qr) {
            Detail(stringResource(R.string.verify_only))
            if (options.incoming.isEmpty()) Detail(stringResource(R.string.friend_qr_next))
            else FilledTonalButton({
                position.requestScrollToItem(0)
                dismiss()
            }, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(stringResource(R.string.invitation_count, options.incoming.size))
            }
            ShowQr(signed.ref.code(site), QrPurpose.Friend)
            CopyValue(stringResource(R.string.device_fingerprint), signed.ref.fingerprint)
        }
        FriendAction.Add -> if (comparison != null || state.conflict != null) {
            LaunchedEffect(Unit) { dismiss() }
        } else AddFriend(activity, state, model, dismiss) {
            candidate = it
            panel = FriendAction.Invite
        }
        FriendAction.Invite -> {
            val incoming = invitation
            val request = room
            val id = incoming?.account ?: request?.peer?.account ?: candidate?.id ?: return
            val currentTarget = (request == null || request in targets) &&
                (incoming == null || incoming in signed.lobby.invitations) &&
                (candidate == null || signed.profiles.containsKey(id))
            ChirpDialog(dismiss, { Text(if (incoming == null) stringResource(R.string.start_comparison) else stringResource(R.string.invitation_title)) }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(signed.name(id), style = MaterialTheme.typography.titleLarge)
                    Detail(if (incoming == null) stringResource(R.string.directory_warning) else stringResource(R.string.invitation_help))
                    if (!currentTarget) ErrorNote("VERIFICATION_ENDED")
                    if (request != null) Detail(stringResource(R.string.save_both))
                    CopyValue(stringResource(R.string.account_id), id)
                    if (incoming != null) {
                        CopyValue(stringResource(R.string.invitation_id), incoming.id)
                        CopyValue(stringResource(R.string.device_id), incoming.device)
                        CopyValue(stringResource(R.string.device_fingerprint), incoming.fingerprint)
                    } else if (request != null) {
                        CopyValue(stringResource(R.string.device_id), request.peer.id)
                        CopyValue(stringResource(R.string.device_fingerprint), request.peer.fingerprint)
                    }
                }
            }, confirmButton = {
                Button({
                    dismiss()
                    if (incoming == null) model.openFriend(request?.target ?: PeerTarget(id), request) else model.accept(incoming, request)
                }, enabled = !state.blocking && currentTarget) {
                    Text(if (incoming == null) stringResource(R.string.start_comparison) else stringResource(R.string.accept))
                }
            }, dismissButton = {
                if (incoming != null) TextButton({ dismiss(); model.decline(incoming, request) }, enabled = currentTarget && !state.blocking) { Text(stringResource(R.string.decline)) }
                else TextButton(dismiss) { Text(stringResource(R.string.cancel)) }
            }, icon = R.drawable.ic_person_add)
        }
        FriendAction.Inspect, FriendAction.Edit, FriendAction.Remove -> {
            val friend = selected ?: return
            val known = friend in signed.friends.entries
            LaunchedEffect(known, state.idle) { if (!known && state.idle) dismiss() }
            val currentPanel = panel
            var text by remember(friend, currentPanel) { mutableStateOf(friend.label) }
            if (currentPanel == FriendAction.Inspect) {
                ReadOnlyDialog(friend.label, dismiss) {
                    Text(signed.name(friend.ref.account))
                    Detail(if (signed.trusted(friend)) stringResource(R.string.trusted_only_here) else stringResource(R.string.no_longer_authorized))
                    IdentityDetails(friend.ref)
                    Actions {
                        TextButton({ panel = FriendAction.Remove }, enabled = known && !state.blocking) {
                            Text(stringResource(R.string.remove_trust), color = MaterialTheme.colorScheme.error)
                        }
                        FilledTonalButton({ panel = FriendAction.Edit }, enabled = known && !state.blocking) { Text(stringResource(R.string.edit_note)) }
                    }
                }
            } else {
                val remove = currentPanel == FriendAction.Remove
                Decision(if (remove) stringResource(R.string.remove_trust) else stringResource(R.string.edit_note), if (remove) stringResource(R.string.discard) else stringResource(R.string.save),
                    { panel = FriendAction.Inspect }, {
                        model.editFriend(friend, if (remove) null else text.trim())
                    }, known && !state.blocking && (remove || text.trim() != friend.label && Friend.validLabel(text.trim())), danger = remove) {
                    if (remove) {
                        Text(stringResource(R.string.remove_effect))
                        CopyValue(stringResource(R.string.device_fingerprint), friend.ref.fingerprint)
                    } else {
                        val editor = remember { FocusRequester() }
                        LaunchedEffect(friend) { editor.requestFocus() }
                        OutlinedTextField(text, { if (it.length <= NOTE_DRAFT_LIMIT) text = it },
                            Modifier.fillMaxWidth().focusRequester(editor),
                            label = { Text(stringResource(R.string.private_label)) }, singleLine = true,
                            keyboardOptions = friendLabelKeyboardOptions,
                            isError = text.isNotBlank() && !Friend.validLabel(text.trim()), supportingText = { Text(stringResource(R.string.label_help)) })
                    }
                }
            }
        }
        null -> Unit
    }
}

private fun SignedIn.directory(search: String): List<Profile> {
    val query = DirectorySearch(search)
    return profiles.values.filter { it.id != ref.account &&
        (query.label(it.name) || query.identifier(it.id)) }.sortedBy { it.name.lowercase() }
}

@Composable
private fun AddFriend(
    activity: ComponentActivity, state: MainState, model: MainViewModel, close: () -> Unit, invite: (Profile) -> Unit,
) {
    val signed = state.signed ?: return
    var filter by remember { mutableStateOf("") }
    var raw by remember { mutableStateOf("") }
    val candidates = remember(filter, signed.profiles) { signed.directory(filter) }
    ReadOnlyDialog(stringResource(R.string.add_friend), close, R.drawable.ic_person_add) {
        Note(R.drawable.ic_fingerprint, stringResource(R.string.verify_only))
        ScanButtons(activity, stringResource(R.string.scan_friend), !state.blocking, model::friendCode, checkingOnWake = state.checkingOnWake)
        FieldsWithActions(12.dp) {
            OutlinedTextField(raw, { if (it.length <= 4096) raw = it }, Modifier.fillMaxWidth(),
                keyboardOptions = codeKeyboardOptions, maxLines = 3, label = { Text(stringResource(R.string.paste_friend)) })
            if (raw.isNotBlank()) Button({ model.friendCode(raw) }, enabled = !state.blocking) {
                Text(stringResource(R.string.start_comparison))
            }
        }
        HorizontalDivider()
        SectionHeading(stringResource(R.string.from_directory))
        // Keep one result with the focused search field. The remaining results scroll normally.
        var limit by remember(filter) { mutableIntStateOf(20) }
        val result: @Composable (Profile) -> Unit = { row ->
            PersonRow(state, row.id, row.name, stringResource(R.string.account_prefix, row.id.take(12))) { invite(row) }
        }
        FieldsWithActions(12.dp) {
            SearchField(filter, stringResource(R.string.search_member)) { filter = it }
            if (candidates.isEmpty()) Detail(stringResource(R.string.no_match)) else result(candidates.first())
        }
        for (i in 1 until minOf(limit, candidates.size)) result(candidates[i])
        if (limit < candidates.size) TextButton({ limit += 20 }) { Text(stringResource(R.string.more_results)) }
    }
}

@Composable
internal fun SearchField(value: String, hint: String, change: (String) -> Unit) {
    val clear = androidx.compose.ui.graphics.Color.Transparent
    val palette = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    TextField(value, { if (it.length <= 256) change(it) }, Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        shape = RoundedCornerShape(28.dp), label = { Text(hint) },
        colors = TextFieldDefaults.colors(unfocusedContainerColor = palette.surfaceContainerHigh,
            focusedContainerColor = palette.secondaryContainer, unfocusedIndicatorColor = clear, focusedIndicatorColor = clear),
        leadingIcon = { Glyph(R.drawable.ic_search) },
        trailingIcon = { if (value.isNotEmpty()) IconButton({ change("") }) { Glyph(R.drawable.ic_close, label = stringResource(R.string.clear_search)) } })
}

@Composable
internal fun PersonRow(
    state: MainState, account: String, title: String, supporting: String, featured: Boolean = false, warning: Boolean = false,
    enabled: Boolean = true, open: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(open, Modifier.fillMaxWidth(), enabled = enabled, shape = MaterialTheme.shapes.large,
        color = if (featured) colors.primaryContainer else colors.surfaceContainerLow) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            UserAvatar(state, account)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (featured) Text(supporting, style = MaterialTheme.typography.bodyMedium)
                else Detail(supporting, error = warning)
            }
            if (enabled) Glyph(R.drawable.ic_chevron)
        }
    }
}
