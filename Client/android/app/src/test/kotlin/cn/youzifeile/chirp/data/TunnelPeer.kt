package cn.youzifeile.chirp.data

import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.internal.concurrent.TaskRunner
import okhttp3.internal.http2.Header
import okhttp3.internal.http2.Http2Connection
import okhttp3.internal.http2.Http2Stream
import okio.Buffer
import okio.Pipe
import okio.buffer
import org.junit.Assert.*

// Independent of the client constant and encoder. Both ends use the real HTTP/2 codec.
internal val profileWire = "a16770726f66696c657663686972702d726f6f6d2d73656375726974792d7631".hexToByteArray()
internal val cborHeader = Header("content-type", "application/cbor")

internal class TestSocket(val inbound: Pipe, val outbound: Pipe) : TunnelSocket {
    override val source = inbound.source.buffer()
    override val sink = outbound.sink.buffer()
    @Volatile override var isOpen = true
        private set
    override fun cancel() {
        isOpen = false
        inbound.cancel()
        outbound.cancel()
    }
}

internal class TunnelPeer : Closeable {
    val client = TestSocket(Pipe(65536), Pipe(65536))
    val streams = LinkedBlockingQueue<Http2Stream>()
    val server = Http2Connection.Builder(false, TaskRunner.INSTANCE)
        .socket(TestSocket(client.outbound, client.inbound), "test")
        .listener(object : Http2Connection.Listener() {
            override fun onStream(stream: Http2Stream) { streams.add(stream) }
        }).build().apply { start() }

    suspend fun connect(trace: RequestTrace? = null) = TunnelHttp2.connect(client, fixture.authority, trace)
    fun next() = checkNotNull(streams.poll(3, TimeUnit.SECONDS)) { "Missing HTTP/2 request" }

    fun declaration(): Http2Stream {
        val stream = next()
        val h = stream.takeHeaders(callerIsIdle = true)
        assertEquals(6, h.size)
        assertEquals("POST", h[":method"])
        assertEquals("https", h[":scheme"])
        assertEquals(fixture.authority, h[":authority"])
        assertEquals("/session/profile", h[":path"])
        assertEquals(listOf("application/cbor"), h.values("content-type"))
        assertEquals("32", h["content-length"])
        stream.readTimeout().timeout(3, TimeUnit.SECONDS)
        assertArrayEquals(profileWire, stream.source.buffer().readByteArray())
        return stream
    }

    override fun close() {
        client.cancel()
        runCatching { server.close() }
    }
}

internal fun Http2Stream.answer(code: Int, body: ByteArray, headers: List<Header> = listOf(cborHeader), finish: Boolean = true) {
    writeHeaders(listOf(Header(":status", code.toString())) + headers, false, false)
    sink.write(Buffer().write(body), body.size.toLong())
    if (finish) sink.close() else sink.flush()
}
