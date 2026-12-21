@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.data.AdminAction.Member.Operation as MemberOp
import cn.youzifeile.chirp.media.*
import java.text.DateFormat
import java.util.Date

internal enum class AdminPage(val label: Int) {
    Requests(R.string.admin_requests), Members(R.string.admin_members), Rooms(R.string.admin_rooms), Site(R.string.admin_site)
}

@Composable
internal fun AdministrationScreen(state: MainState, model: MainViewModel, selected: AdminPage, choose: (AdminPage) -> Unit) {
    val user = state.signed?.takeIf { it.admin } ?: return
    var filter by remember(selected) { mutableStateOf("") }
    val data = state.adminData
    val refresh = PageRefresh(state, !state.blocking && state.failure == null, model::loadAdmin)
    RefreshOnEntry(state.sessionId, refresh)
    val bottomPad = floatingBottomPadding(28.dp)
    FormPane {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
            topBar = {
                ScreenBar(stringResource(R.string.administration), largeTitle = true, actions = {
                    TextButton(
                        onClick = refresh.action,
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = refresh.enabled,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Glyph(R.drawable.ic_refresh, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.refresh))
                    }
                })
            },
        ) { padding ->
            PageContent(padding, refresh) {
                Column(Modifier.widthIn(max = 800.dp).fillMaxHeight().fillMaxWidth()) {
                    SecondaryScrollableTabRow(
                        selectedTabIndex = selected.ordinal,
                        containerColor = MaterialTheme.colorScheme.surface,
                        edgePadding = 12.dp,
                        divider = { HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline) },
                    ) {
                        AdminPage.entries.forEach { page ->
                            val count = when (page) {
                                AdminPage.Requests -> data?.requests?.size
                                AdminPage.Members -> data?.devices?.size
                                AdminPage.Rooms -> data?.rooms?.size
                                AdminPage.Site -> null
                            }
                            Tab(page == selected, { choose(page) }, text = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(stringResource(page.label))
                                    if (count != null) Badge(
                                        containerColor = if (page == AdminPage.Requests && count != 0) MaterialTheme.colorScheme.error
                                            else MaterialTheme.colorScheme.secondaryContainer,
                                    ) { Text(count.toString()) }
                                }
                            })
                        }
                    }
                    if (data == null) {
                        if (state.idle) EmptyState(R.drawable.ic_notice, stringResource(R.string.refresh_required), stringResource(R.string.refresh_detail))
                        return@Column
                    }
                    AnimatedContent(
                        targetState = selected,
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                        label = "Admin tab",
                    ) { activeAdminTab ->
                        // Keep partially scrolled rows and their touch targets below the fixed tabs.
                        LazyColumn(Modifier.fillMaxWidth().clipToBounds(), contentPadding = PaddingValues(18.dp, 10.dp, 18.dp, bottomPad),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            val staleWindow = data.maintenance != state.maintenance
                            if (state.adminNeedsRefresh || activeAdminTab == AdminPage.Site && staleWindow) item("stale") {
                                Banner(stringResource(R.string.refresh_required), stringResource(R.string.refresh_detail), warning = true) {
                                    TextButton(model::loadAdmin, Modifier.heightIn(min = 48.dp), enabled = !state.blocking) {
                                        Text(stringResource(R.string.refresh))
                                    }
                                }
                            }
                            if (state.maintenance.active && (activeAdminTab != AdminPage.Site || staleWindow))
                                item("maintenance") { MaintenanceNotice(state.maintenance) }
                            if (activeAdminTab != AdminPage.Site) item("site-notices") { CertificateNotice(user) }
                            when (activeAdminTab) {
                                AdminPage.Requests -> {
                                    item("gate") {
                                        SettingsCard {
                                            ItemHeading(
                                                if (data.open) stringResource(R.string.registration_open) else stringResource(R.string.registration_closed),
                                                stringResource(R.string.registration_effect),
                                            )
                                            ChirpSoftButton(
                                                { model.prepareAdmin(AdminAction.Registration(!data.open)) },
                                                enabled = state.canManage,
                                            ) {
                                                Text(if (data.open) stringResource(R.string.close_registration) else stringResource(R.string.open_registration))
                                            }
                                        }
                                    }
                                    if (data.requests.isEmpty()) item("empty") {
                                        EmptyState(R.drawable.ic_check, stringResource(R.string.no_requests),
                                            stringResource(R.string.approval_hint), gull = GullPose.Mail)
                                    } else {
                                        item("search") { SearchField(filter, stringResource(R.string.search_admin_requests)) { filter = it } }
                                        val query = DirectorySearch(filter)
                                        val matches = data.requests.filter { row ->
                                            query.label(row.name) || query.identifier(row.account) ||
                                                query.identifier(row.id) || query.identifier(row.fingerprint)
                                        }
                                        if (matches.isEmpty()) item("no-match") {
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                EmptyState(R.drawable.ic_search, stringResource(R.string.no_match),
                                                    stringResource(R.string.change_search), gull = GullPose.Search)
                                                if (filter.isNotEmpty()) TextButton({ filter = "" }, Modifier.heightIn(min = 48.dp)) {
                                                    Text(stringResource(R.string.clear_search))
                                                }
                                            }
                                        }
                                        items(matches, key = { it.id }) { row -> RequestCard(row, model, state.canManage) }
                                    }
                                }
                                AdminPage.Members -> {
                                    item("search") { SearchField(filter, stringResource(R.string.search_devices)) { filter = it } }
                                    item("ban-note") {
                                        Note(R.drawable.ic_notice, stringResource(R.string.admin_bans_permanent),
                                            color = MaterialTheme.colorScheme.tertiary)
                                    }
                                    val query = DirectorySearch(filter)
                                    val matches = data.devices.filter { row ->
                                        query.label(row.name) || query.identifier(row.account) || query.identifier(row.id) ||
                                            query.identifier(row.fingerprint)
                                    }
                                    if (matches.isEmpty()) item("empty") {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            EmptyState(R.drawable.ic_search, stringResource(R.string.no_match),
                                                stringResource(R.string.change_search), gull = GullPose.Search)
                                            if (filter.isNotEmpty()) TextButton({ filter = "" }, Modifier.heightIn(min = 48.dp)) {
                                                Text(stringResource(R.string.clear_search))
                                            }
                                        }
                                    }
                                    items(matches, key = { it.id }) { row -> AdminDevice(row, state, model) }
                                }
                                AdminPage.Rooms -> {
                                    item("create") { RoomEditor(null, state, model) }
                                    if (data.rooms.isNotEmpty()) {
                                        item("search") { SearchField(filter, stringResource(R.string.search_admin_rooms)) { filter = it } }
                                    }
                                    val query = DirectorySearch(filter)
                                    val matches = data.rooms.filter { room ->
                                        query.label(room.name) || query.label(room.description) || query.identifier(room.id)
                                    }
                                    if (data.rooms.isNotEmpty() && matches.isEmpty()) item("no-match") {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            EmptyState(R.drawable.ic_search, stringResource(R.string.no_match),
                                                stringResource(R.string.change_search), gull = GullPose.Search)
                                            if (filter.isNotEmpty()) TextButton({ filter = "" }, Modifier.heightIn(min = 48.dp)) {
                                                Text(stringResource(R.string.clear_search))
                                            }
                                        }
                                    }
                                    items(matches, key = { it.id }) { room -> RoomEditor(room, state, model) }
                                }
                                AdminPage.Site -> item("site") {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        CertificateNotice(user)
                                        if (!staleWindow) WindowEditor(data.maintenance, state, model)
                                        user.certificateExpiry?.let { expiry ->
                                            val formatted = DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.FULL)
                                                .format(Date(expiry * 1000))
                                            SettingsCard(title = stringResource(R.string.admin_certificate)) {
                                                Note(R.drawable.ic_key, stringResource(R.string.admin_certificate_valid_until, formatted))
                                                Detail(stringResource(R.string.admin_certificate_operator))
                                            }
                                        }
                                        SettingsCard(title = stringResource(R.string.server_details)) { state.site?.let { SiteDetails(it) } }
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

