package xdm.app.update

import xdm.app.AppContext
import xdm.app.OS
import xdm.app.utils.AppDirs
import xdm.app.utils.AppLauncher
import xdm.app.utils.MacUtils
import xdm.app.utils.OriginMarker
import xdm.app.utils.WinUtils
import xdm.app.utils.detectOS
import xdm.app.ytdlp.Arch
import xdm.app.ytdlp.ReleaseAsset
import xdm.app.ytdlp.currentArch
import xdm.core.network.http.impl.HttpClientImpl
import xdm.manager.DownloadSource
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

internal enum class InstallerFormat { MSI, DMG, DEB, RPM }

internal object AppUpdater {
    private const val RELEASE_DOWNLOADS = "https://github.com/subhra74/xdm/releases/download"
    private const val PKEXEC = "/usr/bin/pkexec"
    private const val APT_GET = "/usr/bin/apt-get"
    private const val DNF = "/usr/bin/dnf"
    private const val MAX_SIZE = 256L * 1024 * 1024
    private val stableTag = Regex("[vV]?\\d+\\.\\d+\\.\\d+")
    private val sha256 = Regex("[a-fA-F0-9]{64}")
    private val assetHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    // The release package stops XDM during preinstall. Keep the package manager and restart in a
    // separate, unelevated process so the updater survives that shutdown and XDM never starts as root.
    private val linuxInstallScript = """
        installer=$1
        launcher=$2
        parent=$3
        shift 3
        "${'$'}@" || exit "${'$'}?"
        rm -f -- "${'$'}installer"
        for attempt in 1 2 3 4 5 6 7 8 9 10 11 12; do
            if ! kill -0 "${'$'}parent" 2>/dev/null; then
                exec "${'$'}launcher"
            fi
            sleep 1
        done
    """.trimIndent()

    fun currentFormat(): InstallerFormat? {
        if (!AppLauncher.isPackaged) return null
        return when (detectOS()) {
            OS.Windows -> InstallerFormat.MSI
            OS.MacOS -> InstallerFormat.DMG
            OS.Linux -> linuxFormat()
        }
    }

    private fun linuxFormat(): InstallerFormat? {
        if (AppLauncher.flatpakId != null || !File(PKEXEC).canExecute()) return null
        val launcher = AppLauncher.command()?.singleOrNull()?.let { File(it).canonicalPath } ?: return null
        if (launcher != "/opt/xdm-app/bin/xdm-app") return null
        val debOwner = packageOwner("/usr/bin/dpkg-query", "--search", launcher)
        if (debOwner?.substringBefore(": ") == "xdm-app" && File(APT_GET).canExecute()) return InstallerFormat.DEB
        val rpmOwner = packageOwner("/usr/bin/rpm", "-qf", "--queryformat", "%{NAME}", launcher)
        return if (rpmOwner == "xdm-app" && File(DNF).canExecute()) InstallerFormat.RPM else null
    }

