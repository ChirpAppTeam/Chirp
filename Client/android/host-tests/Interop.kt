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

internal object HostFrameProbe {
    external fun reference(handle: Long, tx: Boolean, acquire: Boolean): Boolean
    external fun duringReceipt(handle: Long, bytes: ByteArray, task: Runnable): ByteArray?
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
            check(HostFrameProbe.reference(tx, true, true) && HostFrameProbe.reference(rx, false, true))
            try {
                sender.close()
                receiver.close()
                check(FrameProbe.apply(tx, true, opus) == null && FrameProbe.apply(rx, false, last) == null)
                check(sender.sample() == null && receiver.sample() == null)
            } finally {
                check(HostFrameProbe.reference(tx, true, false))
                check(HostFrameProbe.reference(rx, false, false))
            }
        }
    }
    left.intent(false, false)
    right.intent(false, false)
    println("PASS retained WebRTC references refuse late Tx and Rx after detach")
}

internal class Memory : Records {
    @Volatile var fault: PinFault? = null
    private val data = mutableMapOf<String, ByteArray>()
    override suspend fun get(key: String) = data[key]?.copyOf()
    override suspend fun set(key: String, value: ByteArray?) {
        if (key.startsWith("trust/")) fault?.let {
            fault = null
            it.blockWrite()
        }
        if (value == null) data.remove(key) else data[key] = value.copyOf()
    }
}

private fun elapsed() = System.nanoTime() / 1_000_000

private suspend fun warningFrames(
    left: NativeVoice, right: NativeVoice, a: GroupSession, b: GroupSession, tx: Long, rx: Long,
) {
    val silence = "f8fffe".hexToByteArray()
    val dropped = "f80102".hexToByteArray()
    fun send() = FrameProbe.apply(tx, true, silence)
    fun receive(packet: ByteArray) = FrameProbe.apply(rx, false, packet).contentEquals(silence)
    // Even a close/reopen completed entirely inside one callback invalidates its receipt.
    check(HostFrameProbe.duringReceipt(tx, dropped) {
        right.intent(false, true)
        right.intent(true, true)
    } == null)
    var until = 0L
    check(HostFrameProbe.duringReceipt(tx, dropped) {
        until = elapsed() + 300
        right.intent(true, true, until)
    } == null && until != 0L)
    check(send() == null)
    left.intent(true, true)
    var back = 0L
    var listen = 0L
    left.bind(a.place.entry, checkNotNull(a.active)) { back = it }.use {
        right.bind(a.place.entry, null) { listen = it }.use {
            val wire = checkNotNull(FrameProbe.apply(back, true, silence))
            check(FrameProbe.apply(listen, false, wire).contentEquals(silence))
        }
    }
    // No Java timeout task. A fresh JNI callback must observe the absolute deadline.
    check(a.permitted && b.permitted && send() == null)
    delay((until - elapsed()).coerceAtLeast(0))
    val fresh = checkNotNull(send())
    val after = elapsed() - (until - 300)
    check(after >= 300 && receive(fresh))
    right.intent(true, true, elapsed() + 300)
    right.intent(false, true)
    right.intent(false, true, 0)
    check(send() == null)
    right.intent(true, false)
    left.intent(false, true)
    check(receive(checkNotNull(send())))
    println("PASS JNI in-flight receipt, Rx during pause, manual mute, timeout first frame +$after ms")
}

private suspend fun until(ok: () -> Boolean) = withTimeout(15_000) {
    while (!ok()) delay(20)
}

