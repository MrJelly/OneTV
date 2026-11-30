package com.tvbridge.app

internal class BootRemotePromptPolicy {
    companion object{const val DELAY_MS=40_000L}
    enum class State{WAITING,READY,FINISHED}
    private var startedAt:Long?=null
    private var inputSeen=false
    private var shown=false
    fun start(now:Long){if(startedAt==null)startedAt=now}
    fun input(){inputSeen=true}
    fun remaining(now:Long)=(DELAY_MS-(now-(startedAt?:now))).coerceAtLeast(0L)
    fun state(now:Long):State = when{
        startedAt==null||inputSeen||shown->State.FINISHED
        remaining(now)>0->State.WAITING
        else->State.READY
    }
    fun shown(now:Long):Boolean{
        if(state(now)!=State.READY)return false
        shown=true;return true
    }
}
