package cn.youzifeile.chirp.data

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** A cloud provider may be fetching a remote document. Stop both the outstanding provider
 * request and any already opened pipe, without making a Binder call on the main thread. */
internal class DocumentAccess {
    val signal = CancellationSignal()
    private val stream = AtomicReference<Closeable?>()

    fun cancel() {
        Dispatchers.IO.asExecutor().execute {
            runCatching { signal.cancel() }
            runCatching { stream.getAndSet(null)?.close() }
        }
    }

    fun <S : Closeable, T> use(resource: S, block: (S) -> T): T = resource.use {
        stream.set(it)
        try {
            signal.throwIfCanceled()
            block(it)
        } finally { stream.compareAndSet(it, null) }
    }

    fun <T> read(resolver: ContentResolver, uri: Uri, block: (InputStream) -> T): T {
        signal.throwIfCanceled()
        val file = resolver.openAssetFileDescriptor(uri, "r", signal) ?: invalid("DOCUMENT_UNAVAILABLE")
        return file.use { use(it.createInputStream(), block) }
    }
}

// A transfer can touch two independent stores in one operation. Preserve the
// most specific failure, including protocol and lease errors (also IOExceptions).
internal inline fun <T> fileOperation(failure: String, block: () -> T): T =
    try { block() }
    catch (e: ChirpException) { throw e }
    catch (_: IOException) { invalid(failure) }
    catch (_: SecurityException) { invalid(failure) }

internal suspend fun <T> documentIO(block: (DocumentAccess) -> T): T =
    withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { result ->
            val access = DocumentAccess()
            result.invokeOnCancellation { access.cancel() }
            if (result.isActive) result.resumeWith(runCatching {
                fileOperation("DOCUMENT_UNAVAILABLE") { block(access) }
            })
        }
    }
