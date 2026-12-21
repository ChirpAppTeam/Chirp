@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import cn.youzifeile.chirp.BuildConfig
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*

private const val PROJECT_REPOSITORY_URL = "https://github.com/YouZiFeiLe/Chirp"

@Composable
internal fun Account(
    activity: ComponentActivity, state: MainState, model: MainViewModel, open: (Page) -> Unit,
    inCall: Boolean = false, closingAudio: String? = null,
) {
    val user = state.signed ?: return
    val site = state.site ?: return
    LogScreen(LogEvent.settings)
    var logout by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val palette = LocalChirpPalette.current
    val heroShape = RoundedCornerShape(24.dp)
    SettingsPage(stringResource(R.string.my_tab), largeTitle = true) {
        MaintenanceNotice(state.maintenance)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .chirpShadow(heroShape, elevation = if (palette.dark) 0.dp else 3.dp),
            shape = heroShape,
            color = colors.surfaceContainerLow,
            contentColor = colors.onSurface,
            border = palette.cardBorder,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.linearGradient(listOf(palette.heroStart, palette.heroEnd)))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UserAvatar(state, user.ref.account, size = 64)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(user.me.name, style = MaterialTheme.typography.headlineSmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (user.admin) StatusPill(stringResource(R.string.account_admin_badge),
                                ChirpTone.Blue, icon = R.drawable.ic_shield)
                        }
                        SensitiveSelection {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Glyph(R.drawable.ic_lock, Modifier.size(13.dp), tint = colors.onSurfaceVariant)
                                Text(
                                    site.authority,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { open(Page.Profile) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Glyph(R.drawable.ic_account, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.edit_profile), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    ChirpSoftButton(
                        onClick = { open(Page.Devices) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Glyph(R.drawable.ic_qr, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.authorize_device), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (state.issuedUnavailable) {
            Banner(stringResource(R.string.issued_unavailable), stringResource(R.string.issued_unavailable_help), warning = true) {
                TextButton({ open(Page.Devices) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.my_devices)) }
            }
        } else if (state.issued.isNotEmpty()) Banner(
            pluralStringResource(R.plurals.device_review, state.issued.size, state.issued.size),
            stringResource(R.string.review_devices_help),
            warning = true,
        ) {
            TextButton({ open(Page.Devices) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.my_devices)) }
        }
        state.attempt?.let { attempt ->
            Banner(stringResource(R.string.check_pairing), stringResource(R.string.other_pairing), warning = true) {
                CopyValue(stringResource(R.string.device_id), attempt.device)
            }
        }
        SettingsGroup(stringResource(R.string.account_security)) {
            SettingRow(R.drawable.ic_account, stringResource(R.string.my_devices), stringResource(R.string.devices_caption),
                onClick = { open(Page.Devices) }, tone = ChirpTone.Blue, gull = SettingsGullPose.Key)
        }
        PreferenceGroups(activity, state, model, open, inCall = inCall, closingAudio = closingAudio)
        SettingsGroup {
            SettingRow(R.drawable.ic_logout, stringResource(R.string.logout), stringResource(R.string.logout_info),
                { logout = true }, enabled = state.idle, destructive = true)
        }
    }
    if (logout) Decision(stringResource(R.string.logout), stringResource(R.string.logout), { logout = false }, {
        logout = false
        model.logout()
    }, danger = true, icon = R.drawable.ic_logout) {
        Text(stringResource(if (inCall) R.string.logout_confirm else R.string.logout_confirm_idle))
    }
}

@Composable
internal fun LocalPreferences(
    activity: ComponentActivity, state: MainState, model: MainViewModel, open: (Page) -> Unit, back: () -> Unit,
) {
    SettingsPage(stringResource(R.string.settings), back) {
        PreferenceGroups(activity, state, model, open)
    }
}

@Composable
private fun ClearLocalDataSetting(state: MainState, model: MainViewModel) {
    var clear by remember { mutableStateOf(false) }
    val canClear = !state.blocking && state.signed == null && state.setup == null
    SettingRow(R.drawable.ic_delete, stringResource(R.string.erase_all), stringResource(R.string.erase_all_note),
        { clear = true }, enabled = canClear, destructive = true)
    if (clear) {
        var understood by remember { mutableStateOf(false) }
        Decision(stringResource(R.string.erase_all), stringResource(R.string.unlock_erase), { clear = false }, {
            clear = false
            model.clearAll()
        }, enabled = canClear && understood, danger = true, icon = R.drawable.ic_delete) {
            Text(stringResource(R.string.erase_all_detail))
            SettingsToggle(stringResource(R.string.backup_safe), understood, enabled = canClear) { understood = it }
        }
    }
}

@Composable
private fun ThemeSetting(current: ThemeMode, choose: (ThemeMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val choices = listOf(
        ThemeMode.System to stringResource(R.string.theme_system),
        ThemeMode.Light to stringResource(R.string.theme_light),
        ThemeMode.Dark to stringResource(R.string.theme_dark),
    )
    SettingRow(
        R.drawable.ic_palette,
        stringResource(R.string.theme),
        supporting = choices.first { it.first == current }.second,
        onClick = { open = true },
        tone = ChirpTone.Iris,
    )
    if (open) ChirpDialog(
        icon = R.drawable.ic_palette,
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.theme)) },
        text = {
            Column(Modifier.selectableGroup()) {
                choices.forEach { (mode, label) ->
                    RadioSetting(label, current == mode, onSelect = {
                        open = false
                        choose(mode)
                    })
                }
            }
        },
        confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun PreferenceGroups(
    activity: ComponentActivity, state: MainState, model: MainViewModel, open: (Page) -> Unit,
    inCall: Boolean = false, closingAudio: String? = null,
) {
    val user = state.signed
    val site = state.site
    var identity by remember(state.sessionId) { mutableStateOf(false) }
    val detail = MaterialTheme.typography.bodyMedium
    SettingsGroup(stringResource(R.string.settings_general_login)) {
        LanguageSetting(activity)
        SettingsDivider()
        ThemeSetting(state.themeMode, model::themeMode)
        if (user != null) {
            SettingsDivider()
            SettingSwitchRow(
                R.drawable.ic_palette,
                stringResource(R.string.dynamic_color),
                state.dynamicColor,
                model::dynamicColor,
                supporting = stringResource(R.string.dynamic_color_hint),
                tone = ChirpTone.Iris,
            )
            SettingsDivider()
            SettingSwitchRow(
                R.drawable.ic_lock,
                stringResource(R.string.auto_sign_in_next_time),
                state.autoSignIn,
                model::setAutoSignIn,
                supporting = stringResource(R.string.auto_sign_in_hint),
                enabled = state.idle,
                tone = ChirpTone.Mint,
            )
        }
        if (Build.VERSION.SDK_INT >= 37) {
            SettingsDivider()
            LocalNetworkRow(activity)
        }
        SettingsDivider()
        if (user == null) {
            ClearLocalDataSetting(state, model)
        } else {
            SettingRow(
                R.drawable.ic_speaker,
                stringResource(R.string.audio_settings),
                closingAudio ?: stringResource(if (inCall) R.string.in_call_audio_settings else R.string.local_test),
                onClick = { open(Page.Audio) },
                enabled = closingAudio == null,
                tone = ChirpTone.Mint,
                gull = SettingsGullPose.Microphone,
            )
            SettingsDivider()
            SettingRow(
                R.drawable.ic_attach,
                stringResource(R.string.storage_cache),
                stringResource(R.string.cache_auto_clear),
                onClick = { open(Page.Storage) },
                tone = ChirpTone.Amber,
                gull = SettingsGullPose.Folder,
            )
        }
    }
    SettingsGroup(stringResource(R.string.settings_support)) {
        if (user != null && site != null) {
            SettingRow(R.drawable.ic_fingerprint, stringResource(R.string.identity_details),
                supporting = stringResource(R.string.identity_details_hint),
                onClick = { identity = true }, tone = ChirpTone.Blue)
            SettingsDivider()
        }
        LogSettingsRow { open(Page.Logs) }
        SettingsDivider()
        SettingRow(
            R.drawable.ic_file_document,
            stringResource(R.string.open_source_licenses),
            stringResource(R.string.licenses_caption),
            onClick = { open(Page.Licenses) },
            tone = ChirpTone.Neutral,
        )
    }
    if (identity && user != null && site != null) {
        ReadOnlyDialog(stringResource(R.string.identity_details), { identity = false }, icon = R.drawable.ic_fingerprint) {
            IdentityDetails(user.ref)
            HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
            SiteDetails(site)
        }
    }
    SettingsGroup(stringResource(R.string.about)) {
        SettingRow(
            R.drawable.ic_chirp_avatar,
            stringResource(R.string.client_version),
            "${BuildConfig.VERSION_NAME} (${BuildConfig.CLIENT_BUILD})",
            supportingSelectable = true,
            fullColor = true,
            supportingStyle = detail.copy(fontFeatureSettings = "tnum"),
        )
        SettingsDivider()
        SettingRow(
            R.drawable.ic_github,
            stringResource(R.string.project_link),
            PROJECT_REPOSITORY_URL,
            onClick = {
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, PROJECT_REPOSITORY_URL.toUri())
                        .addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: ActivityNotFoundException) {
                    model.report("BROWSER_MISSING")
                } catch (_: SecurityException) {
                    model.report("BROWSER_MISSING")
                }
            },
            supportingColor = MaterialTheme.colorScheme.primary,
            supportingStyle = detail.copy(
                fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp, lineBreak = LineBreak.Heading,
            ),
            onClickLabel = stringResource(R.string.view_project_on_github),
            tone = ChirpTone.Neutral,
        )
    }
}

