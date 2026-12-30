package com.daxiaamu.bambumonitor

import org.json.JSONObject

// Checked against Bambu Lab's device_error and device_hms catalogues.
// The two namespaces are distinct. Never infer an HMS fault from its short suffix.
internal fun Long.hexCode()=and(0xffffffffL).toString(16).uppercase().padStart(8,'0')

internal fun JSONObject.word(key:String):Long?{
    val s=optString(key).trim()
    return when{
        s.startsWith("0x",true)->s.drop(2).toLongOrNull(16)
        s.length==8 && (s.startsWith('0') || s.any{it in 'A'..'F'||it in 'a'..'f'})->s.toLongOrNull(16)
        else->s.toLongOrNull()
    }?.takeIf{it in Int.MIN_VALUE.toLong()..0xffffffffL}?.and(0xffffffffL)
}
internal fun JSONObject.healthCodes(previous:List<String>):List<String>{
    val values=optJSONArray("hms")?:return previous
    return (0 until minOf(values.length(),64)).mapNotNull { i ->
        val item=values.optJSONObject(i)?:return@mapNotNull null
        val attr=item.word("attr")?:return@mapNotNull null
        val code=item.word("code")?:return@mapNotNull null
        if(attr==0L && code==0L)null else attr.hexCode()+code.hexCode()
    }.distinct().sortedBy{it.substring(8,12)}
}

internal data class Diagnosis(val title:String,val hint:String="请对照打印机屏幕或拓竹助手中的提示。")
internal fun printDiagnosis(code:Long):Diagnosis?=when(code){
    0x03004000L -> Diagnosis("Z 轴回零失败","请检查热床移动范围内是否有障碍物。")
    0x03004001L -> Diagnosis("工具头降温超时")
    0x03004002L -> Diagnosis("热床调平失败","请核对打印板位置和喷嘴残料。")
    0x03004005L,0x03008010L -> Diagnosis("热端散热风扇转速异常","请检查散热风扇是否停转或受阻。")
    0x03004006L -> Diagnosis("喷嘴堵塞")
    0x03004008L -> Diagnosis("AMS 换料失败","请查看对应料槽的指示灯和送丝通道。")
    0x03004009L -> Diagnosis("XY 轴回零失败","请检查工具头移动路径是否受阻。")
    0x0300400AL -> Diagnosis("振动校准失败")
    0x0300400BL -> Diagnosis("打印机内部通信异常")
    0x0300400CL,0x0500400EL -> Diagnosis("任务已取消")
    0x0300400DL -> Diagnosis("断电续打失败")
    0x03004013L -> Diagnosis("AMS 烘干中，无法开打")
    0x03008000L -> Diagnosis("打印机暂停，原因未上报")
    0x03008002L -> Diagnosis("首层质量异常","请确认首层是否翘起或脱离打印板。")
    0x03008003L -> Diagnosis("检测到炒面","请查看机内实况。若仅个别部件脱落，可在首页选择跳件。")
    0x03008004L -> Diagnosis("打印耗材用尽","请检查当前供料位置并补充耗材。")
    0x03008005L -> Diagnosis("工具头前盖脱落")
    0x03008006L -> Diagnosis("未识别打印板定位标记")
    0x03008007L -> Diagnosis("存在断电前的打印任务")
    0x03008008L -> Diagnosis("喷嘴温控异常","请查看下方 HMS 信息或机身提示，确认加热器和温度传感器状态。")
    0x03008009L -> Diagnosis("热床温控异常","请查看下方 HMS 信息或机身提示，确认热床温控状态。")
    0x0300800AL -> Diagnosis("排废口堆料")
    0x0300800BL,0x07008002L -> Diagnosis("切刀卡住","请确认切刀是否正常复位。")
    0x0300800CL -> Diagnosis("运动丢步","请检查工具头移动路径及模型是否错层。")
    0x0300800DL,0x03008016L,0x07008016L -> Diagnosis("挤出异常","请检查进料路径和喷嘴是否堵塞。")
    0x0300800EL -> Diagnosis("打印文件不可用","请核对存储卡连接和切片文件是否完整。")
    0x0300800FL -> Diagnosis("舱门已打开")
    0x03008011L -> Diagnosis("打印板与切片设置不符")
    0x03008014L -> Diagnosis("疑似喷嘴裹料或打印板偏移")
    0x03008017L -> Diagnosis("热床上检测到异物")
    0x03008018L -> Diagnosis("腔体温控异常")
    0x03008019L -> Diagnosis("未检测到打印板")
    0x05004001L -> Diagnosis("打印机无法连接服务器")
    0x05004002L,0x0500400AL -> Diagnosis("打印文件名或路径不受支持")
    0x05004003L -> Diagnosis("打印机解析文件失败","请重新切片并检查文件是否传输完整。")
    0x05004004L -> Diagnosis("打印机忙，无法启动任务")
    0x05004005L -> Diagnosis("固件正在更新")
    0x05004006L -> Diagnosis("打印机内部存储空间不足")
    0x0500400BL,0x0500403FL -> Diagnosis("打印机下载文件失败")
    0x0500400CL -> Diagnosis("未检测到存储卡")
    0x0500402EL -> Diagnosis("存储卡格式不受支持")
    0x05004037L,0x05008036L -> Diagnosis("切片机型与当前打印机不符")
    0x07004001L -> Diagnosis("已禁用 AMS，但仍在使用仓内耗材")
    0x07004025L -> Diagnosis("读取耗材信息失败")
    0x07008001L -> Diagnosis("切料失败","请检查耗材是否切断、切刀是否复位。")
    0x07008003L -> Diagnosis("AMS 退料失败","耗材未退出挤出机，请检查工具头内是否卡料或堵塞。")
    0x07008004L -> Diagnosis("耗材未退回 AMS","请检查工具头至 AMS 的导管和料盘回卷情况。")
    0x07008005L -> Diagnosis("耗材未送出 AMS","请检查料盘、进料口及耗材端头。")
    0x07008006L -> Diagnosis("耗材未送达挤出机","请检查料盘缠绕和送丝导管。")
    0x07008007L -> Diagnosis("挤出机出料失败","请检查喷嘴是否堵塞。")
    0x07008010L -> Diagnosis("AMS 助力电机过载","请检查料盘是否卡住或缠绕。")
    0x07008011L -> Diagnosis("AMS 耗材用尽","请在原料槽补充耗材。")
    0x07008012L -> Diagnosis("无法获取 AMS 料槽映射")
    0x07008013L -> Diagnosis("旧料冲刷超时")
    0x07008017L -> Diagnosis("AMS A 烘干中，不能进退料")
    else -> null
}

