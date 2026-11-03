// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.annotation.SuppressLint
import android.net.Uri
import android.os.SystemClock
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import xdm.adblock.ScriptletFilter
import java.util.WeakHashMap

/** What the user's last tap landed on, read by the page script before the page's own handlers. */
class TapInfo(val href: String, val sponsored: Boolean, val time: Long)

/**
 * A script that runs at document start in every frame, before the page's scripts:
 *
 * - records what each tap lands on (the link and whether it is marked `rel="sponsored"`) at
 *   `pointerdown`, before page handlers can swap the link, so [PopupGuard] can tell a popup
 *   that isn't what was tapped;
 * - wraps `window.open`: every call opens nothing and gets a decoy window back, so an ad script
 *   doesn't fall back to a redirect; the URL is offered behind the popup badge. Sign-in pages
 *   and sites whose popups the user allowed get the real window;
 * - cancels a tab-under: right after such a decoy, a jump of the page to another site that isn't
 *   the tapped link;
 * - cancels clicks the page makes itself: script clicks on links to other sites, and forms sent
 *   to another site without a real click or key press just before.
 *
 * Filter-list scriptlets for each site are registered separately ([registerSite]) as a
 * document-start script for that origin, built from the bundled upstream libraries.
 *
 * It talks over an origin-restricted message channel; pages can only send it reports, which
 * add caution (a sponsored tap, a dropped popup) and never open anything.
 */
