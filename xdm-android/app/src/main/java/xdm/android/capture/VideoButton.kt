// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Dialog
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import xdm.android.R
import xdm.android.browser.BrowserTab
import xdm.capture.CaptureContext
import xdm.capture.CaptureHandler
import xdm.capture.DetectedVideoInfo
import xdm.capture.ExtensionMessage
import xdm.core.util.FormatHelper
import kotlin.math.hypot

/**
 * The floating video button over the page and the picker it opens: shown while the current tab
 * has captured videos, with their count.
 *
 * The button can be dragged anywhere over the page; let go, it snaps to the nearer side and keeps
 * its height, both remembered. Dropped on the X that appears at the bottom while dragging, it is
 * closed: it then shows as a badge in the address bar ([addressBadge]) on every page with videos,
 * until a tap on the badge brings it back. In fullscreen video it sits in the top corner of the
 * fullscreen view, smaller and half transparent, and doesn't drag. Main thread.
 */
class VideoButton(
    private val context: Context,
    private val pageArea: FrameLayout,
    private val addressBadge: TextView,
    private val host: AndroidCaptureHost,
    private val previews: VideoPreviews,
    private val currentTab: () -> BrowserTab,
) : AndroidCaptureHost.Listener {
    private val view: View = LayoutInflater.from(context).inflate(R.layout.video_button, pageArea, false)
    private val fab = view.findViewById<ImageButton>(R.id.video_fab)
    private val count = view.findViewById<TextView>(R.id.video_fab_count)
    private val closeTarget: View = LayoutInflater.from(context).inflate(R.layout.video_close_target, pageArea, false)
    private val animate = !(context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
    private val density = context.resources.displayMetrics.density
    private val margin = (16 * density).toInt()
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Moved into the address bar by the user; stays so until the badge is tapped. */
    private var closed = prefs.getBoolean(KEY_CLOSED, false)

    /** Which side it rests on, and how far down: 0 at the top of the page area, 1 at the bottom. */
    private var onLeft = prefs.getBoolean(KEY_LEFT, false)
    private var heightFraction = prefs.getFloat(KEY_HEIGHT, 1f)

    /** Whether the page is what the user sees (not the new tab page, not another bottom tab). */
    private var pageShown = false

    /** Whether the address bar has room for the badge now (not while typing a URL). */
    private var badgeRoom = false
    private var compactBadge = false
    private var shownCount = 0
    private var badgeCount = 0
    private var fullscreen: FrameLayout? = null
    private var picker: Picker? = null

    /** True while the button shrinks away after being dropped on the X. */
    private var closing = false

    init {
        // The target first, so the button is dragged over it, not under it.
        pageArea.addView(closeTarget)
        pageArea.addView(view)
        pageArea.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) place()
        }
        fab.setOnClickListener { openPicker() }
        fab.setOnTouchListener(DragListener())
        fab.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                // Dragging is out of reach with a screen reader: the same move as a named action.
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.action_video_to_address_bar, context.getString(R.string.video_close_target)))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (action != R.id.action_video_to_address_bar) return super.performAccessibilityAction(host, action, args)
                close()
                return true
            }
        }
        addressBadge.setOnClickListener { restore() }
        host.addListener(this)
    }

    fun setPageShown(shown: Boolean) {
        pageShown = shown
        update()
    }

    /** Called with the toolbar's state: whether the badge may show, and whether it shows its count. */
    fun setBadgeRoom(room: Boolean, compact: Boolean) {
        if (badgeRoom == room && compactBadge == compact) return
        badgeRoom = room
        compactBadge = compact
        update()
    }

    /** Re-reads the current tab's videos; call when the tab or its page changed. */
    fun update() {
        val videos = videosFor(currentTab())
        val have = pageShown && videos.isNotEmpty()
        val floating = have && !closed
        if (floating) {
            count.text = videos.size.toString()
            fab.contentDescription = context.resources.getQuantityString(R.plurals.video_button_description, videos.size, videos.size)
            if (view.visibility != View.VISIBLE) appear(firstOnPage = shownCount == 0) else if (videos.size > shownCount) pulse(fab)
        } else if (view.visibility == View.VISIBLE && !closing) {
            view.visibility = View.GONE
        }
        shownCount = if (floating) videos.size else 0

        val badge = have && closed && badgeRoom
        if (badge) {
            addressBadge.text = if (compactBadge) "" else videos.size.toString()
            addressBadge.contentDescription = context.resources.getQuantityString(R.plurals.video_badge_description, videos.size, videos.size)
            val wasHidden = addressBadge.visibility != View.VISIBLE
            addressBadge.visibility = View.VISIBLE
            if (wasHidden || videos.size > badgeCount) pulse(addressBadge)
        } else {
            addressBadge.visibility = View.GONE
        }
        badgeCount = if (badge) videos.size else 0
        picker?.refresh(videos)
    }

    /** Moves the button into [container] for fullscreen video, or back over the page for null. */
    fun setFullscreen(container: FrameLayout?) {
        if (fullscreen === container) return
        fullscreen = container
        (view.parent as? ViewGroup)?.removeView(view)
        val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (container != null) {
            params.gravity = Gravity.TOP or Gravity.END
            params.setMargins(margin, margin, margin, margin)
            view.translationX = 0f
            view.translationY = 0f
            view.alpha = 0.6f
            view.scaleX = 0.8f
            view.scaleY = 0.8f
            container.addView(view, params)
        } else {
            params.gravity = Gravity.TOP or Gravity.START
            view.alpha = 1f
            view.scaleX = 1f
            view.scaleY = 1f
            pageArea.addView(view, params)
            place()
        }
    }

    fun destroy() {
        picker?.dismiss()
        host.removeListener(this)
        addressBadge.setOnClickListener(null)
        (view.parent as? ViewGroup)?.removeView(view)
        (closeTarget.parent as? ViewGroup)?.removeView(closeTarget)
    }

    override fun onVideosChanged() = update()

    /** The user picked a video: the download sheet asks where to save it. */
    override fun onVideoOffered(videoId: Long, fileName: String, size: Long, contentType: String?) {
        val activity = context as? android.app.Activity ?: return
        // A Refresh link waiting for this page takes the video's address instead.
        if (activity is xdm.android.MainActivity && xdm.android.download.RefreshLink.takeVideo(activity, videoId)) return
        xdm.android.download.VideoDownloadDialog.show(activity, videoId, fileName, size)
    }

    private fun videosFor(tab: BrowserTab): List<DetectedVideoInfo> {
        if (!CaptureContext.isReady) return emptyList()
        val id = tab.id.toString()
        return CaptureContext.tracker.videoList.filter { it.tabId == id }.sortedByDescending { it.date }
    }

    // region Position and dragging

    /** Where the button rests: its side and height, inside the page area. */
    private fun place() {
        if (fullscreen != null || pageArea.width == 0) return
        val (maxX, maxY) = limits()
        view.x = if (onLeft) margin.toFloat() else (maxX - margin).toFloat()
        view.y = margin + heightFraction * (maxY - 2 * margin).coerceAtLeast(0)
    }

    /** The largest x and y that keep the button inside the page area. */
    private fun limits(): Pair<Int, Int> {
        if (view.width == 0) view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = view.width.takeIf { it > 0 } ?: view.measuredWidth
        val h = view.height.takeIf { it > 0 } ?: view.measuredHeight
        return (pageArea.width - w).coerceAtLeast(0) to (pageArea.height - h).coerceAtLeast(0)
    }

    private inner class DragListener : View.OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0f
        private var startY = 0f
        private var dragging = false

        @SuppressLint("ClickableViewAccessibility") // A tap still goes through performClick.
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = view.x
                    startY = view.y
                    dragging = false
                    v.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && fullscreen == null && hypot(dx, dy) > slop) {
                        dragging = true
                        v.isPressed = false
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        showTarget()
                    }
                    if (dragging) {
                        val (maxX, maxY) = limits()
                        view.x = (startX + dx).coerceIn(0f, maxX.toFloat())
                        view.y = (startY + dy).coerceIn(0f, maxY.toFloat())
                        highlightTarget(overTarget())
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    if (dragging) endDrag() else v.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    if (dragging) endDrag()
                }
            }
            return true
        }

        private fun endDrag() {
            dragging = false
            val drop = overTarget()
            hideTarget()
            if (drop) close() else snap()
        }
    }

    /** To the nearer side, at the height it was let go; both remembered. */
    private fun snap() {
        val (maxX, maxY) = limits()
        onLeft = view.x + view.width / 2f < pageArea.width / 2f
        val span = (maxY - 2 * margin).coerceAtLeast(1)
        heightFraction = ((view.y - margin) / span).coerceIn(0f, 1f)
        prefs.edit().putBoolean(KEY_LEFT, onLeft).putFloat(KEY_HEIGHT, heightFraction).apply()
        val targetX = if (onLeft) margin.toFloat() else (maxX - margin).toFloat()
        val targetY = margin + heightFraction * span
        if (animate) view.animate().x(targetX).y(targetY).setDuration(ANIM_MS).start() else place()
    }

    private fun overTarget(): Boolean {
        if (closeTarget.visibility != View.VISIBLE) return false
        val fx = view.x + fab.left + fab.width / 2f
        val fy = view.y + fab.top + fab.height / 2f
        val tx = closeTarget.x + closeTarget.width / 2f
        val ty = closeTarget.y + closeTarget.height / 2f
        return hypot(fx - tx, fy - ty) < closeTarget.width
    }

    private fun showTarget() {
        closeTarget.visibility = View.VISIBLE
        closeTarget.alpha = 0f
        closeTarget.animate().alpha(1f).setDuration(ANIM_MS).start()
    }

    private fun highlightTarget(over: Boolean) {
        val scale = if (over) 1.25f else 1f
        if (closeTarget.scaleX != scale) closeTarget.animate().scaleX(scale).scaleY(scale).setDuration(ANIM_MS / 2).start()
    }

    private fun hideTarget() {
        closeTarget.animate().cancel()
        closeTarget.scaleX = 1f
        closeTarget.scaleY = 1f
        closeTarget.visibility = View.GONE
    }

    // endregion

    // region Closing and restoring

    /** Into the address bar, until the badge there is tapped. */
    private fun close() {
        closed = true
        prefs.edit().putBoolean(KEY_CLOSED, true).apply()
        if (animate) {
            closing = true
            view.animate().scaleX(0f).scaleY(0f).setDuration(ANIM_MS).withEndAction {
                closing = false
                view.visibility = View.GONE
                view.scaleX = 1f
                view.scaleY = 1f
                place()
                update()
            }.start()
        } else {
            view.visibility = View.GONE
            place()
            update()
        }
    }

    private fun restore() {
        closed = false
        prefs.edit().putBoolean(KEY_CLOSED, false).apply()
        shownCount = 0
        update()
    }

    private fun appear(firstOnPage: Boolean) {
        place()
        view.visibility = View.VISIBLE
        if (!animate || fullscreen != null) return
        fab.scaleX = 0f
        fab.scaleY = 0f
        fab.animate().scaleX(1f).scaleY(1f).setDuration(ANIM_MS).withEndAction { if (firstOnPage) pulse(fab) }.start()
    }

    private fun pulse(target: View) {
        if (!animate || (target === fab && fullscreen != null)) return
        target.animate().scaleX(1.15f).scaleY(1.15f).setDuration(ANIM_MS).withEndAction {
            target.animate().scaleX(1f).scaleY(1f).setDuration(ANIM_MS).start()
        }.start()
    }

    // endregion

    private fun openPicker() {
        val tab = currentTab()
        picker?.dismiss()
        picker = Picker(tab).also {
            it.setOnDismissListener { _ -> if (picker === it) picker = null }
            it.refresh(videosFor(tab))
            it.show()
        }
    }

    /** The bottom sheet listing the tab's videos, newest first. */
    private inner class Picker(private val tab: BrowserTab) : Dialog(context) {
        private val content = LayoutInflater.from(context).inflate(R.layout.video_picker, null)
        private val title = content.findViewById<TextView>(R.id.video_picker_title)
        private val list = content.findViewById<ListView>(R.id.video_picker_list)
        private val adapter = Adapter()
        private val previewArrived: () -> Unit = { adapter.notifyDataSetChanged() }

        init {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(content)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(0))
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setWindowAnimations(android.R.style.Animation_InputMethod)
            }
            list.adapter = adapter
            list.setOnItemClickListener { _, _, position, _ -> pick(adapter.items[position]) }
            content.findViewById<View>(R.id.video_picker_clear).setOnClickListener {
                CaptureContext.tracker.clearTab(tab.id.toString())
                dismiss()
            }
            content.findViewById<Switch>(R.id.video_picker_previews).apply {
                isChecked = previews.enabled
                setOnCheckedChangeListener { _, on ->
                    previews.enabled = on
                    adapter.notifyDataSetChanged()
                }
            }
            previews.addListener(previewArrived)
        }

        override fun onStop() {
            super.onStop()
            previews.removeListener(previewArrived)
        }

        fun refresh(videos: List<DetectedVideoInfo>) {
            if (videos.isEmpty()) {
                dismiss()
                return
            }
            title.text = context.resources.getQuantityString(R.plurals.video_picker_title, videos.size, videos.size)
            adapter.items = videos
            adapter.notifyDataSetChanged()
            // At most about four and a half rows tall, so it's plain the list scrolls past that.
            val maxHeight = (4.5f * 72 * density).toInt()
            list.layoutParams = list.layoutParams.apply {
                height = if (videos.size > 4) maxHeight else ViewGroup.LayoutParams.WRAP_CONTENT
            }
        }

        private fun pick(video: DetectedVideoInfo) {
            dismiss()
            CaptureHandler.onVideoPicked(ExtensionMessage(vid = video.id, tabId = video.tabId))
        }

        private inner class Adapter : BaseAdapter() {
            var items: List<DetectedVideoInfo> = emptyList()

            override fun getCount() = items.size

            override fun getItem(position: Int) = items[position]

            override fun getItemId(position: Int) = items[position].id

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.video_row, parent, false).also {
                    // The preview follows the frame's rounded corners (android:clipToOutline is API 31 in XML).
                    it.findViewById<View>(R.id.video_thumb).clipToOutline = true
                }
                val video = items[position]
                val (format, info) = splitInfo(video.description)
                row.findViewById<TextView>(R.id.video_format).apply {
                    text = format
                    visibility = if (format.isEmpty()) View.GONE else View.VISIBLE
                }
                row.findViewById<View>(R.id.video_kind).visibility = if (video.subtitle) View.VISIBLE else View.GONE
                row.findViewById<TextView>(R.id.video_name).text = titleOf(video.name, format)
                row.findViewById<TextView>(R.id.video_info).apply {
                    text = info
                    // The gap is only there to separate the text from a badge; without one (streams), the
                    // text lines up with the title.
                    (layoutParams as ViewGroup.MarginLayoutParams).marginStart =
                        if (format.isEmpty() && !video.subtitle) 0 else resources.getDimensionPixelSize(R.dimen.video_info_gap)
                }
                row.findViewById<View>(R.id.video_download).setOnClickListener { pick(video) }
                bindThumb(row, video)
                return row
            }

            /**
             * The video's first keyframe in place of the play icon, so captures on a page with many
             * videos can be told apart. Only single MP4 files have one (the capture module decides);
             * the play badge pulses while it loads.
             */
            private fun bindThumb(row: View, video: DetectedVideoInfo) {
                val image = row.findViewById<ImageView>(R.id.video_preview)
                val play = row.findViewById<ImageView>(R.id.video_play)
                // A subtitle file gets a caption icon, so it isn't mistaken for a video. Rows are
                // recycled, so the play icon (nudged right to look centred) is set back too.
                val pad = (6 * density).toInt()
                if (video.subtitle) {
                    play.setImageResource(R.drawable.ic_subtitle)
                    play.setPaddingRelative(pad, pad, pad, pad)
                } else {
                    play.setImageResource(R.drawable.ic_play)
                    play.setPaddingRelative(pad + (1 * density).toInt(), pad, pad, pad)
                }
                val bitmap = if (video.previewable && previews.enabled) previews.get(video.id) else null
                image.setImageBitmap(bitmap)
                image.visibility = if (bitmap != null) View.VISIBLE else View.GONE
                play.clearAnimation()
                if (bitmap == null && video.previewable && previews.enabled && previews.isLoading(video.id) && animate) {
                    play.startAnimation(AlphaAnimation(1f, 0.25f).apply {
                        duration = 900
                        repeatMode = Animation.REVERSE
                        repeatCount = Animation.INFINITE
                    })
                }
            }
        }
    }

    private companion object {
        const val ANIM_MS = 160L
        const val PREFS = "video_button"
        const val KEY_CLOSED = "closed"
        const val KEY_LEFT = "left"
        const val KEY_HEIGHT = "height"

        private val FORMAT_INFO = Regex("""^\[([^\]]{1,12})]\s*(.*)$""")

        /**
         * The capture module describes a capture as something like "[mp4] 1.4 MB"; the container
         * goes in a badge and the rest beside it, as in the extension's popup. Anything else is
         * shown as it is, with no badge.
         */
        fun splitInfo(info: String): Pair<String, String> {
            val text = info.trim()
            val match = FORMAT_INFO.find(text) ?: return "" to text
            return match.groupValues[1].trim().uppercase() to match.groupValues[2].trim()
        }

        /** Drops the extension when the badge already says it: "clip.mp4" with MP4 -> "clip". */
        fun titleOf(name: String, format: String): String =
            if (format.isNotEmpty() && name.endsWith(".$format", ignoreCase = true)) name.dropLast(format.length + 1) else name
    }
}
