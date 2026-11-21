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
import xdm.manager.DbRecord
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

    /**
     * The foreground service's notification: one download by name, or how many run; their combined
     * progress and speed.
     */
    fun progress(context: Context): Notification {
        val active = Downloads.instance.store.filter { it.status.isActive }
        val running = active.filter { it.status == RecordStatus.DOWNLOADING }
        val speed = running.sumOf { it.speed.toDouble() }
        val permille = combinedProgress(active)
        val title = active.singleOrNull()?.fileName
            ?: context.resources.getQuantityString(R.plurals.notify_downloading, active.size, active.size)
        // Joining or moving files transfer nothing over the network, but they are under way, not waiting.
        val working = active.filter {
            it.status == RecordStatus.DOWNLOADING || it.status == RecordStatus.ASSEMBLING || it.status == RecordStatus.MOVING
        }
        val single = active.singleOrNull()
        val text = when {
            working.isEmpty() -> context.getString(R.string.notify_waiting)
            single?.status == RecordStatus.ASSEMBLING -> context.getString(R.string.status_assembling, single.progress)
            single?.status == RecordStatus.MOVING -> context.getString(R.string.status_moving, single.progress)
            else -> listOfNotNull(
                permille?.let { "${it / 10}%" }, FormatHelper.formatSize(speed).takeIf { running.isNotEmpty() }?.plus("/s"),
            ).joinToString(" · ")
        }
        val b = builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(tap(context, 1, ACTION_SHOW_DOWNLOADS))
        if (permille != null) b.setProgress(1000, permille, false) else b.setProgress(0, 0, true)
        return b.build()
    }

    /**
     * Combined progress in thousandths, null while none of [records] has any yet (probing, a stream before its
     * first segment). Each download's own percentage counts, not bytes: HLS/DASH and torrents before their
     * metadata have no size, and summing bytes let their data fill the bar while they still ran. Weighted by
     * size when every download has one, else each counts the same.
     */
    internal fun combinedProgress(records: List<DbRecord>): Int? {
        if (records.isEmpty() || records.all { it.progress <= 0 && it.size <= 0 }) return null
        val fraction = if (records.all { it.size > 0 }) {
            records.sumOf { it.size * it.progress.coerceIn(0, 100) / 100.0 } / records.sumOf { it.size }
        } else {
            records.sumOf { it.progress.coerceIn(0, 100) / 100.0 } / records.size
        }
        return (fraction * 1000).toInt().coerceIn(0, 1000)
    }

    fun updateProgress(context: Context) {
        manager(context).notify(ID_PROGRESS, progress(context))
    }

    /**
     * Removes the progress notification once the service has stopped. Stopping the service removes it too, but an
     * update the ticker posted just before is delivered after that and would come back as a plain ongoing
     * notification ("Downloading 0 files") that nothing removes. Posted after it, this cancel is delivered later.
     */
    fun cancelProgress(context: Context) = manager(context).cancel(ID_PROGRESS)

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
