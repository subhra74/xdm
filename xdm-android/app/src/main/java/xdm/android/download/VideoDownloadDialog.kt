// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import xdm.android.AppServices
import xdm.android.BottomSheet
import xdm.android.R
import xdm.capture.CaptureContext
import xdm.capture.VideoHelper
import xdm.core.downloaders.DashDownloadTaskInfo
import xdm.core.downloaders.HlsDownloadTaskInfo
import xdm.core.downloaders.SubtitleTrack
import xdm.core.util.FormatHelper
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Download a video picked in the browser, like the desktop's video dialog: its preview, the file name,
 * category with the size (or a stream's quality) beside it, folder, free space, subtitles when the stream has
 * any, and segments. Download opens the [ProgressSheet].
 */
object VideoDownloadDialog {
    fun show(activity: Activity, videoId: Long, fileName: String, size: Long) {
        val tracker = CaptureContext.tracker
        val http = tracker.getHttpVideo(videoId)
        val stream = tracker.getHlsVideo(videoId) ?: tracker.getDashVideo(videoId)
        // A subtitle file the page loaded: downloaded like a plain file, optionally as SRT.
        val captured = tracker.getSubtitle(videoId)
        if (http == null && stream == null && captured == null) {
            Toast.makeText(activity, R.string.video_gone, Toast.LENGTH_LONG).show()
            return
        }
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val nameField = BottomSheet.textField(activity).apply {
            hint = activity.getString(R.string.new_download_name)
            isSingleLine = true
            setText(fileName)
        }
        val knownSize = size.takeIf { it > 0 }

        val hls = stream as? HlsDownloadTaskInfo
        val dash = stream as? DashDownloadTaskInfo
        val rows = DestinationRows(
            activity, fileName, http?.url ?: captured?.task?.url ?: hls?.url ?: dash?.url,
            http?.origin ?: captured?.task?.origin ?: hls?.origin ?: dash?.origin,
            autoCategory = true,
        )
        val display = tracker.getDisplayInfo(videoId)
        // A stream's size comes from its playlists: an estimate, unless byte ranges give it exactly.
        fun streamInfo(d: xdm.capture.StreamingVideoDisplayInfo?) = d?.streamSummary
            ?: if (stream is DashDownloadTaskInfo) "DASH" else "HLS"
        val isStream = http == null && captured == null
        rows.size = if (isStream) display?.streamSize?.neededBytes else knownSize
        rows.sizeInfo.text = when {
            isStream -> streamInfo(display)
            else -> knownSize?.let { FormatHelper.formatSize(it.toDouble()) } ?: "---"
        }
        if (isStream && display?.streamSize == null) {
            // No player loaded a variant of this master: load it once now for the size.
            VideoHelper.sizeCapturedStream(videoId) { updated ->
                activity.runOnUiThread {
                    if (!rows.sizeInfo.isAttachedToWindow) return@runOnUiThread
                    rows.sizeInfo.text = streamInfo(updated)
                    rows.size = updated.streamSize?.neededBytes
                }
            }
        }
        nameField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                rows.fileNameChanged(s.toString())
            }
        })

        val tracks = when (stream) {
            is HlsDownloadTaskInfo -> stream.subtitles
            is DashDownloadTaskInfo -> stream.subtitles
            else -> emptyList()
        }
        var subtitle: SubtitleTrack? = defaultSubtitle(tracks)

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
            if (captured == null) addView(preview(activity, videoId), dp(128), dp(72))
            addView(DestinationRows.fieldLabel(activity, R.string.field_file))
            addView(nameField, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(rows.view)
        }
        if (tracks.isNotEmpty()) {
            val value = TextView(activity, null, 0, R.style.Xdm_FieldValue)
            fun showSubtitle() {
                value.text = subtitle?.let { subtitleLabel(activity, it) } ?: activity.getString(R.string.subtitles_none)
            }
            showSubtitle()
            value.isClickable = true
            value.setOnClickListener {
                val choices = listOf<SubtitleTrack?>(null) + tracks
                BottomSheet(activity, activity.getString(R.string.field_subtitles))
                    .choices(
                        choices.map { it?.let { t -> subtitleLabel(activity, t) } ?: activity.getString(R.string.subtitles_none) },
                        choices.indexOf(subtitle),
                    ) {
                        subtitle = choices[it]
                        showSubtitle()
                    }
                    .show()
            }
            // Above Segments, the last of the shared rows.
            val at = rows.view.childCount - 1
            rows.view.addView(DestinationRows.fieldLabel(activity, R.string.field_subtitles), at,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            rows.view.addView(value, at + 1,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val settings = Downloads.instance.settings
        val srt = captured?.takeIf { it.format.convertible }?.let { sub ->
            CheckBox(activity).apply {
                setText(R.string.save_as_srt)
                isChecked = settings.saveSubtitlesAsSrt
                // The name shown is the name saved: its extension follows the choice.
                fun swapExtension() {
                    val (from, to) = if (isChecked) sub.format.ext to "srt" else "srt" to sub.format.ext
                    val name = nameField.text.toString()
                    if (name.endsWith(".$from", ignoreCase = true)) nameField.setText(name.dropLast(from.length) + to)
                }
                swapExtension()
                setOnCheckedChangeListener { _, _ -> swapExtension() }
            }.also {
                // Above Segments, the last of the shared rows.
                rows.view.addView(it, rows.view.childCount - 1,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        val sheet = BottomSheet(activity, activity.getString(R.string.video_download)).add(content)
        sheet.buttons(R.string.action_download) {
                val name = nameField.text.toString().trim()
                if (name.isEmpty()) {
                    nameField.error = activity.getString(R.string.file_name_missing)
                    return@buttons false
                }
                val categoryId = rows.categoryId
                val folder = rows.folder
                val segments = rows.segments
                val track = subtitle
                val convertToSrt = srt?.isChecked == true
                if (srt != null && settings.saveSubtitlesAsSrt != convertToSrt) settings.saveSubtitlesAsSrt = convertToSrt
                val add = { thread(name = "add-video") {
                    val id = Downloads.instance.addVideo(videoId, name, categoryId, folder, segments, track, convertToSrt)
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        if (id == null) Toast.makeText(activity, R.string.video_gone, Toast.LENGTH_LONG).show()
                        else ProgressSheet.show(activity, id)
                    }
                }; Unit }
                MobileData.downloadButton(activity, sheet, folder, add)
            }
        sheet.show()
    }

    /** The video's first frame when the picker has one, else the play badge on a dim frame. */
    private fun preview(activity: Activity, videoId: Long): View {
        val density = activity.resources.displayMetrics.density
        val frame = FrameLayout(activity).apply {
            setBackgroundResource(R.drawable.video_thumb_bg)
            // The preview follows the frame's rounded corners.
            clipToOutline = true
        }
        val bitmap = AppServices.videoPreviews.takeIf { it.enabled }?.get(videoId)
        if (bitmap != null) {
            frame.addView(ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(bitmap)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        } else {
            val size = (26 * density).toInt()
            frame.addView(ImageView(activity).apply {
                setBackgroundResource(R.drawable.video_play_badge_bg)
                setImageResource(R.drawable.ic_play)
                val pad = (6 * density).toInt()
                setPadding(pad + 1, pad, pad, pad)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        }
        return frame
    }

    /**
     * The system language's track (a full one before a forced one), else the one the manifest marks
     * default, else none; as the desktop picks.
     */
    private fun defaultSubtitle(tracks: List<SubtitleTrack>): SubtitleTrack? {
        val system = Locale.getDefault().language
        return tracks.sortedBy { it.forced }.firstOrNull { sameLanguage(it.language, system) }
            ?: tracks.firstOrNull { it.isDefault && !it.forced }
    }

    private fun sameLanguage(tag: String, language: String): Boolean =
        tag.isNotBlank() && Locale.forLanguageTag(tag).language.equals(language, ignoreCase = true)

    /** The manifest's name for the track, else its language's name in the UI language. */
    private fun subtitleLabel(activity: Activity, track: SubtitleTrack): String {
        val base = track.name.ifBlank {
            Locale.forLanguageTag(track.language).displayName.ifBlank { track.language.ifBlank { "?" } }
        }
        return if (track.forced) activity.getString(R.string.subtitle_forced, base) else base
    }
}
