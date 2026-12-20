package com.asteri.wear

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status

/**
 * While the phone plays and the remote is not on screen, an ongoing activity puts an Asteri icon on the watch
 * face and at the front of recent apps, so the remote is one tap away after the watch returns to its face.
 */
object PlaybackChip {
    private const val CHANNEL_ID = "playing"
    private const val OPEN_CHANNEL_ID = "open"
    private const val NOTIFICATION_ID = 1
    private const val OPEN_NOTIFICATION_ID = 2

    // Cleared after this long in case playback ended while the remote was closed.
    private const val TIMEOUT_MS = 2 * 60 * 60 * 1_000L

    fun show(
        context: Context,
        title: String?,
    ) {
        if (!canNotify(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.ongoing_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = openIntent(context)
        val text = title ?: context.getString(R.string.ongoing_status)
        val builder =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_music_note)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(open)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setOngoing(true)
                .setSilent(true)
                .setTimeoutAfter(TIMEOUT_MS)
        OngoingActivity
            .Builder(context, NOTIFICATION_ID, builder)
            .setStaticIcon(R.drawable.ic_music_note)
            .setTouchIntent(open)
            .setStatus(Status.Builder().addTemplate(text).build())
            .build()
            .apply(context)
        notify(context, NOTIFICATION_ID, builder)
    }

    fun hide(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        NotificationManagerCompat.from(context).cancel(OPEN_NOTIFICATION_ID)
    }

    /**
     * Opens the remote from the background. Wear OS lets an app start an activity from the background only
     * through a full-screen notification; without that permission the notification opens it on a tap.
     */
    fun openRemote(context: Context) {
        if (!canNotify(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(OPEN_CHANNEL_ID, context.getString(R.string.open_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val open = openIntent(context)
        val builder =
            NotificationCompat
                .Builder(context, OPEN_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_music_note)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(R.string.ongoing_status))
                .setContentIntent(open)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setTimeoutAfter(OPEN_TIMEOUT_MS)
        val fullScreen = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || manager.canUseFullScreenIntent()
        if (fullScreen) builder.setFullScreenIntent(open, true)
        notify(context, OPEN_NOTIFICATION_ID, builder)
    }

    private const val OPEN_TIMEOUT_MS = 60_000L

    private fun notify(
        context: Context,
        id: Int,
        builder: NotificationCompat.Builder,
    ) {
        try {
            NotificationManagerCompat.from(context).notify(id, builder.build())
        } catch (_: SecurityException) {
            // The user revoked the notification permission after canNotify checked it.
        }
    }

    private fun canNotify(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
