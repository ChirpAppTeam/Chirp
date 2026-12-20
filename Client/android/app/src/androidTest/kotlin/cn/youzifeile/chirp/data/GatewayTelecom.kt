package cn.youzifeile.chirp.data

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.core.telecom.CallEndpointCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.media.Admission
import cn.youzifeile.chirp.media.CALL_CHANNEL
import cn.youzifeile.chirp.media.CALL_NOTICE
import cn.youzifeile.chirp.media.CallPhase
import cn.youzifeile.chirp.media.CallMicrophone
import cn.youzifeile.chirp.media.MicrophoneAccess
import cn.youzifeile.chirp.media.CallState
import cn.youzifeile.chirp.media.ReleasedPlace
import cn.youzifeile.chirp.media.RoomTrust
import cn.youzifeile.chirp.media.leaveRoom
import cn.youzifeile.chirp.media.preflight
import cn.youzifeile.chirp.media.requireNoCapturePermission
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test

/** Self-managed calls to the loopback room only. Never open the dialer or grant recording permission. */
internal suspend fun verifyGatewayTelecom(
    context: Context, user: GatewayIntegrationTest.User, report: (String) -> Unit,
) = withTimeout(80_000) {
    val app = context.applicationContext as ChirpApplication
    val calls = app.calls
    val notifications = app.getSystemService(NotificationManager::class.java)
    val main = Dispatchers.Main.immediate
    requireNoCapturePermission(context)
    check(calls.state.value.phase == CallPhase.Idle)

    fun notice(): Notification? = notifications.activeNotifications
        .singleOrNull { it.id == CALL_NOTICE && it.notification.channelId == CALL_CHANNEL }?.notification

    suspend fun join(first: Boolean = false): CallState = withContext(main) {
        val trust = user.trust()
        val room = user.api.lobby(user.device.account).rooms.single { it.id == "friends" }
        check(room.occupied == 0 && !room.hasPlace)
        val mic = CallMicrophone(user.api, room.id).also(calls::expect)
        checkNotNull(calls.join(user.api, user.device, user.api.preflight(room.id, ""), { room }, mic, { trust }))
        val ready = withTimeoutOrNull(20_000) {
            calls.state.first {
                it.entryID == null || it.failure != null ||
                    it.live && !it.routeChanging && it.endpoint != null && it.endpoints.isNotEmpty() &&
                    (if (first) it.permission != null else !it.wantsMic)
            }
        } ?: calls.state.value
        if (first) {
            val ticket = checkNotNull(ready.permission) {
                "Telecom ticket missing (live=${ready.live}, wanted=${ready.wantsMic}, " +
                    "held=${ready.held}, muted=${ready.systemMuted}, routes=${ready.endpoints.size}, " +
                    "changing=${ready.routeChanging}, unavailable=${ready.failure?.code == "MICROPHONE_UNAVAILABLE"})"
            }
            check(ticket.automatic && calls.mayAsk(ticket) && !ready.micOn)
            calls.permissionResult(ticket, MicrophoneAccess.Denied)
            calls.permissionResult(ticket, MicrophoneAccess.Granted)
        }
        val state = calls.state.value
        val service = calls.javaClass.getDeclaredField("service").apply { isAccessible = true }.get(calls) as android.app.Service
        check(service.foregroundServiceType == android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        check(state.permission == null)
        check(state.live && state.chatVisible && state.failure == null && state.listening && !state.wantsMic) {
            "Call did not start: ${state.phase} / ${state.failure?.code}, held=${state.held}, " +
                "chat=${state.chatVisible}, media=${state.connectingMedia}, delayed=${state.audioStartDelayed}"
        }
        val selected = state.endpoint
        check(selected != null && state.resolveOutput(selected, null) != null && !state.routeChanging) {
            "Missing system output: current=${state.endpoint?.type}, " +
                "routes=${state.endpoints.map { it.type }}, changing=${state.routeChanging}, " +
                "matches=${state.endpoints.count { it.identifier == state.endpoint?.identifier }}"
        }
        requireNoCapturePermission(context)
        state
    }

    suspend fun toggle(from: CallState): CallState = withContext(main) {
        val target = checkNotNull(from.alternateBuiltInOutput())
        calls.route(target, checkNotNull(from.endpoint))
        val changed = withTimeout(8_000) {
            calls.state.first { !it.routeChanging }
        }
        check(changed.endpoint?.identifier == target.identifier && changed.live && !changed.wantsMic &&
            changed.failure == null && changed.listening == from.listening && changed.entryID == from.entryID)
        changed
    }

    suspend fun hangupAction(status: Int = R.string.microphone_off): PendingIntent {
        fun matches() = notice()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == app.getString(status)
        withTimeoutOrNull(5_000) { while (!matches()) delay(40) }
        val call = checkNotNull(notice()) { "Missing active call notification" }
        check(matches()) { "Stale call notification" }
        check(call.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.call_notice_title))
        check(call.category == Notification.CATEGORY_CALL)
        check(call.extras.getInt(Notification.EXTRA_CALL_TYPE) == Notification.CallStyle.CALL_TYPE_ONGOING)
        check(call.visibility == Notification.VISIBILITY_PRIVATE)
        check(call.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 && call.flags and Notification.FLAG_ONGOING_EVENT != 0)
        check(call.contentIntent.isImmutable && call.contentIntent.isActivity)
        val action = call.actions.single().actionIntent
        check(action.isImmutable && action.isService && action.creatorPackage == context.packageName)
        return action
    }

    suspend fun leave(action: PendingIntent) {
        val admission = withContext(main) { checkNotNull(calls.admission) }
        action.send()
        val result = withTimeout(12_000) { calls.state.first { it.entryID == null } }
        check(result.phase == CallPhase.Idle && result.failure == null)
        withTimeout(5_000) { while (notice() != null) delay(40) }
        check(user.api.leaveRoom(admission) == ReleasedPlace.absent)
        requireNoCapturePermission(context)
    }

    ActivityScenario.launch(ComponentActivity::class.java).use { host ->
        try {
            withContext(main) { calls.foreground(true) }
            val first = join(first = true)
            val previous = hangupAction()
            if (first.endpoints.size == 1) {
                // Stock AVDs can expose only the speaker. Never fabricate a receiver route.
                val speaker = first.endpoints.single()
                check(speaker.type == CallEndpointCompat.TYPE_SPEAKER && first.alternateBuiltInOutput() == null)
                withContext(main) {
                    calls.listen(false)
                    calls.route(speaker, speaker)
                    val paused = calls.state.value
                    check(!paused.routeChanging && !paused.listening && paused.endpoint == first.endpoint && !paused.wantsMic)
                }
                report("telecom-routes speaker-only")
            } else {
                val changed = toggle(first)
                withContext(main) { calls.listen(false) }
                val back = toggle(calls.state.value)
                check(!back.listening && back.endpoint?.identifier == first.endpoint?.identifier &&
                    changed.endpoint?.identifier != back.endpoint?.identifier)
                report("telecom-routes switched")
            }
            check(hangupAction(R.string.listening_paused) == previous)
            withContext(main) { calls.listen(true) }
            check(hangupAction() == previous)
            host.moveToState(Lifecycle.State.CREATED)
            try {
                check(hangupAction() == previous)
                leave(previous)
            } finally { host.moveToState(Lifecycle.State.RESUMED) }
            var last = first
            var oldAction = previous
            // Include consecutive foreground transitions in addition to the background hangup.
            repeat(3) {
                val next = join()
                val current = hangupAction()
                check(next.entryID != last.entryID && current != oldAction)
                // A delayed action for the previous admission cannot end the new call.
                oldAction.send()
                delay(500)
                check(calls.state.value.entryID == next.entryID && calls.state.value.live)
                check(hangupAction() == current)
                leave(current)
                last = next
                oldAction = current
            }
            report("telecom-rejoin")
            withContext(main) {
                for (action in ReleaseAction.entries) verifyWithdrawal(app, user, action)
            }
            report("telecom-release")
        } finally {
            withContext(NonCancellable + main) {
                calls.foreground(false, stopped = true)
                try { check(calls.leaveAndWait()) }
                finally { calls.endSession(user.api) }
            }
        }
    }
}

