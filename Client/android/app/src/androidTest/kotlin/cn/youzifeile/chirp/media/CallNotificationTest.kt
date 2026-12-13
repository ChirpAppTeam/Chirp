package cn.youzifeile.chirp.media

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cn.youzifeile.chirp.R
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Inspect synthetic notices without posting one, calling Telecom or starting capture. */
class CallNotificationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val active = CallState(phase = CallPhase.Connected, entryID = "test", chatVisible = true,
        micRequested = true, micOn = true)
    private fun notice(state: CallState, id: String) = state.notification().build(context, id)

    @Test fun muteIsOneWayAndNotificationActionsAreIsolatedFromOtherAdmissions() {
        val id = UUID.randomUUID().toString()
        val other = UUID.randomUUID().toString()
        val microphone = notice(active, id)
        val muted = notice(active.withSystemMute(true), id)
        val rejoined = notice(active, other)
        val pending = notice(active.copy(micOn = false, micChanging = true), id)
        val off = context.getString(R.string.mute)
        val on = context.getString(R.string.unmute)
        fun mute(action: Notification) = action.actions.single { it.title.toString() == off }.actionIntent
        try {
            for (call in listOf(microphone, muted, rejoined, pending)) {
                assertEquals(Notification.CATEGORY_CALL, call.category)
                assertEquals(context.getString(R.string.call_notice_title),
                    call.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
                assertEquals(Notification.VISIBILITY_PRIVATE, call.visibility)
                assertTrue(call.contentIntent.isImmutable && call.contentIntent.isActivity)
                assertTrue(call.actions.all { it.actionIntent.isService && it.actionIntent.isImmutable })
                assertTrue(call.actions.none { it.title.toString() == on })
            }
            assertEquals(2, microphone.actions.size)
            assertEquals(1, muted.actions.size)
            assertEquals(mute(microphone), mute(pending))
            assertNotEquals(mute(microphone), mute(rejoined))
            assertNotEquals(mute(microphone), muted.actions.single().actionIntent)
            assertTrue(microphone.actions.any { it.actionIntent == muted.actions.single().actionIntent })
            assertNotEquals(microphone.contentIntent, rejoined.contentIntent)
        } finally {
            for (call in listOf(microphone, rejoined)) {
                call.contentIntent.cancel()
                call.actions.forEach { it.actionIntent.cancel() }
            }
        }
    }
}