internal class PageScript(private val manager: TabManager) {
    private val supported: Boolean by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }

    /** Set by a site's scriptlet script when it runs; random per process so pages can't rely on it. */
    private val ranFlag = "__x" + java.lang.Long.toHexString(java.util.Random().nextLong() and Long.MAX_VALUE)

    private val script: String by lazy { SCRIPT.replace("%RAN%", ranFlag) }

    /** Per WebView: the origins whose scriptlets are registered, from which rules generation. */
    private class Registered(var generation: Int) {
        val handlers = HashMap<String, ScriptHandler?>()
    }

    private val registered = WeakHashMap<WebView, Registered>()

    /**
     * Registers the scriptlets for [url]'s origin as a document-start script for that origin, so
     * they run before the page's own scripts. Called as the page (or a frame) is requested, before
     * it commits. Main thread. While the engine is still loading, the hello reply brings them late.
     */
    @SuppressLint("RequiresFeature")
    fun registerSite(webView: WebView, pageUrl: String, url: Uri) {
        if (!supported) return
        val adBlocker = manager.adBlocker ?: return
        val host = url.host ?: return
        val origin = url.scheme + "://" + url.encodedAuthority
        val state = registered.getOrPut(webView) { Registered(adBlocker.generation) }
        if (state.generation != adBlocker.generation) {
            state.handlers.values.forEach { it?.remove() }
            state.handlers.clear()
            state.generation = adBlocker.generation
        }
        if (origin in state.handlers) return
        val rules = adBlocker.scriptletRules(pageUrl, host) ?: return
        state.handlers[origin] = siteScript(rules)?.let { WebViewCompat.addDocumentStartJavaScript(webView, it, setOf(origin)) }
    }

    /** The site's scriptlets as one script (library code), which also marks the frame as done. */
    private fun siteScript(rules: List<ScriptletFilter>): String? {
        val code = manager.adBlocker?.scriptlets?.build(rules).orEmpty()
        if (code.isEmpty()) return null
        return "try{Object.defineProperty(window,'$ranFlag',{value:1,configurable:true});}catch(e){}\n$code"
    }


    @SuppressLint("RequiresFeature")
    fun install(webView: WebView, tab: BrowserTab) {
        if (!supported) return
        WebViewCompat.addWebMessageListener(webView, BRIDGE, setOf("*")) { _, message, sourceOrigin, isMainFrame, reply ->
            val data = try {
                JSONObject(message.data ?: return@addWebMessageListener)
            } catch (e: JSONException) {
                return@addWebMessageListener
            }
            when (data.optString("t")) {
                "hello" -> {
                    // Every window.open gets a decoy, except on sites whose popups the user
                    // allowed and for sign-in pages (they need window.opener).
                    val allow = manager.popupGuard.popupsAllowed(tab)
                    val hosts = JSONArray()
                    PopupGuard.SIGN_IN_HOSTS.forEach { hosts.put(it) }
                    reply.postMessage(JSONObject().put("t", "rules").put("allow", allow).put("signin", hosts).toString())
                    // The per-site script didn't run (the lists were still loading): run it late in
                    // the top frame, where the app can inject without a document-start script.
                    val host = sourceOrigin.host
                    if (!data.optBoolean("ran") && isMainFrame && host != null) {
                        val rules = manager.adBlocker?.scriptletRules(tab.pageUrl.ifEmpty { sourceOrigin.toString() }, host)
                        rules?.let(::siteScript)?.let { webView.evaluateJavascript(it, null) }
                    }
                }
                "tap" -> tab.lastTap = TapInfo(data.optString("href"), data.optBoolean("sponsored"), SystemClock.elapsedRealtime())
                "tabunder" -> manager.popupGuard.hold(tab, HeldItem(HeldItem.REDIRECT, data.optString("url"), reason = HeldItem.TAB_UNDER), fromTap = true)
                "click" -> manager.popupGuard.hold(tab, HeldItem(HeldItem.POPUP, data.optString("url"), reason = HeldItem.SCRIPT_CLICK))
                "open" -> manager.popupGuard.onDecoyOpen(tab, data.optString("url"), data.optBoolean("gesture"))
            }
        }
        WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))
    }

    private companion object {
        const val BRIDGE = "xdmPage"

        val SCRIPT = """
(function(){
if(window.__xdmPage)return;window.__xdmPage=1;
var b=window.$BRIDGE;if(!b)return;
var allow=false,signin=null,open=window.open,stoppedAt=0,tapHref='';
function send(o){try{b.postMessage(JSON.stringify(o));}catch(e){}}
window.addEventListener('pointerdown',function(e){
 if(!e.isTrusted)return;
 var a=null;try{a=e.target&&e.target.closest?e.target.closest('a[href]'):null;}catch(x){}
 tapHref=a?a.href:'';
 send({t:'tap',href:tapHref,sponsored:!!(a&&/(^|\s)sponsored(\s|$)/i.test(a.rel||''))});
},true);
function signIn(u){
 if(!signin)return false;var h='';try{h=new URL(u).hostname.toLowerCase();}catch(e){return false;}
 for(var i=0;i<signin.length;i++){var s=signin[i];if(h===s||h.slice(-s.length-1)==='.'+s)return true;}
 return false;
}
function decoy(){var w={closed:false,opener:window,name:'',location:{href:'about:blank'},document:{write:function(){},writeln:function(){},open:function(){},close:function(){}},
 close:function(){w.closed=true;},focus:function(){},blur:function(){},postMessage:function(){}};return w;}
var wrapped=function(url){
 var u='';try{u=url==null?'':String(url);u=u?new URL(u,location.href).href:'';}catch(e){}
 if(!allow&&!signIn(u)){
  var g=false;try{g=!!(navigator.userActivation&&navigator.userActivation.isActive);}catch(e){}
  if(g)stoppedAt=Date.now();
  send({t:'open',url:u,gesture:g});return decoy();
 }
 return open.apply(this,arguments);
};
try{Object.defineProperty(wrapped,'toString',{value:function(){return 'function open() { [native code] }';}});}catch(e){}
window.open=wrapped;
function host(u){try{return new URL(u).hostname.toLowerCase();}catch(e){return '';}}
function site(h){var p=h.split('.');var n=(p.length>2&&p[p.length-1].length==2&&p[p.length-2].length<=3)?3:2;return p.slice(-n).join('.');}
// Tab-under: right after a popup from the tap got a decoy, the page jumping to another
// site that isn't the tapped link is cancelled here, synchronously, and reported.
if(window===top&&window.navigation){navigation.addEventListener('navigate',function(e){
 if(!e.cancelable||Date.now()-stoppedAt>2000)return;
 var u=e.destination&&e.destination.url,h=host(u);
 if(!h||site(h)===site(location.hostname))return;
 if(tapHref&&site(host(tapHref))===site(h))return;
 e.preventDefault();stoppedAt=0;send({t:'tabunder',url:u});
});}
// Clicks the page makes itself: a script-made click (isTrusted false) on a link to another
// site is cancelled, and so is a form sent to another site without a real click or key press
// just before. Scrolling never produces a trusted click, so a scroll doesn't count either.
// Downloads (download attribute, blob: and data: links) and same-site links still work.
var lastClick=0,topHost=location.hostname;
try{var ao=location.ancestorOrigins;if(window!==top&&ao&&ao.length)topHost=host(ao[ao.length-1]);}catch(e){}
function crossSite(u){var h=host(u);return !!h&&site(h)!==site(topHost);}
function linkOf(t){try{return t&&t.closest?t.closest('a[href],area[href]'):null;}catch(e){return null;}}
function exempt(a){
 if(allow||a.hasAttribute('download'))return true;
 var p=(a.protocol||'').toLowerCase();
 return p==='blob:'||p==='data:'||p==='javascript:'||!crossSite(a.href);
}
function stop(u,how){send({t:'click',url:u,how:how});}
function realInput(e){if(e.isTrusted)lastClick=Date.now();}
window.addEventListener('keydown',realInput,true);
window.addEventListener('click',function(e){
 if(e.isTrusted){lastClick=Date.now();return;}
 var a=linkOf(e.composedPath?e.composedPath()[0]:e.target);
 if(a&&!exempt(a)){e.preventDefault();e.stopImmediatePropagation();stop(a.href,'click');}
},true);
// A link that isn't in the page never reaches the listener above.
var elClick=HTMLElement.prototype.click;
HTMLElement.prototype.click=function(){
 if(!this.isConnected){var a=linkOf(this);if(a&&!exempt(a)){stop(a.href,'click');return;}}
 return elClick.apply(this,arguments);
};
var dispatch=EventTarget.prototype.dispatchEvent;
EventTarget.prototype.dispatchEvent=function(ev){
 if(ev&&ev.type==='click'&&this.nodeType===1&&!this.isConnected){var a=linkOf(this);if(a&&!exempt(a)){stop(a.href,'click');return false;}}
 return dispatch.apply(this,arguments);
};
function formUrl(f,s){var u='';try{u=(s&&s.formAction)||f.action||location.href;}catch(e){}return u;}
function formOk(f,s){return allow||Date.now()-lastClick<1000||!crossSite(formUrl(f,s));}
window.addEventListener('submit',function(e){
 var f=e.target;if(f&&!formOk(f,e.submitter)){e.preventDefault();e.stopImmediatePropagation();stop(formUrl(f,e.submitter),'form');}
},true);
var submit=HTMLFormElement.prototype.submit;
HTMLFormElement.prototype.submit=function(){if(!formOk(this)){stop(formUrl(this),'form');return;}return submit.apply(this,arguments);};
var requestSubmit=HTMLFormElement.prototype.requestSubmit;
if(requestSubmit)HTMLFormElement.prototype.requestSubmit=function(s){if(!formOk(this,s)){stop(formUrl(this,s),'form');return;}return requestSubmit.apply(this,arguments);};
b.onmessage=function(e){try{var d=JSON.parse(e.data);if(d.t==='rules'){allow=!!d.allow;signin=d.signin;}}catch(x){}};
// After the per-site scriptlet script had its chance to run (it sets the flag).
setTimeout(function(){var ran=window['%RAN%']===1;try{delete window['%RAN%'];}catch(x){}send({t:'hello',ran:ran});},0);
})();
""".trimIndent()
    }
}
