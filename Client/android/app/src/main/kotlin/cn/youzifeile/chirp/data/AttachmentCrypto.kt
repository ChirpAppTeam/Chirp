package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.MAX_CHAT_ITEMS
import cn.youzifeile.chirp.media.RoomAudience
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val NETWORK_CHUNK = 1024 * 1024
internal const val RECORD_SIZE = 256 * 1024
internal const val IMAGE_LIMIT = 20L * NETWORK_CHUNK
internal const val FILE_LIMIT = 100L * NETWORK_CHUNK
internal const val CACHE_LIMIT = 512L * NETWORK_CHUNK
internal const val THUMB_LIMIT = 6144
internal val fileIDPattern = Regex("[a-f0-9]{32}")
internal val imageTypes = setOf("image/jpeg", "image/png", "image/heic", "image/heif", "image/webp", "image/gif")

internal fun attachmentMime(reported: String?, name: String, size: Long): String {
    val binary = "application/octet-stream"
    val type = reported?.substringBefore(';')?.trim()?.lowercase()?.takeUnless { it.isEmpty() || it == binary }
        ?: when (val ext = name.substringAfterLast('.', "").lowercase()) {
            "jpeg", "jpg" -> "image/jpeg"
            "png", "heic", "heif", "webp", "gif" -> "image/$ext"
            else -> binary
        }
    return if (type.startsWith("image/") && size > IMAGE_LIMIT) binary else type
}

private fun recordCount(size: Long) = maxOf(1, ((size + RECORD_SIZE - 1) / RECORD_SIZE).toInt())
internal fun sealedFileSize(size: Long) = size + 16L * recordCount(size)

internal fun validAttachmentName(name: String) = name !in setOf("", ".", "..") && name.utf8Length(255) > 0 &&
    name.none { it == '/' || it == '\\' || it.isISOControl() || it == '\u2028' || it == '\u2029' }

internal fun visibleAttachmentName(name: String, fallback: String) = name.filterNot { it.bidiControl() }.trim()
    .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: fallback

internal data class AttachmentInfo(
    val audience: RoomAudience, val id: String, val room: String, val sender: String, val name: String, val mime: String,
    val size: Long, val digest: String, val hasThumbnail: Boolean,
) {
    val isImage get() = mime in imageTypes
    // Keep the authenticated name intact, but never let direction overrides disguise a suffix
    // in the conversation or the suggested name passed to the system picker.
    val displayName get() = visibleAttachmentName(name, "Chirp-${id.take(8)}")
    val records get() = recordCount(size)
    val ciphertextSize get() = sealedFileSize(size)
    val chunks get() = ((ciphertextSize + NETWORK_CHUNK - 1) / NETWORK_CHUNK).toInt()
    init {
        verify(entryIDPattern.matches(audience.sid) && entryIDPattern.matches(audience.session) &&
            digestPattern.matches(audience.roster) && fileIDPattern.matches(id) && roomIDPattern.matches(room) &&
            entryIDPattern.matches(sender) && validAttachmentName(name) &&
            mime.utf8Length(100) >= 0 && mime.none { it.isISOControl() } && digestPattern.matches(digest), "ATTACHMENT_INVALID")
        verify(size in 0..FILE_LIMIT && (!isImage || size <= IMAGE_LIMIT), "ATTACHMENT_TOO_LARGE")
    }
    val scope get() = listOf(6, audience.sid.unhex(), audience.session.unhex(), room, sender, audience.roster.unhex(48), id)
    fun aad(index: Int) = Cbor.encode(scope + listOf(size, if (index < 0) "thumbnail" else index))
    fun netSize(i: Int) = minOf(NETWORK_CHUNK.toLong(), ciphertextSize - i.toLong() * NETWORK_CHUNK).toInt()
}

