package com.tvbridge.app

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch

class LiveRepository(private val context:Context) {
    data class Source(val url:String,val name:String,val channels:List<LiveChannel>,val updated:Long)
    private val file=AtomicFile(java.io.File(context.filesDir,"live-sources.json"))
    private val loaded=CountDownLatch(1)
    @Volatile private var persistSeq=0L
    private val storeWriteLock=Any()
    private var saveQueued=false
    private val playback=context.getSharedPreferences("live-resume",Context.MODE_PRIVATE)
    private val sources=mutableListOf<Source>()
    private val favorites=mutableSetOf<String>()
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
        val loadedSources = mutableListOf<Source>()
        val loadedFavorites = mutableSetOf<String>()
        var loadedActive = "local"
        var loadedLastChannel = ""
        var loadedLastPlayedAt = 0L
        try {
            val stored = file.readFully()
            val root = JSONObject(String(stored, Charsets.UTF_8))
            loadedActive = root.optString("active", "local")
            loadedLastChannel = root.optString("lastChannel")
            loadedLastPlayedAt = root.optLong("lastPlayedAt")
            val list = root.optJSONArray("sources")
            val retireBuiltIn = list != null && (0 until minOf(list.length(), 11)).any { i ->
                list.optJSONObject(i)?.let { isRetiredBuiltIn(it) } == true
            } && backupBeforeRetiringBuiltIn(stored)
            list?.let { entries ->
                var total = 0
                for (i in 0 until minOf(entries.length(), 11)) {
                    try {
                        val s = entries.getJSONObject(i)
                        if (retireBuiltIn && isRetiredBuiltIn(s)) continue
                        val saved = s.getJSONArray("channels")
                        val limit = minOf(saved.length(), 20000, (20000 - total).coerceAtLeast(0))
                        val channels = (0 until limit).mapNotNull { index ->
                            try {
                                val c = saved.getJSONObject(index)
                                val urls = c.getJSONArray("streams")
                                val streams = (0 until urls.length()).mapNotNull { savedStream(urls.getString(it)) }
                                if (streams.isEmpty()) null else LiveChannel(c.getString("id"), c.getString("name"), c.getString("group"), streams)
                            } catch (_: Exception) {
                                null
                            }
                        }
                        total += channels.size
                        val url = s.getString("url")
                        loadedSources.add(Source(url, s.getString("name"), channels, s.optLong("updated")))
                    } catch (e: Exception) {
                        Log.w("LiveRepository", "跳过损坏的直播源 #$i: ${e.javaClass.simpleName} ${e.message}")
                    }
                }
            }
            root.optJSONArray("favorites")?.let { a -> for (i in 0 until a.length()) loadedFavorites.add(a.getString(i)) }
        } catch (_: Exception) {}
        val playedAt = playback.getLong("time", 0)
        val playedId = playback.getString("channel", "").orEmpty()
        val playedSource = loadedSources.firstOrNull { source -> source.channels.any { it.id == playedId } }
        if (playedAt > loadedLastPlayedAt && playedSource != null) {
            loadedLastPlayedAt = playedAt
            loadedLastChannel = playedId
            loadedActive = playedSource.url
        }
        synchronized(this) {
            sources.clear()
            sources.addAll(loadedSources)
            favorites.clear()
            favorites.addAll(loadedFavorites)
            active = loadedActive
            lastChannel = loadedLastChannel
            lastPlayedAt = loadedLastPlayedAt
            snapshotKey = null
        }
    }
    private fun isRetiredBuiltIn(source:JSONObject):Boolean {
        val url=source.optString("url")
        val plugin="one-plugin://live"
        val page="https://www.yangshipin.cn/tv/home"
        if(url!=plugin&&url!=page)return false
        val channels=source.optJSONArray("channels")?:return false
        if(channels.length()==0)return url==plugin
        val legacyId=Regex("^yangshipin-([0-9]{6,12})$")
        return (0 until channels.length()).all { index->
            val channel=channels.optJSONObject(index)?:return@all false
            val pid=legacyId.matchEntire(channel.optString("id"))
                ?.groupValues?.get(1) ?: return@all false
            val streams=channel.optJSONArray("streams")?:return@all false
            val expected=if(url==plugin)"$plugin/$pid" else "$page?pid=$pid"
            streams.length()==1 && streams.optString(0)==expected
        }
    }

    private fun backupBeforeRetiringBuiltIn(stored:ByteArray):Boolean {
        val backup=AtomicFile(java.io.File(context.filesDir,"live-sources.pre-v1.3.json"))
        return try {
            if(!backup.baseFile.isFile){
                val out=backup.startWrite()
                try{out.write(stored);backup.finishWrite(out)}catch(e:Exception){backup.failWrite(out);throw e}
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
            sources.asSequence().flatMap { it.channels.asSequence() }.firstOrNull { it.id == id }
        }
    }

    fun favoriteChannels(): List<LiveChannel> {
        awaitLoaded()
        return synchronized(this) {
            sources.flatMap { it.channels }.filter { favorites.contains(it.id) }.distinctBy { it.id }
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
            val source = sources.firstOrNull { s -> s.channels.any { it.id == id } } ?: return
            if (id == "cast") return
            if (lastChannel == id && active == source.url) return
            lastChannel = id
            lastPlayedAt = maxOf(System.currentTimeMillis(), lastPlayedAt + 1)
            active = source.url
            playback.edit().putString("channel", id).putLong("time", lastPlayedAt).apply()
        }
    }

    fun resumeChannel(): LiveChannel? {
        awaitLoaded()
        return synchronized(this) {
            val available = sources.toList()
            val source = available.firstOrNull { s -> s.channels.any { it.id == lastChannel } }
            if (source != null) {
                if (active != source.url) {
                    active = source.url
                    saveAsync()
                }
                return@synchronized source.channels.first { it.id == lastChannel }
            }
            val currentChannels = available.firstOrNull { it.url == active }?.channels.orEmpty()
            val fallback = currentChannels.firstOrNull()
                ?: available.firstOrNull { it.channels.isNotEmpty() }?.channels?.firstOrNull()
            if (fallback != null) {
                val next = available.first { s -> s.channels.any { it.id == fallback.id } }
                if (active != next.url) {
                    active = next.url
                    saveAsync()
                }
            }
            fallback
        }
    }

    fun favorite(id: String): Boolean {
        awaitLoaded()
        return synchronized(this) { favorites.contains(id) }
    }

    fun toggleFavorite(id: String) {
        awaitLoaded()
        synchronized(this) {
            if (!favorites.add(id)) favorites.remove(id)
            saveAsync()
        }
    }

    fun selectSource(url: String) {
        awaitLoaded()
        synchronized(this) {
            if (sources.any { it.url == url }) {
                active = url
                saveAsync()
            }
        }
    }

    fun removeSource(url: String) {
        awaitLoaded()
        synchronized(this) {
            sources.removeAll { it.url == url }
            if (active == url) active = sources.firstOrNull()?.url ?: "local"
            saveAsync()
        }
    }

    private data class SnapshotKey(val revision: Long, val source: String, val message: String,val generation:Long)
    private var snapshotKey: SnapshotKey? = null
    private var snapshotJson = ""
    private var snapshotVersion = 0L
    private var snapshotGeneration=0L
    private val snapshotBuildLock = Any()

    fun trimMemory() = synchronized(this) { snapshotGeneration++;snapshotKey=null; snapshotJson="" }

    fun snapshot(knownVersion: String = ""): String {
        awaitLoaded()
        return synchronized(snapshotBuildLock) snapshot@{
            val captured = synchronized(this) {
                if (sources.none { it.url == active }) active = sources.firstOrNull()?.url ?: "local"
                val key = SnapshotKey(revision, active, lastMessage,snapshotGeneration)
                if (key == snapshotKey) return@snapshot if(knownVersion==snapshotVersion.toString()) "" else snapshotJson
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
                if(key==SnapshotKey(revision,active,lastMessage,snapshotGeneration)){snapshotKey=key;snapshotJson=json}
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
        writer.name("streams").beginArray();channel.streams.forEach{writer.value(it)};writer.endArray()
        favorite?.let{writer.name("favorite").value(it)}
        writer.endObject()
    }
    private fun writeStore(store:Store) {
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

    private fun replace(source: Source) {
        awaitLoaded()
        synchronized(storeWriteLock){
          val before:Store
          val next:Store
          synchronized(this) {
            require(sources.size < 10 || sources.any { it.url == source.url }) { "最多保存 10 个订阅源" }
            require(source.channels.size + sources.filter { it.url != source.url }.sumOf { it.channels.size } <= 20000) { "总频道数最多 20000，请先删除不需要的源" }
            before=captureStore()
            sources.removeAll { it.url == source.url }
            sources.add(source)
            active = source.url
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
                        if(active==source.url)active=before.active.takeIf{url->sources.any{it.url==url}}?:sources.firstOrNull()?.url?:"local"
                    }
                    saveAsync()
                }
                throw e
            }
            lastMessage = "已保存 ${source.channels.size} 个频道"
        }
    }

    fun importText(text: String): Boolean = importReader(text.reader())
    fun importReader(reader:java.io.Reader): Boolean = attempt {
        awaitLoaded()
        val channels = reader.use{PlaylistTextReader.parse(it,"local",null)}
        require(channels.isNotEmpty()) { "没有找到可用频道" }
        val old = synchronized(this) { sources.firstOrNull { it.url == "local" }?.channels.orEmpty() }
        replace(Source("local", "本地导入", (old + channels).associateBy { it.id }.values.toList(), System.currentTimeMillis()))
    }
    fun addDirect(name:String,url:String):Boolean=attempt {
        val stream=PlaylistParser.streamUrl(url)?:error("请输入 HTTP、HTTPS、RTSP 或 UDP 直播地址")
        val channel=JSONObject().put("name",name.ifBlank{"自定义直播"}).put("url",stream)
        if(!importText(JSONArray().put(channel).toString()))error(lastMessage)
    }
    fun subscribe(address:String):Boolean=attempt {
        awaitLoaded()
        var next=PlaylistParser.playlistAddress(address)?:error("请输入 HTTP / HTTPS 节目单链接")
        val original=next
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
        val digests=context.getSharedPreferences("live-subscriptions",Context.MODE_PRIVATE)
        val digest=download.inputStream().use{PlaylistParser.digest(it)}
        if(digests.getString(original,null)==digest){
            val refreshed=synchronized(this){
                val index=sources.indexOfFirst{it.url==original && it.channels.isNotEmpty()}
                if(index>=0){sources[index]=sources[index].copy(updated=System.currentTimeMillis());saveAsync()}
                index>=0
            }
            if(refreshed){lastMessage="订阅内容未变化";return@attempt}
        }
        val channels=download.reader().use{PlaylistTextReader.parse(it,original,next)}
        require(channels.isNotEmpty()){"节目单没有可用频道，已保留原频道"}
        val name=synchronized(this){sources.firstOrNull{it.url==original}?.name}?:URL(original).host
        replace(Source(original,name,channels,System.currentTimeMillis()))
        digests.edit().putString(original,digest).apply()
        }finally{download.delete()}
    }
    private fun attempt(block:()->Unit):Boolean=try{block();true}catch(e:Exception){lastMessage=LegacyTls.message(e);false}
}
