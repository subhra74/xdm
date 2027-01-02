// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.view.PixelCopy
import android.view.Window
import android.webkit.WebView
import java.io.File
import java.util.concurrent.Executors

/**
 * Pictures of the tabs for the tab switcher. A tab is captured when the user leaves it (another tab,
 * the switcher, another screen), at about half the screen width and cut to the card's shape.
 *
 * Kept small on purpose: a capture goes straight to a WebP file in the cache folder and only a few
 * decoded pictures stay in memory ([MAX_CACHE_BYTES], RGB_565), dropped when the app is hidden.
 * Private tabs are never written to disk; their pictures live only in that memory cache. Off on
 * low-RAM devices. Main thread, except the encoding and decoding on [worker].
 */
internal class TabThumbnails(context: Context, val enabled: Boolean) {
    /** Told on the main thread when [tabId]'s picture changed or finished loading. */
    var onChanged: ((tabId: Long) -> Unit)? = null

    private val dir = File(context.cacheDir, "tab-thumbs")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "tab-thumbs") }
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<Long, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }

    /** Tabs whose file is being read, so a fast-scrolling grid asks for each once. */
    private val loading = HashSet<Long>()

    /** Bumped per tab when it is captured or removed, so a late decode doesn't replace a newer picture. */
    private val generation = HashMap<Long, Int>()

    /**
     * Captures what [view] shows now as [tab]'s picture. [window] is the activity's window; from
     * Android 8 the screen's pixels are copied (cheap, and video and WebGL come out right), before
     * that the WebView draws itself into a small bitmap.
     */
    fun capture(window: Window, view: WebView, tab: BrowserTab) {
        if (!enabled || view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) return
        val srcW = view.width
        val srcH = minOf(view.height, (srcW * RATIO).toInt())
        val dstW = minOf(srcW / 2, MAX_WIDTH_PX).coerceAtLeast(1)
        val dstH = (dstW.toLong() * srcH / srcW).toInt().coerceAtLeast(1)
        val bitmap = try {
            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            return
        }
        val id = tab.id
        val gen = bump(id)
        val private = tab.incognito
        if (Build.VERSION.SDK_INT >= 26) {
            val at = IntArray(2)
            view.getLocationInWindow(at)
            val src = Rect(at[0], at[1], at[0] + srcW, at[1] + srcH)
            try {
                PixelCopy.request(window, src, bitmap, { result ->
                    if (result == PixelCopy.SUCCESS) store(id, gen, private, bitmap) else bitmap.recycle()
                }, main)
            } catch (e: IllegalArgumentException) {
                // The window has no surface (it is going away).
                bitmap.recycle()
            }
        } else {
            val canvas = Canvas(bitmap)
            canvas.scale(dstW.toFloat() / srcW, dstW.toFloat() / srcW)
            canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
            try {
                view.draw(canvas)
                store(id, gen, private, bitmap)
            } catch (e: Exception) {
                bitmap.recycle()
            }
        }
    }

    /**
     * [tab]'s picture if it is in memory; otherwise null, and the file (if any) is read in the
     * background and [onChanged] fires once it is ready.
     */
    fun get(tab: BrowserTab): Bitmap? {
        if (!enabled) return null
        cache.get(tab.id)?.let { return it }
        if (tab.incognito || !loading.add(tab.id)) return null
        val id = tab.id
        val gen = generation[id] ?: 0
        val file = file(id)
        worker.execute {
            val bitmap = try {
                if (file.isFile) BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }) else null
            } catch (e: OutOfMemoryError) {
                null
            }
            main.post {
                loading -= id
                if (bitmap != null && (generation[id] ?: 0) == gen) {
                    cache.put(id, bitmap)
                    onChanged?.invoke(id)
                }
            }
        }
        return null
    }

    fun remove(tabId: Long) {
        bump(tabId)
        cache.remove(tabId)
        val file = file(tabId)
        worker.execute { file.delete() }
    }

    fun removeAll() {
        generation.keys.toList().forEach { bump(it) }
        cache.evictAll()
        worker.execute { dir.listFiles()?.forEach { it.delete() } }
    }

    /** Deletes pictures of tabs that no longer exist; called once the saved tabs are restored. */
    fun keepOnly(tabIds: Set<Long>) {
        if (!enabled) {
            worker.execute { dir.deleteRecursively() }
            return
        }
        worker.execute {
            dir.listFiles()?.forEach { f ->
                val id = f.name.removeSuffix(".webp").toLongOrNull()
                if (id == null || id !in tabIds) f.delete()
            }
        }
    }

    /** Frees the decoded pictures; the files stay. */
    fun trim() = cache.evictAll()

    private fun store(id: Long, gen: Int, private: Boolean, argb: Bitmap) {
        worker.execute {
            // Half the memory; the dithering is invisible at this size.
            val small = argb.copy(Bitmap.Config.RGB_565, false)
            val bytes = if (private) null else encode(argb)
            argb.recycle()
            main.post {
                // Closed or captured again meanwhile: this picture is stale.
                if ((generation[id] ?: 0) != gen) return@post
                if (small != null) cache.put(id, small)
                onChanged?.invoke(id)
                // Queued after any delete already waiting, and before any later one.
                if (bytes != null) worker.execute { write(id, bytes) }
            }
        }
    }

    private fun encode(bitmap: Bitmap): ByteArray? {
        val out = java.io.ByteArrayOutputStream(32 * 1024)
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        return if (bitmap.compress(format, QUALITY, out)) out.toByteArray() else null
    }

    /** On [worker]: writes the file through a temporary name so a killed process leaves no half picture. */
    private fun write(id: Long, bytes: ByteArray) {
        try {
            dir.mkdirs()
            val tmp = File(dir, "$id.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file(id))) tmp.delete()
        } catch (e: Exception) {
            Log.w(TabManager.TAG, "Tab picture not saved", e)
        }
    }

    private fun bump(id: Long): Int {
        val next = (generation[id] ?: 0) + 1
        generation[id] = next
        return next
    }

    private fun file(id: Long) = File(dir, "$id.webp")

    companion object {
        /** Height to width of a picture (and of its place on a card): the top of the page. */
        const val RATIO = 1.2f
        private const val MAX_WIDTH_PX = 400
        private const val MAX_CACHE_BYTES = 4 * 1024 * 1024
        private const val QUALITY = 70
    }
}