internal class AttachmentDescriptor(val info: AttachmentInfo, val key: ByteArray, val thumbnail: ByteArray?) : Closeable {
    init {
        verify(key.size == 32 && info.hasThumbnail == (thumbnail != null) && (thumbnail?.size ?: 0) <= THUMB_LIMIT,
            "ATTACHMENT_INVALID")
    }
    fun packet() = Cbor.encode(info.scope + listOf(info.name, info.mime, info.size, info.digest.unhex(48), key, thumbnail))
    override fun close() { key.fill(0) }
    companion object {
        fun open(packet: ByteArray, audience: RoomAudience, room: String, sender: String): AttachmentDescriptor {
            val row = Cbor.decode(packet).array(13)
            val key = row[11].bytes(32)
            try {
                verify(row[0].number() == 6L && row[1].bytes(32).hex() == audience.sid && row[2].bytes(32).hex() == audience.session &&
                    row[3].str() == room && row[4].str() == sender && row[5].bytes(48).hex() == audience.roster, "ATTACHMENT_INVALID")
                val thumb = row[12]?.bytes()
                val info = AttachmentInfo(audience, row[6].str(), room, sender, row[7].str(), row[8].str(), row[9].number(),
                    row[10].bytes(48).hex(), thumb != null)
                // Check the tag even when the UI or quota prevents keeping the file.
                if (thumb != null) AttachmentCrypto.thumbnail(info, key, thumb, true).fill(0)
                return AttachmentDescriptor(info, key, thumb)
            } catch (e: Throwable) { key.fill(0); throw e }
        }
    }
}

/** Per-admission memory-only keys. Filenames are random identifiers, never names supplied by a peer. */
internal class AttachmentLease(val directory: File) : Closeable {
    private class Item(val size: Long, val key: ByteArray, val thumb: ByteArray?, var claimed: Boolean)
    private val items = mutableMapOf<String, Item>()
    private var reserved = 0L
    private var open = true
    @Synchronized fun active() = open
    @Synchronized fun reservedBytes() = reserved
    @Synchronized fun contains(id: String) = open && id in items
    @Synchronized fun check(id: String) { verify(contains(id), "ATTACHMENT_CLEARED") }
    @Synchronized fun register(desc: AttachmentDescriptor, incoming: Boolean) {
        val info = desc.info
        verify(open, "ATTACHMENT_CLEARED")
        verify(info.id !in items, "ATTACHMENT_INVALID")
        verify(reserved + info.ciphertextSize <= CACHE_LIMIT && items.size < MAX_CHAT_ITEMS, "ATTACHMENT_CACHE_FULL")
        items[info.id] = Item(info.ciphertextSize, desc.key.copyOf(), desc.thumbnail?.copyOf(), incoming)
        reserved += info.ciphertextSize
    }
    @Synchronized fun claim(id: String) {
        check(id)
        val item = items.getValue(id)
        verify(!item.claimed, "ATTACHMENT_INVALID")
        item.claimed = true
    }
    @Synchronized fun descriptor(info: AttachmentInfo): AttachmentDescriptor {
        check(info.id)
        val item = items.getValue(info.id)
        return AttachmentDescriptor(info, item.key.copyOf(), item.thumb)
    }
    // At most one bounded record under the lock. Never wait for a provider, network or disk with a key copy.
    @Synchronized fun <T> withKey(id: String, operation: (ByteArray) -> T): T {
        check(id)
        return operation(items.getValue(id).key)
    }
    @Synchronized fun discard(id: String) {
        val old = items.remove(id) ?: return
        reserved -= old.size
        old.key.fill(0)
    }
    @Synchronized override fun close() {
        open = false
        items.values.forEach { it.key.fill(0) }
        items.clear()
        reserved = 0
    }
    fun file(id: String, partial: Boolean = false): File {
        check(id)
        return File(directory, if (partial) "$id.part" else id)
    }
}

internal object AttachmentCrypto {
    private inline fun <T> authenticated(block: () -> T): T = try { block() }
        catch (_: GeneralSecurityException) { invalid("ATTACHMENT_INTEGRITY") }

