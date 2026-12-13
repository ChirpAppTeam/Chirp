package cn.youzifeile.chirp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import cn.youzifeile.chirp.data.CACHE_LIMIT
import cn.youzifeile.chirp.data.FILE_LIMIT
import cn.youzifeile.chirp.data.IMAGE_LIMIT
import java.text.NumberFormat
import java.util.Locale

private const val KIB = 1024L
private const val MIB = KIB * 1024
private const val GIB = MIB * 1024
private val limits = longArrayOf(IMAGE_LIMIT, FILE_LIMIT, CACHE_LIMIT)

// Use the same units as the file picker, preview and room quota policies.
internal fun formatFileSize(bytes: Long, locale: Locale): String {
    val format = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
    if (bytes < KIB) return "${format.format(bytes)} B"
    if (bytes < MIB) return "${format.format(bytes.toDouble() / KIB)} KiB"
    if (bytes >= GIB) return "${format.format(bytes.toDouble() / GIB)} GiB"
    val size = format.format(bytes.toDouble() / MIB)
    // One byte matters when a control is disabled. Don't round across a policy boundary.
    for (limit in limits) {
        if (bytes != limit && size == format.format(limit / MIB)) {
            return if (bytes > limit) "> $size MiB" else "< $size MiB"
        }
    }
    return "$size MiB"
}

@Composable
internal fun fileSizeLabel(bytes: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(bytes, locale) { formatFileSize(bytes, locale) }
}
