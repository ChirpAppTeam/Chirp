package cn.youzifeile.chirp.media

import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.ui.QrImageTooLarge
import cn.youzifeile.chirp.ui.readAvatar
import cn.youzifeile.chirp.ui.readBackup
import cn.youzifeile.chirp.ui.readQrImage
import cn.youzifeile.chirp.ui.saveDocument
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AttachmentDocumentsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "attachment-test-${UUID.randomUUID()}").apply { check(mkdir()) }
    private val sealed = File(root, "sealed").apply { check(mkdir()) }
    private val lease = AttachmentLease(sealed)
    private val audience = RoomAudience("01".repeat(32), "02".repeat(32), "03".repeat(48))
    private val place = Admission("test", "04".repeat(32))
    private val id = "05".repeat(16)
    private val uri = Uri.parse("content://fixture.test/document")

    @After fun cleanup() {
        lease.close()
        check(root.deleteRecursively())
    }

    /** The picker supplies a new URI. Both documents advertise the same display name.
     * No provider is registered with Android and all descriptors stay under the test root. */
    private class ExportFiles(root: File) : FixtureDocument(File(root, "created").apply { check(createNewFile()) }) {
        val previous = Uri.parse("content://fixture.test/documents/1")
        val destination = Uri.parse("content://fixture.test/documents/2")
        val original = File(root, "previous").apply { writeText("keep") }
        val requests = mutableListOf<Pair<Uri, String>>()
        var afterWrite: (() -> Unit)? = null
        var prefix = byteArrayOf()
        val streamClosed = CountDownLatch(1)

        init { name = "report.txt" }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            requests += uri to mode
            val output = when (uri) {
                previous -> original
                destination -> file
                else -> error("Unknown test document")
            }
            return ParcelFileDescriptor.open(output, ParcelFileDescriptor.parseMode(mode))
        }

        override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor? {
            val interrupt = afterWrite ?: return super.openAssetFile(uri, mode, signal)
            afterWrite = null // Cleanup and any later retry use the normal provider stream.
            val handle = openFile(uri, mode)
            return object : AssetFileDescriptor(handle, 0L, AssetFileDescriptor.UNKNOWN_LENGTH) {
                override fun createOutputStream(): FileOutputStream =
                    object : ParcelFileDescriptor.AutoCloseOutputStream(handle) {
                        override fun write(bytes: ByteArray) {
                            super.write(bytes)
                            prefix = this@ExportFiles.file.readBytes()
                            interrupt()
                        }

                        override fun close() {
                            try { super.close() } finally { streamClosed.countDown() }
                        }
                    }
            }
        }

        fun assertCleaned(bytes: ByteArray) {
            assertArrayEquals(bytes.copyOf(RECORD_SIZE), prefix)
            assertEquals(0L, streamClosed.count)
            assertEquals(listOf(destination to "wt", destination to "wt"), requests)
            assertTrue(file.isFile)
            assertEquals(0L, file.length())
            assertEquals("keep", original.readText())
        }
    }

    private fun twoRecords() = ByteArray(RECORD_SIZE + 19) { (it % 113).toByte() }

    private suspend fun sealForExport(bytes: ByteArray): AttachmentInfo {
        val source = FixtureDocument(File(root, "source").apply { writeBytes(bytes) })
        source.name = "report.txt"
        source.size = source.file.length()
        val selection = source.resolver.reviewAttachments(listOf(uri)).single()
        return source.resolver.attachment(selection).seal(id, audience, place, lease)
    }

    private suspend fun rejects(code: String, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertEquals(code, (error as? ChirpException)?.code)
    }

    @Test fun aMissingBackupOrDeniedProviderIsNotANetworkOrCacheFailure() = runBlocking {
        val source = FixtureDocument(File(root, "backup"))
        val resolver = source.resolver
        rejects("DOCUMENT_UNAVAILABLE") { resolver.readBackup(uri) }
        rejects("DOCUMENT_UNAVAILABLE") { resolver.saveDocument(Uri.fromFile(source.file), byteArrayOf(1)) }
        source.file.writeBytes(ByteArray(4097))
        rejects("BACKUP_INVALID") { resolver.readBackup(uri) }
        source.file.writeBytes(byteArrayOf())
        rejects("BACKUP_INVALID") { resolver.readBackup(uri) }
        val bytes = ByteArray(4096) { (it % 100).toByte() }
        resolver.saveDocument(uri, bytes)
        assertArrayEquals(bytes, resolver.readBackup(uri))
        val selection = resolver.reviewAttachments(listOf(uri)).single()
        source.onOpen = { throw SecurityException() }
        rejects("DOCUMENT_UNAVAILABLE") { resolver.readBackup(uri) }
        rejects("DOCUMENT_UNAVAILABLE") { resolver.saveDocument(uri, bytes) }
        rejects("DOCUMENT_UNAVAILABLE") { resolver.attachment(selection).seal(id, audience, place, lease) }
        source.onQuery = { throw SecurityException() }
        rejects("DOCUMENT_UNAVAILABLE") { resolver.reviewAttachments(listOf(uri)) }
    }

    @Test fun anUnreadableCacheFailsBeforeOpeningTheDestination() = runBlocking {
        val info = sealForExport(twoRecords())
        val target = ExportFiles(root)
        check(lease.file(info.id).delete())
        rejects("ATTACHMENT_CACHE_FAILED") { lease.exportDocument(target.resolver, info, target.destination) }
        assertTrue(target.requests.isEmpty())
        assertEquals("keep", target.original.readText())
    }

    @Test fun selectionValidatesUriCountAndMetadataAgainBeforeSealing() = runBlocking {
        val provider = FixtureDocument(File(root, "source"))
        val resolver = provider.resolver
        rejects("ATTACHMENT_INVALID") { resolver.reviewAttachments(listOf(Uri.fromFile(provider.file))) }
        rejects("ATTACHMENT_INVALID") { resolver.reviewAttachments(listOf(Uri.parse("content:/missing"))) }
        rejects("ATTACHMENT_LIMIT") { resolver.reviewAttachments(listOf(uri, uri)) }
        rejects("ATTACHMENT_LIMIT") { resolver.reviewAttachments(List(17) { Uri.withAppendedPath(uri, "$it") }) }
        provider.name = "report.\u202etxt"
        provider.size = FILE_LIMIT + 1
        rejects("ATTACHMENT_TOO_LARGE") { resolver.reviewAttachments(listOf(uri)) }
        provider.size = 4
        val reviewed = resolver.reviewAttachments(listOf(uri)).single()
        assertEquals("report.txt", reviewed.name)
        provider.size = 5
        rejects("ATTACHMENT_CHANGED") { resolver.attachment(reviewed).seal(id, audience, place, lease) }
        assertEquals(0, provider.opens)
        assertEquals(0L, lease.reservedBytes())
    }

    @Test fun cancellingReviewCancelsTheProviderQuery() = runBlocking {
        val provider = FixtureDocument(File(root, "source"))
        val entered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        provider.onQuery = { signal ->
            checkNotNull(signal).setOnCancelListener { stopped.countDown() }
            entered.countDown()
            check(stopped.await(5, TimeUnit.SECONDS))
            signal.throwIfCanceled()
        }
        val result = async(start = CoroutineStart.UNDISPATCHED) { provider.resolver.reviewAttachments(listOf(uri)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        result.cancelAndJoin()
        assertEquals(0L, stopped.count)
        assertFalse(lease.contains(id))
    }

    @Test fun closingAnAvatarOrQrPickerCancelsAWaitingProvider() = runBlocking {
        for (avatar in listOf(true, false)) {
            val started = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val source = object : FixtureDocument(File(root, "slow")) {
                override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor? {
                    checkNotNull(signal).setOnCancelListener { stopped.countDown() }
                    started.countDown()
                    check(stopped.await(5, TimeUnit.SECONDS))
                    signal.throwIfCanceled()
                    error("The picker was closed")
                }
            }
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                if (avatar) source.resolver.readAvatar(uri) else source.resolver.readQrImage(uri)
                error("A cancelled result must not be delivered")
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
            } finally { result.cancelAndJoin() }
            assertEquals(0L, stopped.count)
        }
    }

    @Test fun avatarAndQrImportsDistinguishAccessFormatAndLimits() = runBlocking {
        val input = FixtureDocument(File(root, "image"))
        val resolver = input.resolver
        rejects("DOCUMENT_UNAVAILABLE") { resolver.readAvatar(uri) }
        rejects("DOCUMENT_UNAVAILABLE") { resolver.readQrImage(uri) }
        input.file.writeText("not a picture")
        rejects("AVATAR_INVALID") { resolver.readAvatar(uri) }
        rejects("INVALID_CODE") { resolver.readQrImage(uri) }
        RandomAccessFile(input.file, "rw").use { it.setLength(5_000_000L) }
        rejects("AVATAR_FILE_TOO_LARGE") { resolver.readAvatar(uri) }
        RandomAccessFile(input.file, "rw").use { it.setLength(8L * 1024 * 1024 + 1) }
        val failure = runCatching { resolver.readQrImage(uri) }.exceptionOrNull()
        assertTrue(failure is QrImageTooLarge)
        for (width in listOf(8193, 8192)) {
            val picture = Bitmap.createBitmap(width, 12, Bitmap.Config.ARGB_8888)
            try {
                picture.eraseColor(Color.BLUE)
                input.file.outputStream().use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { picture.recycle() }
            if (width > 8192) rejects("AVATAR_DIMENSIONS") { resolver.readAvatar(uri) }
            else {
                val result = resolver.readAvatar(uri)
                try {
                    assertEquals(240, result.preview.width)
                    assertEquals(Color.BLUE, result.preview.getPixel(120, 120))
                } finally { result.preview.recycle() }
            }
        }
    }

    @Test fun unknownSizeIsCountedThenSealedAndCorruptionDoesNotTruncateTheDestination() = runBlocking {
        val source = FixtureDocument(File(root, "source"))
        val data = twoRecords()
        source.file.writeBytes(data)
        val selected = source.resolver.reviewAttachments(listOf(uri)).single()
        assertEquals(-1L, selected.size)
        val info = source.resolver.attachment(selected).seal(id, audience, place, lease)
        assertEquals(2, source.opens)
        assertEquals(data.size.toLong(), info.size)
        assertEquals(info.ciphertextSize, sealed.listFiles()!!.single().length())
        val target = FixtureDocument(File(root, "destination"))
        lease.exportDocument(target.resolver, info, uri)
        assertArrayEquals(data, target.file.readBytes())
        target.file.writeText("keep")
        RandomAccessFile(lease.file(id), "rw").use { it.setLength(info.ciphertextSize - 2) }
        rejects("ATTACHMENT_CHANGED") { lease.exportDocument(target.resolver, info, uri) }
        assertEquals(1, target.opens)
        assertEquals("keep", target.file.readText())
    }

    @Test fun revocationDuringExportClosesTheDestinationWithoutPlaintext() = runBlocking {
        val source = FixtureDocument(File(root, "source").apply { writeText("private") })
        val selected = source.resolver.reviewAttachments(listOf(uri)).single()
        val info = source.resolver.attachment(selected).seal(id, audience, place, lease)
        val target = FixtureDocument(File(root, "destination"))
        target.onOpen = { lease.close() }
        rejects("ATTACHMENT_CLEARED") { lease.exportDocument(target.resolver, info, uri) }
        assertEquals(0L, target.file.length())
    }

    @Test fun exportWritesOnlyTheNewDocumentEvenWhenDisplayNamesMatch() = runBlocking {
        val bytes = twoRecords()
        val info = sealForExport(bytes)
        val target = ExportFiles(root)
        val rows = target.resolver.reviewAttachments(listOf(target.previous, target.destination))
        assertEquals(listOf(info.displayName, info.displayName), rows.map { it.name })
        lease.exportDocument(target.resolver, info, rows.last().uri)
        lease.close()
        assertFalse(lease.contains(info.id))
        assertEquals(listOf(target.destination to "wt"), target.requests)
        assertArrayEquals(bytes, target.file.readBytes())
        assertEquals("keep", target.original.readText())
    }

    @Test fun emptyAttachmentTruncatesOnlyTheNewProviderPlaceholder() = runBlocking {
        val info = sealForExport(byteArrayOf())
        val target = ExportFiles(root)
        target.file.writeText("placeholder")
        lease.exportDocument(target.resolver, info, target.destination)
        assertEquals(listOf(target.destination to "wt"), target.requests)
        assertTrue(target.file.isFile)
        assertEquals(0L, target.file.length())
        assertEquals("keep", target.original.readText())
    }

    @Test fun retiredLeaseDoesNotOpenOrTruncateAnyDocument() = runBlocking {
        val info = sealForExport("private".toByteArray())
        val target = ExportFiles(root)
        target.file.writeText("untouched")
        lease.close()
        rejects("ATTACHMENT_CLEARED") { lease.exportDocument(target.resolver, info, target.destination) }
        assertTrue(target.requests.isEmpty())
        assertEquals("untouched", target.file.readText())
        assertEquals("keep", target.original.readText())
    }

    @Test fun revocationAfterTheFirstWriteRemovesThePlaintextPrefix() = runBlocking {
        val bytes = twoRecords()
        val info = sealForExport(bytes)
        val target = ExportFiles(root)
        target.afterWrite = { lease.close() }
        rejects("ATTACHMENT_CLEARED") { lease.exportDocument(target.resolver, info, target.destination) }
        target.assertCleaned(bytes)
    }

    @Test fun failedProviderWriteCleansOnlyTheCreatedDocumentAndCanBeRetried() = runBlocking {
        val bytes = twoRecords()
        val info = sealForExport(bytes)
        val target = ExportFiles(root)
        target.afterWrite = { throw IOException("Simulated document write failure") }
        rejects("DOCUMENT_UNAVAILABLE") { lease.exportDocument(target.resolver, info, target.destination) }
        target.assertCleaned(bytes)
        lease.exportDocument(target.resolver, info, target.destination)
        assertArrayEquals(bytes, target.file.readBytes())
        assertEquals("keep", target.original.readText())
    }

    @Test fun cancellingABlockedWriteClosesTheStreamAndRemovesThePlaintextPrefix() = runBlocking {
        val bytes = twoRecords()
        val info = sealForExport(bytes)
        val target = ExportFiles(root)
        val written = CountDownLatch(1)
        var interrupted = false
        target.afterWrite = {
            written.countDown()
            interrupted = target.streamClosed.await(5, TimeUnit.SECONDS)
        }
        val export = async(start = CoroutineStart.UNDISPATCHED) {
            lease.exportDocument(target.resolver, info, target.destination)
        }
        try {
            assertTrue(written.await(5, TimeUnit.SECONDS))
        } finally {
            withTimeout(10_000) { export.cancelAndJoin() }
        }
        assertTrue(export.isCancelled)
        assertTrue(interrupted)
        target.assertCleaned(bytes)
    }

    @Test fun imageAndAuthenticatedThumbnailKeepTheirAspectRatio() = runBlocking {
        val source = FixtureDocument(File(root, "source"))
        source.name = "photo"
        source.mime = "image/png"
        val bitmap = Bitmap.createBitmap(640, 240, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.GREEN)
            source.file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        source.size = source.file.length()
        val selected = source.resolver.reviewAttachments(listOf(uri)).single()
        assertEquals("photo.png", selected.name)
        val info = source.resolver.attachment(selected).seal(id, audience, place, lease)
        assertTrue(info.hasThumbnail)
        lease.descriptor(info).use { packet ->
            val sealedThumbnail = checkNotNull(packet.thumbnail)
            assertTrue(sealedThumbnail.size in 28..THUMB_LIMIT)
            AttachmentCrypto.thumbnail(info, packet.key, sealedThumbnail, true).using { bytes ->
                val thumb = AttachmentImages.decode(bytes, 256)
                try {
                    assertEquals(256, thumb.width)
                    assertEquals(96, thumb.height)
                } finally { thumb.recycle() }
            }
        }
    }
}
