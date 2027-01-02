package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xdm.app.I8N
import xdm.app.torrent.TorrentRowText
import xdm.app.ui.screens.formatTorrentAvailability
import xdm.app.ui.screens.formatTorrentRatio
import xdm.app.ui.screens.settings.TorrentPanel
import xdm.core.downloaders.DownloadStatusInfo.TorrentProgress
import xdm.core.downloaders.DownloadType
import xdm.core.downloaders.TorrentPhase
import xdm.core.util.FormatHelper
import xdm.manager.DbRecord
import xdm.manager.RecordStatus
import java.io.File
import java.util.Locale
import java.util.Properties
import javax.swing.JSpinner

/** Loading order, English fallback, the preview folder, and the Settings language list. */
class I8NTest {

    @TempDir
    lateinit var tmp: File

    private val texts = mapOf(
        "en" to "HELLO=Hello\nCOUNT=%d files\nONLY_EN=English only\n",
        "de" to "HELLO=Hallo\nCOUNT=%d Dateien\n",
    )

    // What I8N reads from the classpath, as streams.
    private val files: (String) -> java.io.InputStream? = { texts[it]?.byteInputStream() }

    private fun props(vararg kv: Pair<String, String>) = Properties().apply { kv.forEach { (k, v) -> setProperty(k, v) } }

    private fun write(dir: File, name: String, text: String) = File(dir, name).apply { parentFile.mkdirs(); writeText(text) }

    private lateinit var previousFormatLocale: Locale

