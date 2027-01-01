package com.tvbridge.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

data class LiveChannel(val id:String,val name:String,val group:String,val streams:List<String>,val guideId:String?=null) {
    fun json()=JSONObject().put("id",id).put("name",name).put("group",group).put("streams",JSONArray(streams))
}

object PlaylistParser {
    const val MAX_BYTES=20*1024*1024
    const val MAX_CHANNELS=20000
    private val streamDecoration=Regex("\\$(?:[0-9]{3,4}[x×*][0-9]{3,4}|超清|高清|标清|蓝光|4K|1080P|720P).*$",RegexOption.IGNORE_CASE)
    private val noticeGroup=Regex("更新时间|更新日期|^(说明|公告)$")
    private val plsEntry=Regex("^(File|Title)(\\d+)=(.*)$",RegexOption.IGNORE_CASE)
    private val infComma=Regex(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)")
    private val groupTitle=Regex("group-title=\"([^\"]*)\"")
    private val tvgId=Regex("tvg-id=\"([^\"]*)\"")
    private val qualitySuffix=Regex("@(SD|HD|FHD|UHD|4K)$",RegexOption.IGNORE_CASE)
    private val routeSeparator=Regex("#(?=(?:https?|rtsp|udp)://)",RegexOption.IGNORE_CASE)
    private val numericId=Regex("\\d+")
    private val udpAtPrefix=Regex("(?i)^udp://@")
    private val githubBlobPath=Regex("^/[^/]+/[^/]+/blob/")
    private val xspfPlaylistTag=Regex("<(?:\\w+:)?playlist\\b")
    private val xmlEntityDecl=Regex("<!DOCTYPE|<!ENTITY",RegexOption.IGNORE_CASE)
    internal fun fitsUtf8Limit(value:String,limit:Int):Boolean{
        var bytes=0;var i=0
        while(i<value.length){
            val c=value[i++]
            bytes+=when{
                c.code<0x80->1
                c.code<0x800->2
                c.isHighSurrogate()&&i<value.length&&value[i].isLowSurrogate()->{i++;4}
                c.isSurrogate()->1
                else->3
            }
            if(bytes>limit)return false
        }
        return true
    }
    fun streamUrl(value:String):String?=try {
        val request=StreamRequest.parse(value.trim())
        val uri=URI(request.url)
        val scheme=uri.scheme?.lowercase(Locale.ROOT)
        if(scheme !in listOf("http","https","rtsp","udp") || uri.host.isNullOrEmpty() || (uri.userInfo!=null&&scheme!="rtsp"&&!(scheme=="udp"&&uri.userInfo.isEmpty())) || (scheme=="udp"&&uri.port !in 1..65535)) null else uri.toASCIIString().let{if(scheme=="udp")it.replaceFirst(udpAtPrefix,"udp://")else it}.let{request.copy(url=it).encoded()}
    }catch(_:Exception){null}
    fun httpUrl(value:String):String?=streamUrl(value)?.takeIf{'|' !in it&&URI(it).scheme.lowercase(Locale.ROOT) in listOf("http","https")}
    fun playlistAddress(value:String):String? {
        val url=httpUrl(value)?:return null
        val uri=URI(url)
        return if(uri.host=="github.com" && githubBlobPath.containsMatchIn(uri.path)) "https://raw.githubusercontent.com"+uri.path.replaceFirst("/blob/","/")
        else url
    }
    private val sha256 = object : ThreadLocal<MessageDigest>() {
        override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
    }
    private val hexChars = "0123456789abcdef".toCharArray()
    private fun hex12(bytes: ByteArray): String {
        val n = minOf(12, bytes.size)
        val out = CharArray(n * 2)
        for (i in 0 until n) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0f]
        }
        return String(out)
    }
    fun digest(text:String):String{
        val d=sha256.get()!!;d.reset()
        return hex12(d.digest(text.toByteArray()))
    }
    fun digest(input:java.io.InputStream):String{
        val digest=sha256.get()!!;digest.reset();val bytes=ByteArray(65536)
        while(true){val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)}
        return hex12(digest.digest())
    }
    @JvmStatic fun parse(input:String,scope:String="local",baseUrl:String?=streamUrl(scope)):List<LiveChannel> {
        require(fitsUtf8Limit(input,MAX_BYTES)){"节目单超过 20 MB，请使用精简版订阅。"}
        return PlaylistTextReader.parse(input.reader(),scope,baseUrl)
    }

    internal class LimitExceeded(message:String):IllegalArgumentException(message)

    internal fun routes(value:String):List<String> =
        if('#' in value)routeSeparator.split(value,limit=101).also{checkRouteLimit(it.size)} else listOf(value)

    internal fun checkedRoutes(urls:List<String>)=urls.distinct().also{checkRouteLimit(it.size)}

    private fun checkRouteLimit(size:Int) {
        if(size>100)throw LimitExceeded("每个频道最多 100 条线路，已保留原节目单")
    }

    internal class Channels(private val scope:String,private val baseUrl:String?,private val previous:((String)->LiveChannel?)?){
        private val channels=linkedMapOf<String,LiveChannel>()
        private val names=mutableSetOf<String>()
        private fun syntheticName():String{
            var n=channels.size+1
            while("频道 $n" in names)n++
            return "频道 $n"
        }
        fun add(nameValue:String,groupValue:String,urls:List<String>,keyValue:String=nameValue,guideId:String?=null) {
            val streams=urls.mapNotNull {value->
                val clean=value.trim().replace(streamDecoration,"")
                streamUrl(clean)?:if(baseUrl!=null)try{val request=StreamRequest.parse(clean);streamUrl(request.copy(url=URI(baseUrl).resolve(request.url).toString()).encoded())}catch(_:Exception){null}else null
            }.let(::checkedRoutes)
            if(streams.isEmpty())return
            val group=groupValue.trim().take(60).ifEmpty{"未分组"}
            if(noticeGroup.containsMatchIn(group))return
            val rawName=nameValue.trim().take(160)
            val key=keyValue.trim().ifEmpty{rawName}
            val generated=if(rawName.isEmpty()&&key.isEmpty())syntheticName() else null
            val base=digest("$scope:${key.ifEmpty{generated.orEmpty()}}")
            val owner=channels[base]?:previous?.invoke(base)
            val name=rawName.ifEmpty{owner?.name?:generated?:syntheticName()}
            val sameIdentity=owner!=null&&owner.group==group&&
                (rawName.isEmpty()||owner.name==rawName)
            val id=when{
                owner==null && previous==null -> base
                sameIdentity -> base
                else -> {
                    val alternate=digest("$base\n$group\n$name")
                    if(owner!=null||previous?.invoke(alternate)!=null)alternate else base
                }
            }
            val previous=channels[id]
            if(previous!=null){
                if(streams.any{it !in previous.streams})channels[id]=previous.copy(streams=checkedRoutes(previous.streams+streams))
            }
            else {
                if(channels.size>=MAX_CHANNELS)throw LimitExceeded("最多 $MAX_CHANNELS 个频道，已保留原节目单")
                channels[id]=LiveChannel(id,name,group,streams,guideId?.takeIf{name.startsWith("CCTV",true)||name.endsWith("卫视")})
                names.add(name)
            }
        }
        fun result()=channels.values.toList()
        private var name=""
        private var group=""
        private var key=""
        private var guideId:String?=null
        private val headers=linkedMapOf<String,String>()
        var inEntry=false
            private set
        fun entry(line:String){
            inEntry=true
            headers.clear()
            val comma=infComma.find(line)?.range?.first
                ?: line.lastIndexOf(',').takeIf{it>=0}
            name=if(comma!=null)line.substring(comma+1).trim() else ""
            group=groupTitle.find(line)?.groupValues?.get(1)?:"未分组"
            val rawId=tvgId.find(line)?.groupValues?.get(1)
            guideId=rawId?.replace(qualitySuffix,"")?.trim()?.takeIf{it.isNotEmpty()&&it.length<=128&&!it.matches(numericId)}
            key=(rawId?:name).replace(qualitySuffix,"")
            if(key.matches(numericId))key=name
            if(name.isBlank()&&key.isBlank())name=syntheticName()
        }
        fun endEntry(){
            inEntry=false
            headers.clear()
        }
        fun option(line:String){
            val option=line.substringAfter(':').substringBefore('=').lowercase(Locale.ROOT)
            val header=when(option){"http-user-agent"->"User-Agent";"http-referrer","http-referer"->"Referer";"http-origin"->"Origin";else->null}
            if(header!=null)headers[header]=line.substringAfter('=',"")
        }
        fun route(line:String){
            val clean=line.trim('"')
            val urls=routes(clean)
            add(name,group,if(headers.isEmpty())urls else urls.map{url->
                runCatching{
                    val request=StreamRequest.parse(url)
                    request.copy(headers=headers+request.headers).encoded()
                }.getOrDefault(url)
            },key,guideId)
        }
    }

    internal fun structured(text:String,result:Channels){
        when {
            text.startsWith("{")||text.startsWith("[")&&!text.startsWith("[playlist]",true)->{
                val list=if(text.startsWith("["))JSONArray(text) else JSONObject(text).optJSONArray("channels")?:error("JSON 需要 channels 数组")
                for(i in 0 until list.length()){
                    val item=list.optJSONObject(i)?:continue
                    val streams=item.optJSONArray("streams")?.let{a->(0 until a.length()).map{a.optString(it)}}?:listOf(item.optString("url",item.optString("location")))
                    result.add(item.optString("name",item.optString("title")),item.optString("group"),streams)
                }
            }
            text.startsWith("<")->{
                require(!xmlEntityDecl.containsMatchIn(text)){"不支持含外部实体的 XML 节目单"}
                require(xspfPlaylistTag.containsMatchIn(text)){"不支持的 XML 节目单"}
                val factory=DocumentBuilderFactory.newInstance().apply {isNamespaceAware=true;isExpandEntityReferences=false}
                val doc=factory.newDocumentBuilder().parse(text.byteInputStream())
                val tracks=doc.getElementsByTagNameNS("*","track")
                for(i in 0 until tracks.length){
                    val track=tracks.item(i) as org.w3c.dom.Element
                    val locations=track.getElementsByTagNameNS("*","location")
                    result.add(track.getElementsByTagNameNS("*","title").item(0)?.textContent?:"","未分组",(0 until locations.length).map{locations.item(it).textContent})
                }
            }
            text.startsWith("[playlist]",true)->{
                val entries=linkedMapOf<String,Pair<String,MutableList<String>>>()
                text.lineSequence().forEach{line->val m=plsEntry.find(line.trim());if(m!=null){val key=m.groupValues[2];val entry=entries.getOrPut(key){"" to mutableListOf()};if(m.groupValues[1].equals("File",true))entry.second.add(m.groupValues[3].trim())else entries[key]=m.groupValues[3].trim() to entry.second}}
                entries.values.forEach{result.add(it.first,"未分组",it.second)}
            }
        }
    }
}
