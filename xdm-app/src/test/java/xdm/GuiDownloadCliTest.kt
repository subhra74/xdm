package xdm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import xdm.app.GuiDownloadCli
import xdm.app.GuiDownloadRequest
import xdm.app.GuiDownloadUsageException

class GuiDownloadCliTest {
    @Test
    fun parsesUrlWithoutFileName() {
        assertEquals(
            GuiDownloadRequest("https://example.com/archive.zip", null),
            GuiDownloadCli.parse(arrayOf("--gui-download", "https://example.com/archive.zip"))
        )
    }

    @Test
    fun parsesSeparateUrlAndFileNameOptions() {
        assertEquals(
            GuiDownloadRequest("https://example.com/archive.zip", "backup.zip"),
            GuiDownloadCli.parse(
                arrayOf("--gui-download", "https://example.com/archive.zip", "--file-name", "backup.zip")
            )
        )
    }

    @Test
    fun parsesEqualsFormsAndSuggestedFileName() {
        assertEquals(
            GuiDownloadRequest("https://example.com/archive.zip", "backup.zip"),
            GuiDownloadCli.parse(arrayOf("--gui-download=https://example.com/archive.zip", "--file-name=backup.zip"))
        )
    }

    @Test
    fun parsesOutputDirectoryInBothForms() {
        assertEquals(
            GuiDownloadRequest("https://example.com/file", null, "C:\\Downloads"),
            GuiDownloadCli.parse(
                arrayOf("--gui-download", "https://example.com/file", "--output-dir", "C:\\Downloads")
            )
        )
        assertEquals(
            GuiDownloadRequest("https://example.com/file", null, "C:\\Downloads"),
            GuiDownloadCli.parse(
                arrayOf("--gui-download=https://example.com/file", "--output-dir=C:\\Downloads")
            )
        )
    }

    @Test
    fun returnsNullWhenGuiDownloadWasNotRequested() {
        assertNull(GuiDownloadCli.parse(arrayOf("xdm-app://launch")))
    }

    @Test
    fun rejectsMissingUrlAndFileName() {
        assertThrows(GuiDownloadUsageException::class.java) {
            GuiDownloadCli.parse(arrayOf("--gui-download"))
        }
        assertThrows(GuiDownloadUsageException::class.java) {
            GuiDownloadCli.parse(arrayOf("--gui-download", "https://example.com/file", "--file-name"))
        }
        assertThrows(GuiDownloadUsageException::class.java) {
            GuiDownloadCli.parse(arrayOf("--gui-download", "https://example.com/file", "--file-name="))
        }
        assertThrows(GuiDownloadUsageException::class.java) {
            GuiDownloadCli.parse(arrayOf("--gui-download", "https://example.com/file", "--output-dir"))
        }
        assertThrows(GuiDownloadUsageException::class.java) {
            GuiDownloadCli.parse(arrayOf("--gui-download", "https://example.com/file", "--output-dir="))
        }
    }

    @Test
    fun rejectsMultipleUrls() {
        assertThrows(GuiDownloadUsageException::class.java) {
            GuiDownloadCli.parse(arrayOf("--gui-download", "https://example.com/one", "https://example.com/two"))
        }
    }

    @Test
    fun rejectsMalformedAndUnsupportedUrls() {
        listOf("not a URL", "ftp://example.com/file", "magnet:?xt=urn:btih:abc").forEach { url ->
            assertThrows(GuiDownloadUsageException::class.java) {
                GuiDownloadCli.parse(arrayOf("--gui-download", url))
            }
        }
    }
}
