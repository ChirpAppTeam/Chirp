@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.icu.text.ListFormatter
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

/** The directory and the ongoing call bar open the same screen, even during admission. */
internal val CallState.returnLabel: Int get() = when {
    phase == CallPhase.Leaving -> phaseLabel
    !chatVisible -> R.string.entry_joining
    else -> R.string.return_to_call
}

@Composable
internal fun Rooms(
    state: MainState, call: CallState, model: MainViewModel,
    selection: MutableState<String?> = remember { mutableStateOf(null) },
    manage: (() -> Unit)? = null, returnToCall: () -> Unit,
) {
    val user = state.signed ?: return
    val rooms = user.lobby.rooms
    LogScreen(LogEvent.rooms)
    var id by selection
    fun select(value: String?) {
        if (id != value) model.roomSelection(state.sessionId, value)
        id = value
    }
    val activeID = call.room?.id
    val ordered = remember(rooms, activeID) {
        val featured = rooms.firstOrNull { it.id == activeID } ?: rooms.firstOrNull { it.isDefault }
        if (featured == null || featured == rooms.firstOrNull()) rooms
        else listOf(featured) + rooms.filterNot { it.id == featured.id }
    }
    val selected = rooms.firstOrNull { it.id == id }
    var lastSelected by remember(state.sessionId) { mutableStateOf<LobbyRoom?>(null) }
    SideEffect { if (selected != null) lastSelected = selected }
    LaunchedEffect(selected, id) {
        if (selected == null) {
            select(null)
            kotlinx.coroutines.delay(320)
            lastSelected = null
        }
    }
    val listState = rememberLazyListState()
    val clear = { select(null) }
    BackHandler(id != null, clear)
    AdaptivePair(showDetail = selected != null, leading = { split ->
        val bottomPad = floatingBottomPadding(24.dp)
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
            topBar = {
                ScreenBar(
                    stringResource(R.string.rooms_tab),
                    subtitle = state.site?.authority,
                    largeTitle = true,
                    actions = {
                        if (rooms.isNotEmpty()) {
                            StatusPill(pluralStringResource(R.plurals.room_count, rooms.size, rooms.size), ChirpTone.Neutral)
                        }
                        TextButton(
                            onClick = model::refreshRooms,
                            enabled = !state.blocking,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Glyph(R.drawable.ic_refresh, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.refresh))
                        }
                    },
                )
            },
        ) { padding ->
            val featuredRoom = ordered.firstOrNull()
            val moreRooms = remember(ordered) { ordered.drop(1) }
            LazyColumn(
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                state = listState,
                contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, bottomPad),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (state.maintenance.active) item("maintenance") { MaintenanceNotice(state.maintenance) }
                if (rooms.isEmpty()) item("empty") {
                    val create = manage?.takeIf { user.admin }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState(
                            R.drawable.ic_waveform,
                            stringResource(R.string.rooms_empty),
                            stringResource(if (create != null) R.string.rooms_empty_admin else R.string.rooms_empty_member),
                            gull = GullPose.Friends,
                        )
                        if (create != null) Button(create, shape = RoundedCornerShape(14.dp)) {
                            Text(stringResource(R.string.manage_rooms))
                        }
                    }
                }
                if (featuredRoom != null) item(key = "room_${featuredRoom.id}") {
                    val active = activeID == featuredRoom.id
                    FeaturedRoomCard(
                        room = featuredRoom,
                        state = state,
                        returnLabel = if (active) call.returnLabel else null,
                        selected = split && featuredRoom == selected,
                    ) {
                        if (active) { clear(); returnToCall() } else select(featuredRoom.id)
                    }
                }
                if (moreRooms.isNotEmpty()) item(key = "more_rooms") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SettingsGroup(title = stringResource(R.string.more_rooms)) {
                            moreRooms.forEachIndexed { index, room ->
                                if (index != 0) SettingsDivider(inset = 78.dp)
                                val active = activeID == room.id
                                CompactRoomRow(
                                    room = room,
                                    state = state,
                                    returnLabel = if (active) call.returnLabel else null,
                                    selected = split && room == selected,
                                ) {
                                    if (active) { clear(); returnToCall() } else select(room.id)
                                }
                            }
                        }
                    }
                }
            }
        }
    }, detail = { split ->
        if (!split) {
            val current = selected ?: lastSelected
            if (current != null) key(current.id) {
                RoomDetail(current, state, call, model, clear) {
                    clear()
                    returnToCall()
                }
            }
        } else {
            AnimatedContent(
                targetState = selected,
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                label = "Room detail",
            ) { current ->
                if (current == null) Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                    EmptyState(
                        R.drawable.ic_waveform,
                        stringResource(R.string.select_room),
                        stringResource(R.string.room_preview_hint),
                        gull = GullPose.Friends,
                    )
                } else key(current.id) {
                    RoomDetail(current, state, call, model, clear) {
                        clear()
                        returnToCall()
                    }
                }
            }
        }
    })
}

