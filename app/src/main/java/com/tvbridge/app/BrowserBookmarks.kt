package com.tvbridge.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class BrowserBookmark(val url:String,val title:String)

class BrowserBookmarks(context:Context){
    companion object{private val lock=Any();private var cachedRaw:String?=null;private var cached=emptyList<BrowserBookmark>()}
    private val prefs=context.applicationContext.getSharedPreferences("browser-bookmarks",Context.MODE_PRIVATE)
    enum class Result { ADDED,REMOVED,FULL,INVALID }
    private fun valid(url:String):Boolean=runCatching{val uri=Uri.parse(url);uri.scheme in listOf("http","https")&&!uri.host.isNullOrEmpty()}.getOrDefault(false)
    fun all():List<BrowserBookmark> = synchronized(lock){
        val raw=prefs.getString("items","[]").orEmpty()
        if(raw==cachedRaw)return@synchronized cached
        val result=runCatching{
        val data=JSONArray(raw);(0 until minOf(data.length(),100)).mapNotNull{i->
            val item=data.optJSONObject(i)?:return@mapNotNull null
            val url=item.optString("url");if(!valid(url))null else BrowserBookmark(url,item.optString("title").ifBlank{Uri.parse(url).host.orEmpty()}.take(100))
        }.distinctBy{it.url}
        }.getOrDefault(emptyList())
        cachedRaw=raw;cached=result;result
    }
    fun remove(url:String){
      synchronized(lock){
        val data=JSONArray();all().filterNot{it.url==url}.forEach{data.put(JSONObject().put("url",it.url).put("title",it.title))}
        prefs.edit().putString("items",data.toString()).apply()
      }
    }
    fun contains(url:String)=all().any{it.url==url}
    fun toggle(url:String,title:String):Result{
      synchronized(lock){
        if(!valid(url))return Result.INVALID
        val items=all().toMutableList();val old=items.indexOfFirst{it.url==url}
        val result=if(old>=0){items.removeAt(old);Result.REMOVED}else{
            if(items.size>=100)return Result.FULL
            items.add(BrowserBookmark(url,title.ifBlank{Uri.parse(url).host.orEmpty()}.take(100)));Result.ADDED
        }
        val data=JSONArray();items.forEach{data.put(JSONObject().put("url",it.url).put("title",it.title))}
        prefs.edit().putString("items",data.toString()).apply();return result
      }
    }
}
