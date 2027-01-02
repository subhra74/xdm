// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import xdm.android.R
import xdm.manager.RecordStatus

/**
 * "Download on Wi-Fi only". On a metered network (mobile data, a metered hotspot) it pauses what runs or
 * waits, and anything that starts meanwhile, and remembers those downloads; on an unmetered network, or
 * when the setting is switched off, it resumes exactly them, not what the user paused.
 *
 * What the user starts on mobile data is asked about first ([MobileData]): "Download now" exempts those
 * downloads ([allow], or [allowNext] for one not added yet) until they end or Wi-Fi returns; "Wait for
 * Wi-Fi" leaves them to this watcher ([queue]). One per process, started with the first screen; main thread.
 */
class NetworkWatcher(private val context: Context, private val downloads: Downloads) : AndroidUiSink.Listener {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    /** Downloads this watcher paused, to resume on Wi-Fi; kept across restarts. */
    private val paused = LinkedHashSet<Long>(
        prefs.getString(KEY_PAUSED, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()
    )
    private var started = false

    /** Downloads the user chose to run on mobile data anyway. */
    private val exempt = HashSet<Long>()

    /** Downloads about to be added that the user chose to run on mobile data anyway. */
    private var allowedStarts = 0

    fun start() {
        if (started) return
        started = true
        downloads.host.ui.addListener(this)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                main.post { check() }
            }

            override fun onAvailable(network: Network) {
                main.post { check() }
            }
        })
        check()
    }

    /** Whether downloads must wait now: Wi-Fi only is on and the current network is metered. */
    fun mustWait(): Boolean = downloads.settings.wifiOnly && cm.activeNetwork != null && cm.isActiveNetworkMetered

    /** [ids] may run on mobile data until they end or Wi-Fi returns. */
    fun allow(ids: Collection<Long>) {
        exempt.addAll(ids)
        paused.removeAll(ids.toSet())
        save()
    }

    /** The next [count] downloads to start may run on mobile data (added after this call). */
    fun allowNext(count: Int = 1) {
        allowedStarts += count
    }

    /** [ids] wait, paused, and start on Wi-Fi. */
    fun queue(ids: Collection<Long>) {
        if (paused.addAll(ids)) save()
    }

    /** The network or the setting changed: pause or resume. */
    fun check() {
        if (mustWait()) {
            downloads.store.filter { it.status.isRunningOrQueued() && it.id !in exempt }.forEach { pause(it.id, it.fileName, quiet = true) }
            return
        }
        exempt.clear()
        allowedStarts = 0
        if (paused.isNotEmpty() && (!downloads.settings.wifiOnly || cm.activeNetwork != null)) {
            val ids = paused.toList()
            paused.clear()
            save()
            ids.forEach { id ->
                if (downloads.store.getById(id)?.status == RecordStatus.PAUSED) downloads.manager.resumeDownload(id)
            }
        }
    }

    /**
     * A download started (or was resumed) while it must wait: back to paused, with a note, unless the user
     * chose to run it now.
     */
    override fun onUpdated(id: Long) {
        val rec = downloads.store.getById(id)
        if (rec == null || rec.status == RecordStatus.FINISHED) {
            exempt.remove(id)
            return
        }
        if (!mustWait() || id in exempt || !rec.status.isRunningOrQueued()) return
        if (allowedStarts > 0) {
            allowedStarts--
            exempt.add(id)
            return
        }
        pause(id, rec.fileName, quiet = false)
    }

    private fun pause(id: Long, name: String, quiet: Boolean) {
        downloads.manager.stopDownload(id)
        if (paused.add(id)) save()
        if (!quiet) Toast.makeText(context, context.getString(R.string.waiting_for_wifi, name), Toast.LENGTH_SHORT).show()
    }

    private fun save() = prefs.edit().putString(KEY_PAUSED, paused.joinToString(",")).apply()

    private fun RecordStatus.isRunningOrQueued() = this == RecordStatus.DOWNLOADING || this == RecordStatus.READY

    private companion object {
        const val KEY_PAUSED = "wifi_paused"
    }
}
