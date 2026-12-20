package cn.youzifeile.chirp.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** All operations run under the owning ActiveAccount's update mutex. A verified
 * read can advance the floor independently of a later failure to publish or edit. */
internal class TrustSync(
    private val api: Gateway, private val owner: DeviceRef, private val key: ByteArray,
    private val pins: Pins, private val invalidate: () -> Unit,
) {
    private var accepted = TrustSnapshot()

    private suspend fun accept(
        body: Any?, request: Fields? = null, publish: (TrustSnapshot) -> Unit = {},
        pinning: Boolean = false,
    ): TrustSnapshot = commitAuthorization {
        val next = try {
            val row = body.obj()
            if (request != null) {
                verify(row.long("version") == request.long("version") + 1 &&
                    row.bin("sealed").contentEquals(request.bin("sealed")), "TRUST_SYNC_INVALID")
            }
            key.copyOf().using { secret ->
                withContext(Dispatchers.Default) {
                    pins.acceptTrust(api.site, owner, secret, row, accepted)
                }
            }
        } catch (e: Exception) {
            // Keep an independent, still authorized call on its original
            // persisted view. Invalid signatures, rollback and corruption
            // still invalidate the login, including during room preparation.
            if (!pinning || e !is ChirpException || e.code != "VAULT_UNAVAILABLE") invalidate()
            throw e
        }
        accepted = next
        publish(next)
        next
    }

    suspend fun read(publish: (TrustSnapshot) -> Unit = {}, pinning: Boolean = false): TrustSnapshot {
        val body = try { api.post("/sync/get") }
        catch (e: Exception) {
            if (e !is CancellationException && !e.interruption) invalidate()
            throw e
        }
        return accept(body, publish = publish, pinning = pinning)
    }

    /** Compare against a fresh authenticated view on every attempt. Only a definite
     * 409 permits another put. A timeout may be a successful commit. */
    suspend fun change(
        check: () -> Unit,
        publish: (TrustSnapshot) -> Unit,
        recheck: suspend () -> Unit = {},
        expectedVersion: Long? = null,
        pinning: Boolean = false,
        beforePut: () -> Unit = {},
        edit: (TrustBook) -> TrustBook,
    ): Long {
        suspend fun load(): TrustSnapshot {
            check()
            return read(publish, pinning)
        }
        repeat(3) {
            val base = load()
            verify(expectedVersion == null || base.version == expectedVersion, "TRUST_CHANGED")
            check()
            recheck()
            check()
            // A signed peer check reads the book again before advancing history.
            if (base.version != accepted.version) return@repeat
            val next = if (pinning) withContext(Dispatchers.Default) { edit(base.book) } else edit(base.book)
            if (base.book == next) {
                check()
                return base.version
            }
            val request = key.copyOf().using { secret ->
                withContext(Dispatchers.Default) { base.seal(api.site, owner, secret, next) }
            }
            currentCoroutineContext().ensureActive()
            check()
            // Resolve the submitted bytes even if the originating dialog closes.
            // Each transport call still has its own timeout. Never hold a media lock.
            beforePut()
            val result = withContext(NonCancellable) {
                var uncertain: Exception? = null
                val receipt = try { api.post("/sync/put", request) }
                catch (e: Exception) {
                    if (e is ChirpException && e.status == 409 && e.code == "CONFLICT") return@withContext null
                    if (!e.interruption && e !is CancellationException && e.clientFailure().code != "INVALID_RESPONSE") throw e
                    uncertain = e
                    null
                }
                if (uncertain == null) accept(receipt, request, pinning = pinning)
                val fresh = read(publish, pinning)
                if (uncertain != null && fresh.version == base.version) throw uncertain
                verify(fresh.version == base.version + 1 && fresh.digest == sha384(request.bin("sealed")).hex(),
                    "TRUST_CHANGED")
                fresh.version
            }
            currentCoroutineContext().ensureActive()
            check()
            if (result != null) return result
            // An explicit deletion is a one-shot confirmation, never a merge.
            if (expectedVersion != null) {
                load()
                invalid("TRUST_CHANGED")
            }
        }
        load()
        invalid("TRUST_CHANGED")
    }
}
