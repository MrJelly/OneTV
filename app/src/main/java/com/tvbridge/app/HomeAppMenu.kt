package com.tvbridge.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup

class HomeAppMenu(private val context:Context,private val launcherApps:LauncherApps,private val host:Host){
    interface Host{
        val scale:Float
        val darkHome:Boolean
        fun tileKey(tile:AppTileView):String
        fun isMoving():Boolean
        fun enterMove(id:String)
        fun refreshApps()
        fun focusEntry(id:String)
        fun focusFirst()
        fun invalidate()
        fun requestLayout()
    }
    private var popup:android.widget.PopupWindow?=null
    private var menuList:com.tvbridge.browserui.UnifiedList?=null
    private var selection=0
    private var entryId:String?=null
    private var choices:List<String> = emptyList()
    var openerDownTime:Long?=null
    var heldConfirmDownTime:Long?=null
    fun isShowing()=popup?.isShowing==true
    fun dismiss(){popup?.dismiss()}

    fun consumeMenuConfirm(event:KeyEvent):Boolean {
        if(event.keyCode!=KeyEvent.KEYCODE_DPAD_CENTER&&event.keyCode!=KeyEvent.KEYCODE_ENTER&&event.keyCode!=KeyEvent.KEYCODE_NUMPAD_ENTER)return false
        if(event.action==KeyEvent.ACTION_UP){
            heldConfirmDownTime=null
            val consume=openerDownTime!=null
            openerDownTime=null
            return consume
        }
        if(openerDownTime!=null||event.repeatCount>0&&(isShowing()||host.isMoving()))return true
        if(event.action==KeyEvent.ACTION_DOWN&&event.repeatCount==0){
            openerDownTime=null
            heldConfirmDownTime=event.downTime
        }
        return false
    }

    fun handleKey(code:Int):Boolean{
        val popup=popup?.takeIf{it.isShowing}?:return false
        val selected=selection;val entry=entryId?:return false
        when(code){
            KeyEvent.KEYCODE_BACK,KeyEvent.KEYCODE_MENU->popup.dismiss()
            KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER->if(selected==0)host.enterMove(entry)else menuList?.activate()
            KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN->menuList?.handleKeyCode(code)
            KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT->if(selected==0)host.enterMove(entry)
            else->return false
        };return true
    }

