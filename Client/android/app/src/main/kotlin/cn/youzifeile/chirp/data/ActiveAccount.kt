package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.RoomTrust
import java.io.IOException
import java.net.ProtocolException
import java.nio.charset.CharacterCodingException
import javax.net.ssl.SSLException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val Exception.interruption: Boolean get() = when (this) {
    is ChirpException -> (status in 500..599 && code != "MAINTENANCE") || code in setOf(
        "CLIENT_NETWORK_FAILURE", "CLIENT_NETWORK_TIMEOUT", "CLIENT_NETWORK_UNAVAILABLE", "TUNNEL_CLOSED", "TUNNEL_INTERRUPTED",
    )
    // Certificate, framing and text validation failures also subclass IOException.
    // They must never prompt a continuity retry or retain a malformed directory.
    is SSLException, is ProtocolException, is CharacterCodingException -> false
    is IOException, is TimeoutCancellationException -> true
    else -> false
}

/** A locally elapsed lease can be revalidated. A stale signature or version may never take this path. */
internal class ExpiredAuthorization : ChirpException("AUTHORIZATION_STALE")

internal fun Directory.checkDeadline(elapsed: Long, wall: Long) {
    if (elapsed >= until || wall >= wallUntil) throw ExpiredAuthorization()
}

internal data class SignedIn(
    val ref: DeviceRef, val admin: Boolean, val lobby: Lobby, val profiles: Map<String, Profile>,
    val allowed: Map<String, DeviceRef>, val friends: FriendList,
    val certificateExpiry: Long?,
) {
    val me get() = profiles.getValue(ref.account)
    fun trusted(friend: Friend) = allowed[friend.ref.id] == friend.ref
}

internal fun Map<String, Profile>.mergeProfiles(rows: List<Profile>): Map<String, Profile> =
    rows.associate { incoming ->
        val old = this[incoming.id]
        incoming.id to (old?.takeIf { it.revision >= incoming.revision } ?: incoming)
    }

/**
 * One connection and one authenticated device. The owner serializes all mutations on its
 * dispatcher. A slow avatar or directory read must never extend a signed authorization.
 */
