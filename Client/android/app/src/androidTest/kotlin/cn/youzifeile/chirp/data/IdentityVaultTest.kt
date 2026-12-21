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
            val failed = runCatching { reopened.recordLogin(site, missing, randomBytes()) }.exceptionOrNull()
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

    @Test fun encryptedTrustStorePinsTheAcceptedCandidateAcrossReopening() = runBlocking {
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
                val seen = TrustBook().pin(listOf(peer))
                val verified = seen.verified(peer, "小林", "windows")
                fun candidate(base: Long, book: TrustBook) =
                    TrustSnapshot(base).seal(site, owner.ref, owner.sync, book) + ("version" to base + 1)
                val initial = candidate(4, seen)
                val accepted = candidate(5, verified)
                val concurrent = candidate(5, verified)
                try {
                    val pins = Pins(vault)
                    assertEquals(seen, pins.acceptTrust(site, owner.ref, owner.sync, initial).book)
                    assertEquals(verified, pins.acceptTrust(site, owner.ref, owner.sync, accepted).book)
                    val reopened = Pins(IdentityVault(context))
                    assertEquals(verified, reopened.acceptTrust(site, owner.ref, owner.sync, accepted).book)
                    for (stale in listOf(initial, concurrent, fields("version" to 0L, "sealed" to null))) {
                        val error = runCatching { reopened.acceptTrust(site, owner.ref, owner.sync, stale) }.exceptionOrNull()
                        assertEquals("AUTHORIZATION_STALE", (error as? ChirpException)?.code)
                    }
                    val next = candidate(6, verified)
                    assertEquals(verified, reopened.acceptTrust(site, owner.ref, owner.sync, next).book)
                    val error = runCatching { reopened.setRemoved(site, owner.ref, peer, true) }.exceptionOrNull()
                    assertEquals("IDENTITY_CHANGED", (error as? ChirpException)?.code)
                } finally {
                    vault.set("trust/${site.key}/${owner.account}", null)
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

    @Test fun loginMarkerSurvivesTurningOffAutomaticSignInAndClearsOnSignOut() = runBlocking {
        val site = Site("https://launch.test", randomBytes().hex(), randomBytes(48).hex())
        val ref = DeviceRef(randomBytes().hex(), randomBytes(2592).hex(), randomBytes().hex(), randomBytes(48).hex())
        val choice = LaunchChoice(site.key, ref.account, ref.id, ref.fingerprint, enabled = true)
        val before = vault.get("launch")
        val marker = randomBytes()
        suspend fun assertRecord(enabled: Boolean, expected: ByteArray?) {
            val data = checkNotNull(IdentityVault(context).get("launch"))
            data.using { LaunchRecord.decode(it) }.use {
                assertEquals(choice.copy(enabled = enabled), it.choice)
                assertArrayEquals(expected, it.previous)
            }
        }
        try {
            for (enabled in listOf(false, true)) {
                LaunchRecord.encode(choice.copy(enabled = !enabled), marker).using { vault.set("launch", it) }
                val reopened = IdentityVault(context)
                reopened.setAutoSignIn(site, ref, enabled)
                assertRecord(enabled, marker)
                reopened.clearLaunchSession(site.copy(pin = randomBytes(48).hex()))
                assertRecord(enabled, marker)
                reopened.clearLaunchSession(site)
                assertRecord(false, null)
            }
            val stale = runCatching { vault.setAutoSignIn(site, ref, true) }.exceptionOrNull()
            assertEquals("IDENTITY_CHANGED", (stale as? ChirpException)?.code)
            assertRecord(false, null)
        } finally {
            vault.set("launch", before)
            before?.fill(0)
        }
    }

    @Test fun multiSiteHistoryAndLaunchPreferenceRespectMruAndAvatarValidation() = runBlocking {
        val first = Site("https://alpha.test", randomBytes().hex(), randomBytes(48).hex())
        val second = Site("https://beta.test", randomBytes().hex(), randomBytes(48).hex())
        val previousSites = vault.sites()
        val previousLaunch = vault.get("launch")
        try {
            vault.selectSite(null)
            assertTrue(vault.sites().isEmpty())
            assertNull(vault.lastSite())
            vault.selectSite(first)
            vault.selectSite(second)
            assertEquals(listOf(second, first), vault.sites())
            assertEquals(second, vault.lastSite())
            vault.selectSite(first)
            assertEquals(listOf(first, second), vault.sites())
            assertEquals(first, vault.lastSite())

            // Reopening reads the same encrypted site MRU list.
            val reopened = IdentityVault(context)
            assertEquals(listOf(first, second), reopened.sites())
            // With no matching promoted active slot, lastLogin resolves to null and setAutoSignIn refuses.
            assertNull(reopened.lastLogin(Pins(reopened)) { true })
            val unknown = DeviceRef(randomBytes().hex(), randomBytes(2592).hex(), randomBytes().hex(), randomBytes(48).hex())
            val setErr = runCatching { reopened.setAutoSignIn(first, unknown, true) }.exceptionOrNull()
            assertEquals("IDENTITY_CHANGED", (setErr as? ChirpException)?.code)
            // Ending a session with no saved login is a safe no-op.
            reopened.clearLaunchSession(first)
            assertNull(reopened.lastLogin(Pins(reopened)) { true })

            // Validate stored avatar PNG check (240x240 PNG passes, arbitrary bytes fail).
            val bmp = android.graphics.Bitmap.createBitmap(240, 240, android.graphics.Bitmap.Config.ARGB_8888)
            val png = try {
                java.io.ByteArrayOutputStream().use { out ->
                    check(bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                    out.toByteArray()
                }
            } finally { bmp.recycle() }
            assertTrue(cn.youzifeile.chirp.ui.isValidStoredAvatar(png))
            assertTrue(!cn.youzifeile.chirp.ui.isValidStoredAvatar("not a png".utf8()))
            assertTrue(!cn.youzifeile.chirp.ui.isValidStoredAvatar(ByteArray(0)))
        } finally {
            vault.set("launch", previousLaunch)
            vault.selectSite(null)
            for (site in previousSites.reversed()) vault.selectSite(site)
        }
    }
}