/** JVM-only interop test. Trust exactly the ephemeral HTTPS certificate of the child process. */
fun main(args: Array<String>) = runBlocking {
    if (args.singleOrNull() == "--reports-only") {
        checkIdentityVector(vector("v6.cbor"))
        println("PASS JNI Go identity vectors including both room intents")
        checkReportAbi()
        return@runBlocking
    }
    val profileOnly = args.size == 2 && args[1] == "--profile-only"
    val directoryOnly = args.size == 2 && args[1] == "--directory-only"
    val trustOnly = args.size == 2 && args[1] == "--trust-only"
    val windows = args.drop(2).takeIf { args.getOrNull(1) == "--windows-peer" && it.isNotEmpty() }
    require(args.size == 1 || profileOnly || directoryOnly || trustOnly || windows != null)
    if (!profileOnly) {
        checkIdentityVector(vector("v6.cbor"))
        println("PASS Go certificate, revocation and backup vectors through JNI")
    }
    if (!profileOnly && !trustOnly && !directoryOnly && windows == null) checkReportAbi()
    if (directoryOnly) runGateway(args.first(), profileOnly = false, directoryOnly = true, singleAccount = true)
    runGateway(args.first(), profileOnly, directoryOnly, trustOnly = trustOnly, windows = windows)
}

