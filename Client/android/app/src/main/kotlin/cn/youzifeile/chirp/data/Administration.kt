package cn.youzifeile.chirp.data

import java.io.Closeable
import java.security.MessageDigest

internal fun onlineCertificateReminder(admin: Boolean, expires: Long?, now: Long): Long? =
    expires?.takeIf { admin && it > now && it - now in 1L..2_592_000L }

internal data class AdminData(
    val open: Boolean, val maintenance: Maintenance, val requests: List<Receipt>,
    val devices: List<RegisteredDevice>, val rooms: List<LobbyRoom>,
) {
    /** Recheck the object the operator saw, including the live room entry and maintenance revision. */
    fun matches(action: AdminAction, lobby: Lobby): Boolean = when (action) {
        is AdminAction.Registration -> action.open != open
        is AdminAction.Decision -> action.receipt.state == "pending" && action.receipt in requests
        is AdminAction.Member -> action.row in devices && when (action.operation) {
            AdminAction.Member.Operation.Reset -> true
            AdminAction.Member.Operation.Ban -> !action.row.banned
            AdminAction.Member.Operation.BanDevice -> !action.row.banned && !action.row.revoked
        }
        is AdminAction.Window -> action.revision == maintenance.revision && lobby.maintenance == maintenance &&
            (action.minutes > 0 || maintenance.active)
        is AdminAction.Kick -> rooms.any { it.id == action.room } && action.matches(lobby)
        is AdminAction.Room -> if (action.room == null) action.operation == AdminAction.Room.Operation.Create
            else action.room in rooms && lobby.rooms.any { it.sameSettings(action.room) }
    }
}

internal fun LobbyRoom.sameSettings(other: LobbyRoom) = id == other.id && name == other.name &&
    description == other.description && passwordRequired == other.passwordRequired && isDefault == other.isDefault

/** Match Go's strings.TrimSpace, including NEL but excluding the C0 information separators. */
internal object RoomInput {
    private fun String.trimSpace() = trim { it in '\t'..'\r' || it == '\u0085' || Character.isSpaceChar(it) }
    fun name(input: String) = input.trimSpace().takeIf { value ->
        value.utf8Length(320) > 0 && value.codePointCount(0, value.length) <= 80 && value.none(Char::isISOControl)
    }
    fun description(input: String) = input.replace("\r\n", "\n").trimSpace().takeIf { value ->
        value.utf8Length(1120) >= 0 && value.codePointCount(0, value.length) <= 280 &&
            value.none { it.isISOControl() && it != '\n' }
    }
    fun password(input: CharSequence) = input.utf8Length(512) > 0 &&
        Character.codePointCount(input, 0, input.length) in 8..128 && input.none(Char::isISOControl)
}

/** Null follows the server. An empty description deliberately asks to restore its default. */
internal data class RoomDraft(val name: String? = null, val description: String? = null) {
    fun committed(operation: AdminAction.Room.Operation) = when (operation) {
        AdminAction.Room.Operation.Rename, AdminAction.Room.Operation.Create -> copy(name = null)
        AdminAction.Room.Operation.Describe -> copy(description = null)
        AdminAction.Room.Operation.Delete -> RoomDraft()
        else -> this
    }
}

internal sealed class AdminAction(val path: String) {
    abstract fun body(): Fields
    class Registration(val open: Boolean) : AdminAction("/admin/registration") {
        override fun body() = fields("open" to open)
    }
    class Decision(val receipt: Receipt, val approve: Boolean) :
        AdminAction(if (approve) "/admin/approve" else "/admin/reject") {
        override fun body(): Fields {
            verify(receipt.state == "pending")
            return fields("request" to receipt.id, "fingerprint" to receipt.fingerprint)
        }
    }
    class Member(val row: RegisteredDevice, val operation: Operation) : AdminAction(operation.path) {
        enum class Operation(val path: String) {
            Reset("/admin/reset-name"), Ban("/admin/ban-account"), BanDevice("/admin/ban-device")
        }
        override fun body(): Fields = if (operation == Operation.BanDevice)
            fields("account" to row.account.unhex(), "device" to row.id.unhex())
            else fields("account" to row.account.unhex())
    }
    class Kick(val room: String, val entry: String, val target: RoomPerson? = null,
               val waiting: WaitingTarget? = null) : AdminAction("/admin/room/kick") {
        // The public lobby has only a waiting count. A waiting target needs the originating call's snapshot.
        data class WaitingTarget(val localEntry: String, val device: String)
        fun matches(lobby: Lobby) = waiting == null && target?.entry == entry &&
            lobby.rooms.singleOrNull { it.id == room }?.members?.singleOrNull { it.entry == entry } == target

        override fun body(): Fields {
            verify(roomIDPattern.matches(room) && entryIDPattern.matches(entry) && (target == null || target.entry == entry))
            return fields("room" to room, "entry_id" to entry)
        }
    }
    class Room(val room: LobbyRoom?, val operation: Operation, private var value: String = "") : AdminAction(operation.path) {
        enum class Operation(val path: String) {
            Create("/admin/room/create"), Rename("/admin/room/rename"), Describe("/admin/room/description"),
            Password("/admin/room/password"), Clear("/admin/room/clear-password"), Delete("/admin/room/delete")
        }
        override fun body(): Fields = buildMap {
            verify((room == null) == (operation == Operation.Create))
            if (room != null) put("room", room.id)
            when (operation) {
                Operation.Create, Operation.Rename -> {
                    put("name", RoomInput.name(value) ?: invalid("INVALID_NAME"))
                }
                Operation.Describe -> {
                    put("description", RoomInput.description(value) ?: invalid("INVALID_DESCRIPTION"))
                }
                Operation.Password -> {
                    verify(RoomInput.password(value), "INVALID_ROOM_PASSWORD")
                    put("password", value)
                }
                Operation.Clear -> Unit
                Operation.Delete -> verify(room?.isDefault == false)
            }
        }
        fun releasePassword() { if (operation == Operation.Password) value = "" }
    }
    class Window(val revision: Long, val minutes: Int) : AdminAction("/admin/maintenance") {
        override fun body(): Fields {
            verify(minutes in 0..1440, "INVALID_DURATION")
            return fields("revision" to revision, "minutes" to minutes)
        }
    }
}

