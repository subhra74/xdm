// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import xdm.core.media.preview.Mp4PreviewReader
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Turns the keyframe the capture module read for a preview ([Mp4PreviewReader.Preview], what the
 * desktop sends the extension from `/preview`) into a small bitmap: Android's counterpart of the
 * popup's WebCodecs decode. The codec config record becomes MediaCodec's `csd-*` buffers, the
 * MP4's length-prefixed NAL units become start-code ones, and one frame is decoded into a
 * YUV image that is scaled while it is converted. Software decoders are tried first: one frame is
 * cheap for them, and hardware decoders are few and shared with the page's own player. Blocking.
 */
internal object PreviewDecoder {
    private const val TAG = "XDM.preview"
    private const val TIMEOUT_US = 10_000L
    private const val DECODE_TIMEOUT_MS = 3_000L
    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    /** The first frame of [preview], at most [maxWidth] pixels wide; null when no decoder here can do it. */
    fun decode(preview: Mp4PreviewReader.Preview, maxWidth: Int): Bitmap? {
        val frame = preview.frames.firstOrNull() ?: return null
        val input = Input.of(preview, frame.data) ?: return null.also { Log.d(TAG, "No decoder mapping for ${preview.codec}") }
        for (name in decodersFor(input.mime)) {
            try {
                decodeWith(name, input, preview, frame.timeUs, maxWidth)?.let { return it }
            } catch (e: Exception) {
                // A decoder that can't take this stream (size, profile); the next one may.
                Log.d(TAG, "$name could not decode ${preview.codec} ${preview.width}x${preview.height}: $e")
            }
        }
        return null
    }

    /** What MediaCodec is fed: the MIME type, the config buffers and the sample, all in its format. */
    private class Input(val mime: String, val csd: List<ByteArray>, val sample: ByteArray) {
        companion object {
            fun of(preview: Mp4PreviewReader.Preview, data: ByteArray): Input? {
                val config = preview.description
                return when (preview.codec.substringBefore('.')) {
                    "avc1", "avc3" -> {
                        val avc = config?.let { avcConfig(it) } ?: return null
                        Input(MediaFormat.MIMETYPE_VIDEO_AVC, avc.first, toStartCodes(data, avc.second) ?: return null)
                    }
                    "hvc1", "hev1" -> {
                        val hevc = config?.let { hevcConfig(it) } ?: return null
                        Input(MediaFormat.MIMETYPE_VIDEO_HEVC, listOf(hevc.first), toStartCodes(data, hevc.second) ?: return null)
                    }
                    // The av1C record is what Android's own MP4 extractor hands the decoder as csd-0.
                    "av01" -> if (Build.VERSION.SDK_INT >= 29) Input("video/av01", listOfNotNull(config), data) else null
                    "vp09" -> Input(MediaFormat.MIMETYPE_VIDEO_VP9, emptyList(), data)
                    else -> null
                }
            }
        }
    }

    private fun decodersFor(mime: String): List<String> {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        return infos.sortedBy { if (isSoftware(it)) 0 else 1 }.map { it.name }
    }

    private fun isSoftware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isSoftwareOnly
        else info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android.")

