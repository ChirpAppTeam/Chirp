package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*

/** Shared between the desktop JNI test and the packaged native-library instrumentation test. */
internal fun checkIdentityVector(bytes: ByteArray) {
    val fields = Cbor.decode(bytes).array(15)
    val site = Site("https://fixture.test:443", "09".repeat(32), "00".repeat(48))
    NativeCore(site).use { core ->
        val root = core.call(Op.SIGN_PUBLIC, ByteArray(32) { 3 }).hex()
        val first = DeviceBundle("04".repeat(32), root, listOf(fields[2].bytes()))
        val second = DeviceBundle(first.account, root, listOf(fields[2].bytes(), fields[3].bytes()))
        val own = first.verifyWith(core)
        check(own.id == "05".repeat(32))
        checkRoomIntents(core, own, fields)
        check(second.verifyWith(core).id == "06".repeat(32))
        core.call(Op.VERIFY_REVOKE, first.wire, second.wire, fields[4].bytes())
        core.call(Op.RESTORE, "chirpkey".utf8(), "fixture password".utf8(), fields[9].bytes()).using {
            check(it.contentEquals(ByteArray(32) { 3 } + ByteArray(32) { 32 } + ByteArray(32) { 4 }))
        }
        val wrong = fields[3].bytes().copyOf().apply { this[lastIndex] = last().inc() }
        val result = runCatching {
            DeviceBundle(first.account, root, listOf(fields[2].bytes(), wrong)).verifyWith(core)
        }
        check(result.exceptionOrNull() is ChirpException)
    }
}

// Items 14 and 15 use a fixed challenge and signing public key. PREPARE generates
// fresh material, so only the test recomputes this digest over the actual ABI inputs.
private fun checkRoomIntents(core: NativeCore, own: DeviceRef, vectors: List<Any?>) {
    val entry = "02".repeat(32)
    val session = "01".repeat(32)
    val member = RoomMember(entry, own.account, own.id, false, null)
    val leaf = ByteArray(32) { 53 }.using { core.call(Op.SIGN_PUBLIC, it) }
    val offers = Cbor.encode(listOf(listOf(entry.unhex(), ByteArray(32) { 3 }, leaf, byteArrayOf())))
    for ((i, name) in listOf("room_A-1", "room_a-1").withIndex()) {
        val input = RoundInputs(core.site, Admission(name, entry), session, "07".repeat(32), RoundKind.first,
            null, 1, listOf(member), listOf(own))
        val roster = Cbor.decode(input.roster).array(1)
        val row = roster.single().array(4)
        val context = listOf(core.site.sid.unhex(), core.site.origin, name, session.unhex())
        val scope = listOf(APPLICATION_PROFILE) + context
        val join = sha384(Cbor.encode(listOf(VOICE_PROFILE) + context + listOf(input.round, listOf(listOf(row[0], row[2], row[3])))))
        val binding = sha384(Cbor.encode(listOf("round", scope, input.round, Cbor.decode(input.target), roster, join)))
        val intent = sha384("$APPLICATION_PROFILE/intent".utf8() + binding + entry.unhex() + Cbor.encode(listOf(row[3])) + offers)
        check(intent.contentEquals(vectors[13 + i].bytes(48)))
    }
}
