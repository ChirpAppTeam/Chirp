package cn.youzifeile.chirp.data

import kotlinx.coroutines.CompletableDeferred

/** Hold the applicant's first report so a fast join cannot race the waiting-room
 * isolation assertions. No payload, response or server state is synthesized. */
internal class AdmissionGate(private val api: Gateway) : Gateway by api {
    private val release = CompletableDeferred<Unit>()
    fun proceed() { release.complete(Unit) }
    override suspend fun post(path: String, body: Fields): Any? {
        if (path == "/room/group/report") release.await()
        return api.post(path, body)
    }
}
