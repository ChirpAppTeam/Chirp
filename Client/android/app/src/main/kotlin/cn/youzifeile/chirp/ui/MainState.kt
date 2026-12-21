package cn.youzifeile.chirp.ui

import android.net.Uri
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.CallState
import cn.youzifeile.chirp.media.CallPhase
import cn.youzifeile.chirp.media.RoomSwitch
import cn.youzifeile.chirp.media.PreparedAvatar
import cn.youzifeile.chirp.media.VerificationChoice
import cn.youzifeile.chirp.media.verificationChoices
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class Operation {
    Loading, OpeningSavedSite, Connecting, Unlocking, Recovering, Backup, Reading, Saving, Submitting, Checking,
    RefreshingRooms, Joining, CheckingRoom, Switching, SigningOut, Preparing, Confirming, Clearing, ClearingFiles;

    val joining get() = this == Joining || this == Switching || this == CheckingRoom
}
// Identifies a single command across recompositions. Only the non-secret
// destination is needed to route a denial to its original password field.
internal class OperationTicket(room: LobbyRoom? = null) {
    private val id = room?.takeIf { it.passwordRequired }?.id
    private val name = room?.name
    fun matchesPassword(room: LobbyRoom) = room.passwordRequired && room.id == id && room.name == name
}

internal fun LobbyRoom.canEnter(maintenance: Maintenance, call: CallState) =
    id != call.room?.id && !maintenance.active && canRequestPlace && (call.room == null || call.canSwitchRooms)

internal data class SavedBackupFile(val uri: Uri?, val name: String)

internal data class SetupState(
    val ref: DeviceRef,
    val request: ApplicationRecord,
    val keyFile: SavedBackupFile? = null,
    val passwordFile: SavedBackupFile? = null,
    val checked: Boolean = false,
    val replacing: IdentitySlot? = null,
    val replacingActive: IdentitySlot? = null,
    val needsManualReadBack: Boolean = false,
) {
    val exported get() = keyFile != null && passwordFile != null
    val anySaved get() = keyFile != null || passwordFile != null
}

internal data class ReceiptNotice(
    val site: Site,
    val receipt: Receipt,
    val slot: IdentitySlot?,
    val checked: Boolean,
)

internal enum class DiscardStatus { Pending, Rejected, Missing, NonRegistration }

internal data class DiscardReview(
    val site: Site,
    val slot: IdentitySlot,
    val status: DiscardStatus,
)

