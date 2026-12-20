package cn.youzifeile.chirp.data

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.internal.concurrent.TaskRunner
import okhttp3.internal.connection.BufferedSocket
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.Header
import okhttp3.internal.http2.Http2Connection
import okhttp3.internal.http2.Http2Stream
import okhttp3.internal.http2.Settings
import okio.Buffer
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.Pipe
import okio.Sink
import okio.Timeout
import okio.buffer

internal fun BufferedSource.limited(max: Int): ByteArray {
    verify(!request(max + 1L))
    return readByteArray()
}

internal suspend fun <T> OkHttpClient.fetch(request: Request, read: (Response) -> T): T =
    suspendCancellableCoroutine { result ->
        val call = newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = result.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                val value = try { response.use(read) }
                    catch (e: Exception) { result.resumeWithException(e); return }
                result.resume(value)
            }
        })
    }

// OkHttp translates Thread.interrupt() into InterruptedIOException. Restore the
// caller's cancellation so cancelling one long poll cannot fail a sibling stream.
private suspend fun <T> streamIO(block: () -> T): T {
    try { return runInterruptible(Dispatchers.IO, block) }
    catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    }
}

internal fun interface RequestTrace {
    /** No request bodies, headers, URLs, peer IDs or response text enter the observer. */
    fun begin(operation: String): ((Throwable?, Int?) -> Unit)?
}

private inline fun <T> RequestTrace?.traced(operation: String, block: () -> T): T {
    val finish = try { this?.begin(operation) } catch (_: Exception) { null } ?: return block()
    var failure: Throwable? = null
    var status: Int? = null
    try {
        val result = block()
        if (result is Reply) {
            status = result.status
            if (status != 200 && status != 428) failure = result.failure()
        }
        return result
    } catch (t: Throwable) {
        failure = t
        throw t
    } finally {
        // Observability must never change a successful state transition into a retry.
        try { finish(failure, status) } catch (_: Exception) { }
    }
}

internal class ChirpHttp(
    builder: OkHttpClient.Builder = OkHttpClient.Builder(),
    private val trace: RequestTrace? = null,
) {
    // No automatic retries, cookies, redirects, proxy credentials or shared response cache.
    val outer = builder.followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS).pingInterval(15, TimeUnit.SECONDS).build()

    suspend fun connect(site: Site, floor: Long): Tunnel = trace.traced("/v6/tunnel") {
        val core = NativeCore(site)
        val transport = TlsSocket(core)
        var session: TunnelHttp2? = null
        try {
            withTimeoutOrNull(30_000) {
                val query = Request.Builder().url(site.origin + "/.well-known/chirp/v6").build()
                val discovery = outer.fetch(query) { response ->
                    verify(response.code == 200 && response.request.url == query.url &&
                        response.header("Content-Type")?.substringBefore(';') == "application/cbor" &&
                        response.body.contentLength() <= Cbor.LIMIT, "DISCOVERY_FAILED")
                    Cbor.decode(response.body.source().limited(Cbor.LIMIT)).obj()
                }
                val generation = withContext(Dispatchers.Default) {
                    core.call(Op.TLS_START, site.pin.unhex(48), discovery.bin("root"), discovery.bin("root_der"),
                        discovery.bin("delegation"), discovery.bin("manifest"), floor.be()).readLong()
                }
                verify(generation > 0 && generation >= floor, "AUTHORIZATION_STALE")
                withTimeout(15_000) { transport.connect(outer) }
                val expiry = withContext(Dispatchers.IO) { core.call(Op.TLS_ONLINE_EXPIRY).readLong() }
                val ready = TunnelHttp2.connect(transport, site.authority, trace)
                session = ready
                currentCoroutineContext().ensureActive()
                verify(ready.isOpen, "TUNNEL_CLOSED")
                Tunnel(core, outer, generation, expiry, ready)
            } ?: invalid("CLIENT_NETWORK_TIMEOUT")
        } catch (e: Throwable) {
            // Cancellation can also win while returning from the dial timeout.
            try { session?.close() ?: transport.cancel() } finally { core.close() }
            throw e
        }
    }
}

