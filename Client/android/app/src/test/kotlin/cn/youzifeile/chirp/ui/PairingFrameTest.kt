package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.data.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class PairingFrameTest {
    @Test fun cameraAndImageUseTheSameCodeAndTheCallerChecksPurpose() {
        val code = alice.code(fixture)
        val size = 512
        val pixels = qrPixels(code, size)
        assertEquals(code, readPixels(pixels, size, size))
        for (pixelStride in listOf(1, 2)) {
            val rowStride = size * pixelStride + 13
            val start = 7
            val plane = ByteBuffer.allocate(start + rowStride * size)
            for (y in 0 until size) for (x in 0 until size) {
                plane.put(start + rowStride * y + x * pixelStride, pixels[y * size + x].toByte())
            }
            plane.position(start)
            assertEquals(code, scanPairingFrame(plane, size, size, rowStride, pixelStride))
            assertEquals(start, plane.position())
        }
        rejects("INVALID_CODE") { Site.parse(code) }
        assertTrue(PeerTarget.parse(fixture, code).matches(alice))
        assertNull(scanPairingFrame(ByteBuffer.allocate(32), 20, 20, 48, 2))
        assertNull(scanPairingFrame(ByteBuffer.allocate(400), 20, 20, 19, 1))
    }

    @Test fun unrelatedBlankAndAmbiguousFramesDoNotCloseTheScanner() {
        val size = 256
        val other = qrPixels("https://example.org", size)
        val chirp = qrPixels("chirp://verify", size)
        val mixed = IntArray(size * size * 2)
        for (row in 0 until size) {
            chirp.copyInto(mixed, 2 * row * size, row * size, (row + 1) * size)
            other.copyInto(mixed, (2 * row + 1) * size, row * size, (row + 1) * size)
        }
        assertEquals("chirp://verify", readPixels(chirp, size, size))
        for (image in listOf(other, IntArray(size * size) { -1 }, mixed)) {
            val width = image.size / size
            val frame = ByteBuffer.wrap(ByteArray(image.size) { image[it].toByte() })
            assertNull(scanPairingFrame(frame, width, size, width, 1))
            rejects("INVALID_CODE") { readPixels(image, width, size) }
        }
    }

    @Test fun rotatedCameraAndImagePreserveTheSameUtf8Payload() {
        val text = "chirp://verify?label=橙子🍊"
        val size = 512
        val image = qrPixels(text, size)
        val rotated = IntArray(image.size) { image[(size - 1 - it % size) * size + it / size] }
        val frame = ByteBuffer.wrap(ByteArray(rotated.size) { rotated[it].toByte() }).asReadOnlyBuffer()
        assertEquals(text, scanPairingFrame(frame, size, size, size, 1))
        assertEquals(text, readPixels(rotated, size, size))
    }

    @Test fun payloadLimitsCountBytesAndRejectMalformedText() {
        val maxInput = "chirp://" + "🍊".repeat(1022)
        assertTrue(isChirpQrPayload(maxInput))
        assertFalse(isChirpQrPayload(maxInput + "x"))
        assertFalse(isChirpQrPayload("chirp://\ud800"))
        assertFalse(isChirpQrPayload("CHIRP://verify"))
        assertFalse(isChirpQrPayload(" https://example.org/chirp://"))
        val maxOutput = "chirp://" + "🍊".repeat(510)
        assertEquals(512 * 512, qrPixels(maxOutput, 512).size)
        rejects("INVALID_CODE") { qrPixels(maxOutput + "x", 512) }
        rejects("INVALID_CODE") { qrPixels("\udc00", 512) }
    }

    @Test fun imageBytesDimensionsAndDecodedPixelsAreBoundedBeforeAllocation() {
        checkQrImageBytes(8 * 1024 * 1024)
        assertThrows(QrImageTooLarge::class.java) { checkQrImageBytes(8 * 1024 * 1024 + 1) }
        rejects("INVALID_CODE") { checkQrImageBytes(0) }
        assertEquals(1, qrSampleSize(2400, 2560, false))
        assertEquals(2, qrSampleSize(2561, 1000, false))
        assertEquals(2, qrSampleSize(4096, 4096, false))
        assertThrows(QrImageTooLarge::class.java) { qrSampleSize(4097, 1, false) }
        assertThrows(QrImageTooLarge::class.java) { qrSampleSize(1, 4097, false) }
        rejects("INVALID_CODE") { qrSampleSize(256, 256, true) }
        rejects("INVALID_CODE") { qrSampleSize(0, 256, false) }
        rejects("INVALID_CODE") { readPixels(IntArray(2561), 2561, 1) }
        rejects("INVALID_CODE") { readPixels(IntArray(1), 2, 2) }
        assertNull(scanPairingFrame(ByteBuffer.allocate(1), Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE))
    }
}
