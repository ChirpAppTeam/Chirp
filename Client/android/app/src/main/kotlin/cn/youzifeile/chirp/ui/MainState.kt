package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.CallState
import cn.youzifeile.chirp.media.CallPhase
import cn.youzifeile.chirp.media.RoomSwitch
import cn.youzifeile.chirp.media.RoomVerification
import cn.youzifeile.chirp.media.InvitationConflict
import cn.youzifeile.chirp.media.PreparedAvatar
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class Operation {
    Loading, OpeningSavedSite, Connecting, Unlocking, Recovering, Backup, Reading, Saving, Submitting, Checking,
    Joining, CheckingRoom, Switching, SigningOut, Preparing, Confirming, Clearing, ClearingFiles;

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

internal data class SetupState(
    val ref: DeviceRef, val request: ApplicationRecord, val exported: Boolean, val checked: Boolean,
    val replacing: IdentitySlot?,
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
// editing a shorter private note. The wire format still requires Friend.validLabel.
internal const val NOTE_DRAFT_LIMIT = 160
internal enum class ComparisonKind(val needsNetworkClock: Boolean) {
    Friend(false), Room(false), Request(true), Authorize(true)
}
internal enum class ComparisonStep { Waiting, Compare, Confirming }
internal class RoomPasswordChange(val room: String)
internal data class Comparison(
    val id: String, val kind: ComparisonKind, val deadline: Long,
    val target: PeerTarget? = null, val room: RoomVerification? = null, val qr: String? = null,
    val step: ComparisonStep = ComparisonStep.Waiting, val code: String? = null, val peer: DeviceRef? = null,
    val replacing: IdentitySlot? = null, val labelDraft: String? = null,
)
internal enum class Success {
    Issued, Paired, FriendSaved, Updated, Revoked, Cleared, FilesCleared, SignedOut, LoginRestored, Exported, Submitted,
}
internal data class MainState(
    val busy: Operation? = Operation.Loading, val failure: ClientFailure? = null, val notice: Success? = null,
    val ticket: OperationTicket = OperationTicket(), val cancellingJoin: Boolean = false,
    val clock: ClockReading = ClockReading(), val dynamicColor: Boolean = false,
    val proposed: Site? = null, val site: Site? = null, val connected: Boolean = false,
    val siteInput: String? = null,
    val accounts: List<AccountChoice> = emptyList(), val selected: String? = null, val setup: SetupState? = null,
    val accountsUnavailable: Boolean = false, val promoted: IdentitySlot? = null,
    val receipt: Receipt? = null, val missing: IdentitySlot? = null, val attempt: PairingAttempt? = null,
    val interrupted: Boolean = false, val checkingOnWake: Boolean = false,
    val signed: SignedIn? = null, val images: ProfileImages? = null,
    val comparison: Comparison? = null, val conflict: InvitationConflict? = null,
    val switching: RoomSwitch? = null, val openedEntry: String? = null,
    val devices: List<RegisteredDevice>? = null, val issued: List<String> = emptyList(),
    val issuedUnavailable: Boolean = false,
    val profileDraft: ProfileDraft = ProfileDraft(),
    val adminData: AdminData? = null, val intent: Administration.Intent? = null,
    val adminNeedsRefresh: Boolean = false, val roomDrafts: Map<String, RoomDraft> = emptyMap(),
    val passwordChange: RoomPasswordChange? = null,
    val sessionId: Long = 0, val launchConfirmation: IdentitySlot? = null,
    val pendingApplication: IdentitySlot? = null,
) {
    val choice get() = accounts.find { it.id == selected }

    // A cold ACTION_VIEW can arrive while the last site's index is still loading.
    // It may propose a site for review, never replace an ongoing interaction.
    fun incomingSite(raw: String, launching: Boolean): Site? {
        if (connected || signed != null || interrupted || checkingOnWake || setup != null ||
            comparison != null || launchConfirmation != null || failure != null || pendingApplication != null ||
            proposed != null || !siteInput.isNullOrBlank() || busy != null && !(launching && busy == Operation.Loading))
            return null
        if (raw.length !in 1..4096) return null
        return try { Site.parse(raw) } catch (_: Exception) { null }
    }

    fun withoutAccountIndex() = copy(accountsUnavailable = true, accounts = emptyList(), selected = null,
        receipt = null, missing = null, pendingApplication = null, launchConfirmation = null)

    fun withAccountIndex(site: Site, index: AccountIndex, resetForm: Boolean = false): MainState {
        val next = copy(site = site, accounts = index.choices, selected = index.selected, attempt = index.attempt,
            accountsUnavailable = false, promoted = promoted?.takeIf { this.site == site && index.choices.any { row -> row.active == it } })
        return if (resetForm || this.site != site || choice != next.choice)
            next.copy(receipt = null, missing = null, launchConfirmation = null)
        else next
    }

    // Checking a pending application can continue to sign-in only after an
    // explicit choice. A missing form needs resubmission, never a login.
    fun canSignIn(slot: IdentitySlot): Boolean {
        if (accountsUnavailable) return false
        if (!slot.pending) return slot == choice?.active
        if (slot != choice?.pending || slot == missing) return false
        val form = slot.application ?: return true
        return !form.correcting && !(receipt?.id == form.id && receipt.state == "rejected")
    }
    val reviewTarget get() = pendingApplication?.takeIf { pending ->
        siteReady && signed == null && setup == null && pending.pending && pending.application != null &&
            accounts.any { it.pending == pending } && when (failure?.code) {
                "ACTIVATION_REQUIRED" -> pending.application.registering
                "STAGED_NOT_SELECTED" -> pending.account != selected
                else -> false
            }
    }
    val idle get() = busy == null && !checkingOnWake
    val maintenance get() = signed?.lobby?.maintenance ?: Maintenance.Off
    val blocking get() = !idle || comparison != null || conflict != null || intent != null || switching != null
    // A minimized verification still permits reading the device list and using
    // the conversation. A waiting participant is not part of the chat audience.
    private val available get() = idle && conflict == null && switching == null && intent == null && failure == null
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
        val error = failure?.takeIf { it.code == "CLIENT_ROOM_ENTRY_DENIED" && idle } ?: return null
        val room = signed?.lobby?.rooms?.singleOrNull { it.id == id } ?: return null
        return error.takeIf { ticket.matchesPassword(room) && room.canEnter(maintenance, call) }
    }
    val siteReady get() = connected && site != null
    val canManage get() = signed?.admin == true && !adminNeedsRefresh && !blocking
    fun currentTarget(action: AdminAction, call: CallState): Boolean {
        val session = signed?.takeIf { it.admin } ?: return false
        if (action !is AdminAction.Kick) return !adminNeedsRefresh && adminData?.matches(action, session.lobby) == true
        val waiting = action.waiting ?: return action.matches(session.lobby)
        val target = action.target ?: return false
        if (call.entryID != waiting.localEntry || call.room?.id != action.room || call.phase == CallPhase.Leaving ||
            target.entry != action.entry || action.entry == call.entryID || target.account == session.ref.account) return false
        val applicant = call.waiting.singleOrNull { it.id == action.entry }?.applicant ?: return false
        val room = session.lobby.rooms.singleOrNull { it.id == action.room } ?: return false
        return applicant.account == target.account && applicant.device == waiting.device && !applicant.admitted &&
            room.waiting > 0 && room.members.none { it.entry == target.entry }
    }
}
