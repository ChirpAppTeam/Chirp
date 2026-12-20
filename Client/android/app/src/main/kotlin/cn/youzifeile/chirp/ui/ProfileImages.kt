package cn.youzifeile.chirp.ui

import android.graphics.Bitmap
import android.util.LruCache
import cn.youzifeile.chirp.data.interruption
import cn.youzifeile.chirp.data.Profile
import cn.youzifeile.chirp.media.PreparedAvatar
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Owned by one login. The main dispatcher serializes lookups, pruning and completion. */
internal class ProfileImages(
    parent: CoroutineScope,
    private val sessionOwner: String,
    private val load: suspend (Profile) -> ByteArray,
    private val onOwnAvatar: ((Profile, ByteArray) -> Unit)? = null,
) {
    private data class Key(val member: String, val revision: String)

    private val scope = CoroutineScope(SupervisorJob(parent.coroutineContext[Job]) + Dispatchers.Main.immediate)
    private val pending = mutableMapOf<Key, Deferred<Bitmap?>>()
    private val fetched = mutableSetOf<Key>()
    private val invalidImages = mutableSetOf<Key>()
    private val slots = Semaphore(2)
    private val snapshot = MutableStateFlow(0L)
    private var preload: Job? = null
    private val images = object : LruCache<Key, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }

    suspend fun get(profile: Profile): Bitmap? = withContext(Dispatchers.Main.immediate) {
        val key = Key(profile.id, profile.avatarRevision ?: return@withContext null)
        images.get(key)?.let { return@withContext it }
        if (key in invalidImages) return@withContext null
        val download = pending[key] ?: scope.async {
            suspend fun fetch(): Bitmap? {
                val data = slots.withPermit { load(profile) }
                val bitmap = withContext(Dispatchers.Default) { PreparedAvatar.decodeStored(data) }
                if (bitmap == null) invalidImages.add(key)
                else if (profile.id == sessionOwner) onOwnAvatar?.invoke(profile, data.copyOf())
                return bitmap
            }
            for (attempt in 1..2) {
                try {
                    return@async fetch()?.also { images.put(key, it); fetched.add(key) }
                } catch (e: IOException) {
                    if (!e.interruption) throw e
                    delay(500L * attempt)
                }
            }
            fetch()?.also { images.put(key, it); fetched.add(key) }
        }.also { job ->
            pending[key] = job
            job.invokeOnCompletion { if (pending[key] === job) pending.remove(key) }
        }
        download.await()
    }

    suspend fun forDisplay(profile: Profile): Bitmap? = forDisplay(profile) {}

    suspend fun forDisplay(profile: Profile, retrying: () -> Unit): Bitmap? {
        while (scope.isActive) {
            val revision = snapshot.value
            try { return get(profile) }
            catch (e: IOException) {
                if (!e.interruption) throw e
                retrying()
                // The visible avatar retries after the next complete directory snapshot.
                snapshot.first { it != revision }
            }
        }
        return null
    }

    fun retain(profiles: List<Profile>) {
        val keys = profiles.mapNotNull { p -> p.avatarRevision?.let { Key(p.id, it) } }.toSet()
        images.snapshot().keys.filterNot(keys::contains).forEach(images::remove)
        pending.keys.filterNot(keys::contains).forEach { pending.remove(it)?.cancel() }
        fetched.retainAll(keys)
        invalidImages.retainAll(keys)
        snapshot.value++
        preload?.cancel()
        val missing = profiles.filter { profile -> profile.avatarRevision?.let {
            val key = Key(profile.id, it)
            key !in fetched && key !in invalidImages
        } == true }.sortedByDescending { it.id == sessionOwner }
        if (missing.isEmpty()) return
        preload = scope.launch {
            val queue = missing.iterator()
            repeat(minOf(4, missing.size)) {
                launch {
                    while (queue.hasNext()) {
                        try { get(queue.next()) }
                        catch (_: IOException) { /* The next snapshot schedules another read. */ }
                    }
                }
            }
        }
    }

    fun close() {
        scope.cancel()
        snapshot.value++
        images.evictAll()
        fetched.clear()
        invalidImages.clear()
    }
}