    private fun record(info: AttachmentInfo, index: Int, key: ByteArray, input: ByteArray, open: Boolean): ByteArray =
        authenticated {
            val nonce = ByteArray(4) + index.toLong().be()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(if (open) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            c.updateAAD(info.aad(index))
            c.doFinal(input)
        }

    // HKDF-SHA384 with a single expand block. The thumbnail never uses the record key directly.
    fun thumbnail(info: AttachmentInfo, key: ByteArray, bytes: ByteArray, open: Boolean): ByteArray =
        (if (open) LogEvent.thumbnailDecrypt else LogEvent.thumbnailEncrypt).measure {
            authenticated { thumbnailRecord(info, key, bytes, open) }
        }

    private fun thumbnailRecord(info: AttachmentInfo, key: ByteArray, bytes: ByteArray, open: Boolean): ByteArray {
        verify(bytes.size <= THUMB_LIMIT && (!open || bytes.size >= 28), "ATTACHMENT_INVALID")
        val mac = Mac.getInstance("HmacSHA384")
        mac.init(SecretKeySpec(info.id.utf8(), "HmacSHA384"))
        return mac.doFinal(key).using { prk ->
            mac.init(SecretKeySpec(prk, "HmacSHA384"))
            mac.doFinal("chirp-v6-attachment-thumbnail".utf8() + byteArrayOf(1)).using { block ->
                block.copyOf(32).using { aesBox(it, info.aad(-1), bytes, open) }
            }
        }.also { verify(it.size <= THUMB_LIMIT, "ATTACHMENT_INVALID") }
    }

    fun encrypt(info: AttachmentInfo, lease: AttachmentLease, source: InputStream, check: () -> Unit): AttachmentInfo =
        LogEvent.attachmentEncrypt.measure { writeRecords(info, lease, source, check) }

    private fun writeRecords(info: AttachmentInfo, lease: AttachmentLease, source: InputStream, check: () -> Unit): AttachmentInfo {
        lease.claim(info.id)
        val output = lease.file(info.id)
        verify(output.createNewFile(), "ATTACHMENT_CACHE_FAILED")
        val digest = MessageDigest.getInstance("SHA-384")
        output.outputStream().use { out ->
            repeat(info.records) { index ->
                lease.check(info.id)
                check()
                val length = minOf(RECORD_SIZE, info.size.toInt() - index * RECORD_SIZE)
                source.readExactly(length).using { plain ->
                    check()
                    val cipher = lease.withKey(info.id) { record(info, index, it, plain, false) }
                    out.write(cipher)
                    digest.update(cipher)
                }
            }
            verify(source.read() < 0, "ATTACHMENT_CHANGED")
            check()
            lease.check(info.id)
            out.fd.sync()
        }
        return info.copy(digest = digest.digest().hex())
    }
    fun decrypt(info: AttachmentInfo, lease: AttachmentLease, source: File = lease.file(info.id),
                check: () -> Unit = {}, consume: (ByteArray) -> Unit = {}) =
        LogEvent.attachmentDecrypt.measure { readRecords(info, lease, source, check, consume) }

    private fun readRecords(info: AttachmentInfo, lease: AttachmentLease, source: File,
                            check: () -> Unit, consume: (ByteArray) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-384")
        source.inputStream().use { input ->
            repeat(info.records) { index ->
                lease.check(info.id)
                check()
                val length = minOf(RECORD_SIZE, info.size.toInt() - index * RECORD_SIZE)
                val cipher = input.readExactly(length + 16)
                digest.update(cipher)
                check()
                lease.withKey(info.id) { record(info, index, it, cipher, true) }.using { plain ->
                    lease.check(info.id)
                    check()
                    consume(plain)
                }
            }
            verify(input.read() < 0 && digest.digest().hex() == info.digest, "ATTACHMENT_INTEGRITY")
            lease.check(info.id)
            check()
        }
    }
}

internal fun InputStream.readExactly(count: Int): ByteArray {
    val result = ByteArray(count)
    try {
        var offset = 0
        while (offset < count) {
            val n = read(result, offset, count - offset)
            verify(n > 0, "ATTACHMENT_CHANGED")
            offset += n
        }
        return result
    } catch (e: Throwable) { result.fill(0); throw e }
}
