package me.rerere.rikkahub.data.orbis.market

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal fun topicPaperText(topic:JsonObject):String = buildString {
    append(topic.ms("title"));append("\n\n");append(topic.ms("body"))
    if(topic.ms("guide").isNotBlank()) {append("\n\n怎么玩\n");append(topic.ms("guide"))}
    append("\n\n— ");append(topic["author"]?.jsonObject?.ms("name"));append(" · Orbis话题纸条\n")
    append("话题 ");append(topic.ms("id"));append(" · 第");append(topic.mi("revision"));append("版\n允许复制、截图、改编")
}

/** Render the full paper, never the screen/chat. Very long papers become numbered pages. */
internal suspend fun saveTopicImages(context:Context,topic:JsonObject):Int = withContext(Dispatchers.IO) {
    val paint=TextPaint(Paint.ANTI_ALIAS_FLAG).apply {textSize=38f;color=0xff39352f.toInt();typeface=Typeface.create("serif",Typeface.NORMAL)}
    val text=topicPaperText(topic)
    val layout=StaticLayout.Builder.obtain(text,0,text.length,paint,920).setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(true).setLineSpacing(12f,1f).build()
    val pages=mutableListOf<Pair<Int,Int>>()
    var line=0
    while(line<layout.lineCount) {
        val start=layout.getLineTop(line);var end=line+1
        while(end<layout.lineCount && layout.getLineBottom(end)-start<5200) end++
        pages+=start to layout.getLineTop(end);line=end
    }
    val saved=mutableListOf<android.net.Uri>()
    try {
        pages.forEachIndexed { index,(start,end) ->
            val bitmap=Bitmap.createBitmap(1080,end-start+200,Bitmap.Config.ARGB_8888)
            try {
                val canvas=Canvas(bitmap);canvas.drawColor(0xfff8f1e4.toInt())
                val lines=Paint().apply {color=0xffe0d4c0.toInt();strokeWidth=1f}
                var y=100f;while(y<bitmap.height-80) {canvas.drawLine(70f,y,1010f,y,lines);y+=60f}
                canvas.save();canvas.clipRect(80f,80f,1000f,(end-start+80).toFloat());canvas.translate(80f,80f-start);layout.draw(canvas);canvas.restore()
                canvas.drawText("话题纸条 · ${index+1} / ${pages.size}",80f,bitmap.height-35f,paint.apply {textSize=24f})
                paint.textSize=38f
                val values=ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME,"Orbis话题-${topic.ms("id")}-${System.currentTimeMillis()}-${index+1}.png")
                    put(MediaStore.Images.Media.MIME_TYPE,"image/png");put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/Orbis话题")
                    put(MediaStore.Images.Media.IS_PENDING,1)
                }
                val uri=context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values) ?: error("无法保存图片")
                saved+=uri
                context.contentResolver.openOutputStream(uri)?.use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) } ?: error("无法写入图片")
            } finally {bitmap.recycle()}
        }
        saved.forEach {context.contentResolver.update(it,ContentValues().apply {put(MediaStore.Images.Media.IS_PENDING,0)},null,null)}
        pages.size
    } catch(e:Exception) {saved.forEach {runCatching {context.contentResolver.delete(it,null,null)}};throw e}
}
