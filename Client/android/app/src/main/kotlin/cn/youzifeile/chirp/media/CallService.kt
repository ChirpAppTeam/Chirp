package cn.youzifeile.chirp.media

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.telecom.DisconnectCause
import androidx.core.app.ServiceCompat
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallException
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.ChirpException
import cn.youzifeile.chirp.data.ClientFailure
import cn.youzifeile.chirp.data.clientFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class CallService : Service() {
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val calls get() = (application as ChirpApplication).calls
    private var control: CallControlScope? = null
    private var monitor: RoomAudioMonitor? = null
    private var telecomHeld = false
    private var routeJob: Job? = null
    private var worker: Job? = null
    private var currentEntry: String? = null
    private var actionId: String? = null
    private var latestStartId = 0
    private var foreground = false
    private var usingMicrophone = false
    private var lastNotice: CallNotice? = null
    private var lastPosted = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == HANG_UP || intent?.action == MUTE_CALL) {
            val entry = calls.entryForAction(intent.identifier)
            if (entry != null) {
                if (intent.action == HANG_UP) calls.leaveEntry(entry) else calls.mute(entry)
            }
            if (worker == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val join = calls.claim(this, intent?.identifier)
        if (join == null) {
            if (worker == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        currentEntry = join.admission.entry
        actionId = join.actionId
        val job = jobs.launch(start = CoroutineStart.LAZY) {
            var error: ClientFailure? = null
            try {
                val audio = RoomAudioMonitor(this@CallService, calls.audio.state,
                    playbackInterrupted = { calls.interruptAudio(join) },
                    takenOver = { calls.interruptAudio(join, AUDIO_TAKEN_OVER) },
                    captureSilenced = { calls.captureSilenced(join) })
                monitor = audio
                audio.duringCall { openCall(join, audio) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: CallException) {
                error = ClientFailure(if (e.code == CallException.ERROR_CANNOT_HOLD_CURRENT_ACTIVE_CALL)
                    AUDIO_TAKEN_OVER else "CALL_SERVICE_UNAVAILABLE")
            } catch (e: Exception) {
                error = e.clientFailure("CALL_SERVICE_UNAVAILABLE")
            } finally {
                monitor = null
                telecomHeld = false
                retireNotification(join.admission.entry)
                foreground = false
                usingMicrophone = false
                lastNotice = null
                routeJob?.cancel()
                routeJob = null
                calls.finish(join, error)
                worker = null
                currentEntry = null
                actionId = null
                stopSelfResult(latestStartId)
            }
        }
        worker = job
        calls.bind(job)
        job.start()
        return START_NOT_STICKY
    }

    private suspend fun openCall(join: JoinRequest, audio: RoomAudioMonitor) {
        val manager = (application as ChirpApplication).telecom
        // Let Telecom keep the current route, especially for wired and Bluetooth headsets.
        // The platform only needs an application address, never the room or admission ID.
        val attributes = CallAttributesCompat(
            getString(R.string.app_name),
            Uri.fromParts("chirp", "voice", null),
            CallAttributesCompat.DIRECTION_OUTGOING,
            callCapabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE,
            // Core-Telecom 1.1.0 reads SDK_INT_FULL when this argument is non-null.
            isLogExcluded = if (Build.VERSION.SDK_INT >= 36 &&
                Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) true else null,
        )
        var remoteEnd = false
        fun current() = currentEntry == join.admission.entry && !join.releasing
        withTelecomCall<CallControlScope>(
            cleanup = (application as ChirpApplication).taskCleanup,
            register = { ready ->
                manager.addCall(
                    attributes,
                    onAnswer = {},
                    onDisconnect = {
                        withContext(Dispatchers.Main.immediate) {
                            remoteEnd = true
                            if (current()) calls.leaveEntry(join.admission.entry)
                        }
                    },
                    onSetActive = { withContext(Dispatchers.Main.immediate) {
                        // System focus alone must not reopen local playback or the microphone.
                        if (current()) telecomHeld = false
                    } },
                    onSetInactive = { withContext(Dispatchers.Main.immediate) {
                        if (current()) {
                            telecomHeld = true
                            calls.interruptAudio(join, AUDIO_TAKEN_OVER)
                        }
                    } },
                ) { ready(this) }
            },
            disconnected = { remoteEnd },
            disconnect = { it.disconnect(DisconnectCause(DisconnectCause.LOCAL)) },
        ) { active ->
            if (!current() || remoteEnd) return@withTelecomCall
            control = active
            try {
                startCallForeground(microphone = false)
                foreground = true
                val activation = withTimeoutOrNull(CALL_ACTION_TIMEOUT) { active.setActive() }
                    ?: throw ChirpException("CALL_SERVICE_UNAVAILABLE")
                if (activation is CallControlResult.Error) throw CallException(activation.errorCode)
                if (!current() || remoteEnd) return@withTelecomCall
                coroutineScope {
                    launch {
                        calls.audio.observeCallOutput { previous, output ->
                            if (current()) calls.outputChanged(join, previous, output)
                        }
                    }
                    launch { active.availableEndpoints.collect { calls.setEndpoints(join, it) } }
                    launch { active.currentCallEndpoint.collect { calls.setEndpoint(join, it) } }
                    launch { active.isMuted.collect { calls.setSystemMute(join, it) } }
                    launch {
                        calls.state.map { it.notification() }.distinctUntilChanged().collectLatest { notice ->
                            // Android can silently shed bursts of notify(). Coalesce
                            // presentation only. Type changes and mute are immediate.
                            if (notice == lastNotice) return@collectLatest
                            delay((lastPosted + 400 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                            if (current() && foreground && !remoteEnd && notice != lastNotice &&
                                calls.state.value.notification() == notice) updateNotification(notice)
                        }
                    }
                    calls.run(join, audio)
                }
            } finally {
                control = null
                routeJob?.cancel()
            }
        }
    }

    internal fun audioAvailable(entry: String) = currentEntry == entry && control != null &&
        monitor?.available() == true

    internal suspend fun acquireAudio(entry: String): Boolean {
        val active = control ?: return false
        if (!audioAvailable(entry)) return false
        if (telecomHeld) {
            if (active.setActive() !is CallControlResult.Success || control !== active) return false
            telecomHeld = false
        }
        return audioAvailable(entry)
    }

    internal fun route(endpoint: CallEndpointCompat) {
        val active = control ?: return
        val entryID = currentEntry ?: return
        if (routeJob?.isActive == true) return
        calls.setRouteChanging(entryID, true)
        routeJob = jobs.launch {
            try {
                val switched = withTimeoutOrNull(CALL_ACTION_TIMEOUT) {
                    if (active.requestEndpointChange(endpoint) !is CallControlResult.Success) return@withTimeoutOrNull false
                    val state = calls.state.first { state ->
                        state.entryID != entryID || state.phase == CallPhase.Leaving ||
                            state.endpoint?.identifier == endpoint.identifier || state.resolveOutput(endpoint, null) == null
                    }
                    state.entryID == entryID && state.endpoint?.identifier == endpoint.identifier &&
                        state.endpoint.type == endpoint.type
                }
                if (control === active && switched != true) calls.routeFailed(entryID)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (control === active) calls.routeFailed(entryID) }
            finally { calls.setRouteChanging(entryID, false) }
        }
    }

    internal fun microphoneActive(call: JoinRequest) = usingMicrophone && foreground && !telecomHeld &&
        actionId == call.actionId && control != null && !call.releasing

    internal fun promoteMicrophone(call: JoinRequest) {
        if (!foreground || telecomHeld || call.actionId != actionId || call.releasing || control == null)
            throw ChirpException("CALL_SERVICE_UNAVAILABLE")
        if (!usingMicrophone) startCallForeground(microphone = true)
    }

    internal fun demoteMicrophone() {
        if (foreground && usingMicrophone) startCallForeground(microphone = false)
    }

    // The collector is cancelled with the worker. Remove its actions on the
    // main thread as soon as the local media gate is closed, before slow
    // Telecom or gateway cleanup can leave a stale microphone notice visible.
    internal fun retireNotification(entry: String) {
        if (currentEntry != entry || !foreground) return
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foreground = false
            usingMicrophone = false
            lastNotice = null
        } catch (_: RuntimeException) {
            // Retry at final teardown. A system-service failure cannot block
            // the room release or leave the worker bound to this admission.
        }
    }

    private fun startCallForeground(microphone: Boolean) {
        if (!foreground) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(
                CALL_CHANNEL, getString(R.string.call_channel), NotificationManager.IMPORTANCE_LOW,
            ))
        }
        val state = calls.state.value
        // A manual promotion precedes publication of the new UI snapshot.
        val notice = (if (microphone) state.copy(micRequested = true) else state).notification()
        val notification = notice.build(this, checkNotNull(actionId))
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
            (if (microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        ServiceCompat.startForeground(this, CALL_NOTICE, notification, type)
        lastPosted = SystemClock.elapsedRealtime()
        lastNotice = notice
        usingMicrophone = microphone
    }

    // Android exempts self-managed CallStyle notifications from POST_NOTIFICATIONS.
    // This method only updates the foreground notification of an active Telecom call.
    // https://developer.android.com/develop/ui/views/notifications/notification-permission#exemptions
    @SuppressLint("NotificationPermission")
    private fun updateNotification(notice: CallNotice) {
        val id = actionId ?: return
        // Update the existing self-managed CallStyle notification without changing
        // the service's microphone type or requesting foreground access again.
        try {
            getSystemService(NotificationManager::class.java).notify(CALL_NOTICE, notice.build(this, id))
            lastPosted = SystemClock.elapsedRealtime()
            lastNotice = notice
        } catch (_: SecurityException) {
            // A notification policy change must not interrupt an ongoing call.
        }
    }

    override fun onDestroy() {
        jobs.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        (application as ChirpApplication).finishRemovedTask()
        super.onTaskRemoved(rootIntent)
    }
}
