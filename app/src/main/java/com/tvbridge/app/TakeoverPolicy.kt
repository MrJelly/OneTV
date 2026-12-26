package com.tvbridge.app

import android.content.Context

object TakeoverPolicy {
    data class Policy(
        val passKeys: Boolean,
        val volumeFilterUnsafe: Boolean,
        val backOnPause: Boolean,
        val xiaomiInput: Boolean,
        val watchForeground: Boolean,
        val otherFilter: Boolean,
        val neverFilterKeys: Boolean,
        val filterHomeWhenDefault: Boolean,
        val bootStockMs: Int
    )

    internal data class Status(val home:Boolean,val guard:Boolean,val background:Boolean) {
        val configured get() = home || (guard && background)
    }

    internal fun status(context:Context):Status {
        val home=DesktopTakeover.defaultHome(context)?.packageName==context.packageName
        val guard=!home&&DesktopTakeover.wanted(context)&&DesktopTakeover.guardReady(context)
        return Status(home,guard,home||DesktopPolicy.stockHomeBackgroundAllowed(context))
    }

    fun configured(context:Context)=status(context).configured

    fun resolve(context: Context): Policy {
        DeviceProfile.ensure(context)
        val rules = DeviceAdapters.profile(context)
        return Policy(
            passKeys = DeviceProfile.passKeys,
            volumeFilterUnsafe = DeviceProfile.volumeFilterUnsafe,
            backOnPause = DeviceProfile.backOnPause,
            xiaomiInput = DeviceProfile.xiaomiInput,
            watchForeground = DeviceProfile.watchForeground,
            otherFilter = DeviceProfile.otherFilter,
            neverFilterKeys = rules.neverFilterKeys,
            filterHomeWhenDefault = rules.filterHomeWhenDefault,
            bootStockMs = rules.bootStockMs
        )
    }
}

internal class GuardSetup(var attempts:Int = -1) {
    enum class Step(val tip:String) {
        ACCESS("请开启 One 桌面守护无障碍服务"),
        BACKGROUND("请允许 One 后台弹出界面"),
        HOME("请选择 One 为默认桌面"),
        USAGE("请允许 One 访问使用情况")
    }

    val active get() = attempts >= 0
    fun stop(){ attempts = -1 }
    fun begin(){ attempts = 0 }

    fun next(state:TakeoverPolicy.Status,stock:Boolean,needsUsage:Boolean):Step? {
        fun fresh(step:Step) = attempts and (1 shl step.ordinal) == 0
        if(!active)return null
        val step=when{
            state.home -> null
            state.configured -> if(needsUsage&&fresh(Step.USAGE))Step.USAGE else null
            !stock&&fresh(Step.HOME) -> Step.HOME
            !state.guard&&fresh(Step.ACCESS) -> Step.ACCESS
            stock&&!state.background&&fresh(Step.BACKGROUND) -> Step.BACKGROUND
            else -> null
        }
        if(step==null)stop() else attempts=attempts or (1 shl step.ordinal)
        return step
    }
}
