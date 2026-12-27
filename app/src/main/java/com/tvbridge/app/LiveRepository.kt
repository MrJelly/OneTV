package com.tvbridge.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch

class LiveRepository(private val context:Context) {
    companion object {
        const val MAX_FAVORITES = 1000
        private val legacyChannelId = Regex("^yangshipin-([0-9]{6,12})$")
    }
    data class Source(val url:String,val name:String,val channels:List<LiveChannel>,@Volatile var updated:Long){
        private val stations=HashMap<String,LiveChannel?>()
        init{
            for(channel in channels){
                val key=station(channel)?:continue
                stations[key]=if(stations.containsKey(key))null else channel
            }
        }
        internal fun withBackups(channel:LiveChannel,sources:List<Source>):LiveChannel{
            val key=station(channel)?:return channel
            if(stations[key]?.id!=channel.id)return channel
            var lines:MutableList<String>?=null
            for(other in sources){
                if(other.url==url)continue
                val match=other.stations[key]?:continue
                if(channel.guideId!=null&&match.guideId!=null&&!channel.guideId.equals(match.guideId,true))continue
                for(stream in match.streams){
                    if(!stream.startsWith("http://",true)&&!stream.startsWith("https://",true))continue
                    val existing=lines?:channel.streams
                    if(existing.size>=channel.streams.size+6)break
                    if(stream in existing)continue
                    if(lines==null)lines=channel.streams.toMutableList()
                    lines.add(stream)
                }
            }
            return if(lines==null)channel else channel.copy(streams=lines)
        }
        private companion object{
            val satellite=Regex("(?:北京|天津|河北|山西|内蒙古|辽宁|吉林|黑龙江|东方|江苏|浙江|安徽|东南|江西|山东|河南|湖北|湖南|广东|广西|海南|重庆|四川|贵州|云南|西藏|陕西|甘肃|青海|宁夏|新疆)卫视")
            val cctv=Regex("CCTV[- ]?([1-9]|1[0-7]|5[+＋])",RegexOption.IGNORE_CASE)
            val otherContent=Regex("回看|回放|轮播|点播|延时|广播|电台|境外|海外|港澳台|测试")
            fun station(channel:LiveChannel):String?{
                val name=channel.name
                val key=when{
                    name.endsWith("卫视")&&satellite.matches(name)->name
                    name.startsWith("CCTV",true)->cctv.matchEntire(name)?.groupValues?.get(1)?.replace('＋','+')
                    else->null
                }?:return null
                return key.takeUnless{otherContent.containsMatchIn(channel.group)}
            }
        }
    }
    private val file=AtomicFile(java.io.File(context.filesDir,"live-sources.json"))
    private var damaged=false
    private val loaded=CountDownLatch(1)
    @Volatile private var persistSeq=0L
    private val storeWriteLock=Any()
    private var saveQueued=false
    private val prefsMigrationLock = Any()
    private val playback:SharedPreferences? get()=openPrefs("live-resume")
    private fun openPrefs(name:String):SharedPreferences? {
        if (Build.VERSION.SDK_INT < 24) return runCatching { context.getSharedPreferences(name,Context.MODE_PRIVATE) }.getOrNull()
        val normal = runCatching { context.applicationContext.getSharedPreferences(name,Context.MODE_PRIVATE) }.getOrNull()
        val device = runCatching { context.createDeviceProtectedStorageContext().getSharedPreferences(name,Context.MODE_PRIVATE) }.getOrNull()
        if (!DesktopTakeover.unlocked(context) || normal == null) return device ?: normal
        if (device != null && device.all.isNotEmpty()) synchronized(prefsMigrationLock) {
            val entries = device.all
            if (entries.isNotEmpty()) {
                val edit = normal.edit()
                if (name == "live-resume") {
                    val time = device.getLong("time",0)
                    if (time > normal.getLong("time",0)) edit.putLong("time",time).putString("channel",device.getString("channel",""))
                } else {
                    entries.forEach { (key,value) -> if (value is String && !normal.contains(key)) edit.putString(key,value) }
                }
                if (edit.commit()) device.edit().clear().apply()
            }
        }
        return normal
    }
    private val sources=mutableListOf<Source>()
    private class ChannelRef(val source:Source,val channel:LiveChannel,val order:Int)
    private var channelIndex:Map<String,ChannelRef> = emptyMap()
    private fun rebuildChannelIndex(){
        val index=HashMap<String,ChannelRef>()
        var order=0
        for(source in sources){
            for(channel in source.channels){
                if(channel.id !in index)index[channel.id]=ChannelRef(source,channel,order)
                order++
            }
        }
        channelIndex=index
    }
    private val favorites=mutableSetOf<String>()
    @Volatile private var favoritesSnapshot: Set<String> = emptySet()
    private var active="local"
    private var lastChannel=""
    private var lastPlayedAt=0L
    @Volatile var lastMessage="可使用手机添加订阅或导入节目单"
        private set

