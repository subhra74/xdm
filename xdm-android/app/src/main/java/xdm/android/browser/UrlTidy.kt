// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.net.Uri

/**
 * Tidies links the user opens: skips well-known click-tracking redirect pages (going straight
 * to the address they carry) and drops tracking parameters that only identify the click.
 */
internal object UrlTidy {
    /** Parameters that only tag where a click came from; the page works the same without them. */
    private val TRACKING = setOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id", "utm_name",
        "utm_reader", "utm_social", "utm_brand", "utm_place", "utm_pubreferrer", "utm_swu", "utm_viz_id",
        "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "fbclid", "msclkid", "yclid", "twclid", "ttclid",
        "igshid", "igsh", "li_fat_id", "mc_cid", "mc_eid", "_hsenc", "_hsmi", "__hssc", "__hstc", "__hsfp",
        "hsctatracking", "mkt_tok", "vero_id", "oly_anon_id", "oly_enc_id", "rb_clickid", "s_cid", "ef_id",
        "_ga", "_gl", "epik", "sc_cid", "wickedid", "ns_mchannel", "ns_source", "ns_campaign", "ns_linkname",
    )

    /** Redirect pages and the parameter holding the real address. */
    private class Redirect(val host: Regex, val path: Regex, val param: String)

    private val REDIRECTS = listOf(
        Redirect(Regex("^l[m]?\\.facebook\\.com$"), Regex("^/l\\.php$"), "u"),
        Redirect(Regex("^l\\.instagram\\.com$"), Regex("^/?$"), "u"),
        Redirect(Regex("^(www\\.)?google\\.[a-z.]+$"), Regex("^/url$"), "q"),
        Redirect(Regex("^(www\\.)?google\\.[a-z.]+$"), Regex("^/url$"), "url"),
        Redirect(Regex("^(www\\.|m\\.)?youtube\\.com$"), Regex("^/redirect$"), "q"),
        Redirect(Regex("^out\\.reddit\\.com$"), Regex("^/"), "url"),
        Redirect(Regex("^steamcommunity\\.com$"), Regex("^/linkfilter/?$"), "url"),
        Redirect(Regex("^steamcommunity\\.com$"), Regex("^/linkfilter/?$"), "u"),
        Redirect(Regex("^away\\.vk\\.com$"), Regex("^/away\\.php$"), "to"),
        Redirect(Regex("^slack-redir\\.net$"), Regex("^/link$"), "url"),
        Redirect(Regex("^t\\.umblr\\.com$"), Regex("^/redirect$"), "z"),
        Redirect(Regex("^(www\\.)?linkedin\\.com$"), Regex("^/redir/redirect/?$"), "url"),
        Redirect(Regex("^exit\\.sc$"), Regex("^/?$"), "url"),
    )

    /** The tidied address, or null when there is nothing to change. */
    fun clean(url: String): String? {
        var uri = Uri.parse(url)
        if (uri.scheme != "http" && uri.scheme != "https") return null
        var changed = false
        // Follow at most two redirect pages (a tracker may wrap another).
        repeat(2) {
            val target = redirectTarget(uri) ?: return@repeat
            uri = Uri.parse(target)
            changed = true
        }
        val query = uri.encodedQuery
        if (!query.isNullOrEmpty()) {
            val kept = query.split('&').filter { part ->
                val name = Uri.decode(part.substringBefore('=')).lowercase()
                name.isNotEmpty() && name !in TRACKING
            }
            if (kept.size != query.split('&').size) {
                uri = uri.buildUpon().encodedQuery(kept.joinToString("&").ifEmpty { null }).build()
                changed = true
            }
        }
        return if (changed) uri.toString() else null
    }

    private fun redirectTarget(uri: Uri): String? {
        val host = uri.host?.lowercase() ?: return null
        val path = uri.path.orEmpty()
        for (r in REDIRECTS) {
            if (!r.host.matches(host) || !r.path.containsMatchIn(path)) continue
            val target = try {
                uri.getQueryParameter(r.param)
            } catch (e: UnsupportedOperationException) {
                null
            } ?: continue
            if (target.startsWith("http://") || target.startsWith("https://")) return target
        }
        return null
    }
}
