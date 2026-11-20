// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.torrent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import xdm.android.download.Downloads
import xdm.core.downloaders.TorrentDownloadTaskInfo
import xdm.manager.torrent.NativeTorrent

/**
 * Debug builds only: adds a magnet as a torrent download, until the app has its own way in
 * (private-docs/docs/torrent-android-saf.md §4, the spike).
 *
 *     adb shell am broadcast -n com.xtremedownloadmanager.android/xdm.android.torrent.TorrentDebugReceiver \
 *         --es magnet 'magnet:?xt=urn:btih:...' --es folder /storage/XXXX-XXXX/Torrents
 *
 * With only `--es peer <ip:port>` (and `--es key <40 hex>`), connects a torrent already in the session to that
 * peer: after a restart it is added back from its saved metadata, without the magnet's `x.pe`.
 */
class TorrentDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val magnet = intent.getStringExtra("magnet")
        val folder = intent.getStringExtra("folder")
        val peer = intent.getStringExtra("peer")
        val peerKey = intent.getStringExtra("key")
        if (peer != null && peerKey != null && magnet == null) {
            Thread {
                val ok = runCatching {
                    Downloads.instance.manager.torrents.start()
                        .addPeer(peerKey, peer.substringBeforeLast(':'), peer.substringAfterLast(':').toInt())
                }
                Log.i(TAG, "Peer $peer for $peerKey: ${ok.exceptionOrNull() ?: "added"}")
            }.start()
            return
        }
        if (magnet == null || folder == null) {
            Log.w(TAG, "Needs --es magnet <uri> --es folder <path>")
            return
        }
        val pending = goAsync()
        Thread {
            try {
                val manager = Downloads.instance.manager
                if (!manager.torrents.available) {
                    Log.w(TAG, "No torrent library in this build")
                    return@Thread
                }
                val key = NativeTorrent.magnetHash(magnet)?.lowercase()
                if (key == null) {
                    Log.w(TAG, "Not a magnet link: $magnet")
                    return@Thread
                }
                val name = Regex("[?&]dn=([^&]+)").find(magnet)?.groupValues?.get(1)
                    ?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: key
                val task = TorrentDownloadTaskInfo(System.currentTimeMillis(), key, name, folder, magnet, null)
                val id = manager.startTorrentDownload(task, null)
                Log.i(TAG, "Torrent $key -> $folder: download ${id ?: "not added (already in the list?)"}")
            } catch (e: Exception) {
                Log.e(TAG, "Adding the magnet failed", e)
            } finally {
                pending.finish()
            }
        }.start()
    }

    private companion object {
        const val TAG = "XdmTorrentDebug"
    }
}
