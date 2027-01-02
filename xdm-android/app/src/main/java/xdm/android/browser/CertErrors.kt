// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.content.Context
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.text.TextUtils
import android.webkit.SslErrorHandler
import android.webkit.WebResourceResponse
import android.webkit.WebView
import xdm.android.R
import xdm.core.network.http.CertExceptions
import java.io.ByteArrayInputStream
import java.security.MessageDigest

/**
 * Certificate errors in the browser. A page whose own site fails the check waits while the user
 * chooses: go back (an error page takes its place) or proceed anyway, which accepts that certificate
 * for that host. Accepted certificates are the app's certificate exceptions ([CertExceptions]), shared
 * with downloads and kept until the user removes them in Settings; only a certificate whose bytes the
 * WebView doesn't give is accepted for the app's process alone. Files from other sites that fail the
 * check are refused without asking, so one page can't stack up questions.
 *
 * The question and the accepted certificates are main-thread state; the error pages are taken on
 * WebView IO threads ([errorPage]).
 */
internal class CertErrors(private val context: Context, private val manager: TabManager) {
    /** One certificate error the user is being asked about; more requests to the same host wait with it. */
    private class Pending(val host: String, val key: String, val url: String) {
        val handlers = ArrayList<SslErrorHandler>()
    }

    /** What the error page for a refused address shows, and the certificate "Proceed anyway" accepts. */
    private class Refused(val host: String, val key: String, val reason: Int, val issuer: String)

    /**
     * "host|fingerprint" the user accepted for certificates without their bytes ([fingerprint]'s printed
     * fallback): those can't be matched by downloads, so they stay in memory for this process.
     */
    private val acceptedPrinted = HashSet<String>()
    private val pending = HashMap<Long, Pending>()

    /** Addresses to load as the error page once, by URL. */
    private val refused = HashMap<String, Refused>()

    /** Main thread. */
    fun onError(tab: BrowserTab, view: WebView, handler: SslErrorHandler, error: SslError) {
        val url = error.url.orEmpty()
        val host = Uri.parse(url).host?.lowercase()
        if (host == null) {
            handler.cancel()
            return
        }
        val key = host + "|" + fingerprint(error.certificate)
        if (isAccepted(key)) {
            handler.proceed()
            return
        }
        // A file from another site in the page, or the site the user just went back from: refused without asking.
        if (key == tab.certDeclined || host != Uri.parse(tab.pageUrl).host?.lowercase()) {
            handler.cancel()
            return
        }
        pending[tab.id]?.let { waiting ->
            if (waiting.key == key) {
                waiting.handlers.add(handler)
            } else {
                handler.cancel()
            }
            return
        }
        val ask = Pending(host, key, url).apply { handlers.add(handler) }
        pending[tab.id] = ask
        val ui = manager.ui
        // A tab in the background (or with no screen) shows the error page instead of asking.
        if (ui == null || tab !== manager.current) {
            decide(tab, view, error, proceed = false)
            return
        }
        ui.showCertificateError(tab, host, reasonText(reasonOf(error)), issuer(error.certificate)) { proceed ->
            decide(tab, view, error, proceed)
        }
    }

    private fun decide(tab: BrowserTab, view: WebView, error: SslError, proceed: Boolean) {
        val ask = pending.remove(tab.id) ?: return
        if (proceed) {
            accept(ask.key)
            ask.handlers.forEach { it.proceed() }
            return
        }
        ask.handlers.forEach { it.cancel() }
        tab.certDeclined = ask.key
        if (tab.webView !== view) return
        synchronized(refused) {
            refused[ask.url] = Refused(ask.host, ask.key, reasonOf(error), issuer(error.certificate))
        }
        // Loaded again, the address gets the error page from [errorPage] instead of the network.
        view.loadUrl(ask.url)
    }

    /** [tab] closed: a question still open is answered "no". */
    fun onTabClosed(tab: BrowserTab) {
        pending.remove(tab.id)?.handlers?.forEach { it.cancel() }
    }

