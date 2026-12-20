@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.icu.text.ListFormatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

internal class RoomBrowser {
    val filter = mutableStateOf("")
    val category = mutableStateOf(RoomFilter.All)
    val selected = mutableStateOf<String?>(null)
}

/** The directory and the ongoing call bar open the same screen, even during admission. */
internal val CallState.returnLabel: Int get() = when {
    phase == CallPhase.Leaving -> phaseLabel
    !chatVisible -> R.string.entry_joining
    else -> R.string.back_to_room
}

@Composable
internal fun Rooms(state: MainState, call: CallState, model: MainViewModel, browser: RoomBrowser = remember { RoomBrowser() },
                   manage: (() -> Unit)? = null, returnToCall: () -> Unit) {
    val user = state.signed ?: return
    val rooms = user.lobby.rooms
    LogScreen(LogEvent.rooms)
    var filter by browser.filter
    var id by browser.selected
    var category by browser.category
    fun select(value: String?) {
        if (id != value) model.roomSelection(state.sessionId, value)
        id = value
    }
    val query = remember(filter) { DirectorySearch(filter) }
    val defaultName = stringResource(R.string.default_room)
    val activeID = call.room?.id
    val matches = remember(rooms, query, defaultName, category) { query.rooms(rooms, defaultName, category) }
    val featured = if (query.text.isBlank()) {
        matches.firstOrNull { it.id == activeID } ?: matches.firstOrNull { it.isDefault } ?: matches.firstOrNull()
    } else null
    val ordered = remember(matches, featured) {
        if (featured == null || featured == matches.firstOrNull()) matches else listOf(featured) + matches.filterNot { it.id == featured.id }
    }
    val selected = rooms.firstOrNull { it.id == id }
    LaunchedEffect(selected, id) { if (selected == null) select(null) }
    val clear = { select(null) }
    BackHandler(id != null, clear)
    AdaptivePair(showDetail = selected != null, leading = { split ->
        Scaffold(topBar = {
            ScreenBar(stringResource(R.string.rooms_tab), subtitle = state.site?.authority, actions = {
                Text(pluralStringResource(R.plurals.room_count, matches.size, matches.size),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(model::refreshRooms, enabled = !state.blocking) { Text(stringResource(R.string.refresh)) }
            })
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                contentPadding = PaddingValues(16.dp, 6.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (rooms.isNotEmpty()) item("search") {
                    SearchField(filter, stringResource(R.string.search_rooms)) { filter = it; clear() }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (option in RoomFilter.entries) {
                            val label = when (option) {
                                RoomFilter.All -> R.string.rooms_all
                                RoomFilter.Occupied -> R.string.rooms_occupied
                                RoomFilter.Available -> R.string.rooms_available
                                RoomFilter.Open -> R.string.no_password
                            }
                            FilterChip(selected = category == option, onClick = {
                                if (category != option) { category = option; clear() }
                            }, label = { Text(stringResource(label)) })
                        }
                    }
                }
                if (state.maintenance.active) item("maintenance") { MaintenanceNotice(state.maintenance) }
                if (user.admin) item("certificate") { CertificateNotice(user) }
                if (rooms.isEmpty()) item("empty") {
                    val create = manage?.takeIf { user.admin }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState(R.drawable.ic_waveform, stringResource(R.string.rooms_empty),
                            stringResource(if (create != null) R.string.rooms_empty_admin else R.string.rooms_empty_member))
                        if (create != null) Button(create) { Text(stringResource(R.string.manage_rooms)) }
                    }
                } else if (matches.isEmpty()) item("no-match") {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState(R.drawable.ic_search, stringResource(R.string.no_rooms), stringResource(R.string.room_filter_hint))
                        TextButton({ filter = ""; category = RoomFilter.All }) { Text(stringResource(R.string.reset_rooms)) }
                    }
                }
                items(ordered, key = { "room_${it.id}" }) { room ->
                    if (featured != null && room == ordered.getOrNull(1)) {
                        SectionHeading(stringResource(R.string.more_rooms), Modifier.padding(start = 4.dp, top = 6.dp, bottom = 12.dp))
                    }
                    val active = activeID == room.id
                    RoomTile(room, state, query, featured = room == featured,
                        returnLabel = if (active) call.returnLabel else null, selected = split && room == selected) {
                        if (active) { clear(); returnToCall() } else select(room.id)
                    }
                }
                if (matches.any { it.members.isNotEmpty() }) item("source") {
                    Note(R.drawable.ic_notice, stringResource(R.string.room_directory_info))
                }
            }
        }
    }, detail = { split ->
        if (selected == null) Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            EmptyState(R.drawable.ic_waveform, stringResource(R.string.select_room), stringResource(R.string.room_preview_hint))
        } else key(selected.id) {
            RoomDetail(selected, state, call, model, clear) {
                clear()
                returnToCall()
            }
        }
    })
}

