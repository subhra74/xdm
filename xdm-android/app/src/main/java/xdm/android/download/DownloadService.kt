// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the process alive while anything transfers (private-docs/docs/android-app.md §7): one `dataSync`
 * foreground service with the combined progress notification, a partial wake lock and a Wi-Fi lock. The
 * engine itself lives in the process, not here; the manager starts and stops this through
 * [PlatformHooks.keepAwake][xdm.manager.PlatformHooks.keepAwake].
 *
 * On Android 15+ `dataSync` gets 6 hours per day in the background: at the limit [onTimeout] pauses
 * every download and posts "tap to continue", whose tap opens XDM (which resets the budget) and resumes them.
 */
class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val ticker = object : Runnable {
        override fun run() {
            Notifications.updateProgress(this@DownloadService)
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("WakelockTimeout") // Held exactly while downloads run; released in onDestroy.
    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xdm:downloads").apply { acquire() }
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(mode, "xdm:downloads")?.apply { setReferenceCounted(false); acquire() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = Notifications.progress(this)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notifications.ID_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(Notifications.ID_PROGRESS, notification)
        }
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, TICK_MS)
        // A killed process comes back with its downloads paused; nothing to restart here.
        return START_NOT_STICKY
    }

    /** Android 15+: the daily `dataSync` budget is spent. Must stop within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "dataSync time limit reached; pausing downloads")
        Downloads.instance.pauseForTimeout()
        Notifications.timedOut(this)
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        Notifications.cancelProgress(this)
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        running.set(false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "XdmDownloads"
        private const val TICK_MS = 1000L
        private val running = AtomicBoolean()

        /** Starts the service while [on], stops it otherwise. Idempotent; any thread. */
        fun setActive(context: Context, on: Boolean) {
            val intent = Intent(context, DownloadService::class.java)
            if (!on) {
                if (running.compareAndSet(true, false)) context.stopService(intent)
                return
            }
            if (!running.compareAndSet(false, true)) return
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException (12+): started from the background, or (15+) the
                // daily budget is spent. The downloads run while the process lives; the user is told to open XDM.
                running.set(false)
                val budget = Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException
                Log.w(TAG, "Foreground service not allowed (budget=$budget)", e)
                Notifications.timedOut(context)
            }
        }
    }
}