private suspend fun runGateway(binary: String, profileOnly: Boolean, directoryOnly: Boolean,
                               singleAccount: Boolean = false, trustOnly: Boolean = false, windows: List<String>? = null) {
    val process = ProcessBuilder(binary).redirectError(ProcessBuilder.Redirect.INHERIT).start()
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
        var profiles = 0
        val http = ChirpHttp(OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust)) { operation ->
            { error, status ->
                if (operation == "/session/profile" && status == 200 && error == null) profiles++
                if (operation == "/me" && status == 403 && error is ChirpException) denied = true
            }
        }
        try {
            withTimeout(if (System.getenv("CHIRP_TEST_ROTATION") == "1") 280_000 else 210_000) {
                http.connect(site, 0).use { api ->
                    check(profiles == 1 && api.isOpen && api.onlineExpiry > nowSeconds())
                    check(runCatching { api.post("/me") }.exceptionOrNull().let {
                        it is ChirpException && it.status == 403 && it.code == "DENIED"
                    })
                    check(denied)
                    println("PASS discovery, TLS exporter, HTTP/2 profile and unauthenticated denial")
                    if (profileOnly) {
                        http.connect(site, api.generation).use { second ->
                            check(profiles == 2 && second.isOpen && api.isOpen)
                            check(second.request("/me", Cbor.encode(fields())) == Reply(403, "DENIED"))
                        }
                        println("PASS independent profile on a second tunnel before registration")
                        return@withTimeout
                    }
                    val password = generateRecoveryPassword()
                    check(isGeneratedPasswordBytes(password))
                    val enrollment = Enrollment.register(api.core, "Nimbus", password)
                    val file = checkNotNull(enrollment.backup)
                    enrollment.readBack(api.core, file.copyOf(), password)
                    check(enrollment.checked)
                    val device = enrollment.device
                    val pendingSlot = IdentitySlot(device.account, device.id, device.ref.fingerprint,
                        device.application, pending = true, name = "Nimbus")
                    rejects("APPLICATION_NOT_RECEIVED") { api.checkApplication(pendingSlot) }
                    val receipt = api.application(device, submit = true)
                    check(receipt.state == "pending" && api.application(device, submit = true) == receipt)
                    check(api.checkApplication(pendingSlot) == receipt)
                    output.write(receipt.id + " " + receipt.fingerprint + "\n")
                    output.flush()
                    check(input.readLine() == "approved")
                    check(api.checkApplication(pendingSlot).state == "approved")
                    val login = api.login(device, clockCheck = {})
                    check(login.admin && login.name == "Nimbus")
                    device.application = null
                    println("PASS v2 20-char backup, checkApplication, idempotent application, activation and login")
                    if (directoryOnly) {
                        try { directoryInterop(http, api, device, singleAccount) }
                        finally {
                            login.continuity.fill(0)
                            enrollment.close()
                            password.fill(0)
                        }
                        return@withTimeout
                    }
                    val history = Memory()
                    val pins = Pins(history)
                    pins.remember(site, api.generation)
                    val switching = SwitchGate(api)
                    val first = ActiveAccount(if (trustOnly || windows != null) api else switching, device, login, pins, ::elapsed) { _, _ -> }
                    check(first.load().ref == device.ref)
                    check(first.snapshot().friends.entries.isEmpty())
                    check(api.lobby(device.account).rooms.any { it.id == "friends" })
                    val admin = Administration(api, ::elapsed)
                    admin.confirm(admin.prepare(AdminAction.Registration(true)))
                    check(admin.read().open)
                    println("PASS signed status, fresh trust store, lobby and admin intent")
                    if (windows != null) {
                        try {
                            windowsSas(windows, der, first, admin, ::elapsed,
                                rotation = System.getenv("CHIRP_TEST_ROTATION") == "1")
                        }
                        finally {
                            admin.close()
                            first.retire(retainDevice = false)
                            enrollment.close()
                            password.fill(0)
                        }
                        return@withTimeout
                    }
                    if (!trustOnly) adminChanges(api, device, login, pins)
                    http.connect(site, 1).use { second ->
                        // Recovery must remain compatible with arbitrary protocol-valid passphrases (spaces & Unicode).
                        val legacyPassword = "  Legacy 恢复口令 with spaces & 2026!  ".utf8()
                        val bob = Enrollment.register(second.core, "Admin", legacyPassword)
                        bob.readBack(second.core, checkNotNull(bob.backup), legacyPassword)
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
                        val peer = ActiveAccount(second, other, otherLogin, bPins, ::elapsed) { _, _ -> }
                        val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                        first.refreshTrust()
                        peer.load()
                        if (trustOnly) {
                            try {
                                trustInterop(http, first, peer, bPins, checkNotNull(bob.backup), legacyPassword)
                            } finally {
                                first.retire(retainDevice = false)
                                peer.retire(retainDevice = false)
                                bob.close()
                                enrollment.close()
                                password.fill(0)
                                legacyPassword.fill(0)
                                admin.close()
                            }
                            return@withTimeout
                        }
                        val leftProbe = RotationProbe(switching)
                        val a = GroupSession(leftProbe, api.reserve(api.preflight("friends", "")), device,
                            first.trust(), ::elapsed, this, dispatcher)
                        first.roomDevices = a::protectedDevices
                        first.trustChanged = a::updateTrust
                        val received = mutableListOf<String>()
                        a.failed = { it.printStackTrace() }
                        a.received = { peer, file, data -> check(!file && peer.device == other.id); received.add(data.textUtf8()) }
                        a.localAudio = { RoomAudioStatus(false, true) }
                        a.start()
                        until { a.permitted }
                        check(a.security.level == SecurityLevel.Solo && a.security.total == 0)
                        a.signalRejected(400)
                        a.signalExchange(early = true, leaving = false)
                        val solo = checkNotNull(a.audience)
                        val soloRound = a.active
                        val gate = AdmissionGate(second)
                        val rightProbe = RotationProbe(gate)
                        val b = GroupSession(rightProbe, second.reserve(second.preflight("friends", "")), other,
                            peer.trust(), ::elapsed, this, dispatcher)
                        b.failed = { it.printStackTrace() }
                        b.localAudio = { RoomAudioStatus(true, true) }
                        peer.roomDevices = b::protectedDevices
                        peer.trustChanged = b::updateTrust
                        b.start()
                        until { a.requests.isNotEmpty() && b.requests.isNotEmpty() }
                        check(a.permitted && a.active == soloRound && a.audience == solo && !b.permitted && b.audience == null)
                        check(a.security.level == SecurityLevel.Solo && b.security == RoomSecurity.Connecting)
                        check(a.verification(b.place.entry) == null && b.verification(a.place.entry) == null)
                        b.signalRejected(403)
                        check(first.snapshot().friends.entries.isEmpty() && peer.snapshot().friends.entries.isEmpty())
                        gate.proceed()
                        until { a.awaitingSwitch && switching.delayed.isCompleted && b.permitted }
                        check(!a.permitted && a.active == soloRound && a.audience == solo)
                        check(a.security == RoomSecurity.Pending)
                        check(runCatching { a.send(solo, "suspended".utf8()) }.isFailure)
                        check(switching.attempts == 2)
                        switching.release.complete(Unit)
                        until { switching.replayed.isCompleted }
                        switching.checkFailure()
                        check(a.active != soloRound && !a.permitted && a.lease == null)
                        check(a.security.level == SecurityLevel.Limited && a.security.mine.single().status == PairStatus.CheckDevice)
                        println("PASS ordered security before first permit, no candidate projection")
                        switching.grant.complete(Unit)
                        println("PASS failed sync blocks publication and a switched round cannot borrow a permit")
                        println("PASS lost accept, busy retry, empty state, ROUND_REPLACED suspends until ordered switch, duplicate ignored")
                        println("PASS signal rejects malformed offer and waiting peer")
                        until { a.permitted && b.permitted && a.activeMembers.size == 2 && b.active == a.active }
                        val at = checkNotNull(a.verification(b.place.entry))
                        val bt = checkNotNull(b.verification(a.place.entry))
                        check(at.peer == other.ref && bt.peer == device.ref)
                        println("PASS singleton permit and waiting-room isolation")
                        check(first.snapshot().friends.entries.isEmpty() && peer.snapshot().friends.entries.isEmpty())
                        check(first.trust().pinned(a.activeMembers.single { it.device == other.id })?.ref == other.ref)
                        check(peer.trust().pinned(b.activeMembers.single { it.device == device.id })?.ref == device.ref)
                        checkVoice(a, b)
                        checkVoice(b, a)
                        println("PASS two unverified members, persisted pins and bidirectional encrypted voice without SAS")
                        val shared = checkNotNull(a.audience)
                        check(shared == b.audience && shared != solo && soloRound != a.active)
                        check(runCatching { a.send(solo, "stale".utf8()) }.isFailure)
                        val reply = mutableListOf<String>()
                        b.received = { sender, file, data -> check(!file && sender.device == device.id); reply.add(data.textUtf8()) }
                        a.send(shared, "hello".utf8())
                        until { reply.singleOrNull() == "hello" }
                        b.send(shared, "你好，Chirp".utf8())
                        until { received.isNotEmpty() }
                        check(received.single() == "你好，Chirp")
                        until { a.memberAudio[b.place.entry]?.microphone == true && b.memberAudio[a.place.entry]?.listening == true }
                        println("PASS ordered add, audience guard, encrypted chat and audio reports")
                        files(a, b, shared, admin)
                        transferQueue(b, a, shared)
                        check(first.snapshot().friends.entries.isEmpty() && peer.snapshot().friends.entries.isEmpty())
                        println("PASS two strangers exchange text and files in both directions")
                        exerciseInvitations(first, a, peer, b, ::elapsed)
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
                                        warningFrames(left, right, a, b, tx, rx)
                                        if (System.getenv("CHIRP_TEST_ROTATION") == "1") {
                                            val base = checkNotNull(a.active)
                                            val x = RotationTrial(a, RotationTrial.Fault.LateOK, ::elapsed)
                                            val y = RotationTrial(b, RotationTrial.Fault.LateReplacement, ::elapsed)
                                            leftProbe.trial = x
                                            rightProbe.trial = y
                                            a.changed = x::observe
                                            // A confirmed synthetic source is being handed off.
                                            // No PCM, new encoder or user gesture is assumed.
                                            val capture = MicrophoneRequest()
                                            capture.update(true, base, true)
                                            check(capture.confirm(checkNotNull(capture.current)))
                                            right.intent(true, true)
                                            var handoffReports = 0
                                            b.localAudio = {
                                                if (capture.handingOff) handoffReports++
                                                RoomAudioStatus.confirmed(true, off = false, on = true,
                                                    capturing = capture.confirmed, handingOff = capture.handingOff)
                                            }
                                            b.changed = {
                                                y.observe()
                                                if (b.active != base && capture.current?.round == base) {
                                                    right.intent(false, true)
                                                    capture.update(true, b.active, b.permitted, b.continuousFrom)
                                                    check(capture.handingOff && !capture.confirmed)
                                                }
                                            }
                                            a.afterRotationInstall = { x.installs++ }
                                            b.afterRotationInstall = {
                                                // A real JNI encrypt callback between 76 and the
                                                // first security projection. Still bound to base.
                                                check(b.active == base && seal() == null)
                                                y.installs++
                                            }
                                            var refresh = elapsed() + 18_000
                                            withTimeout(73_000) {
                                                while (a.active == base || !a.permitted || !b.permitted || b.active != a.active) {
                                                    delay(500)
                                                    if (elapsed() >= refresh) {
                                                        refresh = elapsed() + 18_000
                                                        first.refreshTrust()
                                                        peer.refreshTrust()
                                                        a.updateTrust(first.trust())
                                                        b.updateTrust(peer.trust())
                                                    }
                                                }
                                            }
                                            until { handoffReports > 0 }
                                            check(a.audience == shared && seal() == null)
                                            right.bind(b.place.entry, checkNotNull(a.active)) { tx = it }.use {
                                                check(seal() == null && handoffReports > 0)
                                                check(capture.confirm(checkNotNull(capture.current)))
                                                right.intent(true, true)
                                                check(open(checkNotNull(seal())).contentEquals(opus))
                                            }
                                            until { x.starts.size >= 5 && y.starts.size >= 5 && y.lateReply }
                                            x.verifyContinuous(SecurityLevel.Limited, mapOf(b.place.entry to RoomAudioStatus(true, true)))
                                            y.verifyContinuous(SecurityLevel.Limited, mapOf(a.place.entry to RoomAudioStatus(false, true)))
                                            leftProbe.trial = null
                                            rightProbe.trial = null
                                            a.changed = {}
                                            b.changed = {}
                                            println("PASS scheduled pair, late accept and old 200/409, frozen retry, pre-release stale capture refused")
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
                        first.retire(retainDevice = true)
                        peer.retire(retainDevice = true)
                        val thirdRef = multiParty(http, admin, password, ::elapsed, api, device, login, pins,
                            second, other, otherLogin, bPins, history)
                        // MultiParty owns its own monitored accounts for a full rotation.
                        // Reload signed directories instead of reviving the idle pair's expired grants.
                        val owner = ActiveAccount(api, device, login, pins, ::elapsed) { _, _ -> }
                        val partner = ActiveAccount(second, other, otherLogin, bPins, ::elapsed) { _, _ -> }
                        owner.load()
                        partner.load()
                        val bAuthority = partner.authority
                        check(partner.snapshot().friends.known(device.ref) != null)
                        roomFailures(owner)
                        http.connect(site, 1).use { third ->
                            cancelledPairing(third, second, other, bAuthority)
                            val request = DevicePairing.request(third, ::elapsed) { check(it.root == other.ref.root) }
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
                            partner.refreshTrust()
                            check(partner.authorization.match(paired.ref) == null)
                            paired.close()
                            println("PASS device pairing, child pickup, signed revocation and denial")
                        }
                        owner.retire(retainDevice = true)
                        partner.retire(retainDevice = true)
                        recovery(http, site, admin, other, otherLogin, checkNotNull(bob.backup), legacyPassword,
                            mapOf(device.ref to "Nimbus", thirdRef to "private note"))
                        legacyPassword.fill(0)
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
        DevicePairing.request(joiner, ::elapsed) { check(it.root == owner.ref.root) }.use { request ->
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
                             login: Login, file: ByteArray, password: ByteArray, expected: Map<DeviceRef, String>) {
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
                    // The third device was removed only on the original login. Recovery reads the synced rename.
                    val friends = session.snapshot().friends.entries
                    check(friends.size == expected.size && friends.associate { it.ref to it.label } == expected)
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

/** Simulate an interrupted edit *after* the current, authenticated trust store has been accepted. */
internal suspend fun friendUpdateFailure(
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
        rejects("TRUST_CHANGED") { session.edit(friend, "conflict") }
        check(stopped == null && session.snapshot().trusted(friend))
        conflicts = false
        rejects("TRUST_SYNC_INVALID") { session.edit(friend, "invalid") }
        check(stopped == "TRUST_SYNC_INVALID")
        rejects("TRUST_SYNC_INVALID") { session.trust() }
        println("PASS CAS conflicts, invalid friend update and immediate trust retirement")
    } finally {
        monitor.cancelAndJoin()
        session.retire(retainDevice = true)
    }
}
