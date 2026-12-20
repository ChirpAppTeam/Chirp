package cn.youzifeile.chirp.data

import android.os.SystemClock
import cn.youzifeile.chirp.media.*
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Only the disposable adb reverse fixture. No SAS or receipt goes to instrumentation output. */
internal class TrioLink(spec: String, private val nonce: String) : Closeable {
    private val socket = Socket()
    private val address = spec.split('-').also { require(it.size == 2 && it[0] in setOf("A", "B")) }
    val first = address[0] == "A"
    private val input by lazy { socket.getInputStream().bufferedReader() }
    private val output by lazy { socket.getOutputStream().bufferedWriter() }

    suspend fun connect() = withContext(Dispatchers.IO) {
        val port = address[1].toInt().also { require(it in 1024..65535) }
        socket.soTimeout = 30_000
        socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        send(nonce)
        expect("start")
    }

    suspend fun send(line: String) = withContext(Dispatchers.IO) {
        output.write(line)
        output.newLine()
        output.flush()
    }

    private suspend fun read() = withContext(Dispatchers.IO) { checkNotNull(input.readLine()) }
    suspend fun expect(step: String) = check(read() == step)
    override fun close() = socket.close()

    suspend fun applyForApproval(receipt: Receipt) {
        send("${receipt.id} ${receipt.fingerprint}")
        expect("approved")
    }

    suspend fun approve(admin: Administration, name: String) {
        val (id, fingerprint) = read().split(' ')
        val receipt = admin.read().requests.single { it.id == id && it.fingerprint == fingerprint && it.name == name }
        admin.confirm(admin.prepare(AdminAction.Decision(receipt, true)))
        send("approved")
    }

    // The host forwards only the third and second sealed packets, in that order.
    // Exercise both real JNI bindings without granting either emulator microphone access.
    private suspend fun silence(room: GroupSession, other: RoomMember) {
        val opus = "f8fffe".unhex(3)
        NativeVoice(room.core).use { voice ->
            var tx = 0L
            var rx = 0L
            voice.bind(room.place.entry, checkNotNull(room.active)) { tx = it }.use {
                voice.bind(other.entry, null) { rx = it }.use {
                    voice.intent(true, true)
                    repeat(3) { send(checkNotNull(FrameProbe.apply(tx, true, opus)).hex()) }
                    voice.intent(false, true)
                    check(FrameProbe.apply(tx, true, opus) == null)
                    repeat(2) {
                        val packet = read().unhex(33)
                        check(FrameProbe.apply(rx, false, packet).contentEquals(opus))
                        check(FrameProbe.apply(rx, false, packet) == null)
                    }
                    voice.intent(false, false)
                }
            }
        }
        send("muted")
    }

    suspend fun call(user: GatewayIntegrationTest.User, cache: File, reserve: suspend CoroutineScope.() -> GroupSession) =
        coroutineScope {
            val account = user.session
            val admin = account.administration
            val monitor = account.monitor(this) { throw it }
            try {
                if (first) {
                    checkNotNull(admin).run { confirm(prepare(AdminAction.Registration(true))) }
                    send("open")
                    approve(admin, "Cirrus")
                }
                reserve().use { room ->
                    room.failed = { throw it }
                    val content = EndpointExchange(room, first)
                    room.start()
                    suspend fun progress(done: Int, total: Int) = withTimeout(20_000) {
                        while (!room.permitted || room.security.done != done || room.security.total != total ||
                            room.security.level != (if (done == total) SecurityLevel.Verified else SecurityLevel.Limited)) delay(25)
                        send("$done/$total")
                        expect("continue")
                    }
                    suspend fun verify(entry: String, initiate: Boolean) {
                        val target = checkNotNull(room.verification(entry))
                        val exchange = if (initiate) {
                            DevicePairing.openFriend(account, room, target, SystemClock::elapsedRealtime).also { send(it.session) }
                        } else {
                            val id = read()
                            val offer = checkNotNull(account.findInvitation(target))
                            check(offer.id == id)
                            DevicePairing.joinFriend(account, room, target, offer, SystemClock::elapsedRealtime)
                        }
                        exchange.use {
                            val digits = it.compare()
                            send(digits)
                            expect("match")
                            it.confirmFriend(digits, "Test peer")
                        }
                    }
                    send(room.place.entry)
                    progress(0, 1)
                    val other = room.activeMembers.single { it.entry != room.place.entry }
                    check(other.platform == "android")
                    silence(room, other)
                    content.exchange(cache)
                    send("exchanged")
                    verify(other.entry, first)
                    progress(1, 1)
                    if (first) approve(checkNotNull(admin), "Fjord")
                    progress(1, 3)
                    val desktop = room.activeMembers.single { it.platform == "windows" }
                    val inbox = Channel<String>(Channel.UNLIMITED)
                    room.received = { sender, file, bytes ->
                        check(!file && inbox.trySend(sender.entry + ":" + bytes.textUtf8()).isSuccess)
                    }
                    send("listening")
                    expect("talk")
                    val audience = checkNotNull(room.audience)
                    room.send(audience, address[0].utf8())
                    val expected = setOf(other.entry + if (first) ":B" else ":A", desktop.entry + ":C")
                    check(setOf(inbox.receive(), inbox.receive()) == expected)
                    val files = EndpointExchange(room, first)
                    send("received")
                    expect("files")
                    files.exchange(cache, desktop.entry)
                    send("delivered")
                    expect("verify")
                    if (first) verify(desktop.entry, true)
                    progress(2, 3)
                    if (!first) verify(desktop.entry, false)
                    progress(3, 3)
                    val previous = room.active
                    progress(1, 1)
                    check(previous != room.active && runCatching { room.send(audience, "stale".utf8()) }.isFailure)
                    val pair = room.active
                    if (!first) {
                        val peer = checkNotNull(room.verification(other.entry)).peer
                        account.edit(checkNotNull(account.snapshot().friends.known(peer)), null)
                    }
                    progress(0, 1)
                    verify(other.entry, !first)
                    progress(1, 1)
                    check(room.active == pair)
                    check(room.withdraw() == ReleasedPlace.admission)
                }
            } finally {
                monitor.cancelAndJoin()
            }
        }
}
