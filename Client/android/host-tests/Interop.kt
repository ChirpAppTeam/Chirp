package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.coroutines.ContinuationInterceptor
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient

private object FrameProbe {
    external fun apply(handle: Long, tx: Boolean, bytes: ByteArray): ByteArray?
    external fun reference(handle: Long, tx: Boolean, acquire: Boolean): Boolean
}

private fun detachedCallbacks(left: NativeVoice, right: NativeVoice, entry: String, round: String, opus: ByteArray) {
    var tx = 0L
    var rx = 0L
    left.intent(false, true)
    right.intent(true, false)
    left.bind(entry, null) { rx = it }.use { receiver ->
        right.bind(entry, round) { tx = it }.use { sender ->
            val packet = checkNotNull(FrameProbe.apply(tx, true, opus))
            val last = checkNotNull(FrameProbe.apply(tx, true, opus))
            check(FrameProbe.apply(rx, false, packet).contentEquals(opus))
            check(FrameProbe.reference(tx, true, true) && FrameProbe.reference(rx, false, true))
            try {
                sender.close()
                receiver.close()
                check(FrameProbe.apply(tx, true, opus) == null && FrameProbe.apply(rx, false, last) == null)
                check(sender.sample() == null && receiver.sample() == null)
            } finally {
                check(FrameProbe.reference(tx, true, false))
                check(FrameProbe.reference(rx, false, false))
            }
        }
    }
    left.intent(false, false)
    right.intent(false, false)
    println("PASS retained WebRTC references refuse late Tx and Rx after detach")
}

private class Memory : Records {
    private val data = mutableMapOf<String, ByteArray>()
    override suspend fun get(key: String) = data[key]?.copyOf()
    override suspend fun set(key: String, value: ByteArray?) {
        if (value == null) data.remove(key) else data[key] = value.copyOf()
    }
}

private fun elapsed() = System.nanoTime() / 1_000_000

private suspend fun until(ok: () -> Boolean) = withTimeout(15_000) {
    while (!ok()) delay(20)
}

