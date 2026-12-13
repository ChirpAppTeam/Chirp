package cn.youzifeile.chirp.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.youzifeile.chirp.data.Site
import okhttp3.HttpUrl.Companion.toHttpUrl

internal fun Context.hasLocalAccess() = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED

internal class LocalNetworkRequest(val granted: Boolean, val denied: Boolean, val ask: () -> Unit)

@Composable
internal fun rememberLocalNetwork(activity: ComponentActivity, onGranted: () -> Unit = {}): LocalNetworkRequest {
    var granted by remember(activity) { mutableStateOf(activity.hasLocalAccess()) }
    var denied by remember(activity) { mutableStateOf(false) }
    LifecycleResumeEffect(key1 = activity) {
        granted = activity.hasLocalAccess()
        if (granted) denied = false
        onPauseOrDispose {}
    }
    val ask = rememberPermission(activity, ChirpPermission.LocalNetwork, onRetryableDenial = {
        granted = false
        denied = true
    }) {
        granted = true
        denied = false
        onGranted()
    }
    return LocalNetworkRequest(granted, denied, ask)
}

/** Avoid a LAN prompt for public hosts. DNS names that resolve privately have a manual permission action. */
internal val Site.needsLocalAccess: Boolean
    get() {
        val host = origin.toHttpUrl().host
        if (host.endsWith(".local") || '.' !in host && ':' !in host) return true
        if (':' in host) return host.startsWith("fc") || host.startsWith("fd") ||
            host.take(3) in setOf("fe8", "fe9", "fea", "feb")
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4) return false
        val (a, b) = parts
        return a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 || a == 169 && b == 254
    }
