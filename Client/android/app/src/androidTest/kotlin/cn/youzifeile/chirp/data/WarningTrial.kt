package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*

/** Calls the WebRTC interface from a synthetic publisher. No recorder or network audio. */
internal object FrameProbe {
    external fun apply(handle: Long, tx: Boolean, bytes: ByteArray): ByteArray?
    external fun firstReceived(handle: Long, round: ByteArray): Long
    external fun previousReceived(handle: Long, round: ByteArray): Long
}

/** Exercise the ordered switch, the actual new permit, the local cue and the JNI sender together.
 * The clock and output can be supplied by the host test or an isolated emulator. */
internal suspend fun warningTrial(
    group: GroupSession, peer: GroupSession, now: () -> Long, player: CuePlayer, chinese: () -> Boolean,
    switch: suspend () -> Unit,
): String = coroutineScope {
    val original = group.beforeDowngrade
    val changed = group.changed
    val samples = "f8fffe".hexToByteArray() // Opus digital silence
    val voice = NativeVoice(group.core)
    var tx = 0L
    var frame: NativeVoice.Frame? = null
    var decision = 0L
    var firstPcm = 0L
    var released = 0L
    var permitted = 0L
    var round: String? = null
    var played = 0
    val gate = WarningGate(this, now, { group.security.scope }) { until ->
        voice.intent(group.permitted && group.active == round, true, until)
        if (until == 0L) released = now()
    }
    val measured = CuePlayer { clip, deadline, start ->
        check(clip == RoomClip(RoomSound.Warning, chinese()))
        ++played
        player.play(clip, deadline) { at ->
            check(firstPcm == 0L)
            firstPcm = at
            start(at)
        }
    }
    val cues = RoomCues(this, now, measured, gate, chinese) { null }
    cues.membership(false)
    cues.update(group.security, null, true)
    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
        group.securityEvents.collect {
            cues.changed(it)
            cues.changed(it)
        }
    }
    group.beforeDowngrade = { event ->
        decision = now()
        check(!group.permitted && group.lease == null)
        round = checkNotNull(group.active)
        gate.arm(event)
        original(event)
        frame = voice.bind(group.place.entry, round) { tx = it }
        check(FrameProbe.apply(tx, true, samples) == null)
    }
    group.changed = {
        changed()
        cues.update(group.security, null, true)
        if (tx != 0L && group.permitted && group.active == round && permitted == 0L) {
            permitted = now()
            voice.intent(true, true)
        }
    }
    val firstFrame = async {
        var packet: ByteArray? = null
        while (packet == null) {
            if (tx != 0L) packet = FrameProbe.apply(tx, true, samples)
            if (packet == null) delay(2)
        }
        checkNotNull(frame?.sample()?.first) to packet
    }
    try {
        switch()
        val (sent, packet) = withTimeout(3_000) { firstFrame.await() }
        val summary = "pcm=${firstPcm - decision} release=${released - decision} permit=${permitted - decision} frame=${sent - decision}"
        check(played == 1 && decision > 0 && firstPcm in decision..released && released - decision in 0..300 &&
            sent >= released && permitted in decision..sent) { "Warning timing $summary" }
        withTimeout(3_000) {
            while (!peer.permitted || peer.active != round) delay(5)
        }
        NativeVoice(peer.core).use { receiver ->
            receiver.intent(false, true)
            var rx = 0L
            receiver.bind(group.place.entry, null) { rx = it }.use {
                check(FrameProbe.apply(rx, false, packet).contentEquals(samples))
            }
            receiver.intent(false, false)
        }
        summary
    } finally {
        group.changed = changed
        group.beforeDowngrade = original
        observer.cancel()
        firstFrame.cancel()
        cues.silence()
        frame?.close()
        voice.intent(false, false, 0)
        voice.close()
    }
}