private enum class ReleaseAction { Switch, LostReply, CancelSwitch, CancelRequest, Leave, SignOut }

/** The loopback gateway actually receives the release. Delay its reply until
 * the old UI has either kept waiting, cancelled, or discarded the session. */
private suspend fun verifyWithdrawal(app: ChirpApplication, user: GatewayIntegrationTest.User, action: ReleaseAction) =
    withTimeout(16_000) {
        val sent = CompletableDeferred<Unit>()
        val deliver = CompletableDeferred<Unit>()
        val connection = object : Gateway by user.api {
            override suspend fun post(path: String, body: Fields): Any? {
                val reply = user.api.post(path, body)
                if (path == "/room/leave") {
                    sent.complete(Unit)
                    deliver.await()
                    if (action != ReleaseAction.Switch) throw IOException("Test loss of leave acknowledgement")
                }
                return reply
            }
        }
        val calls = app.calls
        val trust = user.trust()
        val room = user.api.lobby(user.device.account).rooms.single { it.id == "friends" }
        try {
            val mic = CallMicrophone(connection, room.id).also(calls::expect)
            val current = checkNotNull(calls.join(connection, user.device, connection.preflight(room.id, ""), { room }, mic, { trust }))
            if (action != ReleaseAction.CancelRequest) {
                val active = calls.state.first { it.live || it.entryID != current.entry }
                check(active.live && active.entryID == current.entry)
                val wrong = current.copy(entry = if (current.entry.startsWith("00")) "ff".repeat(32) else "00".repeat(32))
                val stale = runCatching { calls.leaveAndWait(wrong) }.exceptionOrNull()
                check(stale is ChirpException && stale.code == "GROUP_STATE_CHANGED" && calls.state.value.live)
            }
            val switching = action in setOf(ReleaseAction.Switch, ReleaseAction.LostReply, ReleaseAction.CancelSwitch)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                calls.leaveAndWait(current.takeIf { switching })
            }
            sent.await()
            check(!waiting.isCompleted && calls.state.value.phase == CallPhase.Leaving && calls.group == null)
            val notifications = app.getSystemService(NotificationManager::class.java)
            withTimeout(3_000) {
                while (notifications.activeNotifications.any { it.id == CALL_NOTICE }) delay(40)
            }
            if (action == ReleaseAction.CancelSwitch) waiting.cancel()
            if (action == ReleaseAction.SignOut) calls.endSession(connection)
            deliver.complete(Unit)
            if (action != ReleaseAction.CancelSwitch) check(waiting.await() == (action == ReleaseAction.Switch))
            val result = calls.state.first { it.phase == CallPhase.Idle }
            when (action) {
                ReleaseAction.Switch -> check(result.failure == null)
                ReleaseAction.LostReply, ReleaseAction.CancelSwitch -> check(result.failure?.code == "LEAVE_FAILED")
                ReleaseAction.CancelRequest -> check(result.failure?.code == "RESERVATION_RELEASE_UNKNOWN")
                ReleaseAction.Leave -> check(result.failure?.code == "ROOM_RELEASE_UNKNOWN")
                ReleaseAction.SignOut -> check(result.failure == null && result.leftRoom == null)
            }
            check(user.api.leaveRoom(current) == ReleasedPlace.absent)
            calls.clearError()
            check(calls.state.value.failure == null)
        } finally {
            deliver.complete(Unit)
            calls.endSession(connection)
        }
    }

