package com.tvbridge.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText

open class TvEditText(context:Context):EditText(context){
    init{
        val noActionMode=object:ActionMode.Callback{
            override fun onCreateActionMode(mode:ActionMode,menu:Menu)=false
            override fun onPrepareActionMode(mode:ActionMode,menu:Menu)=false
            override fun onActionItemClicked(mode:ActionMode,item:MenuItem)=false
            override fun onDestroyActionMode(mode:ActionMode){}
        }
        customSelectionActionModeCallback=noActionMode
        if(Build.VERSION.SDK_INT>=23)customInsertionActionModeCallback=noActionMode
    }
    override fun onInitializeAccessibilityNodeInfo(info:AccessibilityNodeInfo){
        runCatching{super.onInitializeAccessibilityNodeInfo(info)}
    }
    override fun performLongClick():Boolean{
        showEditMenu()
        return true
    }
    private fun clipboard()=context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    private fun clipText()=runCatching{
        clipboard()?.primaryClip?.takeIf{it.itemCount>0}?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }.getOrDefault("")
    private fun showEditMenu(){
        val clip=clipText()
        val labels=mutableListOf<String>()
        val icons=mutableListOf<String>()
        val actions=mutableListOf<()->Unit>()
        if(clip.isNotEmpty()){
            labels.add("粘贴")
            icons.add("plus")
            actions.add{paste(clip)}
        }
        if(text.isNotEmpty()){
            labels.add("复制")
            icons.add("layers")
            actions.add{copy()}
            labels.add("全选")
            icons.add("check")
            actions.add{selectAll()}
            labels.add("清空")
            icons.add("trash")
            actions.add{setText("")}
        }
        if(labels.isEmpty())return
        NativeUi.show(android.app.AlertDialog.Builder(context).setTitle("编辑")
            .setNegativeButton("取消",null),widthDp=240,anchor=this,listIcons=icons,listItems=labels,browserStyle=GlassUi.activity(context)?.javaClass?.name=="com.tvbridge.app.BrowserActivity",onListItem={which->
                actions[which]()
                post{requestFocus()}
            })
    }
    private fun paste(clip:String){
        val start=selectionStart.takeIf{it>=0}?:text.length
        val end=selectionEnd.takeIf{it>=0}?:start
        text.replace(minOf(start,end),maxOf(start,end),clip)
        setSelection((minOf(start,end)+clip.length).coerceAtMost(text.length))
    }
    private fun copy(){
        val start=selectionStart.takeIf{it>=0}?:0
        val end=selectionEnd.takeIf{it>=0}?:start
        val selected=if(end>start)text.subSequence(start,end).toString() else text.toString()
        if(selected.isEmpty())return
        runCatching{clipboard()?.setPrimaryClip(ClipData.newPlainText("OneTV",selected))}
    }
}
