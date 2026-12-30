package xdm.app.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import xdm.app.AppContext
import xdm.app.ytdlp.ReleaseAsset
import xdm.core.network.http.impl.HttpClientImpl
import xdm.core.util.Logger
import java.io.InputStream

/**
 * Bundled update configuration, read from `/app-version.json` on the classpath.
 *
 * - [currentVersion]  the version this build identifies itself as.
 * - [updateCheckUrl]  endpoint that returns release info: the GitHub releases list (which, unlike
 *                     `/releases/latest`, includes pre-releases) or a single release object.
 * - [downloadUrl]     page offered when an in-app update is unavailable.
 */
@Serializable
data class AppVersionConfig(
    val currentVersion: String,
    val updateCheckUrl: String,
    val downloadUrl: String
)

/** GitHub release fields used to compare versions and find the matching installer. */
@Serializable
internal data class GithubRelease(
    val tag_name: String = "",
    val name: String = "",
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val assets: JsonElement? = null,
)

@Serializable
private data class GithubInstallerAsset(
    val name: String,
    val browser_download_url: String,
    val size: Long,
    val digest: String? = null,
)

/** A release version found by the check; [isPreRelease] is GitHub's flag or a `-suffix` on the tag. */
internal data class ReleaseVersion(val version: String, val isPreRelease: Boolean, val assets: List<ReleaseAsset>)

/** A newer release, with the official downloads page and an optional in-app installer. */
data class UpdateInfo(
    val latestVersion: String,
    val downloadUrl: String,
    val isPreRelease: Boolean,
    val installer: ReleaseAsset? = null,
)

object UpdateChecker {

    private const val OFFICIAL_RELEASES_URL = "https://api.github.com/repos/subhra74/xdm/releases"
    private val json = Json { ignoreUnknownKeys = true }

    /** Loads the bundled [AppVersionConfig], or null if it is missing/invalid. */
    fun loadConfig(): AppVersionConfig? {
        return try {
            val stream: InputStream? = UpdateChecker::class.java.getResourceAsStream("/app-version.json")
            if (stream == null) {
                Logger.info("UPDATE", "app-version.json not found on classpath")
                return null
            }
            stream.use { json.decodeFromString<AppVersionConfig>(it.readBytes().decodeToString()) }
        } catch (e: Exception) {
            Logger.error("UPDATE", "Failed to read app-version.json", e)
            null
        }
    }

    /**
     * Checks for a newer release on a background thread. [callback] is invoked
     * with an [UpdateInfo] when a newer version exists, or with null otherwise
     * (no update / network failure / config missing). The callback runs on the
     * background thread; marshal to the EDT in the UI layer.
     */
    fun checkForUpdate(callback: (UpdateInfo?) -> Unit) {
        Thread {
            callback(runCatching { check() }.getOrElse {
                Logger.error("UPDATE", "Update check failed", it)
                null
            })
        }.apply {
            isDaemon = true
            name = "xdm-update-checker"
        }.start()
    }

    private fun check(): UpdateInfo? {
        val config = loadConfig() ?: return null
        val officialFeed = config.updateCheckUrl.substringBefore('?') == OFFICIAL_RELEASES_URL
        val body = fetchReleases(config.updateCheckUrl, officialFeed) ?: return null
        val latest = newestRelease(body) ?: return null
        return if (compareVersions(latest.version, config.currentVersion) > 0) {
            Logger.info("UPDATE", "Newer version available: ${latest.version}" +
                    "${if (latest.isPreRelease) " (pre-release)" else ""} (current ${config.currentVersion})")
            UpdateInfo(
                latestVersion = latest.version.trim().removePrefix("v").removePrefix("V"),
                downloadUrl = config.downloadUrl,
                isPreRelease = latest.isPreRelease,
                installer = if (officialFeed && !latest.isPreRelease) {
                    AppUpdater.currentFormat()?.let { AppUpdater.selectInstaller(latest, it) }
                } else null,
            )
        } else {
            Logger.info("UPDATE", "Already up to date (current ${config.currentVersion}, latest ${latest.version})")
            null
        }
    }

