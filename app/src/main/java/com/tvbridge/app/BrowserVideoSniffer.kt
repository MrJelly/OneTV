package com.tvbridge.app

import java.net.URI
import java.util.Locale

internal class BrowserVideoSniffer {

    enum class SitePolicy {
        NATIVE_FIRST,
        WEB_ONLY
    }

    enum class StreamKind(val priority: Int, val label: String) {
        HLS_MASTER(0, "HLS"),
        HLS(1, "HLS"),
        DASH(2, "DASH"),
        VIDEO_DEST(3, "视频"),
        DIRECT_VIDEO(4, "视频"),
        RANGE_MEDIA(5, "视频")
    }

    private data class SniffedEntry(
        val url: String,
        val kind: StreamKind,
        val headers: Map<String, String>,
        val seenAtMs: Long
    )

    private val entries = LinkedHashMap<String, SniffedEntry>()
    private val subtitleEntries = LinkedHashMap<String, Long>()
    @Volatile var generation: Long = 0L
        private set
    @Volatile var onSniffed: ((url: String, kind: StreamKind, total: Int) -> Unit)? = null

    fun clear() {
        synchronized(entries) {
            generation++
            entries.clear()
            subtitleEntries.clear()
        }
    }

    fun clearForUrlChange(previousUrl: String?, newUrl: String?): Boolean {
        if (previousUrl.isNullOrBlank() || newUrl.isNullOrBlank()) return false
        if (previousUrl == newUrl) return false
        val prevBase = previousUrl.substringBefore('#')
        val nextBase = newUrl.substringBefore('#')
        val prevHash = previousUrl.substringAfter('#', "")
        val nextHash = newUrl.substringAfter('#', "")
        val isHashRouteChange = prevBase == nextBase && (nextHash.startsWith("/") || prevHash.startsWith("/"))
        if (prevBase != nextBase || isHashRouteChange) {
            clear()
            return true
        }
        return false
    }

    fun subtitleUrls(): List<String> = synchronized(entries) { subtitleEntries.entries.sortedByDescending { it.value }.map { it.key } }

    fun mimeHint(url: String): String? {
        val kind = synchronized(entries) { entries[url]?.kind } ?: classify(url) ?: return null
        return when (kind) {
            StreamKind.HLS_MASTER, StreamKind.HLS -> "application/x-mpegURL"
            StreamKind.DASH -> "application/dash+xml"
            else -> null
        }
    }

    fun sitePolicy(pageUrl: String?): SitePolicy {
        val host = hostOf(pageUrl) ?: return SitePolicy.NATIVE_FIRST
        if (WEB_ONLY_HOSTS.any { host == it || host.endsWith(".$it") }) {
            return SitePolicy.WEB_ONLY
        }
        return SitePolicy.NATIVE_FIRST
    }

    fun record(
        url: String,
        requestHeaders: Map<String, String>,
        expectedGeneration: Long,
        nowMs: Long
    ): Boolean {
        val normalized = PlaylistParser.httpUrl(url) ?: return false
        if (isSubtitleUrl(normalized)) {
            if (isAdHost(normalized)) return false
            synchronized(entries) {
                if (expectedGeneration != generation) return false
                subtitleEntries.remove(normalized)
                subtitleEntries[normalized] = nowMs
                while (subtitleEntries.size > MAX_SUBTITLES) subtitleEntries.remove(subtitleEntries.keys.first())
            }
            return true
        }
        val kind = classify(normalized, requestHeaders) ?: return false
        val total: Int
        synchronized(entries) {
            if (expectedGeneration != generation) return false
            entries.remove(normalized)
            entries[normalized] = SniffedEntry(
                url = normalized,
                kind = kind,
                headers = HashMap(requestHeaders),
                seenAtMs = nowMs
            )
            while (entries.size > MAX_ENTRIES) {
                entries.remove(entries.keys.first())
            }
            total = entries.size
        }
        onSniffed?.invoke(normalized, kind, total)
        return true
    }

