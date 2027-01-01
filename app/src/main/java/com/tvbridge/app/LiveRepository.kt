package com.tvbridge.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.AtomicFile
import android.util.Log

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch

class LiveRepository(private val context:Context) {
    companion object {
        const val MAX_FAVORITES = 1000
        private val legacyChannelId = Regex("^yangshipin-([0-9]{6,12})$")
    }
    data class Source(val url:String,val name:String,val channels:List<LiveChannel>,val updated:Long){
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
    // Full catalog writes include a complete checkpoint. Smaller edits are bound to its unique id.
    private var catalogId = ""
    private val selectionFile get() = File(file.baseFile.path + ".state")
    private val loaded=CountDownLatch(1)

    private val storeWriteLock=Any()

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
                    if (time > normal.getLong("time",0)) {
                        edit.putLong("time", time).putString("channel", device.getString("channel",""))
                            .putStringSet("channels", device.getStringSet("channels", null))
                    }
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
    private val lastBySource=mutableMapOf<String,String>()
    @Volatile private var favoritesSnapshot: Set<String> = emptySet()
    private var active="local"
    private var lastChannel=""
    private var lastPlayedAt=0L
    // Reserve the order of user selections before slow disk I/O. A later channel selection
    // must also win on the next launch, even when both changes happened in one millisecond.
    private var choiceClock = 0L
    private fun nextChoiceTime(): Long {
        choiceClock = maxOf(System.currentTimeMillis(), choiceClock + 1, lastPlayedAt + 1)
        return choiceClock
    }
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
            restoreInterruptedWrite(file.baseFile)
            readStore(file)
        } catch(e:Exception) {
            damaged=file.baseFile.exists()
            if(damaged){
                Log.w("LiveRepository","直播源文件损坏",e)
                lastMessage="直播源文件损坏，已保留原文件"
            }
        }
    }

    private fun restoreInterruptedWrite(target: File) {
        val previous = File(target.path + ".previous")
        if (!target.exists() && previous.exists() && !previous.renameTo(target))
            throw IOException("无法恢复上次的直播节目单")
    }

    private fun readDocument(store: AtomicFile, catalog: Boolean): Store {
        var id = ""
        val fields = mutableSetOf<String>()
        val loadedSources = mutableListOf<Source>()
        val loadedFavorites = mutableSetOf<String>()
        var loadedActive = "local"
        var loadedLastChannel = ""
        var loadedLastPlayedAt = 0L
        val loadedHistory=mutableMapOf<String,String>()
        var hasSources=false
        val candidates = mutableListOf<Pair<Source, Boolean>>()
        store.openRead().reader(Charsets.UTF_8).buffered().use { input ->
            android.util.JsonReader(input).use { json ->
                json.beginObject()
                while (json.hasNext()) {
                    val name = json.nextName()
                    if (!catalog) fields.add(name)
                    when (name) {
                        "catalogId" -> id = json.readSavedString().orEmpty()
                        "active" -> loadedActive = json.readSavedString() ?: "local"
                        "lastChannel" -> loadedLastChannel = json.readSavedString().orEmpty()
                        "lastPlayedAt" -> loadedLastPlayedAt = json.readSavedString()?.toLongOrNull() ?: 0
                        "lastBySource" -> {
                            json.beginObject()
                            while(json.hasNext()){
                                val url=json.nextName()
                                val channel=json.readSavedString()
                                if(channel!=null&&loadedHistory.size<10)loadedHistory[url]=channel
                            }
                            json.endObject()
                        }
                        "favorites" -> json.readSavedArray {
                            val favoriteId = json.readSavedString()
                            if (favoriteId != null && loadedFavorites.size < MAX_FAVORITES) loadedFavorites.add(favoriteId)
                        }
                        "sources" -> {
                            check(catalog && !hasSources && json.peek()==android.util.JsonToken.BEGIN_ARRAY)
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
                check(hasSources == catalog && json.peek() == android.util.JsonToken.END_DOCUMENT)
                if (!catalog) check(fields.containsAll(listOf("catalogId", "active", "favorites", "lastBySource", "lastChannel", "lastPlayedAt")))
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
        return Store(loadedSources, loadedFavorites, loadedActive, loadedLastChannel, loadedLastPlayedAt, loadedHistory, id)
    }

    private fun readStore(store: AtomicFile) {
        val data = readDocument(store, catalog = true)
        val selection = if (data.catalogId.isBlank()) null else try {
            val target = selectionFile
            restoreInterruptedWrite(target)
            if (target.isFile) readDocument(AtomicFile(target), catalog = false)
                .takeIf { it.catalogId == data.catalogId } else null
        } catch (e: Exception) {
            Log.w("LiveRepository", "恢复上一次完整节目单中的收藏和选台记录", e)
            lastMessage = "收藏或选台记录损坏，已恢复上次保存节目单时的记录"
            null
        }
        val state = selection ?: data
        val loadedSources = data.sources
        var loadedActive = state.active
        var loadedLastChannel = state.lastChannel
        var loadedLastPlayedAt = state.lastPlayedAt
        val resume = playback
        val playedAt = resume?.getLong("time", 0) ?: 0
        val playedId = resume?.getString("channel", "").orEmpty()
        val newerPlayback = playedAt > loadedLastPlayedAt
        val playedSource = loadedSources.firstOrNull { source -> source.channels.any { it.id == playedId } }
        if (newerPlayback && playedSource != null) {
            loadedLastPlayedAt = playedAt
            loadedLastChannel = playedId
            loadedActive = playedSource.url
        }
        synchronized(this) {
            sources.clear()
            sources.addAll(loadedSources)
            rebuildChannelIndex()
            catalogId = data.catalogId
            favoritesSnapshot = state.favorites.filterTo(linkedSetOf()) { it in channelIndex }
            state.lastBySource.filterTo(lastBySource) { (url, id) -> channelIndex[id]?.source?.url == url }
            if (newerPlayback) {
                resume?.getStringSet("channels", null)?.forEach { id ->
                    channelIndex[id]?.let { lastBySource[it.source.url] = id }
                }
            }
            channelIndex[loadedLastChannel]?.let{lastBySource[it.source.url]=loadedLastChannel}
            active = loadedActive
            lastChannel = loadedLastChannel
            lastPlayedAt = loadedLastPlayedAt
            snapshots.clear()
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
            activeEntry()?.channels.orEmpty()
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
            favoritesSnapshot.mapNotNull{channelIndex[it]}.sortedBy{it.order}.map{it.channel}
        }
    }

    fun favoriteChannelCount(): Int {
        awaitLoaded()
        return favoritesSnapshot.size
    }

    private fun activeEntry(): Source? {
        sources.firstOrNull { it.url == active }?.let { return it }
        val fallback = sources.firstOrNull()
        active = fallback?.url ?: "local"
        return fallback
    }

    fun activeSource(): String {
        awaitLoaded()
        return synchronized(this) { activeEntry()?.url ?: "local" }
    }

    fun rememberChannel(id: String) {
        awaitLoaded()
        synchronized(this) {
            val source = channelIndex[id]?.source ?: return
            if (id == "cast") return
            if (lastChannel == id && active == source.url) return
            lastChannel = id
            lastBySource[source.url]=id
            lastPlayedAt = nextChoiceTime()
            active = source.url
            val playedAt = lastPlayedAt
            val channels = lastBySource.values.toSet()
            AppThreads.onPersist {
                playback?.edit()?.putString("channel", id)?.putLong("time", playedAt)
                    ?.putStringSet("channels", channels)?.apply()
            }
        }
    }

    fun resumeChannel(): LiveChannel? {
        awaitLoaded()
        return synchronized(this) {
            val source = sources.firstOrNull { it.url == active && it.channels.isNotEmpty() }
                ?: sources.firstOrNull { it.channels.isNotEmpty() } ?: return@synchronized null
            val id = lastBySource[source.url] ?: lastChannel
            source.channels.firstOrNull { it.id == id } ?: source.channels.first()
        }
    }

    fun favorite(id: String): Boolean {
        if (!isLoaded) awaitLoaded()
        return id in favoritesSnapshot
    }

    fun toggleFavorite(id:String) = attempt {
        commit {
            require(id in channelIndex) { "频道已移除" }
            val ids=it.favorites.toMutableSet()
            val added=!ids.remove(id)
            if(added){
                require(ids.size<MAX_FAVORITES) { "收藏最多 $MAX_FAVORITES 个频道" }
                ids.add(id)
            }
            it.copy(favorites=ids) to if(added)"已收藏" else "已取消收藏"
        }
    }

    fun selectSource(url:String) = attempt {
        commit(select=true) {
            require(it.sources.any { s -> s.url==url }) { "直播源已变化，请重新选择" }
            it.copy(active=url) to "已切换直播源"
        }
    }

    fun removeSource(url:String,expected:Source?=null) = attempt {
        commit(removed=url) { before ->
            val source=before.sources.firstOrNull{it.url==url}
            require(source!=null && (expected==null || source===expected && before.active==url)) { "直播源已变化，请重新选择" }
            val remaining=before.sources.filterNot{it===source}
            val active=if(before.active==url)remaining.firstOrNull()?.url?:"local" else before.active
            before.copy(sources=remaining,active=active) to "已删除直播源"
        }
    }

    data class Change(val revision:Long,val active:String,val select:Boolean)
    private val observers=java.util.concurrent.CopyOnWriteArraySet<(Change)->Unit>()
    fun observe(observer:(Change)->Unit):()->Unit {
        observers.add(observer)
        return { observers.remove(observer) }
    }

    private data class SnapshotKey(val revision: Long, val source: String, val message: String)
    private class CachedSnapshot(val key: SnapshotKey, val version: String) {
        var full: java.lang.ref.SoftReference<String>? = null
    }

    private val snapshots = mutableMapOf<Boolean, CachedSnapshot>()
    private var snapshotVersion = 0L
    private var snapshotGeneration = 0L
    private val snapshotBuildLock = Any()
    private var mobileCatalog: Pair<String, String>? = null
    private var mobilePrefix = ""

    fun trimMemory() = synchronized(this) {
        snapshotGeneration++
        snapshots.values.forEach { it.full?.clear() }
    }

    /** A v2 client only needs the favorites and status while its channel catalog is unchanged. */
    fun snapshot(knownVersion: String = "", compact: Boolean = true): String {
        awaitLoaded()
        return synchronized(snapshotBuildLock) snapshot@{
            val generation: Long
            val entry: CachedSnapshot
            val store: Store
            val favorites: List<LiveChannel>
            val delta: Boolean
            synchronized(this) {
                activeEntry()
                generation = snapshotGeneration
                val key = SnapshotKey(revision, active, lastMessage)
                val previous = snapshots[compact]?.takeIf { it.key == key }
                if (knownVersion == previous?.version) return@snapshot ""
                if (compact && mobileCatalog != (catalogId to active)) {
                    mobileCatalog = catalogId to active
                    mobilePrefix = java.util.UUID.randomUUID().mostSignificantBits.toString(36) + "."
                }
                delta = compact && knownVersion.startsWith(mobilePrefix)
                if (!delta) previous?.full?.get()?.let { return@snapshot it }
                entry = previous ?: run {
                    snapshotVersion = maxOf(snapshotVersion + 1, System.currentTimeMillis())
                    val version = if (compact) mobilePrefix + snapshotVersion.toString(36) else snapshotVersion.toString()
                    CachedSnapshot(key, version)
                }
                store = captureStore()
                favorites = favoriteChannels()
            }
            val output = java.io.StringWriter()
            val writer = android.util.JsonWriter(output)
            writer.beginObject().name("version").value(entry.version)
            if (delta) {
                writer.name("delta").value(true)
            } else {
                val channels = store.sources.firstOrNull { it.url == store.active }?.channels.orEmpty()
                writer.name("channels").beginArray()
                channels.forEach { writeChannel(writer, it, it.id in store.favorites, compact) }
                writer.endArray().name("sources").beginArray()
                store.sources.forEach {
                    writer.beginObject().name("url").value(it.url).name("name").value(it.name)
                        .name("count").value(it.channels.size.toLong()).endObject()
                }
                writer.endArray()
            }
            writer.name("favoriteChannels").beginArray()
            favorites.forEach { writeChannel(writer, it, true, compact) }
            writer.endArray().name("active").value(store.active).name("message").value(entry.key.message).endObject()
            writer.flush()
            val json = output.toString()
            synchronized(this) {
                if (generation == snapshotGeneration && entry.key == SnapshotKey(revision, active, lastMessage)) {
                    if (!delta) entry.full = java.lang.ref.SoftReference(json)
                    snapshots[compact] = entry
                }
            }
            json
        }
    }

    @Volatile var revision = 0L
        private set

    private data class Store(
        val sources:List<Source>,val favorites:Set<String>,val active:String,
        val lastChannel:String,val lastPlayedAt:Long,val lastBySource:Map<String,String>,
        val catalogId: String
    )
    private fun captureStore() = Store(sources.toList(), favoritesSnapshot, active, lastChannel,
        lastPlayedAt, lastBySource.toMap(), catalogId)
    private fun writeChannel(writer:android.util.JsonWriter,channel:LiveChannel,favorite:Boolean?=null,compact:Boolean=false){
        writer.beginObject().name("id").value(channel.id).name("name").value(channel.name).name("group").value(channel.group)
        if(favorite==null)channel.guideId?.let{writer.name("guideId").value(it)}
        if(compact)writer.name("streamCount").value(channel.streams.size.toLong())
        else{
            writer.name("streams").beginArray()
            channel.streams.forEach{writer.value(it)}
            writer.endArray()
        }
        favorite?.let{writer.name("favorite").value(it)}
        writer.endObject()
    }
    private fun writeStore(store: Store, catalog: Boolean) {
        if(damaged){
            check(file.baseFile.renameTo(java.io.File(context.filesDir,"live-sources.damaged.json"))){"无法保留损坏的直播源文件"}
            damaged=false
        }
        // AtomicFile.finishWrite logs a failed rename without reporting it to the caller.
        // Publish the in-memory snapshot only after the file replacement has succeeded.
        val target = if (catalog) file.baseFile else selectionFile
        val staged=File(target.path+".pending")
        try {
            staged.outputStream().use { out ->
                val writer=android.util.JsonWriter(out.bufferedWriter(Charsets.UTF_8))
                encodeStore(writer, store, catalog)
                writer.flush()
                out.fd.sync()
            }
            check(!Thread.currentThread().isInterrupted) { "节目单操作已取消" }
            if(!staged.renameTo(target)){
                // Filesystems without rename-over-existing support need an explicit rollback.
                val previous=File(target.path+".previous")
                if(!target.isFile || (previous.exists()&&!previous.delete()) || !target.renameTo(previous))
                    throw IOException("无法保留原节目单")
                if(!staged.renameTo(target)){
                    previous.renameTo(target)
                    throw IOException("无法保存新节目单")
                }
                previous.delete()
            }
        } finally { staged.delete() }
        // A stale file cannot override a different catalog, even if the process dies before cleanup.
        if (catalog) {
            selectionFile.delete()
            File(selectionFile.path + ".previous").delete()
        }
    }

    private fun encodeStore(writer: android.util.JsonWriter, store: Store, catalog: Boolean) {
        writer.beginObject().name("catalogId").value(store.catalogId).name("active").value(store.active)
        if (catalog) {
            writer.name("sources").beginArray()
            store.sources.forEach { source ->
                writer.beginObject().name("url").value(source.url).name("name").value(source.name)
                    .name("updated").value(source.updated).name("channels").beginArray()
                source.channels.forEach { writeChannel(writer, it) }
                writer.endArray().endObject()
            }
            writer.endArray()
        }
        writer.name("favorites").beginArray()
        store.favorites.forEach { writer.value(it) }
        writer.endArray().name("lastBySource").beginObject()
        store.lastBySource.forEach{(url,id)->writer.name(url).value(id)}
        writer.endObject().name("lastChannel").value(store.lastChannel).name("lastPlayedAt").value(store.lastPlayedAt).endObject()
    }

    /** Structural edits run on a worker. Readers see only a committed snapshot, never a candidate. */
    private fun commit(
        select:Boolean=false,
        removed:String?=null,
        edit:(Store)->Pair<Store,String>
    ) {
        awaitLoaded()
        check(isLoaded && !Thread.currentThread().isInterrupted) { "节目单操作已取消" }
        synchronized(storeWriteLock) {
            val (before, choiceTime) = synchronized(this) { captureStore() to nextChoiceTime() }
            val (candidate,message)=edit(before)
            val changedSource=candidate.active!=before.active
            val changedList=candidate.sources!==before.sources
            val incoming=candidate.sources.firstOrNull{it.url==candidate.active}
            val history=if(changedList)candidate.lastBySource.filterKeys{key->candidate.sources.any{it.url==key}} else candidate.lastBySource
            val ids=if(changedList&&candidate.favorites.isNotEmpty()){
                val activeIds=hashSetOf<String>()
                for(source in candidate.sources)for(channel in source.channels)
                    if(channel.id in candidate.favorites)activeIds.add(channel.id)
                candidate.favorites.intersect(activeIds)
            }else candidate.favorites
            val catalog = changedList || before.catalogId.isEmpty() || !file.baseFile.isFile
            val next=candidate.copy(
                catalogId = if (catalog) java.util.UUID.randomUUID().toString() else before.catalogId,
                favorites=ids,
                lastBySource=history,
                lastChannel=if(changedSource)history[candidate.active].orEmpty() else candidate.lastChannel,
                lastPlayedAt=if(changedSource||select)choiceTime else before.lastPlayedAt
            )
            try { writeStore(next, catalog) } catch (e: IOException) {
                throw IllegalStateException("保存节目单失败，已保留原数据，请检查存储空间",e)
            }
            val change=synchronized(this){
                catalogId = next.catalogId
                if(changedList){
                    sources.clear()
                    sources.addAll(next.sources)
                    rebuildChannelIndex()
                    lastBySource.keys.retainAll(sources.map{it.url}.toSet())
                }
                if(removed!=null)subscribeFlights.remove(removed)
                favoritesSnapshot=ids
                // Playback may have advanced while writing the file. A more recent user choice wins.
                if(lastPlayedAt==before.lastPlayedAt || sources.none{it.url==active}){
                    active=next.active
                    lastChannel=next.lastChannel
                    lastPlayedAt=next.lastPlayedAt
                }
                snapshots.clear()
                lastMessage=message
                Change(++revision,active,(select||changedSource)&&active==next.active&&incoming!=null)
            }
            val listeners=observers.toList()
            if(listeners.isNotEmpty())AppThreads.main.post{
                listeners.forEach{if(it in observers)it(change)}
            }
        }
    }

    private fun replace(incoming:Source,mergeLocal:Boolean=false,activate:Boolean,flight:SubscribeFlight?=null,mergeRoutes:Boolean=false) {
        commit { before ->
            if(flight!=null)check(synchronized(this){subscribeFlights[incoming.url]===flight}){"订阅已取消"}
            val old=before.sources.firstOrNull{it.url==incoming.url}
            val source=if(mergeLocal&&old!=null){
                val merged=old.channels.associateByTo(linkedMapOf()){it.id}
                for(channel in incoming.channels){
                    val existing=merged[channel.id]
                    merged[channel.id]=if(mergeRoutes&&existing!=null){
                        existing.copy(streams=PlaylistParser.checkedRoutes(existing.streams+channel.streams))
                    }else channel
                }
                incoming.copy(channels=merged.values.toList())
            }else incoming
            val others=before.sources.filterNot{it.url==source.url}
            require(others.size<10){"最多保存 10 个订阅源"}
            require(source.channels.size+others.sumOf{it.channels.size}<=PlaylistParser.MAX_CHANNELS){"总频道数最多 20000，已保留原节目单"}
            val active=if(activate||before.sources.none{it.url==before.active})source.url else before.active
            before.copy(sources=others+source,active=active) to "已保存 ${source.channels.size} 个频道"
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
    fun importFile(file:java.io.File):Boolean {
        if(!file.isFile){lastMessage="文件已被移除，请刷新文件列表";return false}
        if(file.length()>PlaylistParser.MAX_BYTES){lastMessage="节目单超过 20 MB";return false}
        val reader=try{file.reader()}catch(_:java.io.IOException){
            lastMessage="无法打开节目单，文件可能已移除"
            return false
        }
        return importReader(reader)
    }

    fun addDirect(name:String,url:String):Boolean=attempt {
        val stream=PlaylistParser.streamUrl(url)?:error("请输入 HTTP、HTTPS、RTSP 或 UDP 直播地址")
        awaitLoaded()
        synchronized(storeWriteLock){
            val channels=synchronized(this){sources.firstOrNull{it.url=="local"}?.channels.orEmpty()}
            val label=name.trim().take(160)
            val direct=if(label.isEmpty()){
                val id=PlaylistParser.digest("direct:$stream")
                channels.firstOrNull{it.id==id || (it.name=="自定义直播"&&stream in it.streams)}
                    ?: run{
                        val names=channels.mapTo(hashSetOf()){it.name}
                        var number=1
                        var title="自定义直播"
                        while(title in names)title="自定义直播 ${++number}"
                        LiveChannel(id,title,"未分组",listOf(stream))
                    }
            }else{
                val parser=PlaylistParser.Channels("local",null,::findChannel)
                parser.add(label,"未分组",listOf(stream))
                parser.result().single()
            }
            replace(Source("local","本地导入",listOf(direct),System.currentTimeMillis()),mergeLocal=true,activate=true,mergeRoutes=true)
        }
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
        val download=CacheFiles.subscription(CacheFiles.workRoot(context.filesDir))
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
        val digest="v5:"+download.inputStream().use{PlaylistParser.digest(it)}+"\n"+next
        if(digests?.getString(original,null)==digest){
            synchronized(storeWriteLock){
                val existing=synchronized(this){sources.firstOrNull{it.url==original && it.channels.isNotEmpty()}}
                if(existing!=null){
                    commit { before ->
                        check(synchronized(this){subscribeFlights[original]===flight}){"订阅已取消"}
                        val updated=before.sources.map{if(it===existing)it.copy(updated=System.currentTimeMillis())else it}
                        before.copy(sources=updated,active=if(activate)original else before.active) to "订阅内容未变化"
                    }
                    return@attempt
                }
            }
        }
        val channels=parse(download.reader(),original,next)
        require(channels.isNotEmpty()){"节目单没有可用频道，已保留原频道"}
        synchronized(storeWriteLock){
            val name=synchronized(this){sources.firstOrNull{it.url==original}?.name}?:URL(original).host
            replace(Source(original,name,channels,System.currentTimeMillis()), activate = activate, flight = flight)
            openPrefs("live-subscriptions")?.edit()?.putString(original,digest)?.apply()
        }
        }finally{download.delete();CacheFiles.release(download)}
    }
    private fun attempt(block:()->Unit):Boolean=try{block();true}catch(e:Exception){lastMessage=LegacyTls.message(e);false}
}
