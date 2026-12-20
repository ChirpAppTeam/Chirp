package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.Site

// Site, verification and pairing links contain case-sensitive, URL-safe values.
internal val codeKeyboardOptions = KeyboardOptions(
    capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
    keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done,
)

/** Only the explicit Paste button reads the system clipboard. Never echo an unrelated clip. */
internal fun pastedSiteCode(text: CharSequence?): String? {
    if (text == null || text.length !in 1..4096) return null
    val link = text.toString().trim()
    return link.takeIf { runCatching { Site.parse(it) }.isSuccess }
}

@Composable
internal fun Connect(activity: ComponentActivity, state: MainState, model: MainViewModel) {
    val site = state.proposed
    if (site != null) {
        key(site) {
            val request = rememberLocalNetwork(activity) { model.useSite(site) }
            BackHandler(state.idle, model::cancelSite)
            SitePreview(site, state.idle, model::cancelSite, request.denied) {
                if (site.needsLocalAccess && !activity.hasLocalAccess()) request.ask() else model.useSite(site)
            }
        }
        return
    }
    if (state.lastLogin != null) {
        BackHandler(state.idle) { model.showSiteChooser(false) }
        TextButton({ model.showSiteChooser(false) }, enabled = state.idle,
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
            Glyph(R.drawable.ic_back, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.back_to_saved_login))
        }
    }
    ItemHeading(stringResource(R.string.connect_title), stringResource(R.string.connect_help))
    val knownSites = state.sites.ifEmpty { listOfNotNull(state.site) }
    if (knownSites.isNotEmpty()) {
        val recent = knownSites.first()
        SettingsGroup(stringResource(R.string.recent_server)) {
            SettingRow(R.drawable.ic_lock, recent.authority, recent.rootFingerprint.take(18) + "…",
                { model.reviewSaved(recent) }, enabled = state.idle)
        }
        if (knownSites.size > 1) {
            SettingsGroup {
                SettingsDisclosure(R.drawable.ic_link, stringResource(R.string.other_servers), null) {
                    knownSites.drop(1).forEachIndexed { index, saved ->
                        if (index > 0) SettingsDivider()
                        SettingRow(R.drawable.ic_lock, saved.authority, saved.rootFingerprint.take(18) + "…",
                            { model.reviewSaved(saved) }, enabled = state.idle)
                    }
                }
            }
        }
    }
    ConnectionCodeEntry(
        input = state.siteInput,
        enabled = state.idle,
        edit = model::manualSite,
        submit = model::offerSite,
        paste = {
            val text = runCatching {
                val clip = activity.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                pastedSiteCode(clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text)
            }.getOrNull()
            if (text == null) model.report("INVALID_CODE") else model.manualSite(text)
        },
    )
    ScanButtons(activity, stringResource(R.string.scan_site), state.idle, model::offerSite, model::editSite)
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Note(R.drawable.ic_lock, stringResource(R.string.room_encryption))
        Note(R.drawable.ic_shield, stringResource(R.string.post_quantum_encryption))
    }
}

@Composable
internal fun ConnectionCodeEntry(
    input: String,
    enabled: Boolean,
    edit: (String) -> Unit,
    submit: (String) -> Unit,
    paste: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val entry = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val valid = remember(input) { input.isNotBlank() && runCatching { Site.parse(input) }.isSuccess }
    val incorrect = input.isNotBlank() && !valid
    fun inspect() {
        if (valid && enabled) {
            focus.clearFocus()
            submit(input)
        }
    }
    FieldsWithActions(12.dp) {
        OutlinedTextField(
            value = input,
            onValueChange = edit,
            modifier = Modifier.fillMaxWidth().focusRequester(entry),
            label = { Text(stringResource(R.string.connection_code)) },
            placeholder = { Text("chirp://connect?…") },
            minLines = 2,
            maxLines = 4,
            shape = MaterialTheme.shapes.large,
            enabled = enabled,
            isError = incorrect,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = codeKeyboardOptions,
            keyboardActions = KeyboardActions(onDone = { inspect() }),
            supportingText = if (incorrect) ({ Text(stringResource(R.string.invalid_site_code)) }) else null,
            trailingIcon = {
                if (input.isEmpty()) TextButton(paste, enabled = enabled) { Text(stringResource(R.string.paste)) }
                else IconButton({
                    edit("")
                    entry.requestFocus()
                    keyboard?.show()
                }, enabled = enabled) {
                    Glyph(R.drawable.ic_close, label = stringResource(R.string.clear_input))
                }
            },
        )
        WideButton(stringResource(R.string.check_site), R.drawable.ic_link, enabled = enabled && valid) { inspect() }
    }
}

@Composable
internal fun SitePreview(site: Site, enabled: Boolean, change: () -> Unit, localAccessDenied: Boolean = false, connect: () -> Unit) {
    ItemHeading(stringResource(R.string.check_site), stringResource(R.string.confirm_origin))
    SettingsCard(containerColor = MaterialTheme.colorScheme.primaryContainer) {
        Note(R.drawable.ic_link, stringResource(R.string.site_address))
        SelectionContainer { Text(site.authority, style = MaterialTheme.typography.titleLarge) }
        if (site.origin != "https://${site.authority}") {
            SelectionContainer { Detail(site.origin) }
        }
    }
    SettingsGroup {
        SettingsDisclosure(R.drawable.ic_fingerprint, stringResource(R.string.check_root), null) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Detail(stringResource(R.string.root_value_help))
                CopyValue(stringResource(R.string.root_pin), site.rootFingerprint, grouped = false)
                CopyValue(stringResource(R.string.site_id), site.invitationID, grouped = false)
            }
        }
    }
    if (localAccessDenied) Notice(stringResource(R.string.lan_connection_denied), icon = R.drawable.ic_link)
    WideButton(stringResource(R.string.connect), R.drawable.ic_lock, enabled = enabled, click = connect)
    TextButton(change, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(R.string.change_connection_code)) }
}

@Composable
internal fun SiteDetails(site: Site) {
    CopyValue(stringResource(R.string.site_address), site.origin, grouped = false)
    CopyValue(stringResource(R.string.site_id), site.invitationID, grouped = false)
    CopyValue(stringResource(R.string.root_pin), site.rootFingerprint, grouped = false)
}