    fun classify(url: String, requestHeaders: Map<String, String> = emptyMap()): StreamKind? {
        if (PlaylistParser.httpUrl(url) == null) return null
        if (isAdHost(url)) return null

        val path = url.substringBefore('?').substringBefore('#')
        val lowerPath = path.lowercase(Locale.ROOT)
        if (STATIC_ASSET_SUFFIX.containsMatchIn(lowerPath)) return null
        if (SEGMENT_SUFFIX.containsMatchIn(lowerPath)) return null

        val lowerQuery = url.substringAfter('?', "").substringBefore('#').lowercase(Locale.ROOT)

        if (lowerPath.endsWith(".m3u8") || EMBEDDED_HLS_PATH.containsMatchIn(lowerPath) || HLS_QUERY_HINT.containsMatchIn(lowerQuery)) {
            return if (isMasterManifest(lowerPath)) StreamKind.HLS_MASTER else StreamKind.HLS
        }
        if (lowerPath.endsWith(".mpd") || EMBEDDED_DASH_PATH.containsMatchIn(lowerPath) || DASH_QUERY_HINT.containsMatchIn(lowerQuery)) {
            return StreamKind.DASH
        }

        if (DIRECT_MEDIA_SUFFIX.containsMatchIn(lowerPath)) {
            if (isSegmentLike(lowerPath)) return null
            return StreamKind.DIRECT_VIDEO
        }

        val secFetchDest = headerIgnoreCase(requestHeaders, "Sec-Fetch-Dest")?.lowercase(Locale.ROOT)
        val accept = headerIgnoreCase(requestHeaders, "Accept")?.lowercase(Locale.ROOT).orEmpty()
        if (secFetchDest == "video") {
            if (isSegmentLike(lowerPath)) return null
            return StreamKind.VIDEO_DEST
        }
        if (accept.contains("application/vnd.apple.mpegurl") || accept.contains("application/x-mpegurl")) {
            return StreamKind.HLS
        }
        if (accept.contains("application/dash+xml")) {
            return StreamKind.DASH
        }
        if (VIDEO_QUERY_HINT.containsMatchIn(lowerQuery)) {
            if (isSegmentLike(lowerPath)) return null
            return StreamKind.DIRECT_VIDEO
        }
        if (accept.startsWith("video/") && !isSegmentLike(lowerPath)) {
            return StreamKind.VIDEO_DEST
        }

        val range = headerIgnoreCase(requestHeaders, "Range")?.lowercase(Locale.ROOT)
        if (secFetchDest == null && range != null && range.startsWith("bytes=")) {
            val nonVideoAccept = accept.startsWith("image/") || accept.startsWith("text/") ||
                accept.startsWith("font/") || accept.contains("application/json") || accept.contains("javascript")
            if (!nonVideoAccept && !isSegmentLike(lowerPath)) {
                return StreamKind.RANGE_MEDIA
            }
        }

        return null
    }

    fun mergeCandidates(
        domActiveUrl: String?,
        domFallbackUrl: String?,
        jsUrls: List<String>,
        nowMs: Long
    ): List<String> {
        val sniffed = synchronized(entries) {
            val cutoff = nowMs - ENTRY_TTL_MS
            entries.values
                .filter { it.seenAtMs >= cutoff }
                .sortedWith(
                    compareBy<SniffedEntry> { it.kind.priority }
                        .thenByDescending { it.seenAtMs }
                )
                .map { it.url }
        }

        val ordered = LinkedHashSet<String>()

        fun tryAdd(raw: String?) {
            val clean = raw?.let(PlaylistParser::httpUrl) ?: return
            val path = clean.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            if (SEGMENT_SUFFIX.containsMatchIn(path)) return
            if (isAdHost(clean)) return
            ordered.add(clean)
        }

        tryAdd(domActiveUrl)

        for (url in sniffed) tryAdd(url)

        val jsClassified = jsUrls
            .mapNotNull { raw ->
                val clean = PlaylistParser.httpUrl(raw) ?: return@mapNotNull null
                val kind = classify(clean) ?: StreamKind.VIDEO_DEST
                clean to kind
            }
            .sortedBy { it.second.priority }
        for ((url, _) in jsClassified) tryAdd(url)

        tryAdd(domFallbackUrl)

        return ordered.take(MAX_CANDIDATES)
    }

    fun playbackHeaders(url: String, pageUrl: String?, includeCookies: Boolean = true): Map<String, String> {
        val sniffed = synchronized(entries) { entries[url]?.headers ?: emptyMap() }
        val referer = headerIgnoreCase(sniffed, "Referer") ?: pageUrl?.takeIf { it.isNotBlank() }
        val origin = headerIgnoreCase(sniffed, "Origin")
            ?: referer?.let(::originOf)?.takeIf { it != originOf(url) }
        val result = LinkedHashMap<String, String>()
        if (referer != null) result["Referer"] = referer
        if (origin != null) result["Origin"] = origin
        if (!includeCookies) return result
        val cookie = runCatching { android.webkit.CookieManager.getInstance().getCookie(url) }.getOrNull()
            ?: pageUrl?.let { runCatching { android.webkit.CookieManager.getInstance().getCookie(it) }.getOrNull() }
        if (!cookie.isNullOrBlank()) result["Cookie"] = cookie
        return result
    }

    fun sourceLabel(url: String, index: Int): String {
        val kind = synchronized(entries) { entries[url]?.kind } ?: classify(url)
        val prefix = kind?.label ?: "视频"
        return "$prefix ${index + 1}"
    }

