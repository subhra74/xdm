// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xdm.core.media.muxer.transmux.mp4.Mp4Writer
import xdm.core.media.muxer.transmux.sample.Codec
import xdm.core.media.muxer.transmux.sample.Sample
import xdm.core.media.muxer.transmux.sample.Track
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType

class TestMp4LongStream {
    @TempDir
    lateinit var dir: File

    @Test
    fun measure() {
        val f = File(dir, "long.mp4")
        val w = Mp4Writer(f.absolutePath)
        val tracks = LongStream.build(w, hours = 2)
        val rt = Runtime.getRuntime()
        repeat(3) { System.gc() }
        val retained = rt.totalMemory() - rt.freeMemory()
        val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
        pools.forEach { it.resetPeakUsage() }
        w.finish(tracks)
        val peak = pools.sumOf { it.peakUsage.used }
        println("samples=${tracks.sumOf { it.samples.size }} retained=${retained shr 20} MB peakDuringFinish=${peak shr 20} MB file=${f.length() shr 10} KB")
    }
}

/** A synthetic long stream: 30 fps H.264-like video with B-frames, 48 kHz AAC; one byte per sample on disk. */
object LongStream {
    fun build(w: Mp4Writer, hours: Int): List<Track> {
        val video = Track(Codec.OTHER_VIDEO).apply { sampleEntryBox = byteArrayOf(0, 0, 0, 8, 'a'.code.toByte(), 'v'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte()); width = 1280; height = 720 }
        val audio = Track(Codec.OTHER_AUDIO).apply { sampleEntryBox = byteArrayOf(0, 0, 0, 8, 'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), 'a'.code.toByte()); timescale = 48000 }
        val one = ByteArray(1)
        val frames = hours * 3600 * 30
        val audioFrames = hours * 3600L * 48000 / 1024
        var a = 0L
        for (i in 0 until frames) {
            val dts = 3000L * i
            // I P B B ... reordering: pts runs up to two frames ahead.
            val pts = dts + if (i % 3 == 0) 6000 else 3000
            video.samples.add(Sample(w.writeSampleData(one, 0, 1), 5000 + i % 7000, pts, dts, i % 60 == 0))
            while (a < audioFrames && a * 1024 * 90000 / 48000 <= dts) {
                val t = a * 1024
                audio.samples.add(Sample(w.writeSampleData(one, 0, 1), 300 + (a % 100).toInt(), t, t, true))
                a++
            }
        }
        return listOf(video, audio)
    }
}
