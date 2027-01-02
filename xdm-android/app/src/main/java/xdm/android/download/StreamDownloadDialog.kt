// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import xdm.android.AppServices
import xdm.android.BottomSheet
import xdm.android.R
import xdm.capture.AudioMode
import xdm.capture.FormatChoice
import xdm.capture.StreamChoices
import xdm.capture.StreamPick
import xdm.capture.VideoHelper
import xdm.core.downloaders.DashDownloadTaskInfo
import xdm.core.downloaders.HlsDownloadTaskInfo
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.network.http.HeaderMap
import xdm.core.util.CoreUtils
import xdm.core.util.FileUtils
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A stream link (`.m3u8` HLS, `.mpd` DASH) shared from another app: loads the playlist with the same
 * code as the desktop's Stream download dialog ([VideoHelper.loadHls]/[VideoHelper.loadDash] and
 * [StreamChoices]), then offers Quality (and Audio when the stream has separate tracks), the name and
 * the usual destination rows. [onClose] runs when the sheets are gone.
 */
object StreamDownloadDialog {
    private val main = Handler(Looper.getMainLooper())

    fun isStream(url: String, mimeType: String?): Boolean {
        val path = Uri.parse(url).path.orEmpty().lowercase(Locale.ROOT)
        val mime = mimeType.orEmpty().lowercase(Locale.ROOT)
        return path.endsWith(".m3u8") || path.endsWith(".mpd") || "mpegurl" in mime || "dash+xml" in mime
    }

    fun show(activity: Activity, url: String, mimeType: String?, headers: HeaderMap?, cookie: String?, origin: String?, onClose: () -> Unit) {
        // The playlist loaders read CaptureContext, which the capture host sets up. A link shared while the
        // app wasn't running arrives before the browser has created it.
        AppServices.captureHost
        val dash = Uri.parse(url).path.orEmpty().lowercase(Locale.ROOT).endsWith(".mpd") || "dash+xml" in mimeType.orEmpty()
        val cancelled = AtomicBoolean()
        var loaded = false
        val loading = BottomSheet(activity, activity.getString(R.string.stream_download))
            .message(activity.getString(R.string.stream_loading, url))
            .button(android.R.string.cancel) { true }
        loading.setOnDismissListener {
            cancelled.set(true)
            if (!loaded) onClose()
        }
        loading.show()
        thread(name = "stream-load") {
            val result = runCatching {
                if (dash) VideoHelper.loadDash(url, headers.orEmpty(), cookie, cancelled)
                else VideoHelper.loadHls(url, headers.orEmpty(), cookie, cancelled)
            }
            main.post {
                if (cancelled.get() || activity.isFinishing) return@post
                val formats = result.getOrNull()?.let { StreamChoices.of(it) }.orEmpty()
                if (formats.isEmpty()) {
                    val reason = result.exceptionOrNull()?.message ?: activity.getString(R.string.stream_nothing)
                    Toast.makeText(activity, activity.getString(R.string.stream_load_failed, reason), Toast.LENGTH_LONG).show()
                    loading.dismiss()
                    return@post
                }
                loaded = true
                loading.dismiss()
                choose(activity, url, result.getOrThrow().url, formats, headers, cookie, origin, onClose)
            }
        }
    }