    fun isAdHost(url: String): Boolean {
        val host = hostOf(url) ?: return false
        return AD_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    private fun isSubtitleUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return path.endsWith(".vtt") || path.endsWith(".srt")
    }

    fun isSegmentLike(lowerPath: String): Boolean {
        val name = lowerPath.substringAfterLast('/').substringBeforeLast('.')
        if (name.isEmpty()) return false
        if (name.all { it.isDigit() }) return !DIRECT_MEDIA_SUFFIX.containsMatchIn(lowerPath) ||
            (name.length>1&&name.startsWith("0")&&lowerPath.split('/').any{it in setOf("dash","segments","chunks")})
        val words = name.split(SEGMENT_SPLIT).filter { it.isNotEmpty() }
        if (words.any { it in SEGMENT_WORDS || SEGMENT_PREFIX.matches(it) }) return true
        val last = words.lastOrNull() ?: return false
        return words.size > 1 && last.length > 1 && last.startsWith("0") && last.all { it.isDigit() }
    }

    private fun isMasterManifest(lowerPath: String): Boolean {
        val file = lowerPath.substringAfterLast('/')
        return file.contains("master") || file.contains("playlist") || file.contains("index")
    }

    private fun headerIgnoreCase(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.ifEmpty { null }

    private fun hostOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching { URI(url.trim()).host?.lowercase(Locale.ROOT) }.getOrNull()
    }

    private fun originOf(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
        return "$scheme://$host$port"
    }

