// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.media.muxer.transmux.mp4

import xdm.core.media.muxer.transmux.ContainerWriter
import xdm.core.media.muxer.transmux.sample.Codec
import xdm.core.media.muxer.transmux.sample.Sample
import xdm.core.media.muxer.transmux.sample.Track
import xdm.core.storage.LocalStorage
import xdm.core.storage.StorageFile
import xdm.core.storage.asOutputStream
import java.io.BufferedOutputStream

/**
 * Writes a progressive (single-file) MP4 from demuxed [Track]s.
 *
 * Layout: `ftyp` then a streaming `mdat` (64-bit largesize) then `moov`. Sample bytes are appended
 * to mdat as the demuxer produces them (this class is the [SampleSink]); only lightweight sample
 * records are kept in memory, so the `moov` sample tables can be built in one pass at the end.
 * Each sample is emitted as its own MP4 chunk, which correctly handles audio/video interleaving.
 */
class Mp4Writer(private val output: StorageFile, private val repairTimeline: Boolean = false) : ContainerWriter {
    constructor(outputPath: String, repairTimeline: Boolean = false) : this(LocalStorage.file(outputPath), repairTimeline)

    /** Written front to back through [bos]; the mdat size is then patched through the same handle. */
    private val handle = output.open(create = true).apply { setLength(0) }
    private val bos = BufferedOutputStream(handle.asOutputStream(), 1 shl 20)
    private var position = 0L
    private var mdatHeaderPos = 0L
    private var mdatDataStart = 0L

    private val movieTimescale = 1000

    init {
        writeFtyp()
        mdatHeaderPos = position
        // 64-bit mdat header: size=1, type, largesize placeholder.
        writeRaw(byteArrayOf(0, 0, 0, 1))
        writeRaw("mdat".toByteArray(Charsets.US_ASCII))
        writeRaw(ByteArray(8)) // largesize placeholder
        mdatDataStart = position
    }

    override fun writeSampleData(data: ByteArray, offset: Int, length: Int): Long {
        val at = position
        bos.write(data, offset, length)
        position += length
        return at
    }

    /** Finalizes the file: patches the mdat size and appends the moov. Returns false if no media. */
    override fun finish(tracks: List<Track>): Boolean {
        val usable = tracks.filter { it.samples.isNotEmpty() && it.isReady() }
        if (usable.isEmpty()) {
            bos.close()
            return false
        }
        val mdatEnd = position
        val moov = buildMoov(usable)
        writeRaw(moov)
        bos.flush()

        // Patch the mdat largesize. Forced before the publish rename: the segments are deleted once the
        // download succeeds, so after a power loss nothing could rebuild an unflushed output.
        handle.use {
            val mdatSize = mdatEnd - mdatHeaderPos
            it.seek(mdatHeaderPos + 8)
            it.write(longToBytes(mdatSize), 0, 8)
            it.force()
        }
        return true
    }

    override fun abort() {
        try { bos.close() } catch (_: Exception) {}
        output.delete()
    }

    private fun writeFtyp() {
        val b = BoxBuf()
        b.box("ftyp") {
            fourcc("isom"); u32(0x200)
            fourcc("isom"); fourcc("iso2"); fourcc("avc1"); fourcc("mp41")
        }
        writeRaw(b.toByteArray())
    }

    private fun writeRaw(bytes: ByteArray) {
        bos.write(bytes)
        position += bytes.size
    }

    private fun longToBytes(v: Long): ByteArray {
        val out = ByteArray(8)
        for (i in 0 until 8) out[i] = (v ushr (56 - i * 8)).toByte()
        return out
    }

    // ---- moov construction ----

    private class TrackPlan(
        val track: Track,
        val trackId: Int,
        /** Media time (from the first DTS) of the first presented sample: the edit's media_time. */
        val mediaTime: Long,
        val mediaDuration: Long,
        /** Media ticks from [mediaTime] to the end of the last presented sample: the edit's length. */
        val presentedDuration: Long,
        val emptyEditMovie: Long,
        val trackDurationMovie: Long
    )

