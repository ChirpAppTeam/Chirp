package cn.youzifeile.chirp.ui

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.media.CallMicrophone
import cn.youzifeile.chirp.media.MicrophoneAccess
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in only. Clean API 35 AVD, reset permission flags between scenarios.
 * The framework dialog is real. This activity has no room, recorder or identity. */
class CallPermissionSystemTest {
    @Test fun firstPrompt() {
        val choice = InstrumentationRegistry.getArguments().getString("chirpMicPrompt")
        assumeTrue(choice in listOf("allow", "deny", "cancel", "fixed"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT == 35)
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        fun granted() = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        check(!granted())
        val result = LinkedBlockingQueue<MicrophoneAccess>()
        val ticket = CallMicrophone.Permission("test", choice != "fixed")
        val visible = mutableStateOf(true)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    if (visible.value) CallPermission(activity, ticket, { visible.value }) {
                        check(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                        result.add(it)
                        visible.value = false
                    }
                }
            }
            if (choice == "fixed") {
                check(result.poll(5, TimeUnit.SECONDS) == MicrophoneAccess.Settings && !granted())
                return@use
            }
            val button = if (choice == "deny") "permission_deny_button" else "permission_allow_foreground_only_button"
            val end = SystemClock.elapsedRealtime() + 10_000
            val automation = instrumentation.uiAutomation
            while (true) {
                check(SystemClock.elapsedRealtime() < end) { "Microphone permission prompt missing" }
                val root = automation.rootInActiveWindow
                val node = root?.findAccessibilityNodeInfosByViewId("com.android.permissioncontroller:id/$button")
                    ?.singleOrNull { it.isVisibleToUser && it.isEnabled }
                if (node != null) {
                    if (choice == "cancel") instrumentation.runOnMainSync { visible.value = false }
                    check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    break
                }
                SystemClock.sleep(50)
            }
            if (choice == "cancel") {
                check(result.poll(2, TimeUnit.SECONDS) == null && granted())
            } else {
                val expected = if (choice == "deny") MicrophoneAccess.Denied else MicrophoneAccess.Granted
                check(result.poll(5, TimeUnit.SECONDS) == expected && granted() == (choice == "allow"))
            }
            check(result.isEmpty())
        }
    }
}