internal data class ProfileDraft(
    val name: String? = null, val replacement: PreparedAvatar? = null, val removing: Boolean = false,
    val nameSaved: Boolean = false,
) {
    val changesAvatar get() = replacement != null || removing
    fun changes(current: String) = changesAvatar || (name != null && name.trim() != current)
    fun stage(image: PreparedAvatar? = null, remove: Boolean = false) =
        copy(replacement = image, removing = remove, nameSaved = false)

    suspend fun save(currentName: String, rename: suspend (String) -> Unit,
                     avatar: suspend (ByteArray?) -> Unit, update: (ProfileDraft) -> Unit) {
        val next = name?.trim() ?: currentName
        verify(validName(next), "INVALID_NAME")
        val changing = next != currentName
        if (changing) rename(next)
        // The server can assign a suffix. Even a no-op nickname must follow the live
        // profile if the avatar write fails and the user retries later.
        update(copy(name = null, nameSaved = nameSaved || changing))
        currentCoroutineContext().ensureActive()
        if (changesAvatar) avatar(replacement?.png)
        update(ProfileDraft())
    }
}
// A valid nickname can contain 80 supplementary Unicode characters. Keep it intact while
// editing the account note. The wire format still requires Friend.validLabel.
internal const val NOTE_DRAFT_LIMIT = 160
internal enum class ComparisonKind(val needsNetworkClock: Boolean) {
    Request(true), Authorize(true), Friend(false)
}
internal enum class ComparisonStep { Waiting, Compare, Confirming }
internal class RoomPasswordChange(val room: String)
internal data class Comparison(
    val id: String, val kind: ComparisonKind, val deadline: Long,
    val qr: String? = null,
    val step: ComparisonStep = ComparisonStep.Waiting, val code: String? = null, val peer: DeviceRef? = null,
    val replacing: IdentitySlot? = null,
    val room: VerificationChoice? = null, val note: String = "", val minimized: Boolean = false,
)
internal enum class Success {
    Issued, Paired, VerifiedLocally, Forgotten, Updated, Revoked, Cleared, FilesCleared, SignedOut, LoginRestored, Exported, Submitted,
}
internal data class MainState(
    val busy: Operation? = Operation.Loading, val failure: ClientFailure? = null, val notice: Success? = null,
    val ticket: OperationTicket = OperationTicket(), val cancellingJoin: Boolean = false,
    val clock: ClockReading = ClockReading(), val dynamicColor: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.System,
    val sites: List<Site> = emptyList(),
    val lastLogin: SavedLogin? = null,
    val choosingSite: Boolean = false,
    val autoSignIn: Boolean = false,
    val proposed: Site? = null, val site: Site? = null, val connected: Boolean = false,
    // A non-null draft keeps the manual entry dialog open, even when the field is empty.
    val siteInput: String? = null,
    val accounts: List<AccountChoice> = emptyList(), val selected: String? = null, val setup: SetupState? = null,
    val accountsUnavailable: Boolean = false, val promoted: IdentitySlot? = null,
    val receipts: Map<ReceiptKey, Receipt> = emptyMap(),
    val receiptNotice: ReceiptNotice? = null,
    val missing: IdentitySlot? = null,
    val missingResubmit: IdentitySlot? = null,
    val discardReview: DiscardReview? = null,
    val attempt: PairingAttempt? = null,
    val pickup: PairingPickupSummary? = null,
    val interrupted: Boolean = false, val checkingOnWake: Boolean = false,
    val signed: SignedIn? = null, val images: ProfileImages? = null,
    val comparison: Comparison? = null,
    val roomReview: VerificationChoice? = null,
    val reviewedInvitations: Set<String> = emptySet(),
    val switching: RoomSwitch? = null, val openedEntry: String? = null,
    val devices: List<RegisteredDevice>? = null, val issued: List<String> = emptyList(),
    val issuedUnavailable: Boolean = false,
    val profileDraft: ProfileDraft = ProfileDraft(),
    val adminData: AdminData? = null, val intent: Administration.Intent? = null,
    val adminNeedsRefresh: Boolean = false, val roomDrafts: Map<String, RoomDraft> = emptyMap(),
    val passwordChange: RoomPasswordChange? = null,
    val sessionId: Long = 0,
    val pendingApplication: IdentitySlot? = null,
) {
    val choice get() = accounts.find { it.id == selected }

    fun receiptFor(slot: IdentitySlot): Receipt? {
        val currentSite = site ?: return null
        val key = ReceiptKey.forSlot(currentSite, slot) ?: return null
        return receipts[key]
    }

    fun savedAvatarFor(slot: IdentitySlot): ByteArray? {
        val currentSite = site ?: return null
        val saved = lastLogin ?: return null
        return if (saved.matches(currentSite, slot)) saved.avatarPng else null
    }

    fun roomChoices(call: CallState): List<VerificationChoice> {
        if (!call.admitted || call.phase == CallPhase.Leaving || signed == null) return emptyList()
        val targets = call.verificationTargets.filter { target ->
            target.site == site && target.room == call.room?.id && target.localEntry == call.entryID &&
                target.session == call.audience?.session
        }
        return signed.verificationChoices(targets, call.members.map { it.author })
    }

    fun withRoomReview(choice: VerificationChoice?): MainState {
        val id = choice?.invitation?.id
        return copy(roomReview = choice,
            reviewedInvitations = if (id == null) reviewedInvitations else reviewedInvitations + id)
    }

    // A cold ACTION_VIEW can arrive while the last site's index is still loading.
    // It may propose a site for review, never replace an ongoing interaction.
    fun incomingSite(raw: String, launching: Boolean): Site? {
        if (connected || signed != null || interrupted || checkingOnWake || setup != null ||
            comparison != null || failure != null || pendingApplication != null ||
            discardReview != null || receiptNotice != null || missingResubmit != null ||
            proposed != null || siteInput != null || busy != null && !(launching && busy == Operation.Loading))
            return null
        if (raw.length !in 1..4096) return null
        return try { Site.parse(raw) } catch (_: Exception) { null }
    }

    fun withoutAccountIndex() = copy(accountsUnavailable = true, accounts = emptyList(), selected = null,
        attempt = null, pickup = null, missing = null, missingResubmit = null, discardReview = null,
        receiptNotice = null, pendingApplication = null)

    fun withAccountIndex(site: Site, index: AccountIndex, resetForm: Boolean = false): MainState {
        val next = copy(
            site = site,
            accounts = index.choices,
            selected = index.selected,
            attempt = index.attempt,
            pickup = index.pickup,
            accountsUnavailable = false,
            promoted = promoted?.takeIf { this.site == site && index.choices.any { row -> row.active?.sameIdentity(it) == true } },
        )
        return if (resetForm || this.site != site) {
            next.copy(missing = null, missingResubmit = null, discardReview = null)
        } else next
    }

    // Checking a pending application can continue to sign-in only after approval or an
    // explicit choice. A missing form needs resubmission, never a login.
    fun canSignIn(slot: IdentitySlot): Boolean {
        if (accountsUnavailable) return false
        val row = accounts.find { it.id == slot.account } ?: return false
        if (!slot.pending) return row.active?.sameIdentity(slot) == true
        if (row.pending?.sameIdentity(slot) != true || slot == missing) return false
        val form = slot.application ?: return true
        return !form.correcting && receiptFor(slot)?.state != "rejected"
    }

    val savedSignInTarget get() = lastLogin?.takeIf { saved ->
        failure?.code == "SAVED_LOGIN_DENIED" && siteReady && site == saved.site && signed == null &&
            setup == null && attempt == null && pickup == null && choice?.pending == null &&
            selected == saved.slot.account && !saved.slot.pending && canSignIn(saved.slot)
    }

    val reviewTarget get() = pendingApplication?.takeIf { pending ->
        siteReady && signed == null && setup == null && pending.pending && pending.application != null &&
            accounts.any { it.pending?.sameIdentity(pending) == true } && when (failure?.code) {
                "ACTIVATION_REQUIRED" -> pending.application.registering
                "STAGED_NOT_SELECTED" -> pending.account != selected
                else -> false
            }
    }
    val idle get() = busy == null && !checkingOnWake
    val maintenance get() = signed?.lobby?.maintenance ?: Maintenance.Off
    val blocking get() = !idle || comparison != null || intent != null || switching != null
    // A minimized verification still permits reading the device list and using
    // the conversation. A waiting participant is not part of the chat audience.
    private val available get() = idle && switching == null && intent == null && failure == null
    fun canUseChat(call: CallState, obscured: Boolean) = !obscured && available && call.failure == null
    val canReadDevices get() = signed != null && available
    val canChangeDevices get() = canReadDevices && comparison == null
    fun revocable(device: RegisteredDevice): Boolean {
        val own = signed?.ref ?: return false
        return device.account == own.account && device.id != own.id && !device.revoked && !device.banned &&
            device in devices.orEmpty()
    }
    val canJoin get() = !blocking && signed != null && !maintenance.active
    fun entryDenialFor(id: String?, call: CallState): ClientFailure? {
        val error = failure?.takeIf { it.code == "CLIENT_ROOM_ENTRY_DENIED" && it.leftRoom == null && idle } ?: return null
        val room = signed?.lobby?.rooms?.singleOrNull { it.id == id } ?: return null
        return error.takeIf { ticket.matchesPassword(room) && room.canEnter(maintenance, call) }
    }
    val siteReady get() = connected && site != null
    val canManage get() = signed?.admin == true && !adminNeedsRefresh && !blocking
    fun currentTarget(action: AdminAction, call: CallState, now: Long = 0L): Boolean {
        val session = signed?.takeIf { it.admin } ?: return false
        if (action !is AdminAction.Kick) return !adminNeedsRefresh && adminData?.matches(action, session.lobby) == true
        val waiting = action.waiting ?: return action.matches(session.lobby)
        val target = action.target ?: return false
        if (!call.admitted || call.entryID != waiting.localEntry || call.room?.id != action.room || call.phase == CallPhase.Leaving ||
            target.entry != action.entry || action.entry == call.entryID || target.account == session.ref.account) return false
        val applicant = call.waiting.singleOrNull { it.id == action.entry && it.expires > now }?.applicant ?: return false
        val room = session.lobby.rooms.singleOrNull { it.id == action.room } ?: return false
        return applicant.account == target.account && applicant.device == waiting.device && !applicant.admitted &&
            room.waiting > 0 && room.members.none { it.entry == target.entry }
    }
}