/** JVM-only interop test. Trust exactly the ephemeral HTTPS certificate of the child process. */
fun main(args: Array<String>) = runBlocking {
    checkIdentityVector(vector("v6.cbor"))
    println("PASS Go certificate, revocation and backup vectors through JNI")
    val process = ProcessBuilder(args.single()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val input = process.inputStream.bufferedReader()
    val output = process.outputStream.bufferedWriter()
    try {
        val site = Site.parse(input.readLine())
        val der = Base64.getDecoder().decode(input.readLine())
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("test", cert)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
            .trustManagers.single() as X509TrustManager
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        var denied = false
        val http = ChirpHttp(OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust)) { operation ->
            { error, status ->
                if (operation == "/me" && status == 403 && error is ChirpException) denied = true
            }
        }
        try {
            withTimeout(210_000) {
                http.connect(site, 0).use { api ->
                    check(api.isOpen && api.onlineExpiry > nowSeconds())
                    check(runCatching { api.post("/me") }.exceptionOrNull().let { it is ChirpException && it.status == 403 })
                    check(denied)
                    println("PASS discovery, TLS exporter, HTTP/2 and unauthenticated denial")
                    val password = randomBytes(32)
                    val enrollment = Enrollment.register(api.core, "Nimbus", password)
                    val file = checkNotNull(enrollment.backup)
                    enrollment.readBack(api.core, file.copyOf(), password)
                    check(enrollment.checked)
                    val device = enrollment.device
                    val receipt = api.application(device, submit = true)
                    check(receipt.state == "pending" && api.application(device, submit = true) == receipt)
                    output.write(receipt.id + " " + receipt.fingerprint + "\n")
                    output.flush()
                    check(input.readLine() == "approved")
                    val login = api.login(device, clockCheck = {})
                    check(login.admin && login.name == "Nimbus")
                    device.application = null
                    println("PASS v2 backup, idempotent application, activation and login")
                    val pins = Pins(Memory())
                    pins.remember(site, api.generation)
                    val authority = Authority(api, pins, ::elapsed)
                    val known = authority.refresh(device.ref)
                    check(known.match(device.ref) != null)
                    val sync = FriendSync(api, device, pins)
                    sync.refresh { check(it.entries.isEmpty()) }
                    check(api.lobby(device.account).rooms.any { it.id == "friends" })
                    val admin = Administration(api, ::elapsed)
                    admin.confirm(admin.prepare(AdminAction.Registration(true)))
                    check(admin.read().open)
                    println("PASS signed status, fresh friend list, lobby and admin intent")
                    adminChanges(api, device, login, pins)
                    http.connect(site, 1).use { second ->
                        val bob = Enrollment.register(second.core, "Admin", password)
                        bob.readBack(second.core, checkNotNull(bob.backup), password)
                        val other = bob.device
                        val form = checkNotNull(other.application)
                        val rejected = runCatching { second.application(other, submit = true) }.exceptionOrNull()
                        check(rejected is ChirpException && form.formRejected(rejected))
                        other.application = form.copy(correcting = true).renamed("Cumulus")
                        val req = second.application(other, submit = true)
                        check(req.name == "Cumulus" && req.id == form.id)
                        println("PASS nickname correction with unchanged request, backup and device")
                        admin.confirm(admin.prepare(AdminAction.Decision(req, true)))
                        val otherLogin = second.login(other, clockCheck = {})
                        check(!otherLogin.admin)
                        other.application = null
                        val bPins = Pins(Memory())
                        bPins.remember(site, second.generation)
                        val bAuthority = Authority(second, bPins, ::elapsed)
                        val bSync = FriendSync(second, other, bPins)
                        val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                        val firstTrust = authority.refresh(device.ref)
                        val secondTrust = bAuthority.refresh(other.ref)
                        val a = GroupSession(api, api.reserve(api.preflight("friends", "")), device,
                            RoomTrust(site, firstTrust, FriendList(), ::elapsed), ::elapsed, this, dispatcher)
                        val received = mutableListOf<String>()
                        a.failed = { it.printStackTrace() }
                        a.received = { peer, file, data -> check(!file && peer.device == other.id); received.add(data.textUtf8()) }
                        a.localAudio = { RoomAudioStatus(false, true) }
                        a.start()
                        until { a.permitted }
                        a.signalRejected(400)
                        a.signalExchange(early = true, leaving = false)
                        val solo = checkNotNull(a.audience)
                        val soloRound = a.active
                        val b = GroupSession(second, second.reserve(second.preflight("friends", "")), other,
                            RoomTrust(site, secondTrust, FriendList(), ::elapsed), ::elapsed, this, dispatcher)
                        b.failed = { it.printStackTrace() }
                        b.localAudio = { RoomAudioStatus(true, true) }
                        b.start()
                        until { a.targets.isNotEmpty() && b.targets.isNotEmpty() }
                        check(a.permitted && a.active == soloRound && a.audience == solo && !b.permitted && b.audience == null)
                        b.signalRejected(403)
                        println("PASS signal rejects malformed offer and waiting peer")
                        val at = a.targets.single()
                        val bt = b.targets.single()
                        check(at.target == PeerTarget.parse(site, other.ref.code(site)) && bt.peer == device.ref)
                        println("PASS singleton permit and waiting-room isolation")
                        val invite = DevicePairing.friend(api, device, at.target, authority, ::elapsed)
                        val invitation = second.lobby(other.account).invitations.single()
                        val accepted = DevicePairing.friend(second, other, PeerTarget.from(invitation), bAuthority, ::elapsed)
                        val aCode = async { invite.compare() }
                        val code = accepted.compare()
                        check(aCode.await() == code)
                        val aResult = async { invite.confirm(code, { a.requireSave(at, invite.session) }, { error("unexpected") }, {}) }
                        val bResult = accepted.confirm(code, { b.requireSave(bt, accepted.session) }, { error("unexpected") }, {})
                        check((aResult.await() as SasResult.Trusted).peer == other.ref)
                        check((bResult as SasResult.Trusted).peer == device.ref)
                        invite.close()
                        accepted.close()
                        var aFriends = FriendList()
                        var bFriends = FriendList()
                        sync.update(edit = { it.adding(Friend(other.ref, "Cumulus")) }) { aFriends = it }
                        bSync.update(edit = { it.adding(Friend(device.ref, "Nimbus")) }) { bFriends = it }
                        sync.refresh { check(it == aFriends && it.known(other.ref) != null) }
                        bSync.refresh { check(it == bFriends && it.known(device.ref) != null) }
                        friendUpdateFailure(api, device, login, pins, aFriends.entries.single())
                        a.updateTrust(RoomTrust(site, firstTrust, aFriends, ::elapsed))
                        b.updateTrust(RoomTrust(site, secondTrust, bFriends, ::elapsed))
                        a.saved(at, invite.session)
                        delay(100)
                        check(!b.permitted && a.audience == solo)
                        b.saved(bt, accepted.session)
                        println("PASS two-party SAS and encrypted friend sync")
                        until { a.permitted && b.permitted && a.activeMembers.size == 2 && b.active == a.active }
                        val shared = checkNotNull(a.audience)
                        check(shared == b.audience && shared != solo && soloRound != a.active)
                        check(runCatching { a.send(solo, "stale".utf8()) }.isFailure)
                        b.send(shared, "你好，Chirp".utf8())
                        until { received.isNotEmpty() }
                        check(received.single() == "你好，Chirp")
                        until { a.memberAudio[b.place.entry]?.microphone == true && b.memberAudio[a.place.entry]?.listening == true }
                        println("PASS ordered add, audience guard, encrypted chat and audio reports")
                        files(a, b, shared, admin)
                        transferQueue(a, b, shared)
                        NativeVoice(a.core).use { left ->
                            NativeVoice(b.core).use { right ->
                                var tx = 0L
                                var rx = 0L
                                val opus = "f80102030405060708".hexToByteArray()
                                detachedCallbacks(left, right, b.place.entry, checkNotNull(a.active), opus)
                                fun seal() = FrameProbe.apply(tx, true, opus)
                                fun open(wire: ByteArray) = FrameProbe.apply(rx, false, wire)
                                left.bind(b.place.entry, null) { rx = it }.use { listener ->
                                    right.bind(b.place.entry, soloRound) { tx = it }.use {
                                        check(seal() == null)
                                        left.intent(false, true)
                                        right.intent(true, false)
                                        check(seal() == null)
                                    }
                                    right.bind(b.place.entry, checkNotNull(a.active)) { tx = it }.use { sender ->
                                        check(listener.timing(1) == null && sender.timing(1) == null)
                                        val wire = checkNotNull(seal())
                                        check(wire.size == opus.size + 30 && wire.first() == opus.first())
                                        check(open(wire).contentEquals(opus) && open(wire) == null)
                                        check(listener.sample()?.first != null)
                                        val timing = checkNotNull(listener.timing(1))
                                        check(timing.frames == 1L && timing.totalNS == timing.maximumNS && timing.oversize == 0L)
                                        val next = checkNotNull(seal())
                                        check(open(next.copyOf().also { it[0] = 0 }) == null && open(next).contentEquals(opus))
                                        right.intent(false, false)
                                        check(seal() == null)
                                        right.intent(true, false)
                                        check(FrameProbe.apply(tx, true, ByteArray(1071)) == null)
                                        check(sender.timing(1)?.oversize == 1L && sender.timing(1) == null)
                                        check(listener.timing(3) == null && listener.timing(3) == null)
                                        check(listener.timing(0) == null)
                                        check(open(checkNotNull(seal())).contentEquals(opus) && listener.timing(5) == null)
                                        println("PASS voice ABI, capture round, receipt, mute, replay and TOC integrity")
                                        if (System.getenv("CHIRP_TEST_ROTATION") == "1") {
                                            val base = a.active
                                            var refresh = elapsed() + 18_000
                                            withTimeout(73_000) {
                                                while (a.active == base || !a.permitted || !b.permitted || b.active != a.active) {
                                                    delay(500)
                                                    if (elapsed() >= refresh) {
                                                        refresh = elapsed() + 18_000
                                                        a.updateTrust(RoomTrust(site, authority.refresh(device.ref), aFriends, ::elapsed))
                                                        b.updateTrust(RoomTrust(site, bAuthority.refresh(other.ref), bFriends, ::elapsed))
                                                    }
                                                }
                                            }
                                            check(a.audience == shared && seal() == null)
                                            right.bind(b.place.entry, checkNotNull(a.active)) { tx = it }.use {
                                                check(open(checkNotNull(seal())).contentEquals(opus))
                                            }
                                            println("PASS scheduled rotation and stale capture refusal")
                                        }
                                        b.signalExchange(early = false, leaving = true)
                                        if (System.getenv("CHIRP_TEST_ROTATION") != "1") check(seal() == null)
                                    }
                                }
                            }
                        }
                        until { a.permitted && a.activeMembers.size == 1 }
                        check(a.audience == solo && a.active != soloRound)
                        check(a.withdraw() == ReleasedPlace.admission)
                        check(api.leaveRoom(a.place) == ReleasedPlace.absent)
                        println("PASS withdrawal, rebuild and idempotent release")
                        multiParty(http, admin, password, ::elapsed, api, device, login, pins,
                            second, other, otherLogin, bPins)
                        http.connect(site, 1).use { third ->
                            cancelledPairing(third, second, other, bAuthority)
                            val request = DevicePairing.request(third, ::elapsed)
                            val grant = DevicePairing.authorize(second, other, checkNotNull(request.qr), bAuthority, ::elapsed)
                            val pending = async { request.compare() }
                            val sas = grant.compare()
                            check(sas == pending.await())
                            val child = async { request.confirm(sas, {}, { error("unexpected") }, {}) }
                            var issued: String? = null
                            check(grant.confirm(sas, {}, {
                                other.encode().using { LocalDevice.decode(second.core, it) }
                            }, { issued = it }) == SasResult.Issued)
                            val paired = (child.await() as SasResult.Paired).child
                            check(paired.account == other.account && paired.ref.fingerprint == issued && paired.sync.contentEquals(other.sync))
                            request.close()
                            grant.close()
                            val row = second.devices(other.account).single { it.id == paired.id }
                            second.revoke(other, row, bAuthority)
                            check(bAuthority.refresh(other.ref).match(paired.ref) == null)
                            paired.close()
                            println("PASS device pairing, child pickup, signed revocation and denial")
                        }
                        recovery(http, site, admin, other, otherLogin, checkNotNull(bob.backup), password)
                        bob.close()
                    }
                    enrollment.close()
                    password.fill(0)
                }
            }
        } finally {
            http.outer.dispatcher.executorService.shutdown()
            http.outer.connectionPool.evictAll()
        }
    } finally {
        output.close()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
    }
}