/** A single ordered TLS byte stream. The pipe is bounded and never backed by an IP socket. */
private class TlsSocket(private val core: NativeCore) : WebSocketListener(), TunnelSocket {
    private val incoming = Pipe(1024L * 1024)
    private val opened = CompletableDeferred<Unit>()
    private val socket = AtomicReference<WebSocket?>()
    private val tls = Any()
    private val stopped = AtomicBoolean()
    override val isOpen get() = !stopped.get()
    override val source = incoming.source.buffer()
    override val sink = object : Sink {
        override fun timeout() = Timeout.NONE
        override fun flush() = Unit
        override fun close() = cancel()
        override fun write(source: Buffer, byteCount: Long) {
            var n = byteCount
            while (n > 0) {
                val bytes = source.readByteArray(minOf(n, 48L * 1024))
                try { synchronized(tls) { send(core.call(Op.TLS_SEND, bytes)) } }
                finally { bytes.fill(0) }
                n -= bytes.size
            }
        }
    }.buffer()

    suspend fun connect(client: OkHttpClient) {
        val request = Request.Builder().url("wss://" + core.site.authority + "/v6/tunnel").build()
        val webSocket = client.newWebSocket(request, this)
        socket.compareAndSet(null, webSocket)
        if (stopped.get()) {
            socket.compareAndSet(webSocket, null)
            webSocket.cancel()
        }
        opened.await()
    }

    private fun send(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val target = socket.get() ?: throw IOException()
        verify(bytes.size <= 256 * 1024 && target.queueSize() < 4L * 1024 * 1024 &&
            target.send(bytes.toByteString()), "TUNNEL_CLOSED")
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        socket.compareAndSet(null, webSocket)
        if (socket.get() !== webSocket || stopped.get()) { webSocket.cancel(); return }
        try { synchronized(tls) { send(core.call(Op.TLS_DRAIN)) } }
        catch (e: Exception) { stop(e) }
    }
    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        try {
            verify(bytes.size in 1..256 * 1024 && webSocket === socket.get())
            val plain = synchronized(tls) {
                val output = core.call(Op.TLS_FEED, bytes.toByteArray())
                send(core.call(Op.TLS_DRAIN))
                if (!opened.isCompleted) {
                    try {
                        val binding = core.call(Op.TLS_BINDING)
                        verify(binding.size == 48)
                        binding.fill(0)
                        opened.complete(Unit)
                    } catch (e: ChirpException) {
                        if (e.code != "NATIVE_REJECTED" || output.isNotEmpty()) throw e
                    }
                }
                output
            }
            // Do not block the writer while the H2 reader applies back pressure.
            if (plain.isNotEmpty()) try {
                incoming.sink.write(Buffer().write(plain), plain.size.toLong())
            } finally { plain.fill(0) }
        } catch (e: Exception) { stop(e) }
    }

    override fun onMessage(webSocket: WebSocket, text: String) = stop(ChirpException("INVALID_RESPONSE"))
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = stop(t)
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = cancel()
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = cancel()
    override fun cancel() = stop(null)
    private fun stop(error: Throwable?) {
        if (stopped.getAndSet(true)) return
        socket.getAndSet(null)?.cancel()
        incoming.cancel()
        // Keep handshake failures distinct from an interrupted socket. Never
        // pass exception messages or arbitrary WebSocket response text to UI.
        val reason = if (error is Exception && !error.interruption) error.clientFailure().code else "TUNNEL_CLOSED"
        opened.completeExceptionally(ChirpException(reason))
    }
}

internal data class Reply(val status: Int, val body: Any?) {
    fun checked(): Any? {
        if (status != 200) throw failure()
        return body
    }
    // Only the pairs emitted by the V6 gateway have meaning on the wire. In particular,
    // a server string must never look like a local unlock, missing receipt or recovery decision.
    fun failure(): ChirpException {
        val code = body as? String
        val known = when (status) {
            400 -> code == "INVALID" || code == "RESERVED_NICKNAME"
            403 -> code == "DENIED"
            404 -> code == "NOT_FOUND"
            409 -> code == "CONFLICT" || code == "LOGIN_EXPIRED" || code == "ROOM_FULL" || code == "SAS_PEER_BUSY" ||
                code == "PROFILE_REQUIRED" || code == "PROFILE_MISMATCH"
            413 -> code == "ATTACHMENT_QUOTA" || code == "DIRECTORY_LIMIT"
            429 -> code == "BUSY"
            500 -> code == "INTERNAL"
            503 -> code == "BUSY" || code == "MAINTENANCE"
            else -> false
        }
        return ChirpException(if (known && code != null) code else "CLIENT_HTTP_FAILURE", status)
    }
}