@Composable
private fun RoomCover(room: LobbyRoom, status: String, active: Boolean = false, preview: Boolean = false,
                      titleBelow: Boolean = false) {
    val access = stringResource(if (room.passwordRequired) R.string.password_present else R.string.no_password)
    TideBanner(TidePlacement.Room) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Glyph(if (room.passwordRequired) R.drawable.ic_lock else R.drawable.ic_waveform, Modifier.size(18.dp))
            val label = if (room.isDefault) stringResource(R.string.default_room_label) + " · " + access else access
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
        if (!titleBelow) Text(room.title(), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Glyph(if (active) R.drawable.ic_waveform else R.drawable.ic_group_outlined, Modifier.size(18.dp))
            Text(status, Modifier.weight(1f, fill = false),
                style = if (titleBelow) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge)
            if (!preview) Glyph(R.drawable.ic_chevron, Modifier.size(16.dp))
        }
    }
}

/** Keep the entire name selectable without scaling the gull to the height of a long title. */
@Composable
private fun RoomPreviewCover(room: LobbyRoom) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val title = room.title()
        val style = MaterialTheme.typography.headlineSmall
        val textWidth = with(LocalDensity.current) { (maxWidth * TideTextFraction - TideTextInset).roundToPx() }
        val titleBelow = rememberTextMeasurer().measure(title, style, maxLines = 2,
            constraints = Constraints(maxWidth = textWidth.coerceAtLeast(1))).hasVisualOverflow
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.clip(MaterialTheme.shapes.extraLarge)) {
                RoomCover(room, stringResource(R.string.people_waiting, room.members.size, room.waiting),
                    preview = true, titleBelow = titleBelow)
            }
            if (titleBelow) Text(title, Modifier.semantics { heading() }, style = style)
        }
    }
}

@Composable
private fun RoomTile(room: LobbyRoom, state: MainState, query: DirectorySearch, featured: Boolean,
                     returnLabel: Int?, selected: Boolean, open: () -> Unit) {
    val active = returnLabel != null
    val palette = MaterialTheme.colorScheme
    val color = if (selected || active) palette.primaryContainer else palette.surfaceContainerLow
    val status = when {
        returnLabel != null -> stringResource(returnLabel)
        room.hasPlace -> stringResource(R.string.place_reserved)
        room.full -> stringResource(R.string.room_full)
        room.occupied == 0 -> stringResource(R.string.empty_room_title)
        else -> pluralStringResource(R.plurals.open_seats, 10 - room.occupied, 10 - room.occupied)
    }
    Surface(open, Modifier.fillMaxWidth().semantics { this.selected = selected },
        color = color, shape = if (featured) MaterialTheme.shapes.extraLarge else MaterialTheme.shapes.large,
        border = if (selected || active) BorderStroke(2.dp, palette.primary) else null) {
        Column {
            if (featured) RoomCover(room, status, active = active)
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!featured) Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(shape = CircleShape, color = if (active || selected) palette.surface else palette.primaryContainer) {
                        Glyph(if (room.passwordRequired) R.drawable.ic_lock else R.drawable.ic_waveform, Modifier.padding(10.dp),
                            label = stringResource(if (room.passwordRequired) R.string.password_present else R.string.no_password),
                            tint = palette.primary)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val type = if (room.isDefault) stringResource(R.string.default_room_label) else null
                        Text(room.title(), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(type, status).joinToString(" · "), style = MaterialTheme.typography.labelLarge,
                            color = if (room.canRequestPlace) palette.primary else palette.onSurfaceVariant)
                    }
                    Glyph(R.drawable.ic_chevron)
                }
                if (room.description.isNotBlank()) Text(room.description, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, color = palette.onSurfaceVariant)
                Detail(stringResource(R.string.room_identifier, room.id))
                if (room.full && (active || room.hasPlace)) Detail(stringResource(R.string.room_full))
                if (room.members.isNotEmpty()) {
                    val people = room.members.filter { query.label(it.name) }.ifEmpty { room.members }
                    val locale = LocalConfiguration.current.locales[0]
                    val names = remember(people, locale) { ListFormatter.getInstance(locale).format(people.map { it.name }) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AvatarStack(people.map { it.account to it.name }, state.signed?.profiles.orEmpty(),
                            state.images?.let { it::forDisplay }, color)
                        Text(names, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (room.occupied > 0) Detail(stringResource(R.string.people_waiting, room.members.size, room.waiting))
            }
        }
    }
}

