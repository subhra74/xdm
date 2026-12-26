package xdm.app.utils

import xdm.app.OS
import xdm.app.utils.win.Win32Shell
import xdm.core.util.Logger
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * An app XDM can hand a link to, with where it lives on every platform. Every platform asks the OS where
 * the app is first and only then guesses paths:
 * - macOS: LaunchServices by bundle id (`open -b`), which finds the app wherever it is installed.
 * - Windows: `ShellExecuteExW` on the bare exe name, resolved through `App Paths`.
 * - Linux: `PATH` and the usual bin folders (Snap's too), vendor `/opt` installs, then Flatpak exports.
 */
class DesktopApp(
    /** macOS bundle identifiers, stable channel first. */
    private val macBundleIds: List<String>,
    /** Executable name Windows registers under `App Paths`. */
    private val windowsExe: String,
    /** Install folder relative to `Program Files` / `%LOCALAPPDATA%`, for when `App Paths` is missing. */
    private val windowsDir: String,
    /** Linux command names, looked up on `PATH` and the usual bin folders. */
    private val linuxCommands: List<String>,
    /** Absolute Linux paths used by vendor packages that do not link into `/usr/bin`. */
    private val linuxPaths: List<String>,
    private val flatpakId: String,
) {

    /**
     * Opens [url] in this app. Returns false when it does not seem to be installed or could not be started.
     * Blocking (it may wait on `open`), so call it off the EDT.
     */
    fun open(url: String): Boolean = when (detectOS()) {
        // `open -b` exits non-zero when no app has that bundle id, without opening anything.
        OS.MacOS -> macBundleIds.any { id -> runAndWait(listOf("/usr/bin/open", "-b", id, url)) }
        OS.Windows -> Win32Shell.execute(windowsExe, "\"$url\"") ||
            windowsFile(System.getenv())?.let { start(listOf(it.path, url)) } ?: false
        else -> linuxFile(System.getenv("PATH"), System.getProperty("user.home"))
            ?.let { start(listOf(it.path, url)) } ?: false
    }

    /** The installed exe under the folders [env] names, or null. */
    internal fun windowsFile(env: Map<String, String>): File? =
        listOf("ProgramW6432", "ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")
            .mapNotNull { env[it] }
            .distinct()
            .map { File(File(it, windowsDir), windowsExe) }
            .firstOrNull { it.isFile }

    /** The installed command, looked for in [path] (`PATH`) and the usual places, those in [home] included; or null. */
    internal fun linuxFile(path: String?, home: String): File? {
        // A desktop-launched JVM often has a minimal PATH, so the usual folders are added explicitly.
        val binDirs = (path?.split(File.pathSeparator).orEmpty() +
                listOf("/usr/bin", "/usr/local/bin", "/snap/bin", "$home/.local/bin"))
            .filter { it.isNotEmpty() }
            .distinct()

        val candidates = sequence {
            for (cmd in linuxCommands) for (dir in binDirs) yield(File(dir, cmd))
            linuxPaths.forEach { yield(File(it)) }
            yield(File("/var/lib/flatpak/exports/bin", flatpakId))
            yield(File("$home/.local/share/flatpak/exports/bin", flatpakId))
        }
        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    /** Starts the app and leaves it running; its output is discarded. */
    private fun start(command: List<String>): Boolean = runCatching {
        Logger.info("Launching ${command.first()}")
        ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        true
    }.getOrElse {
        Logger.error("Failed to launch ${command.first()}", it)
        false
    }

    /** Runs a short-lived helper (`open`) and reports whether it exited cleanly. */
    private fun runAndWait(command: List<String>): Boolean = runCatching {
        val p = ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroy()
            return false
        }
        p.exitValue() == 0
    }.getOrElse {
        Logger.error("Failed to run ${command.joinToString(" ")}", it)
        false
    }

    companion object {
        /** The VLC media player. */
        val VLC = DesktopApp(
            listOf("org.videolan.vlc"),
            "vlc.exe", """VideoLAN\VLC""",
            listOf("vlc"),
            emptyList(),
            "org.videolan.VLC",
        )
    }
}
