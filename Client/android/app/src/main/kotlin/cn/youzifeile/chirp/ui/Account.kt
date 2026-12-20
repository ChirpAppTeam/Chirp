@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import cn.youzifeile.chirp.BuildConfig
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*

private const val PROJECT_REPOSITORY_URL = "https://github.com/YouZiFeiLe/Chirp"

@Composable
internal fun Account(
    activity: ComponentActivity, state: MainState, model: MainViewModel, open: (Page) -> Unit,
    inCall: Boolean = false, closingAudio: String? = null, manage: () -> Unit,
) {
    val user = state.signed ?: return
    val site = state.site ?: return
    LogScreen(LogEvent.settings)
    var identity by remember { mutableStateOf(false) }
    var logout by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    SettingsPage(stringResource(R.string.my_tab)) {
        MaintenanceNotice(state.maintenance)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = colors.primaryContainer,
            contentColor = colors.onPrimaryContainer,
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UserAvatar(state, user.ref.account, size = 68)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (user.admin) {
                            Surface(
                                shape = CircleShape,
                                color = colors.surface.copy(alpha = .75f),
                                contentColor = colors.primary,
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Glyph(R.drawable.ic_shield, Modifier.size(14.dp))
                                    Text(
                                        stringResource(R.string.account_admin_badge),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                        Text(user.me.name, style = MaterialTheme.typography.headlineSmall)
                        SensitiveSelection {
                            Text(
                                site.authority,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { open(Page.Profile) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Glyph(R.drawable.ic_account, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.edit_profile))
                    }
                    FilledTonalButton(
                        onClick = { open(Page.Devices) },
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.surface,
                            contentColor = colors.primary,
                        ),
                    ) {
                        Glyph(R.drawable.ic_qr, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.authorize_device))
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
            SettingRow(R.drawable.ic_account, stringResource(R.string.my_devices), stringResource(R.string.devices_caption), onClick = { open(Page.Devices) })
            SettingsDivider()
            SettingRow(R.drawable.ic_fingerprint, stringResource(R.string.identity_details), stringResource(R.string.site_device), onClick = { identity = true })
            if (user.admin) {
                SettingsDivider()
                val renewal = certificateReminder(user) != null
                SettingRow(
                    R.drawable.ic_tune,
                    stringResource(R.string.administration),
                    stringResource(if (renewal) R.string.cert_renew else R.string.admin_caption),
                    onClick = manage,
                    supportingColor = if (renewal) colors.tertiary else colors.onSurfaceVariant,
                )
            }
        }
        CertificateNotice(user)
        PreferenceGroups(activity, state, model, open, signedIn = true, inCall = inCall, closingAudio = closingAudio)
        SettingsGroup {
            SettingRow(R.drawable.ic_logout, stringResource(R.string.logout), stringResource(R.string.logout_info), { logout = true }, enabled = state.idle, destructive = true)
        }
    }
    if (identity) ReadOnlyDialog(stringResource(R.string.identity_details), { identity = false }) {
        IdentityDetails(user.ref)
        HorizontalDivider()
        SiteDetails(site)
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
    var clear by remember { mutableStateOf(false) }
    val canClear = !state.blocking && state.signed == null && state.setup == null
    SettingsPage(stringResource(R.string.settings), back) {
        // Headings already include their own inset. Keep the final action and
        // its explanation together above the system gesture area.
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            PreferenceGroups(activity, state, model, open, signedIn = false)
            SettingsGroup(stringResource(R.string.identity_on_device)) {
                SettingRow(R.drawable.ic_delete, stringResource(R.string.erase_all), stringResource(R.string.erase_all_note),
                    { clear = true }, enabled = canClear, destructive = true)
            }
        }
    }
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
    signedIn: Boolean, inCall: Boolean = false, closingAudio: String? = null,
) {
    val detail = MaterialTheme.typography.bodyMedium
    SettingsGroup(stringResource(R.string.settings_general_login)) {
        LanguageSetting(activity)
        SettingsDivider()
        ThemeSetting(state.themeMode, model::themeMode)
        SettingsDivider()
        SettingSwitchRow(
            R.drawable.ic_palette,
            stringResource(R.string.dynamic_color),
            state.dynamicColor,
            model::dynamicColor,
            supporting = stringResource(R.string.dynamic_color_hint),
        )
        if (signedIn) {
            SettingsDivider()
            SettingSwitchRow(
                R.drawable.ic_lock,
                stringResource(R.string.auto_sign_in_next_time),
                state.autoSignIn,
                model::setAutoSignIn,
                supporting = stringResource(R.string.auto_sign_in_hint),
                enabled = state.idle,
            )
        }
        if (Build.VERSION.SDK_INT >= 37) {
            SettingsDivider()
            LocalNetworkRow(activity)
        }
    }
    SettingsGroup(stringResource(R.string.settings_sound)) {
        SettingRow(
            R.drawable.ic_speaker,
            stringResource(R.string.audio_settings),
            closingAudio ?: stringResource(if (inCall) R.string.in_call_audio_settings else R.string.local_test),
            onClick = { open(Page.Audio) },
            enabled = closingAudio == null,
        )
    }
    SettingsGroup(stringResource(R.string.settings_storage_support)) {
        SettingRow(
            R.drawable.ic_attach,
            stringResource(R.string.storage_cache),
            stringResource(R.string.cache_auto_clear),
            onClick = { open(Page.Storage) },
        )
        SettingsDivider()
        LogSettingsRow { open(Page.Logs) }
        SettingsDivider()
        SettingRow(
            R.drawable.ic_file_document,
            stringResource(R.string.open_source_licenses),
            stringResource(R.string.licenses_caption),
            onClick = { open(Page.Licenses) },
        )
        SettingsDivider()
        Text(
            stringResource(R.string.about),
            Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 2.dp).semantics { heading() },
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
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
            stringResource(R.string.app_name),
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
            supportingStyle = detail.copy(fontWeight = FontWeight.SemiBold),
            onClickLabel = stringResource(R.string.view_project_on_github),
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
    }), onClick = if (lan.granted) null else lan.ask)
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
    var code by remember { mutableStateOf("") }
    val refresh = PageRefresh(state, state.canReadDevices, model::loadDevices)
    RefreshOnEntry(state.sessionId, refresh)
    LaunchedEffect(state.comparison?.id) {
        if (state.comparison?.kind == ComparisonKind.Authorize) code = ""
    }
    SettingsPage(stringResource(R.string.my_devices), back, actions = {
        TextButton(refresh.action, Modifier.heightIn(min = 48.dp), enabled = refresh.enabled) { Text(stringResource(R.string.refresh)) }
    }, refresh = refresh) {
        ClockNotice(state.clock, model::retryClock)
        if (state.comparison != null) Notice(stringResource(R.string.device_verification_pending), icon = R.drawable.ic_fingerprint)
        SettingsCard(title = stringResource(R.string.authorize_device)) {
            Note(R.drawable.ic_lock, stringResource(R.string.authorize_own_device), color = MaterialTheme.colorScheme.tertiary)
            Detail(stringResource(R.string.issuer_help))
            ScanButtons(activity, stringResource(R.string.scan_device), state.canChangeDevices && state.clock.ready,
                model::authorizeDevice, checkingOnWake = state.checkingOnWake)
            FieldsWithActions {
                OutlinedTextField(code, { if (it.length <= 4096) code = it }, Modifier.fillMaxWidth(),
                    keyboardOptions = codeKeyboardOptions, label = { Text(stringResource(R.string.paste_device)) },
                    maxLines = 3, enabled = state.canChangeDevices)
                if (code.isNotBlank()) Button({ model.authorizeDevice(code) }, Modifier.heightIn(min = 48.dp),
                    enabled = state.clock.ready && state.canChangeDevices) { Text(stringResource(R.string.continue_label)) }
            }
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
        SectionHeading(stringResource(R.string.site_devices))
        if (state.devices == null && refresh.enabled) OutlinedButton(refresh.action, Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.refresh))
        }
        state.devices.orEmpty().sortedBy {
            when {
                it.fingerprint in state.issued -> 0
                it.id == user.ref.id -> 1
                it.banned || it.revoked -> 3
                else -> 2
            }
        }.forEach { device ->
            key(device.id) {
                val own = user.ref.id == device.id
                val review = device.fingerprint in state.issued
                var show by remember(review, device.fingerprint) { mutableStateOf(own || review) }
                SettingsCard {
                    val (statusIcon, status, statusColor) = when {
                        device.banned -> Triple(R.drawable.ic_notice, stringResource(R.string.banned), MaterialTheme.colorScheme.error)
                        device.revoked -> Triple(R.drawable.ic_close, stringResource(R.string.revoked), MaterialTheme.colorScheme.error)
                        own -> Triple(R.drawable.ic_check, stringResource(R.string.this_device), MaterialTheme.colorScheme.primary)
                        review -> Triple(R.drawable.ic_clock, stringResource(R.string.check_delivery), MaterialTheme.colorScheme.tertiary)
                        else -> Triple(R.drawable.ic_check, stringResource(R.string.registered), MaterialTheme.colorScheme.primary)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Glyph(statusIcon, Modifier.size(18.dp), tint = statusColor)
                        Text(status, style = MaterialTheme.typography.titleMedium, color = statusColor)
                    }
                    if (show) {
                        CopyValue(stringResource(R.string.device_id), device.id)
                        CopyValue(stringResource(if (review) R.string.issued_fingerprint else R.string.device_fingerprint), device.fingerprint)
                        if (review) {
                            if (device.banned || device.revoked) Detail(stringResource(R.string.inactive_device))
                            TextButton({ remove = device.fingerprint }, Modifier.heightIn(min = 48.dp), enabled = state.idle) {
                                Text(stringResource(R.string.remove_pairing_reminder))
                            }
                        }
                        if (state.revocable(device)) {
                            TextButton({ revoke = device }, Modifier.heightIn(min = 48.dp), enabled = state.canChangeDevices,
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                Text(stringResource(R.string.revoke))
                            }
                        }
                    } else Text(stringResource(R.string.device_prefix, device.id.take(12)), fontFamily = FontFamily.Monospace)
                    TextButton({ show = !show }, Modifier.heightIn(min = 48.dp)) {
                        Text(if (show) stringResource(R.string.collapse) else stringResource(R.string.details))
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