@Composable
internal fun LocalNetworkRow(activity: ComponentActivity) {
    val lan = rememberLocalNetwork(activity)
    SettingRow(R.drawable.ic_link, stringResource(R.string.local_network), stringResource(when {
        lan.granted -> R.string.permission_granted
        lan.denied -> R.string.lan_retry
        else -> R.string.lan_explain
    }), onClick = if (lan.granted) null else lan.ask, tone = ChirpTone.Blue)
}

@Composable
internal fun certificateReminder(user: SignedIn): Long? {
    val expiry = user.certificateExpiry?.takeIf { user.admin } ?: return null
    return onlineCertificateReminder(user.admin, expiry, wallSeconds(expiry))
}

@Composable
internal fun CertificateNotice(user: SignedIn) {
    val expiry = certificateReminder(user) ?: return
    val formatted = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.LONG, java.text.DateFormat.FULL)
        .format(java.util.Date(expiry * 1000))
    Banner(stringResource(R.string.cert_renew), stringResource(R.string.certificate_message, formatted), R.drawable.ic_key, warning = true)
}

@Composable
internal fun Devices(activity: ComponentActivity, state: MainState, model: MainViewModel, back: () -> Unit) {
    val user = state.signed ?: return
    LogScreen(LogEvent.devices)
    var revoke by remember { mutableStateOf<RegisteredDevice?>(null) }
    var remove by remember { mutableStateOf<String?>(null) }
    val refresh = PageRefresh(state, state.canReadDevices, model::loadDevices)
    RefreshOnEntry(state.sessionId, refresh)
    SettingsPage(stringResource(R.string.my_devices), back, actions = {
        TextButton(refresh.action, Modifier.heightIn(min = 48.dp), enabled = refresh.enabled) {
            Glyph(R.drawable.ic_refresh, Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.refresh))
        }
    }, refresh = refresh) {
        ClockNotice(state.clock, model::retryClock)
        if (state.comparison != null) Notice(stringResource(R.string.device_verification_pending), icon = R.drawable.ic_info)
        SettingsCard(title = stringResource(R.string.authorize_device)) {
            Note(R.drawable.ic_lock, stringResource(R.string.authorize_own_device), color = MaterialTheme.colorScheme.tertiary)
            Detail(stringResource(R.string.issuer_help))
            ScanButtons(activity, stringResource(R.string.scan_device), state.canChangeDevices && state.clock.ready,
                model::authorizeDevice, checkingOnWake = state.checkingOnWake)
        }
        if (state.issuedUnavailable) {
            Banner(stringResource(R.string.issued_unavailable), stringResource(R.string.issued_unavailable_help), warning = true) {
                TextButton(refresh.action, Modifier.heightIn(min = 48.dp), enabled = refresh.enabled) { Text(stringResource(R.string.refresh)) }
            }
        }
        if (state.issued.isNotEmpty()) {
            if (!state.issuedUnavailable)
                Banner(pluralStringResource(R.plurals.device_review, state.issued.size, state.issued.size), stringResource(R.string.review_devices_help), warning = true)
            // Registered devices have a single entry below with both review and device actions.
            for (fingerprint in state.issued.filter { key -> state.devices.orEmpty().none { it.fingerprint == key } }) SettingsCard {
                CopyValue(stringResource(R.string.issued_fingerprint), fingerprint)
                Detail(stringResource(if (state.devices == null) R.string.refresh_review else R.string.not_registered))
                TextButton({ remove = fingerprint }, Modifier.heightIn(min = 48.dp), enabled = state.devices != null && state.idle) {
                    Text(stringResource(R.string.remove_pairing_reminder))
                }
            }
        }
        SettingsGroup {
            SettingsDisclosure(
                R.drawable.ic_shield, stringResource(R.string.site_devices),
                state.devices?.let { pluralStringResource(R.plurals.registered_device_count, it.size, it.size) },
            ) {
                if (state.devices == null) ChirpSoftButton(refresh.action, enabled = refresh.enabled) {
                    Text(stringResource(R.string.refresh))
                }
                state.devices.orEmpty().sortedBy {
                    when {
                        it.fingerprint in state.issued -> 0
                        it.id == user.ref.id -> 1
                        it.banned || it.revoked -> 3
                        else -> 2
                    }
                }.forEachIndexed { index, device ->
                    if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = LocalChirpPalette.current.hairline)
                    key(device.id) {
                        RegisteredDeviceRow(device, state, onRemove = { remove = device.fingerprint }, onRevoke = { revoke = device })
                    }
                }
            }
        }
    }
    remove?.let { fingerprint ->
        Decision(stringResource(R.string.remove_pairing_reminder), stringResource(R.string.remove_reminder_only), { remove = null }, {
            remove = null
            model.dismissIssued(fingerprint)
        }, enabled = state.idle && fingerprint in state.issued && state.devices != null) {
            Text(stringResource(R.string.keep_device_access))
            CopyValue(stringResource(R.string.device_fingerprint), fingerprint)
        }
    }
    revoke?.let { target ->
        Decision(stringResource(R.string.revoke), stringResource(R.string.revoke), { revoke = null }, {
            revoke = null
            model.revoke(target)
        }, enabled = state.canChangeDevices && state.revocable(target), danger = true, icon = R.drawable.ic_delete) {
            state.site?.let { site -> SensitiveSelection { Note(R.drawable.ic_link, site.authority) } }
            Text(stringResource(R.string.revoke_consequence))
            CopyValue(stringResource(R.string.device_id), target.id)
            CopyValue(stringResource(R.string.device_fingerprint), target.fingerprint)
        }
    }
}

