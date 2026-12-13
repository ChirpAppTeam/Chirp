package cn.youzifeile.chirp.media

import androidx.annotation.StringRes
import cn.youzifeile.chirp.R

/** Labels are limited to local actions and states. Never send a room or member name to the system. */
@get:StringRes
internal val CallState.phaseLabel: Int
    get() = when {
        phase == CallPhase.Leaving -> if (!admitted && leftRoom != null) R.string.cancelling_join else R.string.leaving_room
        held -> R.string.held_call
        phase == CallPhase.Joining -> R.string.requesting_place
        phase == CallPhase.Connected -> R.string.protected_call
        switchingKeys -> R.string.switching_keys
        recoveringVoice -> R.string.recovering_voice
        chatVisible -> R.string.updating_connection
        verificationCount > 0 -> R.string.pending_verification
        connectingMedia -> R.string.connecting_media
        waiting.any { it.id == entryID } -> R.string.waiting_place
        else -> R.string.securing_call
    }

// Distinguish a pending request, active capture and a muted cutover in every surface.
@get:StringRes
internal val CallState.microphoneNotice: Int?
    get() = when {
        !wantsMic || held || systemMuted || phase == CallPhase.Leaving -> null
        switchingKeys -> R.string.mic_waiting_for_key
        !live -> R.string.mic_return_notice
        listening -> null
        micOn -> R.string.mic_still_on
        else -> R.string.mic_starting_paused
    }

internal data class CallNotice(@get:StringRes val label: Int, val canMute: Boolean)

internal fun CallState.notification(): CallNotice {
    val label = when {
        phase == CallPhase.Idle -> R.string.call_notification
        phase == CallPhase.Leaving -> phaseLabel
        held -> if (listening) R.string.held_call else R.string.held_paused
        else -> microphoneNotice ?: when {
            !live -> phaseLabel
            micOn -> R.string.microphone_on
            micRequested -> R.string.mic_starting
            !listening -> R.string.listening_paused
            else -> R.string.microphone_off
        }
    }
    return CallNotice(label, wantsMic && !held && !systemMuted && phase != CallPhase.Leaving &&
        phase != CallPhase.Idle && entryID != null)
}