@Composable
private fun RoomCover(
    room: LobbyRoom,
    status: String,
    active: Boolean = false,
    preview: Boolean = false,
    titleBelow: Boolean = false,
) {
    val palette = LocalChirpPalette.current
    val access = stringResource(if (room.passwordRequired) R.string.password_present else R.string.no_password)
    val label = if (room.isDefault) stringResource(R.string.default_room_label) + " · " + access else access
    CoastalRoomBanner(
        scene = coastSceneFor(room.id),
        minHeight = if (preview) 164.dp else 152.dp,
    ) {
        Surface(
            shape = CircleShape,
            color = palette.glassOverlay,
            contentColor = Color.White,
            border = BorderStroke(0.5.dp, palette.glassRim),
        ) {
            Row(
                Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Glyph(if (room.passwordRequired) R.drawable.ic_lock else R.drawable.ic_waveform, Modifier.size(13.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (!titleBelow) {
            Text(
                room.title(),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Glyph(if (active) R.drawable.ic_waveform else R.drawable.ic_group_outlined, Modifier.size(15.dp),
                tint = Color.White.copy(alpha = .92f))
            Text(
                status,
                Modifier.weight(1f, fill = false),
                style = if (titleBelow) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
                color = Color.White.copy(alpha = .95f),
            )
            if (!preview) Glyph(R.drawable.ic_chevron, Modifier.size(15.dp), tint = Color.White.copy(alpha = .85f))
        }
    }
}

/** Keep the entire name selectable without stretching the banner to the height of a long title. */
@Composable
private fun RoomPreviewCover(room: LobbyRoom) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val title = room.title()
        val style = MaterialTheme.typography.headlineSmall
        val textWidth = with(LocalDensity.current) { (maxWidth * .64f - 28.dp).roundToPx() }
        val titleBelow = rememberTextMeasurer().measure(
            title,
            style,
            maxLines = 2,
            constraints = Constraints(maxWidth = textWidth.coerceAtLeast(1)),
        ).hasVisualOverflow
        val coverShape = RoundedCornerShape(24.dp)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.chirpShadow(coverShape, elevation = 4.dp).clip(coverShape)) {
                RoomCover(
                    room,
                    stringResource(R.string.people_waiting, room.members.size, room.waiting),
                    preview = true,
                    titleBelow = titleBelow,
                )
            }
            if (titleBelow) Text(title, Modifier.semantics { heading() }, style = style)
        }
    }
}

@Composable
private fun FeaturedRoomCard(
    room: LobbyRoom,
    state: MainState,
    returnLabel: Int?,
    selected: Boolean,
    open: () -> Unit,
) {
    val active = returnLabel != null
    val colors = MaterialTheme.colorScheme
    val tones = LocalChirpTones.current
    val palette = LocalChirpPalette.current
    val shape = RoundedCornerShape(24.dp)
    val container = when {
        active -> lerp(colors.surfaceContainerLow, tones.mint.container, if (palette.dark) .46f else .52f)
        selected -> lerp(colors.surfaceContainerLow, colors.primaryContainer, .65f)
        else -> colors.surfaceContainerLow
    }
    val border = when {
        active -> BorderStroke(1.5.dp, tones.mint.ink)
        selected -> BorderStroke(1.5.dp, colors.primary)
        else -> palette.cardBorder
    }
    val status = when {
        returnLabel != null -> stringResource(returnLabel)
        room.hasPlace -> stringResource(R.string.place_reserved)
        room.full -> stringResource(R.string.room_full)
        room.occupied == 0 -> stringResource(R.string.empty_room_title)
        else -> pluralStringResource(R.plurals.open_seats, 10 - room.occupied, 10 - room.occupied)
    }
    val hasFooter = room.description.isNotBlank() || room.occupied > 0 || (room.full && (active || room.hasPlace))
    Surface(
        onClick = open,
        modifier = Modifier
            .fillMaxWidth()
            .chirpShadow(shape, elevation = if (palette.dark) 0.dp else 4.dp)
            .semantics { this.selected = selected },
        color = container,
        shape = shape,
        border = border,
    ) {
        Column {
            RoomCover(room, status, active = active)
            if (hasFooter) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (room.description.isNotBlank()) Text(
                        room.description,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                    if (room.full && (active || room.hasPlace)) Detail(stringResource(R.string.room_full))
                    if (room.members.isNotEmpty()) {
                        val people = room.members
                        val locale = LocalConfiguration.current.locales[0]
                        val names = remember(people, locale) { ListFormatter.getInstance(locale).format(people.map { it.name }) }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AvatarStack(
                                people.map { it.account to it.name },
                                state.signed?.profiles.orEmpty(),
                                state.images?.let { it::forDisplay },
                                container,
                            )
                            Text(names, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (room.waiting > 0) Detail(stringResource(R.string.people_waiting, room.members.size, room.waiting))
                }
            }
        }
    }
}

@Composable
private fun CompactRoomRow(
    room: LobbyRoom,
    state: MainState,
    returnLabel: Int?,
    selected: Boolean,
    open: () -> Unit,
) {
    val active = returnLabel != null
    val colors = MaterialTheme.colorScheme
    val tones = LocalChirpTones.current
    val palette = LocalChirpPalette.current
    val rowBg = when {
        active -> lerp(colors.surfaceContainerLow, tones.mint.container, if (palette.dark) .42f else .46f)
        selected -> lerp(colors.surfaceContainerLow, colors.primaryContainer, .55f)
        else -> Color.Transparent
    }
    val cutout = if (rowBg == Color.Transparent) colors.surfaceContainerLow else rowBg
    val locale = LocalConfiguration.current.locales[0]
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowBg)
            .clickable(role = Role.Button, onClick = open)
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RoomThumbnail(coastSceneFor(room.id), size = 50.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    room.title(),
                    Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (room.passwordRequired) {
                    Glyph(R.drawable.ic_lock, Modifier.size(14.dp), tint = tones.amber.ink)
                }
                if (room.isDefault) {
                    StatusPill(stringResource(R.string.default_room_label), ChirpTone.Neutral)
                }
            }
            when {
                room.members.isNotEmpty() -> {
                    val people = room.members
                    val names = remember(people, locale) { ListFormatter.getInstance(locale).format(people.map { it.name }) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AvatarStack(
                            people.map { it.account to it.name },
                            state.signed?.profiles.orEmpty(),
                            state.images?.let { it::forDisplay },
                            cutout,
                        )
                        Text(
                            names,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                room.description.isNotBlank() -> Text(
                    room.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                else -> Text(
                    stringResource(R.string.empty_room_title),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant.copy(alpha = .75f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (room.full && (active || room.hasPlace)) {
                Text(
                    stringResource(R.string.room_full),
                    style = MaterialTheme.typography.labelSmall,
                    color = tones.amber.ink,
                )
            }
            if (room.waiting > 0) {
                Text(
                    stringResource(R.string.people_waiting, room.members.size, room.waiting),
                    style = MaterialTheme.typography.labelSmall,
                    color = tones.amber.ink,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                returnLabel != null -> StatusPill(stringResource(returnLabel), ChirpTone.Mint)
                room.hasPlace -> StatusPill(stringResource(R.string.place_reserved), ChirpTone.Mint)
                room.full -> StatusPill(stringResource(R.string.room_full), ChirpTone.Amber)
                room.occupied > 0 -> StatusPill("${room.occupied}/10", ChirpTone.Blue)
            }
            Glyph(R.drawable.ic_chevron, Modifier.size(16.dp), tint = colors.onSurfaceVariant.copy(alpha = .5f))
        }
    }
}

@Composable
internal fun RoomOccupancy(room: LobbyRoom, showDetails: Boolean = true) {
    val tones = LocalChirpTones.current
    SectionHeading(
        stringResource(R.string.seats, room.occupied),
        trailing = if (room.full) stringResource(R.string.room_full) else null,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(10) { index ->
            val fill = when {
                index < room.members.size -> tones.mint.ink
                index < room.occupied -> tones.amber.ink
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            }
            Box(Modifier.weight(1f).height(6.dp).background(fill, CircleShape))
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
    val destination = room.title()
    // Entering the password scrolls the illustrated cover out of view. Keep the
    // destination distinct from the ongoing call shown just above the keyboard.
    SettingsPage(stringResource(R.string.room_details), close,
        subtitle = if (acceptsPassword && WindowInsets.isImeVisible) destination else null) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                RoomPreviewCover(room)
                if (room.description.isNotBlank()) Detail(room.description)
            }
        }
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
                        if (room.hasPlace) StatusPill(stringResource(R.string.place_reserved), ChirpTone.Mint, icon = R.drawable.ic_check)
                        else if (room.full && !state.maintenance.active)
                            Note(R.drawable.ic_group_outlined, stringResource(R.string.room_full_help))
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
                if (index != 0) SettingsDivider(inset = 68.dp)
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    UserAvatar(state, person.account, size = 40)
                    Text(person.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (room.members.isEmpty()) SettingsCard(title = stringResource(R.string.room_members)) {
            Column(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GullIllustration(GullPose.Friends, size = 100.dp)
                Text(stringResource(R.string.empty_room_title), style = MaterialTheme.typography.titleSmall)
                if (available && room.waiting == 0) {
                    Text(
                        stringResource(R.string.empty_room_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SwitchPrompt(next: RoomSwitch, state: MainState, call: CallState, model: MainViewModel) {
    val lobby = state.signed?.lobby
    val source = next.source.takeIf { it.room == call.room?.id && it.entry == call.entryID && call.canSwitchRooms }
    val reason = if (lobby == null) "GROUP_STATE_CHANGED" else next.invalidReason(source, lobby)
    Decision(stringResource(R.string.switch_confirm), stringResource(R.string.join_room), { model.cancelSwitch(next) }, { model.confirmSwitch(next) },
        enabled = reason == null && state.idle, danger = true, icon = R.drawable.ic_swap_rooms) {
        val original = lobby?.rooms?.singleOrNull { it.id == next.source.room } ?: call.room
        if (original != null) Text(stringResource(R.string.switch_source, original.title()))
        Text(stringResource(R.string.switch_target, next.target.title()), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.leave_effect))
        Text(stringResource(R.string.switch_effects))
        Text(stringResource(R.string.join_microphone))
        if (reason != null) ErrorNote(reason)
    }
}
