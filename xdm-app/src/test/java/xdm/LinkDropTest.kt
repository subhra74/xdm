package xdm

import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import xdm.app.utils.linksInHtml
import java.time.Duration
import kotlin.test.assertEquals

/** The links found in a dropped selection of a web page. */
class LinkDropTest {
    @Test
    fun `links in html are listed in order and once each`() {
        val html = """
            <p>Get <a href="https://h.example/b.zip">b</a>, <A class="x" HREF='https://h.example/a.zip'>a</A>
            or <a href="https://h.example/b.zip">b again</a></p>
        """
        assertEquals(
            listOf("https://h.example/b.zip", "https://h.example/a.zip"), linksInHtml(html),
            "double and single quotes, any case, the repeated one dropped",
        )
    }

    @Test
    fun `an escaped ampersand in a link is unescaped`() {
        val html = """<a href="https://h.example/get?id=1&amp;f=a.zip">a</a>"""
        assertEquals(listOf("https://h.example/get?id=1&f=a.zip"), linksInHtml(html), "as the browser would request it")
    }

    @Test
    fun `only web links are taken from html`() {
        val html = """<a href="javascript:void(0)">x</a> <a href="/a.zip">y</a> <a name="top">z</a>"""
        assertEquals(emptyList<String>(), linksInHtml(html), "a script, a relative link and an anchor")
    }

    @Test
    fun `hostile html is searched quickly`() {
        val html = "<a ".repeat(300_000)
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { linksInHtml(html) }
    }
}
