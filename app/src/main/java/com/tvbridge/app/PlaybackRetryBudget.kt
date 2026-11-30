package com.tvbridge.app

internal class PlaybackRetryBudget(private val limit:Int=2) {
    var used=0; private set
    fun reset(){used=0}
    fun retry(now:Long,playingSince:Long):Boolean {
        if(playingSince>0&&now-playingSince>=10_000)reset()
        if(used>=limit)return false
        used++
        return true
    }
}