/** Private to one POST. Acquiring a stream slot does not mean a confirmation was sent. */
internal class RequestWritten(
    private val path: String, private val body: ByteArray, private val notify: () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestWritten>
    fun submitted(operation: String, wire: ByteArray) {
        if (operation == path && body.contentEquals(wire)) notify()
    }
}

internal interface Gateway : TunnelRequests {
    val site: Site
    val core: NativeCore
    val generation: Long
    val onlineExpiry: Long
    val outer: OkHttpClient
}

internal interface TunnelRequests {
    val isOpen: Boolean
    suspend fun statusTargets(own: DeviceRef): List<StatusAccount>
    suspend fun request(path: String, wire: ByteArray, intent: String? = null): Reply
    suspend fun post(path: String, body: Fields = emptyMap()): Any? {
        val wire = Cbor.encode(body)
        return try { request(path, wire).checked() } finally { wire.fill(0) }
    }
    suspend fun events(path: String, body: Fields = emptyMap(), receive: suspend (Fields) -> Unit): Nothing
    suspend fun signal(room: String, entry: String, offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>,
                       receive: (ByteArray) -> Unit)
}

internal interface TunnelSocket : BufferedSocket {
    val isOpen: Boolean
}

internal class Tunnel(
    override val core: NativeCore,
    override val outer: OkHttpClient,
    override val generation: Long,
    override val onlineExpiry: Long,
    private val session: TunnelHttp2,
) : Gateway, TunnelRequests by session, Closeable {
    override val site get() = core.site

    override fun close() {
        try { session.close() } finally { core.close() }
    }
}

/**
 * The pinned OkHttp codec handles HPACK, framing, cancellation and connection/stream windows.
 * Keep its internal-package API confined here. An ordinary OkHttp call would open another TLS
 * connection and lose the exporter and login. No inner authority or path is ever dialled.
 */