@Composable
private fun RegisteredDeviceRow(device: RegisteredDevice, state: MainState, onRemove: () -> Unit, onRevoke: () -> Unit) {
    val own = state.signed?.ref?.id == device.id
    val review = device.fingerprint in state.issued
    var show by remember(device.fingerprint) { mutableStateOf(false) }
    val (statusIcon, status, statusTone) = when {
        device.banned -> Triple(R.drawable.ic_notice, stringResource(R.string.banned), ChirpTone.Rose)
        device.revoked -> Triple(R.drawable.ic_close, stringResource(R.string.revoked), ChirpTone.Rose)
        own -> Triple(R.drawable.ic_check, stringResource(R.string.this_device), ChirpTone.Mint)
        review -> Triple(R.drawable.ic_clock, stringResource(R.string.check_delivery), ChirpTone.Amber)
        else -> Triple(R.drawable.ic_check, stringResource(R.string.registered), ChirpTone.Blue)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusPill(status, statusTone, icon = statusIcon)
            if (!show) Text(stringResource(R.string.device_prefix, device.id.take(12)),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton({ show = !show }, Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(if (show) R.string.collapse else R.string.details))
        }
    }
    AnimatedVisibility(visible = show, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CopyValue(stringResource(R.string.device_id), device.id)
            CopyValue(stringResource(if (review) R.string.issued_fingerprint else R.string.device_fingerprint), device.fingerprint)
            if (review) {
                if (device.banned || device.revoked) Detail(stringResource(R.string.inactive_device))
                TextButton(onRemove, Modifier.heightIn(min = 48.dp), enabled = state.idle) {
                    Text(stringResource(R.string.remove_pairing_reminder))
                }
            }
            if (state.revocable(device)) {
                TextButton(onRevoke, Modifier.heightIn(min = 48.dp), enabled = state.canChangeDevices,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.revoke))
                }
            }
        }
    }
}
