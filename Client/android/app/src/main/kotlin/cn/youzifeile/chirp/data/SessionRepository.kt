package cn.youzifeile.chirp.data

import java.text.Normalizer

private fun Fields.memberName(key: String) = text(key).also { verify(validName(it)) }

internal data class Profile(val id: String, val name: String, val revision: Long, val avatarRevision: String?) {
    companion object {
        fun parse(value: Any?) = value.obj().run {
            Profile(bin("account", 32).hex(), memberName("display_name"), long("profile_revision"),
                optionalText("avatar_revision")?.also { verify(digestPattern.matches(it)) })
        }
    }
}
internal data class Maintenance(val revision: Long, val active: Boolean, val startedAt: Long, val deadlineAt: Long) {
    // The scheduled end is informational. Only an ordered site update can lift the restrictions.
    fun awaitingEnd(now: Long) = active && now >= deadlineAt

    companion object {
        val Off = Maintenance(0, false, 0, 0)
        fun parse(value: Any?) = value.obj().run {
            Maintenance(long("revision"), flag("active"), long("started_at"), long("deadline_at")).also {
                verify(if (it.active) it.startedAt in 1 until it.deadlineAt && it.deadlineAt <= 253402300799
                    else it.startedAt == 0L && it.deadlineAt == 0L)
            }
        }
    }
}
internal data class RoomPerson(val entry: String, val account: String, val name: String)

internal enum class RoomFilter {
    All, Occupied, Available, Open;

    fun accepts(room: LobbyRoom) = when (this) {
        All -> true
        Occupied -> room.occupied > 0
        Available -> room.canRequestPlace
        Open -> !room.passwordRequired
    }
}

/** Only display text is folded. Account IDs, entry IDs and fingerprints remain literal. */
internal class DirectorySearch(input: String) {
    val text = input.trim()
    private val folded = fold(text)
    private fun fold(value: String) = Normalizer.normalize(value, Normalizer.Form.NFD)
        .filterNot { it.category == CharCategory.NON_SPACING_MARK }

    fun label(value: String) = value.contains(text, true) ||
        folded.isNotEmpty() && fold(value).contains(folded, true)
    fun identifier(value: String) = value.contains(text, true)
    fun rooms(values: List<LobbyRoom>, defaultTitle: String, filter: RoomFilter = RoomFilter.All): List<LobbyRoom> {
        if (text.isEmpty() && filter == RoomFilter.All) return values
        return values.filter { room ->
            filter.accepts(room) && (text.isEmpty() || identifier(room.id) || label(room.name) || label(room.description) ||
                room.usesDefaultTitle && label(defaultTitle) || room.members.any { label(it.name) })
        }
    }
}

internal data class LobbyRoom(val id: String, val name: String, val description: String, val passwordRequired: Boolean,
                              val isDefault: Boolean, val members: List<RoomPerson>, val waiting: Int, val hasPlace: Boolean) {
    val occupied get() = members.size + waiting
    val full get() = occupied == 10
    // The server returns the same entry for a retry by its current login, even at capacity.
    val canRequestPlace get() = !full || hasPlace
    val usesDefaultTitle get() = isDefault && (name.isBlank() || name == "公开大厅")
    companion object {
        fun parse(value: Any?, config: Boolean = false) = value.obj().run {
            val people = if (config) emptyList() else items("members").map { row ->
                row.obj().run { RoomPerson(id("entry_id"), bin("account", 32).hex(), memberName("display_name")) }
            }
            val waiting = if (config) 0 else int("waiting_count")
            val id = text("room_id")
            verify(roomIDPattern.matches(id) && (config || int("max_members") == 10) && people.size <= 10 &&
                waiting <= 10 - people.size && people.distinctBy { it.entry }.size == people.size &&
                people.distinctBy { it.account }.size == people.size)
            LobbyRoom(id, text("display_name"), text("description"), flag("password_required"),
                flag("is_default"), people, waiting, !config && flag("has_place"))
        }
    }
}