    private fun buildMoov(tracks: List<Track>): ByteArray {
        // A/V sync: each track's content becomes visible at its earliest PTS (not its first DTS,
        // which precedes it by the B-frame reorder delay). Align tracks on that, then let the edit
        // list skip the reorder delay inside each track.
        // After a discontinuity the timestamps restart: move each section as a whole (all tracks by
        // one offset) so it follows the previous one and keeps its own A/V sync.
        val sectionsAligned = repairTimeline && alignSections(tracks)
        val startPts = tracks.map { presentationStart(it.samples) }
        val globalStartSec = tracks.indices.minOf { startPts[it].toDouble() / tracks[it].timescale }

        val plans = ArrayList<TrackPlan>()
        for ((idx, t) in tracks.withIndex()) {
            // durations from successive DTS deltas (repairing discontinuity gaps when enabled).
            assignSampleDurations(t.samples, repairTimeline && !sectionsAligned)

            val mediaDuration = t.samples.sumOf { it.durationTicks }
            val mediaTime = (startPts[idx] - t.samples[0].dts).coerceIn(0, mediaDuration)
            val presentedDuration = (presentationEnd(t.samples) - mediaTime).coerceAtLeast(0)
            val startSec = startPts[idx].toDouble() / t.timescale
            val emptyEditMovie = ((startSec - globalStartSec) * movieTimescale).toLong().coerceAtLeast(0)
            val presentedMovie = toMovieUnitsCeil(presentedDuration, t.timescale)
            plans.add(
                TrackPlan(t, idx + 1, mediaTime, mediaDuration, presentedDuration, emptyEditMovie, emptyEditMovie + presentedMovie)
            )
        }
        val movieDuration = plans.maxOf { it.trackDurationMovie }

        val buf = BoxBuf()
        buf.box("moov") {
            writeMvhd(this, movieDuration, plans.size + 1)
            for (p in plans) writeTrak(this, p)
        }
        return buf.toByteArray()
    }

    private fun toMovieUnitsCeil(mediaTicks: Long, mediaTimescale: Int): Long =
        (mediaTicks * movieTimescale + mediaTimescale - 1) / mediaTimescale

    private fun writeMvhd(buf: BoxBuf, duration: Long, nextTrackId: Int) {
        buf.box("mvhd") {
            if (duration > U32_MAX) {
                fullBoxHeader(1, 0); u64(0); u64(0); u32(movieTimescale); u64(duration)
            } else {
                fullBoxHeader(0, 0)
                u32(0); u32(0)                 // creation/modification time
                u32(movieTimescale)
                u32(duration)
            }
            u32(0x00010000)                // rate 1.0
            u16(0x0100)                    // volume 1.0
            u16(0); u32(0); u32(0)         // reserved
            unityMatrix(this)
            repeat(6) { u32(0) }           // pre_defined
            u32(nextTrackId)
        }
    }

    private fun writeTrak(buf: BoxBuf, p: TrackPlan) {
        val t = p.track
        buf.box("trak") {
            box("tkhd") {
                if (p.trackDurationMovie > U32_MAX) {
                    fullBoxHeader(1, 0x000007); u64(0); u64(0); u32(p.trackId); u32(0); u64(p.trackDurationMovie)
                } else {
                    fullBoxHeader(0, 0x000007)  // enabled | in movie | in preview
                    u32(0); u32(0)
                    u32(p.trackId)
                    u32(0)                      // reserved
                    u32(p.trackDurationMovie)
                }
                u32(0); u32(0)              // reserved
                u16(0)                      // layer
                u16(0)                      // alternate_group
                u16(if (t.codec.isVideo) 0 else 0x0100) // volume
                u16(0)                      // reserved
                unityMatrix(this)
                // Display size: the sample aspect ratio applied to the width, as ffmpeg writes for MP4.
                val displayWidth = if (t.sarNum > 0 && t.sarDen > 0) t.width.toLong() * t.sarNum / t.sarDen else t.width.toLong()
                u32((displayWidth.coerceIn(0, 0xFFFF)) shl 16)
                u32((t.height.toLong() and 0xFFFF) shl 16)
            }
            // Edit list: optional empty edit for A/V sync delay + composition (B-frame) trim.
            box("edts") {
                box("elst") {
                    val entries = ArrayList<Triple<Long, Long, Int>>() // segDur(movie), mediaTime(media), rate
                    if (p.emptyEditMovie > 0) entries.add(Triple(p.emptyEditMovie, -1L, 0x00010000))
                    // Rounded up: rounding down would trim the tail of the last frame.
                    val normalDur = toMovieUnitsCeil(p.presentedDuration, t.timescale)
                    entries.add(Triple(normalDur, p.mediaTime, 0x00010000))
                    // Version 1 (64-bit) when a value outgrows the 32-bit fields, as ffmpeg does.
                    val wide = entries.any { (seg, mt, _) -> seg > U32_MAX || mt > Int.MAX_VALUE }
                    fullBoxHeader(if (wide) 1 else 0, 0)
                    u32(entries.size)
                    for ((seg, mt, rate) in entries) {
                        if (wide) { u64(seg); u64(mt) } else { u32(seg); u32(mt.toInt()) } // media_time is signed
                        u32(rate)
                    }
                }
            }
            writeMdia(this, p)
        }
    }

