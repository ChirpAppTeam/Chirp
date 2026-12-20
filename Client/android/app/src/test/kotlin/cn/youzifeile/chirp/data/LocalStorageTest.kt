package cn.youzifeile.chirp.data

import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStorageTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun previousVaultAndClearMarkerSurviveStartupAndRetriedErasure() {
        val old = temporary.newFolder("chirp-6")
        val account = File(old, "user-test.bin").apply { writeText("old account") }
        val marker = temporary.newFile("chirp-6-clearing").apply { writeText("unfinished") }
        val untouched = setOf("cn.youzifeile.chirp.v6.records", "cn.youzifeile.chirp.v6.device",
            "cn.youzifeile.chirp.chirp-room-security-v10.records")
        val keys = KeyStore.getInstance("PKCS12").apply { load(null) }
        for (alias in untouched + listOf(LocalStorage.KEY_PREFIX + "records", LocalStorage.KEY_PREFIX + "device")) {
            keys.setKeyEntry(alias, SecretKeySpec(ByteArray(32), "AES"), charArrayOf(), null)
        }
        assertEquals(5, keys.size())
        val current = VaultFiles(temporary.root)
        current.prepare()
        assertTrue(current.directory.listFiles()!!.isEmpty())
        val record = File(current.directory, account.name).apply { writeText("new account") }
        rejects("LOCAL_ACCOUNTS_CLEAR_FAILED") { current.erase { throw IOException() } }
        assertFalse(record.exists())
        val reopened = VaultFiles(temporary.root)
        rejects("LOCAL_ACCOUNTS_CLEAR_FAILED") { reopened.prepare() }
        reopened.erase { LocalStorage.clearKeys(keys) }
        reopened.prepare()
        assertEquals(untouched, keys.aliases().toList().toSet())
        assertTrue(reopened.directory.listFiles()!!.isEmpty())
        assertEquals("old account", account.readText())
        assertEquals("unfinished", marker.readText())
    }

    @Test fun sameSiteAndAccountDoNotInheritOldPinsSelectionsOrRevisionFloors() = runBlocking {
        val oldKey = sha384(Cbor.encode(listOf(fixture.origin, fixture.sid.unhex(), fixture.pin.unhex(48)))).hex()
        val old = mapOf(
            "pin/" + sha384(fixture.pinAuthority.utf8()).hex() to Cbor.encode(listOf(fixture.sid.unhex(), fixture.pin.unhex(48), 99)),
            "revision/$oldKey/${alice.account}" to History(99, true).encode(),
            "account/$oldKey" to alice.account.unhex(),
            "launch/$oldKey" to alice.account.unhex(),
            "attempt/$oldKey" to Cbor.encode(listOf(alice.account.unhex(), alice.id.unhex())),
        )
        val records = MemoryRecords()
        for ((key, value) in old) records.set(key, value)
        val pins = Pins(records)
        assertEquals(0L, pins.floor(fixture))
        assertEquals(History(), pins.history(fixture, alice.account))
        for (name in listOf("account", "launch", "attempt")) assertNull(records.get("$name/${fixture.key}"))
        pins.remember(fixture, 7)
        pins.record(TestGateway(), alice.account, alice.id, 1, false, false)
        assertEquals(History(1), Pins(records).history(fixture, alice.account))
        for ((key, value) in old) assertArrayEquals(value, records.get(key))
    }

    @Test fun cacheStartupAndClearLeaveOldFilesAndSeparatePreferencesAlone() = runBlocking {
        val old = temporary.newFolder("RoomFiles6")
        val previous = File(old, "sealed").apply { writeText("old") }
        val cache = AttachmentCache(temporary.root)
        assertEquals(0L, cache.bytes())
        val current = temporary.newFolder(LocalStorage.ATTACHMENTS)
        val incomplete = File(current, "partial").apply { writeBytes(ByteArray(16)) }
        assertEquals(16L, cache.bytes())
        cache.clearIdle()
        assertFalse(incomplete.exists())
        assertEquals("old", previous.readText())
        assertNotEquals("chirp", LocalStorage.SETTINGS)
        assertNotEquals("client-log", LocalStorage.LOG_PREFS)
        assertNotEquals("ClientLogs", LocalStorage.LOG_DIRECTORY)
        assertNotEquals("language-initialization", LocalStorage.LANGUAGE)
    }
}
