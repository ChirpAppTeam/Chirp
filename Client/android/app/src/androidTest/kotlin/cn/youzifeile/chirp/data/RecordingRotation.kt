package cn.youzifeile.chirp.data

import android.media.AudioRecord
import android.media.AudioTrack
import android.os.SystemClock
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.media.*
import io.livekit.android.room.Room
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.Track
import kotlinx.coroutines.*
import livekit.org.webrtc.AudioTrackSink
import livekit.org.webrtc.audio.ChirpAudioDeviceRoutes
import java.util.concurrent.atomic.AtomicInteger

private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun RoomMedia.sdk() = field("room") as Room
private fun RoomMedia.tx() = field("tx") as? NativeVoice.Frame
private fun RoomMedia.receiver() = checkNotNull((field("receivers") as Map<*, *>).values.single())
private fun clockUs() = SystemClock.elapsedRealtimeNanos() / 1000

// Single writer per callback, bounded, no PCM, identities or absolute times in the report.
private class Timeline {
    private val times = LongArray(12_000)
    private val values = IntArray(times.size)
    @Volatile private var size = 0
    fun tick(value: Int = 0) {
        val i = size
        if (i >= times.size) return
        times[i] = clockUs()
        values[i] = value
        size = i + 1
    }

    fun count(from: Long, end: Long) = (0 until size).count { times[it] in from until end }
    fun minimum(center: Long, from: Long = -250_000, end: Long = 250_000): Int {
        val window = (0 until size).filter { times[it] in center + from until center + end }
        check(window.size >= 10)
        return window.minOf { values[it] }
    }
    fun quietestMs(center: Long) = (0 until size).filter { times[it] in center - 250_000 until center + 250_000 }
        .minBy { values[it] }.let { (times[it] - center) / 1000 }
    // Compare equal half-second windows, including all twenty controls.
    // Report the longest run separately: one quiet block isn't a 500 ms dropout.
    fun lowWindows(center: Long) = (-10 until 10).count { i ->
        minimum(center + i * 500_000L, 0, 500_000) <= 32
    }
    fun lowRun(center: Long): Int {
        var current = 0
        var longest = 0
        for (i in 0 until size) if (times[i] in center - 250_000 until center + 250_000) {
            current = if (values[i] <= 32) current + 1 else 0
            longest = maxOf(longest, current)
        }
        return longest
    }
    fun after(ms: Long) = if (ms == 0L) 0L else times.take(size).firstOrNull { it / 1000 > ms }?.div(1000) ?: 0L
    fun gaps(center: Long): LongArray {
        val slice = times.take(size).filter { it in center - 5_000_000 until center + 5_000_000 }
        check(slice.size >= 2 && size < times.size)
        return slice.zipWithNext { a, b -> b - a }.sorted().toLongArray()
    }
    fun zeros(center: Long) = (0 until size).filter {
        times[it] in center - 5_000_000 until center + 5_000_000
    }.sumOf { values[it] }
}

private class CaptureTimes : CaptureObserver {
    val reads = Timeline()
    val levels = Timeline()
    val unfiltered = Timeline()
    override fun inputLevel(db: Float) = unfiltered.tick(db.toInt())
    override fun level(db: Float) = levels.tick(db.toInt())
    val resets = AtomicInteger()
    val discards = AtomicInteger()
    var fence = 0L
    var armed = 0L
    var crossed = 0L
    var missed = 0
    var pause = 0L
    var drained = 0L
    var lastTx = 0L
    var decisionUs = 0L
    var drainedPosition = 0L
    var released = 0L
    override fun release(drained: Long, consumed: Long) { drainedPosition = drained; released = consumed }
    override fun lastEncrypted(at: Long) { lastTx = at }
    var dispatched = 0L
    var checked = 0L
    var rebound = 0L
    @Volatile var resumed = 0L
    @Volatile var fresh = 0L
    var first = 0L
    var safe = 0L
    var stampUs = 0L
    override fun reset() { resets.incrementAndGet() }
    override fun discard() { discards.incrementAndGet() }
    override fun fence() { fence = clockUs() }
    override fun armed() { armed = clockUs() }
    override fun crossed() { crossed = clockUs() }
    override fun missed() { missed++ }
    override fun pause() { pause = clockUs() }
    override fun drained() { drained = clockUs() }
    override fun dispatched() { dispatched = clockUs() }
    override fun checked() { checked = clockUs() }
    override fun rebound() { rebound = clockUs() }
    override fun resume() { resumed = clockUs() }
    override fun read(frames: Int, accepted: Boolean, cursor: Long, head: Long, decisionStamp: Long, stamp: Long) {
        if (frames > 0) reads.tick(if (accepted) 0 else frames)
        if (accepted && resumed != 0L && fresh == 0L) {
            first = cursor
            safe = head
            val offset = clockUs() - System.nanoTime() / 1000
            decisionUs = offset + decisionStamp / 1000
            stampUs = offset + stamp / 1000
            fresh = clockUs()
        }
    }
}

