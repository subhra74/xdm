// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.browser

import android.annotation.SuppressLint
import android.os.SystemClock
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** What the user's last tap landed on, read by the page script before the page's own handlers. */
class TapInfo(val href: String, val sponsored: Boolean, val time: Long)

/**
 * A script that runs at document start in every frame, before the page's scripts:
 *
 * - records what each tap lands on (the link and whether it is marked `rel="sponsored"`) at
 *   `pointerdown`, before page handlers can swap the link, so [PopupGuard] can tell a popup
 *   that isn't what was tapped;
 * - wraps `window.open`: calls matching a `nowoif` filter rule open nothing and get a decoy
 *   window back, so the ad script doesn't fall back to a redirect.
 *
 * It talks over an origin-restricted message channel; pages can only send it reports, which
 * add caution (a sponsored tap, a dropped popup) and never open anything.
 */
internal class PageScript(private val manager: TabManager) {
    private val supported: Boolean by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }

    @SuppressLint("RequiresFeature")
    fun install(webView: WebView, tab: BrowserTab) {
        if (!supported) return
        WebViewCompat.addWebMessageListener(webView, BRIDGE, setOf("*")) { _, message, sourceOrigin, _, reply ->
            val data = try {
                JSONObject(message.data ?: return@addWebMessageListener)
            } catch (e: JSONException) {
                return@addWebMessageListener
            }
            when (data.optString("t")) {
                "hello" -> {
                    val host = sourceOrigin.host ?: return@addWebMessageListener
                    val rules = manager.adBlocker?.windowOpenRules(tab.pageUrl.ifEmpty { sourceOrigin.toString() }, host).orEmpty()
                    if (rules.isNotEmpty()) {
                        val array = JSONArray()
                        rules.forEach { array.put(JSONArray(it)) }
                        reply.postMessage(JSONObject().put("t", "rules").put("nowoif", array).toString())
                    }
                }
                "tap" -> tab.lastTap = TapInfo(data.optString("href"), data.optBoolean("sponsored"), SystemClock.elapsedRealtime())
                "nowoif" -> {
                    tab.blocked.incrementAndGet()
                    manager.notifyTabUpdated(tab)
                }
            }
        }
        WebViewCompat.addDocumentStartJavaScript(webView, SCRIPT, setOf("*"))
    }

    private companion object {
        const val BRIDGE = "xdmPage"

        val SCRIPT = """
(function(){
if(window.__xdmPage)return;window.__xdmPage=1;
var b=window.$BRIDGE;if(!b)return;
var rules=null,open=window.open;
function send(o){try{b.postMessage(JSON.stringify(o));}catch(e){}}
window.addEventListener('pointerdown',function(e){
 if(!e.isTrusted)return;
 var a=null;try{a=e.target&&e.target.closest?e.target.closest('a[href]'):null;}catch(x){}
 send({t:'tap',href:a?a.href:'',sponsored:!!(a&&/(^|\s)sponsored(\s|$)/i.test(a.rel||''))});
},true);
function hit(rule,url){
 var p=rule[0]||'',neg=false,m;
 if(p.charAt(0)==='!'){neg=true;p=p.slice(1);}
 if(p===''){m=true;}
 else if(p.length>2&&p.charAt(0)==='/'&&p.lastIndexOf('/')>0){var l=p.lastIndexOf('/');try{m=new RegExp(p.slice(1,l),p.slice(l+1)).test(url);}catch(e){m=false;}}
 else{m=url.indexOf(p)>=0;}
 return neg?!m:m;
}
function decoy(){var w={closed:false,opener:window,name:'',location:{href:'about:blank'},
 close:function(){w.closed=true;},focus:function(){},blur:function(){},postMessage:function(){}};return w;}
var wrapped=function(url){
 var u='';try{u=url==null?'':String(url);u=u?new URL(u,location.href).href:'';}catch(e){}
 if(rules){for(var i=0;i<rules.length;i++){if(hit(rules[i],u)){send({t:'nowoif',url:u});return decoy();}}}
 return open.apply(this,arguments);
};
try{Object.defineProperty(wrapped,'toString',{value:function(){return 'function open() { [native code] }';}});}catch(e){}
window.open=wrapped;
b.onmessage=function(e){try{var d=JSON.parse(e.data);if(d.t==='rules')rules=d.nowoif;}catch(x){}};
send({t:'hello'});
})();
""".trimIndent()
    }
}
