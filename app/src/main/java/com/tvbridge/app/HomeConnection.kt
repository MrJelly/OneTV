package com.tvbridge.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter

class HomeConnection(private val button:View,private val invalidate:()->Unit){
    private var qr:Bitmap?=null
    private var payload=""
    private var address=""
    private var code=""
    private var connected=0
    private var notice=""
    private val mainHandler=android.os.Handler(android.os.Looper.getMainLooper())
    fun update(base:String,pin:String,invite:String,count:Int,message:String):Boolean{
        val connectionChanged=address!=base||code!=pin||payload!=invite||connected!=count
        address=base;code=pin;connected=count;button.contentDescription="控制中心"+(if(count>0)"，手机已连接" else "");notice=message
        if(payload!=invite){
            payload=invite;qr=null
            if(invite.isNotEmpty())AppThreads.onIo(onRejected={payload="";invalidate()}){
                val image=try{
                    val matrix=QRCodeWriter().encode(invite,BarcodeFormat.QR_CODE,1,1,mapOf(EncodeHintType.MARGIN to 2))
                    val moduleScale=(480/matrix.width).coerceAtLeast(1)
                    val size=matrix.width*moduleScale
                    val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
                    val canvas=Canvas(bitmap)
                    val radius=size*0.08f
                    val bgPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.WHITE}
                    canvas.drawRoundRect(RectF(0f,0f,size.toFloat(),size.toFloat()),radius,radius,bgPaint)
                    val fgPaint=Paint().apply{color=0xff191727.toInt()}
                    for(y in 0 until matrix.height){
                        val top=(y*moduleScale).toFloat()
                        val bottom=top+moduleScale
                        for(x in 0 until matrix.width){
                            if(matrix[x,y]){
                                val left=(x*moduleScale).toFloat()
                                canvas.drawRect(left,top,left+moduleScale,bottom,fgPaint)
                            }
                        }
                    }
                    bitmap
                }catch(_:WriterException){null}
                mainHandler.post{
                    if(payload==invite){qr=image;invalidate()}
                }
            }
        }
        return connectionChanged
    }
    fun qrBitmap()=qr
    fun count()=connected
    fun lineText()=listOf(address.ifEmpty{"请先联网"},if(code.isNotEmpty())"配对码  $code" else "").filter{it.isNotEmpty()}.joinToString("    ")
}
