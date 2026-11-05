// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.media.muxer.transmux.es

import xdm.core.media.muxer.transmux.io.NalUnitUtil
import xdm.core.media.muxer.transmux.io.ParsableBitArray
import xdm.core.media.muxer.transmux.sample.Codec
import xdm.core.media.muxer.transmux.sample.Track

/**
 * H.265/HEVC elementary stream reader. Same shape as [H264Reader] but HEVC NAL headers are two
 * bytes (type = (firstByte >> 1) & 0x3F), parameter sets are VPS(32)/SPS(33)/PPS(34), and an
 * IRAP NAL (16..23) marks a keyframe.
 */
class H265Reader(sink: SampleSink) : AnnexBReader(sink) {
    override val track = Track(Codec.H265)

    override fun headerSize() = 2

    private fun type(buf: ByteArray, start: Int) = (buf[start].toInt() shr 1) and 0x3F

    override fun isVcl(buf: ByteArray, start: Int) = type(buf, start) in 0..31

    override fun isKeyframe(buf: ByteArray, start: Int) = type(buf, start) in 16..23

    /** first_slice_segment_in_pic_flag: the first bit after the 2-byte NAL header. */
    override fun isFirstSliceOfPicture(buf: ByteArray, start: Int, end: Int) =
        start + 2 < end && (buf[start + 2].toInt() and 0x80) != 0

    /** VPS/SPS/PPS/AUD, prefix SEI and types 41..44, 48..55 open an access unit (H.265 7.4.2.4.4). */
    override fun startsAccessUnit(buf: ByteArray, start: Int) = when (type(buf, start)) {
        in 32..35, 39, in 41..44, in 48..55 -> true
        else -> false
    }

    override fun keepNal(buf: ByteArray, start: Int, end: Int): Boolean {
        val t = type(buf, start)
        if (t in 32..34) {
            val nal = buf.copyOfRange(start, end)
            if (track.parameterSets.none { it.contentEquals(nal) }) {
                track.parameterSets.add(nal)
                if (t == 33) try { parseSps(nal) } catch (_: Exception) {}
            }
        }
        return t != 35 && t != 38 // AUD / filler
    }

    private fun parseSps(nal: ByteArray) {
        // Skip the 2-byte NAL header.
        val rbsp = NalUnitUtil.unescapeRbsp(nal, 2, nal.size - 2)
        val bit = ParsableBitArray(rbsp)
        bit.skipBits(4)            // sps_video_parameter_set_id
        val maxSubLayersMinus1 = bit.readBits(3)
        bit.skipBits(1)            // sps_temporal_id_nesting_flag
        skipProfileTierLevel(bit, maxSubLayersMinus1)
        bit.readUe()               // sps_seq_parameter_set_id
        val chromaFormatIdc = bit.readUe()
        if (chromaFormatIdc == 3) bit.skipBits(1) // separate_colour_plane_flag
        val picWidth = bit.readUe()
        val picHeight = bit.readUe()
        var left = 0; var right = 0; var top = 0; var bottom = 0
        if (bit.readBit()) {       // conformance_window_flag
            left = bit.readUe(); right = bit.readUe()
            top = bit.readUe(); bottom = bit.readUe()
        }
        val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
        val subHeightC = if (chromaFormatIdc == 1) 2 else 1
        track.width = picWidth - subWidthC * (left + right)
        track.height = picHeight - subHeightC * (top + bottom)
    }

    private fun skipProfileTierLevel(bit: ParsableBitArray, maxSubLayersMinus1: Int) {
        // general profile/tier/level: 2+1+5 + 32 + 4 + 44 + 8 = 96 bits.
        bit.skipBits(8)            // profile_space(2)+tier(1)+profile_idc(5)
        bit.skipBits(32)           // profile_compatibility_flags
        bit.skipBits(48)           // 4 source flags + 44 reserved/constraint bits
        bit.skipBits(8)            // general_level_idc
        val subProfilePresent = BooleanArray(maxSubLayersMinus1)
        val subLevelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            subProfilePresent[i] = bit.readBit()
            subLevelPresent[i] = bit.readBit()
        }
        if (maxSubLayersMinus1 > 0) {
            for (i in maxSubLayersMinus1 until 8) bit.skipBits(2) // reserved_zero_2bits
        }
        for (i in 0 until maxSubLayersMinus1) {
            if (subProfilePresent[i]) bit.skipBits(88)
            if (subLevelPresent[i]) bit.skipBits(8)
        }
    }
}
