@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.youzifeile.chirp.ui

import android.content.res.AssetManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.LogEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class LicenseBundle(@StringRes val label: Int, val assetPaths: List<String>) {
    Rust(R.string.license_rust, listOf("ThirdPartyNotices.txt")),
    LiveKit(
        R.string.license_livekit,
        listOf("licenses/livekit/LICENSE", "licenses/webrtc/LICENSE", "licenses/webrtc/PATENTS"),
    ),
    RNNoise(R.string.license_rnnoise, listOf("licenses/RNNoise-LICENSE.txt")),
    Android(R.string.license_android, listOf("licenses/AndroidNotices.txt")),
}

internal fun paginateLicenseText(text: String, maxChars: Int = 3200): List<String> {
    if (text.isEmpty()) return emptyList()
    val limit = maxChars.coerceAtLeast(256)
    val pages = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + limit, text.length)
        if (end < text.length) {
            val newline = text.lastIndexOf('\n', end - 1)
            if (newline >= start) end = newline + 1
            else if (Character.isHighSurrogate(text[end - 1])) end--
        }
        pages += text.substring(start, end)
        start = end
    }
    return pages
}

internal fun readLicenseBundle(assets: AssetManager, bundle: LicenseBundle): String =
    bundle.assetPaths.joinToString("\n\n" + "─".repeat(40) + "\n\n") { path ->
        assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText().trimEnd() }
    }

@Composable
internal fun LicensesScreen(back: () -> Unit) {
    LogScreen(LogEvent.licenses)
    val context = LocalContext.current
    var selected by remember { mutableStateOf(LicenseBundle.Rust) }
    var pages by remember { mutableStateOf<List<String>>(emptyList()) }
    var index by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(selected) {
        loading = true
        failed = false
        index = 0
        val loaded = withContext(Dispatchers.IO) {
            runCatching { paginateLicenseText(readLicenseBundle(context.assets, selected)) }
        }
        pages = loaded.getOrDefault(emptyList())
        failed = loaded.isFailure || pages.isEmpty()
        loading = false
    }

    SettingsPage(stringResource(R.string.open_source_licenses), back) {
        SettingsCard(title = stringResource(R.string.license_components)) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LicenseBundle.entries.forEach { bundle ->
                    FilterChip(
                        selected = selected == bundle,
                        onClick = { selected = bundle },
                        label = { Text(stringResource(bundle.label)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
        }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (failed) {
            Notice(
                stringResource(R.string.license_unavailable),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                isError = true,
            )
        } else {
            val safeIndex = index.coerceIn(0, pages.lastIndex)
            SettingsCard {
                if (pages.size > 1) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = { if (safeIndex > 0) index = safeIndex - 1 },
                            enabled = safeIndex > 0,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.license_previous)) }
                        Text(
                            stringResource(R.string.license_page, safeIndex + 1, pages.size),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        OutlinedButton(
                            onClick = { if (safeIndex + 1 < pages.size) index = safeIndex + 1 },
                            enabled = safeIndex + 1 < pages.size,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.license_next)) }
                    }
                    HorizontalDivider()
                }
                SelectionContainer {
                    Text(
                        pages[safeIndex],
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }
    }
}
