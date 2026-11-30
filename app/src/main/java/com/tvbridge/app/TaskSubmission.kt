package com.tvbridge.app

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal object TaskSubmission {
    fun submit(executor:Executor,onRejected:()->Unit,task:()->Unit):Boolean = try {
        executor.execute(task)
        true
    } catch(_:RejectedExecutionException) {
        onRejected()
        false
    }
}