/** Real service and notification on a disposable emulator. The local transport
 * never supplies a candidate, an admission decision, a permit or a SAS result. */
class GatewayTelecomWaitingTest {
    private class WaitingGateway(override val core: NativeCore, val place: Admission) : Gateway {
        override val site get() = core.site
        override val generation = 1L
        override val onlineExpiry = Long.MAX_VALUE
        override val outer: okhttp3.OkHttpClient get() = error("No network")
        override val isOpen = true
        val reserve = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Admission>()
        val acknowledge = CompletableDeferred<Unit>()
        val events = Channel<Fields>(Channel.UNLIMITED)
        val reports = Channel<Fields>(Channel.UNLIMITED)
        override suspend fun statusTargets(own: DeviceRef): List<StatusAccount> = error("No directory")
        override suspend fun signal(room: String, entry: String, offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>,
                                    receive: (ByteArray) -> Unit) = error("Waiting applicants have no media")
        override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing {
            check(path == "/room/events" && body == place.fields + ("platform" to "android"))
            while (true) receive(events.receive())
        }
        override suspend fun request(path: String, wire: ByteArray, intent: String?): Reply {
            val row = Cbor.decode(wire).obj()
            check(row.text("room") == place.room)
            when (path) {
                "/room/preflight" -> Unit
                "/room/reserve" -> {
                    reserve.complete(Unit)
                    reply.await()
                    return Reply(200, place.entry)
                }
                "/room/heartbeat" -> check(row == place.fields)
                "/room/group/report" -> reports.send(row)
                "/room/leave" -> {
                    check(row == place.fields && released.complete(place))
                    acknowledge.await()
                    return Reply(200, fields("entry_id" to place.entry, "released" to "reservation"))
                }
                else -> error("Unexpected operation $path")
            }
            return Reply(200, fields())
        }
    }