private class Switches(
    private val group: GroupSession, private val base: String, private val local: RoomAudioStatus,
    private val remote: RoomAudioStatus, private val state: () -> Boolean,
) {
    var arrivedMs = 0L
    var entered = 0L
    var installed = 0L
    var firstView = 0L
    var firstPermit = -1
    var views = 0
    var errors = 0
    val evidence = RotationEvidence(group, SystemClock::elapsedRealtime)
    private val changed = group.changed
    fun watch() {
        group.onSwitchDispatch = { arrived ->
            if (installed == 0L) {
                arrivedMs = arrived
                entered = clockUs()
            }
        }
        group.afterRotationInstall = { installed = clockUs() }
        group.permitSampled = { if (group.active != base && firstPermit < 0) firstPermit = it }
        group.changed = {
            changed()
            if (!group.permitted || group.memberAudio.values.singleOrNull() != remote ||
                group.localAudio() != local || !state()) errors++
            if (group.active != base) {
                if (firstView == 0L) firstView = clockUs()
                views++
                evidence.observe(installed / 1000)
            }
        }
    }
    fun close() {
        group.changed = changed
        group.onSwitchDispatch = null
        group.afterRotationInstall = {}
        group.permitSampled = null
    }
}

/** One AVD on the actual call service. Only the fixture handshake and SAS use TrioLink. */
internal suspend fun mixedRecording(
    app: ChirpApplication, user: GatewayIntegrationTest.User, link: TrioLink, media: RoomMedia,
    transmitting: () -> Boolean, stopped: () -> Boolean, report: (String) -> Unit,
) {
    val calls = app.calls
    val room = checkNotNull(calls.group)
    val entry = room.place.entry
    fun now() = SystemClock.elapsedRealtime()
    suspend fun until(ready: () -> Boolean) = withTimeout(20_000) {
        while (!ready()) {
            check(!room.stopped && calls.state.value.failure == null)
            delay(30)
        }
    }
    until { room.permitted && room.activeMembers.size == 2 }
    val peer = room.activeMembers.single { it.platform == "windows" }.entry
    val target = checkNotNull(room.verification(peer))
    val audience = checkNotNull(room.audience)
    report("mixed-pair")
    for (phase in 1..6) {
        if (phase == 2) {
            DevicePairing.openFriend(user.session, room, target, SystemClock::elapsedRealtime).use {
                link.send(it.session)
                val code = it.compare()
                link.send(code)
                link.expect("match")
                it.confirmFriend(code, "Fixture")
            }
        }
        link.expect("phase$phase")
        val level = if (phase == 1) SecurityLevel.Limited else SecurityLevel.Verified
        val local = RoomAudioStatus(phase != 6, true)
        val remote = RoomAudioStatus(phase != 4, phase != 3)
        val receiving = local.listening && remote.microphone
        if (!local.microphone) calls.mute(entry)
        fun valid(): Boolean {
            val s = calls.state.value
            return room.permitted && room.audience == audience && room.security.level == level &&
                room.security.done == (if (phase == 1) 0 else 1) && room.security.total == 1 &&
                room.memberAudio[peer] == remote && room.localAudio() == local && s.live &&
                s.micOn == local.microphone &&
                s.members.singleOrNull { it.author.remote }?.audio == remote
        }
        until {
            valid() && (if (local.microphone) transmitting() else stopped()) &&
                (!receiving || calls.state.value.diagnostics.any { it.playable && it.encrypted && it.lastDecryptedAt != null })
        }
        val base = checkNotNull(room.active)
        val schedule = checkNotNull(room.keySchedule(true)).sample
        val previous = media.tx()
        val receiver = media.receiver().field("frame") as NativeVoice.Frame
        fun first(id: String) = synchronized(receiver) {
            FrameProbe.firstReceived(receiver.field("handle") as Long, id.unhex())
        }
        // Arm once. Subsequent lookups use the authenticated source, never
        // the delivery generation or the most recent callback time.
        if (phase == 1) check(first(base) == 0L)
        val received = receiver.sample()?.last
        val views = Switches(room, base, local, remote, ::valid)
        views.watch()
        try {
            withTimeout(75_000) {
                while (views.installed == 0L || now() < views.installed / 1000 + 5200) {
                    check(!room.stopped && calls.state.value.failure == null && media.available)
                    delay(40)
                }
            }
            val cut = views.installed / 1000
            val active = checkNotNull(room.active)
            val key = checkNotNull(room.keySchedule(true)).sample
            check(key.reason == "scheduled_rotation" && key.number == schedule.number + 1 && key.members == 2)
            check(room.continuousFrom == base && active != base && room.verification(peer) == target)
            val tx = media.tx()?.sample()
            val rx = receiver.sample()
            val encrypted = tx?.first?.minus(cut) ?: -1
            val opened = first(active).takeIf { it > 0 }?.minus(cut) ?: -1
            report("mixed-window phase=$phase views=${views.views} local=${local.code} remote=${remote.code} " +
                "txMs=$encrypted rxMs=$opened leaseMs=${views.evidence.grant} " +
                "proofMs=${views.evidence.proof} echoMs=${views.evidence.echo}")
            views.evidence.verify()
            check(views.views > 0 && views.errors == 0 && views.firstPermit == local.code && valid())
            if (!local.microphone) check(stopped() && tx == null) else {
                check(transmitting() && previous != null && previous.sample() == null && media.field("txRound") == active)
                check(encrypted >= 0 && checkNotNull(tx?.last) > cut + 1000)
            }
            if (!receiving) check(rx?.last == received && opened == -1L) else {
                check(media.receiver().field("frame") === receiver && checkNotNull(rx?.last) > cut + 1000)
                check(opened >= 0)
            }
            link.send(active)
        } finally { views.close() }
    }
    link.expect("ended")
}

