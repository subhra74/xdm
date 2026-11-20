// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.manager.torrent

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.manager.RecordStatus

/** The add-torrent dialog's input parsing and file list. */
class TorrentSelectionTest {
    private val hash = "b17fc5bc7c813b248811c4fce49c9b766fb8d097"

    private fun info(name: String, vararg files: TorrentFile) =
        TorrentInfo(hash, "", name, files.sumOf { it.size }, 16384, 1, 0, "", "", 0, files.toList())

    private fun file(path: String, size: Long, pad: Boolean = false) =
        TorrentFile(size, 0, FilePriority.NORMAL, if (pad) TorrentFile.ATTR_PAD else 0, path)

    private val multi = info(
        "pack",
        file("pack/b.txt", 10),
        file("pack/.pad/6", 6, pad = true),
        file("pack/Sub/z.bin", 100),
        file("pack/A.txt", 20),
        file("pack/Sub/deeper/y.bin", 1000),
    )

    @Test
    fun `sources are magnets, bare hashes and existing files`() {
        val magnet = "magnet:?xt=urn:btih:$hash&dn=Ubuntu%2024.04"
        assertEquals(TorrentSource.Magnet(magnet), TorrentSource.of("  $magnet ") { false }, "magnet, trimmed")
        assertEquals(TorrentSource.Magnet("magnet:?xt=urn:btih:$hash"), TorrentSource.of(hash) { false }, "40 hex")
        assertEquals(TorrentSource.TorrentFile("/t/a.torrent"), TorrentSource.of("\"/t/a.torrent\"") { it == "/t/a.torrent" },
            "a quoted path to a file")
        assertNull(TorrentSource.of("/t/missing.torrent") { false }, "a path that is not a file")
        assertEquals(TorrentSource.Link("https://example.com/a.torrent"), TorrentSource.of("https://example.com/a.torrent") { false },
            "an http(s) link")
        assertNull(TorrentSource.of("   ") { true }, "blank")
        assertEquals("Ubuntu 24.04", TorrentSource.displayName(magnet), "dn decoded")
        assertNull(TorrentSource.displayName("magnet:?xt=urn:btih:$hash"), "no dn")
    }

    @Test
    fun `rows put folders first then files by name, without the torrent's own folder or padding`() {
        val rows = TorrentSelection(multi).rows.map { "  ".repeat(it.depth) + it.name + if (it.isFolder) "/" else "" }
        assertEquals(listOf("Sub/", "  deeper/", "    y.bin", "  z.bin", "A.txt", "b.txt"), rows, "tree order")
        val sub = TorrentSelection(multi).rows.first()
        assertEquals(1100L, sub.size, "a folder's size is its files'")
    }

    @Test
    fun `a single-file torrent is one row`() {
        val sel = TorrentSelection(info("ubuntu.iso", file("ubuntu.iso", 4000)))
        assertEquals(listOf("ubuntu.iso"), sel.rows.map { it.name }, "the file itself")
        assertEquals(1, sel.fileCount, "one file")
    }

    @Test
    fun `everything wanted gives no priorities, unticking a folder skips its files only`() {
        val sel = TorrentSelection(multi)
        assertEquals(4, sel.fileCount, "padding is not a file")
        assertEquals(1130L, sel.selectedSize, "all files")
        assertArrayEquals(ByteArray(0), sel.priorities(), "the default: all normal")

        val sub = sel.rows.first { it.name == "Sub" }
        sel.set(sub, false)
        assertFalse(sel.isSelected(sub), "folder off")
        assertEquals(30L, sel.selectedSize, "only the two top files")
        assertArrayEquals(
            byteArrayOf(FilePriority.NORMAL, FilePriority.NORMAL, FilePriority.SKIP, FilePriority.NORMAL, FilePriority.SKIP),
            sel.priorities(), "native order, padding normal")

        sel.set(sel.rows.first { it.name == "y.bin" }, true)
        assertTrue(sel.isPartial(sub), "one file of the folder back")
        assertTrue(sel.isSelected(sel.rows.first { it.name == "deeper" }), "its own folder is complete")

        sel.setAll(false)
        assertEquals(0, sel.selectedCount, "none")
        sel.setAll(true)
        assertArrayEquals(ByteArray(0), sel.priorities(), "all again")
    }

