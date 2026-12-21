package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.CallPhase
import cn.youzifeile.chirp.media.CallState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AccountContinuationTest {
    private val me = Profile(alice.account, "Alice", 1, null)
    private val signed = SignedIn(alice, false, Lobby(me, emptyList(), emptyList(), Maintenance.Off),
        mapOf(me.id to me), emptyMap(), FriendList(), null)
    private val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
    private val active = MainState(busy = null, connected = true, site = site, signed = signed, sessionId = 10)
    private val request = ApplicationRecord(hexId(7), "Alice")
    private val pending = IdentitySlot(alice.account, alice.id, alice.fingerprint, request, true)

    @Test fun onlyTheDeniedSavedIdentityCanOfferManualSignInOnTheOpenSite() {
        val slot = pending.copy(pending = false)
        val saved = SavedLogin(site, slot, autoSignIn = true)
        val denied = active.copy(signed = null, failure = ClientFailure("SAVED_LOGIN_DENIED"),
            accounts = listOf(AccountChoice(alice.account, slot, null)), selected = alice.account, lastLogin = saved)
        assertEquals(saved, denied.savedSignInTarget)
        for (changed in listOf(
            denied.copy(connected = false), denied.copy(site = site.copy(pin = hexId(8, 48))),
            denied.copy(failure = null), denied.copy(failure = ClientFailure("DENIED")),
            denied.copy(selected = bob.account), denied.copy(accountsUnavailable = true),
            denied.copy(signed = signed), denied.copy(attempt = PairingAttempt(alice.account, bob.id)),
            denied.copy(lastLogin = saved.copy(slot = slot.copy(fingerprint = bob.fingerprint))),
            denied.copy(accounts = listOf(AccountChoice(alice.account, slot, pending.copy(device = bob.id)))),
        )) assertNull(changed.savedSignInTarget)
    }

    @Test fun aDeniedPasswordOnlyBelongsToTheSameAvailableRoomAndCommand() {
        val room = LobbyRoom("studio", "Studio", "", true, false, emptyList(), 0, false)
        val error = ClientFailure("CLIENT_ROOM_ENTRY_DENIED")
        val denied = active.copy(ticket = OperationTicket(room), failure = error)
        fun withRoom(value: LobbyRoom) = denied.copy(signed = signed.copy(
            lobby = signed.lobby.copy(rooms = listOf(value))))
        val here = withRoom(room)
        val idle = CallState()
        assertSame(error, here.entryDenialFor(room.id, idle))
        assertNull(here.entryDenialFor("other", idle))
        assertNull(here.copy(busy = Operation.Joining).entryDenialFor(room.id, idle))
        assertNull(here.copy(ticket = OperationTicket()).entryDenialFor(room.id, idle))
        assertNull(here.copy(failure = ClientFailure("DENIED")).entryDenialFor(room.id, idle))
        assertNull(here.entryDenialFor(room.id, CallState(room, CallPhase.Joining, hexId(5))))
        for (other in listOf(room.copy(name = "Other"), room.copy(passwordRequired = false),
            room.copy(waiting = 10), room.copy(id = "other"))) {
            assertNull(withRoom(other).entryDenialFor(other.id, idle))
        }
        assertSame(error, withRoom(room.copy(waiting = 2)).entryDenialFor(room.id, idle))
    }

    @Test fun activationOffersOnlyTheExactLocalRegistrationAndNeverSelectsItByItself() {
        val other = AccountChoice(bob.account, IdentitySlot(bob.account, bob.id, bob.fingerprint, null, false), null)
        val local = AccountChoice(alice.account, null, pending)
        val waiting = active.copy(signed = null, accounts = listOf(other, local), selected = other.id,
            failure = ClientFailure("ACTIVATION_REQUIRED"), pendingApplication = pending)
        assertEquals(pending, waiting.reviewTarget)
        assertEquals(other.id, waiting.selected)
        val recovery = pending.copy(application = request.copy(name = null))
        val replaced = pending.copy(application = request.copy(id = hexId(8)))
        val setup = SetupState(alice, request, checked = true, replacing = null)
        for (invalid in listOf(
            waiting.copy(site = null), waiting.copy(connected = false), waiting.copy(signed = signed),
            waiting.copy(setup = setup), waiting.copy(failure = null), waiting.copy(pendingApplication = null),
            waiting.copy(failure = ClientFailure("INVALID")), waiting.copy(accounts = listOf(other)),
            waiting.copy(accounts = listOf(local.copy(pending = replaced))),
            waiting.copy(pendingApplication = recovery, accounts = listOf(local.copy(pending = recovery))),
        )) assertNull(invalid.reviewTarget)
    }

    @Test fun aPhotoPickerResultWaitsForTheWakeCheckAndIsBoundToItsEditor() = runTest {
        val flow = MutableStateFlow(active)
        for (next in listOf(active, active.copy(sessionId = 11), active.copy(signed = null),
            active.copy(signed = signed.copy(ref = bob)), active.copy(profileDraft = ProfileDraft(name = "New")))) {
            flow.value = active.copy(checkingOnWake = true)
            val pendingResult = async(start = CoroutineStart.UNDISPATCHED) {
                flow.awaitAvatarEditor(active.sessionId, alice, active.profileDraft)
            }
            assertFalse(pendingResult.isCompleted)
            flow.value = next
            assertEquals(next == active, pendingResult.await())
        }
    }

    @Test fun restoringALoginNeverClaimsAnUnacknowledgedChangeWasSuccessful() {
        val token = ByteArray(32) { 7 }
        val lost = MainViewModel.Recovery(site, alice, token, checkLastChange = true)
        val retry = lost.forUnlock(false)
        val fresh = lost.forUnlock(true)
        lost.close()
        assertTrue(token.all { it == 0.toByte() })
        assertTrue(retry.previous!!.all { it == 7.toByte() })
        assertNull(fresh.previous)
        for (attempt in listOf(lost, retry, fresh)) {
            val restored = attempt.restored(active)
            assertEquals("RESTORED_CHANGE_UNKNOWN", restored.failure?.code)
            assertNull(restored.notice)
            assertNull(restored.intent)
            for (other in listOf(active.copy(site = null), active.copy(signed = null),
                active.copy(signed = signed.copy(ref = bob)), active.copy(site = site.copy(pin = hexId(33, 48))))) {
                assertSame(other, attempt.restored(other))
            }
            attempt.close()
        }
        val known = MainViewModel.Recovery(site, alice, null, checkLastChange = false)
        assertEquals(Success.LoginRestored, known.restored(active).notice)
        assertNull(known.restored(active).failure)
    }

    @Test fun partialStagingKeepsThePreviousSelectionAndCanReviewRegistrationOrRecovery() {
        val other = AccountChoice(bob.account, IdentitySlot(bob.account, bob.id, bob.fingerprint, null, false), null)
        val local = AccountChoice(alice.account, null, pending)
        for (slot in listOf(pending, pending.copy(application = request.copy(name = null)))) {
            val waiting = active.copy(signed = null, accounts = listOf(other, local.copy(pending = slot)), selected = other.id,
                failure = ClientFailure("STAGED_NOT_SELECTED"), pendingApplication = slot)
            assertEquals(slot, waiting.reviewTarget)
            assertEquals(other.id, waiting.selected)
            assertNull(waiting.copy(selected = slot.account).reviewTarget)
            assertNull(waiting.copy(pendingApplication = slot.copy(fingerprint = "70".repeat(48))).reviewTarget)
            assertNull(waiting.copy(accounts = listOf(other)).reviewTarget)
            assertNull(waiting.copy(connected = false).reviewTarget)
            assertNull(waiting.copy(signed = signed).reviewTarget)
        }
        val paired = pending.copy(application = null)
        assertNull(active.copy(signed = null, accounts = listOf(local.copy(pending = paired)),
            failure = ClientFailure("STAGED_NOT_SELECTED"), pendingApplication = paired).reviewTarget)
    }

    @Test fun anUnreadableIndexNeverBecomesAFirstVisitOrARevocationRecommendation() {
        val original = pending.copy(device = hexId(11), application = null, pending = false)
        val known = AccountChoice(alice.account, original, pending)
        val attempt = PairingAttempt(original.account, original.device)
        val before = active.copy(signed = null, accounts = listOf(known), selected = known.id, attempt = attempt,
            missing = pending, pendingApplication = pending, promoted = original,
            discardReview = DiscardReview(site, pending, DiscardStatus.Pending))
        val unavailable = before.withoutAccountIndex()
        assertTrue(unavailable.accountsUnavailable)
        assertNull(unavailable.choice)
        assertNull(unavailable.selected)
        assertNull(unavailable.discardReview)
        assertNull(unavailable.missing)
        assertNull(unavailable.pendingApplication)
        assertFalse(unavailable.canSignIn(original))
        assertNull(unavailable.attempt)
        val restored = unavailable.withAccountIndex(site, AccountIndex(listOf(known), original.account, attempt))
        assertFalse(restored.accountsUnavailable)
        assertEquals(original, restored.attempt?.savedIn(restored.accounts))
        assertTrue(restored.canSignIn(original))
        assertEquals(original, restored.promoted)
        val empty = unavailable.withAccountIndex(site, AccountIndex(emptyList(), null, null))
        assertNull(empty.promoted)
        assertFalse(empty.accountsUnavailable)
        assertNull(empty.attempt)
    }

    @Test fun checkingAndSigningInOnlyTargetsTheChosenIdentityAndAUsableApplication() {
        val old = pending.copy(device = hexId(11), application = null, pending = false)
        for (slot in listOf(pending, pending.copy(application = request.copy(name = null)))) {
            val choice = AccountChoice(alice.account, old, slot)
            val form = checkNotNull(slot.application)
            val receipt = Receipt(form.id, slot.account, "Alice", slot.fingerprint, form.kind, "pending")
            val key = checkNotNull(ReceiptKey.forSlot(site, slot))
            val state = active.copy(signed = null, accounts = listOf(choice), selected = alice.account)
            assertTrue(state.canSignIn(slot))
            assertTrue(state.copy(receipts = mapOf(key to receipt)).canSignIn(slot))
            assertTrue(state.copy(receipts = mapOf(key to receipt.copy(state = "approved"))).canSignIn(slot))
            for (changed in listOf(state.copy(receipts = mapOf(key to receipt.copy(state = "rejected"))),
                state.copy(missing = slot))) {
                assertFalse(changed.canSignIn(slot))
                assertTrue(changed.canSignIn(old))
            }
            assertTrue(state.copy(selected = null).canSignIn(slot))
            assertFalse(state.canSignIn(slot.copy(device = hexId(12))))
            if (form.registering) {
                val correcting = slot.copy(application = form.copy(correcting = true))
                assertFalse(state.copy(accounts = listOf(choice.copy(pending = correcting))).canSignIn(correcting))
            }
        }
    }

    @Test fun externalLinksOnlyProposeAValidSiteOnTheDisconnectedForm() {
        val invite = site.connectionCode()
        val empty = MainState(busy = null)
        assertEquals(site, empty.incomingSite(invite, launching = false))
        assertEquals(site, MainState().incomingSite(invite, launching = true))
        assertNull(MainState().incomingSite(invite, launching = false))
        assertNull(empty.incomingSite("chirp://verify", launching = true))
        assertNull(empty.incomingSite(" ".repeat(4096) + invite, launching = true))
        val review = active.copy(signed = null, accounts = listOf(AccountChoice(alice.account, null, pending)),
            selected = alice.account, failure = ClientFailure("ACTIVATION_REQUIRED"), pendingApplication = pending)
        val prior = site.copy(origin = "https://different.test")
        for (state in listOf(
            active, active.copy(signed = null), review, review.copy(connected = false), empty.copy(checkingOnWake = true),
            empty.copy(interrupted = true), empty.copy(setup = SetupState(alice, request, checked = true, replacing = null)),
            empty.copy(proposed = prior), empty.copy(siteInput = ""), empty.copy(siteInput = "partial"),
            empty.copy(busy = Operation.Connecting),
            empty.copy(comparison = Comparison(hexId(1), ComparisonKind.Request, 30_000)),
        )) assertNull(state.incomingSite(invite, launching = true))
        assertEquals(pending, review.reviewTarget)
    }
}