    init {
        AppThreads.onPersist {
            try {
                loadFromDisk()
            } catch (t: Throwable) {
                Log.w("LiveRepository", "异步加载 live-sources.json 失败", t)
            } finally {
                loaded.countDown()
            }
        }
    }

    private fun awaitLoaded() {
        if (loaded.count == 0L) return
        try {
            loaded.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
    val isLoaded:Boolean get()=loaded.count==0L
    fun whenLoaded(done:()->Unit){AppThreads.onPersist{AppThreads.main.post{done()}}}

    private fun loadFromDisk() {
        java.io.File(context.filesDir,"live-sources.good.json").delete()
        java.io.File(context.filesDir,"live-sources.good.json.bak").delete()
        try {
            readStore(file)
        } catch(e:Exception) {
            damaged=file.baseFile.exists()
            if(damaged){
                Log.w("LiveRepository","直播源文件损坏",e)
                lastMessage="直播源文件损坏，已保留原文件"
            }
        }
    }

    private fun readStore(store:AtomicFile) {
        val loadedSources = mutableListOf<Source>()
        val loadedFavorites = mutableSetOf<String>()
        var loadedActive = "local"
        var loadedLastChannel = ""
        var loadedLastPlayedAt = 0L
        var hasSources=false
        val candidates = mutableListOf<Pair<Source, Boolean>>()
        store.openRead().reader(Charsets.UTF_8).buffered().use { input ->
            android.util.JsonReader(input).use { json ->
                json.beginObject()
                while (json.hasNext()) {
                    when (json.nextName()) {
                        "active" -> loadedActive = json.readSavedString() ?: "local"
                        "lastChannel" -> loadedLastChannel = json.readSavedString().orEmpty()
                        "lastPlayedAt" -> loadedLastPlayedAt = json.readSavedString()?.toLongOrNull() ?: 0
                        "favorites" -> json.readSavedArray {
                            val favoriteId = json.readSavedString()
                            if (favoriteId != null && loadedFavorites.size < MAX_FAVORITES) loadedFavorites.add(favoriteId)
                        }
                        "sources" -> {
                            check(!hasSources&&json.peek()==android.util.JsonToken.BEGIN_ARRAY)
                            hasSources=true
                            var count = 0
                            var remainingChannels = 20000
                            json.readSavedArray {
                                if (count++ < 11) {
                                    readSavedSource(json, remainingChannels)?.let { candidate ->
                                        candidates.add(candidate)
                                        if (!candidate.second) remainingChannels -= candidate.first.channels.size
                                    }
                                } else json.skipValue()
                            }
                        }
                        else -> json.skipValue()
                    }
                }
                json.endObject()
                check(hasSources&&json.peek()==android.util.JsonToken.END_DOCUMENT)
            }
        }
        val retire = candidates.any { it.second } && backupBeforeRetiringBuiltIn()
        var remaining = 20000
        for ((source, legacy) in candidates) {
            if (retire && legacy) continue
            val channels = source.channels.take(remaining)
            loadedSources.add(source.copy(channels = channels))
            remaining -= channels.size
        }
        val playedAt = playback?.getLong("time", 0) ?: 0
        val playedId = playback?.getString("channel", "").orEmpty()
        val playedSource = loadedSources.firstOrNull { source -> source.channels.any { it.id == playedId } }
        if (playedAt > loadedLastPlayedAt && playedSource != null) {
            loadedLastPlayedAt = playedAt
            loadedLastChannel = playedId
            loadedActive = playedSource.url
        }
        synchronized(this) {
            sources.clear()
            sources.addAll(loadedSources)
            rebuildChannelIndex()
            favorites.clear()
            loadedFavorites.filterTo(favorites){it in channelIndex}
            favoritesSnapshot = favorites.toHashSet()
            active = loadedActive
            lastChannel = loadedLastChannel
            lastPlayedAt = loadedLastPlayedAt
            snapshotKey = null
        }
    }
    private fun android.util.JsonReader.readSavedString(): String? = when (peek()) {
        android.util.JsonToken.STRING, android.util.JsonToken.NUMBER -> nextString()
        else -> { skipValue(); null }
    }

    private inline fun android.util.JsonReader.readSavedArray(item: () -> Unit) {
        if (peek() != android.util.JsonToken.BEGIN_ARRAY) { skipValue(); return }
        beginArray()
        while (hasNext()) item()
        endArray()
    }

    private fun readSavedSource(json: android.util.JsonReader, limit: Int): Pair<Source, Boolean>? {
        if (json.peek() != android.util.JsonToken.BEGIN_OBJECT) { json.skipValue(); return null }
        var url: String? = null
        var name: String? = null
        var updated = 0L
        val channels = mutableListOf<LiveChannel>()
        var channelCount = 0
        var pluginMatch = true
        var pageMatch = true
        val plugin = "one-plugin://live"
        val page = "https://www.yangshipin.cn/tv/home"
        json.beginObject()
        while (json.hasNext()) {
            when (json.nextName()) {
                "url" -> url = json.readSavedString()
                "name" -> name = json.readSavedString()
                "updated" -> updated = json.readSavedString()?.toLongOrNull() ?: 0
                "channels" -> json.readSavedArray {
                    channelCount++
                    var id: String? = null
                    var title: String? = null
                    var group: String? = null
                    var guideId: String? = null
                    var firstStream: String? = null
                    var streamCount = 0
                    val streams = mutableListOf<String>()
                    if (json.peek() == android.util.JsonToken.BEGIN_OBJECT) {
                        json.beginObject()
                        while (json.hasNext()) when (json.nextName()) {
                            "id" -> id = json.readSavedString()
                            "name" -> title = json.readSavedString()
                            "group" -> group = json.readSavedString()
                            "guideId" -> guideId = json.readSavedString()?.takeIf{it.length<=128}
                            "streams" -> json.readSavedArray {
                                val stream = json.readSavedString()
                                if (streamCount++ == 0) firstStream = stream
                                if (channels.size < limit && streams.size < 100 && stream != null)
                                    savedStream(stream)?.let(streams::add)
                            }
                            else -> json.skipValue()
                        }
                        json.endObject()
                    } else json.skipValue()
                    val pid = id?.let { legacyChannelId.matchEntire(it)?.groupValues?.get(1) }
                    pluginMatch = pluginMatch && pid != null && streamCount == 1 && firstStream == "$plugin/$pid"
                    pageMatch = pageMatch && pid != null && streamCount == 1 && firstStream == "$page?pid=$pid"
                    if (channels.size < limit && streams.isNotEmpty() && id != null && title != null && group != null)
                        channels.add(LiveChannel(checkNotNull(id), checkNotNull(title), checkNotNull(group), streams, guideId))
                }
                else -> json.skipValue()
            }
        }
        json.endObject()
        val address = url ?: return null
        val label = name ?: return null
        val legacy = address == plugin && pluginMatch || address == page && channelCount > 0 && pageMatch
        return Source(address, label, channels, updated) to legacy
    }

    private fun backupBeforeRetiringBuiltIn():Boolean {
        val backup=AtomicFile(java.io.File(context.filesDir,"live-sources.pre-v1.3.json"))
        return try {
            if(!backup.baseFile.isFile){
                val out=backup.startWrite()
                try{file.openRead().use{it.copyTo(out)};backup.finishWrite(out)}catch(e:Exception){backup.failWrite(out);throw e}
            }
            true
        }catch(e:Exception){
            Log.w("LiveRepository","未能备份旧版直播源",e)
            false
        }
    }

    private fun savedStream(value:String)=PlaylistParser.streamUrl(value)

    fun allChannels(): List<LiveChannel> {
        awaitLoaded()
        return synchronized(this) {
            val allowed = sources.toList()
            if (allowed.none { it.url == active }) active = allowed.firstOrNull()?.url ?: "local"
            allowed.firstOrNull { it.url == active }?.channels.orEmpty()
        }
    }

    fun sourceList(): List<Source> {
        awaitLoaded()
        return synchronized(this) { sources.toList() }
    }

    fun findChannel(id: String?): LiveChannel? {
        awaitLoaded()
        return synchronized(this) {
            id?.let{channelIndex[it]?.channel}
        }
    }

    @Synchronized fun withBackups(channel:LiveChannel):LiveChannel{
        if(sources.size<2)return channel
        return channelIndex[channel.id]?.source?.withBackups(channel,sources)?:channel
    }

    fun favoriteChannels(): List<LiveChannel> {
        awaitLoaded()
        return synchronized(this) {
            favorites.mapNotNull{channelIndex[it]}.sortedBy{it.order}.map{it.channel}
        }
    }

    fun favoriteChannelCount(): Int {
        awaitLoaded()
        return synchronized(this) {
            favorites.count{it in channelIndex}
        }
    }

    fun activeSource(): String {
        awaitLoaded()
        return synchronized(this) {
            if (sources.none { it.url == active }) active = sources.firstOrNull()?.url ?: "local"
            active
        }
    }

    fun rememberChannel(id: String) {
        awaitLoaded()
        synchronized(this) {
            val source = channelIndex[id]?.source ?: return
            if (id == "cast") return
            if (lastChannel == id && active == source.url) return
            lastChannel = id
            lastPlayedAt = maxOf(System.currentTimeMillis(), lastPlayedAt + 1)
            active = source.url
            val playedAt=lastPlayedAt
            AppThreads.onPersist{
                playback?.edit()?.putString("channel",id)?.putLong("time",playedAt)?.apply()
            }
        }
    }

    fun resumeChannel(): LiveChannel? {
        awaitLoaded()
        return synchronized(this) {
            val available = sources.toList()
            val resumed = channelIndex[lastChannel]
            if (resumed != null) {
                if (active != resumed.source.url) {
                    active = resumed.source.url
                    saveAsync()
                }
                return@synchronized resumed.channel
            }
            val currentChannels = available.firstOrNull { it.url == active }?.channels.orEmpty()
            val fallback = currentChannels.firstOrNull()
                ?: available.firstOrNull { it.channels.isNotEmpty() }?.channels?.firstOrNull()
            if (fallback != null) {
                val next = channelIndex[fallback.id]?.source
                if (next != null && active != next.url) {
                    active = next.url
                    saveAsync()
                }
            }
            fallback
        }
    }

    fun favorite(id: String): Boolean {
        if (isLoaded) return id in favoritesSnapshot
        awaitLoaded()
        return id in favoritesSnapshot
    }

    private fun pruneFavorites(){
        if(favorites.retainAll(channelIndex.keys))favoritesSnapshot=favorites.toHashSet()
    }

    fun toggleFavorite(id: String): Boolean {
        awaitLoaded()
        synchronized(this) {
            if (favorites.remove(id)) {
                favoritesSnapshot = favorites.toHashSet()
                saveAsync()
                return true
            }
            if (favorites.size >= MAX_FAVORITES) pruneFavorites()
            if (favorites.size >= MAX_FAVORITES) return false
            if (id !in channelIndex) return false
            favorites.add(id)
            favoritesSnapshot = favorites.toHashSet()
            saveAsync()
            return true
        }
    }

    fun selectSource(url: String): Boolean {
        awaitLoaded()
        return synchronized(this) {
            if (sources.none { it.url == url }) return@synchronized false
            active = url
            saveAsync()
            true
        }
    }

    fun removeSource(url: String, expected: Source? = null): Boolean {
        awaitLoaded()
        return synchronized(this) {
            if (expected != null && (active != url || sources.none { it === expected && it.url == url })) return@synchronized false
            if (!sources.removeAll { it.url == url }) return@synchronized false
            subscribeFlights.remove(url)
            rebuildChannelIndex()
            pruneFavorites()
            if (active == url) active = sources.firstOrNull()?.url ?: "local"
            saveAsync()
            true
        }
    }

    private data class SnapshotKey(val revision: Long, val source: String, val message: String,val generation:Long)
    private var snapshotKey: SnapshotKey? = null
    private var snapshotJsonRef: java.lang.ref.SoftReference<String>? = null
    private var snapshotVersion = 0L
    private var snapshotGeneration=0L
    private val snapshotBuildLock = Any()

    fun trimMemory() = synchronized(this) { snapshotGeneration++;snapshotKey=null; snapshotJsonRef=null }

    fun snapshot(knownVersion: String = ""): String {
        awaitLoaded()
        return synchronized(snapshotBuildLock) snapshot@{
            val captured = synchronized(this) {
                if (sources.none { it.url == active }) active = sources.firstOrNull()?.url ?: "local"
                val key = SnapshotKey(revision, active, lastMessage,snapshotGeneration)
                val cachedJson = snapshotJsonRef?.get()
                if (key == snapshotKey && cachedJson != null) return@snapshot if(knownVersion==snapshotVersion.toString()) "" else cachedJson
                snapshotVersion = maxOf(snapshotVersion + 1, System.currentTimeMillis())
                Triple(key, captureStore(), snapshotVersion)
            }
            val (key,store,version)=captured
            val activeChannels = store.sources.firstOrNull { it.url == store.active }?.channels.orEmpty()
            val favoriteIds=store.favorites.toHashSet()
            val output=java.io.StringWriter()
            val writer=android.util.JsonWriter(output)
            writer.beginObject().name("version").value(version.toString()).name("channels").beginArray()
            activeChannels.forEach{writeChannel(writer,it,it.id in favoriteIds)}
            writer.endArray().name("favoriteChannels").beginArray()
            store.sources.asSequence().flatMap{it.channels.asSequence()}.filter{it.id in favoriteIds}.distinctBy{it.id}.forEach{writeChannel(writer,it,true)}
            writer.endArray().name("sources").beginArray()
            store.sources.forEach{writer.beginObject().name("url").value(it.url).name("name").value(it.name).name("count").value(it.channels.size.toLong()).endObject()}
            writer.endArray().name("active").value(store.active).name("message").value(key.message).endObject()
            writer.flush()
            val json=output.toString()
            synchronized(this) {
                if(key==SnapshotKey(revision,active,lastMessage,snapshotGeneration)){snapshotKey=key;snapshotJsonRef=java.lang.ref.SoftReference(json)}
            }
            json
        }
    }

    @Volatile var revision = 0L
        private set

    private data class Store(val sources:List<Source>,val favorites:List<String>,val active:String,val lastChannel:String,val lastPlayedAt:Long,val sequence:Long)
    private fun captureStore()=Store(sources.toList(),favorites.toList(),active,lastChannel,lastPlayedAt,persistSeq)
    private fun writeChannel(writer:android.util.JsonWriter,channel:LiveChannel,favorite:Boolean?=null){
        writer.beginObject().name("id").value(channel.id).name("name").value(channel.name).name("group").value(channel.group)
        if(favorite==null)channel.guideId?.let{writer.name("guideId").value(it)}
        writer.name("streams").beginArray();channel.streams.forEach{writer.value(it)};writer.endArray()
        favorite?.let{writer.name("favorite").value(it)}
        writer.endObject()
    }
    private fun writeStore(store:Store) {
        if(damaged){
            check(file.baseFile.renameTo(java.io.File(context.filesDir,"live-sources.damaged.json"))){"无法保留损坏的直播源文件"}
            damaged=false
        }
        val out = file.startWrite()
        try {
            val writer=android.util.JsonWriter(out.bufferedWriter(Charsets.UTF_8))
            writer.beginObject().name("active").value(store.active).name("sources").beginArray()
            store.sources.forEach{source->
                writer.beginObject().name("url").value(source.url).name("name").value(source.name).name("updated").value(source.updated).name("channels").beginArray()
                source.channels.forEach{writeChannel(writer,it)}
                writer.endArray().endObject()
            }
            writer.endArray().name("favorites").beginArray();store.favorites.forEach{writer.value(it)}
            writer.endArray().name("lastChannel").value(store.lastChannel).name("lastPlayedAt").value(store.lastPlayedAt).endObject()
            writer.flush()
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun saveAsync() {
        synchronized(this){
            persistSeq++;revision++
            if(saveQueued)return
            saveQueued=true
        }
        AppThreads.onPersist {
            while(true){
                val snapshot=synchronized(this){captureStore()}
                try {
                    synchronized(storeWriteLock){
                        if(snapshot.sequence==persistSeq)writeStore(snapshot)
                    }
                }catch(e:Throwable){Log.w("LiveRepository","live-sources.json 异步写盘失败",e)}
                synchronized(this){
                    if(snapshot.sequence==persistSeq){saveQueued=false;return@onPersist}
                }
            }
        }
    }

    private fun replace(incoming: Source, mergeLocal: Boolean = false, activate: Boolean, flight: SubscribeFlight? = null) {
        awaitLoaded()
        synchronized(storeWriteLock){
          val source:Source
          val before:Store
          val next:Store
          synchronized(this) {
            if (flight != null) check(subscribeFlights[incoming.url] === flight) { "订阅已取消" }
            source = if (mergeLocal) {
                val old = sources.firstOrNull { it.url == incoming.url }?.channels.orEmpty()
                incoming.copy(channels = (old + incoming.channels).associateBy { it.id }.values.toList())
            } else incoming
            require(sources.size < 10 || sources.any { it.url == source.url }) { "最多保存 10 个订阅源" }
            require(source.channels.size + sources.filter { it.url != source.url }.sumOf { it.channels.size } <= 20000) { "总频道数最多 20000，请先删除不需要的源" }
            before=captureStore()
            sources.removeAll { it.url == source.url }
            sources.add(source)
            rebuildChannelIndex()
            if (activate || sources.none { it.url == active }) active = source.url
            persistSeq++;revision++
            next=captureStore()
          }
          try {
                writeStore(next)
            } catch (e: Exception) {
                synchronized(this){
                    if(sources.any{it===source}){
                        sources.removeAll{it.url==source.url}
                        before.sources.firstOrNull{it.url==source.url}?.let{sources.add(before.sources.indexOf(it).coerceAtMost(sources.size),it)}
                        rebuildChannelIndex()
                        if(active==source.url&&(activate||sources.none{it.url==active}))active=before.active.takeIf{url->sources.any{it.url==url}}?:sources.firstOrNull()?.url?:"local"
                    }
                    saveAsync()
                }
                throw e
            }
            lastMessage = "已保存 ${source.channels.size} 个频道"
        }
    }

    private fun parse(reader:java.io.Reader,scope:String,base:String?):List<LiveChannel>{
        val index=synchronized(this){channelIndex}
        return reader.use{PlaylistTextReader.parse(it,scope,base){id->index[id]?.channel}}
    }
    fun importText(text: String): Boolean = importReader(text.reader())
    fun importReader(reader:java.io.Reader): Boolean = attempt {
        awaitLoaded()
        val channels = parse(reader,"local",null)
        require(channels.isNotEmpty()) { "没有找到可用频道" }
        replace(Source("local", "本地导入", channels, System.currentTimeMillis()), mergeLocal = true, activate = true)
    }
    fun addDirect(name:String,url:String):Boolean=attempt {
        val stream=PlaylistParser.streamUrl(url)?:error("请输入 HTTP、HTTPS、RTSP 或 UDP 直播地址")
        val channel=JSONObject().put("name",name.ifBlank{"自定义直播"}).put("url",stream)
        if(!importText(JSONArray().put(channel).toString()))error(lastMessage)
    }
    private class SubscribeFlight {
        val done = CountDownLatch(1)
        @Volatile var result = false
    }
    private val subscribeFlights = mutableMapOf<String, SubscribeFlight>()

    fun subscribe(address: String, activate: Boolean = false, expected: Source? = null): Boolean {
        val original = PlaylistParser.playlistAddress(address)
        if (original == null) {
            lastMessage = "请输入 HTTP / HTTPS 节目单链接"
            return false
        }
        val flight: SubscribeFlight
        val leader: Boolean
        synchronized(this) {
            if (expected != null && sources.none { it === expected && it.url == original }) {
                lastMessage = "直播源已变化，请重新选择"
                return false
            }
            val existing = subscribeFlights[original]
            if (existing == null) {
                flight = SubscribeFlight()
                subscribeFlights[original] = flight
                leader = true
            } else {
                flight = existing
                leader = false
            }
        }
        if (!leader) {
            try {
                flight.done.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            return flight.result && (!activate || selectSource(original))
        }
        try {
            flight.result = subscribeOnce(original, activate, flight)
            return flight.result
        } finally {
            synchronized(this) {
                if (subscribeFlights[original] === flight) subscribeFlights.remove(original)
            }
            flight.done.countDown()
        }
    }

    private fun subscribeOnce(original: String, activate: Boolean, flight: SubscribeFlight): Boolean = attempt {
        awaitLoaded()
        var next = original
        val download=java.io.File.createTempFile("subscription-",".m3u",context.cacheDir)
        try{
        var downloaded=false
        for(attempt in 0..5){
            val connection=(URL(next).openConnection() as HttpURLConnection).also{LegacyTls.configure(it)}
            try {
                connection.connectTimeout=10000;connection.readTimeout=15000;connection.instanceFollowRedirects=false
                connection.setRequestProperty("User-Agent","TVBridge/0.2 AndroidTV")
                if(connection.responseCode in 300..399){require(attempt<5){"重定向过多"};next=PlaylistParser.httpUrl(URL(URL(next),connection.getHeaderField("Location")?:error("重定向地址缺失")).toString())?:error("订阅跳转到不支持的地址");continue}
                require(connection.responseCode in 200..299){"订阅更新失败 (${connection.responseCode})，已保留原频道"}
                require((connection.getHeaderField("Content-Length")?.toLongOrNull()?:-1L)<=PlaylistParser.MAX_BYTES){"节目单超过 20 MB"}
                connection.inputStream.use{input->
                    download.outputStream().use{out->
                        val buffer=ByteArray(65536)
                        var total=0
                        while(true){
                            val n=input.read(buffer)
                            if(n<0)break
                            total+=n
                            require(total<=PlaylistParser.MAX_BYTES){"节目单超过 20 MB"}
                            out.write(buffer,0,n)
                        }
                    }
                }
                downloaded=true
                break
            }finally{connection.disconnect()}
        }
        check(downloaded){"订阅读取失败"}
        val digests=openPrefs("live-subscriptions")
        val digest="v4:"+download.inputStream().use{PlaylistParser.digest(it)}+"\n"+next
        val refreshed=synchronized(storeWriteLock){
            digests?.getString(original,null)==digest && synchronized(this){
                check(subscribeFlights[original] === flight) { "订阅已取消" }
                val index=sources.indexOfFirst{it.url==original && it.channels.isNotEmpty()}
                if(index>=0){
                    sources[index].updated=System.currentTimeMillis()
                    if(activate)active=original
                    saveAsync()
                }
                index>=0
            }
        }
        if(refreshed){lastMessage="订阅内容未变化";return@attempt}
        val channels=parse(download.reader(),original,next)
        require(channels.isNotEmpty()){"节目单没有可用频道，已保留原频道"}
        synchronized(storeWriteLock){
            val name=synchronized(this){sources.firstOrNull{it.url==original}?.name}?:URL(original).host
            replace(Source(original,name,channels,System.currentTimeMillis()), activate = activate, flight = flight)
            openPrefs("live-subscriptions")?.edit()?.putString(original,digest)?.apply()
        }
        }finally{download.delete()}
    }
    private fun attempt(block:()->Unit):Boolean=try{block();true}catch(e:Exception){lastMessage=LegacyTls.message(e);false}
}
