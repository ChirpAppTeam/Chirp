package cn.youzifeile.chirp.media

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/** An isolated picker document backed by a file under the test cache. No device provider is registered. */
internal open class FixtureDocument(val file: File) : ContentProvider() {
    var size: Long? = null
    var name = file.name
    var mime = "text/plain"
    var opens = 0
    var onOpen: () -> Unit = {}
    var onQuery: (CancellationSignal?) -> Unit = {}
    val resolver: ContentResolver = ContentResolver.wrap(this)
    override fun onCreate() = true
    override fun getType(uri: Uri) = mime
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    private fun metadata(signal: CancellationSignal?): MatrixCursor {
        onQuery(signal)
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any?>(name, size))
        }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        args: Array<out String>?, sortOrder: String?) = metadata(null)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        args: Array<out String>?, sortOrder: String?, cancellationSignal: CancellationSignal?) =
        metadata(cancellationSignal)
    override fun query(uri: Uri, projection: Array<out String>?, queryArgs: Bundle?,
        cancellationSignal: CancellationSignal?) = metadata(cancellationSignal)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        opens++
        onOpen()
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }
}
