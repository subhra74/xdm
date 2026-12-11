package xdm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import xdm.app.utils.linux.DBusTray
import java.io.File

/**
 * The tray asks the panel for the installed one-colour icon by name only when an icon folder has it;
 * otherwise the panel would show a missing-icon placeholder instead of the logo pixmap.
 */
class DBusTrayIconNameTest {

    private val name = DBusTray.TRAY_ICON_NAME

    private fun iconIn(dir: String) = File(dir, "icons/hicolor/scalable/status/$name.svg").path

    private fun lookup(env: Map<String, String>, installed: Set<String>, home: String = "/home/u"): String =
        DBusTray.trayIconName(env::get, home) { it.path in installed }

    @Test
    fun foundInUsrShareByDefault() {
        assertEquals(name, lookup(emptyMap(), setOf(iconIn("/usr/share"))), "deb/rpm install, default XDG_DATA_DIRS")
    }

    @Test
    fun foundInDefaultDataHome() {
        assertEquals(name, lookup(emptyMap(), setOf(iconIn("/home/u/.local/share"))), "per-user icon, no XDG_DATA_HOME")
    }

    @Test
    fun foundInFlatpakAppShare() {
        val env = mapOf("XDG_DATA_DIRS" to "/app/share:/usr/share:/usr/share/runtime/share")
        assertEquals(name, lookup(env, setOf(iconIn("/app/share"))), "Flatpak puts /app/share in XDG_DATA_DIRS")
    }

    @Test
    fun customDataDirsReplaceTheDefaults() {
        val env = mapOf("XDG_DATA_DIRS" to "/opt/share")
        assertEquals("", lookup(env, setOf(iconIn("/usr/share"))), "a set XDG_DATA_DIRS replaces the default list")
    }

    @Test
    fun relativeXdgPathsAreIgnored() {
        val env = mapOf("XDG_DATA_HOME" to "rel", "XDG_DATA_DIRS" to "also-rel")
        assertEquals(name, lookup(env, setOf(iconIn("/home/u/.local/share"))), "relative XDG_DATA_HOME falls back to ~/.local/share")
        assertEquals(name, lookup(env, setOf(iconIn("/usr/share"))), "an all-relative XDG_DATA_DIRS falls back to the defaults")
    }

    @Test
    fun emptyWhenNotInstalled() {
        assertEquals("", lookup(emptyMap(), emptySet()), "a jar run without the package sends only the pixmap")
    }
}
