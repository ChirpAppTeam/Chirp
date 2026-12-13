package cn.youzifeile.chirp.media

import android.content.Context
import android.media.MediaPlayer
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.data.LogOutcome
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** Telecom owns the output route. Local cues use the same voice attributes as room audio. */
internal class RoomPresenceSounds(private val context: Context) : CuePlayer {
    private var cached: MediaPlayer? = null
    private var startedVerification: MediaPlayer? = null
    override val verificationFinished: Boolean get() =
        startedVerification?.let { runCatching { !it.isPlaying }.getOrDefault(false) } == true

    override suspend fun play(sound: PresenceSound, valid: () -> Boolean) {
        val verification = sound == PresenceSound.Verification
        val reuse = if (verification) cached.also { cached = null } else null
        val player = reuse ?: MediaPlayer()
        var completed = false
        try {
            if (reuse == null) {
                val id = when (sound) {
                    PresenceSound.Joined -> R.raw.join_the_room
                    PresenceSound.Left -> R.raw.left_the_room
                    PresenceSound.Verification -> R.raw.verification_needed
                }
                player.setAudioAttributes(voiceAttributes())
                context.resources.openRawResourceFd(id).use {
                    player.setDataSource(it.fileDescriptor, it.startOffset, it.length)
                }
            }
            completed = suspendCancellableCoroutine { result ->
                fun finish(success: Boolean) {
                    if (result.isActive) result.resume(success)
                }
                fun start() {
                    if (!result.isActive || !valid()) return finish(false)
                    try {
                        player.start()
                        if (verification) startedVerification = player
                    } catch (_: Exception) {
                        LogEvent.presenceSound.record(LogOutcome.failed)
                        finish(false)
                    }
                }
                player.setOnCompletionListener { finish(true) }
                player.setOnErrorListener { _, _, _ ->
                    if (result.isActive) LogEvent.presenceSound.record(LogOutcome.failed)
                    finish(false)
                    true
                }
                if (reuse == null) {
                    player.setOnPreparedListener { start() }
                    player.prepareAsync()
                } else start()
            }
        } finally {
            if (startedVerification === player) startedVerification = null
            if (completed && verification) {
                player.setOnPreparedListener(null)
                player.setOnCompletionListener(null)
                player.setOnErrorListener(null)
                cached = player
            } else player.release()
        }
    }

    override fun releaseVerification() {
        cached?.release()
        cached = null
    }
}
