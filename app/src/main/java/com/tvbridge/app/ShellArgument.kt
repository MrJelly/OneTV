package com.tvbridge.app

internal object ShellArgument {
    fun quote(value:String)="'"+value.replace("'","'\"'\"'")+"'"
}
