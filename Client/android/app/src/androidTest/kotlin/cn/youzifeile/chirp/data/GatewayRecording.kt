package cn.youzifeile.chirp.data

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.*
import cn.youzifeile.chirp.ui.hasLocalAccess
import kotlinx.coroutines.*
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes

/** Opt-in, loopback gateway and a disposable AVD only. Never read, log or persist PCM. */
internal suspend fun verifyGatewayRecording(
    context: Context, user: GatewayIntegrationTest.User, listener: GatewayIntegrationTest.User?,
    report: (String) -> Unit, rotation: Boolean, mixed: TrioLink? = null,
    peer: suspend CoroutineScope.() -> GroupSession,
) {
    check(context.hasLocalAccess() &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    val app = context.applicationContext as ChirpApplication
    val calls = app.calls
    val phone = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
    val microphone = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    fun service() = calls.field("service") as CallService
    fun media() = calls.field("media") as RoomMedia
    fun input(): AudioRecord? {
        val monitor = media().field("audioMonitor") as RoomAudioMonitor
        return monitor.captureModule?.let(ChirpAudioDeviceRoutes::recordingSource)
    }
    fun transmitting(): Boolean {
        if (!calls.state.value.micOn || !media().micOn) return false
        val sender = media().field("tx") as? NativeVoice.Frame ?: return false
        return sender.sample()?.first != null && input()?.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
            calls.audio.state.value.applied && calls.audio.state.value.reading.processing &&
            service().foregroundServiceType == (phone or microphone)
    }
    fun stopped() = !calls.state.value.wantsMic && !media().micOn && input() == null &&
        service().foregroundServiceType == phone && media().field("tx") == null
    suspend fun await(step: String, check: () -> Boolean) {
        val ready = withTimeoutOrNull(20_000) {
            while (!check()) {
                val s = calls.state.value
                check(s.failure == null && s.entryID != null) { "Call failed during $step: ${s.failure?.code}" }
                delay(30)
            }
            true
        }
        check(ready == true) {
            val s = calls.state.value
            "Recording timeout $step ${s.phase} members=${s.members.size} waiting=${s.waiting.size} " +
                "wanted=${s.wantsMic} on=${s.micOn} held=${s.held} capture=${input() != null} fgs=${service().foregroundServiceType}"
        }
    }
    val main = Dispatchers.Main.immediate
    ActivityScenario.launch(ComponentActivity::class.java).use { host ->
        try {
            withContext(main) {
                calls.foreground(true)
                suspend fun join(): Admission {
                    val room = user.api.lobby(user.device.account).rooms.single { it.id == "friends" }
                    val trust = user.trust()
                    val choice = CallMicrophone(user.api, room.id).also(calls::expect)
                    val place = checkNotNull(calls.join(user.api, user.device,
                        user.api.preflight(room.id, ""), { room }, choice, { trust }))
                    user.session.trustChanged = { calls.group?.updateTrust(it) }
                    user.session.roomDevices = { calls.group?.protectedDevices().orEmpty() }
                    await("recorder", ::transmitting)
                    check(choice.established)
                    report("recording-live")
                    return place
                }
                if (mixed != null) {
                    val monitor = user.session.monitor(this) { throw it }
                    try {
                        join()
                        mixedRecording(app, user, mixed, media(), ::transmitting, ::stopped, report)
                    } finally { monitor.cancelAndJoin() }
                    return@withContext
                }
                if (rotation) {
                    checkNotNull(listener)
                    peer().use { b ->
                        b.start()
                        withTimeout(20_000) { while (!b.permitted) { check(!b.stopped); delay(40) } }
                        val renewal = launch {
                            while (isActive) {
                                delay(18_000)
                                calls.group?.let { user.refreshTrust(it) }
                                listener.refreshTrust(b)
                            }
                        }
                        try {
                            verifyRecordingRotation(app, b, ::input, ::transmitting, report) {
                                join()
                                media()
                            }
                        } finally { renewal.cancelAndJoin() }
                        b.withdraw()
                    }
                    return@withContext
                }
                val place = join()
                val room = checkNotNull(calls.state.value.room)
                check(calls.state.value.members.single().author.own)
                calls.listen(false)
                check(calls.state.value.microphoneNotice == R.string.mic_still_on && transmitting())
                val initial = checkNotNull(calls.group?.active)
                peer().use { b ->
                    b.start()
                    await("pair") { check(!b.stopped); b.permitted && calls.group?.active == b.active && b.active != initial && transmitting() }
                    b.withdraw()
                }
                await("rebuild") { calls.group?.activeMembers?.size == 1 && calls.group?.active != initial && transmitting() }
                check(calls.state.value.entryID == place.entry && !calls.state.value.listening)
                report("recording-rebuild")
                val action = app.getSystemService(NotificationManager::class.java).activeNotifications
                    .single { it.id == CALL_NOTICE }.notification.actions.single { it.title == app.getString(R.string.mute) }
                action.actionIntent.send()
                await("notification", ::stopped)
                peer().use { b ->
                    b.start()
                    await("muted-pair") { check(!b.stopped); b.permitted && calls.group?.active == b.active && stopped() }
                    b.withdraw()
                }
                await("muted-rebuild") { calls.group?.permitted == true && calls.group?.activeMembers?.size == 1 && stopped() }
                report("recording-muted")
                calls.openMicrophone(place.entry, calls.state.value.microphoneRevision)
                await("manual", ::transmitting)
                val owner = calls.field("request") as JoinRequest
                calls.setSystemMute(owner, true)
                calls.setSystemMute(owner, false)
                await("system", ::stopped)
                val cancelled = calls.state.value.microphoneRevision
                calls.openMicrophone(place.entry, cancelled)
                calls.mute(place.entry)
                calls.openMicrophone(place.entry, cancelled)
                delay(800)
                await("cancel", ::stopped)
                calls.openMicrophone(place.entry, calls.state.value.microphoneRevision)
                await("before-input", ::transmitting)
                calls.audio.chooseInput(checkNotNull(input()?.routedDevice).id)
                await("input", ::stopped)
                calls.audio.chooseInput(0)
                check(stopped())
                calls.openMicrophone(place.entry, calls.state.value.microphoneRevision)
                calls.interruptAudio(owner, AUDIO_TAKEN_OVER)
                await("held", ::stopped)
                calls.resume()
                await("unheld") { calls.state.value.live && stopped() }
                calls.openMicrophone(place.entry, calls.state.value.microphoneRevision)
                await("resume", ::transmitting)
                check(calls.leaveAndWait(place))
                val next = CallMicrophone(user.api, room.id).also(calls::expect)
                val refreshed = user.trust()
                val newPlace = checkNotNull(calls.join(user.api, user.device,
                    user.api.preflight(room.id, ""), { room }, next, { refreshed }))
                check(newPlace.entry != place.entry)
                await("rejoin", ::transmitting)
                action.actionIntent.send()
                delay(500)
                check(calls.state.value.entryID == newPlace.entry && transmitting())
                report("recording-manual")
                calls.foreground(false, stopped = true)
            }
            if (rotation || mixed != null) return
            host.moveToState(Lifecycle.State.CREATED)
            delay(500)
            withContext(main) { check(transmitting()) }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val power = app.getSystemService(PowerManager::class.java)
            val lock = app.getSystemService(KeyguardManager::class.java)
            fun shell(command: String) {
                ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
            }
            try {
                shell("input keyevent KEYCODE_SLEEP")
                withContext(main) {
                    await("lock") { !power.isInteractive && stopped() }
                    check(calls.state.value.live)
                }
            } finally {
                shell("input keyevent KEYCODE_WAKEUP")
            }
            // The API 37 emulator can leave the swipe screen above ActivityScenario.
            // Never unlock a credential-protected device. Wait for real visibility.
            withTimeout(5_000) { while (!power.isInteractive) delay(50) }
            if (!lock.isDeviceSecure) shell("wm dismiss-keyguard")
            withTimeout(5_000) { while (lock.isKeyguardLocked) delay(50) }
            delay(500)
            withContext(main) { check(stopped() && calls.state.value.live) }
            host.moveToState(Lifecycle.State.RESUMED)
            withContext(main) {
                calls.foreground(true)
                check(stopped())
            }
            report("recording-locked")
        } finally {
            withContext(NonCancellable + main) {
                calls.foreground(false, stopped = true)
                try { check(calls.leaveAndWait()) } finally { calls.endSession(user.api) }
            }
        }
    }
}
