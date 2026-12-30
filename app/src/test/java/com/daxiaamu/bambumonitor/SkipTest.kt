package com.daxiaamu.bambumonitor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkipTest {
    private val report=Report(state="RUNNING",name="batch",kind=PrinterKind.P1S,plateIndex=2,
        connectionId=7,printRun=42,taskId="t1")
    private val source=PrintSource(7,42,report.modelKey())
    private val plate=Plate(2,parts=PartMap.from(listOf(Part(8,"壳"),Part(12,"壳"),Part(70000,"盖"))))
    private val plan=SkipPlan(source,plate,setOf(70000,8))

    @Test fun plateLocalIdentifyIdsOnly(){
        val archive=File.createTempFile("objects",".3mf")
        try{
            ZipOutputStream(archive.outputStream()).use { zip->
                fun put(name:String,value:String){
                    zip.putNextEntry(ZipEntry("Metadata/"+name))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
                for(n in 1..3)put("plate_$n.gcode","G1 X1")
                put("plate_2.json","""{"bbox_objects":[{"id":50},{"id":51}]}""")
                put("pick_2.png","plate two")
                put("slice_info.config","""<config>
                    <plate><metadata key="index" value="1"/><object identify_id="8"/></plate>
                    <plate><metadata key="index" value="2"/>
                        <object identify_id="12" name="壳" skipped="false"/>
                        <object identify_id="8" name="壳" skipped="true"/>
                        <object identify_id="70000" name="盖"/></plate>
                    <plate><metadata key="index" value="3"/>
                        <metadata key="label_object_enabled" value="false"/>
                        <object identify_id="9"/><object identify_id="8"/></plate>
                    </config>""")
            }
            val plates=Slices.read(archive)
            val parts=source.key.select(plates)!!.parts
            assertEquals(setOf(8,12,70000),parts.ids)
            assertEquals(setOf(8),parts.excluded)
            assertEquals("plate two",parts.pick!!.decodeToString())
            assertNotNull(plates[0].parts.issue)
            assertNotNull(plates[2].parts.issue)
            assertNotNull(plan.copy(plate=plates[1]).blocked(report))
        }finally{archive.delete()}
    }

    @Test fun commandAndAck(){
        val p=JSONObject(plan.packet(report,"123")).getJSONObject("print")
        assertEquals("skip_objects",p.getString("command"))
        assertEquals("123",p.getString("sequence_id"))
        assertEquals("[8,70000]",p.getJSONArray("obj_list").toString())
        assertNull(plan.blocked(report.copy(state="PAUSE",error=0x03008003)))
        val request=SkipRequest(plan,"123")
        val failure=p.put("result","FAIL").put("reason",0x07008011)
        assertTrue(request.rejection(failure)!!.contains("AMS 耗材用尽"))
        assertNull(request.rejection(failure.put("sequence_id","999")))
        assertTrue(request.timeoutMessage().contains("未收到确认"))
        request.accepted=true
        assertTrue(request.timeoutMessage().contains("尚未上报"))
        val partial=report.merge(json("s_obj" to JSONArray("[8]")))
        assertFalse(request.confirmed(partial))
        val full=report.merge(json("s_obj" to JSONArray("""[8,"70000"]""")))
        assertTrue(request.confirmed(full.merge(json("mc_percent" to 77))))
        assertFalse(request.confirmed(full.copy(printRun=43)))
        assertTrue(full.merge(json("s_obj" to JSONArray())).skipped.isEmpty())
        assertTrue(full.merge(json("subtask_id" to "t2")).skipped.isEmpty())
    }

    @Test fun neverSkipAllOrAcrossJobs(){
        for(next in listOf(report.copy(printRun=43),report.copy(connectionId=8),report.copy(plateIndex=1),
            report.copy(name="other"),report.copy(taskId="t2"),report.copy(state="FINISH"),report.copy(state="PREPARE"),
            report.copy(kind=PrinterKind.A1),report.copy(skipped=setOf(12)),report.copy(skipped=setOf(8)),
            report.copy(skipped=setOf(99)),report.merge(json("s_obj" to JSONArray("""["bad"]"""))))){
            assertThrows(DeviceError::class.java){plan.packet(next,"123")}
        }
        for(ids in listOf(emptySet(),plate.parts.ids,setOf(101))){
            assertNotNull(plan.copy(chosen=ids).blocked(report))
        }
        assertNotNull(plan.copy(plate=Plate(1,parts=plate.parts)).blocked(report))
        val mismatch=report.copy(gcodeFile="Metadata/plate_1.gcode")
        assertNotNull(plan.copy(source=source.copy(key=mismatch.modelKey())).blocked(mismatch))
        assertNotNull(PartMap.from(listOf(Part(8,"a"),Part(8,"b"))).issue)
        assertNotNull(PartMap.from(listOf(Part(0,"a"),Part(42,"b"))).issue)
    }

    @Test fun machineFaultsAndDeltas(){
        val r=report.merge(json("print_error" to 0x03008003,"hms" to JSONArray()
            .put(json("attr" to 0x07002200,"code" to 0x00020001))
            .put(json("attr" to "0x03000200","code" to 65542))))
        assertEquals("检测到炒面",r.alertTitle)
        assertEquals("喷嘴温度传感器疑似短路",healthTitle(r.hms.first()))
        assertEquals("AMS A3 · 耗材用尽",healthTitle(r.hms.last()))
        assertEquals("AMS B2 · 料槽为空",healthTitle("0701210000020002"))
        val cleared=r.merge(json("print_error" to 0))
        assertEquals(r.hms,cleared.hms)
        assertNull(cleared.merge(json("hms" to JSONArray())).alertTitle)
        assertTrue(r.copy(error=0x001234).faultTitle.contains("0x00001234"))
        assertNull(report.copy(state="PAUSE",error=0x03008013).alertTitle)
        assertNull(report.copy(state="PAUSE",error=0x03008001).alertTitle)
        assertNull(report.copy(state="FAILED",error=0x0300400C).alertTitle)
        assertEquals("喷嘴温控异常",r.copy(state="FAILED",error=0x03008008).manualBlock)
        assertNull(json("result" to "success").commandFailure("跳件"))
        assertTrue(json("result" to "FAIL","err_code" to "0x0500400C").commandFailure("启动打印")!!.contains("未检测到存储卡"))
        assertTrue(json("result" to "fail","reason" to 77).commandFailure("暂停")!!.contains("77"))
    }
}
