package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.RoomAudience
import cn.youzifeile.chirp.media.RoomMember
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentCryptoTest {
    @get:Rule val tmp = TemporaryFolder()
    private val audience = RoomAudience(fixture.sid, hexId(1), hexId(2, 48))
    private val info = AttachmentInfo(audience, hexId(3, 16), "room_A", hexId(4), "资料.txt", "text/plain",
        RECORD_SIZE.toLong() + 1, hexId(5, 48), false)

    /** This is the same binary fixture read by Apple AttachmentTests and the Rust V6 reviewer. */
    @Test fun sharedV6VectorMatchesPhotoThumbnailAndMultiRecordCiphertext() {
        val records = Cbor.decode(vector("attachment.cbor")).array(3)
        val roster = listOf(3, 6).map { RoomMember(hexId(it), hexId(it + 1), hexId(it + 2), true, null) }
        val audience = RoomAudience(hexId(1), hexId(2), roster)
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        val draft = AttachmentInfo(audience, "102132435465768798a9bacbdcedfe0f", "friends", roster.first().entry,
            "像素.png", "image/png", png.size.toLong(), "0".repeat(96), true)
        AttachmentLease(tmp.root).use { lease ->
            val packet = records[0].bytes()
            AttachmentDescriptor.open(packet, audience, draft.room, draft.sender).use { image ->
                assertArrayEquals(ByteArray(32) { 9 }, image.key)
                lease.register(image, incoming = false)
                val sealed = AttachmentCrypto.encrypt(draft, lease, png.inputStream()) {}
                assertEquals(image.info, sealed)
                assertArrayEquals(records[1].bytes(), lease.file(draft.id).readBytes())
                assertArrayEquals(packet, image.packet())
                val jpeg = AttachmentCrypto.thumbnail(sealed, image.key, checkNotNull(image.thumbnail), true)
                assertArrayEquals(byteArrayOf(-1, -40), jpeg.copyOf(2))
            }
            val data = ByteArray(RECORD_SIZE + 1) { 0x5a }
            val file = draft.copy(id = "b".repeat(32), name = "example.bin", mime = "application/octet-stream",
                size = data.size.toLong(), hasThumbnail = false)
            AttachmentDescriptor(file, ByteArray(32) { 10 }, null).use { lease.register(it, incoming = false) }
            val sealed = AttachmentCrypto.encrypt(file, lease, data.inputStream()) {}
            lease.descriptor(sealed).use { assertArrayEquals(records[2].bytes(), it.packet()) }
        }
    }

    @Test fun descriptorAuthenticatesItsThumbnailAndBindsAudienceSenderAndRoom() {
        val key = randomBytes()
        val draft = info.copy(hasThumbnail = true)
        val thumbnail = AttachmentCrypto.thumbnail(draft, key, "preview".utf8(), false)
        val wire = AttachmentDescriptor(draft, key, thumbnail).use { it.packet() }
        assertArrayEquals(ByteArray(32), key)
        AttachmentDescriptor.open(wire, audience, info.room, info.sender).use {
            assertEquals(draft, it.info)
            assertEquals("preview", AttachmentCrypto.thumbnail(it.info, it.key, checkNotNull(it.thumbnail), true).textUtf8())
        }
        rejects("ATTACHMENT_INVALID") { AttachmentDescriptor.open(wire, audience, "room_a", info.sender) }
        rejects("ATTACHMENT_INVALID") { AttachmentDescriptor.open(wire, audience, info.room, hexId(5)) }
        rejects("ATTACHMENT_INVALID") { AttachmentDescriptor.open(wire, audience.copy(roster = hexId(5, 48)), info.room, info.sender) }
        wire[wire.lastIndex] = wire.last().inc()
        rejects("ATTACHMENT_INTEGRITY") { AttachmentDescriptor.open(wire, audience, info.room, info.sender) }
    }

    @Test fun refusesToReuseARecordKeyOrReadAfterRelease() {
        val cache = AttachmentLease(tmp.root)
        AttachmentDescriptor(info, randomBytes(), null).use { cache.register(it, false) }
        val data = randomBytes(info.size.toInt())
        val saved = AttachmentCrypto.encrypt(info, cache, data.inputStream()) {}
        assertEquals(data.size + 32L, cache.file(info.id).length())
        val result = ByteArrayOutputStream()
        AttachmentCrypto.decrypt(saved, cache, consume = result::write)
        assertArrayEquals(data, result.toByteArray())
        rejects("ATTACHMENT_INVALID") { AttachmentCrypto.encrypt(info, cache, data.inputStream()) {} }
        rejects("ATTACHMENT_INTEGRITY") { AttachmentCrypto.decrypt(saved.copy(room = "room_a"), cache) }
        val file = cache.file(info.id)
        RandomAccessFile(file, "rw").use { it.write(it.read().xor(255)) }
        rejects("ATTACHMENT_INTEGRITY") { AttachmentCrypto.decrypt(saved, cache) }
        cache.close()
        rejects("ATTACHMENT_CLEARED") { cache.descriptor(saved) }
    }

    @Test fun releasingDuringAProviderReadDiscardsTheUnfinishedRecord() {
        val lease = AttachmentLease(tmp.root)
        AttachmentDescriptor(info, randomBytes(), null).use { lease.register(it, false) }
        val path = lease.file(info.id)
        val source = object : java.io.ByteArrayInputStream(ByteArray(info.size.toInt())) {
            override fun read(data: ByteArray, offset: Int, length: Int): Int {
                lease.close()
                return super.read(data, offset, length)
            }
        }
        rejects("ATTACHMENT_CLEARED") { AttachmentCrypto.encrypt(info, lease, source) {} }
        assertEquals(0L, path.length())
        assertFalse(lease.active())
    }

    @Test fun imagePreviewsUseTheReviewedTypeAndRespectTheSizeLimit() {
        assertEquals("image/jpeg", attachmentMime(null, "bird.JPG", IMAGE_LIMIT))
        assertEquals("image/webp", attachmentMime("application/octet-stream", "bird.webp", -1))
        assertEquals("image/png", attachmentMime("IMAGE/PNG; charset=binary", "bird", 10))
        assertEquals("application/pdf", attachmentMime("application/pdf", "bird.jpg", 10))
        assertEquals("application/octet-stream", attachmentMime("image/png", "bird", IMAGE_LIMIT + 1))
        assertEquals("application/octet-stream", attachmentMime(null, "bird.png", IMAGE_LIMIT + 1))
        assertEquals("application/octet-stream", attachmentMime(null, "bird", 0))
    }

    @Test fun batchReviewIncludesGcmTagsAndPreviouslyReservedDownloads() {
        val panel = cn.youzifeile.chirp.media.FilePanel(reserved = CACHE_LIMIT - sealedFileSize(RECORD_SIZE.toLong()) - 16)
        assertTrue(panel.canFit(listOf(RECORD_SIZE.toLong(), 0)))
        assertTrue(panel.canFit(listOf(RECORD_SIZE.toLong(), -1)))
        assertFalse(panel.canFit(listOf(RECORD_SIZE.toLong() + 1, 0)))
        assertFalse(panel.canFit(List(17) { 0L }))
        assertFalse(panel.copy(reserved = 0).canFit(List(6) { FILE_LIMIT }))
        assertEquals(104864000, sealedFileSize(FILE_LIMIT))
    }

    @Test fun limitsAlsoApplyToZeroLengthFilesAndCacheReservation() {
        assertEquals(16L, info.copy(size = 0).ciphertextSize)
        assertEquals("report.txt", info.copy(name = "report.\u202etxt").displayName)
        assertTrue(info.copy(name = ".\u2067.").displayName.startsWith("Chirp-"))
        for (name in listOf("", ".", "..", "../a", "x\\y", "x\u0000y", "雀".repeat(86))) {
            rejects("ATTACHMENT_INVALID") { info.copy(name = name) }
        }
        rejects("ATTACHMENT_TOO_LARGE") { info.copy(size = IMAGE_LIMIT + 1, mime = "image/png") }
        rejects("ATTACHMENT_TOO_LARGE") { info.copy(size = FILE_LIMIT + 1) }
        AttachmentLease(tmp.root).use { lease ->
            fun register(n: Int) {
                AttachmentDescriptor(info.copy(id = hexId(n, 16), size = FILE_LIMIT), randomBytes(), null).use { lease.register(it, true) }
            }
            repeat(5, ::register)
            assertEquals(5 * sealedFileSize(FILE_LIMIT), lease.reservedBytes())
            rejects("ATTACHMENT_CACHE_FULL") { register(5) }
            lease.discard(hexId(1, 16))
            register(5)
        }
    }
}
