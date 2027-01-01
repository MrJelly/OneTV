package com.tvbridge.app

internal object DeepCleanup {
    private const val MARKER = "__ONE_CLEAN_EXIT__:"
    data class Result(val background:Boolean=false,val issue:String="")

    fun checkedCommand(command:String):String =
        "$command; one_clean_rc=${'$'}?; printf '\\n$MARKER%s\\n' \"${'$'}one_clean_rc\""

    fun succeeded(output:String):Boolean {
        val match=Regex("(?:^|\\r?\\n)$MARKER([0-9]+)\\r?\\n?$").find(output) ?: return false
        val response=output.substring(0,match.range.first)
        return match.groupValues[1]=="0" &&
            !Regex("permission denied|exception|error:|unknown command|not found|failure",RegexOption.IGNORE_CASE).containsMatchIn(response)
    }

    fun run(cancelled:()->Boolean={false},shell:(String,Int)->String):Result {
        if(cancelled())return Result(issue="已取消")
        val background=runCatching{succeeded(shell(checkedCommand("am kill-all"),4000))}.getOrDefault(false)
        if(cancelled())return Result(background=background,issue="已取消")
        return Result(background,if(background)"" else "后台未清理")
    }
}