private suspend fun cancelledPairing(joiner: Gateway, account: Gateway, owner: LocalDevice, authority: Authority) = coroutineScope {
    val original = account.devices(owner.account).map { it.id }.toSet()
    for (denyIssuer in listOf(false, true)) {
        DevicePairing.request(joiner, ::elapsed).use { request ->
            rejects("VERIFICATION_ENDED") { request.confirm("", {}, { error("early unlock") }, {}) }
            DevicePairing.authorize(account, owner, checkNotNull(request.qr), authority, ::elapsed).use { issuer ->
                val other = async { request.compare() }
                val code = issuer.compare()
                check(other.await() == code)
                val wrong = (if (code.startsWith("0")) "1" else "0") + code.drop(1)
                rejects("VERIFICATION_ENDED") { request.confirm(wrong, { error("mismatched tag") }, { error("unlock") }, {}) }
                if (denyIssuer) {
                    val received = async {
                        rejects("VERIFICATION_ENDED") { request.confirm(code, {}, { error("unlock") }, {}) }
                    }
                    rejects("UNLOCK_CANCELLED") {
                        issuer.confirm(code, {}, { invalid("UNLOCK_CANCELLED") }, { error("unexpected issuance") })
                    }
                    issuer.cancel()
                    withTimeout(5_000) { received.await() }
                } else {
                    val watch = async { rejects("VERIFICATION_ENDED") { issuer.watch() } }
                    delay(50)
                    rejects("UNLOCK_CANCELLED") {
                        request.confirm(code, { invalid("UNLOCK_CANCELLED") }, { error("unlock") }, {})
                    }
                    request.cancel()
                    withTimeout(5_000) { watch.await() }
                }
            }
        }
        check(account.devices(owner.account).map { it.id }.toSet() == original)
    }
    println("PASS early and mismatched SAS, comparison cancelled, new-device and issuer unlock denied without issuance")
}

