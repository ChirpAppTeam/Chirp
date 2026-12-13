package cn.youzifeile.chirp.media

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import cn.youzifeile.chirp.MainActivity
import cn.youzifeile.chirp.R

internal const val CALL_CHANNEL = "chirp-voice"
internal const val CALL_NOTICE = 17
internal const val HANG_UP = "cn.youzifeile.chirp.android.LEAVE"
internal const val MUTE_CALL = "cn.youzifeile.chirp.android.MUTE"

/** The random action ID belongs to a single admission, even on an immediate rejoin. */
internal fun CallNotice.build(context: Context, actionId: String): Notification {
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    fun serviceAction(name: String) = PendingIntent.getService(context, 0,
        Intent(context, CallService::class.java).setAction(name).setIdentifier(actionId), flags)
    val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).apply {
        action = MainActivity.SHOW_CALL
        identifier = actionId
        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }, flags)
    // CallStyle already inserts the app label next to the caller.
    val caller = Person.Builder().setName(context.getString(R.string.call_notice_title))
        .setIcon(IconCompat.createWithResource(context, R.drawable.ic_chirp_avatar)).setImportant(true).build()
    val builder = NotificationCompat.Builder(context, CALL_CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_chirp)
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setOnlyAlertOnce(true)
        .setContentText(context.getString(label))
        .setContentIntent(open)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setStyle(NotificationCompat.CallStyle.forOngoingCall(caller, serviceAction(HANG_UP)))
        .setOngoing(true)
    // A notification action may stop a pending or live microphone, never open one.
    if (canMute) builder.addAction(R.drawable.ic_mic_off, context.getString(R.string.mute), serviceAction(MUTE_CALL))
    return builder.build()
}
