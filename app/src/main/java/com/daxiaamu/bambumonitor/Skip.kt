package com.daxiaamu.bambumonitor

import org.json.JSONArray
import org.json.JSONObject

internal data class Part(val id:Int,val name:String,val skipped:Boolean=false){
    val label get()=name.ifBlank{"对象 $id"}
}

// Only slice_info.config identifies the MQTT targets. The bbox JSON can use
// completely different IDs, even for a plate with three uniquely named parts.
internal data class PartMap(val parts:List<Part> = emptyList(),val pick:ByteArray?=null,
    val issue:String?="切片没有跳件编号，请使用启用对象标记的 3MF"){
    val ids=parts.map{it.id}.toSet()
    val excluded=parts.filter{it.skipped}.map{it.id}.toSet()
    companion object {
        fun from(entries:List<Part>,pick:ByteArray?=null):PartMap=when {
            entries.isEmpty() -> PartMap()
            entries.size==1 -> PartMap(issue="当前盘只有一件，无法跳件")
            entries.size>512 -> PartMap(issue="当前盘超过 512 件，无法核对对象")
            entries.any{it.id<=0} || entries.distinctBy{it.id}.size!=entries.size ->
                PartMap(issue="切片跳件编号缺失或重复，请重新切片")
            else -> PartMap(entries,pick,null)
        }
    }
}

internal fun JSONObject.skippedParts(previous:Set<Int>):Set<Int>{
    if(!has("s_obj"))return previous
    val a=optJSONArray("s_obj")?:return setOf(-1)
    if(a.length()>512)return setOf(-1)
    return (0 until a.length()).map{a.optString(it).toIntOrNull()?.takeIf{v->v>0}?:-1}.toSet()
}

internal data class SkipPlan(val source:PrintSource,val plate:Plate,val chosen:Set<Int>){
    fun blocked(r:Report):String?{
        if(r.kind!=PrinterKind.P1S || r.rack!=null)return "当前设备不是 P1S"
        if(r.state !in listOf("RUNNING","PAUSE"))return if(r.printing)"准备完成后可跳件" else "任务已结束"
        if(!source.matches(r) || r.printRun!=source.run ||
            (source.key.plate!=null && source.key.plate!=plate.number))return "打印任务或盘号已变化，请重新选择"
        if(plate.number==0)return "普通 G-code 缺少跳件信息，请使用已切片的 3MF"
        val embedded=source.key.copy(index=null).plate
        if(embedded!=null && embedded!=plate.number)return "切片与任务上报的盘号不一致"
        val map=plate.parts
        map.issue?.let{return it}
        val skipped=map.excluded+r.skipped
        if(!map.ids.containsAll(skipped))return "打印机与切片的对象编号不一致，请核对任务"
        if((map.ids-skipped).size<=1)return "只剩一件可打印，无法继续跳件"
        if(chosen.isEmpty())return "请点选要跳过的部件"
        if(!map.ids.containsAll(chosen))return "所选对象不属于当前盘"
        if(chosen.any{it in skipped})return "所选对象已经跳过，请重新选择"
        if((map.ids-skipped-chosen).isEmpty())return "至少保留一件继续打印"
        if(chosen.size>64)return "单次最多选择 64 件"
        return null
    }
    fun packet(r:Report,sequence:String):String{
        blocked(r)?.let{throw DeviceError(it)}
        return json("print" to json("command" to "skip_objects","sequence_id" to sequence,
            "obj_list" to JSONArray(chosen.sorted()))).toString()
    }
}

internal class SkipRequest(val plan:SkipPlan,val sequence:String){
    @Volatile var accepted=false
    fun rejection(p:JSONObject):String?{
        if(p.optString("command")!="skip_objects" || p.optString("sequence_id")!=sequence)return null
        return p.commandFailure("跳件")
    }
    fun timeoutMessage()=if(accepted)"打印机已接收指令，尚未上报跳件结果" else "跳件未收到确认，请核对打印机状态，勿重复操作"
    fun confirmed(r:Report)=plan.source.run==r.printRun && plan.source.matches(r) &&
        r.skipped.containsAll(plan.chosen)
}
