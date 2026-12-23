package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import okhttp3.OkHttpClient

private fun now() = System.nanoTime() / 1_000_000
private val root = File(checkNotNull(System.getenv("CHIRP_TEST_TRIO")))
private suspend fun await(timeout: Long = 15_000, done: () -> Boolean) = withTimeout(timeout) {
    while (!done()) delay(15)
}
private fun put(name: String, text: String = "") = put(name, text.toByteArray())
private fun put(name: String, data: ByteArray) {
    val tmp = File(root, "$name.tmp")
    tmp.writeBytes(data)
    Files.move(tmp.toPath(), File(root, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
}
private suspend fun get(name: String): File {
    val file = File(root, name)
    await(90_000) { file.exists() }
    return file
}
private suspend fun sync(stage: String) {
    put("$stage-android")
    get("$stage-apple")
    get("$stage-windows")
}

fun main() = runBlocking {
    val site = Site.parse(get("invite").readText())
    val cert = get("anchor.der").inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("fixture", cert)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        .trustManagers.single() as X509TrustManager
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val http = ChirpHttp(OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust))
    val rotations = System.getenv("CHIRP_TRIO_ROTATIONS").toInt()
    try {
        http.connect(site, 0).use { api ->
            val password = generateRecoveryPassword()
            Enrollment.register(api.core, "Bamboo", password).use { form ->
                try { form.readBack(api.core, checkNotNull(form.backup).copyOf(), password) } finally { password.fill(0) }
                val device = form.device
                val receipt = api.application(device, submit = true)
                check(receipt.state == "pending")
                put("request-android", receipt.id + " " + receipt.fingerprint)
                get("approved-android")
                val login = api.login(device, clockCheck = {})
                device.application = null
                sync("signed")
                val pins = Pins(Memory()).also { it.remember(site, api.generation) }
                val account = ActiveAccount(api, device, login, pins, ::now) { _, _ -> error("unexpected denial") }
                account.load()
                val monitor = account.monitor(this) { throw it }
                try {
                    val entries = listOf("apple", "windows").associateWith { get("entry-$it").readText() }
                    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                    val place = api.reserve(api.preflight("friends", ""))
                    val group = GroupSession(api, place, device, account.trust(), ::now, this, dispatcher)
                    account.roomDevices = group::protectedDevices
                    account.trustChanged = group::updateTrust
                    val inbox = mutableMapOf<String, String>()
                    group.localAudio = { RoomAudioStatus(true, true) }
                    group.failed = { throw it }
                    group.received = { peer, file, data -> check(!file); inbox[peer.entry] = data.textUtf8() }
                    group.start()
                    put("entry-android", place.entry)
                    await { group.permitted && group.activeMembers.size == 3 && group.security.level == SecurityLevel.Limited }
                    sync("active")
                    println("PASS Android three admissions with unverified peers")
                    NativeVoice(group.core).use { voice ->
                        voice.intent(true, true)
                        val rx = mutableMapOf<String, Long>()
                        val receivers = entries.map { (name, entry) -> voice.bind(entry, null) { rx[name] = it } }
                        try {
                            suspend fun exchange(stage: String) {
                                group.send(checkNotNull(group.audience), "hello-$stage-android".utf8())
                                await { entries.all { (name, id) -> inbox[id] == "hello-$stage-$name" } }
                                val opus = byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte())
                                var handle = 0L
                                voice.bind(place.entry, checkNotNull(group.active)) { handle = it }.use {
                                    put("voice-$stage-android", checkNotNull(FrameProbe.apply(handle, true, opus)))
                                    for ((name, binding) in rx) {
                                        val packet = get("voice-$stage-$name").readBytes()
                                        check(FrameProbe.apply(binding, false, packet).contentEquals(opus))
                                        check(FrameProbe.apply(binding, false, packet) == null)
                                    }
                                    sync("done-$stage")
                                }
                                println("PASS Android chat, voice, replay $stage")
                            }
                            suspend fun accept(name: String, pair: String) {
                                val target = checkNotNull(group.verification(entries.getValue(name)))
                                val id = get("$pair-invite").readText()
                                await { account.snapshot().lobby.incoming(target)?.id == id }
                                val request = checkNotNull(account.snapshot().lobby.incoming(target))
                                DevicePairing.joinFriend(account, group, target, request, ::now).use { ceremony ->
                                    val shown = ceremony.compare()
                                    val pipe = get("$pair-compare")
                                    val expected = shown.toByteArray()
                                    check(expected.size == 14)
                                    // The writer waits for our acknowledgement before closing.
                                    val received = withContext(Dispatchers.IO) {
                                        pipe.inputStream().use { it.readNBytes(expected.size) }
                                    }
                                    check(received.contentEquals(expected))
                                    put("$pair-match")
                                    ceremony.confirmFriend(shown, account.snapshot().verificationLabel(target.peer))
                                }
                            }
                            exchange("initial")
                            sync("aw")
                            accept("apple", "ak")
                            sync("ak")
                            accept("windows", "wk")
                            await { group.security.level == SecurityLevel.Verified && group.security.done == 3 }
                            sync("verified")
                            println("PASS Android all three comparisons")
                            exchange("trusted")
                            var round = group.active
                            var interruptions = 0
                            group.changed = {
                                if (!group.permitted || group.security.level != SecurityLevel.Verified) interruptions++
                            }
                            for (n in 1..rotations) {
                                await(85_000) { group.active != round && group.permitted }
                                round = group.active
                                sync("switched-$n")
                                check(interruptions == 0 && group.security.done == 3)
                                exchange(n.toString())
                            }
                            group.changed = {}
                            sync("finish")
                        } finally { receivers.forEach { it.close() } }
                    }
                    group.withdraw()
                    put("closed-android")
                } finally {
                    monitor.cancelAndJoin()
                    account.retire(retainDevice = true)
                }
            }
        }
    } finally {
        http.outer.dispatcher.executorService.shutdown()
        http.outer.connectionPool.evictAll()
    }
}
