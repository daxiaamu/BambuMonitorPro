package com.daxiaamu.bambumonitor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Drawn from the supplied panel reference. The three separate outlines
// remain hollow when Icon applies the enabled/disabled or confirmation tint.
internal val SkipPartsIcon:ImageVector by lazy {
    ImageVector.Builder("SkipParts",24.dp,24.dp,24f,24f).apply {
        val ink=SolidColor(Color.Black)
        path(stroke=ink,strokeLineWidth=1.9f,strokeLineCap=StrokeCap.Round){
            moveTo(2.3f,12.25f)
            curveTo(2.8f,7.4f,6.65f,3.7f,11.35f,3.7f)
            curveTo(14.7f,3.7f,17.15f,5.45f,19.35f,8.45f)
        }
        path(fill=ink){
            moveTo(22.75f,4.38f)
            lineTo(22.75f,12.12f)
            lineTo(15.01f,12.12f)
            close()
        }
        path(stroke=ink,strokeLineWidth=1.3f){
            for(x in listOf(2.75f,9.9f,17.05f)){
                moveTo(x+.76f,16.5f)
                lineTo(x+3.44f,16.5f)
                quadTo(x+4.2f,16.5f,x+4.2f,17.26f)
                lineTo(x+4.2f,19.94f)
                quadTo(x+4.2f,20.7f,x+3.44f,20.7f)
                lineTo(x+.76f,20.7f)
                quadTo(x,20.7f,x,19.94f)
                lineTo(x,17.26f)
                quadTo(x,16.5f,x+.76f,16.5f)
                close()
            }
        }
    }.build()
}