    /** The error page for a main-frame [url] the user refused, once; null for anything else. Any thread. */
    fun errorPage(url: String): WebResourceResponse? {
        val r = synchronized(refused) { refused.remove(url) } ?: return null
        val proceedUrl = "$SCHEME://proceed?k=" + Uri.encode(r.key) + "&u=" + Uri.encode(url)
        fun h(text: String) = TextUtils.htmlEncode(text)
        val title = context.getString(R.string.cert_error_title)
        val issuer = if (r.issuer.isEmpty()) "" else "<p class=\"u\">${h(context.getString(R.string.cert_error_issuer, r.issuer))}</p>"
        val html = """<!doctype html><html><head><meta charset="utf-8">
            |<meta name="viewport" content="width=device-width,initial-scale=1">
            |<title>${h(title)}</title>
            |<style>body{font-family:sans-serif;margin:18vh 24px 0;color:#333;line-height:1.5}
            |a{color:#2f6fde}.u{color:#777;word-break:break-all;font-size:14px}
            |@media (prefers-color-scheme:dark){body{background:#121316;color:#ddd}a{color:#7aa7f5}}</style></head>
            |<body><h2>${h(title)}</h2>
            |<p>${h(reasonText(r.reason))}</p>
            |<p class="u">${h(r.host)}</p>$issuer
            |<p>${h(context.getString(R.string.cert_error_risk))}</p>
            |<p><a href="${h(proceedUrl)}">${h(context.getString(R.string.cert_error_proceed))}</a></p>
            |</body></html>""".trimMargin()
        return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(html.toByteArray()))
    }

    /**
     * "Proceed anyway" on the error page: accepts the certificate it was shown for and returns the
     * address to load, or null when [link] isn't that link.
     */
    fun proceedTarget(link: Uri): String? {
        if (link.scheme != SCHEME || !link.isHierarchical) return null
        val key = link.getQueryParameter("k") ?: return null
        val url = link.getQueryParameter("u") ?: return null
        accept(key)
        return url
    }

    fun isOwnLink(link: Uri) = link.scheme == SCHEME

    /**
     * Whether [tab]'s site failed the certificate check: the user went back from it or has a certificate
     * accepted for it (here or for a download). Main thread.
     */
    fun failed(tab: BrowserTab): Boolean {
        val host = Uri.parse(tab.url).host?.lowercase() ?: return false
        return tab.certDeclined?.substringBefore('|') == host ||
                CertExceptions.list().any { it.host == host } ||
                acceptedPrinted.any { it.substringBefore('|') == host }
    }

    private fun isAccepted(key: String): Boolean {
        val fingerprint = key.substringAfter('|')
        return if (fingerprint.startsWith(PRINTED)) key in acceptedPrinted else CertExceptions.isAccepted(key.substringBefore('|'), fingerprint)
    }

    private fun accept(key: String) {
        val host = key.substringBefore('|')
        val fingerprint = key.substringAfter('|')
        if (host.isEmpty() || fingerprint.isEmpty()) return
        if (fingerprint.startsWith(PRINTED)) acceptedPrinted.add(key) else CertExceptions.add(host, fingerprint)
    }

    /**
     * What to tell the user: the error, except that a date error says which way the dates are off
     * (older WebViews report an expired certificate only as an invalid date).
     */
    private fun reasonOf(error: SslError): Int {
        val reason = error.primaryError
        if (reason != SslError.SSL_DATE_INVALID && reason != SslError.SSL_EXPIRED && reason != SslError.SSL_NOTYETVALID) return reason
        val cert = error.certificate ?: return reason
        val now = System.currentTimeMillis()
        return when {
            cert.validNotAfterDate?.let { now > it.time } == true -> SslError.SSL_EXPIRED
            cert.validNotBeforeDate?.let { now < it.time } == true -> SslError.SSL_NOTYETVALID
            else -> reason
        }
    }

    private fun reasonText(reason: Int) = context.getString(
        when (reason) {
            SslError.SSL_EXPIRED -> R.string.cert_error_expired
            SslError.SSL_NOTYETVALID -> R.string.cert_error_not_yet_valid
            SslError.SSL_IDMISMATCH -> R.string.cert_error_wrong_host
            SslError.SSL_DATE_INVALID -> R.string.cert_error_date
            SslError.SSL_UNTRUSTED -> R.string.cert_error_untrusted
            else -> R.string.cert_error_invalid
        }
    )

    companion object {
        private const val SCHEME = "xdm-cert"

        /** Marks a fingerprint of the certificate's printed fields, not of its bytes. */
        private const val PRINTED = "p:"

        /** Who issued [cert], for the user to judge; "" when unknown. */
        fun issuer(cert: SslCertificate?): String {
            val by = cert?.issuedBy ?: return ""
            return by.oName.ifEmpty { by.cName }.ifEmpty { by.dName }
        }

        /**
         * SHA-256 of the certificate's DER bytes, as downloads key their exceptions; where the bytes aren't
         * available, [PRINTED] and a hash of its printed fields.
         */
        fun fingerprint(cert: SslCertificate?): String {
            if (cert == null) return ""
            val der = SslCertificate.saveState(cert)?.getByteArray("x509-certificate")
            if (der != null) return CertExceptions.fingerprint(der)
            return PRINTED + MessageDigest.getInstance("SHA-256").digest(cert.toString().toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}
