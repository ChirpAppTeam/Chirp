package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat

/** Simulate retryable permission denial without displaying or changing any system permission. */
internal class RationaleHost : ComponentActivity() {
    var granted = false
    var rationale = true
    override fun checkPermission(permission: String, pid: Int, uid: Int) = checkSelfPermission(permission)
    override fun checkSelfPermission(permission: String) = if (granted) android.content.pm.PackageManager.PERMISSION_GRANTED
        else android.content.pm.PackageManager.PERMISSION_DENIED
    override fun shouldShowRequestPermissionRationale(permission: String) = rationale
}

internal class DelayedPermission : ActivityResultRegistryOwner {
    val codes = mutableListOf<Int>()
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
            input: I, options: ActivityOptionsCompat?) {
            check(contract is ActivityResultContracts.RequestPermission && input == android.Manifest.permission.RECORD_AUDIO)
            codes += requestCode
        }
    }
}

internal class DeniedPermission(private val requested: () -> Unit = {}) : ActivityResultRegistryOwner {
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
            input: I, options: ActivityOptionsCompat?) {
            check(contract is ActivityResultContracts.RequestPermission)
            requested()
            check(dispatchResult(requestCode, false))
        }
    }
}
