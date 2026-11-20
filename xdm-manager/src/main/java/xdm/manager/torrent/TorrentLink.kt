// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager.torrent

import xdm.core.network.http.HeaderMap
import xdm.core.network.http.impl.HttpClientImpl
import xdm.core.util.Logger
import java.io.ByteArrayOutputStream

/** A link to a .torrent file, fetched by XDM itself (the small file is opened in Add torrent, not downloaded). */
object TorrentLink {
    /** libtorrent's own limit for a .torrent file it loads. */
    private const val MAX_BYTES = 10 * 1024 * 1024

    /**
     * Downloads [url] with [client] (closed here) and returns it when [isTorrent] accepts it (at most 10 MB); null
     * on any HTTP error or when it is something else (an HTML sign-in page, say). Blocking.
     */
    fun fetch(
        client: HttpClientImpl, url: String, headers: HeaderMap? = null, cookie: String? = null,
        isTorrent: (ByteArray) -> Boolean,
    ): ByteArray? {
        try {
            val response = client.getResponse(url, headers, cookie, null).getOrThrow()
            val bytes = response.use {
                if (it.statusCode !in 200..299) {
                    Logger.info("Torrent", "Torrent link got HTTP ${it.statusCode}: $url")
                    return null
                }
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                it.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES) return null
                    }
                }
                out.toByteArray()
            }
            return bytes.takeIf(isTorrent)
        } finally {
            client.close()
        }
    }
}
