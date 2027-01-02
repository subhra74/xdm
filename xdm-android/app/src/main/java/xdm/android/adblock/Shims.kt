// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

/**
 * Stand-ins for well-known ad libraries (assets/adblock/shims, from uBlock Origin's resources,
 * GPL-3.0; google-ima.js from Mozilla's webcompat shims, MPL-2.0). A blocked library is answered
 * with its stand-in, which sets up the same objects as harmless no-ops, so pages and video
 * players that wait for it don't hang or decide an ad blocker is on.
 */
internal object Shims {
    /** [always]: swapped in even when no list blocks the URL (ad-block detector scripts). */
    class Shim(val pattern: Regex, val file: String, val always: Boolean = false)

    private val SHIMS = listOf(
        Shim(Regex("^https?://pagead2\\.googlesyndication\\.com/pagead/js/adsbygoogle\\.js"), "googlesyndication_adsbygoogle.js"),
        Shim(Regex("^https?://(securepubads\\.g\\.doubleclick\\.net|www\\.googletagservices\\.com)/tag/js/gpt\\.js"), "googletagservices_gpt.js"),
        Shim(Regex("^https?://(www|ssl)\\.google-analytics\\.com/analytics\\.js"), "google-analytics_analytics.js"),
        Shim(Regex("^https?://(www|ssl)\\.google-analytics\\.com/ga\\.js"), "google-analytics_ga.js"),
        Shim(Regex("^https?://www\\.googletagmanager\\.com/(gtm\\.js|gtag/js)"), "googletagmanager_gtm.js"),
        Shim(Regex("^https?://imasdk\\.googleapis\\.com/js/sdkloader/ima3\\.js"), "google-ima.js"),
        Shim(Regex("^https?://c\\.amazon-adsystem\\.com/aax2/apstag\\.js"), "amazon_apstag.js"),
        Shim(Regex("^https?://(c1\\.)?popads\\.net/pop\\.js"), "popads.js"),
        Shim(Regex("/prebid-ads\\.js([?#]|$)"), "prebid-ads.js"),
        Shim(Regex("/fuckadblock\\.js([?#]|$)"), "nofab.js", always = true),
        Shim(Regex("/blockadblock\\.js([?#]|$)"), "nobab2.js", always = true),
    )

    /**
     * The bundled file for a `$redirect` resource name, by the file name or any of the aliases
     * uBO's lists use (from uBO's redirect-resources.js), or null for one we don't have.
     */
    fun resourceFile(name: String): String? {
        val n = name.removeSuffix(":").trim()
        return ALIASES[n] ?: n.takeIf { it in FILES }
    }

    /** Content type of a bundled resource, by extension. */
    fun mimeOf(file: String): String = when (file.substringAfterLast('.', "")) {
        "js" -> "text/javascript"
        "html" -> "text/html"
        "css" -> "text/css"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "gif" -> "image/gif"
        "png" -> "image/png"
        "mp3" -> "audio/mpeg"
        "mp4" -> "video/mp4"
        else -> "text/plain"
    }

    private val FILES = setOf(
        "1x1.gif", "2x2.png", "3x2.png", "32x32.png", "empty", "noop.css", "noop.html", "noop.js", "noop.json", "noop.txt",
        "noop-0.1s.mp3", "noop-0.5s.mp3", "noop-1s.mp4", "noop-vast2.xml", "noop-vast3.xml", "noop-vast4.xml", "noop-vmap1.xml",
        "adthrive_abd.js", "amazon_ads.js", "amazon_apstag.js", "ampproject_v0.js", "chartbeat.js", "doubleclick_instream_ad_status.js",
        "fingerprint2.js", "fingerprint3.js", "freestar_pubfig.js", "google-analytics_analytics.js", "google-analytics_cx_api.js",
        "google-analytics_ga.js", "google-analytics_inpage_linkid.js", "google-ima.js", "google-ima-dai.js",
        "googlesyndication_adsbygoogle.js", "googletagmanager_gtm.js", "googletagservices_gpt.js", "hd-main.js", "nitropay_ads.js",
        "nobab2.js", "noeval.js", "noeval-silent.js", "nofab.js", "optimizely.js", "outbrain-widget.js", "piano-analytics.js", "popads.js",
        "popads-dummy.js", "prebid-ads.js", "scorecardresearch_beacon.js", "sensors-analytics.js",
    )

    private val ALIASES = mapOf(
        "1x1-transparent.gif" to "1x1.gif", "2x2-transparent.png" to "2x2.png", "3x2-transparent.png" to "3x2.png",
        "32x32-transparent.png" to "32x32.png", "amazon-adsystem.com/aax2/amzn_ads.js" to "amazon_ads.js",
        "ampproject.org/v0.js" to "ampproject_v0.js", "static.chartbeat.com/chartbeat.js" to "chartbeat.js",
        "doubleclick.net/instream/ad_status.js" to "doubleclick_instream_ad_status.js",
        "google-analytics.com/analytics.js" to "google-analytics_analytics.js", "googletagmanager_gtm.js" to "google-analytics_analytics.js",
        "googletagmanager.com/gtm.js" to "google-analytics_analytics.js", "google-analytics.com/cx/api.js" to "google-analytics_cx_api.js",
        "google-analytics.com/ga.js" to "google-analytics_ga.js", "google-analytics.com/inpage_linkid.js" to "google-analytics_inpage_linkid.js",
        "google-ima3" to "google-ima.js", "google-ima3-dai" to "google-ima-dai.js",
        "googlesyndication.com/adsbygoogle.js" to "googlesyndication_adsbygoogle.js", "googlesyndication-adsbygoogle" to "googlesyndication_adsbygoogle.js",
        "googletagservices.com/gpt.js" to "googletagservices_gpt.js", "googletagservices-gpt" to "googletagservices_gpt.js",
        "silent-noeval.js" to "noeval-silent.js", "fuckadblock.js-3.2.0" to "nofab.js", "nobab.js" to "nobab2.js",
        "noopmp3-0.1s" to "noop-0.1s.mp3", "abp-resource:blank-mp3" to "noop-0.1s.mp3",
        "noopmp4-1s" to "noop-1s.mp4", "abp-resource:blank-mp4" to "noop-1s.mp4",
        "noopframe" to "noop.html", "noopjs" to "noop.js", "abp-resource:blank-js" to "noop.js", "noopjson" to "noop.json",
        "nooptext" to "noop.txt", "noopcss" to "noop.css", "noopvast-2.0" to "noop-vast2.xml", "noopvast-3.0" to "noop-vast3.xml",
        "noopvast-4.0" to "noop-vast4.xml", "noop-vmap1.0.xml" to "noop-vmap1.xml", "noopvmap-1.0" to "noop-vmap1.xml",
        "outbrain-widget.js" to "outbrain-widget.js", "widgets.outbrain.com/outbrain.js" to "outbrain-widget.js",
        "popads.net.js" to "popads.js", "prevent-popads-net.js" to "popads.js",
        "scorecardresearch.com/beacon.js" to "scorecardresearch_beacon.js",
    )

    fun find(url: String): Shim? {
        // Cheap pre-check: every pattern names a .js file.
        if (!url.contains(".js")) return null
        return SHIMS.firstOrNull { it.pattern.containsMatchIn(url) }
    }
}
