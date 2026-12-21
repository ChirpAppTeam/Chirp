package cn.youzifeile.chirp.data

import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.*
import cn.youzifeile.chirp.ui.ProfileDraft
import cn.youzifeile.chirp.ui.ProfileImages
import java.io.Closeable
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test

// Keep pin and friend histories separate for each synthetic device. Never open the application vault.
internal class GatewayRecords : Records {
    private val records = mutableMapOf<String, ByteArray>()
    override suspend fun get(key: String) = records[key]?.copyOf()
    override suspend fun set(key: String, value: ByteArray?) {
        if (value == null) records.remove(key) else records[key] = value.copyOf()
    }
}

/** Run only through scripts/test-android-gateway.py on a disposable emulator. */
class GatewayIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var runID: String
    private var failure: Exception? = null
    private data class MediaTest(val frames: Boolean, val rotation: Boolean, val peerExit: Boolean)

    private fun report(value: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("chirp", "$runID $value") })
    }

    @Test fun unverifiedCallOnLocalGateway() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Needs the local Go fixture", args.containsKey("chirpRun"))
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        runID = requireNotNull(args.getString("chirpRun"))
        require(Regex("[0-9a-f]{32}").matches(runID))
        fun decode(key: String) = Base64.getUrlDecoder().decode(requireNotNull(args.getString(key)))
        val site = Site.parse(decode("chirpInvite").textUtf8())
        val port = site.authority.substringAfterLast(':').toInt()
        require(port in 1024..65535 && site.origin == "https://127.0.0.1:$port")
        val media = args.getString("chirpMedia") == "1"
        val frames = args.getString("chirpFrames") == "1"
        val rotation = args.getString("chirpRotation") == "1"
        val peerExit = args.getString("chirpPeerExit") == "1"
        val telecom = args.getString("chirpTelecom") == "1"
        val captureRotation = args.getString("chirpRecordingRotation") == "1"
        require(!captureRotation || !args.containsKey("chirpRecording"))
        val recording = args.getString("chirpRecording") == "1" || captureRotation
        val trio = args.getString("chirpTrio")
        val mixed = args.getString("chirpMixed")
        require(mixed == null || (trio == null && !recording && !media && !rotation))
        require(trio == null || (!recording && !media))
        require(!recording || !media)
        require(!(frames || telecom) || media)
        require(!(peerExit || rotation) || frames)
        if (media) requireNoCapturePermission(context)
        val http = localClient(decode("chirpCert"))
        try {
            runBlocking {
                withTimeout(if (mixed != null) 450_000L else if (rotation) 270_000L else 180_000L) {
                    val clock = localClock(http, site)
                    if (mixed != null) {
                        TrioLink(mixed, runID).use { link ->
                            check(link.first)
                            link.connect()
                            account(http, site, clock, "Nimbus", null) { alice ->
                                val admin = checkNotNull(alice.session.administration)
                                admin.confirm(admin.prepare(AdminAction.Registration(true)))
                                link.approve(admin, "Fjord")
                                verifyGatewayRecording(context, alice, null, ::report, rotation = false, mixed = link) {
                                    error("Unexpected second Android actor")
                                }
                            }
                        }
                        report("mixed-ended")
                        return@withTimeout
                    }
                    if (trio != null) {
                        requireNoCapturePermission(context)
                        TrioLink(trio, runID).use { link ->
                            link.connect()
                            account(http, site, clock, if (link.first) "Nimbus" else "Cirrus", null, link) { user ->
                                link.call(user, context.cacheDir) { reserve(user) }
                            }
                        }
                        report("trio")
                        return@withTimeout
                    }
                    account(http, site, clock, "Nimbus", null) { alice ->
                        val admin = Administration(alice.api, SystemClock::elapsedRealtime)
                        admin.confirm(admin.prepare(AdminAction.Registration(true)))
                        check(admin.read().open)
                        account(http, site, clock, "Cumulus", admin) second@{ bob ->
                            report("accounts")
                            if (recording) {
                                val late = args.getString("chirpLateListener") == "1"
                                check(!late || captureRotation && args.getString("chirpSignal") != null)
                                val endpoint = if (!late) bob.api else object : Gateway by bob.api {
                                    override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
                                        bob.api.events(path, body) { event ->
                                            // Two packet periods of ordered delivery skew, never a change to the grant.
                                            if (path == "/room/events" && event["kind"] == "switch" && event["rotate_init"] != null)
                                                delay(40)
                                            receive(event)
                                        }
                                }
                                verifyGatewayRecording(context, alice, bob, ::report, captureRotation) { reserve(bob, endpoint) }
                                return@second
                            }
                            profile(alice, bob)
                            report("profile")
                            account(http, site, clock, "Cirrus", admin) { carol ->
                                // RoomMedia and the ordered group actor share the main dispatcher.
                                if (media) withContext(Dispatchers.Main.immediate) {
                                    room(alice, bob, carol, MediaTest(frames, rotation, peerExit))
                                } else room(alice, bob, carol)
                                withContext(Dispatchers.Main.immediate) {
                                    rejoin(alice, bob, carol, frames)
                                    passwordRoom(admin, alice, bob, carol)
                                }
                            }
                            if (telecom) verifyGatewayTelecom(context, alice, ::report)
                            // The issuer signs out during this last step, after both peers leave the room.
                            verifyGatewayDevicePairing(http, clock, bob, Friend(alice.device.ref, alice.name))
                            report("device-paired")
                        }
                    }
                }
            }
        } finally {
            http.outer.dispatcher.cancelAll()
            http.outer.connectionPool.evictAll()
            http.outer.dispatcher.executorService.shutdown()
        }
        report("complete")
    }

    // Trust only the fixture certificate in this test client. Keep hostname checks and V6 pinning.
    private fun localClient(der: ByteArray): ChirpHttp {
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("fixture", certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            .trustManagers.single() as X509TrustManager
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return ChirpHttp(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).sslSocketFactory(tls.socketFactory, trust))
    }

    // No public NTP in this suite. Take a sample from the same loopback HTTPS gateway.
    private suspend fun localClock(http: ChirpHttp, site: Site): NetworkClock {
        val request = Request.Builder().url(site.origin + "/.well-known/chirp/v6").build()
        val clock = NetworkClock {
            val before = SystemClock.elapsedRealtime()
            val utc = http.outer.fetch(request) {
                check(it.code == 200)
                ZonedDateTime.parse(checkNotNull(it.header("Date")), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli()
            }
            val rtt = SystemClock.elapsedRealtime() - before
            NetworkTimeSample(utc + 500, before + rtt / 2, rtt)
        }
        clock.check(manual = false) {}
        check(clock.read().ready) { "Check emulator time against the local fixture" }
        return clock
    }

    internal class User(val api: Gateway, val device: LocalDevice, val name: String, login: Login) {
        val pins = Pins(GatewayRecords())
        val session = ActiveAccount(api, device, login, pins, SystemClock::elapsedRealtime) { _, _ -> }
        val authority get() = session.authority
        suspend fun trust(): RoomTrust {
            session.refreshTrust()
            return session.trust()
        }

        suspend fun refreshTrust(group: GroupSession) {
            if (group.stopped) return
            val current = trust()
            if (!group.stopped) group.updateTrust(current)
        }

    }

    private suspend fun account(
        http: ChirpHttp, site: Site, clock: NetworkClock, name: String, admin: Administration?,
        trio: TrioLink? = null,
        run: suspend (User) -> Unit,
    ) {
        http.connect(site, 0).use { api ->
            check(api.isOpen && api.onlineExpiry > nowSeconds() && clock.read().ready)
            randomBytes().using { password ->
                Enrollment.register(api.core, name, password).use { enrollment ->
                    checkNotNull(enrollment.backup).copyOf().using { enrollment.readBack(api.core, it, password) }
                    check(enrollment.checked)
                    val device = enrollment.device
                    val receipt = api.application(device, submit = true)
                    check(receipt.state == "pending" && api.application(device, submit = true) == receipt)
                    if (trio?.first == false) {
                        trio.applyForApproval(receipt)
                        check(api.application(device, submit = false).state == "approved")
                    } else if (admin == null) {
                        // Only this synthetic public receipt crosses back to the gateway's stdin.
                        report("bootstrap " + receipt.id + " " + receipt.fingerprint)
                        withTimeout(20_000) {
                            while (api.application(device, submit = false).state == "pending") delay(200)
                        }
                    } else {
                        admin.confirm(admin.prepare(AdminAction.Decision(receipt, true)))
                    }
                    val login = api.login(device, clockCheck = { check(clock.read().ready) })
                    check(login.admin == (admin == null && trio?.first != false) && login.name == name)
                    device.application = null
                    val user = User(api, device, name, login)
                    user.pins.remember(site, api.generation)
                    user.session.load()
                    check(user.session.snapshot().friends.entries.isEmpty())
                    check(api.lobby(device.account).rooms.any { it.id == "friends" })
                    try { run(user) } finally { user.session.retire(retainDevice = false) }
                }
            }
        }
    }

    /** Follow a real nickname and avatar change all the way to a second device's image cache. */
    private suspend fun profile(owner: User, viewer: User) {
        val id = owner.device.account
        val initial = owner.api.lobby(id).me
        check(initial.avatarRevision == null && initial.name == owner.name)
        val image = context.resources.openRawResource(R.drawable.ic_chirp_avatar).use { PreparedAvatar.prepare(it.readBytes()) }
        val displayName = "海上来信"
        suspend fun save(current: Profile, draft: ProfileDraft): Profile {
            var saved = current
            var progress = draft
            draft.save(current.name,
                rename = { saved = owner.api.updateName(id, it) },
                avatar = { saved = owner.api.updateAvatar(id, it) },
                update = { progress = it })
            check(progress == ProfileDraft() && saved.revision > current.revision)
            check(owner.api.lobby(id).me == saved)
            check(viewer.api.profiles(viewer.device.account).single { it.id == id } == saved)
            return saved
        }
        val updated = save(initial, ProfileDraft(name = displayName, replacement = image))
        check(updated.name == displayName && updated.avatarRevision != null)
        withContext(Dispatchers.Main.immediate) {
            val cache = ProfileImages(this, viewer.device.account, viewer.api::avatar)
            try {
                cache.retain(listOf(updated))
                val received = checkNotNull(cache.forDisplay(updated))
                check(received.width == 240 && received.height == 240)
                // The server re-encodes the PNG and may discard transparent RGB.
                // Compare the visible opaque pixels instead of the original file bytes.
                val source = IntArray(240 * 240)
                val remote = IntArray(source.size)
                image.preview.getPixels(source, 0, 240, 0, 0, 240, 240)
                received.getPixels(remote, 0, 240, 0, 0, 240, 240)
                check(source.count { it ushr 24 == 255 } > source.size / 2)
                check(source.indices.all { source[it] ushr 24 != 255 || source[it] == remote[it] })
                val cleared = save(updated, ProfileDraft(name = owner.name, removing = true))
                check(cleared.name == owner.name && cleared.avatarRevision == null)
                cache.retain(listOf(cleared))
                check(cache.forDisplay(cleared) == null)
            } finally { cache.close() }
        }
    }

    private suspend fun until(step: String, ready: () -> Boolean) {
        val done = withTimeoutOrNull(25_000) {
            while (true) {
                failure?.let { throw it }
                if (ready()) break
                delay(20)
            }
            true
        }
        check(done == true) { "Timed out during $step" }
    }

    private suspend fun CoroutineScope.reserve(
        user: User, transport: Gateway = user.api, room: String = "friends", password: String = "",
    ): GroupSession {
        val actor = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        val trust = user.trust()
        val admission = user.api.reserve(user.api.preflight(room, password))
        return GroupSession(transport, admission, user.device, trust, SystemClock::elapsedRealtime, this, actor)
            .apply {
                failed = { failure = it }
                user.session.trustChanged = ::updateTrust
                user.session.roomDevices = ::protectedDevices
            }
    }

    private suspend fun room(alice: User, bob: User, carol: User, media: MediaTest? = null) = coroutineScope {
        val actor = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        reserve(alice).use { a ->
            a.start()
            until("initial permit") { a.permitted }
            val solo = checkNotNull(a.audience)
            check(a.activeMembers.size == 1 && alice.session.snapshot().friends.entries.isEmpty())
            check(a.security.level == SecurityLevel.Solo && a.security.total == 0)
            report("solo")
            val gate = AdmissionGate(bob.api)
            reserve(bob, gate).use { b ->
                b.start()
                until("waiting room") { a.requests.isNotEmpty() && b.requests.isNotEmpty() }
                check(a.permitted && a.audience == solo && !b.permitted && b.audience == null)
                check(a.security.level == SecurityLevel.Solo && b.security == RoomSecurity.Connecting)
                check(a.verification(b.place.entry) == null && b.verification(a.place.entry) == null)
                gate.proceed()
                until("joint permit") {
                    a.permitted && b.permitted && a.activeMembers.size == 2 && b.active == a.active
                }
                check(a.audience != solo && a.audience == b.audience)
                val users = listOf(alice, bob, carol)
                check(users.all { it.session.snapshot().friends.entries.isEmpty() })
                check(a.roster()?.authors?.single { it.remote }?.identity == RoomIdentity.Unverified)
                check(b.roster()?.authors?.single { it.remote }?.identity == RoomIdentity.Unverified)
                check(listOf(a, b).all { it.security.level == SecurityLevel.Limited &&
                    it.security.mine.single().status == PairStatus.CheckDevice })
                report("unverified-pair")
                val pair = a.audience
                val held = AdmissionGate(carol.api)
                val cancelled = reserve(carol, held).use { waiting ->
                    waiting.start()
                    until("cancel reservation") { waiting.requests.isNotEmpty() && a.requests.isNotEmpty() }
                    check(!waiting.permitted && waiting.audience == null && a.permitted && b.permitted)
                    check(waiting.withdraw() == ReleasedPlace.reservation)
                    waiting.place
                }
                until("released reservation") { a.requests.isEmpty() && b.requests.isEmpty() }
                reserve(carol).use { c ->
                    check(cancelled != c.place)
                    c.start()
                    val groups = listOf(a, b, c)
                    until("three permits") { groups.all { it.permitted && it.active == a.active && it.activeMembers.size == 3 } }
                    check(users.all { it.session.snapshot().friends.entries.isEmpty() })
                    check(groups.all { g -> g.roster()?.authors?.count { it.identity == RoomIdentity.Unverified } == 2 })
                    check(groups.all { it.security.total == 3 && it.security.done == 0 && !it.security.allMine })
                    val trio = checkNotNull(c.audience)
                    val inboxes = groups.associateWith { mutableSetOf<String>() }
                    for (group in groups) group.received = { sender, file, bytes ->
                        check(!file && bytes.textUtf8() == "三人通话" && inboxes.getValue(group).add(sender.entry))
                    }
                    for (group in groups) group.send(trio, "三人通话".utf8())
                    until("three conversations") { groups.all { inboxes.getValue(it).size == 2 } }
                    report("unverified-trio")
                    val previous = a.active
                    check(c.withdraw() == ReleasedPlace.admission)
                    check(!c.permitted && c.audience == null)
                    until("rebuild") { a.permitted && b.permitted && a.active != previous && b.active == a.active &&
                        a.audience == pair && b.audience == pair }
                    check(runCatching { a.send(trio, "stale".utf8()) }.isFailure)
                    report("rebuild")
                }
                if (media != null) {
                    // Carol stays signed in for the later re-entry, too.
                    val renewal = launch {
                        while (isActive) {
                            delay(18_000)
                            alice.refreshTrust(a)
                            bob.refreshTrust(b)
                            carol.session.refreshTrust()
                        }
                    }
                    try {
                        withLocalLiveKit(context, a, b, checkGroups = { failure?.let { throw it } },
                            onFrames = if (media.frames) ({ report("livekit-frames") }) else null,
                            onRotation = if (media.rotation) ({ report("livekit-rotation") }) else null,
                            onPeerExit = if (media.peerExit) ({ report("livekit-peer-exit") }) else null) {
                            report("livekit-connected")
                            exchange(a, b, actor)
                        }
                    } finally {
                        renewal.cancelAndJoin()
                    }
                    report("livekit-disconnected")
                } else exchange(a, b, actor)
                check(listOf(alice, bob).all { it.session.snapshot().friends.entries.isEmpty() })
                if (media?.peerExit == true) check(b.stopped && bob.api.leaveRoom(b.place) == ReleasedPlace.absent)
                else check(b.withdraw() == ReleasedPlace.admission)
            }
            until("withdrawal") { a.permitted && a.audience == solo }
            check(a.withdraw() == ReleasedPlace.admission)
            check(alice.api.leaveRoom(a.place) == ReleasedPlace.absent)
        }
        failure?.let { throw it }
    }

    private suspend fun rejoin(alice: User, bob: User, carol: User, frames: Boolean) = coroutineScope {
        val sounds = RoomPresenceSounds(context)
        sounds.prepare()
        reserve(alice).use { a ->
            a.start()
            until("solo re-entry") { a.permitted }
            reserve(bob).use { b ->
                b.start()
                until("pair re-entry") { a.permitted && b.permitted && a.active == b.active }
                if (frames) {
                    // Swap sender and receiver on fresh admissions, still before any friend proof.
                    withLocalLiveKit(context, b, a, checkGroups = { failure?.let { throw it } },
                        onFrames = { report("livekit-reverse") }, onRotation = null, onPeerExit = null) {
                        check(alice.session.snapshot().friends.entries.isEmpty() && bob.session.snapshot().friends.entries.isEmpty())
                    }
                }
                val changes = mutableListOf<SecurityChange>()
                val observer = launch(start = CoroutineStart.UNDISPATCHED) { a.securityEvents.collect { changes.add(it) } }
                val greeting = CompletableDeferred<Unit>()
                b.received = { sender, file, bytes ->
                    check(!file && sender.entry == a.place.entry && bytes.textUtf8() == "before verification")
                    greeting.complete(Unit)
                }
                a.send(checkNotNull(a.audience), "before verification".utf8())
                withTimeout(5000) { greeting.await() }
                check(changes.isEmpty() && a.security.level == SecurityLevel.Limited)
                var warning: SecurityChange? = null
                a.beforeDowngrade = {
                    check(a.lease == null && !a.permitted && a.security.level == SecurityLevel.Limited)
                    warning = it
                }
                verifyFriends(alice, a, bob, b)
                until("verified pair") { a.security.allMine && b.security.allMine && changes.size == 1 }
                report("paired")
                reserve(carol).use { temporary ->
                    val timing = warningTrial(a, b, SystemClock::elapsedRealtime, sounds, sounds::chinese) {
                        temporary.start()
                        until("unverified visitor") {
                            temporary.permitted && a.security.total == 3 && a.security.done == 1 &&
                                a.security.level == SecurityLevel.Limited && changes.size == 2
                        }
                    }
                    report("warning $timing")
                    check(warning == changes[1])
                    check(temporary.withdraw() == ReleasedPlace.admission)
                }
                until("automatic recovery") {
                    a.permitted && b.permitted && a.security.allMine && b.security.allMine && changes.size == 3
                }
                check(changes.map { it.to } == listOf(SecurityLevel.Verified, SecurityLevel.Limited, SecurityLevel.Verified))
                report("sas-visitor-left")
                reserve(carol).use { c ->
                    c.start()
                    val groups = listOf(a, b, c)
                    suspend fun progress(done: Int) {
                        until("verified $done/3") {
                            groups.all { it.permitted && it.active == a.active && it.security.total == 3 &&
                                it.security.done == done }
                        }
                        report("security-$done-of-3")
                    }
                    progress(1)
                    until("downgrade delivered") { changes.size == 4 }
                    check(warning == changes[3])
                    verifyFriends(alice, a, carol, c)
                    progress(2)
                    check(a.security.allMine && a.security.othersIncomplete == 1 && !b.security.allMine)
                    verifyFriends(bob, b, carol, c)
                    progress(3)
                    until("five changes") { changes.size == 5 }
                    check(changes.takeLast(2).map { it.to } == listOf(SecurityLevel.Limited, SecurityLevel.Verified))
                    check(changes.map { it.eventId } == (1L..5L).toList())
                    check(changes.last().scope == a.security.scope && changes[3].scope == a.security.scope)
                    check(c.withdraw() == ReleasedPlace.admission)
                }
                until("verified rebuild") { a.permitted && b.permitted && a.security.total == 1 && a.security.allMine }
                observer.cancelAndJoin()
                check(changes.size == 5)
                a.beforeDowngrade = {}
                val original = a.active
                val old = checkNotNull(alice.session.snapshot().friends.known(bob.device.ref))
                verifyFriends(alice, a, bob, b, mismatch = true)
                check(alice.session.snapshot().friends.known(bob.device.ref) == old)
                check(a.security.allMine && b.security.allMine && a.active == original && a.permitted && b.permitted)
                report("sas-mismatch")
                alice.session.edit(old, null)
                until("local removal") {
                    a.security.mine.singleOrNull()?.status == PairStatus.CheckDevice &&
                        b.security.mine.singleOrNull()?.status == PairStatus.WaitingForPeer
                }
                verifyFriends(bob, b, alice, a, recheck = true)
                until("reverified without re-entry") { a.security.allMine && b.security.allMine }
                check(a.permitted && b.permitted && a.active == original && b.active == original)
                check(alice.session.snapshot().friends.known(bob.device.ref) == old)
                report("sas-restored")
                check(b.withdraw() == ReleasedPlace.admission)
            }
            until("pairing withdrawal") { a.permitted && a.activeMembers.size == 1 }
            check(a.withdraw() == ReleasedPlace.admission)
        }
    }

    // Same devices, different room and fresh entries. Never count the previous room's reports.
    private suspend fun passwordRoom(admin: Administration, alice: User, bob: User, carol: User) = coroutineScope {
        suspend fun configure(action: AdminAction.Room) =
            LobbyRoom.parse(admin.confirm(admin.prepare(action)), config = true)
        val created = configure(AdminAction.Room(null, AdminAction.Room.Operation.Create, "Rain"))
        val password = randomBytes().url64()
        val locked = configure(AdminAction.Room(created, AdminAction.Room.Operation.Password, password))
        check(locked.passwordRequired && locked.id != "friends")
        val rejection = runCatching { bob.api.preflight(locked.id, "incorrect") }.exceptionOrNull()
        check(rejection is ChirpException && rejection.status == 403 && rejection.code == "CLIENT_ROOM_ENTRY_DENIED")
        // The admin configuration omits occupants. Check the member lobby after denial.
        val vacant = bob.api.lobby(bob.device.account).rooms.single { it.id == locked.id }
        check(vacant.occupied == 0 && !vacant.hasPlace)
        reserve(alice, room = locked.id, password = password).use { a ->
            a.start()
            until("password solo") { a.permitted }
            reserve(bob, room = locked.id, password = password).use { b ->
                b.start()
                until("password pair") { a.permitted && b.permitted && a.security.done == 1 && b.security.done == 1 }
                val previous = checkNotNull(a.audience)
                reserve(carol, room = locked.id, password = password).use { c ->
                    c.start()
                    val groups = listOf(a, b, c)
                    until("password trio") {
                        groups.all { it.permitted && it.active == a.active && it.security.done == 3 &&
                            it.security.level == SecurityLevel.Verified }
                    }
                    check(runCatching { a.send(previous, "wrong audience".utf8()) }.isFailure)
                    val trio = checkNotNull(c.audience)
                    val received = groups.associateWith { mutableSetOf<String>() }
                    for (group in groups) group.received = { sender, file, bytes ->
                        check(!file && bytes.textUtf8() == "Rain" && received.getValue(group).add(sender.entry))
                    }
                    for (group in groups) group.send(trio, "Rain".utf8())
                    until("password deliveries") { groups.all { received.getValue(it).size == 2 } }
                    check(c.withdraw() == ReleasedPlace.admission)
                    until("password rebuild") { a.permitted && b.permitted && a.audience == previous && b.audience == previous }
                    check(runCatching { b.send(trio, "old roster".utf8()) }.isFailure)
                }
                check(b.withdraw() == ReleasedPlace.admission)
            }
            until("password last member") { a.permitted && a.activeMembers.size == 1 }
            check(a.withdraw() == ReleasedPlace.admission)
        }
        report("password-room")
    }

    private suspend fun verifyFriends(alice: User, a: GroupSession, bob: User, b: GroupSession,
                                      mismatch: Boolean = false, recheck: Boolean = false) = coroutineScope {
        val at = checkNotNull(a.verification(b.place.entry))
        val bt = checkNotNull(b.verification(a.place.entry))
        check(at.peer == bob.device.ref && bt.peer == alice.device.ref)
        DevicePairing.openFriend(alice.session, a, at, SystemClock::elapsedRealtime).use { offer ->
            val invitation = checkNotNull(bob.session.findInvitation(bt))
            val choices = bob.session.snapshot().verificationChoices(listOf(bt), checkNotNull(b.roster()).authors)
            check(choices.single().invitation == invitation && invitation.id == offer.session)
            DevicePairing.joinFriend(bob.session, b, bt, invitation, SystemClock::elapsedRealtime).use { accept ->
                val first = async { offer.compare() }
                val code = accept.compare()
                check(first.await() == code)
                if (mismatch) {
                    val ended = async {
                        try { accept.watch(); false }
                        catch (e: ChirpException) { e.code == "VERIFICATION_ENDED" }
                    }
                    delay(80)
                    check(offer.rejectFriend(offer.session, code))
                    offer.cancel()
                    check(withTimeout(3000) { ended.await() })
                    return@coroutineScope
                }
                val save = async { offer.confirmFriend(code, bob.name) }
                if (recheck) {
                    accept.confirmFriend(code, alice.name)
                    save.await()
                    return@coroutineScope
                }
                val other = accept.confirm(code, {}, { error("Unexpected issuer") }, {}) as SasResult.Trusted
                check(other.peer == alice.device.ref && other.id == invitation.id)
                save.await()
                alice.refreshTrust(a)
                until("one-sided save") {
                    a.security.mine.single { it.second == b.place.entry }.status == PairStatus.WaitingForPeer &&
                        b.security.mine.single { it.second == a.place.entry }.status == PairStatus.CheckDevice
                }
                bob.session.save(other, alice.name, b.platform(bt)) {}
                bob.refreshTrust(b)
                check(a.permitted && b.permitted && a.audience == b.audience)
            }
        }
    }

    private inner class Conversation(
        val group: GroupSession, cache: AttachmentCache, scope: CoroutineScope, actor: CoroutineDispatcher,
    ) : Closeable {
        val chat = group.transcript {}
        var panel = FilePanel()
        val files = RoomAttachments(cache, group, scope, chat, { AttachmentPolicy.Normal },
            { panel = it }, { failure = ChirpException(it) }, actor)

        init {
            group.received = { peer, file, data ->
                if (file) {
                    AttachmentDescriptor.open(data, checkNotNull(group.audience), group.place.room, peer.entry).use {
                        check(files.receive(it))
                    }
                } else chat.receive(peer.entry, data.textUtf8())
            }
            files.update(false)
        }

        override fun close() {
            group.received = { _, _, _ -> }
            files.close()
            chat.clear()
        }
    }

    private suspend fun exchange(a: GroupSession, b: GroupSession, actor: CoroutineDispatcher) = coroutineScope {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "gateway-").toFile()
        val cache = AttachmentCache(dir)
        try {
            Conversation(a, cache, this, actor).use { left ->
                Conversation(b, cache, this, actor).use { right ->
                    text(left, right, "你好，Chirp")
                    text(right, left, "收到，安卓 15")
                    report("chat")
                    file(left, right, "分块数据.bin", NETWORK_CHUNK + 257)
                    file(right, left, "回传数据.bin", RECORD_SIZE + 1)
                    report("files")
                    photo(left, right, dir)
                    report("photo")
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    cache.clearIdle()
                    check(cache.bytes() == 0L)
                } finally { check(dir.deleteRecursively()) }
            }
        }
    }

    private suspend fun text(from: Conversation, to: Conversation, value: String) {
        val audience = checkNotNull(from.group.audience)
        from.chat.edit(value, audience)
        val message = from.chat.start(audience = audience)
        value.utf8().using { from.group.send(audience, it) }
        from.chat.finish(message, true)
        check(from.chat.state.messages.last().delivery == Delivery.Sent)
        until("chat receipt") { to.chat.state.unread == 1 }
        val row = to.chat.state.messages.last()
        check(row.delivery == Delivery.Received && row.text == value && row.author.entry == from.group.place.entry)
        to.chat.markRead(row.id)
        check(to.chat.state.unread == 0)
    }

    private suspend fun file(from: Conversation, to: Conversation, name: String, size: Int) {
        // Synthetic picker input, real encryption, queue, catalog, tickets, ranges and receipts.
        randomBytes(size).using { data ->
            val source = AttachmentSource { id, audience, place, lease ->
                val info = AttachmentInfo(audience, id, place.room, place.entry, name, "application/octet-stream",
                    size.toLong(), "0".repeat(96), false)
                randomBytes().using { lease.register(AttachmentDescriptor(info, it, null), incoming = false) }
                AttachmentCrypto.encrypt(info, lease, data.inputStream()) {}
            }
            val info = deliver(from, to, source, name, size.toLong())
            to.files.read(info) { lease ->
                val digest = MessageDigest.getInstance("SHA-384")
                AttachmentCrypto.decrypt(info, lease, consume = { digest.update(it) })
                check(digest.digest().contentEquals(sha384(data)))
            }
        }
    }

    private suspend fun deliver(from: Conversation, to: Conversation, source: AttachmentSource,
                                name: String, size: Long): AttachmentInfo {
        check(to.chat.state.unread == 0)
        from.files.send(listOf(source), from.files.selection())
        until("file descriptor") { to.chat.state.unread == 1 }
        val row = to.chat.state.messages.last()
        val info = checkNotNull(row.attachment)
        check(info.name == name && info.size == size && info.sender == from.group.place.entry)
        to.chat.markRead(row.id)
        until("file delivery") {
            val received = to.panel.items[info.id]
            received?.error?.let { error(it) }
            received?.cached == true && !received.pendingReceipt && !from.panel.senderBusy &&
                from.panel.items[info.id]?.remote == FileState.delivered
        }
        val sent = from.panel.items.getValue(info.id)
        check(sent.info == info && sent.delivery == DeliveryCount(0, 1, 0))
        check(to.files.ensureDownloaded(info))
        return info
    }

    private suspend fun photo(from: Conversation, to: Conversation, dir: File) {
        val source = withContext(Dispatchers.IO) {
            val original = File(dir, "潮汐.jpg")
            val length = context.assets.open("artwork/ChirpTidePanorama.jpg").use { input ->
                original.outputStream().use { output -> input.copyTo(output) }
            }
            FixtureDocument(original).apply {
                size = length
                mime = "image/jpeg"
            }
        }
        val uri = Uri.parse("content://fixture.test/photos/tide")
        val selection = source.resolver.reviewAttachments(listOf(uri)).single()
        val info = deliver(from, to, source.resolver.attachment(selection), source.name, checkNotNull(source.size))
        check(info.isImage && info.hasThumbnail)
        for (thumbnail in listOf(true, false)) {
            val bitmap = to.files.image(info, thumbnail)
            try {
                check(if (thumbnail) bitmap.width in 16..256 else bitmap.width == 2048)
                check(kotlin.math.abs(bitmap.height * 3 - bitmap.width) <= 3)
            } finally { bitmap.recycle() }
        }
        // Save the original, including its original resolution, independently of both previews.
        val out = FixtureDocument(File(dir, "received.jpg"))
        to.files.export(out.resolver, info, Uri.parse("content://fixture.test/exports/tide"))
        withContext(Dispatchers.IO) { check(out.file.readBytes().contentEquals(source.file.readBytes())) }
    }
}
