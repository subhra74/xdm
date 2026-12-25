package xdm

import org.junit.jupiter.api.Test
import xdm.app.utils.copiedDownloadLink
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which copied text is offered as a download. */
class CopiedDownloadLinkTest {
    private fun copied(text: String) = copiedDownloadLink(text, listOf("ZIP", "mp4"), listOf("blocked.example"))

    @Test
    fun `a link to a known file type is taken`() {
        val signed = "https://h.example/a/file.zip?token=1&exp=2"
        assertEquals(signed, copied(signed), "the query string is kept and does not hide the type")
        assertEquals("https://h.example/FILE.MP4", copied("https://h.example/FILE.MP4"), "extension case ignored")
        assertEquals("https://h.example/a.zip", copied("  https://h.example/a.zip\r\n"), "whitespace around it is dropped")
    }

    @Test
    fun `text that is more than one link is left alone`() {
        assertNull(copied("Get https://h.example/a.zip here"), "prose holding a link")
        assertNull(copied("https://h.example/a.zip\nhttps://h.example/b.zip"), "two links")
        assertNull(copied(""), "nothing")
    }

    @Test
    fun `links that are not a known download are left alone`() {
        assertNull(copied("https://h.example/"), "a site")
        assertNull(copied("https://h.example/articles/today"), "a page")
        assertNull(copied("https://h.example/view?name=a.zip"), "the type is only in the query")
        assertNull(copied("https://h.example/a.xyz"), "a type XDM does not take")
        assertNull(copied("https://dl.Blocked.example/a.zip"), "a blocked host")
        assertNull(copied("ftp://h.example/a.zip"), "ftp is not supported")
        assertNull(copied("file:///C:/a.zip"), "a local file")
        assertNull(copied("javascript:open('a.zip')"), "a script")
    }
}