    @BeforeEach
    fun saveLocale() {
        previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT)
    }

    @AfterEach
    fun reset() {
        I8N.loadTexts(I8N.BASE, files, null)
        Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale)
    }

    @Test
    fun translationOverEnglish() {
        assertTrue(I8N.loadTexts("de", files, null))
        assertEquals("Hallo", I8N.text("HELLO"))
        assertEquals("English only", I8N.text("ONLY_EN"), "a key the translation lacks shows in English")
    }

    @Test
    fun unknownKeyReturnsItsId() {
        I8N.loadTexts("en", files, null)
        assertEquals("NO_SUCH_KEY", I8N.text("NO_SUCH_KEY"))
    }

    @Test
    fun missingLanguageFallsBackToEnglish() {
        assertFalse(I8N.loadTexts("xx", files, null))
        assertEquals("Hello", I8N.text("HELLO"))
    }

    @Test
    fun codeCannotLeaveTheFolder() {
        write(tmp, "secret.txt", "HELLO=leaked")
        assertFalse(I8N.loadTexts("../secret", files, File(tmp, "lang")))
        assertEquals("Hello", I8N.text("HELLO"))
    }

    @Test
    fun brokenPreviewPlaceholderKeepsBundledText() {
        val dir = File(tmp, "lang")
        write(dir, "de.txt", "COUNT=%s Dateien\nHELLO=Servus\n")
        I8N.loadTexts("de", files, dir)
        assertEquals("%d Dateien", I8N.text("COUNT"), "%s instead of %d would throw in String.format")
        assertEquals("Servus", I8N.text("HELLO"), "the rest of the preview file is used")
    }

    @Test
    fun previewFolderOverridesBundled() {
        val dir = File(tmp, "lang")
        write(dir, "de.txt", "HELLO=Servus\n")
        I8N.loadTexts("de", files, dir)
        assertEquals("Servus", I8N.text("HELLO"))
        assertEquals("%d Dateien", I8N.text("COUNT"), "the bundled file still fills in what the preview lacks")
    }

    @Test
    fun previewFolderAddsALanguage() {
        val dir = File(tmp, "lang")
        write(dir, "ta.txt", "HELLO=\\u0bb5\\u0ba3\\u0b95\\u0bcd\\u0b95\\u0bae\\u0bcd\n")
        assertTrue(I8N.loadTexts("ta", files, dir))
        assertEquals("வணக்கம்", I8N.text("HELLO"))
    }

    @Test
    fun specifiersIgnoreOrderAndLiterals() {
        assertEquals(I8N.specifiers("%s of %d"), I8N.specifiers("%2\$d / %1\$s"))
        assertEquals(emptyList<String>(), I8N.specifiers("100%% done%n"))
        assertEquals(listOf("%free%", "%total%"), I8N.specifiers("%total%: %free% free"))
        assertEquals(listOf("%free%", "d"), I8N.specifiers("%d at %free%"))
    }

    @Test
    fun languagesComeFromTheIndex() {
        val index = props("en" to "English", "de" to "Deutsch (German)", "ar" to "Arabic")
        assertEquals(
            listOf(I8N.Language("en", "English"), I8N.Language("ar", "Arabic"), I8N.Language("de", "Deutsch (German)")),
            I8N.languages(index, null),
            "English first, the rest by name",
        )
    }

    @Test
    fun previewFilesJoinTheList() {
        val dir = File(tmp, "lang")
        write(dir, "ta.txt", "LANGUAGE_NAME=Tamil\nHELLO=x\n")
        write(dir, "de.txt", "HELLO=Servus\n")
        val list = I8N.languages(props("en" to "English", "de" to "Deutsch"), dir)
        assertEquals(listOf("en", "de", "ta"), list.map { it.code })
        assertEquals("Deutsch", list[1].name, "a preview without LANGUAGE_NAME keeps the bundled name")
        assertEquals("Tamil", list[2].name)
    }

    @Test
    fun missingIndexStillListsEnglish() {
        assertEquals(listOf(I8N.Language("en", "English")), I8N.languages(null, null))
    }

    @Test
    fun croatianLanguageSetsFormatLocaleForSizesAndTorrentStats() {
        Locale.setDefault(Locale.Category.FORMAT, Locale.US)
        assertTrue(I8N.loadTexts("hr"))
        assertTrue(FormatHelper.formatSize(1536.0).contains("1,5 KB"))

        val seeding = DbRecord(
            id = 1, size = 1536, downloaded = 1536, progress = 100, date = 0, fileName = "demo.iso",
            eta = 0, speed = 0f, selected = false, status = RecordStatus.FINISHED, downloadType = DownloadType.Torrent,
        ).apply {
            seeding = true
            torrent = TorrentProgress(
                phase = TorrentPhase.Seeding, wanted = 1536, uploadSpeed = 1536, uploaded = 0,
                ratio = 0.4f, peers = 1, seeds = 1, checkPermille = 0, seeding = true,
            )
        }
        val row = TorrentRowText.infoLine(seeding)!!
        assertTrue("1,5 KB" in row, "row size should use Croatian decimal separator: $row")
        assertTrue("0,40" in row, "row ratio should use Croatian decimal separator: $row")
        assertEquals("ratio 1,50", formatTorrentRatio(1.5f, "ratio %.2f"))
        assertEquals("1,50", formatTorrentAvailability(1500))
    }

    @Test
    fun croatianSeedRatioSpinnerDisplaysAndCommitsLocalizedDecimal() {
        Locale.setDefault(Locale.Category.FORMAT, Locale.US)
        assertTrue(I8N.loadTexts("hr"))
        val spinner = TorrentPanel.ratioSpinner()
        val editor = spinner.editor as JSpinner.NumberEditor

        spinner.value = 1.5
        assertEquals("1,5", editor.textField.text)

        spinner.value = 1.0
        editor.textField.text = "1,5"
        spinner.commitEdit()
        assertEquals(1.5, (spinner.value as Number).toDouble(), 1e-9)
    }

    @Test
    fun groupedDecimalsFallbackToEnglishAndUngroupedPort() {
        Locale.setDefault(Locale.Category.FORMAT, Locale.US)
        assertTrue(I8N.loadTexts("hr"))
        assertEquals("1.234,5", String.format("%,.1f", 1234.5))
        val portEditor = TorrentPanel.portSpinner().editor as JSpinner.NumberEditor
        assertEquals("51413", portEditor.textField.text)

        assertTrue(I8N.loadTexts("en", files, null))
        assertEquals("1,234.5", String.format("%,.1f", 1234.5))

        assertTrue(I8N.loadTexts("hr"))
        assertFalse(I8N.loadTexts("xx", files, null))
        assertEquals("1,234.5", String.format("%,.1f", 1234.5))
        assertEquals("1.5 KB", FormatHelper.formatSize(1536.0))
    }
}
