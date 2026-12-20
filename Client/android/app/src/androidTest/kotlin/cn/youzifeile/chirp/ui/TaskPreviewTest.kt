package cn.youzifeile.chirp.ui

import android.app.Dialog
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import cn.youzifeile.chirp.TaskPreview
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TaskPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun onlyCommittedArtworkCanBecomeTheSavedTaskCard() {
        compose.setContent { Text("Private page") }
        val activity = compose.activity
        val decor = activity.window.decorView
        val page = decor.findViewById<View>(android.R.id.content)
        val sheet = compose.runOnIdle {
            Dialog(activity).apply {
                setContentView(TextView(activity).apply { text = "Private dialog" })
                show()
            }
        }
        val dialog = checkNotNull(sheet.window).decorView
        val body = dialog.findViewById<View>(android.R.id.content)
        val dim = checkNotNull(sheet.window).attributes.dimAmount
        val states = mutableListOf<Boolean>()
        val ready = CountDownLatch(1)
        val preview = compose.runOnIdle {
            TaskPreview(decor) { allowed ->
                // Even the callback disabling capture must run before content reappears.
                assertEquals(View.INVISIBLE, page.visibility)
                assertEquals(View.INVISIBLE, body.visibility)
                states += allowed
                if (allowed) ready.countDown()
            }
        }
        try {
            compose.waitUntil(5_000) { dialog.hasWindowFocus() }
            compose.runOnIdle {
                preview.update()
                assertTrue(page.isShown && body.isShown)
                preview.setActive(false)
                assertFalse(page.isShown || body.isShown)
                assertEquals(0f, checkNotNull(sheet.window).attributes.dimAmount, 0f)
                assertTrue(states.isEmpty())
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            compose.runOnIdle {
                preview.checkingOnWake(true)
                preview.setActive(true)
                assertEquals(listOf(true, false), states)
                assertFalse(page.isShown || body.isShown)
                preview.setWelcome(dialog)
                assertTrue(body.isShown)
                assertFalse(page.isShown)
                preview.checkingOnWake(false)
                assertTrue(page.isShown && body.isShown)
                assertEquals(dim, checkNotNull(sheet.window).attributes.dimAmount, 0f)
            }
        } finally {
            compose.runOnUiThread {
                preview.close()
                sheet.dismiss()
            }
        }
    }

    @Test fun returningBeforeTheCoverDrawsCancelsThePendingCapture() {
        compose.setContent { Text("Private page") }
        val decor = compose.activity.window.decorView
        val states = mutableListOf<Boolean>()
        val frame = CountDownLatch(1)
        compose.waitUntil(5_000) { decor.hasWindowFocus() }
        val preview = compose.runOnIdle {
            TaskPreview(decor) { states += it }.apply {
                setActive(false)
                setActive(true)
                decor.viewTreeObserver.registerFrameCommitCallback { frame.countDown() }
                decor.invalidate()
            }
        }
        try {
            assertTrue(frame.await(5, TimeUnit.SECONDS))
            compose.runOnIdle {
                assertTrue(states.isEmpty())
                assertTrue(decor.findViewById<View>(android.R.id.content).isShown)
            }
        } finally {
            compose.runOnUiThread { preview.close() }
        }
    }

    @Test fun privacyCoverFollowsExplicitLightAndDarkThemeWhileHidingContent() {
        compose.setContent { Text("Private page") }
        val decor = compose.activity.window.decorView
        val page = decor.findViewById<View>(android.R.id.content)
        val states = mutableListOf<Boolean>()
        val ready = CountDownLatch(1)
        compose.waitUntil(5_000) { decor.hasWindowFocus() }
        val preview = compose.runOnIdle {
            TaskPreview(decor) { allowed ->
                assertEquals(View.INVISIBLE, page.visibility)
                states += allowed
                if (allowed) ready.countDown()
            }
        }
        try {
            compose.runOnIdle {
                preview.setDark(true)
                preview.setActive(false)
                assertFalse(page.isShown)
                preview.setDark(false)
                assertFalse(page.isShown)
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            compose.runOnIdle {
                preview.setActive(true)
                assertEquals(listOf(true, false), states)
                assertTrue(page.isShown)
            }
        } finally {
            compose.runOnUiThread { preview.close() }
        }
    }
}