    private fun writeMdia(buf: BoxBuf, p: TrackPlan) {
        val t = p.track
        buf.box("mdia") {
            box("mdhd") {
                // Version 1 (64-bit times) once the duration outgrows 32 bits: 13.2 h at 90 kHz.
                if (p.mediaDuration > U32_MAX) {
                    fullBoxHeader(1, 0); u64(0); u64(0); u32(t.timescale); u64(p.mediaDuration)
                } else {
                    fullBoxHeader(0, 0); u32(0); u32(0); u32(t.timescale); u32(p.mediaDuration)
                }
                u16(0x55C4)                 // language 'und'
                u16(0)
            }
            box("hdlr") {
                fullBoxHeader(0, 0)
                u32(0)
                fourcc(if (t.codec.isVideo) "vide" else "soun")
                u32(0); u32(0); u32(0)
                fourcc(if (t.codec.isVideo) "VideoHandler" else "SoundHandler")
                u8(0)                       // trailing of the name + null
            }
            writeMinf(this, p)
        }
    }

    private fun writeMinf(buf: BoxBuf, p: TrackPlan) {
        val t = p.track
        buf.box("minf") {
            if (t.codec.isVideo) {
                box("vmhd") { fullBoxHeader(0, 1); u16(0); u16(0); u16(0); u16(0) }
            } else {
                box("smhd") { fullBoxHeader(0, 0); u16(0); u16(0) }
            }
            box("dinf") {
                box("dref") {
                    fullBoxHeader(0, 0)
                    u32(1)
                    box("url ") { fullBoxHeader(0, 1) } // self-contained
                }
            }
            writeStbl(this, p)
        }
    }

    private fun writeStbl(buf: BoxBuf, p: TrackPlan) {
        val t = p.track
        buf.box("stbl") {
            writeStsd(this, t)
            writeStts(this, t)
            writeCtts(this, t)
            if (t.codec.isVideo) writeStss(this, t)
            // stsc: one sample per chunk; a new run wherever the sample description changes.
            box("stsc") {
                fullBoxHeader(0, 0)
                val runs = ArrayList<IntArray>() // [first_chunk, sample_desc_index]
                for ((i, s) in t.samples.withIndex()) {
                    if (runs.isEmpty() || runs.last()[1] != s.sampleDescriptionIndex) {
                        runs.add(intArrayOf(i + 1, s.sampleDescriptionIndex))
                    }
                }
                u32(runs.size)
                for ((firstChunk, descIndex) in runs) { u32(firstChunk); u32(1); u32(descIndex) }
            }
            // stsz
            box("stsz") {
                fullBoxHeader(0, 0)
                u32(0)                      // sample_size = 0 (varying)
                u32(t.samples.size)
                for (s in t.samples) u32(s.size.toLong())
            }
            // stco / co64
            val needs64 = t.samples.any { it.fileOffset > 0xFFFFFFFFL }
            if (needs64) {
                box("co64") {
                    fullBoxHeader(0, 0)
                    u32(t.samples.size)
                    for (s in t.samples) u64(s.fileOffset)
                }
            } else {
                box("stco") {
                    fullBoxHeader(0, 0)
                    u32(t.samples.size)
                    for (s in t.samples) u32(s.fileOffset)
                }
            }
        }
    }

    private fun writeStsd(buf: BoxBuf, t: Track) {
        buf.box("stsd") {
            fullBoxHeader(0, 0)
            val entry = t.sampleEntryBox
            if (entry != null) {
                // Sample entries copied from an MP4 input (avc1/mp4a/...) or frozen by a reader when the
                // stream's config changed mid-way (see Track.additionalSampleEntries).
                u32(1 + t.additionalSampleEntries.size)
                bytes(entry)
                for (extra in t.additionalSampleEntries) bytes(extra)
                return@box
            }
            u32(1)
            SampleEntries.write(this, t)
        }
    }

