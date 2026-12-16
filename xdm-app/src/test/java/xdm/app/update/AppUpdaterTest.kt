package xdm.app.update

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xdm.app.ytdlp.Arch
import xdm.app.ytdlp.ReleaseAsset
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class AppUpdaterTest {
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val payload = "abc".encodeToByteArray()
    private val releaseUrl = "https://github.com/subhra74/xdm/releases/download/9.0.13"

    private fun asset(name: String) = ReleaseAsset(name, "$releaseUrl/$name", 3, hash)

    @Test
    fun selectsAssetForTheInstalledPackageAndArchitecture() {
        val expected = mapOf(
            (InstallerFormat.MSI to Arch.X64) to "xdm-9.0.13-x64.msi",
            (InstallerFormat.MSI to Arch.ARM64) to "xdm-9.0.13-arm64.msi",
            (InstallerFormat.DMG to Arch.X64) to "xdm-app-9.0.13-x64.dmg",
            (InstallerFormat.DMG to Arch.ARM64) to "xdm-app-9.0.13-arm64.dmg",
            (InstallerFormat.DEB to Arch.X64) to "xdm-app_9.0.13_amd64.deb",
            (InstallerFormat.DEB to Arch.ARM64) to "xdm-app_9.0.13_arm64.deb",
            (InstallerFormat.RPM to Arch.X64) to "xdm-app-9.0.13-1.x86_64.rpm",
            (InstallerFormat.RPM to Arch.ARM64) to "xdm-app-9.0.13-1.aarch64.rpm",
        )
        val release = ReleaseVersion("9.0.13", false, expected.values.map(::asset))
        for ((platform, name) in expected) {
            assertEquals(asset(name), AppUpdater.selectInstaller(release, platform.first, platform.second))
        }
    }

    @Test
    fun onlySelectsAssetsFromTheExactStableReleaseWithAValidDigest() {
        val msi = asset("xdm-9.0.13-x64.msi")
        val release = ReleaseVersion("9.0.13", false, listOf(msi))
        val unavailable = listOf(
            release.copy(isPreRelease = true),
            release.copy(version = "9.0.14"),
            release.copy(assets = listOf(msi.copy(sha256 = null))),
            release.copy(assets = listOf(msi.copy(sha256 = "invalid"))),
            release.copy(assets = listOf(msi.copy(size = 0))),
            release.copy(assets = listOf(msi.copy(url = msi.url.replace("subhra74", "unofficial")))),
            release.copy(assets = listOf(msi.copy(name = "xdmsetup-9.0.13.msi"))),
        )
        for (candidate in unavailable) {
            assertNull(AppUpdater.selectInstaller(candidate, InstallerFormat.MSI, Arch.X64), candidate.toString())
        }
    }

    @Test
    fun parsesAssetsWithoutDiscardingReleaseWhenAnAssetIsMalformed() {
        val name = "xdm-9.0.13-arm64.msi"
        val release = UpdateChecker.newestRelease("""
            {"tag_name":"9.0.13","assets":[null, {"name":"incomplete"}, {
                "name":"$name", "browser_download_url":"$releaseUrl/$name", "size":3, "digest":"sha256:$hash"
            }]}
        """.trimIndent())!!
        assertEquals(asset(name), AppUpdater.selectInstaller(release, InstallerFormat.MSI, Arch.ARM64))
    }

    @Test
    fun requiresAnHttpsResponseFromAnOfficialAssetHost() {
        assertTrue(AppUpdater.isAssetDownloadUrl("$releaseUrl/asset"))
        assertTrue(AppUpdater.isAssetDownloadUrl("https://release-assets.githubusercontent.com/asset?sig=123"))
        assertFalse(AppUpdater.isAssetDownloadUrl("http://github.com/asset"))
        assertFalse(AppUpdater.isAssetDownloadUrl("https://github.com.example.com/asset"))
        assertFalse(AppUpdater.isAssetDownloadUrl("https://github.com:8080/asset"))
        assertFalse(AppUpdater.isAssetDownloadUrl("https://user@github.com/asset"))
    }

    @Test
    fun copiesOnlyTheVerifiedPayload() {
        val output = ByteArrayOutputStream()
        AppUpdater.copyVerified(payload.inputStream(), output, 3, hash)
        assertArrayEquals(payload, output.toByteArray())
    }

    @Test
    fun rejectsCorruptTruncatedAndOversizedPackages() {
        for ((input, size) in listOf("xyz" to 3L, "ab" to 3L, "abcd" to 3L)) {
            assertThrows(IOException::class.java) {
                AppUpdater.copyVerified(input.byteInputStream(), ByteArrayOutputStream(), size, hash)
            }
        }
    }

    @Test
    fun reusesAnInstallerOnlyWhileItMatchesTheRelease(@TempDir stage: Path) {
        val installer = stage.resolve("xdm-update.deb")
        val releaseAsset = asset("xdm-app_9.0.13_amd64.deb")
        assertFalse(AppUpdater.isVerifiedInstaller(installer, releaseAsset))

        Files.write(installer, payload)
        assertTrue(AppUpdater.isVerifiedInstaller(installer, releaseAsset))
        assertFalse(AppUpdater.isVerifiedInstaller(installer, releaseAsset.copy(size = 4)))
        assertFalse(AppUpdater.isVerifiedInstaller(installer, releaseAsset.copy(sha256 = null)))

        Files.writeString(installer, "xyz")
        assertFalse(AppUpdater.isVerifiedInstaller(installer, releaseAsset))
    }
}
