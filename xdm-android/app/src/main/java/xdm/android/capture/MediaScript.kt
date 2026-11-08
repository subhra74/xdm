// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.capture

import android.annotation.SuppressLint
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import xdm.capture.CaptureConfig
import xdm.capture.MediaFilter
import java.util.Locale

/**
 * The document-start script that shows media capture what native hooks can't: the response
 * headers of the page's `fetch` and XHR loads (how MSE players load manifests and segments), the
 * text of HLS/DASH manifests up to 2 MB, and the file each `<video>`/`<audio>` element plays.
 *
 * It only watches: `fetch` returns the page's own promise, XHRs are read on `loadend`, and only
 * manifest bodies are copied (`clone()` for fetch). It runs in every frame, since players often sit
 * in an iframe, and reports over its own message channel. A page can only send it reports, which at
 * most add an entry to the video list.
 */
internal object MediaScript {
    private const val BRIDGE = "xdmMedia"

    val supported: Boolean by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }

    /**
     * Installs the script in [webView]; [onMessage] gets each report on the main thread. The
     * script reports what the extension would post to `/media` ([MediaFilter], with [config]'s
     * lists); the app checks each report again with the same rule.
     */
    @SuppressLint("RequiresFeature")
    fun install(webView: WebView, config: CaptureConfig, onMessage: (JSONObject) -> Unit) {
        if (!supported) return
        WebViewCompat.addWebMessageListener(webView, BRIDGE, setOf("*")) { _, message, _, _, _ ->
            val data = try {
                JSONObject(message.data ?: return@addWebMessageListener)
            } catch (e: JSONException) {
                return@addWebMessageListener
            }
            onMessage(data)
        }
        // Subtitle files are read like manifests (sent with their text), so they are not fetched again.
        val subExts = if (config.detectSubtitles) MediaFilter.SUBTITLE_EXTENSIONS.map { "." + it } else emptyList()
        val subTypes = if (config.detectSubtitles) MediaFilter.SUBTITLE_TYPES else emptyList()
        val lists = JSONObject()
            .put("exts", JSONArray(config.videoExtensions.map { "." + it.uppercase(Locale.ROOT) } + subExts))
            .put("types", JSONArray(MediaFilter.MEDIA_TYPES + subTypes))
            .put("subExts", JSONArray(subExts))
            .put("subTypes", JSONArray(subTypes))
            .put("blocked", JSONArray(config.blockedHosts))
        WebViewCompat.addDocumentStartJavaScript(webView, SCRIPT.replace("%LISTS%", lists.toString()), setOf("*"))
    }

    /** Longest manifest body the script sends; a bigger one is fetched by the capture module. */
    const val MAX_BODY_CHARS = 2 * 1024 * 1024

    private val SCRIPT = """
(function(){
if(window.__xdmMedia)return;window.__xdmMedia=1;
var b=window.$BRIDGE;if(!b)return;
var MAX_BODY=$MAX_BODY_CHARS,MAX_REPORTS=300,sent=0,seen={},seenEl={};
var L=%LISTS%,MANIFEST=/mpegurl|dash\+xml/i,MANIFEST_URL=/\.(m3u8|mpd)(\?|#|$)/i;
function send(o){if(sent>=MAX_REPORTS)return;sent++;try{b.postMessage(JSON.stringify(o));}catch(e){}}
function hide(f,name){try{Object.defineProperty(f,'toString',{value:function(){return 'function '+name+'() { [native code] }';}});}catch(e){}}
function web(u){return typeof u==='string'&&/^https?:/i.test(u);}
// The extension's rule for what goes to /media (MediaFilter): a 2xx, not from a blocked host,
// with a media extension on the path or a media Content-Type. 2: a manifest or a subtitle file,
// whose text is sent along; 1: other media; 0: not media.
function kind(type,url,status){
 if(status<200||status>=300)return 0;
 var u;try{u=new URL(url);}catch(e){return 0;}
 for(var i=0;i<L.blocked.length;i++)if(u.host.indexOf(L.blocked[i])>=0)return 0;
 var path=u.pathname.toUpperCase(),t=(type||'').toLowerCase(),media=false;
 for(i=0;i<L.exts.length&&!media;i++)media=path.slice(-L.exts[i].length)===L.exts[i];
 for(i=0;i<L.types.length&&!media;i++)media=t.indexOf(L.types[i])>=0;
 if(!media)return 0;
 if(MANIFEST.test(t)||MANIFEST_URL.test(url))return 2;
 for(i=0;i<L.subExts.length;i++)if(path.slice(-L.subExts[i].length)===L.subExts[i])return 2;
 for(i=0;i<L.subTypes.length;i++)if(t.indexOf(L.subTypes[i])>=0)return 2;
 return 1;
}
function report(url,status,h,via,body){
 if(seen[url])return;seen[url]=1;
 send({t:'res',u:url,s:status,ct:h.ct,cl:h.cl,cr:h.cr,via:via,body:body});
}
function fromFetch(r){
 var url=r.url;if(!web(url)||!r.status)return;
 var h=r.headers,ct=h.get('content-type'),k=kind(ct,url,r.status);if(!k)return;
 var hd={ct:ct,cl:h.get('content-length'),cr:h.get('content-range')};
 if(k===2&&!(+hd.cl>MAX_BODY)){
  // Cloned before the page reads it: this handler was attached first.
  r.clone().text().then(function(t){report(url,r.status,hd,'fetch',t.length<=MAX_BODY?t:null);},function(){report(url,r.status,hd,'fetch',null);});
  return;
 }
 report(url,r.status,hd,'fetch',null);
}
var of=window.fetch;
if(of){
 var wf=function(){
  var p=of.apply(this,arguments);
  try{p.then(function(r){try{fromFetch(r);}catch(e){}},function(){});}catch(e){}
  return p;
 };
 hide(wf,'fetch');window.fetch=wf;
}
var XP=window.XMLHttpRequest&&XMLHttpRequest.prototype;
if(XP){
 var xo=XP.open,xs=XP.send;
 var wo=function(m,u){try{this.__xdmU=new URL(u,location.href).href;}catch(e){}return xo.apply(this,arguments);};
 var ws=function(){
  var x=this;
  try{x.addEventListener('loadend',function(){try{fromXhr(x);}catch(e){}});}catch(e){}
  return xs.apply(this,arguments);
 };
 hide(wo,'open');hide(ws,'send');XP.open=wo;XP.send=ws;
}
// Read from the header list, which only holds what the page may see: asking for a hidden
// header (Content-Range on most cross-origin responses) makes Chromium log an error.
function xhrHeaders(x){
 var h={},lines=(x.getAllResponseHeaders()||'').split('\r\n');
 for(var i=0;i<lines.length;i++){var p=lines[i].indexOf(':');if(p>0)h[lines[i].slice(0,p).trim().toLowerCase()]=lines[i].slice(p+1).trim();}
 return {ct:h['content-type']||null,cl:h['content-length']||null,cr:h['content-range']||null};
}
function fromXhr(x){
 var url=x.responseURL||x.__xdmU;if(!web(url)||!x.status)return;
 var hd=xhrHeaders(x),k=kind(hd.ct,url,x.status),body=null;if(!k)return;
 if(k===2){
  try{
   var rt=x.responseType;
   if(rt===''||rt==='text')body=x.responseText;
   else if(rt==='arraybuffer'&&x.response&&x.response.byteLength<=MAX_BODY)body=new TextDecoder().decode(x.response);
  }catch(e){}
  if(body&&body.length>MAX_BODY)body=null;
 }
 report(url,x.status,hd,'xhr',body);
}
// The file a media element plays: its loads never pass through fetch or XHR. Reported at loadstart,
// which fires once currentSrc is set and before the file is requested, so this report comes ahead
// of the native hook's sighting of the same request. Media events don't bubble, so this listens in
// the capture phase.
window.addEventListener('loadstart',function(e){
 var v=e.target,u=v&&v.currentSrc;if(!web(u)||seenEl[u])return;seenEl[u]=1;
 send({t:'el',u:u});
},true);
})();
""".trimIndent()
}
