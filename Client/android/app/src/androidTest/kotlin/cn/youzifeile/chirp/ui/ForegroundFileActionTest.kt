package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test

/** Keep a simulated transfer outstanding while the screen or the request changes. */
class ForegroundFileActionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val requested = CompletableDeferred<Unit>()
    private val download = CompletableDeferred<Boolean>()
    private var revision by mutableStateOf(0L)
    private var covered by mutableStateOf(false)
    private var pending by mutableStateOf(true)
    private var deliveries = 0

    private fun open() {
        compose.waitUntil(5_000) { compose.activity.hasWindowFocus() }
        compose.setContent {
            key(revision) {
                if (pending) AwaitFileAction(
                    prepare = { requested.complete(Unit); download.await() },
                    deliver = { deliveries++ },
                    clear = { pending = false },
                )
            }
            if (covered) Dialog(onDismissRequest = {}) { Text("Cover") }
        }
        compose.waitUntil(5_000) { requested.isCompleted }
    }

    private fun finish(expected: Int, success: Boolean = true) {
        download.complete(success)
        compose.waitUntil(5_000) { !pending }
        compose.runOnIdle { check(deliveries == expected) }
    }

    @Test fun verifiedFileOpensOnce() {
        open()
        finish(1)
    }

    @Test fun missingFileDoesNotOpen() {
        open()
        finish(0, success = false)
    }

    @Test fun backgroundAndResumeDoNotReopenTheSystemPicker() {
        open()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        finish(0)
    }

    @Test fun clearingTheCacheDisposesTheOldRequest() {
        open()
        compose.runOnIdle { revision++; pending = false }
        compose.waitForIdle()
        finish(0)
    }

    @Test fun aCoveringWindowCancelsPendingPreviewEvenIfItIsDismissed() {
        open()
        compose.runOnIdle { covered = true }
        compose.waitUntil(5_000) { !pending }
        compose.runOnIdle { covered = false }
        compose.waitForIdle()
        finish(0)
    }
}
