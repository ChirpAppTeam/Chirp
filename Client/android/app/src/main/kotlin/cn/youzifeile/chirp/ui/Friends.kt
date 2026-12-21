@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package cn.youzifeile.chirp.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*

@Composable
internal fun Friends(
    state: MainState, model: MainViewModel, inCall: Boolean = false,
    loadUsage: ((TrustUsage) -> Unit) -> Unit = model::loadTrustUsage, rooms: () -> Unit,
) {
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
    if (current != null && current.devices.isNotEmpty()) {
        ManageSeen(state, current, model::previewForget, model::forgetSeen) { usage = null }
        return
    }
    if (current != null) {
        val dialogShape = MaterialTheme.shapes.extraLarge
        val palette = LocalChirpPalette.current
        BasicAlertDialog(onDismissRequest = { usage = null }) {
            Surface(
                modifier = Modifier.chirpShadow(dialogShape, elevation = 14.dp),
                shape = dialogShape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = palette.cardBorder,
            ) {
                Column(Modifier.padding(horizontal = 22.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.manage_seen), Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        IconButton({ usage = null }) {
                            Glyph(R.drawable.ic_close, label = stringResource(R.string.close))
                        }
                    }
                    TrustSpace(current.used, current.reclaimable)
                    Note(R.drawable.ic_check, stringResource(R.string.no_seen), color = LocalChirpTones.current.mint.ink)
                }
            }
        }
    }
    fun freeSpace() = loadUsage { usage = it }
    val nearTrustLimit = signed.trustUsed >= (TRUST_LIMIT * 3L) / 4L
    val bottomPad = floatingBottomPadding(24.dp)
    FormPane {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
            topBar = {
                Column {
                    ScreenBar(stringResource(R.string.friends_tab), largeTitle = true, actions = {
                        if (!blacklist) {
                            TextButton(::freeSpace, enabled = !state.blocking) {
                                Text(stringResource(R.string.manage_seen))
                            }
                        }
                    })
                    FriendsSegmentBar(blacklist = blacklist, onSelect = { blacklist = it })
                }
            },
        ) { inner ->
            AnimatedContent(
                targetState = blacklist,
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                label = "Friends tab",
            ) { showingBlacklist ->
                LazyColumn(
                    Modifier.padding(inner).consumeWindowInsets(inner).fillMaxSize(),
                    contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, bottomPad),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (state.maintenance.active) item("maintenance") { MaintenanceNotice(state.maintenance) }
                    if (showingBlacklist) {
                        if (blocked.isNotEmpty()) item("blocked-summary") {
                            Detail(stringResource(R.string.blacklist_description, blocked.size, signed.blocked.size))
                        }
                        if (blocked.isEmpty()) item("blocked-empty") {
                            EmptyState(R.drawable.ic_group_outlined, stringResource(R.string.blacklist_empty),
                                stringResource(R.string.no_denials), gull = GullPose.Friends)
                        }
                        for ((id, rows) in blocked) {
                            item("blocked-head-$id") {
                                val reasons = rows.flatMap { it.reasons() }.distinct().joinToString(" · ")
                                AccountHeader(state, id, signed.name(id), reasons, rows.size, id in expanded, isBlocked = true) { toggle(id) }
                            }
                            if (id in expanded) items(rows, key = { "blocked-${it.ref.id}" }) { row ->
                                SettingsCard {
                                    StatusPill(row.reasons().joinToString(" · "), ChirpTone.Rose, icon = R.drawable.ic_notice)
                                    CopyValue(stringResource(R.string.device_fingerprint), row.ref.fingerprint)
                                }
                            }
                        }
                    } else {
                        if (accounts.isNotEmpty()) item("friend-summary") {
                            Detail(stringResource(R.string.friend_count, accounts.size, signed.friends.entries.size))
                        }
                        if (accounts.isEmpty()) item("friends-empty") {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                EmptyState(R.drawable.ic_group_outlined, stringResource(R.string.no_friends),
                                    stringResource(if (inCall) R.string.trust_in_room else R.string.trust_explanation),
                                    gull = GullPose.Friends)
                                if (!inCall) ChirpSoftButton(rooms, Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.browse_rooms))
                                }
                            }
                        }
                        if (nearTrustLimit) item("trust-usage") {
                            Banner(
                                stringResource(R.string.manage_seen),
                                stringResource(R.string.trust_usage, signed.trustUsed, TRUST_LIMIT),
                                warning = true,
                            ) {
                                TextButton(::freeSpace, enabled = !state.blocking) {
                                    Text(stringResource(R.string.manage_seen))
                                }
                            }
                        }
                        for (account in accounts) {
                            val id = account.account
                            item("friend-head-$id") {
                                AccountHeader(state, id, account.label,
                                    stringResource(R.string.site_nickname, signed.name(id)), account.devices.size,
                                    id in expanded, isBlocked = false) { toggle(id) }
                            }
                            if (id in expanded) {
                                item("edit-$id") {
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.End) {
                                        ChirpSoftButton(
                                            onClick = { editing = account.devices.first() },
                                            enabled = !state.blocking,
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                        ) {
                                            Text(stringResource(R.string.edit_note))
                                        }
                                    }
                                }
                                items(account.devices, key = { "device-${it.ref.id}" }) { friend ->
                                    SettingsCard {
                                        val valid = signed.allowed[friend.ref.id] == friend.ref
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            PlatformBadge(friend.platform, showText = true)
                                            StatusPill(
                                                text = stringResource(if (valid) R.string.authorized else R.string.unauthorized),
                                                tone = if (valid) ChirpTone.Mint else ChirpTone.Rose,
                                                icon = if (valid) R.drawable.ic_check else R.drawable.ic_notice,
                                            )
                                        }
                                        CopyValue(stringResource(R.string.device_fingerprint), friend.ref.fingerprint)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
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
        }, enabled = known && !state.blocking && valid && next != friend.label, icon = R.drawable.ic_account) {
            Text(stringResource(R.string.site_nickname, signed.name(friend.ref.account)))
            Detail(stringResource(R.string.note_sync))
            LaunchedEffect(friend) { focus.requestFocus() }
            OutlinedTextField(text, { if (it.length <= NOTE_DRAFT_LIMIT) text = it }, Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(stringResource(R.string.private_label)) }, singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = chirpInputColors(),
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
        }, enabled = known && !state.blocking, danger = true, icon = R.drawable.ic_delete) {
            Text(friend.label, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.remove_effect))
            IdentityDetails(friend.ref)
            if (!known) ErrorNote("TRUST_CHANGED")
        }
    }
}

