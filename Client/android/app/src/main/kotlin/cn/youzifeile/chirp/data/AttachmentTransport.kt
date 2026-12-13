package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.Admission
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ProtocolException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal val Exception.retryTransfer: Boolean get() = when (this) {
    is ChirpException -> code != "MAINTENANCE" && code != "ATTACHMENT_INVALID" &&
        (status in setOf(408, 429) || status >= 500 || code == "CLIENT_NETWORK_TIMEOUT")
    is ProtocolException, is SSLException, is CharacterCodingException, is FileNotFoundException -> false
    is IOException, is TimeoutCancellationException -> true
    else -> false
}

private const val CHUNK_TIMEOUT_MS = 30_000L
private const val ERROR_BODY_LIMIT = 4096
private const val LAST_RETRY_MS = 253402300799000L

/** Keep only a local code and a time. Neither the response text nor arbitrary server keys enter the UI or logs. */
internal class AttachmentHttpFailure(code: String, status: Int, val retryAtMillis: Long?, val waitMillis: Long) :
    ChirpException(code, status)

private fun retryDeadline(header: String?, now: Long): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val deadline = if (value.all { it in '0'..'9' }) {
        val seconds = value.toLongOrNull() ?: return null
        if (seconds > (LAST_RETRY_MS - now) / 1000) return null
        now + seconds * 1000
    } else try {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    } catch (_: DateTimeException) { return null }
    return deadline.takeIf { it > now && it <= LAST_RETRY_MS }
}

