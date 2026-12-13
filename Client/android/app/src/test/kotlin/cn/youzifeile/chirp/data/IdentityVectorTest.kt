package cn.youzifeile.chirp.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class IdentityVectorTest {
    @Test fun backupNamesArePortableAndUseTheSelectedLocalDay() {
        val local = java.time.LocalDate.of(1970, 1, 2)
        val suffix = "_Android_1970-01-02.chirpkey"
        assertEquals("小林_🍊_A$suffix", recoveryFilename(" .小林/🍊:A ", local))
        assertEquals("Chirp$suffix", recoveryFilename(" ...", local))
        assertEquals("a___b$suffix", recoveryFilename("a\\\n\u202eb", local))
        assertEquals("🍊".repeat(55) + suffix, recoveryFilename("🍊".repeat(80), local))
        assertEquals("🍊".repeat(54) + "字" + suffix, recoveryFilename("🍊".repeat(54) + "字a\u0308", local))
        assertTrue(recoveryFilename("橘".repeat(80), local).utf8().size <= 255)
    }

    @Test fun selectionAndInterruptedPairingDoNotFallThroughToAnUnrelatedDevice() {
        val child = IdentitySlot(alice.account, alice.id, alice.fingerprint, null, pending = true)
        val original = child.copy(device = hexId(92), pending = false)
        val another = IdentitySlot(bob.account, bob.id, bob.fingerprint, null, pending = false)
        val choices = listOf(AccountChoice(alice.account, original, child), AccountChoice(bob.account, another, null))
        val attempt = PairingAttempt(alice.account, alice.id)
        assertNull(AccountIndex(choices, null, attempt).selected)
        assertNull(AccountIndex(choices, hexId(99), attempt).selected)
        assertEquals(bob.account, AccountIndex(choices, bob.account, attempt).selected)
        assertEquals(child, attempt.savedIn(choices))
        assertEquals(original, attempt.copy(device = original.device).savedIn(choices))
        assertNull(attempt.copy(account = bob.account).savedIn(choices))
        assertNull(attempt.savedIn(listOf(choices.first().copy(pending = child.copy(application = ApplicationRecord(hexId(88), null))))))
        rejects { AccountIndex(choices + choices, null, attempt) }
        rejects { AccountChoice(alice.account, another, child) }
    }

    @Test fun dismissingAPairingReminderPreservesPendingAndActiveIdentitiesAndRequiresTheReviewedSlot() {
        val pairing = PairingAttempt(alice.account, alice.id)
        val prior = IdentitySlot(alice.account, hexId(11), hexId(42), null, pending = false)
        val next = IdentitySlot(alice.account, alice.id, alice.fingerprint, null, pending = true)
        val other = IdentitySlot(bob.account, bob.id, bob.fingerprint, null, pending = false)
        for (candidate in listOf(next, next.copy(pending = false))) {
            val choice = if (candidate.pending) AccountChoice(alice.account, prior, next)
                else AccountChoice(alice.account, candidate, null)
            val choices = listOf(choice, AccountChoice(bob.account, other, null))
            val index = AccountIndex(choices, bob.account, pairing)
            val result = index.withoutReminder(pairing, candidate)
            assertNull(result.attempt)
            assertEquals(choices, result.choices)
            assertEquals(bob.account, result.selected)
            rejects("IDENTITY_CHANGED") { index.withoutReminder(pairing.copy(device = bob.id), candidate) }
            rejects("IDENTITY_CHANGED") { index.withoutReminder(pairing, candidate.copy(pending = !candidate.pending)) }
            rejects("IDENTITY_CHANGED") { index.withoutReminder(pairing, null) }
            rejects("IDENTITY_CHANGED") { result.withoutReminder(pairing, candidate) }
        }
    }

    @Test fun deviceReviewRequiresTheCurrentEnrolledCertificate() {
        val own = RegisteredDevice(alice.account, "Robin", alice.id, alice.fingerprint, banned = false, revoked = false)
        val paired = own.copy(id = bob.id, fingerprint = bob.fingerprint)
        listOf(paired, own).requireOwnDevice(alice)
        for (wrong in listOf(own.copy(banned = true), own.copy(revoked = true), own.copy(account = bob.account),
            own.copy(fingerprint = bob.fingerprint), paired)) {
            rejects("IDENTITY_CHANGED") { listOf(wrong).requireOwnDevice(alice) }
        }
        rejects("IDENTITY_CHANGED") { listOf(own, own).requireOwnDevice(alice) }
    }

    @Test fun goIssuedChainAndBackupPreserveTheBinaryEnvelope() {
        val file = vector("v6.cbor")
        val rows = Cbor.decode(file).array(15)
        assertArrayEquals(file, Cbor.encode(rows))
        val bundle = DeviceBundle(hexId(4), hexId(3, 2592), listOf(rows[2].bytes(), rows[3].bytes()))
        val parsed = DeviceBundle.read(Cbor.decode(bundle.wire))
        assertArrayEquals(rows[3].bytes(), parsed.chain.last())
        val key = Cbor.decode(rows[9].bytes()).array(7)
        assertEquals(2L, key[0])
        assertEquals("chirpkey", key[1])
        assertEquals(fixture.sid, key[2].bytes(32).hex())
        assertEquals(fixture.origin, key[3])
        assertEquals(96 + 16, key[6].bytes().size)
        val sas = Cbor.decode(rows[12].bytes()).array(3)
        assertTrue(sas[0].bytes().textUtf8().matches(Regex("[0-9]{4}-[0-9]{4}-[0-9]{4}")))
        assertFalse(rows[13].bytes(48).contentEquals(rows[14].bytes(48)))
    }

    @Test fun onlyExplicitRegistrationFormErrorsCanChangeTheOriginalName() {
        val app = ApplicationRecord(hexId(9), "invalid spelling")
        val error = ChirpException("RESERVED_NICKNAME", 400)
        assertTrue(app.formRejected(error))
        assertFalse(app.formRejected(ChirpException("INVALID", 409)))
        assertFalse(app.formRejected(ChirpException("CLIENT_NETWORK_TIMEOUT")))
        assertFalse(ApplicationRecord(app.id, null).formRejected(error))
        rejects("INVALID_NAME") { app.renamed("fresh") }
        val editable = app.copy(correcting = true)
        rejects("INVALID_NAME") { editable.renamed(app.name!!) }
        assertEquals(ApplicationRecord(app.id, "fresh"), editable.renamed(" fresh "))
    }

    @Test fun applicationReceiptsBindTheOriginalFormAndExactDevice() {
        val form = ApplicationRecord(hexId(11), "Robin")
        val row = fields("request" to form.id, "name" to form.name, "kind" to form.kind,
            "account" to alice.account.unhex(), "fingerprint" to alice.fingerprint, "state" to "approved")
        for (state in listOf("pending", "approved", "rejected")) {
            val receipt = Receipt.parse(row + ("state" to state))
            assertTrue(receipt.matches(form, alice))
            assertFalse(receipt.matches(form.copy(id = hexId(2)), alice))
            assertFalse(receipt.matches(form.copy(name = "Other"), alice))
            assertFalse(receipt.matches(form.copy(name = null), alice))
            assertFalse(receipt.matches(form, alice.copy(account = bob.account)))
            assertFalse(receipt.matches(form, alice.copy(fingerprint = bob.fingerprint)))
            assertTrue(receipt.copy(kind = "recover", name = "").matches(form.copy(name = null), alice))
        }
        rejects { Receipt.parse(row + ("state" to "unknown")) }
    }

    @Test fun onlyAnExpiredConditionalLoginMayAskForALocalUnlock() = runTest {
        val previous = randomBytes()
        val proof = randomBytes(48)
        val resume = LoginMode.Resume(previous)
        val expired = Reply(409, "LOGIN_EXPIRED")
        val me = fields("account" to alice.account.unhex(), "device" to alice.id.unhex(), "name" to "Robin",
            "is_admin" to false)
        for (mode in listOf(LoginMode.Manual, resume, LoginMode.OnlyIfIdle)) {
            var login = expired
            var identity = Reply(200, me)
            val api = TestGateway { path, wire, _ ->
                val args = Cbor.decode(wire).obj()
                when (path) {
                    "/login" -> {
                        assertArrayEquals(proof, args.bin("mac"))
                        when (mode) {
                            LoginMode.Manual -> assertEquals(setOf("mac"), args.keys)
                            LoginMode.OnlyIfIdle -> {
                                assertEquals(setOf("mac", "only_if_idle"), args.keys)
                                assertTrue(args.flag("only_if_idle"))
                            }
                            is LoginMode.Resume -> {
                                assertEquals(setOf("mac", "previous"), args.keys)
                                assertArrayEquals(previous, args.bin("previous"))
                            }
                        }
                        login
                    }
                    "/me" -> { assertTrue(args.isEmpty()); identity }
                    else -> error(path)
                }
            }
            val attempt = proof.copyOf()
            rejects(if (mode is LoginMode.Resume) "REUNLOCK_IDLE" else "LOGIN_EXPIRED") {
                api.completeLogin(alice, mode, attempt)
            }
            assertArrayEquals(ByteArray(48), attempt)
            val marker = previous.copyOf()
            login = Reply(200, fields("continuity" to marker))
            val result = api.completeLogin(alice, mode, proof.copyOf())
            assertEquals("Robin", result.name)
            assertFalse(result.admin)
            assertArrayEquals(previous, result.continuity)
            identity = expired
            rejects("LOGIN_EXPIRED") { api.completeLogin(alice, mode, proof.copyOf()) }
            assertArrayEquals(ByteArray(32), marker)
        }
    }

    @Test fun rejectAChangedMarkerOrMismatchedCurrentIdentityBeforePublishing() = runTest {
        val previous = ByteArray(32) { 4 }
        val mode = LoginMode.Resume(previous)
        val me = fields("account" to alice.account.unhex(), "device" to alice.id.unhex(), "name" to "Robin",
            "is_admin" to false)
        var row = me
        var marker = ByteArray(32) { 5 }
        var probes = 0
        val api = TestGateway { path, _, _ ->
            when (path) {
                "/login" -> Reply(200, fields("continuity" to marker))
                "/me" -> { probes++; Reply(200, row) }
                else -> error(path)
            }
        }
        rejects("IDENTITY_CHANGED") { api.completeLogin(alice, mode, ByteArray(48)) }
        assertArrayEquals(ByteArray(32), marker)
        marker = ByteArray(31) { 7 }
        rejects { api.completeLogin(alice, mode, ByteArray(48)) }
        assertArrayEquals(ByteArray(31), marker)
        assertEquals(0, probes)
        for (field in listOf("account" to bob.account.unhex(), "device" to bob.id.unhex())) {
            marker = previous.copyOf()
            row = me + field
            rejects("IDENTITY_CHANGED") { api.completeLogin(alice, mode, ByteArray(48)) }
            assertArrayEquals(ByteArray(32), marker)
        }
        row = me + ("name" to "\u202e")
        rejects { api.currentIdentity(alice) }
        row = me - "is_admin"
        rejects { api.currentIdentity(alice) }
        assertArrayEquals(ByteArray(32) { 4 }, previous)
    }

    @Test fun secretBuffersAreClearedOnSuccessAndDuringFailure() {
        val malformed = ByteArray(159) { 1 }
        rejects { DeviceKeys(malformed) }
        assertArrayEquals(ByteArray(159), malformed)
        val raw = randomBytes(160)
        val keys = DeviceKeys(raw)
        keys.copy().use { copy -> copy.copyBytes().using { assertArrayEquals(raw, it) } }
        val login = keys.login()
        assertThrows(IllegalStateException::class.java) { login.using { error("cancelled") } }
        assertArrayEquals(ByteArray(64), login)
        assertArrayEquals(raw.copyOfRange(96, 160), keys.peer())
        keys.close()
        assertArrayEquals(ByteArray(160), raw)
        rejects("IDENTITY_CLOSED") { keys.signing() }
        rejects("IDENTITY_CLOSED") { keys.copy() }
        rejects("IDENTITY_CLOSED") { keys.copyBytes() }
    }

    @Test fun aPairedLoginDoesNotSelectTheOtherAccountBeforeConfirmation() {
        val site = Site("https://example.test", hexId(92), hexId(93, 48))
        val old = AccountChoice(bob.account, IdentitySlot(bob.account, bob.id, bob.fingerprint, null, false), null)
        val slot = IdentitySlot(alice.account, alice.id, alice.fingerprint, null, true)
        val pairing = PairingAttempt(alice.account, slot.device)
        val choice = AccountChoice(alice.account, null, slot)
        val choices = listOf(old, choice)
        val pending = PairedLogin(site, old, pairing, slot)
        val index = AccountIndex(choices, old.id, pairing)
        pending.check(site, index)
        assertEquals(old.id, index.selected)
        assertEquals(old.active, index.recoverySlot(bob))
        assertNull(index.recoverySlot(alice))
        rejects("IDENTITY_CHANGED") { pending.check(site.copy(pin = hexId(94, 48)), index) }
        for (changed in listOf(
            AccountIndex(choices, alice.account, pairing),
            AccountIndex(choices, old.id, null),
            AccountIndex(choices, old.id, pairing.copy(device = bob.id)),
            AccountIndex(listOf(old, choice.copy(pending = slot.copy(fingerprint = bob.fingerprint))), old.id, pairing),
            AccountIndex(listOf(old.copy(active = old.active!!.copy(device = hexId(95))), choice), old.id, pairing),
        )) rejects("IDENTITY_CHANGED") { pending.check(site, changed) }
        val promoted = slot.copy(pending = false)
        val next = AccountIndex(listOf(old, AccountChoice(alice.account, promoted, null)), alice.account, null)
        assertNull(next.recoverySlot(bob))
        assertEquals(promoted, next.recoverySlot(alice))
    }
}