    fun show(anchor:AppTileView){
        if(popup?.isShowing==true||host.isMoving())return
        val scale=host.scale
        val id=host.tileKey(anchor)
        val entry=anchor.tag as? LauncherApps.Entry
        val bootAction=if(launcherApps.bootApp()==id)"取消开机时打开" else "开机时打开"
        val folder=id.takeIf{it.startsWith("folder:")}?.removePrefix("folder:")
        val choices=if(folder!=null)mutableListOf("移动","重命名文件夹","解散文件夹")
            else mutableListOf("移动","移到文件夹","从主屏幕隐藏","应用信息",bootAction)
        if(entry!=null){
            val flags=try{context.packageManager.getApplicationInfo(entry.component.packageName,0).flags}catch(_:Exception){android.content.pm.ApplicationInfo.FLAG_SYSTEM}
            if(flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM==0)choices.add("卸载应用")else if(flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP!=0)choices.add("卸载更新")
        }
        this.choices=choices
        entryId=id;selection=0
        val rowHeight=(76*scale).toInt()
        val menuPadding=(10*scale).toInt()
        val menuHeight=rowHeight*choices.size+2*menuPadding
        val inset=(12*scale).toInt()
        val frame=android.graphics.Rect().also{anchor.getWindowVisibleDisplayFrame(it)}
        val location=IntArray(2).also{anchor.getLocationOnScreen(it)}
        val popupWidth=(320*scale).toInt().coerceAtMost((frame.width()-2*inset).coerceAtLeast(1))
        val left=(location[0]+(anchor.width-popupWidth)/2).coerceIn(frame.left+inset,(frame.right-popupWidth-inset).coerceAtLeast(frame.left+inset))
        val above=location[1]-menuHeight-inset
        val below=location[1]+anchor.height+inset
        val top=(if(above>=frame.top+inset)above else below).coerceIn(frame.top+inset,(frame.bottom-menuHeight-inset).coerceAtLeast(frame.top+inset))
        GlassUi.invalidateScene();GlassUi.prepareScene(context)
        val unified=com.tvbridge.browserui.UnifiedList(context,scale,com.tvbridge.browserui.UnifiedList.Style(
            rowHeightDp=38,gapDp=0,paddingDp=5,panelBackground=false,rowPaddingDp=14,showCheck=false,
            textColor=0xffedf2fa.toInt(),
            rowBackground={_,_,_->android.graphics.drawable.StateListDrawable().apply{
                addState(intArrayOf(android.R.attr.state_selected),menuItemBackground(true))
                addState(intArrayOf(android.R.attr.state_pressed),menuItemBackground(true))
                addState(intArrayOf(),menuItemBackground(false))
            }}
        ))
        menuList=unified
        unified.onFocusChanged={selection=it}
        unified.setRows(choices.mapIndexed{position,label->
            com.tvbridge.browserui.UnifiedList.Row(label,textColor=if(label.startsWith("卸载"))0xffffa3ad.toInt() else 0xffedf2fa.toInt()){
                when(label){
                    "移动"->host.enterMove(id)
                    "重命名文件夹"->{popup?.dismiss();if(folder!=null)renameFolder(folder)}
                    "解散文件夹"->{
                        popup?.dismiss()
                        if(folder!=null)NativeUi.show(android.app.AlertDialog.Builder(context).setTitle("解散文件夹")
                            .setMessage("文件夹内的应用会回到首页。")
                            .setPositiveButton("解散"){_,_->launcherApps.dissolveFolder(folder);host.refreshApps();host.focusFirst()}
                            .setNegativeButton("取消",null))
                    }
                    "移到文件夹"->{popup?.dismiss();chooseFolder(id,anchor)}
                    "从主屏幕隐藏"->{popup?.dismiss();launcherApps.setHidden(id,true);host.refreshApps();host.focusFirst()}
                    bootAction->{popup?.dismiss();val on=launcherApps.toggleBootApp(id);NativeUi.notice(context,if(on)"开机时打开 ${anchor.title}" else "已取消开机打开")}
                    "应用信息"->{popup?.dismiss();if(entry==null)showModuleDetails(anchor) else try{context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+entry.component.packageName)))}catch(_:Exception){NativeUi.notice(context,"无法打开应用信息")}}
                    else->{if(entry!=null){popup?.dismiss();try{context.startActivity(Intent(Intent.ACTION_DELETE,Uri.parse("package:"+entry.component.packageName)))}catch(_:Exception){NativeUi.notice(context,"系统未提供卸载入口")}}}
                }
            }
        })
        val popup=android.widget.PopupWindow(unified,popupWidth,menuHeight,false);this.popup=popup
        popup.setBackgroundDrawable(GlassUi.sceneGlass(anchor,20f,screenLeft=left,screenTop=top))
        popup.isOutsideTouchable=true
        popup.setOnDismissListener{this.popup=null;menuList=null;entryId=null;host.refreshApps();host.focusEntry(id);host.invalidate()}
        popup.showAtLocation(anchor,Gravity.NO_GRAVITY,left,top)
        anchor.post{if(popup.isShowing)unified.focusInitial()}
        host.requestLayout();host.invalidate()
    }
    private fun chooseFolder(id:String,anchor:AppTileView){
        val scale=host.scale
        val names=launcherApps.folderNames()
        fun assign(name:String){launcherApps.moveToFolder(id,name);host.refreshApps();host.focusFirst()}
        var picker:android.app.AlertDialog?=null
        fun back(){picker?.dismiss();show(anchor)}
        val pendingRows=mutableListOf<com.tvbridge.browserui.UnifiedList.Row>()
        fun addRow(title:String,glyph:String,action:()->Unit){
            pendingRows+=com.tvbridge.browserui.UnifiedList.Row(title,icon=glyph){picker?.dismiss();action()}
        }
        addRow("新建文件夹","plus"){
            val field=TvEditText(android.view.ContextThemeWrapper(context,R.style.FolderInput)).apply{
                hint="文件夹名称";isSingleLine=true
                val defaultName=if("文件夹" !in names)"文件夹" else
                    generateSequence(2){it+1}.map{"文件夹 $it"}.first{it !in names}
                setText(defaultName)
                setSelectAllOnFocus(true)
                if(android.os.Build.VERSION.SDK_INT>=29){
                    textCursorDrawable=GradientDrawable().apply{
                        setColor(if(host.darkHome)0xffa9d5ff.toInt() else 0xff245a94.toInt())
                        setSize((4*scale).toInt().coerceAtLeast(2),-1)
                    }
                }
                filters=arrayOf(android.text.InputFilter.LengthFilter(20))
                NativeUi.textSize(this,32f);setTextColor(GlassUi.ink(context))
                setHintTextColor(GlassUi.ink(context) and 0x75ffffff)
                background=GlassUi.surface(this,14f,plain=true)
                setPadding((20*scale).toInt(),(14*scale).toInt(),(20*scale).toInt(),(14*scale).toInt())
                gravity=Gravity.CENTER_VERTICAL
                minHeight=(80*scale).toInt()
            }
            val editor=NativeUi.show(android.app.AlertDialog.Builder(context).setTitle("新建文件夹").setView(field)
                .setPositiveButton("创建",null).setNegativeButton("取消",null),widthDp=280,initialFocus=field)
            editor.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener{
                val name=field.text.toString().trim()
                if(name.isBlank())field.error="请输入文件夹名称"
                else if(name in names)field.error="文件夹已存在"
                else{editor.dismiss();assign(name)}
            }
        }
        names.forEach{name->addRow(name,"folder"){assign(name)}}
        val rows=com.tvbridge.browserui.UnifiedList(context,scale,com.tvbridge.browserui.UnifiedList.Style(
            rowHeightDp=38,gapDp=4,paddingDp=0,iconSizeDp=16,panelBackground=false,rowPaddingDp=10,showCheck=false,
            textColor=GlassUi.colors(context).defaultColor,
            rowBackground={rowView,_,_->GlassUi.surface(rowView,16f,border=false,plain=true)},
            iconDrawable={key,color->AppIcons.Vector(key){color}}
        ))
        rows.setRows(pendingRows,7)
        picker=NativeUi.show(android.app.AlertDialog.Builder(context).setTitle("移到文件夹").setView(rows)
            .setNegativeButton("返回"){_,_->back()},widthDp=220,anchor=anchor,initialFocus=rows.listView)
        rows.post{rows.focusInitial()}
        picker?.setOnCancelListener{show(anchor)}
    }
    private fun renameFolder(name:String){
        val scale=host.scale
        val field=TvEditText(android.view.ContextThemeWrapper(context,R.style.FolderInput)).apply{
            setText(name);selectAll();isSingleLine=true
            if(android.os.Build.VERSION.SDK_INT>=29){
                textCursorDrawable=GradientDrawable().apply{
                    setColor(if(host.darkHome)0xffa9d5ff.toInt() else 0xff245a94.toInt())
                    setSize((4*scale).toInt().coerceAtLeast(2),-1)
                }
            }
            filters=arrayOf(android.text.InputFilter.LengthFilter(20))
            NativeUi.textSize(this,32f);setTextColor(GlassUi.ink(context))
            background=GlassUi.surface(this,14f,plain=true)
            setPadding((20*scale).toInt(),(14*scale).toInt(),(20*scale).toInt(),(14*scale).toInt())
            gravity=Gravity.CENTER_VERTICAL
            minHeight=(80*scale).toInt()
        }
        val dialog=NativeUi.show(android.app.AlertDialog.Builder(context).setTitle("重命名文件夹").setView(field)
            .setPositiveButton("保存",null).setNegativeButton("取消",null),widthDp=280,initialFocus=field)
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener{
            val next=field.text.toString().trim()
            if(next==name){dialog.dismiss();return@setOnClickListener}
            if(!launcherApps.renameFolder(name,next)){field.error="请输入未使用的名称";return@setOnClickListener}
            dialog.dismiss()
            host.refreshApps()
            host.focusEntry("folder:"+next)
        }
    }
    private fun showModuleDetails(tile:AppTileView){
        val description=when(host.tileKey(tile)){
            "module:live"->"观看直播频道。"
            "module:files"->"查看和管理手机发送到 One 的文件。"
            LauncherApps.STOCK_HOME_ID->"打开电视自带的原厂桌面。"
            else->"浏览网页和播放网页视频。"
        }
        NativeUi.show(android.app.AlertDialog.Builder(context).setTitle(tile.title).setMessage(description).setPositiveButton("关闭",null))
    }
    private fun menuItemBackground(selected:Boolean)=GradientDrawable().apply{
        cornerRadius=18*host.scale
        setColor(if(selected)0x33ffffff else Color.TRANSPARENT)
        if(selected)setStroke((2*host.scale).toInt().coerceAtLeast(1),0xf0ffffff.toInt())
    }
}
