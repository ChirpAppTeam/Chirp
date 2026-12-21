package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.Site

// Site connection codes are case-sensitive.
private val codeKeyboardOptions = KeyboardOptions(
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
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.connect_title), Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        Text(stringResource(R.string.connect_help), style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScanButtons(activity, stringResource(R.string.scan_site), state.idle, model::offerSite,
            onBegin = model::editSite, onEnterCode = { model.manualSite("") })
    }
    Box(Modifier.fillMaxWidth().padding(top = 12.dp), contentAlignment = Alignment.Center) {
        Note(R.drawable.ic_shield, stringResource(R.string.room_encryption))
    }
    // Only an explicit tap (or the IME action) may start a connection.
    // Scanned codes and incoming links still open the review screen.
    fun connectSelection(candidate: Site) {
        if (!candidate.needsLocalAccess || activity.hasLocalAccess()) model.useSite(candidate)
    }
    fun savedSite(candidate: Site) {
        if (model.reviewSaved(candidate)) connectSelection(candidate)
    }
    val knownSites = state.sites.ifEmpty { listOfNotNull(state.site) }
    if (knownSites.isNotEmpty()) {
        val recent = knownSites.first()
        SettingsGroup(stringResource(R.string.recent_server)) {
            SettingRow(R.drawable.ic_shield, recent.authority, stringResource(R.string.verified_site),
                { savedSite(recent) }, enabled = state.idle, tone = ChirpTone.Mint)
        }
        if (knownSites.size > 1) {
            SettingsGroup {
                SettingsDisclosure(R.drawable.ic_link, stringResource(R.string.other_servers), null, tone = ChirpTone.Neutral) {
                    knownSites.drop(1).forEachIndexed { index, saved ->
                        if (index > 0) SettingsDivider()
                        SettingRow(R.drawable.ic_shield, saved.authority, stringResource(R.string.verified_site),
                            { savedSite(saved) }, enabled = state.idle, tone = ChirpTone.Mint)
                    }
                }
            }
        }
    }
    if (state.siteInput != null) ConnectionCodeDialog(
        input = state.siteInput,
        enabled = state.idle,
        edit = model::manualSite,
        dismiss = { model.manualSite(null) },
        submit = { raw -> model.selectEnteredSite(raw)?.let(::connectSelection) },
        paste = {
            val text = runCatching {
                val clip = activity.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                pastedSiteCode(clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text)
            }.getOrNull()
            if (text == null) model.report("INVALID_CODE") else model.manualSite(text)
        },
    )
}

@Composable
private fun ConnectionCodeDialog(
    input: String,
    enabled: Boolean,
    edit: (String) -> Unit,
    dismiss: () -> Unit,
    submit: (String) -> Unit,
    paste: () -> Unit,
) {
    val candidate = remember(input) { runCatching { Site.parse(input) }.getOrNull() }
    val valid = candidate != null
    val incorrect = input.isNotBlank() && !valid
    fun inspect() {
        if (valid && enabled) submit(input)
    }
    Decision(
        title = stringResource(R.string.enter_connection_code),
        action = stringResource(R.string.check_site),
        dismiss = dismiss,
        confirm = ::inspect,
        enabled = enabled && valid,
        icon = R.drawable.ic_link,
    ) {
        val entry = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(entry) { entry.requestFocus() }
        OutlinedTextField(
            value = input,
            onValueChange = edit,
            modifier = Modifier.fillMaxWidth().focusRequester(entry),
            label = { Text(stringResource(R.string.connection_code)) },
            placeholder = { Text("chirp://connect?…") },
            minLines = 2,
            maxLines = 4,
            shape = MaterialTheme.shapes.medium,
            colors = chirpInputColors(),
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
        if (candidate != null) key(candidate) {
            SettingsGroup {
                SettingsDisclosure(R.drawable.ic_info, stringResource(R.string.check_root), candidate.authority, tone = ChirpTone.Neutral) {
                    SiteDetails(candidate)
                }
            }
        }
    }
}

@Composable
internal fun SitePreview(site: Site, enabled: Boolean, change: () -> Unit, localAccessDenied: Boolean = false, connect: () -> Unit) {
    val blue = LocalChirpTones.current.blue
    ItemHeading(stringResource(R.string.check_site), stringResource(R.string.confirm_origin))
    SettingsCard(
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        border = if (LocalChirpPalette.current.highContrast) BorderStroke(1.dp, blue.border) else null,
    ) {
        Note(R.drawable.ic_link, stringResource(R.string.site_address), color = blue.ink)
        SelectionContainer {
            Text(site.authority, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        if (site.origin != "https://${site.authority}") {
            SelectionContainer { Detail(site.origin) }
        }
    }
    SettingsGroup {
        SettingsDisclosure(R.drawable.ic_info, stringResource(R.string.check_root), null, tone = ChirpTone.Neutral) {
            Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
