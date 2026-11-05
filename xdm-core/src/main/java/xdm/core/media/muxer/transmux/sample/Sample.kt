// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.media.muxer.transmux.sample

/**
 * One coded sample (a video access unit or an audio frame) staged on disk.
 *
 * To keep memory bounded for long videos, sample *bytes* are streamed straight into the output
 * file's mdat; only this lightweight record is retained in RAM. [fileOffset]/[size] point into
 * the mdat, and [pts]/[dts] are in the track timescale (90 kHz for video, sample-rate for audio).
 */
class Sample(
    val fileOffset: Long,
    val size: Int,
    /** Shifted in place when discontinuity sections are aligned (see alignSections). */
    var pts: Long,
    var dts: Long,
    val isKeyframe: Boolean
) {
    /** Duration in track timescale, filled in once the next sample's DTS is known. */
    var durationTicks: Long = 0

    /** 1-based index into the track's sample entries (see [Track.additionalSampleEntries]). */
    var sampleDescriptionIndex: Int = 1
}
