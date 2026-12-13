package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.ChirpException
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ProfileDraftTest {
    @Test fun assignedNameIsNotResubmittedAfterAnAvatarFailure() = runTest {
        var draft = ProfileDraft(name = " Pine ", removing = true)
        val names = mutableListOf<String>()
        val failed = runCatching {
            draft.save("Birch", { names.add(it) }, { throw IOException() }) { draft = it }
        }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertTrue(draft.nameSaved && draft.removing)
        assertNull(draft.name)
        assertFalse(draft.stage().nameSaved)
        var deleted = false
        draft.save("Pine 2", { names.add(it) }, { deleted = it == null }) { draft = it }
        assertEquals(listOf("Pine"), names)
        assertTrue(deleted)
        assertEquals(ProfileDraft(), draft)
    }

    @Test fun aNoOpEditFollowsTheLatestProfileEvenOnRetry() = runTest {
        var draft = ProfileDraft(name = " Birch  ", removing = true)
        val failure = runCatching {
            draft.save("Birch", { fail() }, { throw IOException() }) { draft = it }
        }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertNull(draft.name)
        assertFalse(draft.nameSaved)
        draft.save("Changed", { fail() }, { assertNull(it) }) { draft = it }
        assertFalse(draft.changes("Changed"))
    }

    @Test fun aRejectedNameNeverAttemptsTheAvatarWrite() = runTest {
        val invalid = ProfileDraft(name = "  ", removing = true)
        val failure = runCatching { invalid.save("Oak", { fail() }, { fail() }) { fail() } }
        assertEquals("INVALID_NAME", (failure.exceptionOrNull() as ChirpException).code)
        val failed = runCatching { invalid.copy(name = "Pine").save("Oak", { throw IOException() }, { fail() }) { fail() } }
        assertTrue(failed.exceptionOrNull() is IOException)
    }
}