    private fun packageOwner(vararg command: String): String? {
        if (!File(command.first()).canExecute()) return null
        return runCatching {
            val process = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.inputStream.bufferedReader().use { output ->
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    return@runCatching null
                }
                if (process.exitValue() == 0) output.readText().trim() else null
            }
        }.getOrNull()
    }

    fun selectInstaller(release: ReleaseVersion, format: InstallerFormat, arch: Arch? = currentArch()): ReleaseAsset? {
        if (arch == null || release.isPreRelease || !stableTag.matches(release.version)) return null
        val version = release.version.removePrefix("v").removePrefix("V")
        val arm = arch == Arch.ARM64
        val cpu = if (arm) "arm64" else "x64"
        val name = when (format) {
            InstallerFormat.MSI -> "xdm-$version-$cpu.msi"
            InstallerFormat.DMG -> "xdm-app-$version-$cpu.dmg"
            InstallerFormat.DEB -> "xdm-app_${version}_${if (arm) "arm64" else "amd64"}.deb"
            InstallerFormat.RPM -> "xdm-app-$version-1.${if (arm) "aarch64" else "x86_64"}.rpm"
        }
        return release.assets.singleOrNull {
            it.name == name && it.url == "$RELEASE_DOWNLOADS/${release.version}/$name" &&
                it.size in 1..MAX_SIZE && it.sha256?.matches(sha256) == true
        }
    }

    /** Downloads on the worker thread and keeps the installer out of the download list. */
    fun download(asset: ReleaseAsset): File {
        val directory = Files.createDirectories(AppDirs.root.toPath().resolve("update"))
        val installer = directory.resolve("xdm-update.${asset.name.substringAfterLast('.')}")
        if (isVerifiedInstaller(installer, asset)) {
            markInstaller(installer, asset)
            return installer.toFile()
        }
        val config = AppContext.config
        val client = HttpClientImpl(
            1, config.toProxy(), readTimeoutSeconds = 30,
            proxyUser = config.proxyUser, proxyPassword = config.proxyPass,
        )
        try {
            val partial = Files.createTempFile(directory, "download-", ".part")
            try {
                client.getResponse(asset.url, null, null, null).getOrThrow().use { response ->
                    if (response.statusCode != 200 || !isAssetDownloadUrl(response.finalUrl)) {
                        throw IOException("Unexpected installer download response: HTTP ${response.statusCode}")
                    }
                    Files.newOutputStream(partial).use { output ->
                        copyVerified(response.inputStream, output, asset.size, requireNotNull(asset.sha256))
                    }
                }
                markInstaller(partial, asset)
                Files.move(partial, installer, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                return installer.toFile()
            } finally {
                Files.deleteIfExists(partial)
            }
        } finally {
            client.close()
        }
    }

    /** A declined system prompt can leave a complete installer for the next attempt. */
    internal fun isVerifiedInstaller(path: Path, asset: ReleaseAsset): Boolean {
        val hash = asset.sha256 ?: return false
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return false
        return runCatching {
            Files.newInputStream(path, NOFOLLOW_LINKS).use {
                copyVerified(it, OutputStream.nullOutputStream(), asset.size, hash)
            }
        }.isSuccess
    }

    private fun markInstaller(path: Path, asset: ReleaseAsset) {
        if (detectOS() != OS.Linux && !OriginMarker.mark(path.toFile(), DownloadSource(asset.url, null))) {
            throw IOException("Could not mark the installer as downloaded from the internet")
        }
    }

    internal fun isAssetDownloadUrl(url: String?): Boolean {
        val uri = url?.let { runCatching { URI(it) }.getOrNull() } ?: return false
        return uri.scheme == "https" && uri.host in assetHosts && uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)
    }

    internal fun copyVerified(input: InputStream, output: OutputStream, size: Long, expectedHash: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var bytes = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            bytes += count
            if (bytes > size) throw IOException("Installer exceeds the published size")
            digest.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
        if (bytes != size || !HexFormat.of().formatHex(digest.digest()).equals(expectedHash, ignoreCase = true)) {
            throw IOException("Installer does not match the published size and SHA-256")
        }
    }

    /** Returns true when the package manager confirmed installation. Windows and macOS take over in their own UI. */
    fun openInstaller(file: File): Boolean = when (detectOS()) {
        OS.Windows -> {
            if (!WinUtils.open(file)) throw IOException("Windows could not open the installer")
            false
        }
        OS.MacOS -> {
            if (!MacUtils.open(file)) throw IOException("macOS could not open the disk image")
            false
        }
        OS.Linux -> {
            val command = when (file.extension) {
                "deb" -> listOf(APT_GET, "--yes", "--no-remove", "install")
                "rpm" -> listOf(DNF, "--assumeyes", "install")
                else -> throw IOException("Unsupported Linux update package")
            }
            // Polkit handles administrator authorization. With no desktop agent, fail instead of
            // leaving an invisible password prompt attached to this child process.
            val installer = file.absolutePath
            val launcher = AppLauncher.command()?.singleOrNull() ?: throw IOException("Could not find the XDM launcher")
            val process = ProcessBuilder(
                listOf(
                    "/bin/sh", "-c", linuxInstallScript, "xdm-updater", installer, launcher,
                    ProcessHandle.current().pid().toString(), PKEXEC, "--disable-internal-agent",
                ) + command + installer
            )
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            val status = process.waitFor()
            if (status != 0) throw IOException("The package manager could not install the update (exit $status)")
            true
        }
    }
}