internal fun healthTitle(code:String):String?{
    if(code.length!=16)return null
    val unit=code.substring(2,4).toIntOrNull(16)?:return null
    val slot=code.substring(4,6).toIntOrNull(16)?:return null
    if(code.startsWith("07") && unit in 0..3 && slot in 32..35 && code.substring(6,12)=="000002"){
        val reason=when(code.takeLast(4)){
            "0001","0005"->"耗材用尽"
            "0002"->"料槽为空"
            "0003"->"AMS 内可能断料"
            "0004"->"工具头内可能断料"
            "0007"->"出料传感器离线"
            "0008"->"进料传感器离线"
            "0009"->"挤出异常"
            "0010"->"送出耗材超时"
            "0011"->"退回耗材超时"
            "0012"->"进退料电机过载"
            "0013"->"进退料电机无信号"
            "0014"->"里程轮无信号"
            "0025"->"进料阻力过大"
            else->return null
        }
        return "AMS ${'A'+unit}${slot-31} · $reason"
    }
    if(code.take(12) in listOf("030001000001","030002000001")){
        val part=if(code[5]=='1')"热床" else "喷嘴"
        val reason=when(code.takeLast(4)){
            "0001"->"加热器疑似短路"
            "0002"->"加热回路疑似开路"
            "0003"->"加热器过温"
            "0005"->"加热模块故障"
            "0006"->"温度传感器疑似短路"
            "0007"->"温度传感器疑似开路"
            else->return null
        }
        return part+reason
    }
    return when(code){
        "0300030000010001","0300170000010001"->"热端风扇转速过低或停转"
        "0300030000020002","0300170000020002"->"热端风扇转速偏低"
        "03000D0000010002"->"热床回零异常"
        in "03000D0000010003".."03000D000001000A"->"打印板位置异常"
        "03000D000001000B"->"Z 轴移动受阻"
        "03001A0000020001"->"喷嘴裹料或打印板偏移"
        "03001A0000020002"->"喷嘴堵塞"
        "0300200000010001","0300200000010003"->"X 轴回零异常"
        "0300200000010002","0300200000010004"->"Y 轴回零异常"
        "0500010000020002"->"机内摄像头未连接"
        "0500010000030004"->"存储卡空间不足"
        "0500010000030005"->"存储卡为只读状态"
        "0500010000030006"->"存储卡未格式化"
        "0500010000030007"->"未插入存储卡"
        else->null
    }
}
internal val Report.faultTitle get()=printDiagnosis(error)?.title?:"打印机报错 0x${error.hexCode()}"
internal val Report.alertTitle get()=if(hasPrintFault)faultTitle else hms.firstOrNull()?.let{
    healthTitle(it)?:"打印机提示 · 查看 HMS"
}

internal fun JSONObject.commandFailure(label:String):String?{
    val result=optString("result").lowercase()
    val field=listOf("reason","err_code","error_code").firstOrNull{word(it)?.let{n->n!=0L}==true}?:"reason"
    val reason=optString(field).trim()
    val number=word(field)
    if(result !in listOf("fail","failed","error","rejected") && (number==null || number==0L))return null
    val detail=when{
        number!=null && number!=0L->printDiagnosis(number)?.let{"${it.title} · 0x${number.hexCode()}"}?:"原因码 $reason"
        reason.isNotBlank() && reason!="0" -> reason.take(60)
        else -> "打印机未返回原因，请查看机身提示"
    }
    return "$label 被拒绝 · $detail"
}

internal fun commandName(cmd:String)=when(cmd){
    "pause"->"暂停打印"
    "resume"->"继续打印"
    "stop"->"停止打印"
    "print_speed"->"调整速度"
    "gcode_line"->"设备控制"
    "ams_change_filament"->"进退料"
    "ams_filament_drying"->"AMS 烘干"
    "gcode_file","project_file"->"启动打印"
    "ledctrl"->"腔灯控制"
    "skip_objects"->"跳件"
    else->"打印机指令"
}
