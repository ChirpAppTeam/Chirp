package cn.youzifeile.chirp.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import cn.youzifeile.chirp.data.*
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SelectedDocument(val uri: Uri, val name: String, val size: Long, val mime: String)
internal data class DocumentExport(val info: AttachmentInfo, val id: String = java.util.UUID.randomUUID().toString())

private fun Uri.requireDocument() {
    verify(scheme == ContentResolver.SCHEME_CONTENT && !authority.isNullOrBlank(), "ATTACHMENT_INVALID")
}

internal suspend fun ContentResolver.reviewAttachments(uris: List<Uri>): List<SelectedDocument> = documentIO { access ->
    verify(uris.size in 1..16 && uris.distinct().size == uris.size, "ATTACHMENT_LIMIT")
    uris.map { review(it, access.signal) }
}

private fun ContentResolver.review(uri: Uri, signal: CancellationSignal): SelectedDocument {
    uri.requireDocument()
    signal.throwIfCanceled()
    var name = "Chirp"
    var size = -1L
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, signal)?.use {
        if (it.moveToFirst()) {
            val n = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val s = it.getColumnIndex(OpenableColumns.SIZE)
            if (n >= 0 && !it.isNull(n)) name = it.getString(n)
            if (s >= 0 && !it.isNull(s)) size = it.getLong(s)
        }
    }
    verify(validAttachmentName(name), "ATTACHMENT_INVALID")
    verify(size <= FILE_LIMIT, "ATTACHMENT_TOO_LARGE")
    val display = visibleAttachmentName(name, "Chirp")
    signal.throwIfCanceled()
    val mime = attachmentMime(getType(uri), display, size)
    val filename = if (mime in imageTypes && '.' !in display) {
        val ext = if (mime == "image/jpeg") "jpg" else mime.substringAfter('/')
        "$display.$ext".takeIf(::validAttachmentName) ?: display
    } else display
    return SelectedDocument(uri, filename, size, mime)
}

/** Unknown-length SAF streams are counted once, then reopened. Plaintext never goes to a temporary file. */
internal fun ContentResolver.attachment(document: SelectedDocument) = AttachmentSource { id, audience, place, lease ->
    val job = currentCoroutineContext()
    documentIO { access ->
        verify(review(document.uri, access.signal) == document, "ATTACHMENT_CHANGED")
        sealDocument(access, document, id, audience, place, lease, job::ensureActive)
    }
}

private fun ContentResolver.sealDocument(access: DocumentAccess, document: SelectedDocument, id: String,
    audience: RoomAudience, place: Admission, lease: AttachmentLease, check: () -> Unit): AttachmentInfo {
    val (uri, name, reported) = document
    var size = reported
    if (size < 0) {
        size = 0
        access.read(this, uri) { stream ->
            ByteArray(65536).using { buffer ->
                while (true) {
                    check()
                    val n = stream.read(buffer)
                    if (n < 0) break
                    verify(n > 0, "ATTACHMENT_CHANGED")
                    size += n
                    verify(size <= FILE_LIMIT, "ATTACHMENT_TOO_LARGE")
                }
            }
        }
    }
    verify(size in 0..FILE_LIMIT, "ATTACHMENT_TOO_LARGE")
    val mime = attachmentMime(document.mime, name, size)
    val draft = AttachmentInfo(audience, id, place.room, place.entry, name, mime, size, "0".repeat(96), false)
    var image: ByteArray? = null
    try {
        if (draft.isImage) access.read(this, uri) { stream ->
            image = stream.readExactly(size.toInt())
            verify(stream.read() < 0, "ATTACHMENT_CHANGED")
        }
        check()
        val thumb = image?.let {
            try { AttachmentImages.thumbnail(it) }
            catch (_: Exception) { invalid("ATTACHMENT_PREVIEW_FAILED") }
        }
        val data = draft.copy(hasThumbnail = thumb != null)
        randomBytes().using { key ->
            val sealed = thumb?.using { check(); AttachmentCrypto.thumbnail(data, key, it, false) }
            check()
            lease.register(AttachmentDescriptor(data, key, sealed), incoming = false)
        }
        fun encrypt(source: InputStream) = fileOperation("ATTACHMENT_CACHE_FAILED") {
            AttachmentCrypto.encrypt(data, lease, source, check)
        }
        return image?.let { ByteArrayInputStream(it).use(::encrypt) } ?: access.read(this, uri) { stream ->
            // Reading the selection and writing the encrypted cache are interleaved.
            encrypt(object : FilterInputStream(stream) {
                override fun read() = fileOperation("DOCUMENT_UNAVAILABLE") { stream.read() }
                override fun read(b: ByteArray, off: Int, len: Int) =
                    fileOperation("DOCUMENT_UNAVAILABLE") { stream.read(b, off, len) }
            })
        }
    } finally { image?.fill(0) }
}

internal suspend fun RoomAttachments.image(info: AttachmentInfo, thumbnail: Boolean): Bitmap = read(info, thumbnail) { lease ->
    val job = currentCoroutineContext()
    if (thumbnail) {
        lease.descriptor(info).use { data ->
            val bytes = data.thumbnail ?: invalid("ATTACHMENT_INVALID")
            AttachmentCrypto.thumbnail(info, data.key, bytes, true)
        }.using { AttachmentImages.decode(it, 256) }
    } else {
        verify(info.isImage && info.size <= IMAGE_LIMIT, "ATTACHMENT_INVALID")
        ByteArray(info.size.toInt()).using { plain ->
            var offset = 0
            AttachmentCrypto.decrypt(info, lease, check = job::ensureActive) { block ->
                block.copyInto(plain, offset)
                offset += block.size
            }
            lease.check(info.id)
            AttachmentImages.decode(plain)
        }
    }
}
internal suspend fun RoomAttachments.export(resolver: ContentResolver, info: AttachmentInfo, destination: Uri) = read(info) { lease ->
    lease.exportDocument(resolver, info, destination)
}

internal suspend fun AttachmentLease.exportDocument(resolver: ContentResolver, info: AttachmentInfo, destination: Uri) {
    destination.requireDocument()
    val caller = currentCoroutineContext()
    documentIO { access ->
        fun readCache(consume: (ByteArray) -> Unit = {}) = fileOperation("ATTACHMENT_CACHE_FAILED") {
            AttachmentCrypto.decrypt(info, this, check = caller::ensureActive, consume = consume)
        }
        // Verify the entire local file before opening the user's destination for truncation.
        readCache()
        val file = resolver.openAssetFileDescriptor(destination, "wt", access.signal) ?: invalid("DOCUMENT_UNAVAILABLE")
        try {
            file.use { descriptor ->
                access.use(descriptor.createOutputStream()) { out ->
                    readCache { bytes -> fileOperation("DOCUMENT_UNAVAILABLE") { out.write(bytes) } }
                    out.flush()
                    caller.ensureActive()
                    check(info.id)
                }
            }
        } catch (e: Exception) {
            // This URI was created specifically for this export. Avoid leaving a readable partial copy.
            runCatching { resolver.openOutputStream(destination, "wt")?.close() }
            throw e
        }
    }
}