    /**
     * Picks the highest-versioned release from a GitHub response [body]: either the releases list or a
     * single release object (`/releases/latest`). Drafts are skipped; null if nothing usable is found.
     */
    internal fun newestRelease(body: String): ReleaseVersion? {
        val element = json.parseToJsonElement(body)
        val items: List<JsonElement> = if (element is JsonArray) element else listOf(element)
        return items
            .mapNotNull { runCatching { json.decodeFromJsonElement<GithubRelease>(it) }.getOrNull() }
            .filterNot { it.draft }
            .mapNotNull { release ->
                val tag = release.tag_name.ifBlank { release.name }.trim()
                if (tag.isEmpty()) null
                else {
                    val assets = (release.assets as? JsonArray).orEmpty().mapNotNull {
                        runCatching { json.decodeFromJsonElement<GithubInstallerAsset>(it) }.getOrNull()
                    }.map {
                        ReleaseAsset(it.name, it.browser_download_url, it.size, it.digest
                            ?.takeIf { digest -> digest.startsWith("sha256:") }?.removePrefix("sha256:"))
                    }
                    ReleaseVersion(tag, release.prerelease || splitVersion(tag).second.isNotEmpty(),
                        if (tag == release.tag_name) assets else emptyList())
                }
            }
            .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
    }

    /**
     * Through OkHttp and the shared TLS context like every download, and through the configured proxy.
     * Never trust-all and never a login prompt: it is a background fetch the user did not start.
     */
    private fun fetchReleases(url: String, officialFeed: Boolean): String? {
        val config = AppContext.config
        val client = HttpClientImpl(
            1, config.toProxy(), readTimeoutSeconds = 10,
            proxyUser = config.proxyUser, proxyPassword = config.proxyPass,
        )
        try {
            // GitHub's API rejects requests without a User-Agent.
            val headers = mapOf(
                "User-Agent" to listOf("XDM-Update-Checker"),
                "Accept" to listOf("application/vnd.github+json"),
            )
            return client.getResponse(url, headers, null, null).getOrThrow().use { response ->
                if (response.statusCode !in 200..299) {
                    Logger.info("UPDATE", "Update check HTTP ${response.statusCode}")
                    null
                } else if (officialFeed && (response.isRedirected || response.finalUrl != url)) {
                    Logger.info("UPDATE", "Unexpected redirect of the official update feed")
                    null
                } else {
                    response.inputStream.readBytes().decodeToString()
                }
            }
        } finally {
            client.close()
        }
    }

    /**
     * Compares two versions semver-style (an optional leading `v` is ignored).
     * Returns > 0 if [v1] is newer than [v2], < 0 if older, 0 if equal.
     *
     * The dotted numeric core is compared first. With equal cores a release beats a pre-release
     * (`9.1.0` > `9.1.0-rc.1`); two pre-releases compare their suffix piece by piece, numbers
     * numerically (`beta.2` < `beta.10`) and text alphabetically (`alpha` < `beta` < `rc`).
     */
    fun compareVersions(v1: String, v2: String): Int {
        val (coreA, preA) = splitVersion(v1)
        val (coreB, preB) = splitVersion(v2)
        for (i in 0 until maxOf(coreA.size, coreB.size)) {
            val x = coreA.getOrElse(i) { 0 }
            val y = coreB.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        when {
            preA.isEmpty() && preB.isEmpty() -> return 0
            preA.isEmpty() -> return 1
            preB.isEmpty() -> return -1
        }
        for (i in 0 until minOf(preA.size, preB.size)) {
            val c = comparePreReleasePart(preA[i], preB[i])
            if (c != 0) return c
        }
        return preA.size.compareTo(preB.size)
    }

    /** Numeric parts sort before text parts, as in semver. */
    private fun comparePreReleasePart(a: String, b: String): Int {
        val x = a.toIntOrNull()
        val y = b.toIntOrNull()
        return when {
            x != null && y != null -> x.compareTo(y)
            x != null -> -1
            y != null -> 1
            else -> a.compareTo(b, ignoreCase = true)
        }
    }

    /**
     * Splits `v9.1.0-beta.2` into its numeric core `[9, 1, 0]` and pre-release parts `[beta, 2]`.
     * Build metadata (`+...`) is dropped.
     */
    internal fun splitVersion(v: String): Pair<List<Int>, List<String>> {
        val s = v.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val dash = s.indexOf('-')
        val core = if (dash < 0) s else s.substring(0, dash)
        val pre = if (dash < 0) "" else s.substring(dash + 1)
        return core.split('.').mapNotNull { part -> part.takeWhile { it.isDigit() }.toIntOrNull() } to
                pre.split('.', '-', '_').filter { it.isNotEmpty() }
    }
}
