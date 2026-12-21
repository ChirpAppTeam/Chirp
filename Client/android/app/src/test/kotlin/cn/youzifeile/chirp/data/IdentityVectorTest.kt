package cn.youzifeile.chirp.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class IdentityVectorTest {
    @Test fun backupNamesArePortableAndUseTheSelectedLocalDay() {
        val local = java.time.LocalDate.of(1970, 1, 2)
        val suffix = "_Android_1970-01-02.chirpkey"
        val passSuffix = "_Android_1970-01-02.txt"
        assertEquals("小林_🍊_A$suffix", recoveryFilename(" .小林/🍊:A ", local))
        assertEquals("小林_🍊_A$passSuffix", recoveryPasswordFilename(" .小林/🍊:A ", local))
        assertEquals("Chirp$suffix", recoveryFilename(" ...", local))
        assertEquals("Chirp$passSuffix", recoveryPasswordFilename(" ...", local))
        assertEquals("a___b$suffix", recoveryFilename("a\\\n\u202eb", local))
        assertEquals("🍊".repeat(55) + suffix, recoveryFilename("🍊".repeat(80), local))
        assertEquals("🍊".repeat(54) + "字" + suffix, recoveryFilename("🍊".repeat(54) + "字a\u0308", local))
        assertTrue(recoveryFilename("橘".repeat(80), local).utf8().size <= 255)
        assertTrue(recoveryPasswordFilename("橘".repeat(80), local).utf8().size <= 255)
    }

    @Test fun generatedRecoveryPasswordMatchesWindowsAlphabetAndLength() {
        val seen = mutableSetOf<String>()
        repeat(32) {
            val raw = generateRecoveryPassword()
            assertEquals(GENERATED_PASSWORD_LENGTH, raw.size)
            assertTrue(isGeneratedPasswordBytes(raw))
            val text = raw.textUtf8()
            assertEquals(GENERATED_PASSWORD_LENGTH, text.length)
            assertTrue(text.all { it in GENERATED_PASSWORD_ALPHABET })
            seen += text
            raw.fill(0)
        }
        assertEquals(32, seen.size)
        val valid = "ABCDEFGHJKLMNPQRSTUV"
        assertTrue(isGeneratedPasswordBytes(valid.utf8()))
        for (bad in listOf(
            valid.dropLast(1).utf8(),
            (valid + "W").utf8(),
            (valid + "\n").utf8(),
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + valid.utf8(),
            ("0" + valid.drop(1)).utf8(),
            ("O" + valid.drop(1)).utf8(),
            ("1" + valid.drop(1)).utf8(),
            ("I" + valid.drop(1)).utf8(),
            ("l" + valid.drop(1)).utf8(),
            (" " + valid.drop(1)).utf8(),
            ("测" + valid.drop(3)).utf8(),
        )) assertFalse(isGeneratedPasswordBytes(bad))
    }

    @Test fun savedLoginValidatesExactIdentityAndAvatarCache() {
        val site = Site("https://example.test", hexId(92), hexId(93, 48))
        val otherSite = Site("https://other.test", hexId(94), hexId(95, 48))
        val promoted = IdentitySlot(alice.account, alice.id, alice.fingerprint, ApplicationRecord(hexId(10), "Robin"),
            pending = false, name = "Robin")
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val rev = hexId(55, 48)
        val launch = LaunchChoice(site.key, alice.account, alice.id, alice.fingerprint, enabled = true,
            avatar = SavedAvatar(rev, png))
        val index = AccountIndex(listOf(AccountChoice(alice.account, promoted, null)), alice.account, null)
        val resolved = resolveSavedLogin(site, listOf(site), pinFloor = 1, index = index, launch = launch) { it.contentEquals(png) }
        assertNotNull(resolved)
        assertEquals(site, resolved!!.site)
        assertEquals(promoted, resolved.slot)
        assertTrue(resolved.autoSignIn)
        assertEquals(rev, resolved.avatarRevision)
        assertArrayEquals(png, resolved.avatarPng)

        // Corrupt or invalid cached avatar falls back to placeholder without breaking saved login.
        val fallback = resolveSavedLogin(site, listOf(site), pinFloor = 1, index = index, launch = launch) { false }
        assertNotNull(fallback)
        assertNull(fallback!!.avatarRevision)
        assertNull(fallback.avatarPng)

        // Stale revision or mismatched site/account/device invalidates cached avatar.
        assertNull(launch.withProfile(hexId(56, 48), null).avatar)
        assertEquals(SavedAvatar(rev, png), launch.withProfile(rev, null).avatar)
        assertNull(launch.withProfile(null, null).avatar)
        assertNull(launch.validatedAvatar(otherSite, promoted) { true })
        assertNull(launch.validatedAvatar(site, promoted.copy(device = hexId(99))) { true })
        assertNull(launch.validatedAvatar(site, promoted.copy(account = bob.account)) { true })

        // Any pending work, missing pin floor, unselected account or mismatched identity hides saved login.
        assertNull(resolveSavedLogin(site, listOf(site), pinFloor = 0, index = index, launch = launch) { true })
        assertNull(resolveSavedLogin(site, listOf(otherSite), pinFloor = 1, index = index, launch = launch) { true })
        assertNull(resolveSavedLogin(site, listOf(site), pinFloor = 1,
            index = AccountIndex(listOf(AccountChoice(alice.account, promoted, null)), null, null), launch = launch) { true })
        assertNull(resolveSavedLogin(site, listOf(site), pinFloor = 1,
            index = AccountIndex(listOf(AccountChoice(alice.account, promoted,
                IdentitySlot(alice.account, hexId(77), hexId(78, 48), null, pending = true))), alice.account, null),
            launch = launch) { true })
        assertNull(resolveSavedLogin(site, listOf(site), pinFloor = 1,
            index = AccountIndex(listOf(AccountChoice(alice.account, promoted, null)), alice.account, PairingAttempt(alice.account, hexId(77))),
            launch = launch) { true })
        assertNull(resolveSavedLogin(site, listOf(site), pinFloor = 1,
            index = AccountIndex(listOf(AccountChoice(alice.account, promoted, null)), alice.account, null,
                PairingPickupSummary(alice.account, hexId(77), null)),
            launch = launch) { true })
        assertNull(resolveSavedLogin(site, listOf(site), pinFloor = 1,
            index = AccountIndex(listOf(AccountChoice(alice.account, promoted.copy(application = ApplicationRecord(hexId(10), "Robin", correcting = true)), null)),
                alice.account, null),
            launch = launch) { true })
        assertNull(resolveSavedLogin(site, listOf(site), pinFloor = 1, index = index,
            launch = launch.copy(fingerprint = bob.fingerprint)) { true })
    }

    @Test fun launchRecordOnlyRestoresTheMatchingDevice() {
        val slot = IdentitySlot(alice.account, alice.id, alice.fingerprint, null, pending = false)
        val saved = SavedLogin(fixture, slot, autoSignIn = true)
        val choice = LaunchChoice(fixture.key, alice.account, alice.id, alice.fingerprint, enabled = true)
        val marker = randomBytes()
        val wire = LaunchRecord.encode(choice, marker)
        val reopened = LaunchRecord.decode(wire)
        val cached = reopened.use {
            assertEquals(choice, it.choice)
            rejects("IDENTITY_CHANGED") { it.markerFor(saved.copy(site = fixture.copy(pin = hexId(77, 48))), alice) }
            rejects("IDENTITY_CHANGED") { it.markerFor(saved.copy(autoSignIn = false), alice) }
            rejects("IDENTITY_CHANGED") { it.markerFor(saved.copy(slot = slot.copy(pending = true)), alice) }
            for (wrong in listOf(alice.copy(account = bob.account), alice.copy(id = bob.id),
                alice.copy(fingerprint = bob.fingerprint))) {
                rejects("IDENTITY_CHANGED") { it.markerFor(saved, wrong) }
            }
            it.markerFor(saved, alice)
        }
        assertArrayEquals(ByteArray(32), reopened.previous)
        assertArrayEquals(marker, cached)
        val fields = Cbor.decode(wire).array(8)
        rejects { LaunchRecord.decode(Cbor.encode(fields.dropLast(1))) }
        rejects { LaunchRecord.decode(Cbor.encode(fields.dropLast(1) + listOf(ByteArray(31)))) }
        rejects { LaunchRecord.encode(choice, ByteArray(33)) }
    }

    @Test fun continueSignInResumesAfterOneUnlockWithAutomaticSignInOff() = runTest {
        val slot = IdentitySlot(alice.account, alice.id, alice.fingerprint, null, pending = false)
        val choice = LaunchChoice(fixture.key, alice.account, alice.id, alice.fingerprint, enabled = false)
        val index = AccountIndex(listOf(AccountChoice(alice.account, slot, null)), alice.account, null)
        val marker = randomBytes()
        val reopened = LaunchRecord.decode(LaunchRecord.encode(choice, marker))
        val saved = checkNotNull(resolveSavedLogin(fixture, listOf(fixture), 1, index, reopened.choice) { true })
        assertFalse(saved.autoSignIn)
        val previous = reopened.use { it.markerFor(saved, alice) }
        var attempts = 0
        resumeAfterUnlock(previous) { mode ->
            attempts++
            assertArrayEquals(marker, (mode as? LoginMode.Resume)?.previous)
            Login("Robin", false, marker)
        }
        assertEquals(1, attempts)
        LaunchRecord.decode(LaunchRecord.encode(choice, null)).use {
            assertNull(it.markerFor(saved, alice))
        }
    }

    @Test fun unlockedLoginRetriesOnlyForAnExpiredLoginResponseAndNeverTakesOver() = runTest {
        val previous = randomBytes()
        val fresh = randomBytes()
        val attempts = mutableListOf<LoginMode>()
        var answer = Reply(409, "LOGIN_EXPIRED")
        var me = Reply(200, fields("account" to alice.account.unhex(), "device" to alice.id.unhex(),
            "name" to "Robin", "is_admin" to false))
        val api = TestGateway { path, _, _ -> when (path) {
            "/login" -> answer
            "/me" -> me
            else -> error(path)
        } }
        suspend fun resume(marker: ByteArray?) = resumeAfterUnlock(marker) { mode ->
            attempts += mode
            if (mode == LoginMode.OnlyIfIdle) answer = Reply(200, fields("continuity" to fresh.copyOf()))
            api.completeLogin(alice, mode, randomBytes(48))
        }
        assertArrayEquals(fresh, resume(previous).continuity)
        assertEquals(listOf(LoginMode.Resume(previous), LoginMode.OnlyIfIdle), attempts)
        attempts.clear()
        assertArrayEquals(fresh, resume(null).continuity)
        assertEquals(listOf(LoginMode.OnlyIfIdle), attempts)
        attempts.clear()
        answer = Reply(403, "DENIED")
        assertTrue(runCatching { resume(previous) }.exceptionOrNull() is ConditionalLoginDenied)
        assertEquals(listOf(LoginMode.Resume(previous)), attempts)
        attempts.clear()
        answer = Reply(200, fields("continuity" to previous.copyOf()))
        me = Reply(409, "LOGIN_EXPIRED")
        rejects("LOGIN_EXPIRED") { resume(previous) }
        assertEquals(listOf(LoginMode.Resume(previous)), attempts)
    }

    @Test fun launchLoginGateEnforcesWindowClockAndDefaultToggle() {
        val gate = LaunchLoginGate()
        assertTrue(gate.isArmed)
        assertFalse(gate.take(1_000L, ready = false))
        assertTrue(gate.isArmed)
        assertTrue(gate.take(5_000L, ready = true))
        assertFalse(gate.isArmed)
        assertFalse(gate.take(5_100L, ready = true))

        val expired = LaunchLoginGate()
        assertFalse(expired.take(1_000L, ready = false))
        assertFalse(expired.take(11_000L, ready = true))
        assertFalse(expired.isArmed)

        val clockBlocked = LaunchLoginGate()
        clockBlocked.onClock(false)
        assertTrue(clockBlocked.isArmed)
        clockBlocked.onClock(true)
        assertFalse(clockBlocked.isArmed)
        assertFalse(clockBlocked.take(1_000L, ready = true))

        val site = Site("https://example.test", hexId(92), hexId(93, 48))
        val slot = IdentitySlot(alice.account, alice.id, alice.fingerprint, null, pending = false, name = "Robin")
        val other = IdentitySlot(bob.account, bob.id, bob.fingerprint, null, pending = false, name = "Bob")
        assertTrue(LaunchLoginGate.defaultFor(site, slot, null))
        assertTrue(LaunchLoginGate.defaultFor(site, slot, SavedLogin(site, slot, autoSignIn = true)))
        assertFalse(LaunchLoginGate.defaultFor(site, slot, SavedLogin(site, slot, autoSignIn = false)))
        assertTrue(LaunchLoginGate.defaultFor(site, other, SavedLogin(site, slot, autoSignIn = false)))
    }

    @Test fun checkApplicationSeparatesMissingFromUnknownWithoutDeviceUnlock() = runTest {
        val app = ApplicationRecord(hexId(12), "Robin")
        val slot = IdentitySlot(alice.account, alice.id, alice.fingerprint, app, pending = true, name = "Robin")
        val row = fields("request" to app.id, "name" to "Robin", "kind" to "register",
            "account" to alice.account.unhex(), "fingerprint" to alice.fingerprint, "state" to "pending")
        var reply = Reply(200, row)
        val api = TestGateway { path, wire, _ ->
            assertEquals("/request", path)
            assertEquals(app.id, Cbor.decode(wire).obj().id("request"))
            reply
        }
        assertEquals("pending", api.checkApplication(slot).state)
        reply = Reply(200, row + ("state" to "approved"))
        assertEquals("approved", api.checkApplication(slot).state)
        // Correcting registration slot still matches the server's original receipt.
        assertEquals("approved", api.checkApplication(slot.copy(application = app.copy(correcting = true))).state)
        reply = Reply(404, "NOT_FOUND")
        rejects("APPLICATION_NOT_RECEIVED") { api.checkApplication(slot) }
        reply = Reply(500, "INTERNAL")
        rejects("INTERNAL") { api.checkApplication(slot) }
        reply = Reply(200, row + ("fingerprint" to bob.fingerprint))
        rejects("IDENTITY_CHANGED") { api.checkApplication(slot) }
        rejects("IDENTITY_CHANGED") { api.checkApplication(slot.copy(pending = false)) }
    }

    @Test fun pendingPickupRoundTripsZeroesSecretsAndBlocksReminderDismissal() {
        val file = vector("v6.cbor")
        val rows = Cbor.decode(file).array(15)
        val issuer = DeviceBundle(alice.account, alice.root, listOf(rows[2].bytes(), rows[3].bytes()))
        val claim = ByteArray(32) { (it + 1).toByte() }
        val boxKey = ByteArray(32) { (it + 3).toByte() }
        val rawKeys = ByteArray(160) { (it + 7).toByte() }
        val pickup = PendingPickup(issuer, claim, boxKey, bob.id, DeviceKeys(rawKeys))
        val encoded = pickup.encode()
        val decoded = PendingPickup.decode(encoded)
        assertEquals(alice.account, decoded.account)
        assertEquals(bob.id, decoded.device)
        assertEquals(issuer.root, decoded.issuer.root)
        assertEquals(issuer.chain.size, decoded.issuer.chain.size)
        assertArrayEquals(encoded, decoded.encode())
        decoded.close()
        pickup.close()
        assertArrayEquals(ByteArray(32), claim)
        assertArrayEquals(ByteArray(32), boxKey)
        assertArrayEquals(ByteArray(160), rawKeys)
        rejects("IDENTITY_CLOSED") { pickup.encode() }
        rejects("IDENTITY_CLOSED") { decoded.encode() }

        val pairing = PairingAttempt(alice.account, alice.id)
        val active = IdentitySlot(alice.account, hexId(11), hexId(42, 48), null, pending = false)
        val replacing = IdentitySlot(alice.account, hexId(44), hexId(45, 48), ApplicationRecord(hexId(46), null), pending = true)
        val summary = PairingPickupSummary(alice.account, alice.id, replacing)
        assertEquals(alice.account, summary.account)
        assertEquals(alice.id, summary.device)
        assertEquals(replacing, summary.replacing)
        // A pending registration cannot be overwritten by pairing pickup.
        rejects { PairingPickupSummary(alice.account, alice.id, replacing.copy(application = ApplicationRecord(hexId(46), "Robin"))) }
        val index = AccountIndex(listOf(AccountChoice(alice.account, active, null)), alice.account, pairing, summary)
        rejects("IDENTITY_CHANGED") { index.withoutReminder(pairing, null) }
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
        assertEquals("40ceaae6bd6787129944297e0ce8365f7ea8fd6b4fd58a73e728c13091e5075cc4c1d647e0de7e516984ecaecd4f16a0",
            rows[13].bytes(48).hex())
        assertEquals("584b946414f7299df1233e7c661c10f288f9e4cc5fbb3cf6d7c46dc13e5df50e9cd1b1145868e3f521935ee38d3dc66e",
            rows[14].bytes(48).hex())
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