@Composable
internal fun RoomOccupancy(room: LobbyRoom, showDetails: Boolean = true) {
    SectionHeading(stringResource(R.string.seats, room.occupied), trailing = if (room.full) stringResource(R.string.room_full) else null)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(10) { index ->
            val fill = when {
                index < room.members.size -> MaterialTheme.colorScheme.primary
                index < room.occupied -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            }
            Box(Modifier.weight(1f).height(8.dp).background(fill, CircleShape))
        }
    }
    if (showDetails) {
        Detail(stringResource(R.string.people_waiting, room.members.size, room.waiting))
        Note(if (room.passwordRequired) R.drawable.ic_lock else R.drawable.ic_waveform,
            if (room.passwordRequired) stringResource(R.string.password_present) else stringResource(R.string.no_password))
    }
}

@Composable
private fun RoomDetail(
    room: LobbyRoom, state: MainState, call: CallState, model: MainViewModel, close: () -> Unit, returnToCall: () -> Unit,
) {
    val own = room.id == call.room?.id
    val switching = !own && call.room != null
    val available = room.canEnter(state.maintenance, call)
    val focus = LocalFocusManager.current
    val acceptsPassword = !own && !state.maintenance.active && room.passwordRequired && room.canRequestPlace
    val password = remember(state.sessionId, room.id, room.name, acceptsPassword, call.entryID, state.ticket) { TextFieldState() }
    var rejection by remember(password) { mutableStateOf<ClientFailure?>(null) }
    val denial = state.entryDenialFor(room.id, call)
    LaunchedEffect(password, denial, state.ticket) {
        if (denial != null) {
            rejection = denial
            model.consumeEntryDenial(state.ticket)
        }
    }
    LaunchedEffect(password, rejection) {
        if (rejection != null) {
            snapshotFlow { password.text }.drop(1).first()
            rejection = null
        }
    }
    DisposableEffect(password) {
        onDispose { password.edit { replace(0, length, "") } }
    }
    val destination = stringResource(R.string.room_destination, room.title(), room.id)
    // Entering the password scrolls the illustrated cover out of view. Keep the
    // destination distinct from the ongoing call shown just above the keyboard.
    SettingsPage(stringResource(R.string.room_details), close,
        subtitle = if (acceptsPassword && WindowInsets.isImeVisible) destination else null) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RoomPreviewCover(room)
                CopyValue(stringResource(R.string.room_id), room.id, false)
                Detail(room.description.ifBlank { stringResource(R.string.room_preview_hint) })
            }
        }
        Note(R.drawable.ic_lock, stringResource(R.string.room_encryption))
        if (state.maintenance.active) MaintenanceNotice(state.maintenance)
        SettingsCard {
            RoomOccupancy(room, showDetails = false)
            when {
                own -> WideButton(stringResource(call.returnLabel), R.drawable.ic_waveform, click = returnToCall)
                // This card describes the destination. The ongoing call bar reports the source's status.
                switching && !call.canSwitchRooms -> Note(R.drawable.ic_notice, stringResource(when {
                    call.phase == CallPhase.Leaving -> R.string.switch_wait_for_release
                    call.admitted -> R.string.switch_wait_for_audio
                    else -> R.string.finish_request_first
                }))
                else -> {
                    val valid = !room.passwordRequired || RoomInput.password(password.text)
                    val ready = state.canJoin && available && valid
                    val submit = {
                        if (ready) {
                            focus.clearFocus()
                            rejection = null
                            val value = password.text.toString()
                            password.edit { replace(0, length, "") }
                            val source = call.room?.let { current -> call.entryID?.let { Admission(current.id, it) } }
                            model.enter(state.sessionId, source, room, value)
                        }
                    }
                    FieldsWithActions {
                        if (room.passwordRequired && available) {
                            val invalid = password.text.isNotEmpty() && !valid
                            PasswordField(password, R.string.room_password, enabled = !state.blocking,
                                isError = invalid || rejection != null, onDone = submit)
                            val rejected = rejection
                            if (rejected != null) {
                                Text(errorMessage(rejected), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                            } else if (invalid) Detail(stringResource(R.string.join_password_hint), error = true)
                        }
                        if (room.hasPlace) Detail(stringResource(R.string.place_reserved))
                        else if (room.full && !state.maintenance.active)
                            Note(R.drawable.ic_group_outlined, stringResource(R.string.room_full_help))
                        if (switching && available) Detail(stringResource(R.string.first_preflight))
                        if (available) Detail(stringResource(R.string.join_microphone))
                        WideButton(stringResource(R.string.join_room),
                            if (switching) R.drawable.ic_swap_rooms else R.drawable.ic_waveform,
                            enabled = ready, modifier = Modifier.semantics { stateDescription = destination }, click = submit)
                    }
                }
            }
        }
        if (room.members.isNotEmpty()) SettingsGroup(stringResource(R.string.room_members)) {
            room.members.forEachIndexed { index, person ->
                if (index != 0) SettingsDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    UserAvatar(state, person.account)
                    Column(Modifier.weight(1f)) {
                        Text(person.name, style = MaterialTheme.typography.titleMedium)
                        Detail(person.account.shortID())
                    }
                }
            }
        }
        if (room.members.isEmpty()) SettingsCard(title = stringResource(R.string.room_members)) {
            Note(R.drawable.ic_group_outlined, stringResource(R.string.empty_room_title))
            if (available && room.waiting == 0) Detail(stringResource(R.string.empty_room_hint))
        } else Note(R.drawable.ic_notice, stringResource(R.string.room_directory_info))
    }
}

@Composable
internal fun SwitchPrompt(next: RoomSwitch, state: MainState, call: CallState, model: MainViewModel) {
    val lobby = state.signed?.lobby
    val source = next.source.takeIf { it.room == call.room?.id && it.entry == call.entryID && call.canSwitchRooms }
    val reason = if (lobby == null) "GROUP_STATE_CHANGED" else next.invalidReason(source, lobby)
    Decision(stringResource(R.string.switch_confirm), stringResource(R.string.join_room), { model.cancelSwitch(next) }, { model.confirmSwitch(next) },
        enabled = reason == null && state.idle, danger = true, icon = R.drawable.ic_waveform) {
        val original = lobby?.rooms?.singleOrNull { it.id == next.source.room } ?: call.room
        Text(stringResource(R.string.switch_source, original?.title() ?: next.source.room, next.source.room))
        Text(stringResource(R.string.switch_target, next.target.title(), next.target.id), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.leave_effect))
        Text(stringResource(R.string.switch_effects))
        Text(stringResource(R.string.join_microphone))
        if (reason != null) ErrorNote(reason)
    }
}
