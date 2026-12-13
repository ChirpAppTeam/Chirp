package cn.youzifeile.chirp.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import javax.crypto.Cipher
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WindowApprovalTest {
    private class Window : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
        fun state(value: Lifecycle.State) { lifecycle.currentState = value }
    }

    private val dispatcher = StandardTestDispatcher()
    @Before fun setup() = Dispatchers.setMain(dispatcher)
    @After fun cleanup() = Dispatchers.resetMain()

    @Test fun promptRunsOnceAndCannotDeliverUntilItsOwnWindowResumes() = runTest(dispatcher) {
        val window = Window()
        window.state(Lifecycle.State.STARTED)
        val approval = CompletableDeferred<Cipher>()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var requests = 0
        val result = async {
            window.lifecycle.approveInWindow({ true }, { true }) { requests++; approval.await() }
        }
        runCurrent()
        assertEquals(0, requests)
        window.state(Lifecycle.State.RESUMED)
        runCurrent()
        assertEquals(1, requests)
        window.state(Lifecycle.State.STARTED)
        approval.complete(cipher)
        runCurrent()
        assertFalse(result.isCompleted)
        window.state(Lifecycle.State.RESUMED)
        assertSame(cipher, result.await())
        assertEquals(1, requests)
        assertEquals(0, window.lifecycle.observerCount)
    }

    @Test fun aDestroyedWindowCancelsItsPromptWithoutTransferringTheApproval() = runTest(dispatcher) {
        val window = Window().apply { state(Lifecycle.State.RESUMED) }
        var cancelled = false
        val result = async {
            window.lifecycle.approveInWindow({ true }, { true }) {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        runCurrent()
        window.state(Lifecycle.State.DESTROYED)
        Window().state(Lifecycle.State.RESUMED)
        assertNull(result.await())
        assertTrue(cancelled)
        assertEquals(0, window.lifecycle.observerCount)
    }

    @Test fun lockOrReplacementAfterTheDecisionDiscardsItAndParentCancellationPropagates() = runTest(dispatcher) {
        val window = Window().apply { state(Lifecycle.State.RESUMED) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var current = true
        assertNull(window.lifecycle.approveInWindow({ true }, { false }) { cipher })
        assertNull(window.lifecycle.approveInWindow({ current }, { true }) { current = false; cipher })
        assertNull(window.lifecycle.approveInWindow({ false }, { true }) { error("stale window opened a prompt") })
        val pending = launch { window.lifecycle.approveInWindow({ true }, { true }) { awaitCancellation() } }
        runCurrent()
        pending.cancelAndJoin()
        assertTrue(pending.isCancelled)
        assertEquals(0, window.lifecycle.observerCount)
    }
}