internal class Administration(private val api: Gateway, private val elapsed: () -> Long) : Closeable {
    class Intent(val action: AdminAction, internal val wire: ByteArray, internal val challenge: String, val deadline: Long)
    private var pending: Intent? = null
    private var serial = 0L
    suspend fun read(): AdminData {
        val settings = api.post("/admin/settings").obj()
        return AdminData(settings.flag("registration"), Maintenance.parse(settings["maintenance"]),
            api.post("/admin/requests").array().map(Receipt::parse).also { list ->
                verify(list.all { it.state == "pending" } && list.distinctBy { it.id }.size == list.size)
            },
            api.post("/admin/members").array().map(RegisteredDevice::parse).also { list ->
                verify(list.distinctBy { it.id }.size == list.size)
            },
            api.post("/admin/rooms").array().map { LobbyRoom.parse(it, config = true) }.also { list ->
                verify(list.distinctBy { it.id }.size == list.size)
            })
    }
    suspend fun prepare(action: AdminAction): Intent {
        close()
        val ticket = serial
        val wire = try { Cbor.encode(action.body()) }
        finally { (action as? AdminAction.Room)?.releasePassword() }
        try {
            val deadline = elapsed() + 60_000
            val reply = api.request(action.path, wire)
            if (reply.status != 428) { reply.checked(); invalid() }
            val challenge = reply.body.obj()
            verify(ticket == serial && challenge.text("operation") == action.path &&
                MessageDigest.isEqual(sha384(wire), challenge.bin("digest", 48)) && elapsed() < deadline, "INTENT_EXPIRED")
            return Intent(action, wire, challenge.id("challenge"), deadline).also { pending = it }
        } catch (e: Throwable) { wire.fill(0); throw e }
    }
    suspend fun confirm(intent: Intent): Any? {
        verify(pending === intent, "INTENT_EXPIRED")
        pending = null
        serial++
        return intent.wire.using {
            verify(elapsed() < intent.deadline, "INTENT_EXPIRED")
            val action = intent.action
            val reply = api.request(action.path, it, intent.challenge)
            // The store may have rejected removal of its last usable administrator.
            // A 403 does not tell us whether that was the reason.
            if (reply.status == 403 && reply.body == "DENIED" && action is AdminAction.Member &&
                action.operation != AdminAction.Member.Operation.Reset)
                throw ChirpException("CLIENT_ADMIN_BAN_DENIED", reply.status)
            reply.checked().also { result -> checkResult(action, result) }
        }
    }
    // A successful HTTP exchange alone cannot confirm that a structured
    // response is for the room or maintenance revision the operator reviewed.
    private fun checkResult(action: AdminAction, result: Any?) {
        when (action) {
            is AdminAction.Window -> {
                val window = Maintenance.parse(result)
                verify(window.revision == action.revision + 1 && window.active == (action.minutes > 0))
            }
            is AdminAction.Room -> {
                if (action.operation == AdminAction.Room.Operation.Delete) return
                val saved = LobbyRoom.parse(result, config = true)
                val before = action.room
                verify(if (before == null) !saved.isDefault else saved.id == before.id && saved.isDefault == before.isDefault)
                when (action.operation) {
                    AdminAction.Room.Operation.Create, AdminAction.Room.Operation.Rename ->
                        verify(saved.name == action.body().text("name"))
                    AdminAction.Room.Operation.Describe -> {
                        val requested = action.body().text("description")
                        verify(requested.isEmpty() || saved.description == requested)
                    }
                    AdminAction.Room.Operation.Password -> verify(saved.passwordRequired)
                    AdminAction.Room.Operation.Clear -> verify(!saved.passwordRequired)
                    AdminAction.Room.Operation.Delete -> Unit
                }
            }
            else -> Unit
        }
    }
    fun expire() {
        if (pending?.let { elapsed() >= it.deadline } == true) close()
    }
    override fun close() {
        serial++
        pending?.wire?.fill(0)
        pending = null
    }
}
