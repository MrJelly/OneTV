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

    internal data class Status(val home:Boolean,val guard:Boolean,val background:Boolean,
                               val bound:Boolean=guard,val requested:Boolean=true) {
        val guarding get() = requested && bound && background
        val enabled get() = home || guarding
        val label get() = when {
            enabled -> "已开启"
            !requested&&!home -> "未开启"
            else -> "待授权"
        }
        val configured get() = home || (guard && background)
    }

    internal fun status(context:Context):Status {
        val home=DesktopTakeover.defaultHome(context)?.packageName==context.packageName
        val requested=DesktopTakeover.wanted(context)
        val bound=DesktopGuardService.connected
        val guard=requested && (bound || DesktopTakeover.guardListed(context))
        return Status(home,guard,DesktopPolicy.stockHomeBackgroundAllowed(context),bound,requested)
    }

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

internal object TakeoverFlow {
    const val ADB=1
    const val ACCESS=2
    const val BACKGROUND=4
    const val HOME=8
    const val REVOKE=16
    const val OVERLAY=32
    const val LISTENER=64
    const val USAGE=128

    enum class Kind { SETUP, RESTORE }
    enum class Step { ADB, ACCESS, BACKGROUND, OVERLAY, LISTENER, USAGE, HOME, REVOKE, FAIL_VENDOR, DONE }

    data class Snapshot(val home:Boolean,val bound:Boolean,val background:Boolean,val miui:Boolean,
                        val vendor:Boolean,val boot:Boolean,val needsHome:Boolean,
                        val overlay:Boolean=true,val listener:Boolean=true,val usage:Boolean=true)

    fun next(kind:Kind,tried:Int,s:Snapshot):Step = when(kind){
        Kind.SETUP->when{
            tried and ADB==0->Step.ADB
            !s.bound&&tried and ACCESS==0->Step.ACCESS
            !s.bound->Step.DONE
            s.miui&&!s.background&&tried and BACKGROUND==0->Step.BACKGROUND
            !s.overlay&&tried and OVERLAY==0->Step.OVERLAY
            !s.listener&&tried and LISTENER==0->Step.LISTENER
            !s.usage&&tried and USAGE==0->Step.USAGE
            !s.home&&tried and HOME==0->Step.HOME
            else->Step.DONE
        }
        Kind.RESTORE->when{
            (s.vendor||s.boot)&&tried and REVOKE==0->Step.REVOKE
            s.vendor->Step.FAIL_VENDOR
            s.needsHome&&tried and HOME==0->Step.HOME
            else->Step.DONE
        }
    }
}
