package cn.youzifeile.chirp.ui

import android.content.ContentResolver
import android.net.Uri
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.PreparedAvatar

/** Close a picker or cloud-provider stream before decoding. A failed read and an
 * unsupported image need different recovery actions, even when both throw IOException. */
internal suspend fun <T> ContentResolver.decodePickedImage(
    uri: Uri, readLimit: Int, invalidImage: String, decode: (ByteArray) -> T,
): T = documentIO { access ->
    verify(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank(), "DOCUMENT_UNAVAILABLE")
    access.read(this, uri) { it.readNBytes(readLimit) }.using { image ->
        access.signal.throwIfCanceled()
        fileOperation(invalidImage) { decode(image) }
    }
}

internal suspend fun ContentResolver.readAvatar(uri: Uri) =
    decodePickedImage(uri, PreparedAvatar.FILE_LIMIT, "AVATAR_INVALID", PreparedAvatar::prepare)

internal suspend fun ContentResolver.saveDocument(uri: Uri, data: ByteArray) =
    documentIO { access ->
        verify(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank(), "DOCUMENT_UNAVAILABLE")
        val file = openAssetFileDescriptor(uri, "wt", access.signal) ?: invalid("DOCUMENT_UNAVAILABLE")
        file.use { access.use(it.createOutputStream()) { output -> output.write(data) } }
    }

internal suspend fun ContentResolver.readBackup(uri: Uri): ByteArray =
    documentIO { access ->
        verify(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank(), "DOCUMENT_UNAVAILABLE")
        access.read(this, uri) { it.readNBytes(4097) }.also {
            if (it.size !in 1..4096) {
                it.fill(0)
                invalid("BACKUP_INVALID")
            }
        }
    }