// Decode only when the picker is open. Do not scale, filter or blend the ID pixels.
internal class PickImage(val size:Int,val ids:IntArray){
    fun at(x:Float,y:Float):Int?{
        if(x<0 || x>=1 || y<0 || y>=1)return null
        return ids[(y*size).toInt()*size+(x*size).toInt()].takeIf{it>0}
    }
    fun paint(selected:Set<Int>,skipped:Set<Int>):ImageBitmap{
        val colors=IntArray(ids.size){i->
            when(val id=ids[i]){
                0 -> 0
                in skipped -> 0xff505d6d.toInt()
                in selected -> 0xffffa450.toInt()
                else -> 0xffa5d2f8.toInt()
            }
        }
        return Bitmap.createBitmap(colors,size,size,Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    companion object {
        fun read(map:PartMap):PickImage?{
            val bytes=map.pick?:return null
            val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            val n=bounds.outWidth
            if(n !in 1..1024 || bounds.outHeight!=n)return null
            val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size)?:return null
            val ids=IntArray(n*n)
            try{bitmap.getPixels(ids,0,n,0,0,n,n)}finally{bitmap.recycle()}
            val seen=mutableSetOf<Int>()
            for(i in ids.indices){
                val pixel=ids[i]
                val id=if(pixel ushr 24!=255)0 else
                    ((pixel ushr 16) and 255) or (pixel and 0xff00) or ((pixel and 255) shl 16)
                ids[i]=if(id!=0 && id in map.ids){seen+=id;id}else 0
            }
            return if(seen.containsAll(map.ids-map.excluded))PickImage(n,ids) else null
        }
        fun demo()=PickImage(200,IntArray(40000){i->
            val x=i%200
            val y=i/200
            when{
                x in 20..180 && y in 22..78 && ((x-100)*(x-100)>100 || y<50)->8
                x in 22..83 && y in 102..174 ->12
                (x-142)*(x-142)+(y-138)*(y-138) in 196..1444->16
                else ->0
            }
        })
    }
}
private val demoPlate=Plate(1,parts=PartMap.from(listOf(Part(8,"底座"),Part(12,"支架"),Part(16,"定位环"))))

@Composable internal fun SkipSheet(app:PanelApp,report:Report,demo:Boolean,mockSkipped:Set<Int>,
                                   simulate:(Set<Int>)->Unit,close:()->Unit){
    val cache=app.bambu.previews
    val entry=if(demo)null else cache.state.collectAsState().value?.takeIf{
        it.source.matches(report) && it.source.run==report.printRun
    }
    val plate=if(demo)demoPlate else entry?.preview?.plate
    val source=if(demo)PrintSource(report.connectionId,report.printRun,report.modelKey()) else entry?.source
    val r=if(demo)report.copy(skipped=mockSkipped) else report
    var selected by remember(source,plate,r.skipped){mutableStateOf(emptySet<Int>())}
    var review by remember(source,plate,r.skipped){mutableStateOf(false)}
    Sheet(if(review)"确认跳过 ${selected.size} 件？" else "跳件",close,700.dp,header={
        if(demo)Txt("演示",14,Amber)
        else if(plate!=null && plate.number>0)Txt("第 ${plate.number} 盘",14,Muted)
    }){
        if(plate==null || source==null){
            val note=entry?.preview?.note.orEmpty()
            Txt(note.ifBlank{"等待匹配当前任务的切片文件"},16,Muted,lines=3)
            if(entry!=null && !note.endsWith("…")){
                TextButton(onClick={cache.retry(entry.source)}){Txt("重新读取切片",15,Blue)}
            }
            return@Sheet
        }
        val plan=SkipPlan(source,plate,selected)
        val blocked=plan.blocked(r)
        val map=plate.parts
        if(map.issue!=null || plate.number==0 || !(map.ids.containsAll(r.skipped))){
            Txt(blocked?:"无法核对切片信息",16,Amber,lines=4)
            return@Sheet
        }
        val skipped=map.excluded+r.skipped
        val mask by produceState<PickImage?>(null,map,demo){
            value=withContext(Dispatchers.Default){if(demo)PickImage.demo() else PickImage.read(map)}
        }
        val image by produceState<ImageBitmap?>(null,mask,selected,skipped){
            value=withContext(Dispatchers.Default){mask?.paint(selected,skipped)}
        }
        fun toggle(id:Int){
            if(!review && id !in skipped && id in map.ids)selected=if(id in selected)selected-id else selected+id
        }
        val currentToggle by rememberUpdatedState<(Int)->Unit>({toggle(it)})
        val window=androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
        val height=with(androidx.compose.ui.platform.LocalDensity.current){(window.height.toDp()-182.dp).coerceIn(130.dp,332.dp)}
        Row(Modifier.fillMaxWidth().height(height),horizontalArrangement=Arrangement.spacedBy(14.dp)){
            val graphic=image
            if(graphic!=null){
                Box(Modifier.weight(1f).fillMaxHeight(),contentAlignment=Alignment.Center){
                    Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(BG)
                        .pointerInput(mask,review){
                            detectTapGestures{pos->mask?.at(pos.x/size.width,pos.y/size.height)?.let{currentToggle(it)}}
                        }){
                        Canvas(Modifier.fillMaxSize()){
                            for(i in 1..7){
                                drawLine(Line,androidx.compose.ui.geometry.Offset(size.width*i/8,0f),
                                    androidx.compose.ui.geometry.Offset(size.width*i/8,size.height))
                                drawLine(Line,androidx.compose.ui.geometry.Offset(0f,size.height*i/8),
                                    androidx.compose.ui.geometry.Offset(size.width,size.height*i/8))
                            }
                        }
                        Image(graphic,"打印盘俯视图，橙色为待跳过部件",Modifier.fillMaxSize())
                    }
                }
            }
            val rows=if(review)map.parts.filter{it.id in selected} else map.parts
            key(review){
                LazyColumn(Modifier.weight(1.15f).fillMaxHeight(),verticalArrangement=Arrangement.spacedBy(5.dp)){
                    items(rows,key={it.id}){part->
                        val checked=part.id in selected
                        val done=part.id in skipped
                        val tone=when{done->Muted;checked->Amber;else->White}
                        Row(Modifier.fillMaxWidth().clip(PanelButtonShape)
                            .background(if(checked)Amber.copy(.14f) else BG.copy(.62f))
                            .clickable(enabled=!review && !done,role=Role.Checkbox){toggle(part.id)}
                            .heightIn(min=48.dp).padding(horizontal=10.dp,vertical=6.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                            Glyph(when{done->Icons.Rounded.Block;checked->Icons.Rounded.CheckCircle;else->Icons.Rounded.RadioButtonUnchecked},tone,20)
                            Txt(part.label,15,tone,checked,Modifier.weight(1f).basicMarquee())
                            Txt(if(done)"已跳过" else "#${part.id}",13,if(checked)Amber else Muted)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
            if(review)TextButton(onClick={review=false}){Txt("重选",15,Blue)}
            Txt(blocked?:if(review)"跳件无法撤销，保留 ${map.parts.size-skipped.size-selected.size} 件。"
                else "已选 ${selected.size} 件 · 保留 ${map.parts.size-skipped.size-selected.size} 件",
                14,if(review || selected.isNotEmpty() && blocked!=null)Amber else Muted,false,Modifier.weight(1f),lines=3)
            Action(if(review)"确认跳件" else "下一步",SkipPartsIcon,Modifier.width(126.dp),
                if(review)Amber else Mint,blocked==null,true,true){
                if(!review)review=true
                else{
                    if(demo)simulate(selected) else app.bambu.skip(plan)
                    close()
                }
            }
        }
    }
}
