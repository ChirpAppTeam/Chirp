package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalClearTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cancelledOrFailedAuthenticationLeavesTheCurrentSiteAndCacheAlone() = runBlocking {
        for (code in listOf("UNLOCK_CANCELLED", "SECURE_LOCK_REQUIRED", "LOGIN_BIOMETRICS_CHANGED", "VAULT_UNAVAILABLE")) {
            rejects(code) {
                clearLocalData({ invalid(code) }, { fail("forgot site before erasure") }, { fail("cleared cache") })
            }
        }
    }

    @Test fun partialKeyRemovalInvalidatesStaleRecordsUntilSuccessfulRetry() = runBlocking {
        val files = VaultFiles(temporary.root)
        files.prepare()
        val record = File(files.directory, "user.bin").apply { writeText("record") }
        val external = temporary.newFile("export").apply { writeText("keep") }
        var forgotten = 0
        rejects("LOCAL_ACCOUNTS_CLEAR_FAILED") {
            clearLocalData({ files.erase { throw IOException() } }, { forgotten++ }, { fail("cleared cache") })
        }
        assertEquals(1, forgotten)
        assertFalse(record.exists())
        assertEquals("keep", external.readText())
        val reopened = VaultFiles(temporary.root)
        rejects("LOCAL_ACCOUNTS_CLEAR_FAILED") { reopened.prepare() }
        val order = mutableListOf<String>()
        clearLocalData({ reopened.erase { order.add("keys") } }, { order.add("accounts") }, { order.add("cache") })
        assertEquals(listOf("keys", "accounts", "cache"), order)
        reopened.prepare()
        assertTrue(reopened.directory.isDirectory)
        assertTrue(reopened.directory.listFiles()!!.isEmpty())
        assertEquals("keep", external.readText())
    }

    @Test fun cacheFailureReportsThatAccountsWereAlreadyCleared() = runBlocking {
        val order = mutableListOf<String>()
        rejects("LOCAL_CACHE_CLEAR_FAILED") {
            clearLocalData(
                { order.add("erase") },
                { order.add("forget") },
                { order.add("cache"); invalid("ATTACHMENT_CACHE_FAILED") },
            )
        }
        assertEquals(listOf("erase", "forget", "cache"), order)
    }
}