    private fun decodeWith(name: String, input: Input, preview: Mp4PreviewReader.Preview, timeUs: Long, maxWidth: Int): Bitmap? {
        val codec = MediaCodec.createByCodecName(name)
        try {
            val format = MediaFormat.createVideoFormat(input.mime, preview.width, preview.height)
            input.csd.forEachIndexed { i, bytes -> format.setByteBuffer("csd-$i", ByteBuffer.wrap(bytes)) }
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, input.sample.size + 1024)
            codec.configure(format, null, null, 0)
            codec.start()

            val deadline = SystemClock.elapsedRealtime() + DECODE_TIMEOUT_MS
            val info = MediaCodec.BufferInfo()
            var sampleQueued = false
            var eosQueued = false
            while (SystemClock.elapsedRealtime() < deadline) {
                // The keyframe, then end of stream, so the decoder lets the frame out at once.
                if (!eosQueued) {
                    val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)!!
                        if (!sampleQueued) {
                            buffer.clear()
                            buffer.put(input.sample)
                            codec.queueInputBuffer(inIndex, 0, input.sample.size, timeUs, 0)
                            sampleQueued = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex < 0) continue
                try {
                    if (info.size > 0) {
                        codec.getOutputImage(outIndex)?.use { return toBitmap(it, maxWidth) }
                    }
                } finally {
                    codec.releaseOutputBuffer(outIndex, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return null
            }
            Log.d(TAG, "$name timed out")
            return null
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    /** A YUV 4:2:0 image as an RGB bitmap at most [maxWidth] wide, sampled down while converting (BT.601). */
    private fun toBitmap(image: Image, maxWidth: Int): Bitmap {
        val crop = image.cropRect
        val width = minOf(maxWidth, crop.width())
        val height = maxOf(1, crop.height() * width / crop.width())
        val (yPlane, uPlane, vPlane) = image.planes
        val y = yPlane.buffer
        val u = uPlane.buffer
        val v = vPlane.buffer
        val pixels = IntArray(width * height)
        for (ty in 0 until height) {
            val sy = crop.top + ty * crop.height() / height
            val yRow = sy * yPlane.rowStride
            val uvRow = (sy / 2) * uPlane.rowStride
            val vRow = (sy / 2) * vPlane.rowStride
            for (tx in 0 until width) {
                val sx = crop.left + tx * crop.width() / width
                val lum = (y.get(yRow + sx * yPlane.pixelStride).toInt() and 0xFF) - 16
                val cb = (u.get(uvRow + (sx / 2) * uPlane.pixelStride).toInt() and 0xFF) - 128
                val cr = (v.get(vRow + (sx / 2) * vPlane.pixelStride).toInt() and 0xFF) - 128
                val c = 1192 * maxOf(lum, 0)
                val r = clamp((c + 1634 * cr) shr 10)
                val g = clamp((c - 833 * cr - 400 * cb) shr 10)
                val b = clamp((c + 2066 * cb) shr 10)
                pixels[ty * width + tx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun clamp(c: Int) = if (c < 0) 0 else if (c > 255) 255 else c

    /** avcC: SPS and PPS as csd-0 and csd-1 (start-code prefixed), and the NAL length size. */
    private fun avcConfig(b: ByteArray): Pair<List<ByteArray>, Int>? {
        if (b.size < 7) return null
        val lengthSize = (b[4].toInt() and 3) + 1
        var p = 5
        val sps = ByteArrayOutputStream()
        val pps = ByteArrayOutputStream()
        repeat(b[p++].toInt() and 0x1F) { p = copyNal(b, p, sps) ?: return null }
        if (p >= b.size) return null
        repeat(b[p++].toInt() and 0xFF) { p = copyNal(b, p, pps) ?: return null }
        return listOf(sps.toByteArray(), pps.toByteArray()) to lengthSize
    }

    /** hvcC: VPS, SPS and PPS together as csd-0 (start-code prefixed), and the NAL length size. */
    private fun hevcConfig(b: ByteArray): Pair<ByteArray, Int>? {
        if (b.size < 23) return null
        val lengthSize = (b[21].toInt() and 3) + 1
        val out = ByteArrayOutputStream()
        var p = 23
        repeat(b[22].toInt() and 0xFF) {
            if (p + 3 > b.size) return null
            val count = u16(b, p + 1)
            p += 3
            repeat(count) { p = copyNal(b, p, out) ?: return null }
        }
        return out.toByteArray() to lengthSize
    }

    /** Copies one 16-bit-length-prefixed NAL unit at [p] with a start code; the position after it, or null. */
    private fun copyNal(b: ByteArray, p: Int, out: ByteArrayOutputStream): Int? {
        if (p + 2 > b.size) return null
        val length = u16(b, p)
        if (p + 2 + length > b.size) return null
        out.write(START_CODE)
        out.write(b, p + 2, length)
        return p + 2 + length
    }

    /** An MP4 sample's NAL units ([lengthSize]-byte big-endian lengths) with start codes instead. */
    private fun toStartCodes(data: ByteArray, lengthSize: Int): ByteArray? {
        val out = ByteArrayOutputStream(data.size + 16)
        var p = 0
        while (p + lengthSize <= data.size) {
            var length = 0
            for (i in 0 until lengthSize) length = (length shl 8) or (data[p + i].toInt() and 0xFF)
            p += lengthSize
            if (length < 0 || p + length > data.size) return null
            out.write(START_CODE)
            out.write(data, p, length)
            p += length
        }
        return out.toByteArray()
    }

    private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
}