private suspend fun files(a: GroupSession, b: GroupSession, shared: RoomAudience, admin: Administration) {
    val dir = java.nio.file.Files.createTempDirectory("chirp-attachments-").toFile()
    val sender = AttachmentLease(dir.resolve("a").apply { check(mkdir()) })
    val receiver = AttachmentLease(dir.resolve("b").apply { check(mkdir()) })
    val uploading = AttachmentTransport(a.api, a.place)
    val downloading = AttachmentTransport(b.api, b.place)
    try {
        val source = randomBytes(NETWORK_CHUNK + 50_000)
        val draft = AttachmentInfo(shared, randomBytes(16).hex(), a.place.room, a.place.entry,
            "实验数据.bin", "application/octet-stream", source.size.toLong(), "0".repeat(96), true)
        randomBytes().using { key ->
            val thumb = AttachmentCrypto.thumbnail(draft, key, "miniature".utf8(), false)
            sender.register(AttachmentDescriptor(draft, key, thumb), false)
        }
        val info = AttachmentCrypto.encrypt(draft, sender, source.inputStream()) {}
        check(runCatching { AttachmentCrypto.encrypt(draft, sender, source.inputStream()) {} }.isFailure)
        val remote = uploading.reserve(info, checkNotNull(a.active))
        check(remote.delivery?.pending == 1 && remote.uploaded == 0)
        b.received = { peer, file, data ->
            check(file && peer.entry == info.sender)
            AttachmentDescriptor.open(data, shared, b.place.room, peer.entry).use {
                check(it.info == info)
                receiver.register(it, true)
            }
        }
        sender.descriptor(info).use { it.packet().using { packet -> a.send(shared, packet, true) } }
        until { receiver.contains(info.id) }
        val paused = runCatching { uploading.upload(info, sender, {}) { if (it > 0f) throw InterruptedException() } }
        check(paused.exceptionOrNull() is InterruptedException)
        check(uploading.pause(info).uploaded == 1)
        val current = admin.read().maintenance
        val window = Maintenance.parse(admin.confirm(admin.prepare(AdminAction.Window(current.revision, 5))))
        check(window.active)
        rejects("MAINTENANCE") { uploading.reserve(info.copy(id = randomBytes(16).hex()), checkNotNull(a.active)) }
        val chat = mutableListOf<String>()
        b.received = { peer, file, data ->
            check(peer.entry == info.sender && !file)
            chat += data.textUtf8()
        }
        a.send(shared, "during maintenance".utf8())
        until { chat.singleOrNull() == "during maintenance" }
        check(a.permitted && b.permitted && a.audience == shared && b.audience == shared)
        println("PASS maintenance blocks new reservations while established chat and permits remain live")
        check(uploading.upload(info, sender, {}) {}.state == FileState.completed)
        val interrupted = runCatching { downloading.download(info, receiver, {}) { if (it > 0.2f) throw InterruptedException() } }
        check(interrupted.exceptionOrNull() is InterruptedException)
        check(receiver.file(info.id, true).length() > 0)
        downloading.download(info, receiver, {}) {}
        val content = java.io.ByteArrayOutputStream()
        AttachmentCrypto.decrypt(info, receiver, consume = { content.write(it) })
        check(content.toByteArray().contentEquals(source))
        check(downloading.received(info).state.uploaded)
        val delivered = uploading.catalog().files.single { it.id == info.id }
        check(delivered.delivery == DeliveryCount(0, 1, 0) && delivered.state == FileState.delivered)
        val ended = Maintenance.parse(admin.confirm(admin.prepare(AdminAction.Window(window.revision, 0))))
        check(!ended.active && ended.revision > window.revision)
        println("PASS ticketed upload, pause, ranged resume, authentication and delivery")
    } finally {
        sender.close()
        receiver.close()
        check(dir.deleteRecursively())
    }
}
private suspend fun adminChanges(api: Gateway, device: LocalDevice, login: Login, pins: Pins) = coroutineScope {
    val session = ActiveAccount(api, device, login, pins, ::elapsed) { _, _ -> error("unexpected denial") }
    val admin = checkNotNull(session.administration)
    session.load()
    var events = 0
    session.changed = { events++ }
    var fault: Exception? = null
    val monitor = session.monitor(this) { fault = it }
    try {
        suspend fun commit(action: AdminAction) = admin.confirm(admin.prepare(action))
        fun room(data: Any?) = LobbyRoom.parse(data, config = true)
        val created = room(commit(AdminAction.Room(null, AdminAction.Room.Operation.Create, "Android room")))
        until { session.snapshot().lobby.rooms.any { it.id == created.id } }
        check(events > 0)
        val renamed = room(commit(AdminAction.Room(created, AdminAction.Room.Operation.Rename, "青草地")))
        check(renamed.name == "青草地")
        val described = room(commit(AdminAction.Room(renamed, AdminAction.Room.Operation.Describe, "第一行\n第二行")))
        check(described.description.contains('\n'))
        val password = randomBytes().url64()
        val locked = room(commit(AdminAction.Room(described, AdminAction.Room.Operation.Password, password)))
        check(locked.passwordRequired)
        check(runCatching { api.preflight(locked.id, "") }.isFailure)
        api.preflight(locked.id, password)
        val unlocked = room(commit(AdminAction.Room(locked, AdminAction.Room.Operation.Clear)))
        check(!unlocked.passwordRequired)
        commit(AdminAction.Room(unlocked, AdminAction.Room.Operation.Delete))
        until { session.snapshot().lobby.rooms.none { it.id == created.id } }
        val initial = admin.read().maintenance
        val active = Maintenance.parse(commit(AdminAction.Window(initial.revision, 5)))
        until { session.snapshot().lobby.maintenance == active }
        check(active.active && runCatching { api.preflight("friends", "") }.isFailure)
        val off = Maintenance.parse(commit(AdminAction.Window(active.revision, 0)))
        check(!off.active && off.revision > active.revision)
        until { session.snapshot().lobby.maintenance == off }
        session.apply(api.updateName(device.account, "Nimbus II"))
        check(session.snapshot().me.name == "Nimbus II")
        session.apply(api.updateName(device.account, "Nimbus"))
        fault?.let { throw it }
        println("PASS live state stream, room configuration, password, maintenance and profile revisions")
    } finally {
        monitor.cancelAndJoin()
        session.retire(retainDevice = true)
    }
}

