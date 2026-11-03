// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import xdm.capture.CaptureHandler
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Thumbnails for the video picker, as the extension's popup makes them: the capture module reads
 * the first keyframe of a previewable capture ([CaptureHandler.loadPreview], the desktop's
 * `/preview`), [PreviewDecoder] turns it into a small bitmap. Kept per video for the process, so
 * reopening the picker shows them at once; a video without a preview is not asked again. Two loads
 * at a time (the popup's five is too many for a phone sharing the network with the page). Main
 * thread, apart from the loads.
 *
 * Whether previews are shown at all is the user's choice ([enabled], the extension's "Video
 * previews" toggle), remembered.
 */
class VideoPreviews(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val width = (THUMB_WIDTH_DP * context.resources.displayMetrics.density).toInt()
    private val main = Handler(Looper.getMainLooper())

    /** About 4 MB at the most: a 16:9 thumbnail is ~0.1 MB. */
    private val cache = object : LruCache<Long, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private val failed = HashSet<Long>()
    private val loading = HashSet<Long>()
    private val listeners = ArrayList<() -> Unit>()

    private val loader = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(),
        { r -> Thread(r, "video-preview").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    var enabled: Boolean = prefs.getBoolean(KEY_ENABLED, true)
        set(value) {
            field = value
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    /** [listener] runs on the main thread whenever a preview arrives. */
    fun addListener(listener: () -> Unit) = listeners.add(listener)

    fun removeListener(listener: () -> Unit) = listeners.remove(listener)

    /** The preview of [videoId] if there is one already; otherwise starts loading it (once). */
    fun get(videoId: Long): Bitmap? {
        cache.get(videoId)?.let { return it }
        if (enabled && videoId !in failed && loading.add(videoId)) load(videoId)
        return null
    }

    /** True while the preview of [videoId] is on its way. */
    fun isLoading(videoId: Long) = videoId in loading

    private fun load(videoId: Long) {
        loader.execute {
            val bitmap = try {
                CaptureHandler.loadPreview(videoId)?.let { PreviewDecoder.decode(it, width) }
            } catch (e: Exception) {
                Log.d(TAG, "No preview for $videoId: ${e.message}")
                null
            }
            main.post {
                loading.remove(videoId)
                if (bitmap != null) cache.put(videoId, bitmap) else failed.add(videoId)
                listeners.toList().forEach { it() }
            }
        }
    }

    companion object {
        private const val TAG = "XDM.preview"
        private const val PREFS = "video_button"
        private const val KEY_ENABLED = "previews"

        /** Decoded at the row thumbnail's width in pixels (video_row.xml). */
        private const val THUMB_WIDTH_DP = 96
    }
}