    private fun TorrentSelection.shown() = visibleRows.map { it.name }

    @Test
    fun `folding a folder hides what is under it but keeps its files ticked`() {
        val sel = TorrentSelection(multi)
        assertEquals(sel.rows, sel.visibleRows, "a small torrent opens unfolded")
        assertTrue(sel.hasFolders, "has folders")

        val sub = sel.rows.first { it.name == "Sub" }
        val deeper = sel.rows.first { it.name == "deeper" }
        assertEquals(sub, deeper.parent, "deeper sits in Sub")
        sel.setExpanded(deeper, false)
        assertEquals(listOf("Sub", "deeper", "z.bin", "A.txt", "b.txt"), sel.shown(), "y.bin hidden")
        sel.toggle(sub)
        assertEquals(listOf("Sub", "A.txt", "b.txt"), sel.shown(), "Sub folded")

        sel.set(sub, false)
        assertEquals(30L, sel.selectedSize, "unticking a folded folder skips its hidden files")
        sel.toggle(sub)
        assertEquals(listOf("Sub", "deeper", "z.bin", "A.txt", "b.txt"), sel.shown(), "deeper stays folded inside")

        sel.collapseAll()
        assertEquals(listOf("Sub", "A.txt", "b.txt"), sel.shown(), "all folded")
        sel.expandAll()
        assertEquals(sel.rows, sel.visibleRows, "all unfolded")
        sel.setExpanded(sel.rows.first { it.name == "A.txt" }, false)
        assertEquals(sel.rows, sel.visibleRows, "a file does not fold")
    }

    @Test
    fun `a big torrent opens with only its top-level folders unfolded`() {
        val files = (0 until TorrentSelection.FOLD_ABOVE).map { file("big/D${it % 3}/E/f$it.bin", 1) }
        val sel = TorrentSelection(info("big", *files.toTypedArray()))
        assertEquals(listOf("D0", "E", "D1", "E", "D2", "E"), sel.shown(), "level-two folders folded")
        assertFalse(TorrentSelection(info("one", file("one.iso", 1))).hasFolders, "a single file has no folders")
    }

    @Test
    fun `a captured torrent file is known by name or type`() {
        assertTrue(TorrentSource.isTorrentFile("ubuntu.iso.torrent", null), "name")
        assertTrue(TorrentSource.isTorrentFile("download", "application/x-bittorrent; charset=binary"), "type")
        assertFalse(TorrentSource.isTorrentFile("ubuntu.iso", "application/octet-stream"), "other")
    }

    @Test
    fun `a torrent already in the list offers show, resume, seed or download again`() {
        assertEquals(DuplicateAction.SHOW, DuplicateAction.of(RecordStatus.DOWNLOADING, false, true), "running")
        assertEquals(DuplicateAction.SHOW, DuplicateAction.of(RecordStatus.READY, false, true), "queued")
        assertEquals(DuplicateAction.SHOW, DuplicateAction.of(RecordStatus.FINISHED, true, true), "seeding")
        assertEquals(DuplicateAction.RESUME, DuplicateAction.of(RecordStatus.PAUSED, false, true), "paused")
        assertEquals(DuplicateAction.RESUME, DuplicateAction.of(RecordStatus.ERROR, false, false), "failed")
        assertEquals(DuplicateAction.SEED, DuplicateAction.of(RecordStatus.FINISHED, false, true), "finished, files there")
        assertEquals(DuplicateAction.DOWNLOAD_AGAIN, DuplicateAction.of(RecordStatus.FINISHED, false, false), "finished, files gone")
    }
}
