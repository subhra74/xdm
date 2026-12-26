package xdm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xdm.app.utils.DesktopApp
import java.io.File

/** Where an app is looked for when the system doesn't name it itself. */
class DesktopAppTest {
    @TempDir
    lateinit var dir: File

    private val app = DesktopApp(
        listOf("test.none"), "xdm-test-app.exe", "Maker/App", listOf("xdm-test-app"), emptyList(), "test.none.App",
    )

    private fun file(path: String, executable: Boolean = true) = File(dir, path).apply {
        parentFile.mkdirs()
        writeText("")
        setExecutable(executable)
    }

    @Test
    fun linux_pathFirst_thenTheHomeFolders_thenFlatpak() {
        val home = File(dir, "home").path
        val path = listOf(File(dir, "a").path, "", File(dir, "b").path).joinToString(File.pathSeparator)
        assertNull(app.linuxFile(path, home))
        assertNull(app.linuxFile(null, home), "no PATH at all")

        val flatpak = file("home/.local/share/flatpak/exports/bin/test.none.App")
        assertEquals(flatpak, app.linuxFile(path, home))
        val local = file("home/.local/bin/xdm-test-app")
        assertEquals(local, app.linuxFile(path, home))
        val onPath = file("b/xdm-test-app")
        assertEquals(onPath, app.linuxFile(path, home))
    }

    @Test
    fun windows_looksInEveryProgramFolder() {
        val env = mapOf(
            "ProgramFiles" to File(dir, "pf").path, "ProgramFiles(x86)" to File(dir, "x86").path,
            "LOCALAPPDATA" to File(dir, "local").path,
        )
        assertNull(app.windowsFile(env))
        assertNull(app.windowsFile(emptyMap()))
        val perUser = file("local/Maker/App/xdm-test-app.exe")
        assertEquals(perUser, app.windowsFile(env))
        val x86 = file("x86/Maker/App/xdm-test-app.exe")
        assertEquals(x86, app.windowsFile(env))
    }
}