private suspend fun recovery(http: ChirpHttp, site: Site, admin: Administration, original: LocalDevice,
                             login: Login, file: ByteArray, password: ByteArray) {
    suspend fun refused(api: Gateway, mode: LoginMode, code: String) {
        val error = runCatching { api.login(original, mode, {}) }.exceptionOrNull()
        check(error is ChirpException && error.code == code) { "Expected $code, got $error" }
    }
    http.connect(site, 1).use { fresh ->
        refused(fresh, LoginMode.OnlyIfIdle, "DENIED")
        val resumed = fresh.login(original, LoginMode.Resume(login.continuity), {})
        check(resumed.continuity.contentEquals(login.continuity))
        fresh.post("/logout")
    }
    http.connect(site, 1).use { idle ->
        refused(idle, LoginMode.Resume(login.continuity), "REUNLOCK_IDLE")
        val renewed = idle.login(original, LoginMode.OnlyIfIdle, {})
        check(!renewed.continuity.contentEquals(login.continuity))
        println("PASS conditional resume, logout, expired login and idle-only renewal")
        http.connect(site, 1).use { next ->
            Enrollment.recover(next.core, file, password).use { setup ->
                val recovered = setup.device
                check(recovered.ref != original.ref && recovered.account == original.account &&
                    recovered.sync.contentEquals(original.sync))
                val receipt = next.application(recovered, true)
                check(receipt.kind == "recover" && receipt.state == "pending")
                check(next.application(recovered, false) == receipt)
                admin.confirm(admin.prepare(AdminAction.Decision(receipt, true)))
                val current = next.login(recovered, clockCheck = {})
                recovered.application = null
                val session = ActiveAccount(next, recovered, current, Pins(Memory()).also {
                    it.remember(site, next.generation)
                }, ::elapsed) { _, _ -> }
                try {
                    session.load()
                    check(session.snapshot().friends.entries.single().label == "Nimbus")
                    check(session.snapshot().allowed[original.id] == original.ref)
                    http.connect(site, 1).use { stale ->
                        refused(stale, LoginMode.Resume(renewed.continuity), "DENIED")
                    }
                    session.check()
                    val originalRow = next.devices(recovered.account).single { it.id == original.id }
                    next.revoke(recovered, originalRow, session.authority)
                    session.refreshTrust()
                    check(original.id !in session.snapshot().allowed)
                    println("PASS backup recovery, synchronized friends, displaced login and independent device revocation")
                } finally { session.retire(retainDevice = false) }
            }
        }
    }
}

