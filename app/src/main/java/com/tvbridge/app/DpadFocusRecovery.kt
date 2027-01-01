package com.tvbridge.app

import android.view.KeyEvent
import android.view.View
import java.lang.ref.WeakReference

internal class DpadFocusRecovery(root:View) {
    private val owner=WeakReference(root)

    private fun eligible(root:View,view:View?):Boolean {
        if(view==null||view===root||!view.isShown||!view.isEnabled||!view.isFocusable)return false
        var node:View?=view
        while(node!=null){if(node===root)return true;node=node.parent as? View}
        return false
    }

    fun recover(event:KeyEvent):Boolean {
        if(event.action!=KeyEvent.ACTION_DOWN||event.repeatCount!=0||
            event.keyCode !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT)return false
        val root=owner.get()?:return false
        if(eligible(root,root.findFocus()))return false
        return root.getFocusables(View.FOCUS_FORWARD)
            .any{eligible(root,it)&&it.requestFocusFromTouch()}
    }
}