    private fun writeStts(buf: BoxBuf, t: Track) {
        // Run-length encode equal durations.
        val counts = ArrayList<Long>()
        val deltas = ArrayList<Long>()
        for (s in t.samples) {
            val d = s.durationTicks
            if (deltas.isNotEmpty() && deltas.last() == d) {
                counts[counts.size - 1] = counts.last() + 1
            } else {
                deltas.add(d); counts.add(1)
            }
        }
        buf.box("stts") {
            fullBoxHeader(0, 0)
            u32(deltas.size)
            for (i in deltas.indices) { u32(counts[i]); u32(deltas[i]) }
        }
    }

    private fun writeCtts(buf: BoxBuf, t: Track) {
        val base = t.samples[0].dts
        var any = false
        val counts = ArrayList<Long>()
        val offsets = ArrayList<Int>()
        for (s in t.samples) {
            val cts = (s.pts - s.dts).toInt()
            if (cts != 0) any = true
            if (offsets.isNotEmpty() && offsets.last() == cts) {
                counts[counts.size - 1] = counts.last() + 1
            } else {
                offsets.add(cts); counts.add(1)
            }
        }
        if (!any) return
        buf.box("ctts") {
            // Version 1 (signed offsets) only when one is negative, as ffmpeg does; version 0 otherwise.
            fullBoxHeader(if (offsets.any { it < 0 }) 1 else 0, 0)
            u32(offsets.size)
            for (i in offsets.indices) { u32(counts[i]); u32(offsets[i]) }
        }
        @Suppress("UNUSED_EXPRESSION") base
    }

    private fun writeStss(buf: BoxBuf, t: Track) {
        val keys = ArrayList<Int>()
        for (i in t.samples.indices) if (t.samples[i].isKeyframe) keys.add(i + 1)
        if (keys.size == t.samples.size) return // all sync -> omit
        // No keyframe found: an absent stss would declare every sample a sync point (seeking into
        // P-frames); decoding can only start at the beginning, so list just the first sample.
        if (keys.isEmpty()) keys.add(1)
        buf.box("stss") {
            fullBoxHeader(0, 0)
            u32(keys.size)
            for (k in keys) u32(k.toLong())
        }
    }

    private fun unityMatrix(buf: BoxBuf) {
        buf.u32(0x00010000); buf.u32(0); buf.u32(0)
        buf.u32(0); buf.u32(0x00010000); buf.u32(0)
        buf.u32(0); buf.u32(0); buf.u32(0x40000000)
    }
}

private const val U32_MAX = 0xFFFFFFFFL

/** Samples scanned for the earliest PTS; far deeper than any real B-frame reorder window. */
private const val REORDER_WINDOW = 64

/**
 * Earliest presentation time among the first samples in decode order. Only the leading window is
 * scanned: later samples may sit on a reset timeline after a discontinuity.
 */
internal fun presentationStart(samples: List<Sample>): Long {
    var min = Long.MAX_VALUE
    for (i in 0 until minOf(samples.size, REORDER_WINDOW)) min = minOf(min, samples[i].pts)
    return min
}

/**
 * End of the last presented sample on the written timeline (decode times are the running sum of
 * [Sample.durationTicks], composition adds pts - dts), in media ticks from the first sample's DTS.
 * With B-frames the last frames in decode order are presented after the last DTS, so an edit that
 * ended at the decode duration would cut them off.
 */
internal fun presentationEnd(samples: List<Sample>): Long {
    var decodeTime = 0L
    var end = 0L
    for (s in samples) {
        end = maxOf(end, decodeTime + (s.pts - s.dts) + s.durationTicks)
        decodeTime += s.durationTicks
    }
    return end
}

/**
 * Places the sections of a stream with discontinuities (timestamps restarting or jumping at
 * each one) back to back on one timeline, as players do: every track of section k is shifted by
 * the same amount, so the A/V offset inside a section is kept, and by just enough that no track
 * overlaps its previous section. A track that ended earlier is left with a small gap (a video
 * frame shown a little longer, or audio timestamps resuming a little later).
 *
 * Sections are found per track as the timestamp jumps of [isJump]; the tracks must agree on
 * their number, else nothing is changed and false is returned (the caller then repairs each
 * track on its own).
 */
