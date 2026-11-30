package com.tvbridge.app

import java.net.URLDecoder
import java.net.URLEncoder

internal data class StreamRequest(val url:String,val headers:Map<String,String>) {
    fun encoded():String = url+if(headers.isEmpty())"" else "|"+headers.entries.joinToString("&"){
        URLEncoder.encode(it.key,"UTF-8")+"="+URLEncoder.encode(it.value,"UTF-8")
    }
    companion object{
        private val allowed=listOf("User-Agent","Referer","Origin","Cookie","Authorization","Accept").associateBy{it.lowercase()}
        fun parse(value:String):StreamRequest{
            val parts=value.split('|',limit=2)
            val headers=linkedMapOf<String,String>()
            if(parts.size==2)parts[1].split('&').filter{it.isNotBlank()}.forEach{
                val entry=it.split('=',limit=2)
                require(entry.size==2){"直播请求头格式错误"}
                val key=URLDecoder.decode(entry[0],"UTF-8")
                val text=URLDecoder.decode(entry[1],"UTF-8")
                if(text.isBlank())return@forEach
                val canonical=allowed[key.lowercase()]
                require(canonical!=null&&text.length<=4096&&text.none{it.isISOControl()}){"不支持的直播请求头"}
                headers[canonical]=text
            }
            return StreamRequest(parts[0],headers)
        }
    }
}