internal class TunnelHttp2 private constructor(
    private val socket: TunnelSocket,
    private val authority: String,
    private val trace: RequestTrace?,
) : TunnelRequests, Closeable {
    companion object {
        private const val DIRECTORY_TIMEOUT_MS = 12_000L

        // No reference usable for application requests escapes before END_STREAM.
        suspend fun connect(socket: TunnelSocket, authority: String, trace: RequestTrace?): TunnelHttp2 {
            val session = TunnelHttp2(socket, authority, trace)
            try {
                trace.traced("/session/profile") {
                    withTimeoutOrNull(10_000) {
                        streamIO {
                            session.h2.start()
                            session.declareProfile()
                        }
                    } ?: invalid("CLIENT_NETWORK_TIMEOUT")
                }
                currentCoroutineContext().ensureActive()
                verify(session.isOpen, "TUNNEL_CLOSED")
                return session
            } catch (e: Throwable) {
                session.close()
                throw e
            }
        }
    }

    override val isOpen get() = socket.isOpen
    private val slots = Semaphore(32)
    private val h2 = Http2Connection.Builder(true, TaskRunner.INSTANCE).socket(socket, "chirp").build().apply {
        okHttpSettings[Settings.ENABLE_PUSH] = 0
        okHttpSettings[Settings.INITIAL_WINDOW_SIZE] = 512 * 1024
        okHttpSettings[Settings.MAX_HEADER_LIST_SIZE] = 16384
    }

    private fun open(path: String, headers: List<Header>): Http2Stream {
        verify(isOpen && path.matches(Regex("/[a-z/-]+")), "TUNNEL_CLOSED")
        return h2.newStream(listOf(Header(":method", "POST"), Header(":scheme", "https"),
            Header(":authority", authority), Header(":path", path)) + headers, true)
            .apply {
                readTimeout().timeout(30, TimeUnit.SECONDS)
                writeTimeout().timeout(15, TimeUnit.SECONDS)
            }
    }
    private fun Http2Stream.status(expected: String): Int {
        val h = takeHeaders(callerIsIdle = true)
        val code = h.values(":status").singleOrNull()?.toIntOrNull() ?: invalid()
        verify(code in 200..599)
        if (h.values("content-type").singleOrNull() != expected) {
            if (code != 200) throw ChirpException("CLIENT_HTTP_FAILURE", code)
            invalid()
        }
        return code
    }
    private fun Http2Stream.submit(wire: ByteArray) {
        sink.buffer().use { it.write(wire) }
    }
    private fun cborHeaders(size: Int, intent: String?) = buildList {
        add(Header("content-type", "application/cbor"))
        add(Header("content-length", size.toString()))
        if (intent != null) {
            verify(entryIDPattern.matches(intent))
            add(Header("chirp-intent", intent))
        }
    }

    private fun declareProfile(): Reply {
        val wire = Cbor.encode(fields("profile" to APPLICATION_PROFILE))
        check(wire.size == 32)
        val stream = open("/session/profile", cborHeaders(wire.size, null))
        try {
            stream.submit(wire)
            val headers = stream.takeHeaders(callerIsIdle = true)
            val status = headers.values(":status").singleOrNull()
                ?.takeIf { it.matches(Regex("[1-5][0-9]{2}")) }?.toInt() ?: invalid("PROFILE_MISMATCH")
            val cbor = headers.values("content-type").singleOrNull() == "application/cbor"
            fun mismatch(): Nothing = throw ChirpException("PROFILE_MISMATCH", status)
            when (status) {
                200 -> if (!cbor) mismatch()
                408 -> throw ChirpException("CLIENT_NETWORK_TIMEOUT", status)
                429 -> throw ChirpException("CLIENT_RATE_LIMITED", status)
                501 -> mismatch()
                in 500..599 -> {
                    // Only accept known status/code pairs. A proxy may return HTML.
                    val code = if (cbor) stream.source.buffer().use {
                        if (it.request(33)) null else try { Cbor.decode(it.readByteArray()) }
                        catch (_: ChirpException) { null }
                    } else null
                    throw Reply(status, code).failure()
                }
                else -> mismatch() // Includes old gateways returning 403 or 404 before login.
            }
            val lengths = headers.values("content-length")
            if (lengths.isNotEmpty() && lengths.singleOrNull() != wire.size.toString()) mismatch()
            stream.source.buffer().use { input ->
                // A matching prefix is insufficient. Bound the read and wait for a clean EOF.
                if (input.request(wire.size + 1L) || !input.readByteArray().contentEquals(wire) ||
                    stream.peekTrailers()?.size != 0) mismatch()
            }
            return Reply(status, null)
        } finally { stream.closeLater(ErrorCode.CANCEL) }
    }

    override suspend fun request(path: String, wire: ByteArray, intent: String?): Reply = withTimeoutOrNull(30_000) {
        trace.traced(path) { exchange(path, wire, intent) }
    } ?: invalid("CLIENT_NETWORK_TIMEOUT")

    private suspend fun exchange(path: String, wire: ByteArray, intent: String?): Reply = slots.withPermit {
        val receipt = currentCoroutineContext()[RequestWritten]
        streamIO {
            verify(wire.size in 1..Cbor.LIMIT)
            val stream = open(path, cborHeaders(wire.size, intent))
            try {
                stream.submit(wire)
                receipt?.submitted(path, wire)
                val status = stream.status("application/cbor")
                val body = stream.source.buffer().use { it.limited(Cbor.LIMIT) }
                try { Reply(status, Cbor.decode(body)) } finally { body.fill(0) }
            } finally { stream.closeLater(ErrorCode.CANCEL) }
        }
    }

    override suspend fun statusTargets(own: DeviceRef): List<StatusAccount> = trace.traced("/status/targets") {
        // Queueing, upload, headers, every item and the final END_STREAM share one deadline.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DIRECTORY_TIMEOUT_MS)
        withTimeoutOrNull(DIRECTORY_TIMEOUT_MS) {
            slots.withPermit {
                val context = currentCoroutineContext()
                fun checkActive() {
                    context.ensureActive()
                    verify(System.nanoTime() - deadline < 0, "CLIENT_NETWORK_TIMEOUT")
                }
                streamIO {
                    checkActive()
                    val wire = Cbor.encode(fields())
                    val stream = open("/status/targets", cborHeaders(wire.size, null))
                    try {
                        stream.readTimeout().deadlineNanoTime(deadline)
                        stream.writeTimeout().deadlineNanoTime(deadline)
                        stream.submit(wire)
                        stream.directory(own, ::checkActive)
                    } finally { stream.closeLater(ErrorCode.CANCEL) }
                }
            }
        } ?: invalid("CLIENT_NETWORK_TIMEOUT")
    }

    private fun Http2Stream.directory(own: DeviceRef, checkActive: () -> Unit): List<StatusAccount> {
        val headers = takeHeaders(callerIsIdle = true)
        val status = headers.values(":status").singleOrNull()
            ?.takeIf { it.matches(Regex("[2-5][0-9]{2}")) }?.toInt() ?: invalid("DIRECTORY_INVALID")
        val type = headers.values("content-type").singleOrNull()
        return source.buffer().use { input ->
            if (status != 200) {
                val code = if (type == "application/cbor") Cbor.decode(input.limited(Cbor.LIMIT)).str() else null
                throw Reply(status, code).failure()
            }
            verify(type == "application/cbor-seq", "DIRECTORY_INVALID")
            val lengths = headers.values("content-length")
            val length = if (lengths.isEmpty()) null else {
                val digits = lengths.singleOrNull() ?: invalid("DIRECTORY_INVALID")
                verify(digits.matches(Regex("[0-9]+")), "DIRECTORY_INVALID")
                digits.toLongOrNull() ?: invalid("DIRECTORY_LIMIT")
            }
            verify(length == null || length <= DIRECTORY_BYTES, "DIRECTORY_LIMIT")
            val targets = readDirectory(input.inputStream(), own, length, checkActive)
            verify(peekTrailers()?.size == 0, "DIRECTORY_INVALID")
            targets
        }
    }

    override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
        trace.traced(path) { readEvents(path, body, receive) }

    private suspend fun readEvents(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing =
        slots.withPermit {
            withContext(Dispatchers.IO) {
                val wire = Cbor.encode(body)
                val stream = open(path, cborHeaders(wire.size, null))
                try {
                    streamIO {
                        stream.submit(wire)
                        verify(stream.status("application/cbor-seq") == 200)
                    }
                    if (path != "/events") stream.readTimeout().clearTimeout()
                    stream.consumeEvents(receive)
                } finally { stream.closeLater(ErrorCode.CANCEL) }
            }
        }

    private suspend fun Http2Stream.consumeEvents(receive: suspend (Fields) -> Unit): Nothing {
        val input = source.buffer().inputStream()
        while (true) {
            currentCoroutineContext().ensureActive()
            receive(streamIO { Cbor.read(input).obj() })
        }
    }

    override suspend fun signal(room: String, entry: String, offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>,
                                receive: (ByteArray) -> Unit) = trace.traced("/room/signal") {
        exchangeSignal(room, entry, offer, outgoing, receive)
    }

    private suspend fun exchangeSignal(room: String, entry: String, offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>,
                                       receive: (ByteArray) -> Unit) {
        verify(roomIDPattern.matches(room) && entryIDPattern.matches(entry) && (offer == null || offer.size in 1..262144))
        val type = "application/vnd.chirp.signal"
        slots.withPermit {
            withContext(Dispatchers.IO) {
                val stream = open("/room/signal", listOf(Header("content-type", type),
                    Header("chirp-room", room), Header("chirp-entry", entry)))
                val writer = stream.sink.buffer()
                val reader = stream.source.buffer()
                try {
                    streamIO {
                        writer.writeInt(offer?.size ?: 0)
                        if (offer != null) writer.write(offer)
                        writer.flush()
                        verify(stream.status(type) == 200)
                    }
                    coroutineScope {
                        val sending = launch {
                            for (packet in outgoing) streamIO {
                                verify(packet.size in 1..262144)
                                writer.writeInt(packet.size).write(packet).flush()
                            }
                            stream.closeLater(ErrorCode.CANCEL)
                        }
                        try {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val packet = streamIO {
                                    val n = reader.readInt()
                                    verify(n in 1..262144)
                                    reader.readByteArray(n.toLong())
                                }
                                receive(packet)
                            }
                        } finally {
                            stream.closeLater(ErrorCode.CANCEL)
                            sending.cancel()
                        }
                    }
                } finally { stream.closeLater(ErrorCode.CANCEL) }
            }
        }
    }

    override fun close() {
        socket.cancel()
        runCatching { h2.close() }
    }
}
