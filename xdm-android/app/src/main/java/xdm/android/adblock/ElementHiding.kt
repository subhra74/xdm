// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Element hiding: a script that runs at document start in every frame asks for the frame's CSS
 * over a message channel and adds it as a constructed style sheet. Where the WebView can't run
 * document-start scripts, the CSS is added to the top frame when the page first paints.
 */
class ElementHiding(private val adBlocker: AdBlocker) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "adblock-css") }

    val documentStartSupported: Boolean by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }

    /**
     * Sets up [webView]; [pageUrl] gives the tab's current top-level page, which decides the
     * page-wide switches (a site allow-listed by the user, `$generichide`, ...).
     */
    @SuppressLint("RequiresFeature")
    fun install(webView: WebView, pageUrl: () -> String) {
        if (!documentStartSupported) return
        // Any frame may ask; the answer is public filter data for the frame's own origin.
        WebViewCompat.addWebMessageListener(webView, BRIDGE, setOf("*")) { _, _: WebMessageCompat, sourceOrigin: Uri, isMainFrame: Boolean, reply: JavaScriptReplyProxy ->
            val host = sourceOrigin.host ?: return@addWebMessageListener
            val page = if (isMainFrame) sourceOrigin.toString() else pageUrl()
            worker.execute {
                val css = adBlocker.elementHidingCss(page, host, isMainFrame)
                if (css.isNotEmpty()) main.post { reply.postMessage(css) }
            }
        }
        WebViewCompat.addDocumentStartJavaScript(webView, SCRIPT, setOf("*"))
    }

    /** The fallback for WebViews without document-start scripts: top frame, once it paints. */
    fun applyLate(webView: WebView, pageUrl: String) {
        if (documentStartSupported) return
        val host = Uri.parse(pageUrl).host ?: return
        worker.execute {
            val css = adBlocker.elementHidingCss(pageUrl, host, true)
            if (css.isEmpty()) return@execute
            main.post { webView.evaluateJavascript(LATE_SCRIPT.replace("%CSS%", JSONObject.quote(css)), null) }
        }
    }

    private companion object {
        const val BRIDGE = "xdmCosmetic"

        const val ADD_CSS = "function add(css){try{var s=new CSSStyleSheet();s.replaceSync(css);" +
            "document.adoptedStyleSheets=document.adoptedStyleSheets.concat(s);}catch(e){" +
            "var st=document.createElement('style');st.textContent=css;(document.head||document.documentElement).appendChild(st);}}"

        val SCRIPT = "(function(){var b=window.$BRIDGE;if(!b||window.__xdmCss)return;window.__xdmCss=1;$ADD_CSS" +
            "b.onmessage=function(e){if(typeof e.data==='string'&&e.data)add(e.data);};b.postMessage('css');})();"

        val LATE_SCRIPT = "(function(){if(window.__xdmCss)return;window.__xdmCss=1;$ADD_CSS add(%CSS%);})();"
    }
}
