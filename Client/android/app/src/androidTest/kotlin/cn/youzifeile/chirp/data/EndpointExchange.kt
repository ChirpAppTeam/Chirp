package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/** Only the fixture bytes are shared between processes, never a room instance or cache. */
internal class EndpointExchange(private val room: GroupSession, private val first: Boolean) {
    private class Inbox {
        val inbound = CompletableDeferred<ByteArray>()
        val greeting = CompletableDeferred<String>()
    }
    private val inboxes = ConcurrentHashMap<String, Inbox>()
    private fun inbox(entry: String) = inboxes.computeIfAbsent(entry) { Inbox() }

    init {
        room.received = { author, file, bytes ->
            check(author.entry != room.place.entry)
            val from = inbox(author.entry)
            if (file) check(from.inbound.complete(bytes.copyOf()))
            else check(from.greeting.complete(bytes.textUtf8()))
        }
    }

    suspend fun exchange(parent: File, desktop: String? = null) = withTimeout(30_000) {
        val audience = checkNotNull(room.audience)
        val others = room.activeMembers.map { it.entry }.filter { it != room.place.entry }
        check(room.permitted && room.security.level == SecurityLevel.Limited)
        if (desktop == null) check(others.size == 1 && room.security.done == 0)
        else check(others.size == 2 && desktop in others && room.security.done == 1 && room.security.total == 3)
        val files = AttachmentTransport(room.api, room.place)
        val root = Files.createTempDirectory(parent.toPath(), "exchange-").toFile()
        fun payload(offset: Int) = ByteArray(RECORD_SIZE + 17) { (it + offset).toByte() }
        try {
            AttachmentLease(root).use { lease ->
                suspend fun send() {
                    room.send(audience, (if (first) "Hello · 你好" else "Reply · 回信").utf8())
                    val data = payload(if (first) 1 else 2)
                    val draft = AttachmentInfo(audience, randomBytes(16).hex(), room.place.room, room.place.entry,
                        "fixture.bin", "application/octet-stream", data.size.toLong(), "0".repeat(96), false)
                    randomBytes().using { lease.register(AttachmentDescriptor(draft, it, null), false) }
                    val info = AttachmentCrypto.encrypt(draft, lease, data.inputStream()) {}
                    check(files.reserve(info, checkNotNull(room.active)).delivery?.pending == others.size)
                    lease.descriptor(info).use { it.packet().using { packet -> room.send(audience, packet, true) } }
                    files.upload(info, lease, {}) {}
                    while (files.state(info).delivery != DeliveryCount(0, others.size, 0)) delay(200)
                }
                suspend fun receive(peer: String, offset: Int) {
                    val from = inbox(peer)
                    check(from.greeting.await() == if (offset == 2) "Reply · 回信" else "Hello · 你好")
                    val info = from.inbound.await().using { packet ->
                        AttachmentDescriptor.open(packet, audience, room.place.room, peer).use {
                            check(it.info.sender == peer && it.info.name == "fixture.bin" && it.info.size == RECORD_SIZE + 17L)
                            lease.register(it, true)
                            it.info
                        }
                    }
                    files.download(info, lease, {}) {}
                    val plain = ByteArrayOutputStream()
                    AttachmentCrypto.decrypt(info, lease, consume = { plain.write(it) })
                    check(plain.toByteArray().contentEquals(payload(offset)))
                    check(files.received(info).state.uploaded)
                }
                if (desktop == null) {
                    if (first) { send(); receive(others.single(), 2) }
                    else { receive(others.single(), 1); send() }
                    check(inboxes.keys == others.toSet())
                } else {
                    // A and C send to the entire room. B must acknowledge both offers,
                    // including a reply that races the original download.
                    if (first) send() else receive(others.single { it != desktop }, 1)
                    receive(desktop, 2)
                    check(inboxes.keys == if (first) setOf(desktop) else others.toSet())
                }
            }
        } finally {
            room.received = { _, _, _ -> }
            check(root.deleteRecursively())
        }
    }
}