internal data class Lobby(val me: Profile, val rooms: List<LobbyRoom>, val invitations: List<Invitation>,
                          val maintenance: Maintenance) {
    // A lobby update can precede or follow the ordered room switch. Keep the raw
    // invitations and project again when either snapshot changes.
    fun incoming(target: RoomVerification): Invitation? {
        if (me.id != target.local.account) return null
        val room = rooms.singleOrNull { it.id == target.room && it.hasPlace } ?: return null
        if (room.members.none { it.entry == target.localEntry && it.account == target.local.account } ||
            room.members.none { it.entry == target.peerEntry && it.account == target.peer.account }) return null
        return invitations.singleOrNull(target::matches)
    }

    companion object {
        fun parse(value: Any?, owner: String): Lobby = value.obj().run {
            val profile = Profile.parse(get("profile"))
            val rooms = items("rooms").map { LobbyRoom.parse(it) }
            verify(profile.id == owner && rooms.distinctBy { it.id }.size == rooms.size)
            for (room in rooms) {
                val admitted = room.members.any { it.account == owner }
                verify(if (room.hasPlace) admitted || room.waiting > 0 else !admitted)
            }
            val invites = items("invitations").also { verify(it.size <= 64) }.map(Invitation::parse)
            verify(invites.none { it.account == owner } && invites.distinctBy { it.id }.size == invites.size)
            Lobby(profile, rooms, invites, Maintenance.parse(get("maintenance")))
        }
    }
}

internal data class RegisteredDevice(val account: String, val name: String, val id: String, val fingerprint: String,
                                     val banned: Boolean, val revoked: Boolean) {
    companion object {
        fun parse(row: Any?) = row.obj().run {
            RegisteredDevice(bin("account", 32).hex(), memberName("name"), bin("device", 32).hex(),
                bin("fingerprint", 48).hex(), flag("banned"), flag("revoked"))
        }
    }
}

internal suspend fun Gateway.lobby(owner: String) = Lobby.parse(post("/state"), owner)
internal suspend fun Gateway.profiles(owner: String) = post("/profiles").array().map(Profile::parse).also { rows ->
    verify(rows.any { it.id == owner } && rows.distinctBy { it.id }.size == rows.size)
}
internal suspend fun Gateway.updateName(owner: String, name: String): Profile {
    verify(validName(name.trim()), "INVALID_NAME")
    return Profile.parse(post("/profile/name", fields("name" to name.trim()))).also { verify(it.id == owner) }
}
internal suspend fun Gateway.updateAvatar(owner: String, png: ByteArray?): Profile {
    val result = if (png == null) post("/profile/avatar/delete") else {
        verify(png.size in 1..240 * 1024, "AVATAR_TOO_LARGE")
        post("/profile/avatar/set", fields("image" to png))
    }
    return Profile.parse(result).also { verify(it.id == owner && (it.avatarRevision != null) == (png != null)) }
}
internal suspend fun Gateway.avatar(profile: Profile): ByteArray {
    val digest = profile.avatarRevision ?: invalid()
    val png = post("/profile/avatar", fields("account" to profile.id.unhex(), "revision" to digest)).bytes()
    verify(png.size in 1..240 * 1024 && sha384(png).hex() == digest, "AVATAR_INVALID")
    return png
}
internal suspend fun Gateway.devices(owner: String) = post("/devices").array().map(RegisteredDevice::parse).also { rows ->
    verify(rows.all { it.account == owner } && rows.distinctBy { it.id }.size == rows.size)
}
internal fun List<RegisteredDevice>.requireOwnDevice(own: DeviceRef) {
    val self = singleOrNull { it.id == own.id } ?: invalid("IDENTITY_CHANGED")
    verify(self.account == own.account && self.fingerprint == own.fingerprint && !self.banned && !self.revoked,
        "IDENTITY_CHANGED")
}
internal suspend fun Gateway.revoke(own: LocalDevice, row: RegisteredDevice, authority: Authority,
                                    confirmed: () -> Unit = {}, checkSession: () -> Unit = {}) {
    verify(row.account == own.account && row.id != own.id && !row.revoked && !row.banned)
    authority.requireCurrent(own.ref)
    val target = authority.requireCurrent(DeviceRef(row.account, own.bundle.root, row.id, row.fingerprint))
    checkSession()
    val proof = own.keys.signing().using { core.call(Op.REVOKE, own.bundle.wire, it, target.bundle.wire) }
    post("/revoke", fields("statement" to proof, "device" to row.id.unhex()))
    confirmed()
    authority.denied(own.account, row.id)
}
