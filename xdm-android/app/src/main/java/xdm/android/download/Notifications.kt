// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import xdm.android.MainActivity
import xdm.android.R
import xdm.core.downloaders.DownloadError
import xdm.core.util.FormatHelper
import xdm.manager.RecordStatus

/**
 * XDM's notifications: one ongoing notification for everything that transfers (the foreground
 * service's), one per finished file (tap opens it), one per failure, and "tap to continue" after
 * Android paused downloads. Taps open [MainActivity] with an [EXTRA_ACTION].
 */
object Notifications {
    const val ID_PROGRESS = 1
    private const val ID_TIMEOUT = 2

    const val EXTRA_ACTION = "xdm.action"
    const val EXTRA_ID = "xdm.id"
    const val ACTION_SHOW_DOWNLOADS = "downloads"
    const val ACTION_OPEN_FILE = "open"
    const val ACTION_RESUME_TIMED_OUT = "resume"
    const val ACTION_GRANT_FOLDER = "grant"
    /** One download in the Downloads tab (Add torrent's Show over another app). */
    const val ACTION_SHOW_DOWNLOAD = "show-download"

    private const val CHANNEL_PROGRESS = "progress"
    private const val CHANNEL_DONE = "done"
    private const val CHANNEL_PROBLEMS = "problems"

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    private fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = manager(context)
        if (nm.getNotificationChannel(CHANNEL_PROGRESS) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, context.getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, context.getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROBLEMS, context.getString(R.string.channel_problems), NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun builder(context: Context, channel: String): Notification.Builder {
        ensureChannels(context)
        return if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, channel)
        else @Suppress("DEPRECATION") Notification.Builder(context)
    }

    private fun tap(context: Context, requestCode: Int, action: String, id: Long = 0): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ACTION, action)
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getActivity(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** The foreground service's notification: how many downloads run and their combined speed. */
    fun progress(context: Context): Notification {
        val active = Downloads.instance.store.filter { it.status.isActive }
        val running = active.filter { it.status == RecordStatus.DOWNLOADING }
        val speed = running.sumOf { it.speed.toDouble() }
        val size = active.sumOf { it.size.coerceAtLeast(0) }
        val done = active.sumOf { it.downloaded }
        val title = context.resources.getQuantityString(R.plurals.notify_downloading, active.size, active.size)
        val text = if (running.isEmpty()) context.getString(R.string.notify_waiting)
        else FormatHelper.formatSize(speed) + "/s"
        val b = builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(tap(context, 1, ACTION_SHOW_DOWNLOADS))
        if (size > 0) b.setProgress(1000, (done * 1000 / size).toInt().coerceIn(0, 1000), false)
        else b.setProgress(0, 0, true)
        return b.build()
    }

    fun updateProgress(context: Context) {
        manager(context).notify(ID_PROGRESS, progress(context))
    }

    fun completed(context: Context, id: Long, folder: String, fileName: String) {
        val n = builder(context, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(fileName)
            .setContentText(context.getString(R.string.notify_completed))
            .setAutoCancel(true)
            .setContentIntent(tap(context, notificationId(id), ACTION_OPEN_FILE, id))
            .build()
        manager(context).notify(notificationId(id), n)
    }

    /** What went wrong, in words; also shown by the progress sheet. */
    fun errorText(context: Context, error: DownloadError?, needsGrant: Boolean, needsPermission: Boolean = false): String = context.getString(
        when {
            needsPermission -> R.string.error_needs_permission
            needsGrant -> R.string.error_needs_grant
            error == DownloadError.DiskSpaceError -> R.string.error_disk
            error == DownloadError.NetworkError -> R.string.error_network
            error == DownloadError.LinkExpired || error == DownloadError.SessionExpired -> R.string.error_link_expired
            error == DownloadError.OutputWriteError -> R.string.error_output
            error == DownloadError.TlsError -> R.string.error_tls
            else -> R.string.error_generic
        }
    )

    fun failed(context: Context, id: Long, fileName: String, error: DownloadError, needsGrant: Boolean, needsPermission: Boolean = false) {
        val text = errorText(context, error, needsGrant, needsPermission)
        val n = builder(context, CHANNEL_PROBLEMS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(fileName)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(
                tap(context, notificationId(id), if (needsGrant) ACTION_GRANT_FOLDER else ACTION_SHOW_DOWNLOADS, id)
            )
            .build()
        manager(context).notify(notificationId(id), n)
    }

    fun timedOut(context: Context) {
        val n = builder(context, CHANNEL_PROBLEMS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(context.getString(R.string.notify_paused_title))
            .setContentText(context.getString(R.string.notify_paused_body))
            .setAutoCancel(true)
            .setContentIntent(tap(context, 2, ACTION_RESUME_TIMED_OUT))
            .build()
        manager(context).notify(ID_TIMEOUT, n)
    }

    fun cancel(context: Context, id: Long) = manager(context).cancel(notificationId(id))

    /** Per-download ids, clear of the fixed ones. */
    private fun notificationId(id: Long) = (id xor (id ushr 32)).toInt() or 0x100
}
