package com.tvbridge.app

import java.net.URI
import java.util.Locale

class PlaybackAttempts {
    companion object {
        fun slowLine(waitMs:Long,bufferedMs:Long) =
            waitMs>=20_000 || (waitMs>=10_000 && bufferedMs<1_500)
        fun waitForMedia(bufferingMs:Long,sinceMediaMs:Long):Boolean = bufferingMs<60_000&&sinceMediaMs<20_000
    }
    enum class Format(val mime:String?) {
        AUTO(null), HLS("application/x-mpegURL"), DASH("application/dash+xml"),
        PROGRESSIVE("video/mp2t")
    }
    private var candidates=emptyList<Format>()
    private var index=0
    var softwareTracks=0; private set
    val software get()=softwareTracks!=0
    var rtspTcp=false; private set
    private var rtsp=false
    private var observed:Format?=null
    val format get()=candidates.getOrElse(index){Format.AUTO}
    fun reset(url:String, hintMime:String?=null){
        val uri=try{URI(url.substringBefore('|'))}catch(_:Exception){null}
        rtsp=uri?.scheme.equals("rtsp",true);softwareTracks=0;rtspTcp=false;index=0;observed=null
        val path=uri?.path.orEmpty().lowercase(Locale.ROOT)
        val initial=when {
            hintMime?.substringBefore(';')?.lowercase(Locale.ROOT) in listOf("application/x-mpegurl","application/vnd.apple.mpegurl")->Format.HLS
            hintMime?.substringBefore(';')?.lowercase(Locale.ROOT)=="application/dash+xml"->Format.DASH
            path.endsWith(".m3u8")->Format.HLS
            path.endsWith(".mpd")->Format.DASH
            else->if(uri?.scheme?.lowercase(Locale.ROOT) in listOf("http","https"))Format.PROGRESSIVE else Format.AUTO
        }
        candidates=if(uri?.scheme?.lowercase(Locale.ROOT) in listOf("http","https"))
            (listOf(initial,Format.PROGRESSIVE,Format.HLS,Format.DASH)).distinct()
        else listOf(Format.AUTO)
    }
    fun observeMime(mime:String?){
        observed=when(mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)){
            "application/vnd.apple.mpegurl","application/x-mpegurl"->Format.HLS
            "application/dash+xml"->Format.DASH
            else->observed
        }
    }
    fun nextFormat():Boolean {
        val hint=observed;observed=null
        val next=if(hint!=null)candidates.indexOf(hint)else -1
        if(next>index){candidates=candidates.toMutableList().apply{removeAt(next);add(index+1,hint!!)};index++;return true}
        if(index+1>=candidates.size)return false;index++;return true
    }
    fun softwareFallback(available:Boolean,tracks:Int=2):Boolean {
        val requested=tracks and 3
        if(!available||requested==0||(softwareTracks and requested)==requested)return false
        softwareTracks=softwareTracks or requested;return true
    }
    fun tcpFallback():Boolean {if(!rtsp||rtspTcp)return false;rtspTcp=true;return true}
}
