package com.tvbridge.app

import org.json.JSONArray
import org.json.JSONObject

object PlaybackDiagnostics {
    private var state = JSONObject()
    private val loads = ArrayDeque<JSONObject>()

    @Synchronized fun start(name:String, url:String, line:Int) {
        state = JSONObject().put("channel",name).put("url",url).put("line",line)
        loads.clear()
    }
    @Synchronized fun update(key:String, value:Any) { state.put(key,value) }
    @Synchronized fun buffer(durationMs:Long,allocatedBytes:Int,loading:Boolean) {
        state.put("bufferedMs",durationMs).put("allocatedBytes",allocatedBytes).put("loading",loading)
            .put("peakAllocatedBytes",maxOf(allocatedBytes,state.optInt("peakAllocatedBytes")))
            .put("bufferSampleAt",System.currentTimeMillis())
    }
    @Synchronized fun rebufferStarted() { state.put("rebufferCount",state.optInt("rebufferCount")+1) }
    @Synchronized fun rebufferEnded(durationMs:Long) {
        state.put("lastRebufferMs",durationMs).put("totalRebufferMs",state.optLong("totalRebufferMs")+durationMs)
    }
    @Synchronized fun droppedFrames(count:Int,intervalMs:Long) {
        state.put("lastDroppedFrames",count).put("droppedIntervalMs",intervalMs)
            .put("droppedEvents",state.optInt("droppedEvents")+1)
            .put("totalDroppedFrames",state.optLong("totalDroppedFrames")+count)
    }
    @Synchronized fun audioUnderrun(elapsedMs:Long) {
        state.put("audioUnderrunCount",state.optInt("audioUnderrunCount")+1)
            .put("audioUnderrunMs",state.optLong("audioUnderrunMs")+elapsedMs.coerceAtLeast(0L))
    }
    @Synchronized fun frameRate(videoFps:Float, displayHz:Float) {
        if (videoFps.isFinite() && videoFps > 1f) state.put("videoFrameRate", kotlin.math.round(videoFps * 100f) / 100.0)
        if (displayHz.isFinite() && displayHz > 1f) state.put("displayRefreshRate", kotlin.math.round(displayHz * 100f) / 100.0)
        cadenceMismatch(videoFps, displayHz)?.let { state.put("cadenceMismatch", it) }
    }
    fun cadenceMismatch(videoFps:Float, displayHz:Float):Boolean? {
        if (!videoFps.isFinite() || !displayHz.isFinite() || videoFps <= 1f || displayHz <= 1f) return null
        val ratio = displayHz / videoFps
        val nearest = maxOf(1, kotlin.math.round(ratio).toInt())
        val error = kotlin.math.abs(ratio - nearest) / nearest
        return error > 0.02f
    }
    @Synchronized fun load(phase:String, request:String, response:String, durationMs:Long, bytes:Long,
                           status:Int?, headers:Map<out String?,List<String>?>, detail:String="") {
        val selected=JSONObject()
        headers.forEach{(key,value)->
            if(key!=null&&key.lowercase() in setOf("date","age","cache-control","content-type","server","x-cache","via"))
                selected.put(key,value.orEmpty().joinToString(", ").take(300))
        }
        loads.addLast(JSONObject().put("time",System.currentTimeMillis()).put("phase",phase)
            .put("request",request).put("response",response).put("durationMs",durationMs)
            .put("bytes",bytes).put("http",status?:JSONObject.NULL).put("headers",selected).put("detail",detail.take(500)))
        while(loads.size>24)loads.removeFirst()
    }
    @Synchronized fun snapshot():String = JSONObject(state.toString())
        .put("loads",JSONArray(loads.map{JSONObject(it.toString())})).toString()
}
