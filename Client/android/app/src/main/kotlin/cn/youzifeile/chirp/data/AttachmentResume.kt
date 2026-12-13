package cn.youzifeile.chirp.data

import java.io.RandomAccessFile

internal data class AttachmentPrefix(val bytes: Long, val chunks: Int, val partial: Int = 0)

internal fun verifiedAttachmentPrefix(file: RandomAccessFile, size: Long, hashes: List<String>, check: () -> Unit): AttachmentPrefix {
    var offset = 0L
    var chunks = 0
    file.seek(0)
    for (hash in hashes) {
        check()
        val count = minOf(NETWORK_CHUNK.toLong(), size - offset).toInt()
        if (count <= 0 || file.length() < offset + count) break
        val bytes = ByteArray(count)
        file.readFully(bytes)
        if (sha384(bytes).hex() != hash) break
        offset += count; chunks++
    }
    // Aligned ranges are retained but remain untrusted until the whole chunk matches.
    val tail = file.length() - offset
    val partial = if (file.length() < size && tail in 1 until NETWORK_CHUNK.toLong())
        tail.toInt() / 65536 * 65536 else 0
    file.setLength(offset + partial)
    file.seek(offset)
    return AttachmentPrefix(offset, chunks, partial)
}
