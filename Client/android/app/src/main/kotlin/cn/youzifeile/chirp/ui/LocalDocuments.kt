package cn.youzifeile.chirp.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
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

internal fun isValidStoredAvatar(bytes: ByteArray): Boolean {
    if (bytes.size !in 1..SavedAvatar.MAX_AVATAR_BYTES) return false
    val bitmap = PreparedAvatar.decodeStored(bytes) ?: return false
    bitmap.recycle()
    return true
}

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

/** Read back the saved 20-character plain-text recovery password without BOM or line breaks. */
internal suspend fun ContentResolver.readPasswordFile(uri: Uri): ByteArray =
    documentIO { access ->
        verify(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank(), "DOCUMENT_UNAVAILABLE")
        access.read(this, uri) { it.readNBytes(65) }.also {
            if (!isGeneratedPasswordBytes(it)) {
                it.fill(0)
                invalid("BACKUP_PASSWORD_MISMATCH")
            }
        }
    }

/** Query the user-visible filename reported by the system document provider, falling back safely. */
internal suspend fun ContentResolver.documentDisplayName(uri: Uri, fallback: String): String =
    runCatching {
        documentIO { access ->
            query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, access.signal)?.use { cursor ->
                if (!cursor.moveToFirst()) null else {
                    val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (col < 0) null else cursor.getString(col)
                }
            }
        }
    }.getOrNull()?.let { raw ->
        buildString {
            for (c in raw) {
                if (!c.isISOControl() && !c.bidiControl() && c !in "\u2028\u2029") append(c)
            }
        }.trim().take(255)
    }?.takeIf { it.isNotEmpty() } ?: fallback