internal fun alignSections(tracks: List<Track>): Boolean {
    val usable = tracks.filter { it.samples.size > 1 && it.timescale > 0 }
    if (usable.isEmpty()) return false
    val starts = usable.map { sectionStarts(it.samples) }
    val count = starts.first().size
    if (count <= 1 || starts.any { it.size != count }) return false

    // Seconds where the previous section ended, after its shift (the latest end over all tracks).
    var previousEnd = Double.NEGATIVE_INFINITY
    for (k in 0 until count) {
        var shift = 0.0
        if (k > 0) {
            // Smallest shift that puts every track's section start at or after its previous end.
            shift = Double.NEGATIVE_INFINITY
            for ((i, t) in usable.withIndex()) {
                val from = starts[i][k]
                val sectionStart = sectionFirstPresented(t.samples, from, starts[i].getOrElse(k + 1) { t.samples.size })
                val trackEnd = sectionEnd(t, starts[i][k - 1], from)
                shift = maxOf(shift, trackEnd - sectionStart.toDouble() / t.timescale)
            }
        }
        var end = previousEnd
        for ((i, t) in usable.withIndex()) {
            val from = starts[i][k]
            val to = starts[i].getOrElse(k + 1) { t.samples.size }
            val ticks = Math.round(shift * t.timescale)
            for (j in from until to) {
                t.samples[j].pts += ticks
                t.samples[j].dts += ticks
            }
            end = maxOf(end, sectionEnd(t, from, to))
        }
        previousEnd = end
    }
    return true
}

/** Indices where each section of [samples] starts: 0, then every timestamp jump. */
private fun sectionStarts(samples: List<Sample>): List<Int> {
    val deltas = (1 until samples.size).map { samples[it].dts - samples[it - 1].dts }
    val positives = deltas.filter { it > 0 }.sorted()
    if (positives.isEmpty()) return listOf(0)
    val typical = positives[positives.size / 2]
    val out = arrayListOf(0)
    for ((k, d) in deltas.withIndex()) if (d < 0 || d > typical * DISCONTINUITY_GAP_FACTOR) out += k + 1
    return out
}

/** Earliest PTS among the first samples of the section [from, to). */
private fun sectionFirstPresented(samples: List<Sample>, from: Int, to: Int): Long {
    var min = Long.MAX_VALUE
    for (j in from until minOf(to, from + REORDER_WINDOW)) min = minOf(min, samples[j].pts)
    return min
}

/** Seconds at which the section [from, to) of [t] stops being presented: its latest PTS plus one frame. */
private fun sectionEnd(t: Track, from: Int, to: Int): Double {
    var maxPts = Long.MIN_VALUE
    for (j in maxOf(from, to - REORDER_WINDOW) until to) maxPts = maxOf(maxPts, t.samples[j].pts)
    // One frame: the section's typical DTS step.
    val step = if (to - from >= 2) {
        val d = (from + 1 until to).map { t.samples[it].dts - t.samples[it - 1].dts }.filter { it > 0 }.sorted()
        if (d.isEmpty()) 0 else d[d.size / 2]
    } else 0
    return (maxPts + step).toDouble() / t.timescale
}

/** A discontinuity gap is an inter-sample delta larger than this multiple of the typical frame. */
private const val DISCONTINUITY_GAP_FACTOR = 8

/**
 * Fills in each sample's [Sample.durationTicks] from successive DTS deltas.
 *
 * When [repairTimeline] is true (the manifest signalled a discontinuity), inter-sample gaps that
 * are negative or implausibly large — the artefact of a mid-stream timestamp reset — are replaced
 * with the track's typical (median) frame duration, so the output timeline stays monotonic and
 * continuous across the boundary. When false, behaviour is unchanged (negative gaps clamp to 0,
 * legitimate large gaps are preserved).
 */
internal fun assignSampleDurations(samples: List<Sample>, repairTimeline: Boolean) {
    val n = samples.size
    if (n == 0) return
    val base = samples[0].dts
    for (i in 0 until n) {
        val cur = samples[i].dts - base
        val durTo = if (i < n - 1) (samples[i + 1].dts - base) - cur else -1L
        samples[i].durationTicks = durTo
    }
    // Last sample: reuse previous duration (or 1) since there's no following DTS.
    if (n >= 2) samples[n - 1].durationTicks = samples[n - 2].durationTicks
    else samples[n - 1].durationTicks = 1

    if (repairTimeline) {
        val positives = samples.mapNotNull { if (it.durationTicks > 0) it.durationTicks else null }.sorted()
        if (positives.isNotEmpty()) {
            val typical = positives[positives.size / 2]
            val threshold = typical * DISCONTINUITY_GAP_FACTOR
            for (i in 0 until n) {
                val d = samples[i].durationTicks
                if (d < 0 || d > threshold) samples[i].durationTicks = typical
            }
        }
    }
    for (i in 0 until n) if (samples[i].durationTicks < 0) samples[i].durationTicks = 0
}
