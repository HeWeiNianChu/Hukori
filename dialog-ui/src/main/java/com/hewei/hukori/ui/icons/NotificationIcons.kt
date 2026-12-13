package com.hewei.hukori.ui.icons

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Icon
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.*
import java.io.File

/** Bounded software rasterization of the same library/application icons used by the picker. */
object NotificationIcons {
    /** Imports a picker image into the node's own bounded data; no persistent URI grant. */
    fun import(context:Context,uri:String,small:Boolean):String {
        val drawable=requireNotNull(resolve(context,uri,false)?.loadDrawable(context))
        for(size in if(small)listOf(96) else listOf(512,384,256)) {
            val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
            try {
                drawable.setBounds(0,0,size,size);drawable.draw(Canvas(bitmap))
                val output=java.io.ByteArrayOutputStream()
                @Suppress("DEPRECATION")
                check(bitmap.compress(Bitmap.CompressFormat.WEBP,85,output))
                if(output.size()<=49152)return "data:image/webp;base64,"+android.util.Base64.encodeToString(output.toByteArray(),android.util.Base64.NO_WRAP)
            } finally { bitmap.recycle() }
        }
        error("图片压缩后仍超过通知大小限制")
    }
    fun resolve(context:Context,id:String,small:Boolean):Icon? {
        if(id.isBlank())return null
        if(id.startsWith("data:image/webp;base64,")) {
            require(id.length<=65560)
            val bytes=android.util.Base64.decode(id.substringAfter(','),android.util.Base64.NO_WRAP)
            require(bytes.size<=49152)
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            require(bounds.outWidth in 1..512 && bounds.outHeight in 1..512)
            val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: error("通知图片无效")
            return Icon.createWithBitmap(if(small)mask(bitmap) else bitmap)
        }
        val size=if(small)96 else 256
        if(id.startsWith("app:")) {
            val original=context.packageManager.getApplicationIcon(id.removePrefix("app:").removePrefix("//"))
            val drawable=if(small && original is android.graphics.drawable.AdaptiveIconDrawable)original.foreground else original
            val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
            drawable.setBounds(0,0,size,size);drawable.draw(Canvas(bitmap))
            return Icon.createWithBitmap(if(small)mask(bitmap) else bitmap)
        }
        if(id.startsWith("content:") || id.startsWith("file:") || id.startsWith("/")) {
            fun open()=if(id.startsWith("content:"))context.contentResolver.openInputStream(Uri.parse(id)) else File(if(id.startsWith("file:"))Uri.parse(id).path!! else id).inputStream()
            val data=open()?.use { stream->
                val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
                while(output.size()<=4*1024*1024) {
                    val count=stream.read(buffer,0,minOf(buffer.size,4*1024*1024+1-output.size()))
                    if(count<0)break
                    output.write(buffer,0,count)
                }
                output.toByteArray()
             } ?: error("无法读取通知图片")
            require(data.size<=4*1024*1024) { "通知图片最多 4 MiB" }
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true };BitmapFactory.decodeByteArray(data,0,data.size,bounds)
            require(bounds.outWidth>0 && bounds.outHeight>0)
            val options=BitmapFactory.Options().apply { var scale=1;while(bounds.outWidth/scale>1024 || bounds.outHeight/scale>1024)scale*=2;inSampleSize=scale }
            val bitmap=BitmapFactory.decodeByteArray(data,0,data.size,options) ?: error("通知图片格式不支持")
            return Icon.createWithBitmap(if(small)mask(Bitmap.createScaledBitmap(bitmap,size,size,true)) else bitmap)
        }
        val vector=IconRegistry.resolve(id)
        val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(bitmap);canvas.scale(size/vector.viewportWidth,size/vector.viewportHeight)
        fun group(group:VectorGroup) {
            canvas.save();canvas.translate(group.translationX+group.pivotX,group.translationY+group.pivotY)
            canvas.rotate(group.rotation);canvas.scale(group.scaleX,group.scaleY);canvas.translate(-group.pivotX,-group.pivotY)
            if(group.clipPathData.isNotEmpty())canvas.clipPath(PathParser().addPathNodes(group.clipPathData).toPath().asAndroidPath())
            for(i in 0 until group.size)when(val child=group[i]) {
                is VectorGroup->group(child)
                is VectorPath->{
                    val path=PathParser().addPathNodes(child.pathData).toPath().asAndroidPath().apply {
                        fillType=if(child.pathFillType==androidx.compose.ui.graphics.PathFillType.EvenOdd)Path.FillType.EVEN_ODD else Path.FillType.WINDING
                    }
                    val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=if(small)Color.WHITE else Color.DKGRAY }
                    if(child.fill!=null) { paint.style=Paint.Style.FILL;paint.alpha=(child.fillAlpha*255).toInt();canvas.drawPath(path,paint) }
                    if(child.stroke!=null) { paint.style=Paint.Style.STROKE;paint.strokeWidth=child.strokeLineWidth;paint.alpha=(child.strokeAlpha*255).toInt();paint.strokeCap=Paint.Cap.ROUND;paint.strokeJoin=Paint.Join.ROUND;canvas.drawPath(path,paint) }
                }
            }
            canvas.restore()
        }
        group(vector.root)
        return Icon.createWithBitmap(bitmap)
    }
    private fun mask(source:Bitmap):Bitmap {
        val result=Bitmap.createBitmap(source.width,source.height,Bitmap.Config.ARGB_8888)
        Canvas(result).drawBitmap(source,0f,0f,Paint(Paint.ANTI_ALIAS_FLAG).apply { colorFilter=PorterDuffColorFilter(Color.WHITE,PorterDuff.Mode.SRC_IN) })
        return result
    }
}