internal class ActiveAccount(
    val api: Gateway,
    val local: LocalDevice,
    val login: Login,
    pins: Pins,
    private val elapsed: () -> Long,
    private val deny: (String, String?) -> Unit,
) {
    private var stopped = false
    private var directory: Directory? = null
    private var profiles = emptyMap<String, Profile>()
    private var lobby: Lobby? = null
    private var lobbyUpdate = 0L
    private var friends = FriendList()
    private var syncInvalid = false
    private var endSession: ((Exception) -> Unit)? = null
    private val sync = FriendSync(api, local, pins) {
        if (!stopped && !syncInvalid) {
            syncInvalid = true
            endSession?.invoke(ChirpException("FRIEND_SYNC_INVALID"))
        }
    }
    private val refreshing = Mutex()
    private val deniedDevices = mutableSetOf<String>()
    private val deniedAccounts = mutableSetOf<String>()
    private var selfDenied = false
    private var historyFailure: Exception? = null
    val administration = if (login.admin) Administration(api, elapsed) else null
    val authority = Authority(api, pins, elapsed, onFailure = { error ->
        if (!stopped && historyFailure == null) {
            historyFailure = error
            endSession?.invoke(error)
        }
    }) { account, device ->
        if (!stopped) {
            if (device == null) deniedAccounts.add(account) else deniedDevices.add(device)
            if (account == local.account && (device == null || device == local.id)) selfDenied = true
            directory = directory?.let { it.copy(allowed = filter(it)) }
            deny(account, device)
            if (selfDenied) endSession?.invoke(ChirpException("IDENTITY_BLACKLISTED")) else changed()
        }
    }
    var changed: () -> Unit = {}
    var trustChanged: (RoomTrust) -> Unit = {}

    private fun filter(value: Directory) = value.allowed.filterValues {
        it.ref.account !in deniedAccounts && it.ref.id !in deniedDevices
    }
    fun canRestore(error: Exception) = !stopped && !selfDenied && !syncInvalid && historyFailure == null &&
        (error is ExpiredAuthorization || error.interruption)

    fun check() {
        verify(!stopped, "SESSION_ENDED")
        historyFailure?.let { throw it }
        verify(!syncInvalid, "FRIEND_SYNC_INVALID")
        verify(!selfDenied, "IDENTITY_BLACKLISTED")
        verify(api.isOpen, "TUNNEL_CLOSED")
        (directory ?: invalid("AUTHORIZATION_STALE")).checkDeadline(elapsed(), nowSeconds())
    }
    fun trust(): RoomTrust {
        check()
        return RoomTrust(api.site, checkNotNull(directory), friends, elapsed)
    }
    fun snapshot(): SignedIn {
        check()
        return SignedIn(local.ref, login.admin, checkNotNull(lobby), profiles,
            checkNotNull(directory).allowed.mapValues { it.value.ref }, friends,
            api.onlineExpiry.takeIf { login.admin })
    }

    /** Nothing is published until every required read and the exact-device comparison succeed. */
    suspend fun load(): Authorized {
        refreshTrust()
        refreshProfiles()
        apply(api.lobby(local.account))
        check()
        return checkNotNull(directory).match(local.ref) ?: invalid("IDENTITY_CHANGED")
    }

    private fun apply(update: Lobby) {
        check()
        val old = lobby?.maintenance
        verify(old == null || update.maintenance.revision > old.revision || update.maintenance == old, "INVALID_RESPONSE")
        lobbyUpdate++
        lobby = update
        apply(update.me)
        changed()
    }
    suspend fun freshInvitations(): List<Invitation> {
        check()
        val revision = lobbyUpdate
        val result = api.lobby(local.account).invitations
        check()
        // A newer stream snapshot wins. This read must not replace room, profile or maintenance state.
        if (revision == lobbyUpdate) replaceInvitations(result)
        return checkNotNull(lobby).invitations
    }
    fun removeInvitation(id: String) {
        check()
        replaceInvitations(checkNotNull(lobby).invitations.filterNot { it.id == id })
    }
    private fun replaceInvitations(values: List<Invitation>) {
        val old = checkNotNull(lobby)
        if (old.invitations == values) return
        lobbyUpdate++
        lobby = old.copy(invitations = values)
        changed()
    }
    fun apply(profile: Profile) {
        check()
        val old = profiles[profile.id] ?: return
        if (profile.revision > old.revision) {
            profiles = profiles + (profile.id to profile)
            changed()
        }
    }
    suspend fun refreshProfiles() {
        val rows = try { api.profiles(local.account) }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e.interruption && profiles.isNotEmpty() && api.isOpen) return
            throw e
        }
        check()
        profiles = profiles.mergeProfiles(rows)
        changed()
    }
    suspend fun refreshTrust() = refreshing.withLock {
        if (directory != null) check()
        val incoming = authority.refresh(local.ref)
        if (directory != null) check()
        directory = incoming.copy(allowed = filter(incoming))
        trustChanged(trust())
        changed()
        sync.refresh(::accept)
    }
    private fun accept(value: FriendList) {
        check()
        verify(value.version >= friends.version, "AUTHORIZATION_STALE")
        friends = value
        trustChanged(trust())
        changed()
    }

    suspend fun edit(old: Friend, label: String?) {
        check()
        sync.update(::check, { it.editing(old, label) }, ::accept)
    }

    suspend fun save(ref: DeviceRef, label: String, current: () -> Unit) {
        check()
        authority.requireCurrent(ref)
        fun validate() {
            check()
            current()
            verify(ref.id !in deniedDevices && ref.account !in deniedAccounts, "IDENTITY_BLACKLISTED")
        }
        sync.update(::validate, { it.adding(Friend(ref, label.trim())) }, ::accept)
    }

    fun monitor(parent: CoroutineScope, ended: (Exception) -> Unit): Job {
        endSession = ended
        val dispatcher = parent.coroutineContext.minusKey(Job)
        val job = SupervisorJob(parent.coroutineContext[Job])
        val scope = CoroutineScope(dispatcher + job)
        fun watch(block: suspend CoroutineScope.() -> Unit) = scope.launch {
            try { block() }
            catch (e: Exception) { if (isActive && !stopped) ended(e) }
        }
        watch {
            api.events("/events") { event ->
                val snapshot = Lobby.parse(event, local.account)
                withContext(dispatcher) { ensureActive(); apply(snapshot) }
            }
        }
        watch { while (isActive) { delay(1000); check() } }
        fun repeatEvery(interval: Long, refresh: suspend () -> Unit) = watch {
            var next = elapsed() + interval
            while (isActive) {
                delay(next - elapsed())
                ensureActive()
                next = elapsed() + interval
                refresh()
            }
        }
        repeatEvery(20_000) { refreshTrust() }
        repeatEvery(20_000) { refreshProfiles() }
        return job
    }

    // A silent recovery may take ownership of the device and continuity bytes. It never carries a room.
    fun retire(retainDevice: Boolean) {
        stopped = true
        endSession = null
        changed = {}
        trustChanged = {}
        administration?.close()
        if (!retainDevice) {
            local.close()
            login.continuity.fill(0)
        }
    }
}
