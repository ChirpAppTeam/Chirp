@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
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
    SettingsPage(stringResource(R.string.my_tab)) {
        MaintenanceNotice(state.maintenance)
        Surface({ open(Page.Profile) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.primaryContainer) {
            Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                UserAvatar(state, user.ref.account, size = 68)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(user.me.name, style = MaterialTheme.typography.headlineSmall)
                    SensitiveSelection { Text(site.authority, style = MaterialTheme.typography.bodyMedium) }
                    Text(stringResource(R.string.edit_profile), style = MaterialTheme.typography.labelLarge)
                }
                Glyph(R.drawable.ic_chevron)
            }
        }
        if (state.issuedUnavailable) {
            Banner(stringResource(R.string.issued_unavailable), stringResource(R.string.issued_unavailable_help), warning = true) {
                TextButton({ open(Page.Devices) }) { Text(stringResource(R.string.my_devices)) }
            }
        } else if (state.issued.isNotEmpty()) Banner(pluralStringResource(R.plurals.device_review, state.issued.size, state.issued.size), stringResource(R.string.review_devices_help), warning = true) {
            TextButton({ open(Page.Devices) }) { Text(stringResource(R.string.my_devices)) }
        }
        state.attempt?.let { attempt ->
            Banner(stringResource(R.string.check_pairing), stringResource(R.string.other_pairing), warning = true) {
                CopyValue(stringResource(R.string.device_id), attempt.device)
            }
        }
        SettingsGroup(stringResource(R.string.account_security)) {
            SettingRow(R.drawable.ic_fingerprint, stringResource(R.string.identity_details), stringResource(R.string.site_device), onClick = { identity = true })
            SettingsDivider()
            SettingRow(R.drawable.ic_account, stringResource(R.string.my_devices), stringResource(R.string.devices_caption), onClick = { open(Page.Devices) })
            if (user.admin) {
                SettingsDivider()
                SettingRow(R.drawable.ic_tune, stringResource(R.string.administration), stringResource(R.string.admin_caption), onClick = manage)
            }
        }
        CertificateNotice(user)
        PreferenceGroups(activity, state, model, open, inCall, closingAudio)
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
            Text(stringResource(if (inCall) R.string.logout_confirm else R.string.logout_info))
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
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PreferenceGroups(activity, state, model, open)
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
private fun PreferenceGroups(
    activity: ComponentActivity, state: MainState, model: MainViewModel, open: (Page) -> Unit, inCall: Boolean = false,
    closingAudio: String? = null,
) {
    SettingsGroup(stringResource(R.string.app_settings)) {
        SettingRow(R.drawable.ic_speaker, stringResource(R.string.audio_settings),
            closingAudio ?: stringResource(if (inCall) R.string.in_call_audio_settings else R.string.local_test),
            onClick = { open(Page.Audio) }, enabled = closingAudio == null)
        SettingsDivider()
        LanguageSetting(activity)
        SettingsDivider()
        SettingSwitchRow(R.drawable.ic_palette, stringResource(R.string.dynamic_color), state.dynamicColor, model::dynamicColor)
        SettingsDivider()
        SettingRow(R.drawable.ic_attach, stringResource(R.string.storage_cache), onClick = { open(Page.Storage) })
        SettingsDivider()
        LogSettingsRow { open(Page.Logs) }
        if (Build.VERSION.SDK_INT >= 37) {
            SettingsDivider()
            LocalNetworkRow(activity)
        }
    }
    AboutChirpSection {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, PROJECT_REPOSITORY_URL.toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            model.report("BROWSER_MISSING")
        } catch (_: SecurityException) {
            model.report("BROWSER_MISSING")
        }
    }
}