    private fun choose(
        activity: Activity, url: String, manifestUrl: String, formats: List<FormatChoice>, headers: HeaderMap?,
        cookie: String?, origin: String?, onClose: () -> Unit,
    ) {
        var format = formats[0]
        var audio = 0
        val pick = { format.audio[audio].pick }
        val nameField = BottomSheet.textField(activity).apply {
            isSingleLine = true
            setText(suggestName(url, pick()))
        }
        val rows = DestinationRows(activity, nameField.text.toString(), url, origin, autoCategory = true)
        nameField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = rows.fileNameChanged(s.toString())
        })
        fun field(onClick: () -> Unit) = TextView(activity, null, 0, R.style.Xdm_FieldValue).apply {
            isClickable = true
            setOnClickListener { onClick() }
        }
        lateinit var audioValue: TextView
        lateinit var audioLabel: TextView
        lateinit var qualityValue: TextView
        fun refresh() {
            qualityValue.text = format.label
            val choose = format.audioMode == AudioMode.CHOOSE && format.audio.size > 1
            audioLabel.visibility = if (choose) android.view.View.VISIBLE else android.view.View.GONE
            audioValue.visibility = audioLabel.visibility
            audioValue.text = format.audio[audio].label
            val size = format.audio[audio].size
            rows.size = size?.neededBytes
            rows.sizeInfo.text = size?.text ?: "---"
        }
        qualityValue = field {
            BottomSheet(activity, activity.getString(R.string.stream_quality))
                .choices(formats.map { f -> listOfNotNull(f.label, f.size?.text).joinToString(" · ") }, formats.indexOf(format)) {
                    format = formats[it]
                    audio = 0
                    refresh()
                }.show()
        }
        audioValue = field {
            BottomSheet(activity, activity.getString(R.string.stream_audio))
                .choices(format.audio.map { it.label }, audio) {
                    audio = it
                    refresh()
                }.show()
        }
        audioLabel = DestinationRows.fieldLabel(activity, R.string.stream_audio)
        refresh()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            listOf(
                DestinationRows.fieldLabel(activity, R.string.stream_quality), qualityValue, audioLabel, audioValue,
                DestinationRows.fieldLabel(activity, R.string.field_file), nameField, rows.view,
            ).forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        }
        val sheet = BottomSheet(activity, activity.getString(R.string.stream_download)).add(content)
        sheet.setOnDismissListener { onClose() }
        sheet.buttons(R.string.action_download) {
            val name = FileUtils.sanitizeFileName(nameField.text.toString().trim())?.takeIf { it.isNotBlank() }
            if (name == null) {
                nameField.error = activity.getString(R.string.rename_invalid)
                return@buttons false
            }
            val folder = rows.folder
            val categoryId = rows.categoryId
            val segments = rows.segments
            val chosen = pick()
            val add = { thread(name = "add-stream") {
                val id = start(chosen, manifestUrl, name, folder, categoryId, segments, headers, cookie, origin)
                main.post {
                    if (!activity.isFinishing) Toast.makeText(activity, activity.getString(R.string.download_added, name), Toast.LENGTH_SHORT).show()
                }
                id
            }; Unit }
            MobileData.downloadButton(activity, sheet, folder, add)
        }
        sheet.show()
    }

    private fun start(
        pick: StreamPick, manifestUrl: String, name: String, folder: String, categoryId: String?, segments: Int,
        headers: HeaderMap?, cookie: String?, origin: String?,
    ): Long {
        val downloads = Downloads.instance
        val temp = downloads.settings.tempFolder
        return when (pick) {
            is StreamPick.Hls -> downloads.manager.startHlsDownload(
                HlsDownloadTaskInfo(
                    id = CoreUtils.uniqueId(), fileName = name, tempDir = temp, respectFileName = true,
                    cookie = cookie, headers = headers, origin = origin, categoryId = categoryId,
                    targetFolder = folder, maxPiece = segments, authInfo = null, url = pick.url,
                    audioUrl = pick.audioUrl, audioOnly = pick.audioOnly, independent = pick.independent,
                )
            )
            is StreamPick.Dash -> downloads.manager.startDashDownload(
                DashDownloadTaskInfo(
                    id = CoreUtils.uniqueId(), fileName = name, tempDir = temp, respectFileName = true,
                    cookie = cookie, headers = headers, origin = origin, categoryId = categoryId,
                    targetFolder = folder, maxPiece = segments, authInfo = null,
                    videoSegments = pick.video.segments, audioSegments = pick.audio.segments,
                    url = manifestUrl, audioMime = pick.audio.mimeType, videoMime = pick.video.mimeType,
                )
            )
            is StreamPick.Http -> downloads.manager.startHttpDownload(
                HttpDownloadTaskInfo(
                    id = CoreUtils.uniqueId(), url = pick.url, fileName = name, respectFileName = true,
                    cookie = cookie, headers = headers, origin = origin, categoryId = categoryId,
                    targetFolder = folder, maxPiece = segments, authInfo = null, knownFileSize = null,
                )
            )
        }
    }

    /** A name from the URL; "master", "index" and the like give way to the folder or host name. */
    private fun suggestName(url: String, pick: StreamPick): String {
        val ext = when (pick) {
            is StreamPick.Hls -> "mp4"
            is StreamPick.Dash -> pick.extension
            is StreamPick.Http -> pick.extension
        }
        val uri = Uri.parse(url)
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        val last = segments.lastOrNull()?.substringBeforeLast('.')
        val generic = setOf("master", "index", "playlist", "manifest", "chunklist", "prog_index", "stream", "main", "video")
        val base = when {
            last != null && last.lowercase(Locale.ROOT) !in generic -> last
            segments.size >= 2 -> segments[segments.size - 2]
            else -> uri.host ?: "stream"
        }
        return FileUtils.sanitizeFileName("$base.$ext") ?: "stream.$ext"
    }
}
