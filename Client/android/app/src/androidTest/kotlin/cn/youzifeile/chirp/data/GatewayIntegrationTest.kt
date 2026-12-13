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

    @Test fun twoAccountsOnLocalGateway() {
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
        require(!(frames || telecom) || media)
        require(!(peerExit || rotation) || frames)
        if (media) requireNoCapturePermission(context)
        val http = localClient(decode("chirpCert"))
        try {
            runBlocking {
                withTimeout(if (rotation) 270_000L else 180_000L) {
                    val clock = localClock(http, site)
                    account(http, site, clock, "Nimbus", null) { alice ->
                        val admin = Administration(alice.api, SystemClock::elapsedRealtime)
                        admin.confirm(admin.prepare(AdminAction.Registration(true)))
                        check(admin.read().open)
                        account(http, site, clock, "Cumulus", admin) { bob ->
                            report("accounts")
                            profile(alice, bob)
                            report("profile")
                            // RoomMedia and the ordered group actor must share the main dispatcher.
                            if (media) withContext(Dispatchers.Main.immediate) {
                                room(alice, bob, MediaTest(frames, rotation, peerExit))
                            } else room(alice, bob)
                            if (telecom) verifyGatewayTelecom(context, alice, ::report)
                            // The issuer signs out during this last step, after both peers leave the room.
                            verifyGatewayDevicePairing(http, clock, bob, Friend(alice.device.ref, alice.name))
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
            listOf(NetworkTimeSample(utc + 500, before + rtt / 2, rtt))
        }
        clock.check(manual = false) {}
        check(clock.read().ready) { "Check emulator time against the local fixture" }
        return clock
    }

    internal class User(val api: Gateway, val device: LocalDevice, val name: String) {
        val pins = Pins(GatewayRecords())
        val authority = Authority(api, pins, SystemClock::elapsedRealtime)
        val sync = FriendSync(api, device, pins)
        suspend fun trust(friends: FriendList = FriendList()) =
            RoomTrust(api.site, authority.refresh(device.ref), friends, SystemClock::elapsedRealtime)

        suspend fun refreshTrust(group: GroupSession) {
            if (group.stopped) return
            var friends: FriendList? = null
            sync.refresh { friends = it }
            val current = trust(checkNotNull(friends))
            if (!group.stopped) group.updateTrust(current)
        }

        suspend fun save(other: User, group: GroupSession) {
            var list = FriendList()
            sync.update(edit = { it.adding(Friend(other.device.ref, other.name)) }) { list = it }
            sync.refresh { check(it == list && it.known(other.device.ref) != null) }
            group.updateTrust(trust(list))
        }
    }

    private suspend fun account(
        http: ChirpHttp, site: Site, clock: NetworkClock, name: String, admin: Administration?,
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
                    if (admin == null) {
                        // Only this synthetic public receipt crosses back to the gateway's stdin.
                        report("bootstrap " + receipt.id + " " + receipt.fingerprint)
                        withTimeout(20_000) {
                            while (api.application(device, submit = false).state == "pending") delay(200)
                        }
                    } else {
                        admin.confirm(admin.prepare(AdminAction.Decision(receipt, true)))
                    }
                    val login = api.login(device, clockCheck = { check(clock.read().ready) })
                    login.continuity.fill(0)
                    check(login.admin == (admin == null) && login.name == name)
                    device.application = null
                    val user = User(api, device, name)
                    user.pins.remember(site, api.generation)
                    user.sync.refresh { check(it.entries.isEmpty()) }
                    check(api.lobby(device.account).rooms.any { it.id == "friends" })
                    run(user)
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

    private suspend fun room(alice: User, bob: User, media: MediaTest? = null) = coroutineScope {
        // Both independent state machines share one event loop.
        val actor = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        suspend fun reserve(user: User): GroupSession {
            val trust = user.trust()
            val admission = user.api.reserve(user.api.preflight("friends", ""))
            return GroupSession(user.api, admission, user.device, trust, SystemClock::elapsedRealtime, this, actor)
                .apply { failed = { failure = it } }
        }
        reserve(alice).use { a ->
            a.start()
            until("initial permit") { a.permitted }
            val solo = checkNotNull(a.audience)
            reserve(bob).use { b ->
                b.start()
                until("waiting room") { a.targets.isNotEmpty() && b.targets.isNotEmpty() }
                check(a.permitted && a.audience == solo && !b.permitted && b.audience == null)
                verifyFriends(alice, a, bob, b)
                until("joint permit") {
                    a.permitted && b.permitted && a.activeMembers.size == 2 && b.active == a.active
                }
                check(a.audience != solo && a.audience == b.audience)
                report("paired")
                if (media != null) {
                    // Like ActiveAccount, keep both real directory authorizations fresh during the wait.
                    val renewal = if (media.rotation) launch {
                        while (isActive) {
                            delay(18_000)
                            alice.refreshTrust(a)
                            bob.refreshTrust(b)
                        }
                    } else null
                    try {
                        withLocalLiveKit(context, a, b, checkGroups = { failure?.let { throw it } },
                            onFrames = if (media.frames) ({ report("livekit-frames") }) else null,
                            onRotation = if (media.rotation) ({ report("livekit-rotation") }) else null,
                            onPeerExit = if (media.peerExit) ({ report("livekit-peer-exit") }) else null) {
                            report("livekit-connected")
                            exchange(a, b, actor)
                        }
                    } finally {
                        renewal?.cancelAndJoin()
                    }
                    report("livekit-disconnected")
                } else exchange(a, b, actor)
                if (media?.peerExit == true) check(b.stopped && bob.api.leaveRoom(b.place) == ReleasedPlace.absent)
                else check(b.withdraw() == ReleasedPlace.admission)
            }
            until("withdrawal") { a.permitted && a.audience == solo }
            check(a.withdraw() == ReleasedPlace.admission)
            check(alice.api.leaveRoom(a.place) == ReleasedPlace.absent)
        }
        failure?.let { throw it }
    }

    private suspend fun verifyFriends(alice: User, a: GroupSession, bob: User, b: GroupSession) = coroutineScope {
        val at = a.targets.single()
        val bt = b.targets.single()
        check(at.peer == bob.device.ref && bt.peer == alice.device.ref)
        DevicePairing.friend(alice.api, alice.device, at.target, alice.authority, SystemClock::elapsedRealtime).use { offer ->
            val invitation = bob.api.lobby(bob.device.account).invitations.single()
            DevicePairing.friend(bob.api, bob.device, PeerTarget.from(invitation), bob.authority,
                SystemClock::elapsedRealtime).use { accept ->
                val first = async { offer.compare() }
                val code = accept.compare()
                check(first.await() == code)
                val result = async {
                    offer.confirm(code, { a.requireSave(at, offer.session) }, { error("Unexpected issuer") }, {})
                }
                val other = accept.confirm(code, { b.requireSave(bt, accept.session) }, { error("Unexpected issuer") }, {})
                check((result.await() as SasResult.Trusted).peer == bob.device.ref)
                check((other as SasResult.Trusted).peer == alice.device.ref)
                alice.save(bob, a)
                bob.save(alice, b)
                a.saved(at, offer.session)
                check(!b.permitted)
                b.saved(bt, accept.session)
            }
        }
    }

    private inner class Conversation(
        val group: GroupSession, cache: AttachmentCache, scope: CoroutineScope, actor: CoroutineDispatcher,
    ) : Closeable {
        val chat = RoomChat(group.author(group.activeMembers.single { it.entry == group.place.entry }), group.place.room) {}
        var panel = FilePanel()
        val files = RoomAttachments(cache, group, scope, chat, { AttachmentPolicy.Normal },
            { panel = it }, { failure = ChirpException(it) }, actor)

        init {
            group.received = { peer, file, data ->
                val author = group.author(peer)
                if (file) {
                    AttachmentDescriptor.open(data, checkNotNull(group.audience), group.place.room, peer.entry).use {
                        check(files.receive(it))
                        chat.receive(author, info = it.info)
                    }
                } else chat.receive(author, data.textUtf8())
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