/** One real publisher and one capture-disabled WebRTC subscriber in the same disposable process. */
internal suspend fun verifyRecordingRotation(
    app: ChirpApplication, b: GroupSession, input: () -> AudioRecord?,
    transmitting: () -> Boolean, report: (String) -> Unit, publish: suspend () -> RoomMedia,
) = coroutineScope {
    val calls = app.calls
    val on = RoomAudioStatus(true, true)
    val off = RoomAudioStatus(false, true)
    val capture = CaptureTimes()
    val decoded = Timeline()
    val output = Timeline()
    var failure: String? = null
    val audio = AudioControl(app, busy = { true })
    val monitor = RoomAudioMonitor(app, audio.state, { failure = "PLAYBACK" }, { failure = "TAKEN_OVER" })
    var sample: ReceptionSample? = null
    val listener = RoomMedia(app, b, this, audio, monitor,
        WarningGate(this, SystemClock::elapsedRealtime, { b.security.scope }) {}, fault = { failure = it },
        captureAllowed = null, microphoneChanged = { _, _ -> failure = "LISTENER_CAPTURE" }, speakers = {}, audioReady = {},
        diagnostics = { value, _ -> sample = value }, playbackObserver = { output.tick(if (it) 1 else 0) })
    var watched: List<Switches> = emptyList()
    var source: RoomMedia? = null
    val module = checkNotNull(monitor.captureModule)
    val memberVolume = 0.65f
    fun sync() = listener.update(false, false, true,
        b.activeMembers.associate { it.entry to memberVolume })
    val signal = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("chirpSignal")
    val sink = AudioTrackSink { data, bits, _, channels, frames, _ ->
        // Record only per-block energy for the generated signal. Never keep the PCM.
        var rms = 0
        val count = frames * channels
        if (signal != null && bits == 16 && count in 1..5760 && data.remaining() >= count * 2) {
            var energy = 0L
            var offset = data.position()
            repeat(count) {
                val value = (data[offset].toInt() and 255) or (data[offset + 1].toInt() shl 8)
                energy += value * value
                offset += 2
            }
            rms = kotlin.math.sqrt(energy.toDouble() / count).toInt()
        }
        decoded.tick(rms)
    }
    var observed: RemoteAudioTrack? = null
    val failed = b.failed
    try {
        b.failed = { failure = it.clientFailure().code; failed(it) }
        b.changed = ::sync
        b.localAudio = { off.takeIf { b.permitted && listener.available && !listener.micOn } }
        listener.connect()
        sync()
        // Construct the receiver first. Its independent render path must not
        // feed this same signal back to the real call's echo canceller.
        val sender = publish().also { source = it }
        val a = checkNotNull(calls.group)
        val base = checkNotNull(a.active)
        val txViews = Switches(a, base, on, off) {
            val s = calls.state.value
            s.live && s.micOn && !s.micChanging && s.members.singleOrNull { it.author.remote }?.audio == off
        }
        val rxViews = Switches(b, base, off, on) { !listener.micOn && listener.readyToListen() }
        fun healthy() {
            check(failure == null && !a.stopped && !b.stopped && sender.available && listener.available) {
                val s = calls.state.value
                "Capture interrupted tx=${s.failure?.code} rx=$failure a=${a.stopped} b=${b.stopped} " +
                    "sending=${sender.available} receiving=${listener.available} mic=${s.micOn} " +
                    "installed=${txViews.installed != 0L} fresh=${capture.fresh != 0L} " +
                    "retained=${capture.crossed != 0L} missed=${capture.missed}"
            }
            check(ChirpAudioDeviceRoutes.recordingSource(module) == null && listener.sdk().localParticipant.trackPublications.isEmpty())
        }
        val paired = withTimeoutOrNull(20_000) {
            while (true) {
                healthy()
                val track = sample?.tracks?.singleOrNull()
                if (a.memberAudio[b.place.entry] == off && b.memberAudio[a.place.entry] == on &&
                    track?.lastDecryptedAt != null && track.playable && track.encrypted && transmitting()) break
                delay(40)
            }
            true
        }
        check(paired == true) {
            val t = sample?.tracks?.singleOrNull()
            "Capture pair timeout local=${a.localAudio()?.code} remote=${b.localAudio()?.code} " +
                "left=${a.memberAudio[b.place.entry]?.code} right=${b.memberAudio[a.place.entry]?.code} " +
                "sending=${transmitting()} subscribed=${t?.subscribed} playable=${t?.playable} " +
                "packets=${t?.received} opened=${t?.lastDecryptedAt != null} failed=${t?.decryptionFailed} " +
                "reason=${calls.state.value.failure?.code}"
        }
        val local = sender.sdk().localParticipant
        fun publication() = local.getTrackPublication(Track.Source.MICROPHONE)
        val pub = checkNotNull(publication())
        val original = checkNotNull(pub.track)
        val old = checkNotNull(sender.tx())
        val device = checkNotNull(input())
        val tone = signal?.let {
            check(it == "harmonics" || it == "vowels")
            RotationSignal(sender.field("module") as livekit.org.webrtc.audio.JavaAudioDeviceModule, it == "vowels")
        }
        val route = checkNotNull(device.routedDevice).id
        val remote = listener.sdk().remoteParticipants.values.single().trackPublications.values.single()
        val track = remote.track as RemoteAudioTrack
        val binding = listener.receiver()
        val receiver = binding.field("frame") as NativeVoice.Frame
        val gain = memberVolume.toDouble()
        check(binding.field("gain") == gain)
        fun firstReceived(id: String) = synchronized(receiver) {
            FrameProbe.firstReceived(receiver.field("handle") as Long, id.unhex())
        }
        check(firstReceived(base) == 0L)
        val player = module.audioOutput.field("audioTrack") as AudioTrack
        suspend fun reception() = track.getRTCStats()?.statsMap?.values?.firstOrNull {
            it.type == "inbound-rtp" && it.members["kind"] == "audio"
        }?.members
        fun Map<String, *>?.counter(name: String) = (this?.get(name) as? Number)?.toLong()
        fun Map<String, *>?.since(start: Map<String, *>?, name: String = "concealedSamples"): Long {
            val from = start.counter(name) ?: return -1L
            return (counter(name) ?: return -1L) - from
        }
        val initial = checkNotNull(a.keySchedule(true)).sample
        check(a.active == base && b.active == base && initial.members == 2)
        check(initial.target - SystemClock.elapsedRealtime() > 21_000)
        track.addSink(sink)
        observed = track
        sender.observeCapture(capture)
        watched = listOf(txViews, rxViews)
        txViews.watch()
        rxViews.watch()
        report("recording-pair")
        delay((initial.target - SystemClock.elapsedRealtime() - 20_200).coerceAtLeast(0))
        val baseStart = reception()
        val startUnderruns = player.underrunCount
        delay((initial.target - SystemClock.elapsedRealtime() - 9_800).coerceAtLeast(0))
        val baseEnd = reception()
        val basePlc = baseEnd.since(baseStart)
        val baseUnderruns = player.underrunCount - startUnderruns
        delay((initial.target - SystemClock.elapsedRealtime() - 5_200).coerceAtLeast(0))
        val cutStart = reception()
        val underruns = player.underrunCount
        val head = player.playbackHeadPosition
        // Separately bracket the handoff. A ten-second window can include
        // unrelated emulator scheduling stalls. Keep both measurements.
        delay((initial.target - SystemClock.elapsedRealtime() - 500).coerceAtLeast(0))
        val before = reception()
        val began = clockUs()
        var after: Map<String, *>? = null
        withTimeout(25_000) {
            while (txViews.installed == 0L || rxViews.installed == 0L ||
                clockUs() - maxOf(txViews.installed, rxViews.installed) < 5_200_000) {
                healthy()
                if (before != null && after == null && txViews.installed != 0L && rxViews.installed != 0L &&
                    clockUs() - maxOf(txViews.installed, rxViews.installed) >= 500_000) {
                    after = reception()
                }
                delay(40)
            }
        }
        val cutEnd = reception()
        val plc = cutEnd.since(cutStart)
        val edgePlc = after.since(before)
        val round = checkNotNull(a.active)
        check(round != base && b.active == round && a.continuousFrom == base && b.continuousFrom == base)
        for (group in listOf(a, b)) {
            val key = checkNotNull(group.keySchedule(true)).sample
            check(key.reason == "scheduled_rotation" && key.number == initial.number + 1 && key.members == 2)
        }
        val cut = txViews.installed
        fun us(at: Long) = if (at == 0L) -1 else at - cut
        fun ms(at: Long) = if (at == 0L) -1 else at - cut / 1000
        val restart = if (device === input()) 0 else 1
        val zero = capture.reads.zeros(cut)
        val readGap = capture.reads.gaps(cut).last()
        with(capture) {
            report("capture-boundary rate=${device.sampleRate} baseGapUs=${reads.gaps(cut - 15_000_000).last()} " +
                "readGapUs=$readGap baseFrames=${reads.zeros(cut - 15_000_000)} zeroFrames=$zero cursor=$first head=$safe " +
                "drained=$drainedPosition decisionUs=${us(decisionUs)} released=$released stampUs=${us(stampUs)} resets=${resets.get()} discards=${discards.get()} restart=$restart")
        }
        val tx = sender.tx()
        val encrypted = tx?.sample()?.first ?: 0L
        val received = firstReceived(round)
        val previous = synchronized(receiver) {
            FrameProbe.previousReceived(receiver.field("handle") as Long, round.unhex())
        }
        val txGap = encrypted - capture.lastTx
        val rxGap = received - previous
        val render = decoded.after(received)
        val written = output.after(render)
        val origin = cut / 1000
        with(capture) {
            val inFlight = reads.count(cut, crossed)
            report("capture-frames between=$inFlight armUs=${us(armed)} fenceUs=${us(fence)} crossedUs=${us(crossed)} missed=$missed " +
                "pauseUs=${us(pause)} drainUs=${us(drained)} " +
                "dispatchUs=${us(dispatched)} checkUs=${us(checked)} rebindUs=${us(rebound)} " +
                "resumeUs=${us(resumed)} freshUs=${us(fresh)} txMs=${ms(encrypted)} rxMs=${ms(received)} " +
                "decodedMs=${ms(render)} outputMs=${ms(written)} txGapMs=$txGap rxGapMs=$rxGap")
        }
        val steady = cut - 15_000_000
        val control = output.gaps(steady)
        val window = output.gaps(cut)
        // Frames rendered before installation cannot have been affected by
        // replacement of the sender. Keep the wider quality check as well.
        val afterRms = decoded.minimum(cut, 0, 250_000)
        if (tone != null) {
            report("capture-quality vowels=${if (signal == "vowels") 1 else 0} signalMinRms=${tone.minimumRms} baseInputDb=${capture.unfiltered.minimum(steady)} " +
                "preInputDb=${capture.unfiltered.minimum(cut, -250_000, 0)} postInputDb=${capture.unfiltered.minimum(cut, 0, 250_000)} " +
                "baseLowWindows=${decoded.lowWindows(steady)} cutLowWindows=${decoded.lowWindows(cut)} " +
                "baseLowRun=${decoded.lowRun(steady)} cutLowRun=${decoded.lowRun(cut)} minDecodedMs=${decoded.quietestMs(cut)} " +
                "edgeLost=${after.since(before, "packetsLost")} edgeDiscarded=${after.since(before, "packetsDiscarded")} " +
                "edgeEvents=${after.since(before, "concealmentEvents")} prePlc=${before.since(cutStart)} postPlc=${cutEnd.since(after)} " +
                "cutLost=${cutEnd.since(cutStart, "packetsLost")} cutDiscarded=${cutEnd.since(cutStart, "packetsDiscarded")} " +
                "cutEvents=${cutEnd.since(cutStart, "concealmentEvents")} baseLost=${baseEnd.since(baseStart, "packetsLost")} " +
                "baseDiscarded=${baseEnd.since(baseStart, "packetsDiscarded")} baseEvents=${baseEnd.since(baseStart, "concealmentEvents")}")
        }
        report("capture-output baseP50=${control[control.size / 2]} baseP95=${control[control.size * 95 / 100]} " +
            "baseMax=${control.last()} cutP50=${window[window.size / 2]} cutP95=${window[window.size * 95 / 100]} " +
            "cutMax=${window.last()} baseZeros=${output.zeros(steady)} cutZeros=${output.zeros(cut)} " +
            "baseMinDb=${capture.levels.minimum(steady)} cutMinDb=${capture.levels.minimum(cut)} " +
            "steadyMinDb=${capture.levels.minimum(steady, -5_000_000, 5_000_000)} preMinDb=${capture.levels.minimum(cut, -250_000, 0)} postMinDb=${capture.levels.minimum(cut, 0, 250_000)} inputMinDb=${capture.unfiltered.minimum(cut)} minMs=${capture.levels.quietestMs(cut)} " +
            "baseMinRms=${decoded.minimum(steady)} cutMinRms=${decoded.minimum(cut)} " +
            "priorMinRms=${decoded.minimum(cut, -250_000, 0)} afterMinRms=$afterRms " +
            "steadyMinRms=${decoded.minimum(steady, -5_000_000, 5_000_000)} edgePlc=$edgePlc " +
            "baseUnderruns=$baseUnderruns underruns=${player.underrunCount - underruns} basePlc=$basePlc plc=$plc")
        report("capture-switches txViews=${txViews.views} rxViews=${rxViews.views} txFirstPermit=${txViews.firstPermit} " +
            "rxFirstPermit=${rxViews.firstPermit} skewMs=${(rxViews.installed - cut) / 1000} " +
            "arriveSkewMs=${rxViews.arrivedMs - txViews.arrivedMs} " +
            "txQueueMs=${txViews.entered / 1000 - txViews.arrivedMs} rxQueueMs=${rxViews.entered / 1000 - rxViews.arrivedMs} " +
            "txInstallUs=${cut - txViews.entered} rxInstallUs=${rxViews.installed - rxViews.entered} " +
            "txViewUs=${txViews.firstView - cut} rxViewUs=${rxViews.firstView - rxViews.installed}")
        check(txViews.errors == 0 && rxViews.errors == 0 && txViews.views > 0 && rxViews.views > 0)
        watched.forEach { it.evidence.verify() }
        check(txViews.firstPermit == on.code && rxViews.firstPermit == off.code)
        check(tx != null && old !== tx && old.sample() == null && sender.field("txRound") == round && transmitting())
        check(encrypted > 0 && received > 0 && written > render && render > received)
        check(publication() === pub && pub.track === original && !pub.muted && input()?.routedDevice?.id == route)
        check(listener.receiver() === binding && binding.field("frame") === receiver && binding.field("gain") == gain)
        check(remote.track === track && remote.subscribed && track.enabled)
        check(module.audioOutput.field("audioTrack") === player && player.playbackHeadPosition > head)
        val afterGrace = maxOf(origin, rxViews.installed / 1000) + 1000
        check(checkNotNull(receiver.sample()?.last) > afterGrace && checkNotNull(tx.sample()?.last) > afterGrace)
        check(capture.safe in 1..capture.drainedPosition && capture.first >= capture.drainedPosition)
        check(capture.decisionUs in capture.fence..cut && capture.stampUs >= cut)
        check(capture.released > capture.safe && capture.released - capture.first == device.sampleRate / 100L)
        check(capture.fence <= cut && capture.missed == 0 && zero == 0 && capture.discards.get() == 0)
        check(capture.reads.count(cut, capture.crossed) == 0 && capture.armed in cut..capture.crossed)
        check(capture.crossed in cut..capture.pause && capture.pause in capture.crossed..capture.drained &&
            capture.rebound in capture.drained..capture.resumed && capture.dispatched in capture.resumed..capture.checked &&
            capture.resumed <= capture.fresh && capture.fresh / 1000 <= encrypted)
        check(capture.lastTx > 0 && previous > 0 && txGap >= 0 && rxGap >= 0)
        check(encrypted <= received && received >= rxViews.installed / 1000)
        check(restart == 0 && capture.resets.get() == 0)
        check(player.underrunCount == underruns)
        if (tone != null) {
            check(tone.frames >= device.sampleRate * 20 && tone.minimumRms in 33..32768)
            check(began < minOf(txViews.installed, rxViews.installed) && edgePlc == 0L)
            check(txGap <= 40 && rxGap <= 40 && plc == 0L)
            check(output.zeros(cut) == 0 && output.zeros(steady) == 0)
            check(afterRms > 32) { "Low decoded level after installation" }
            check(decoded.minimum(steady) > 32 && decoded.minimum(cut) > 32) { "Low level before installation or in control" }
        }
        report("recording-rotation")
    } finally {
        watched.forEach { it.close() }
        source?.observeCapture(null)
        observed?.removeSink(sink)
        b.changed = {}
        b.failed = failed
        b.localAudio = { null }
        withContext(NonCancellable) { listener.close() }
    }
}
