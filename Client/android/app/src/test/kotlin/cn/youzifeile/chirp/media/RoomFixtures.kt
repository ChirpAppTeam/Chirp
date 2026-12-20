package cn.youzifeile.chirp.media

import cn.youzifeile.chirp.data.*

internal val carol = DeviceRef(hexId(11), hexId(12, 2592), hexId(13), hexId(14, 48))
internal val trio = listOf(4 to alice, 18 to bob, 24 to carol)

internal fun formalRoom(
    people: List<Pair<Int, DeviceRef>> = trio, owner: Int = people.first().first,
    names: List<String> = people.map { "雨" }, verified: List<Friend> = emptyList(),
    room: String = "room_A", session: String = hexId(1), platform: String = "android",
    avatar: String? = null, book: TrustBook = TrustBook().pin(people.map { it.second }),
): RoomRoster {
    val refs = people.associate { (entry, ref) -> hexId(entry) to ref }
    val members = refs.map { (entry, ref) -> RoomMember(entry, ref.account, ref.id, true, null, platform) }
    val profiles = refs.values.zip(names).associate { (ref, name) -> ref.account to Profile(ref.account, name, 1, avatar) }
    return RoomRoster(fixture.sid, session, Admission(room, hexId(owner)), refs.getValue(hexId(owner)), members,
        profiles, FriendList(1, verified), book.accounts) { refs[it.entry] }
}

internal fun RoomRoster.chat() = RoomChat(place, local, { this }) {}