@Composable
private fun FriendsSegmentBar(blacklist: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val view = LocalView.current
    val trackColor = if (palette.dark) colors.surfaceContainerLow else colors.surfaceContainer
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Surface(
            Modifier.fillMaxWidth(),
            shape = CircleShape,
            color = trackColor,
            border = if (palette.highContrast) BorderStroke(1.dp, colors.outlineVariant)
                else if (palette.dark) palette.cardBorder else null,
        ) {
            Row(Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                SegmentTab(
                    label = stringResource(R.string.verified_devices),
                    selected = !blacklist,
                    modifier = Modifier.weight(1f),
                    onClick = { if (blacklist) { view.chirpHaptic(); onSelect(false) } },
                )
                SegmentTab(
                    label = stringResource(R.string.blacklist),
                    selected = blacklist,
                    modifier = Modifier.weight(1f),
                    onClick = { if (!blacklist) { view.chirpHaptic(); onSelect(true) } },
                )
            }
        }
    }
}

@Composable
private fun SegmentTab(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val activeFill = if (palette.dark) colors.surfaceContainerHighest else colors.surfaceContainerLow
    Surface(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 40.dp)
            .then(if (selected) Modifier.chirpShadow(CircleShape, elevation = if (palette.dark) 0.dp else 2.dp) else Modifier)
            .semantics { this.selected = selected },
        shape = CircleShape,
        color = if (selected) activeFill else androidx.compose.ui.graphics.Color.Transparent,
        contentColor = if (selected) colors.primary else colors.onSurfaceVariant,
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BlockedDevice.reasons() = listOfNotNull(
    if (banned) stringResource(R.string.banned) else null,
    if (revoked) stringResource(R.string.revoked) else null,
)

@Composable
private fun AccountHeader(
    state: MainState,
    id: String,
    title: String,
    subtitle: String,
    devices: Int,
    expanded: Boolean,
    isBlocked: Boolean,
    toggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val shape = MaterialTheme.shapes.large
    val description = stringResource(if (expanded) R.string.settings_expanded else R.string.settings_collapsed)
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, tween(200), label = "Friend arrow")
    Surface(
        onClick = toggle,
        modifier = Modifier
            .fillMaxWidth()
            .chirpShadow(shape)
            .semantics { stateDescription = description },
        shape = shape,
        color = colors.surfaceContainerLow,
        border = if (expanded) BorderStroke(1.dp, colors.primary.copy(alpha = .45f)) else palette.cardBorder,
    ) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UserAvatar(state, id, size = 44)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Detail(subtitle)
            }
            StatusPill(
                text = devices.toString(),
                tone = if (isBlocked) ChirpTone.Rose else ChirpTone.Mint,
                icon = if (isBlocked) R.drawable.ic_notice else R.drawable.ic_shield,
            )
            Glyph(R.drawable.ic_expand_more, Modifier.size(18.dp).rotate(rotation), tint = colors.onSurfaceVariant.copy(alpha = .55f))
        }
    }
}