internal fun Response.attachmentFailure(now: Long = System.currentTimeMillis()): AttachmentHttpFailure {
    val deadline = if (code == 429 || code >= 500)
        retryDeadline(headers.values("Retry-After").singleOrNull(), now) else null
    val source = body.source()
    if (body.contentLength() > ERROR_BODY_LIMIT || source.request(ERROR_BODY_LIMIT + 1L))
        return AttachmentHttpFailure("ATTACHMENT_INVALID", code, deadline, deadline?.minus(now) ?: 0L)
    val text = source.readUtf8()
    // A pending download and a conflicting upload both use 409. An expired and a
    // cancelled transfer both use 410. Do not infer cancellation from a proxy error.
    val detail = if ((code == 409 || code == 410) && text.count { it == '{' || it == '[' } <= 32) try {
        val envelope = Json.parseToJsonElement(text) as? JsonObject
        val error = envelope?.get("error") as? JsonObject
        (error?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
    } catch (_: IllegalArgumentException) { null } else null
    val failure = when (code) {
        400, 416 -> "ATTACHMENT_INVALID"
        404 -> "ATTACHMENT_UNAVAILABLE"
        408 -> "UPLOAD_TIMEOUT"
        409 -> if (detail == "ATTACHMENT_PENDING") "ATTACHMENT_PENDING" else "ATTACHMENT_CONFLICT"
        410 -> when (detail) {
            "ATTACHMENT_CANCELLED", "ATTACHMENT_EXPIRED" -> detail
            else -> "ATTACHMENT_UNAVAILABLE"
        }
        413 -> "ATTACHMENT_QUOTA"
        429 -> "ATTACHMENT_BUSY"
        503 -> if (text == "MAINTENANCE\n") "MAINTENANCE" else "ATTACHMENT_TRANSFER_FAILED"
        else -> "ATTACHMENT_TRANSFER_FAILED"
    }
    return AttachmentHttpFailure(failure, code, deadline, deadline?.minus(now) ?: 0L)
}

/** Retry waits use a duration from receipt of the response. Only the display uses wall time. */
internal fun Exception.chunkRetryDelay(attempt: Int, remainingMillis: Long, jitter: Long = Random.nextLong(151)): Long? {
    if (attempt !in 0..2 || !retryTransfer) return null
    val serverDelay = (this as? AttachmentHttpFailure)?.waitMillis ?: 0L
    val wait = maxOf(serverDelay, 250L shl attempt, if (this is ChirpException && status == 429) 1000L else 0L) + jitter
    return wait.takeIf { it < remainingMillis }
}

internal fun Response.attachmentRange(start: Int, size: Int, total: Int): ByteArray {
    if (!isSuccessful) throw attachmentFailure()
    val end = start + size - 1
    verify(code == 206 && headers.values("Content-Range") == listOf("bytes $start-$end/$total") &&
        headers.values("Content-Type") == listOf("application/octet-stream") &&
        headers.values("Content-Length") == listOf(size.toString()) && body.contentLength() == size.toLong() &&
        header("Content-Encoding") == null, "ATTACHMENT_INTEGRITY")
    val source = body.source()
    verify(!source.request(size + 1L), "ATTACHMENT_INTEGRITY")
    return source.readByteArray().also { verify(it.size == size, "ATTACHMENT_INTEGRITY") }
}

/** Control stays on the logged-in tunnel. Each outer request consumes a distinct method- and range-bound ticket. */
internal class AttachmentTransport(
    private val api: Gateway, private val place: Admission, val bandwidth: AttachmentBandwidth = AttachmentBandwidth(),
) {
    private data class Ticket(val transfer: String, val token: String, val expires: Long) {
        companion object {
            fun parse(row: Fields) = Ticket(row.id("transfer_id"), row.text("token"), row.long("expires_at")).also {
                it.token.from64(48).fill(0)
                verify(it.expires in (nowSeconds() + 1)..253402300799, "ATTACHMENT_EXPIRED")
            }
        }
    }
    private val first = ConcurrentHashMap<String, Pair<Int, Ticket>>()
    private suspend fun file(operation: String, id: String, data: Fields = emptyMap()): Fields {
        verify(fileIDPattern.matches(id), "ATTACHMENT_INVALID")
        return api.post("/files/$operation", place.fields + fields("id" to id) + data).obj()
    }

    suspend fun reserve(info: AttachmentInfo, round: String): RemoteFile {
        verify(info.sender == place.entry && info.room == place.room && entryIDPattern.matches(round))
        val ticket = Ticket.parse(file("reserve", info.id, fields("round" to round, "size" to info.ciphertextSize, "sha384" to info.digest)))
        val report = state(info)
        verify(report.transfer == ticket.transfer && report.expires == ticket.expires, "ATTACHMENT_INVALID")
        report.requireActive()
        if (report.uploaded < info.chunks) first[info.id] = report.uploaded to ticket
        return report
    }
    suspend fun state(info: AttachmentInfo): RemoteFile {
        val row = file("state", info.id)
        verify("chunk_sha384" in row)
        val hashes = row["chunk_sha384"]?.array().orEmpty().map { it.str() }
        return RemoteFile.parse(row["file"], hashes).check(info)
    }
    suspend fun catalog(): FileCatalog {
        val row = api.post("/files/catalog", place.fields).obj()
        val revision = row.long("revision")
        verify("files" in row && revision > 0)
        val list = row["files"]?.array().orEmpty().map { RemoteFile.parse(it) }
        verify(list.all { it.room == place.room } && list.distinctBy { it.id }.size == list.size)
        return FileCatalog(revision, list)
    }
    suspend fun events(notify: (Long) -> Unit): Nothing = api.events("/files/events", place.fields) {
        val revision = it.long("revision")
        verify(revision > 0, "ATTACHMENT_INVALID")
        notify(revision)
    }
    suspend fun pause(info: AttachmentInfo) = RemoteFile.parse(file("pause", info.id)).check(info)
    suspend fun cancel(info: AttachmentInfo): RemoteFile {
        first.remove(info.id)
        return RemoteFile.parse(file("cancel", info.id)).check(info)
    }
    suspend fun received(info: AttachmentInfo) =
        RemoteFile.parse(file("received", info.id, fields("sha384" to info.digest))).check(info).also {
            verify(it.state.uploaded, "ATTACHMENT_INVALID")
        }

    private suspend fun request(report: RemoteFile, index: Int, method: String, range: String? = null): Request.Builder {
        val args = fields("method" to method).toMutableMap()
        if (index > 0) args["index"] = index
        if (range != null) args["range"] = range
        val reserved = if (method == "PUT") first.remove(report.id) else null
        val ticket = reserved?.takeIf { it.first == index }?.second ?: Ticket.parse(file("ticket", report.id, args))
        verify(report.transfer == ticket.transfer && ticket.expires == report.expires &&
            nowSeconds() < ticket.expires, "ATTACHMENT_UNAVAILABLE")
        return Request.Builder().url("${api.site.origin}/v6/transfers/${report.transfer}/chunks/$index")
            .header("Authorization", "Bearer ${ticket.token}").header("Cache-Control", "no-store")
            .header("Accept-Encoding", "identity").apply { if (range != null) header("Range", range) }
    }
    private suspend fun <T : Any> chunk(
        report: RemoteFile, size: Int, upload: Boolean, check: () -> Unit, authorize: suspend () -> Unit, block: suspend (Int) -> T,
    ): T {
        fun live() { check(); report.requireActive() }
        suspend fun checkPermit() {
            live()
            if (!upload) { authorize(); live() }
        }
        // Time spent waiting for a poor call to recover consumes the overall transfer deadline.
        val count = bandwidth.acquire(size, upload, ::checkPermit)
        live()
        authorize()
        val started = System.nanoTime()
        return withTimeoutOrNull(CHUNK_TIMEOUT_MS) {
            for (attempt in 0..3) {
                live()
                if (attempt != 0) {
                    var remaining = count
                    while (remaining > 0) remaining -= bandwidth.acquire(remaining, upload, ::checkPermit)
                }
                authorize()
                live()
                val event = if (upload) LogEvent.uploadChunk else LogEvent.downloadChunk
                try { return@withTimeoutOrNull event.measure { block(count) } }
                catch (e: Exception) {
                    ensureActive()
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    val wait = e.chunkRetryDelay(attempt, CHUNK_TIMEOUT_MS - elapsed) ?: throw e
                    delay(wait)
                }
            }
            invalid("ATTACHMENT_TRANSFER_FAILED")
        } ?: invalid("CLIENT_NETWORK_TIMEOUT")
    }

    private suspend fun <T : Any> transfer(block: suspend CoroutineScope.() -> T): T =
        withinTransferLimit {
            try { withContext(Dispatchers.IO, block) }
            catch (_: FileNotFoundException) { invalid("ATTACHMENT_CACHE_FAILED") }
        }

    suspend fun upload(info: AttachmentInfo, lease: AttachmentLease, authorize: suspend () -> Unit,
                       progress: suspend (Float) -> Unit): RemoteFile = transfer {
        verify(info.sender == place.entry)
        val caller = currentCoroutineContext()
        fun check() { caller.ensureActive(); lease.check(info.id) }
        check()
        authorize()
        AttachmentCrypto.decrypt(info, lease, check = ::check)
        val report = state(info)
        report.requireActive()
        lease.file(info.id).inputStream().use { source ->
            var offset = 0L
            for (index in 0 until report.uploaded) {
                check()
                val data = source.readExactly(info.netSize(index))
                verify(sha384(data).hex() == report.hashes[index], "ATTACHMENT_INTEGRITY")
                offset += data.size
            }
            progress(offset.toFloat() / info.ciphertextSize)
            if (report.state.uploaded) {
                first.remove(info.id)
                return@transfer report
            }
            for (index in report.uploaded until info.chunks) {
                check()
                val data = source.readExactly(info.netSize(index))
                chunk(report, data.size, true, ::check, authorize) {
                    val req = request(report, index, "PUT").put(data.toRequestBody("application/octet-stream".toMediaType())).build()
                    authorize()
                    check()
                    report.requireActive()
                    api.outer.fetch(req) { response ->
                        if (!response.isSuccessful) throw response.attachmentFailure()
                        verify(response.code == 204 && response.body.source().exhausted(), "ATTACHMENT_INVALID")
                    }
                }
                check()
                offset += data.size
                progress(offset.toFloat() / info.ciphertextSize)
            }
        }
        authorize()
        check()
        RemoteFile.parse(file("complete", info.id)).check(info).also {
            it.requireActive()
            verify(it.transfer == report.transfer && it.state.uploaded, "ATTACHMENT_INVALID")
        }
    }

    suspend fun download(info: AttachmentInfo, lease: AttachmentLease, authorize: suspend () -> Unit,
                         progress: suspend (Float) -> Unit) = transfer {
        val caller = currentCoroutineContext()
        fun check() { caller.ensureActive(); lease.check(info.id) }
        var remote: RemoteFile
        do {
            check()
            authorize()
            remote = state(info)
            remote.requireActive()
            verify(remote.state != FileState.delivered, "ATTACHMENT_EXPIRED")
            if (remote.state != FileState.completed) delay(2000)
        } while (remote.state != FileState.completed)
        val partial = lease.file(info.id, true)
        val destination = lease.file(info.id)
        verify(Files.notExists(partial.toPath(), NOFOLLOW_LINKS) || Files.isRegularFile(partial.toPath(), NOFOLLOW_LINKS),
            "ATTACHMENT_CACHE_FAILED")
        RandomAccessFile(partial, "rw").use { out ->
            val prefix = verifiedAttachmentPrefix(out, info.ciphertextSize, remote.hashes, ::check)
            var offset = prefix.bytes
            var previous = prefix.partial
            progress((offset + previous).toFloat() / info.ciphertextSize)
            for (index in prefix.chunks until info.chunks) {
                val count = info.netSize(index)
                val data = ByteArray(count)
                out.seek(offset)
                if (previous > 0) out.readFully(data, 0, previous)
                var retained = previous
                previous = 0
                while (true) {
                    var start = retained
                    while (start < count) {
                        val bytes = chunk(remote, count - start, false, ::check, authorize) { size ->
                            val end = start + size - 1
                            val req = request(remote, index, "GET", "bytes=$start-$end").get().build()
                            authorize()
                            check()
                            remote.requireActive()
                            api.outer.fetch(req) { response -> response.attachmentRange(start, size, count) }
                        }
                        authorize()
                        check()
                        remote.requireActive()
                        out.write(bytes)
                        bytes.copyInto(data, start)
                        start += bytes.size
                        if (start < count) progress((offset + start).toFloat() / info.ciphertextSize)
                    }
                    if (sha384(data).hex() == remote.hashes[index]) break
                    out.setLength(offset)
                    // An aligned tail from an interrupted range is not independently authenticated.
                    // Replace it once with a fresh complete chunk before declaring an integrity error.
                    verify(retained > 0, "ATTACHMENT_INTEGRITY")
                    retained = 0
                    progress(offset.toFloat() / info.ciphertextSize)
                }
                offset += count
                progress(offset.toFloat() / info.ciphertextSize)
            }
            out.fd.sync()
        }
        try { AttachmentCrypto.decrypt(info, lease, partial, ::check) }
        catch (e: ChirpException) { partial.delete(); throw e }
        authorize()
        check()
        remote.requireActive()
        Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Unit
    }
}
