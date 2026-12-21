package cn.youzifeile.chirp.ui

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The same foreground, viewport and input scenarios as Apple IOSInterfaceTests. */
class ChatInteractionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val sample = previewCall(verified = false)
    private val call = sample.second
    private val roster = sample.previewRoster()
    private val entry = checkNotNull(call.entryID)
    private val peer = call.chat.messages.first().author.entry

    @Test fun aCoveredConversationFollowsTheEndButReadsOnlyOnceUncovered() {
        var visible by mutableStateOf(false)
        var height by mutableStateOf(260.dp)
        var state by mutableStateOf(ChatState())
        val transcript = RoomChat(roster.place, roster.local, { roster }) { state = it }
        val read = mutableListOf<String>()
        repeat(24) { transcript.receive(peer, "Message $it") }
        compose.setContent {
            ChirpTheme {
                Box(Modifier.height(height)) {
                    MessageTranscript(entry, state, visible, {
                        read += it
                        transcript.markRead(it)
                    }) { message, _, _ -> Text(message.text) }
                }
            }
        }
        fun expectRead() = compose.runOnIdle {
            assertEquals(state.messages.last().id, read.lastOrNull())
            assertEquals(0, state.unread)
        }
        compose.runOnIdle {
            assertTrue(read.isEmpty())
            visible = true
        }
        expectRead()
        compose.runOnIdle { visible = false }
        compose.runOnIdle { transcript.receive(peer, "While a sheet covers the chat") }
        compose.runOnIdle { transcript.receive(peer, "Another message before dismissal") }
        compose.runOnIdle {
            assertEquals(1, read.size)
            assertEquals(2, state.unread)
            visible = true
        }
        expectRead()
        compose.runOnIdle { transcript.receive(peer, "Long message\n".repeat(70)) }
        expectRead()
        compose.runOnIdle { height = 168.dp }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(13)
        compose.runOnIdle { transcript.receive(peer, "Do not jump away from history") }
        compose.runOnIdle { visible = false }
        compose.runOnIdle { transcript.receive(peer, "Keep my place across a second sheet") }
        compose.runOnIdle { visible = true }
        compose.runOnIdle {
            assertEquals(3, read.size)
            assertEquals(2, state.unread)
        }
        compose.onNodeWithText(compose.activity.getString(R.string.unread_count, 2)).performClick()
        expectRead()
        compose.runOnIdle { assertEquals(4, read.size) }
    }

    @Test fun aSliverOfTheBubbleWaitsForMoreSpaceAndBottomPaddingDoesNotBreakFollowing() {
        var height by mutableStateOf(30.dp)
        var state by mutableStateOf(ChatState())
        val transcript = RoomChat(roster.place, roster.local, { roster }) { state = it }
        repeat(18) { transcript.receive(peer, "Message $it") }
        val read = mutableListOf<String>()
        compose.setContent {
            ChirpTheme {
                Box(Modifier.height(height)) {
                    MessageTranscript(entry, state, true, {
                        read += it
                        transcript.markRead(it)
                    }) { message, _, _ -> Text(message.text, Modifier.height(48.dp)) }
                }
            }
        }
        compose.runOnIdle {
            assertTrue(read.isEmpty())
            height = 230.dp
        }
        compose.runOnIdle { assertEquals(listOf(state.messages.last().id), read) }
        val list = compose.onNode(hasScrollToIndexAction())
        val partialGap = with(compose.density) { 8.dp.toPx() }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, partialGap) }
        val range = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        compose.runOnIdle { assertTrue(range.value() > 0f) }
        compose.onNodeWithText(compose.activity.getString(R.string.latest)).assertDoesNotExist()
        compose.runOnIdle { transcript.receive(peer, "Still at the end") }
        compose.runOnIdle {
            assertEquals(2, read.size)
            assertEquals(state.messages.last().id, read.last())
            assertEquals(0, state.unread)
        }
        compose.onNodeWithText("Still at the end").assertIsDisplayed()
    }

    @Test fun clippingHistoryAndRejectingOneExtraByteKeepTheRecoverableDraft() {
        var current by mutableStateOf(call.copy(chat = ChatState()))
        val transcript = RoomChat(roster.place, roster.local, { roster }) { current = current.copy(chat = it) }
        repeat(1001) { transcript.receive(peer, "Message $it") }
        val limit = "海".repeat(1365) + "!"
        transcript.edit(limit, call.audience)
        val outgoing = transcript.start(checkNotNull(call.audience))
        transcript.finish(outgoing, sent = false)
        assertEquals("Message 2", current.chat.messages.first().text)
        assertEquals(1000, current.chat.messages.size)
        assertTrue(current.chat.trimmed)
        transcript.restore(outgoing.id)
        compose.setContent {
            ChirpTheme {
                ChatEditor(entry, current.chat, Modifier, { transcript.edit(it, current.audience) }) {}
            }
        }
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement(limit + "!")
        compose.runOnIdle {
            assertEquals(limit, current.chat.draft)
            assertFalse(current.canSendChat)
            assertTrue(current.chat.rejected)
        }
        field.performTextReplacement(limit.dropLast(1))
        field.performTextReplacement(limit)
        compose.runOnIdle {
            assertTrue(current.canSendChat)
            assertEquals(limit, current.chat.draft)
        }
    }

    @Test fun composingTextAndTheInputConnectionSurviveKeyRotation() {
        var current by mutableStateOf(call.copy(chat = ChatState()))
        val transcript = RoomChat(roster.place, roster.local, { roster }) { current = current.copy(chat = it) }
        transcript.edit("等你", call.audience)
        var requests = 0
        var composing = false
        // Use the actual field's single input connection. Creating a second connection
        // next to a running keyboard lets that keyboard finish our composition.
        var input: InputConnection? = null
        val ime = PlatformTextInputInterceptor { request, _ ->
            val connection = request.createInputConnection(EditorInfo())
            input = connection
            try {
                awaitCancellation()
            } finally {
                input = null
                connection.closeConnection()
            }
        }
        compose.setContent {
            ChirpTheme {
                InterceptPlatformTextInput(ime) {
                    val sample = current
                    ChatEditor(entry, sample.chat, Modifier, { transcript.edit(it, sample.audience) },
                        composition = { composing = it }) {
                        if (sample.canSendChat) requests++
                    }
                }
            }
        }
        val field = compose.onNode(hasSetTextAction())
        field.performClick().assertIsFocused()
        val connection = compose.runOnIdle {
            checkNotNull(input).also {
                check(it.setSelection(2, 2))
                check(it.setComposingText("lai", 1))
            }
        }
        field.assertTextContains("等你lai")
        val enterKeys = listOf(Key.Enter, Key.NumPadEnter)
        for (key in enterKeys) {
            field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(key) } }
            field.assertTextContains("等你lai")
        }
        compose.runOnIdle {
            assertTrue(composing)
            assertEquals(0, requests)
            current = current.copy(phase = CallPhase.Securing, audience = null)
        }
        field.assertIsFocused()
        compose.runOnIdle {
            assertFalse(current.canSendChat)
            assertSame(connection, input)
            check(connection.commitText("来", 1))
        }
        field.assertTextContains("等你来")
        compose.runOnIdle {
            assertFalse(composing)
            assertEquals(call.audience, current.chat.draftFor)
            current = current.copy(phase = CallPhase.Connected, audience = call.audience)
        }
        field.assertIsFocused().assertTextContains("等你来")
        for ((index, key) in enterKeys.withIndex()) {
            // Hold past the repeat threshold. Only the initial key down can send.
            field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(key, pressDurationMillis = 700) } }
            compose.runOnIdle {
                assertEquals(index + 1, requests)
                assertEquals("等你来", current.chat.draft)
            }
        }
        for (key in enterKeys) field.performKeyInput { pressKey(key) }
        compose.runOnIdle {
            assertEquals(2, requests)
            assertEquals("等你来\n\n", current.chat.draft)
        }
    }
}
