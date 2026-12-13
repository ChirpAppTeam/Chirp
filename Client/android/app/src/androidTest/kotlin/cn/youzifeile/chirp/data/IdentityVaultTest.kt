package cn.youzifeile.chirp.data

import android.app.KeyguardManager
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.ChirpApplication
import javax.crypto.Cipher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class IdentityVaultTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vault = (context.applicationContext as ChirpApplication).identities
    private val secured get() = context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    @Test fun metadataReadsAndDeletionStayScopedToTheirRecord() = runBlocking {
        val key = "test/" + randomBytes().hex()
        val other = "test/" + randomBytes().hex()
        val payload = randomBytes()
        try {
            vault.set(key, payload)
            vault.set(other, byteArrayOf(42))
            assertArrayEquals(payload, vault.get(key))
            vault.set(key, null)
            assertNull(vault.get(key))
            assertArrayEquals(byteArrayOf(42), vault.get(other))
        } finally {
            vault.set(key, null)
            vault.set(other, null)
        }
    }

    @Test fun writingRequiresASecureLockAndExplicitApproval() = runBlocking {
        val hasLock = secured
        var prompted = false
        val error = runCatching {
            vault.withGrant({
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                prompted = true
                null
            }) { error("An unapproved operation must never reach the writer") }
        }.exceptionOrNull()
        assertEquals(hasLock, prompted)
        assertEquals(if (hasLock) "UNLOCK_CANCELLED" else "SECURE_LOCK_REQUIRED", (error as? ChirpException)?.code)
    }

    @Test fun pairingRemindersSurviveReopeningWithoutSelectingAnAccountOrChangingTrust() = runBlocking {
        val site = Site("https://pair.test", randomBytes().hex(), randomBytes(48).hex())
        val attempt = PairingAttempt(randomBytes().hex(), randomBytes().hex())
        val first = randomBytes(48).hex()
        val second = randomBytes(48).hex()
        try {
            vault.rememberPairing(site, attempt, null)
            for (fingerprint in listOf(first, second)) vault.review(site, attempt.account, fingerprint, true)
            val reopened = IdentityVault(context)
            val index = reopened.accountIndex(site)
            assertEquals(attempt, index.attempt)
            assertNull(index.selected)
            assertTrue(index.choices.isEmpty())
            val missing = DeviceRef(attempt.account, randomBytes(2592).hex(), attempt.device, first)
            val failed = runCatching { reopened.recordLogin(site, missing) }.exceptionOrNull()
            assertEquals("IDENTITY_CHANGED", (failed as? ChirpException)?.code)
            assertEquals(attempt, reopened.accountIndex(site).attempt)
            assertNull(reopened.get("launch/${site.key}"))
            assertNull(reopened.accountIndex(site.copy(origin = "https://other.test")).attempt)
            assertEquals(listOf(first, second), reopened.issued(site, attempt.account))
            assertTrue(reopened.issued(site, randomBytes().hex()).isEmpty())
            reopened.review(site, attempt.account, first, false)
            assertEquals(listOf(second), vault.issued(site, attempt.account))
            val another = attempt.copy(device = randomBytes().hex())
            val stale = runCatching { reopened.dismissPairing(site, another, null) }.exceptionOrNull()
            assertEquals("IDENTITY_CHANGED", (stale as? ChirpException)?.code)
            val overwrite = runCatching { reopened.rememberPairing(site, another, null) }.exceptionOrNull()
            assertEquals("IDENTITY_CHANGED", (overwrite as? ChirpException)?.code)
            assertEquals(attempt, reopened.accountIndex(site).attempt)
            reopened.dismissPairing(site, attempt, null)
            assertEquals(listOf(second), vault.issued(site, attempt.account))
            vault.rememberPairing(site, another, null)
            reopened.dismissPairing(site, another, null)
            assertNull(vault.accountIndex(site).attempt)
            assertEquals(History(), Pins(reopened).history(site, attempt.account))
        } finally {
            vault.set("attempt/${site.key}", null)
            vault.set("launch/${site.key}", null)
            for (fingerprint in listOf(first, second)) vault.review(site, attempt.account, fingerprint, false)
        }
    }

    @Test fun encryptedFriendListPinsTheAcceptedCandidateAcrossReopening() = runBlocking {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("v6.cbor").use { it.readBytes() }
        val backup = Cbor.decode(bytes).array(15)[9].bytes()
        // A distinct test pin scopes the encrypted metadata away from other test runs.
        val site = Site("https://fixture.test:443", "09".repeat(32), randomBytes(48).hex())
        NativeCore(site).use { core ->
            "fixture password".utf8().using { Enrollment.recover(core, backup, it) }.use { enrollment ->
                val owner = enrollment.device
                val restored = owner.encode().using { LocalDevice.decode(core, it) }
                restored.use { assertEquals(owner.ref, it.ref) }
                val closed = runCatching { restored.encode() }.exceptionOrNull()
                assertEquals("IDENTITY_CLOSED", (closed as? ChirpException)?.code)
                val peer = owner.ref.copy(account = randomBytes().hex(), id = randomBytes().hex(),
                    fingerprint = randomBytes(48).hex())
                val friend = Friend(peer, "小林")
                fun candidate(base: FriendList) =
                    fields("version" to base.version + 1, "sealed" to base.seal(owner))
                val initial = candidate(FriendList(4, listOf(friend)))
                val removed = candidate(FriendList(5))
                val concurrent = candidate(FriendList(5, listOf(friend)))
                try {
                    val pins = Pins(vault)
                    assertEquals(listOf(friend), pins.friends(site, owner, initial).entries)
                    assertEquals(FriendList(6), pins.friends(site, owner, removed))
                    val reopened = Pins(IdentityVault(context))
                    assertEquals(FriendList(6), reopened.friends(site, owner, removed))
                    for (stale in listOf(initial, concurrent, fields("version" to 0L, "sealed" to null))) {
                        val error = runCatching { reopened.friends(site, owner, stale) }.exceptionOrNull()
                        assertEquals("AUTHORIZATION_STALE", (error as? ChirpException)?.code)
                    }
                    val next = candidate(FriendList(6, listOf(friend)))
                    assertEquals(listOf(friend), reopened.friends(site, owner, next).entries)
                } finally {
                    vault.set("friends/${site.key}/${owner.account}", null)
                }
            }
        }
    }

    @Test fun aDifferentCipherCannotApproveThePendingOperation() = runBlocking {
        assumeTrue(secured)
        val error = runCatching {
            vault.withGrant({ Cipher.getInstance("AES/GCM/NoPadding") }) { error("A different cipher must be rejected") }
        }.exceptionOrNull()
        assertEquals("UNLOCK_CANCELLED", (error as? ChirpException)?.code)
    }
}
