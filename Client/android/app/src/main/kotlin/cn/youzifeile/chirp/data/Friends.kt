package cn.youzifeile.chirp.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class Friend(val ref: DeviceRef, val label: String) {
    init { verify(validLabel(label), "INVALID_LABEL") }
    val row get() = listOf(ref.account.unhex(), ref.root.unhex(2592), ref.id.unhex(), ref.fingerprint.unhex(48), label)
    companion object {
        fun validLabel(name: String): Boolean = name.utf8Length(64) > 0 && name == name.trim() &&
            name.codePoints().anyMatch(::visibleLabelScalar) &&
            name.none { it.isISOControl() || it.bidiControl() || it in "\u2028\u2029" }
        fun parse(raw: Any?): Friend {
            val a = raw.array(5)
            return Friend(DeviceRef(a[0].bytes(32).hex(), a[1].bytes(2592).hex(),
                a[2].bytes(32).hex(), a[3].bytes(48).hex()), a[4].str())
        }
    }
}

internal data class FriendList(val version: Long = 0, val entries: List<Friend> = emptyList()) {
    init {
        verify(entries.distinctBy { it.ref.id }.size == entries.size &&
            entries.groupBy { it.ref.account }.values.all { set -> set.distinctBy { it.ref.root }.size == 1 }, "IDENTITY_CHANGED")
    }
    fun known(ref: DeviceRef) = entries.firstOrNull { it.ref == ref }
    fun adding(friend: Friend): FriendList {
        verify(entries.none { it.ref.id == friend.ref.id && it.ref != friend.ref }, "IDENTITY_CHANGED")
        return copy(entries = entries.filterNot { it.ref.id == friend.ref.id } + friend)
    }
    fun editing(old: Friend, label: String?): FriendList {
        // A removal follows the trusted device across a concurrent label edit,
        // but never follows a reissued certificate or a different account.
        if (label == null) {
            verify(entries.none { it.ref.id == old.ref.id && it.ref != old.ref }, "IDENTITY_CHANGED")
            return copy(entries = entries.filterNot { it.ref == old.ref })
        }
        verify(old in entries, "IDENTITY_CHANGED")
        return copy(entries = entries.map { if (it != old) it else Friend(old.ref, label.trim()) })
    }
    internal fun encode() = Cbor.encode(entries.map { it.row }, 256 * 1024 - 64, "FRIEND_LIST_FULL")
    fun seal(owner: LocalDevice): ByteArray {
        verify(version < Long.MAX_VALUE && entries.none { it.ref.account == owner.account })
        val aad = Cbor.encode(listOf(owner.account.unhex(), version + 1))
        return encode().using { aesBox(owner.sync, aad, it, false) }
    }
    companion object {
        fun open(owner: LocalDevice, version: Long, sealed: ByteArray): FriendList {
            verify(sealed.size in 28..256 * 1024)
            val aad = Cbor.encode(listOf(owner.account.unhex(), version))
            return aesBox(owner.sync, aad, sealed, true).using { bytes ->
                val entries = Cbor.decode(bytes).array().map(Friend::parse)
                verify(entries.none { it.ref.account == owner.account })
                FriendList(version, entries)
            }
        }
    }
}

internal class FriendSync(
    private val api: Gateway, private val owner: LocalDevice, private val pins: Pins,
    private val untrusted: () -> Unit = {},
) {
    private val updates = Mutex()

    // An unverified reply can hide the removal of a trusted device. An uncertain write must
    // also retire the active directory. A stale local dialog or an ordinary CAS conflict
    // does not imply a corrupt list.
    private suspend fun verified(accept: (FriendList) -> Unit, block: suspend () -> FriendList): FriendList {
        // After receiving a complete reply, finish checking, pinning and publishing it
        // together. Cancelling a dialog may stop the next request, never this commit.
        return commitAuthorization {
            val next = try { block() }
            catch (e: Exception) {
                untrusted()
                throw e
            }
            next.also(accept)
        }
    }
    private suspend fun read(accept: (FriendList) -> Unit): FriendList {
        val body = api.post("/sync/get")
        return verified(accept) { pins.friends(api.site, owner, body.obj()) }
    }
    suspend fun refresh(accept: (FriendList) -> Unit) {
        updates.withLock { read(accept) }
    }

    suspend fun update(check: () -> Unit = {}, edit: (FriendList) -> FriendList, accept: (FriendList) -> Unit) =
        updates.withLock {
            repeat(3) {
                check()
                val base = read(accept)
                check()
                val sealed = edit(base).seal(owner)
                val reply = try {
                    api.post("/sync/put", fields("version" to base.version, "sealed" to sealed))
                } catch (e: Exception) {
                    if (e is ChirpException && e.status == 409 && e.code == "CONFLICT") return@repeat
                    if (e !is ChirpException || e.status == 0 || e.status >= 500) untrusted()
                    throw e
                }
                verified(accept) {
                    val response = reply.obj()
                    verify(response.long("version") == base.version + 1 && response.bin("sealed").contentEquals(sealed))
                    pins.friends(api.site, owner, response)
                }
                check()
                return@withLock
            }
            read(accept)
            invalid("CONFLICT")
        }
}