@Composable
private fun TrustSpace(used: Int, reclaimable: Int?) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.trust_used), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                Text(fileSizeLabel(used.toLong()), style = MaterialTheme.typography.titleLarge, color = colors.primary,
                    fontWeight = FontWeight.SemiBold)
            }
            VerticalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.trust_reclaimable), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                Text(reclaimable?.let { fileSizeLabel(it.toLong()) } ?: "—", style = MaterialTheme.typography.titleLarge,
                    color = LocalChirpTones.current.mint.ink, fontWeight = FontWeight.SemiBold)
            }
        }
        LinearProgressIndicator(progress = { used.toFloat() / TRUST_LIMIT }, modifier = Modifier.fillMaxWidth().height(6.dp),
            color = colors.primary, trackColor = colors.secondaryContainer, gapSize = 0.dp, drawStopIndicator = {})
        Text(stringResource(R.string.trust_capacity, fileSizeLabel(TRUST_LIMIT.toLong())),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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
                if (!stale) Surface {
                    WideButton(stringResource(if (review == null) R.string.review_seen else R.string.confirm_forget,
                        selected.size), R.drawable.ic_delete, enabled = enabled && selected.isNotEmpty(), danger = review != null,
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
                    item {
                        SettingsCard {
                            TrustSpace(if (stale) signed.trustUsed else usage.used, usage.reclaimable.takeUnless { stale })
                        }
                    }
                    when {
                        stale -> item { ErrorNote("TRUST_CHANGED") }
                        review == null -> {
                            item { Detail(stringResource(R.string.select_seen)) }
                            items(usage.devices, key = { it.id }) { row ->
                                val checked = row in selected
                                val itemShape = MaterialTheme.shapes.large
                                val colors = MaterialTheme.colorScheme
                                Surface(
                                    modifier = Modifier.chirpShadow(itemShape),
                                    shape = itemShape,
                                    color = if (checked) colors.primaryContainer.copy(alpha = .4f) else colors.surfaceContainerLow,
                                    border = if (checked) BorderStroke(1.2.dp, colors.primary) else LocalChirpPalette.current.cardBorder,
                                ) {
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