@Composable
private fun AboutChirpSection(openProject: () -> Unit) {
    val detail = MaterialTheme.typography.bodyMedium
    SettingsGroup(stringResource(R.string.about)) {
        SettingRow(R.drawable.ic_chirp_avatar, stringResource(R.string.client_version),
            "${BuildConfig.VERSION_NAME} (${BuildConfig.CLIENT_BUILD})", supportingSelectable = true, fullColor = true,
            supportingStyle = detail.copy(fontFeatureSettings = "tnum"))
        SettingsDivider()
        SettingRow(R.drawable.ic_github, stringResource(R.string.project_link), stringResource(R.string.app_name),
            onClick = openProject, supportingColor = MaterialTheme.colorScheme.primary,
            supportingStyle = detail.copy(fontWeight = FontWeight.SemiBold),
            onClickLabel = stringResource(R.string.view_project_on_github))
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
        TextButton(refresh.action, enabled = refresh.enabled) { Text(stringResource(R.string.refresh)) }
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
                if (code.isNotBlank()) Button({ model.authorizeDevice(code) },
                    enabled = state.clock.ready && state.canChangeDevices) { Text(stringResource(R.string.continue_label)) }
            }
        }
        if (state.issuedUnavailable) {
            Banner(stringResource(R.string.issued_unavailable), stringResource(R.string.issued_unavailable_help), warning = true) {
                TextButton(refresh.action, enabled = refresh.enabled) { Text(stringResource(R.string.refresh)) }
            }
        }
        if (state.issued.isNotEmpty()) {
            if (!state.issuedUnavailable)
                Banner(pluralStringResource(R.plurals.device_review, state.issued.size, state.issued.size), stringResource(R.string.review_devices_help), warning = true)
            // Registered devices have a single entry below with both review and device actions.
            for (fingerprint in state.issued.filter { key -> state.devices.orEmpty().none { it.fingerprint == key } }) SettingsCard {
                CopyValue(stringResource(R.string.issued_fingerprint), fingerprint)
                Detail(stringResource(if (state.devices == null) R.string.refresh_review else R.string.not_registered))
                TextButton({ remove = fingerprint }, enabled = state.devices != null && state.idle) { Text(stringResource(R.string.remove_pairing_reminder)) }
            }
        }
        SectionHeading(stringResource(R.string.site_devices))
        if (state.devices == null && refresh.enabled) OutlinedButton(refresh.action) { Text(stringResource(R.string.refresh)) }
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
                    val status = when {
                        device.banned -> stringResource(R.string.banned)
                        device.revoked -> stringResource(R.string.revoked)
                        own -> stringResource(R.string.this_device)
                        review -> stringResource(R.string.check_delivery)
                        else -> stringResource(R.string.registered)
                    }
                    Text(status, style = MaterialTheme.typography.titleMedium,
                        color = if (device.banned || device.revoked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    if (show) {
                        CopyValue(stringResource(R.string.device_id), device.id)
                        CopyValue(stringResource(if (review) R.string.issued_fingerprint else R.string.device_fingerprint), device.fingerprint)
                        if (review) {
                            if (device.banned || device.revoked) Detail(stringResource(R.string.inactive_device))
                            TextButton({ remove = device.fingerprint }, enabled = state.idle) {
                                Text(stringResource(R.string.remove_pairing_reminder))
                            }
                        }
                        if (state.revocable(device)) {
                            TextButton({ revoke = device }, enabled = state.canChangeDevices,
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                Text(stringResource(R.string.revoke))
                            }
                        }
                    } else Text(stringResource(R.string.device_prefix, device.id.take(12)), fontFamily = FontFamily.Monospace)
                    TextButton({ show = !show }) { Text(if (show) stringResource(R.string.collapse) else stringResource(R.string.details)) }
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
        }, enabled = state.canChangeDevices && state.revocable(target), danger = true) {
            state.site?.let { site -> SensitiveSelection { Note(R.drawable.ic_link, site.authority) } }
            Text(stringResource(R.string.revoke_consequence))
            CopyValue(stringResource(R.string.device_id), target.id)
            CopyValue(stringResource(R.string.device_fingerprint), target.fingerprint)
        }
    }
}