    companion object {
        private const val MAX_ENTRIES = 32
        private const val MAX_CANDIDATES = 6
        private const val MAX_SUBTITLES = 4
        private const val ENTRY_TTL_MS = 120_000L

        private val WEB_ONLY_HOSTS = setOf("pan.quark.cn", "yangshipin.cn")

        private val AD_HOSTS = setOf(
            "doubleclick.net", "googlesyndication.com", "google-analytics.com",
            "googletagmanager.com", "googleadservices.com", "adservice.google.com",
            "imasdk.googleapis.com", "amazon-adsystem.com", "adnxs.com",
            "scorecardresearch.com", "cpro.baidu.com", "pos.baidu.com",
            "eclick.baidu.com", "hm.baidu.com", "tanx.com", "mmstat.com",
            "pstatp.com", "snssdk.com"
        )

        private val DIRECT_MEDIA_SUFFIX = Regex("\\.(mp4|webm|mov|m4v|mkv|flv)$")
        private val EMBEDDED_HLS_PATH = Regex("\\.m3u8(?:/|$)|/m3u8(?:/|$)")
        private val EMBEDDED_DASH_PATH = Regex("\\.mpd(?:/|$)")
        private val SEGMENT_SUFFIX = Regex("\\.(ts|m4s|cmfv|cmfa|vtt|srt|ass)$")
        private val STATIC_ASSET_SUFFIX = Regex(
            "\\.(js|mjs|css|png|jpg|jpeg|gif|webp|svg|ico|woff|woff2|ttf|otf|eot|html|htm|xml|json|txt|map)$"
        )
        private val HLS_QUERY_HINT = Regex("(?:^|&)(?:mime|type|format|ext)=[^&]*(?:m3u8|mpegurl)")
        private val DASH_QUERY_HINT = Regex("(?:^|&)(?:mime|type|format|ext)=[^&]*(?:mpd|dash)")
        private val VIDEO_QUERY_HINT = Regex("(?:^|&)(?:mime|response-content-type|content-type)=video(?:/|%2f)|(?:^|&)(?:format|ext)=(?:mp4|webm|mkv|flv)(?:&|$)")

        private val SEGMENT_WORDS = setOf("init", "dashinit", "seg", "segment", "chunk", "frag", "fragment")
        private val SEGMENT_PREFIX = Regex("^(init|seg|segment|chunk|frag|fragment)\\d+$")
        private val SEGMENT_SPLIT = Regex("[^a-z0-9]+")

        const val RESET_SNIFF_JS = """
            (function(){
              function clearWin(win,depth){
                if(!win||depth>3)return;
                try{if(Array.isArray(win.__oneSniffed))win.__oneSniffed=[];}catch(e){}
                var frames=null;
                try{frames=win.frames;}catch(e){}
                if(!frames)return;
                for(var i=0;i<frames.length;i++){
                  try{clearWin(frames[i],depth+1);}catch(e){}
                }
              }
              clearWin(window,0);
            })();
        """

        const val INJECT_SNIFF_JS = """
            (function(){
              if(window.__oneSniffHooked)return;
              window.__oneSniffHooked=true;
              window.__oneSniffed=[];
              var mediaRe=/\.(m3u8|mpd|mp4|webm|flv|mkv|m4v)(?:[/?#]|$)/i;
              var ctRe=/(mpegurl|dash\+xml|^video\/)/i;
              function pushUrl(u){
                if(typeof u!=='string')return;
                try{u=new URL(u,location.href).href;}catch(e){try{var a=document.createElement('a');a.href=u;u=a.href;}catch(e2){return;}}
                if(!/^https?:\/\//i.test(u))return;
                var list=window.__oneSniffed;
                var idx=list.indexOf(u);
                if(idx>=0)list.splice(idx,1);
                list.push(u);
                if(list.length>24)list.shift();
              }
              function record(u){
                if(typeof u==='string'&&mediaRe.test(u))pushUrl(u);
              }
              if(window.XMLHttpRequest&&XMLHttpRequest.prototype){
                var origOpen=XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open=function(method,url){
                  try{this.__oneUrl=url;record(url);}catch(e){}
                  return origOpen.apply(this,arguments);
                };
                var origSend=XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.send=function(){
                  try{
                    if(!this.__oneListen){
                      this.__oneListen=true;
                      this.addEventListener('readystatechange',function(){
                      if(this.readyState===2){
                        try{
                          var ct=this.getResponseHeader('content-type')||'';
                          if(ctRe.test(ct))pushUrl(this.responseURL||this.__oneUrl);
                        }catch(e){}
                      }
                      });
                    }
                  }catch(e){}
                  return origSend.apply(this,arguments);
                };
              }
              if(typeof window.fetch==='function'){
                var origFetch=window.fetch;
                window.fetch=function(input){
                  var reqUrl=typeof input==='string'?input:(input&&input.url);
                  try{record(reqUrl);}catch(e){}
                  var p=origFetch.apply(this,arguments);
                  try{
                    if(p&&p.then){
                      p.then(function(res){
                        try{
                          var ct=res&&res.headers&&res.headers.get('content-type')||'';
                          if(ctRe.test(ct))pushUrl((res&&res.url)||reqUrl);
                        }catch(e){}
                      },function(){});
                    }
                  }catch(e){}
                  return p;
                };
              }
              document.addEventListener('play',function(ev){
                try{
                  var t=ev&&ev.target;
                  if(t&&t.tagName==='VIDEO'){
                    var u=t.currentSrc||t.src||'';
                    if(/^https?:\/\//i.test(u))pushUrl(u);
                  }
                }catch(e){}
              },true);
            })();
        """

        const val DOM_DETECT_JS = """
            (function(){
              var activeUrl='',activeArea=-1,fallbackUrl='',fallbackArea=-1,hasBlob=false,playingLarge=false,jsUrls=[],chosen=null,rank=-1;
              function pushJs(arr){
                if(!arr||!arr.length)return;
                for(var i=0;i<arr.length;i++){
                  if(typeof arr[i]==='string'&&jsUrls.indexOf(arr[i])<0)jsUrls.push(arr[i]);
                }
              }
              function videoSrc(v){
                var u=v.currentSrc||v.src||'';
                if(!u){
                  var s=v.querySelector('source[src]');
                  if(s)u=s.src||'';
                }
                return u;
              }
              function scan(doc,win,depth){
                if(!doc||depth>3)return;
                try{if(win&&win.__oneSniffed)pushJs(win.__oneSniffed);}catch(e){}
                var videos=doc.querySelectorAll('video');
                for(var i=0;i<videos.length;i++){
                  var v=videos[i];
                  var rect=v.getBoundingClientRect?v.getBoundingClientRect():{width:0,height:0};
                  var area=(rect.width||0)*(rect.height||0);
                  var isPlaying=!v.paused&&!v.ended&&v.readyState>=2;
                  if(isPlaying&&(rect.width>=200||v.videoWidth>=320))playingLarge=true;
                  var score=area+(isPlaying?1e12:0);
                  if(score>=rank){chosen=v;rank=score;}
                  var u=videoSrc(v);
                  if(/^blob:/i.test(u)){hasBlob=true;continue;}
                  if(/^https?:\/\//i.test(u)){
                    if(isPlaying){
                      if(area>=activeArea){activeUrl=u;activeArea=area;}
                    }else if(area>=fallbackArea){
                      fallbackUrl=u;fallbackArea=area;
                    }
                  }
                }
                var frames=doc.querySelectorAll('iframe');
                for(var j=0;j<frames.length;j++){
                  try{scan(frames[j].contentDocument,frames[j].contentWindow,depth+1);}catch(e){}
                }
              }
              scan(document,window,0);
              return JSON.stringify({positionMs:chosen&&isFinite(chosen.duration)?Math.round(chosen.currentTime*1000):0,rate:chosen?chosen.playbackRate:1,activeUrl:activeUrl,fallbackUrl:fallbackUrl,jsUrls:jsUrls,hasBlob:hasBlob,playingLarge:playingLarge});
            })();
        """
    }
}
