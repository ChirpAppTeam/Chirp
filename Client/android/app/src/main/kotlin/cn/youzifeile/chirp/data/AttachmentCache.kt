package cn.youzifeile.chirp.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only sealed data goes here. A new process cannot recover the keys. */
internal class AttachmentCache(cacheDir: File) {
    private val root = File(cacheDir, LocalStorage.ATTACHMENTS)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var ready = false
    private val startup = io.launch { ready = removeTree(root) }
    val unavailable get() = startup.isCompleted && !ready
    private val live = ConcurrentHashMap.newKeySet<File>()
    private val retiring = mutableSetOf<Job>()
    private val removal = Mutex()

    /** Never enumerate a linked directory, including a leftover from an earlier process. */
    private fun removeTree(dir: File): Boolean = try {
        val path = dir.toPath()
        if (!Files.notExists(path, NOFOLLOW_LINKS)) {
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
        true
    } catch (_: IOException) { false }
      catch (_: SecurityException) { false }

    private fun directory(dir: File) {
        if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) dir.mkdir()
        verify(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS), "ATTACHMENT_CACHE_FAILED")
    }

    fun lease() = AttachmentLease(File(root, UUID.randomUUID().toString()).also { live.add(it) })

    suspend fun prepare(lease: AttachmentLease) = withContext(Dispatchers.IO) {
        startup.join()
        removal.withLock {
            verify(ready, "ATTACHMENT_CACHE_FAILED")
            verify(lease.directory in live && lease.active(), "ATTACHMENT_CLEARED")
            directory(root)
            directory(lease.directory)
        }
    }

    /** Revoke access synchronously. No task may recreate a file after this directory is removed. */
    fun clean(lease: AttachmentLease, stopped: Job) {
        lease.close()
        val task = io.launch(start = CoroutineStart.LAZY) {
            stopped.join()
            startup.join()
            removal.withLock {
                live.remove(lease.directory)
                // A user-initiated clear retries and checks any failed deletions.
                if (Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) removeTree(lease.directory)
            }
        }
        synchronized(retiring) { retiring.add(task) }
        task.invokeOnCompletion { synchronized(retiring) { retiring.remove(task) } }
        task.start()
    }

    suspend fun bytes() = withContext(Dispatchers.IO) {
        startup.join()
        removal.withLock {
            verify(ready, "ATTACHMENT_CACHE_FAILED")
            if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return@withLock 0L
            verify(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS), "ATTACHMENT_CACHE_FAILED")
            var size = 0L
            // Transfers can complete, rename or discard partial files during enumeration.
            Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) size += attrs.size()
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (exc !is java.nio.file.NoSuchFileException) throw exc
                    return FileVisitResult.CONTINUE
                }
            })
            size
        }
    }

    suspend fun clearIdle() = withContext(Dispatchers.IO) {
        startup.join()
        // A system document provider can stall a read. Keep the retired lease inaccessible
        // and let cleanup finish asynchronously, without reporting a premature success.
        val pending = synchronized(retiring) { retiring.toList() }
        withTimeoutOrNull(35_000) { pending.joinAll() } ?: invalid("ATTACHMENT_CACHE_FAILED")
        removal.withLock {
            if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) {
                ready = removeTree(root)
                verify(ready, "ATTACHMENT_CACHE_FAILED")
            } else {
                val children = root.listFiles() ?: invalid("ATTACHMENT_CACHE_FAILED")
                for (child in children) {
                    if (child !in live) verify(removeTree(child), "ATTACHMENT_CACHE_FAILED")
                }
                ready = true
            }
        }
    }
}