/** Simulate an interrupted edit *after* the current, genuine friend list has been accepted. */
private suspend fun friendUpdateFailure(
    actual: Gateway, local: LocalDevice, login: Login, pins: Pins, friend: Friend,
) = coroutineScope {
    var conflicts = true
    val api = object : Gateway by actual {
        override suspend fun post(path: String, body: Fields): Any? {
            if (path != "/sync/put") return actual.post(path, body)
            if (conflicts) throw ChirpException("CONFLICT", 409)
            return fields("version" to body.long("version") + 1, "sealed" to byteArrayOf(0))
        }
    }
    val session = ActiveAccount(api, local, login, pins, ::elapsed) { _, _ -> error("unexpected denial") }
    session.load()
    var stopped: String? = null
    val monitor = session.monitor(this) { stopped = it.clientFailure().code }
    try {
        check(session.snapshot().trusted(friend))
        rejects("CONFLICT") { session.edit(friend, null) }
        check(stopped == null && session.snapshot().trusted(friend))
        conflicts = false
        rejects { session.edit(friend, null) }
        check(stopped == "FRIEND_SYNC_INVALID")
        rejects("FRIEND_SYNC_INVALID") { session.trust() }
        println("PASS CAS conflicts, invalid friend update and immediate trust retirement")
    } finally {
        monitor.cancelAndJoin()
        session.retire(retainDevice = true)
    }
}