@Composable
private fun RequestCard(row: Receipt, model: MainViewModel, enabled: Boolean) {
    SettingsCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(row.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            StatusPill(
                if (row.kind == "recover") stringResource(R.string.recovery_request) else stringResource(R.string.registration_request),
                if (row.kind == "recover") ChirpTone.Amber else ChirpTone.Blue,
            )
        }
        CopyValue(stringResource(R.string.account_id), row.account)
        CopyValue(stringResource(R.string.request_id), row.id)
        CopyValue(stringResource(R.string.device_fingerprint), row.fingerprint)
        Detail(stringResource(R.string.approval_hint))
        Actions {
            TextButton({ model.prepareAdmin(AdminAction.Decision(row, false)) }, Modifier.heightIn(min = 48.dp), enabled = enabled) {
                Text(stringResource(R.string.reject), color = MaterialTheme.colorScheme.error)
            }
            Button({ model.prepareAdmin(AdminAction.Decision(row, true)) }, Modifier.heightIn(min = 48.dp), enabled = enabled) {
                Text(stringResource(R.string.approve))
            }
        }
    }
}

@Composable
private fun AdminDevice(row: RegisteredDevice, state: MainState, model: MainViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val own = state.signed?.ref
    val owner = when {
        row.id == own?.id && row.account == own.account -> stringResource(R.string.this_device)
        row.account == own?.account -> stringResource(R.string.own_account)
        else -> null
    }
    val status = if (row.banned) stringResource(R.string.banned) else if (row.revoked) stringResource(R.string.revoked) else stringResource(R.string.registered)
    SettingsGroup {
        SettingRow(R.drawable.ic_account, row.name, listOfNotNull(owner, status, row.fingerprint.shortID()).joinToString(" · "),
            onClick = { expanded = !expanded }, expanded = expanded, avatar = { UserAvatar(state, row.account) })
        AnimatedVisibility(visible = expanded, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                CopyValue(stringResource(R.string.account_id), row.account)
                CopyValue(stringResource(R.string.device_id), row.id)
                CopyValue(stringResource(R.string.device_fingerprint), row.fingerprint)
                Actions {
                    ChirpSoftButton(
                        { model.prepareAdmin(AdminAction.Member(row, MemberOp.Reset)) },
                        enabled = state.canManage,
                    ) {
                        Text(MemberOp.Reset.title())
                    }
                    if (!row.banned && !row.revoked) {
                        TextButton(
                            { model.prepareAdmin(AdminAction.Member(row, MemberOp.BanDevice)) },
                            Modifier.heightIn(min = 48.dp),
                            enabled = state.canManage,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) {
                            Text(MemberOp.BanDevice.title())
                        }
                    }
                    if (!row.banned) {
                        TextButton(
                            { model.prepareAdmin(AdminAction.Member(row, MemberOp.Ban)) },
                            Modifier.heightIn(min = 48.dp),
                            enabled = state.canManage,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) {
                            Text(MemberOp.Ban.title())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WindowEditor(window: Maintenance, state: MainState, model: MainViewModel) {
    var input by remember(window) { mutableStateOf("30") }
    val minutes = input.toIntOrNull()
    SettingsCard(title = stringResource(R.string.maintenance_control)) {
        if (window.active) MaintenanceNotice(window) else {
            Detail(stringResource(R.string.maintenance_inactive))
            Detail(stringResource(R.string.maintenance_effect))
        }
        FieldsWithActions {
            OutlinedTextField(input, { if (it.length <= 4 && it.all(Char::isDigit)) input = it }, Modifier.fillMaxWidth(),
                enabled = state.canManage,
                shape = MaterialTheme.shapes.medium,
                colors = chirpInputColors(),
                isError = minutes == null || minutes !in 1..1440,
                supportingText = { Text(stringResource(if (window.active) R.string.maintenance_update_range else R.string.maintenance_range)) },
                label = { Text(stringResource(R.string.duration_minutes)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            val valid = state.canManage && minutes != null && minutes in 1..1440
            fun schedule() { minutes?.let { model.prepareAdmin(AdminAction.Window(window.revision, it)) } }
            Actions {
                if (window.active) {
                    ChirpSoftButton(::schedule, enabled = valid) {
                        Text(stringResource(R.string.maintenance_update))
                    }
                    Button({ model.prepareAdmin(AdminAction.Window(window.revision, 0)) }, Modifier.heightIn(min = 48.dp),
                        enabled = state.canManage) { Text(stringResource(R.string.maintenance_end)) }
                } else {
                    Button(::schedule, Modifier.heightIn(min = 48.dp), enabled = valid) {
                        Text(stringResource(R.string.maintenance_start))
                    }
                }
            }
        }
    }
}