    @Test fun lateReservationAndSystemHangupReleaseOnlyTheirOwnEntry() {
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as ChirpApplication
        val calls = app.calls
        val clock = android.os.SystemClock::elapsedRealtime
        val site = Site("https://waiting.invalid", "11".repeat(32), "12".repeat(48))
        val room = LobbyRoom("friends", "Test", "", false, false, emptyList(), 0, false)
        val manager = app.getSystemService(NotificationManager::class.java)
        fun action() = manager.activeNotifications.singleOrNull { it.id == CALL_NOTICE }?.notification?.actions?.single()?.actionIntent
        requireNoCapturePermission(context)
        ActivityScenario.launch(ComponentActivity::class.java).use {
            NativeCore(site).use { core ->
                randomBytes().using { Enrollment.register(core, "Test", it) }.use { account ->
                    val local = account.device
                    val mine = Authorized(local.ref, local.bundle)
                    runBlocking(Dispatchers.Main) {
                        withTimeout(30_000) {
                            fun trust() = RoomTrust(site, Directory(mapOf(local.id to mine), clock() + 45_000), FriendList(), clock)
                            val late = WaitingGateway(core, Admission(room.id, "01".repeat(32)))
                            val pending = async {
                                calls.join(late, local, late.preflight(room.id, ""), { room },
                                    CallMicrophone(late, room.id).also(calls::expect), ::trust)
                            }
                            late.reserve.await()
                            pending.cancel()
                            late.reply.complete(Unit)
                            check(late.released.await() == late.place && calls.admission == null && !pending.isCompleted)
                            late.acknowledge.complete(Unit)
                            pending.join()
                            check(action() == null)
                            val api = WaitingGateway(core, Admission(room.id, "02".repeat(32)))
                            api.reply.complete(Unit)
                            try {
                                check(calls.join(api, local, api.preflight(room.id, ""), { room },
                                    CallMicrophone(api, room.id).also(calls::expect), ::trust) == api.place)
                                val peer = "04".repeat(32)
                                suspend fun state(session: Int, revision: Long, empty: Boolean) {
                                    val members = if (empty) emptyList() else listOf(fields("account" to "05".repeat(32),
                                        "device" to ByteArray(32) { 6 }, "entry_id" to peer, "admitted" to true))
                                    val waiting = fields("entry_id" to api.place.entry, "account" to local.account,
                                        "device" to local.id.unhex(), "admitted" to false, "status" to "checking",
                                        "expires_in_ms" to 20_000L, "expiring" to true, "pairs" to members.map { fields("peer" to peer) })
                                    api.events.send(fields("kind" to "state", "state" to fields("voice_profile" to VOICE_PROFILE,
                                        "session" to ByteArray(32) { session.toByte() }, "roster_revision" to revision,
                                        "members" to members, "waiting" to listOf(waiting))))
                                }
                                state(7, 3, false)
                                check(api.reports.receive().items("results").single().obj().text("result") == "unavailable")
                                state(8, 1, true)
                                calls.state.first { it.waiting.singleOrNull()?.pairs?.isEmpty() == true }
                                state(8, 2, false)
                                val fresh = api.reports.receive()
                                check(fresh.long("roster_revision") == 2L && fresh.bin("session").all { it == 8.toByte() })
                                check(fresh.items("results").single().obj().long("seq") == 1L)
                                calls.group?.deny { it.entry == peer }
                                val denied = api.reports.receive().items("results").single().obj()
                                check(denied.text("result") == "blocked" && denied.long("seq") == 2L)
                                calls.leaveEntry(late.place.entry)
                                calls.openMicrophone(api.place.entry, calls.state.value.microphoneRevision)
                                val call = calls.state.value
                                check(!call.admitted && !call.chatVisible && !call.wantsMic && !call.dataReady &&
                                    call.members.isEmpty() && call.audience == null && call.entryID == api.place.entry)
                                while (action() == null) delay(40)
                                checkNotNull(action()).send()
                                check(api.released.await() == api.place)
                                check(calls.group == null && calls.state.value.phase == CallPhase.Leaving)
                                api.acknowledge.complete(Unit)
                                val result = calls.state.first { it.phase == CallPhase.Idle }
                                check(result.failure == null && result.leftRoom == room.id)
                                requireNoCapturePermission(context)
                            } finally {
                                api.acknowledge.complete(Unit)
                                withContext(NonCancellable) {
                                    calls.leaveAndWait()
                                    calls.endSession(api)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
