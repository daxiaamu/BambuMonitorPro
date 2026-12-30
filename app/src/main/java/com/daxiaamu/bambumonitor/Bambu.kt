package com.daxiaamu.bambumonitor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.*

fun now()=SystemClock.elapsedRealtime()
data class LampRequest(val target:Boolean, val sentAt:Long=Long.MAX_VALUE, val verifyAt:Long?=null) {
    // Old snapshots can arrive during actuation, including the first pushall reply.
    // A contrary value only settles the switch after a timeout and a fresh read.
    fun confirmed(light:Boolean?,receivedAt:Long):Boolean {
        if(light==null || receivedAt<sentAt)return false
        return light==target || (verifyAt!=null && receivedAt>=verifyAt)
    }
}
data class FanRequest(val target:Int,val sentAt:Long=Long.MAX_VALUE,val verifyAt:Long?=null){
    fun confirmed(actual:Int?,at:Long):Boolean {
        if(actual==null || at<sentAt)return false
        // The legacy 15-step reading may be half a step off the requested percentage.
        return actual==target || (actual>0 && target>0 && kotlin.math.abs(actual-target)<=4) ||
            (verifyAt!=null && at>=verifyAt)
    }
}

data class Link(val report:Report=Report(),val online:Boolean=false,val message:String="尚未连接",val at:Long=0,
                val lampRequest:LampRequest?=null,val fanRequests:Map<Int,FanRequest> = emptyMap()) {
    fun shownFan(index:Int)=fanRequests[index]?.target ?: report.fans[index]
    internal fun setFan(index:Int,expected:FanRequest?,next:FanRequest?):Link {
        if(fanRequests[index]!==expected)return this
        return copy(fanRequests=if(next==null)fanRequests-index else fanRequests+(index to next))
    }
    val lamp:Reading get()=Reading(report.light,busy=lampRequest!=null,note="",
        pending=lampRequest?.target)
    internal fun startLamp(target:Boolean):Link? {
        if(!online || lampRequest!=null || report.light==null || report.light==target)return null
        return copy(lampRequest=LampRequest(target))
    }
    // Only a new, explicit lamp value counts. Other P1S deltas retain the previous value.
    internal fun receive(next:Report,light:Boolean?,receivedAt:Long,fanUpdate:List<Int?> = emptyList()):Link {
        val pending=lampRequest?.takeUnless { it.confirmed(light,receivedAt) }
        val fans=if(fanRequests.isEmpty())fanRequests else fanRequests.filterNot { (index,request)->
            request.confirmed(fanUpdate.getOrNull(index),receivedAt)
        }
        return Link(next,true,"已连接",receivedAt,pending,fans)
    }
}
data class Frame(val bitmap:Bitmap?=null,val note:String="连接相机中")

object Commands {
    private val seq=AtomicInteger(1000)
    internal fun next()=seq.incrementAndGet().toString()
    fun make(cmd:String, arg:String=""):String {
        val data=json("sequence_id" to next(),"command" to cmd)
        val group=when(cmd){
            "pushall" -> "pushing"
            "ledctrl" -> {
                require(arg=="on" || arg=="off")
                data.put("led_node","chamber_light").put("led_mode",arg).put("led_on_time",500)
                    .put("led_off_time",500).put("loop_times",0).put("interval_time",0)
                "system"
            }
            "pause","resume","stop","print_speed" -> {
                if(cmd=="print_speed") require(arg in listOf("1","2","3","4"))
                data.put("param",arg)
                "print"
            }
            else -> error("不支持的操作")
        }
        return json(group to data).toString()
    }
    fun cameraAuth(code:String):ByteArray = ByteBuffer.allocate(80).order(LITTLE_ENDIAN).apply {
        putInt(64);putInt(0x3000);position(16);put("bblp".toByteArray());position(48);put(code.toByteArray())
    }.array()
    fun jpeg(stream:DataInputStream):ByteArray {
        val header=ByteArray(16).also { stream.readFully(it) }
        val size=ByteBuffer.wrap(header).order(LITTLE_ENDIAN).int
        check(size in 4..4_194_304)
        return ByteArray(size).also {
            stream.readFully(it)
            check(it[0].toInt()==-1 && it[1].toInt()==-40 && it[size-2].toInt()==-1 && it.last().toInt()==-39)
        }
    }
}

class Bambu(private val context:Context,private val scope:CoroutineScope) {
    val status=MutableStateFlow(Link())
    internal val directories=DirectoryCache()
    val frame=MutableStateFlow(Frame())
    internal val sourceLock=Mutex()
    private val stockPrefs=context.getSharedPreferences("ams_inventory",0)
    @Volatile internal var stock:FilamentBook?=null
        private set
    @Volatile private var sentPreview:SentModel?=null
    internal val previews=PrintCache(scope,java.io.File(context.cacheDir,"current-print"),
        download={source,file,load->sourceLock.withLock{
            val device=printer
            val book=stock
            if(book?.runId()!=source.run || !source.matches(status.value.report))
                throw DeviceError("打印任务已变化")
            val key=source.key
            val confirmed=book.confirmedPlan?.takeIf{key.matches(it.item) &&
                (key.plate==null || it.plate.number==key.plate || it.item.raw)}
            var reliable=true
            val plates=if(confirmed?.item?.internalStorage==true){
                withHistory(device){download(confirmed.item,file){load.downloaded(it,confirmed.item.size)}}
            }else{
                val card=card()
                val items=if(confirmed==null)card.taskFiles(key) else emptyList()
                val item=confirmed?.item ?: key.locate(items)
                // A fuzzy basename can be useful for a thumbnail. Don't let it
                // override an explicit archive path for an irreversible command.
                if(confirmed==null && key.path.endsWith(".3mf",true) && key.reprintFile(items)!=item)reliable=false
                when{
                    item!=null -> card.download(item,file){load.downloaded(it,item.size)}
                    items.any{it.printable && key.matches(it)} -> throw DeviceError("无法确定同名文件")
                    status.value.report.rack!=null || device.kind==null -> withHistory(device){
                        val original=key.reprintFile(list())?:throw DeviceError("未匹配到文件")
                        download(original,file){load.downloaded(it,original.size)}
                    }
                    else -> throw DeviceError("未匹配到文件")
                }
            }
            val selected=(if(confirmed!=null)plates.singleOrNull{it.number==confirmed.plate.number} else key.select(plates))
                ?:throw DeviceError("盘号不明确")
            if(reliable)selected else selected.copy(parts=PartMap(issue="存储卡文件与任务路径不匹配，无法跳件"))
        }},
        usage={source,file,plate->
            val book=stock
            if(book!=null && book.runId()==source.run && book.needsUsage()){
                val portions=measureUsage(file,plate)
                currentCoroutineContext().ensureActive()
                if(source.matches(status.value.report))attachUsage(book,source.run,source.key,portions)
            }
        })
    private val records=context.getSharedPreferences("print_times",0)
    private val pins=context.getSharedPreferences("printer_certs",0)
    @Volatile private var current: MqttClient?=null
    @Volatile private var printer=Printer()
    private var worker:Job?=null
    private var video:Job?=null
    @Volatile private var generation=0
    @Volatile private var videoGeneration=0

    // Printer services use private certificates. Keep separate first-use pins for both ports.
    private fun tls(c:Printer, port:Int):SSLSocketFactory {
        val key="${c.serial}:$port"
        val trust=object:X509TrustManager {
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain:Array<X509Certificate>,authType:String):Unit=throw CertificateException()
            override fun checkServerTrusted(chain:Array<X509Certificate>,authType:String) {
                val serial=PrinterDiscovery.parseSubject(chain.first().subjectX500Principal.name)
                if(port in listOf(8883,990) && serial!=null && !serial.equals(c.serial,true)) throw CertificateException("SN 不匹配")
                val hash=MessageDigest.getInstance("SHA-256").digest(chain.first().encoded)
                    .joinToString(""){"%02x".format(it)}
                synchronized(pins) {
                    val prev=pins.getString(key,null)
                    if(prev!=null && hash!=prev) throw CertificateException("证书变更")
                    if(prev==null && !pins.edit().putString(key,hash).commit()) throw CertificateException()
                }
            }
        }
        return SSLContext.getInstance("TLS").apply { init(null,arrayOf(trust),null) }.socketFactory
    }

    fun resetPins() {
        disconnect()
        pins.edit().clear().apply()
    }
    fun disconnect(){
        generation++;worker?.cancel();worker=null; current=null; camera(false)
        skipRequest.value=null
        synchronized(recentActions){recentActions.clear()}
        previews.clear();sentPreview=null;stock=null
        directories.clear()
        status.value=Link()
    }
    fun connect(c:Printer){
        if(c==printer && worker?.isActive==true) return
        disconnect()
        printer=c
        if(!c.ready) return
        val g=generation
        val source=fingerprint(c.serial.uppercase())
        val book=FilamentBook(stockPrefs.getString(source,null)){json->
            if(g==generation)stockPrefs.edit().putString(source,json).apply()
        }
        stock=book
        worker=scope.launch(Dispatchers.IO) {
            var wait=2L
            while(isActive && g==generation) {
                val client=MqttClient("ssl://${c.ip}:8883","Panel"+UUID.randomUUID().toString().take(12),MemoryPersistence())
                client.timeToWait=10000
                var last=0L
                var report=Report(kind=c.kind,rack=c.rack,connectionId=g)
                val key=fingerprint(c.serial.uppercase())
                val tracker=PrintTracker(records.getString(key,null),System.currentTimeMillis()){ value->
                    if(g==generation)records.edit().putString(key,value).apply()
                }
                val inbox=kotlinx.coroutines.channels.Channel<Pair<JSONObject,Long>>(128)
                fun update(v:Link){
                    if(g!=generation)return
                    // Keep the last readings on screen through transient reconnects,
                    // but leave them offline. Rebuild telemetry from scratch on connect.
                    status.value=if(v.online)v else v.copy(report=status.value.report)
                }
                try {
                    update(Link(message="正在连接"))
                    client.setCallback(object:MqttCallback {
                        override fun connectionLost(cause:Throwable?){inbox.close()}
                        override fun deliveryComplete(token:IMqttDeliveryToken?){}
                        override fun messageArrived(topic:String,msg:MqttMessage) {
                            if(g!=generation)return
                            val envelope=runCatching{JSONObject(String(msg.payload))}.getOrNull()?:return
                            envelope.optJSONObject("system")?.takeIf{it.optString("command")=="ledctrl"}
                                ?.commandFailure("腔灯控制")?.let{(context as PanelApp).notice(it)}
                            val p=envelope.optJSONObject("print")?:return
                            val cmd=p.optString("command")
                            if(cmd=="skip_objects"){
                                val request=skipRequest.value
                                if(request!=null && current===client && p.optString("sequence_id")==request.sequence){
                                    val rejection=request.rejection(p)
                                    if(rejection!=null)finishSkip(request,rejection)
                                    else if(p.optString("result").equals("success",true))request.accepted=true
                                }
                                if(!p.has("s_obj") && !p.has("print_error") && !p.has("hms"))return
                            }
                            if(cmd=="ams_filament_drying"){
                                val request=dryRequest.value
                                if(request!=null && request.first==p.optString("sequence_id") &&
                                    p.commandFailure("AMS 烘干")!=null &&
                                    dryRequest.compareAndSet(request,null)){
                                    (context as PanelApp).notice(checkNotNull(p.commandFailure("AMS 烘干")))
                                }
                            }else if(cmd.isNotBlank() && cmd!="push_status" && cmd!="skip_objects"){
                                val label=if(cmd=="gcode_line" || cmd=="ams_change_filament")
                                    synchronized(recentActions){recentActions.remove(p.optString("sequence_id"))} else null
                                p.commandFailure(label?:commandName(cmd))?.let{(context as PanelApp).notice(it)}
                            }
                            if(p.has("s_obj") || p.has("hms") || cmd=="push_status" || p.has("gcode_state") || p.has("print_error") || p.has("stg_cur") ||
                                p.has("ams") || p.has("lights_report") || p.has("home_flag") || p.has("fan_gear") ||
                                p.has("chamber_temper") || p.optJSONObject("device")?.has("ctc")==true) {
                                if(inbox.trySend(p to now()).isFailure) inbox.close()
                            }
                        }
                    })
                    client.connect(MqttConnectOptions().apply {
                        userName="bblp";password=c.code.toCharArray();connectionTimeout=7;keepAliveInterval=20
                        socketFactory=tls(c,8883)
                        setHttpsHostnameVerificationEnabled(false)
                    })
                    client.subscribe("device/${c.serial}/report",0)
                    if(g!=generation) break
                    current=client
                    update(Link(message="正在获取数据"))
                    var asked=0L
                    val start=now()
                    while(isActive && client.isConnected) {
                        if(needsReport(now(),last,asked)) {
                            publish(client,c,"pushall","");asked=now()
                        }
                        val entry=withTimeoutOrNull(1000){ inbox.receiveCatching() }
                        if(entry?.isClosed==true) break
                        entry?.getOrNull()?.let { (delta,receivedAt)->
                            val fanUpdate=delta.fanReadings()
                            val next=report.merge(delta,fanUpdate,p1s=c.kind==PrinterKind.P1S)
                            // Use consecutive reports from this MQTT session. The UI retains
                            // offline snapshots and its progress notifications are throttled.
                            val completed=next.finishedAfter(report)
                            val at=System.currentTimeMillis()-(now()-receivedAt)
                            val timing=tracker.update(next,delta,at,last!=0L && receivedAt-last in 0L..12_000L)
                            report=next.copy(timing=timing)
                            last=receivedAt;wait=2
                            val light=delta.chamberLight()
                            if(completed && g==generation){
                                val finished=report
                                scope.launch{
                                    if(g==generation)(context as PanelApp).notifyPrintSuccess(c,finished)
                                }
                            }
                            if(g==generation)synchronized(book){
                                book.observe(report,receivedAt)
                                val decorated=book.decorate(report)
                                status.update { old -> if(g==generation)old.receive(decorated,light,receivedAt,fanUpdate) else old }
                                if(g==generation && stock===book){
                                    skipRequest.value?.let{request->
                                        when{
                                            !request.plan.source.matches(decorated) || request.plan.source.run!=decorated.printRun ->
                                                finishSkip(request,"打印任务已变化，未确认跳件结果")
                                            delta.has("s_obj") && request.confirmed(decorated) ->
                                                finishSkip(request,"打印机已确认跳过 ${request.plan.chosen.size} 件")
                                        }
                                    }
                                    val candidate=sentPreview
                                    val seed=candidate?.takeIf{report.printing && book.confirmedPlan?.item==it.item &&
                                        it.matches(report.modelKey(),receivedAt)}
                                    previews.observe(report,book.runId(),receivedAt,book.needsUsage(),seed?.model)
                                    if(seed!=null || candidate!=null && receivedAt-candidate.at>120000)sentPreview=null
                                }
                            }
                        }
                        if(now()-(if(last==0L) start else last)>35000) break
                    }
                    update(Link(message="未收到数据，请检查网络或重新查找打印机"))
                } catch(e:Exception) {
                    val reasons=generateSequence<Throwable>(e){it.cause}.take(6).toList()
                    val msg=when {
                        reasons.any{ it.message=="SN 不匹配" } -> "设备不匹配，请重新查找打印机"
                        reasons.any{ it is CertificateException } -> "证书变化，请核对设备"
                        e is MqttException && e.reasonCode==4 -> "打印机拒绝登录，请核对访问码"
                        e is MqttException && e.reasonCode==5 -> "连接未授权，请核对访问码和局域网权限"
                        reasons.any{it is java.net.NoRouteToHostException} -> "无法到达打印机，请检查 IP 和局域网"
                        reasons.any{it is java.net.SocketTimeoutException} -> "连接打印机超时，请核对 IP 和网络"
                        reasons.any{it is java.net.ConnectException} -> "打印机连接失败，请核对 IP 和 MQTT 端口 8883"
                        reasons.any{it is SSLHandshakeException} -> "打印机 TLS 握手失败，请检查证书和系统时间"
                        else -> "无法连接，正在重试"
                    }
                    update(Link(message=msg))
                } finally {
                    inbox.close()
                    if(g==generation){
                        current=null
                        skipRequest.value?.let{finishSkip(it,"连接中断，跳件结果未知，请核对后再操作")}
                    }
                    runCatching { client.disconnectForcibly(0,500,false) }
                    runCatching { client.close(true) }
                }
                delay(wait*1000);wait=(wait*2).coerceAtMost(30)
            }
        }
    }
    private fun publish(client:MqttClient,c:Printer,cmd:String,arg:String){
        client.publish("device/${c.serial}/request",Commands.make(cmd,arg).toByteArray(),0,false)
    }
    // Claim before launching IO. All three entry points share the same lock.
    internal fun setLamp(target:Boolean) {
        val client=current ?: return
        val device=printer
        val requested:Link
        while(true){
            val old=status.value
            val next=old.startLamp(target) ?: return
            if(old.staleBlock(now())!=null){
                (context as PanelApp).notice("打印机状态已过期，请稍后重试")
                return
            }
            if(status.compareAndSet(old,next)){requested=next;break}
        }
        scope.launch(Dispatchers.IO) {
            val claim=checkNotNull(requested.lampRequest)
            if(current!==client || status.value.lampRequest!==claim)return@launch
            // A fast report can arrive before the blocking publish returns.
            val sent=claim.copy(sentAt=now())
            status.update{ if(it.lampRequest===claim)it.copy(lampRequest=sent) else it }
            if(current!==client || status.value.lampRequest!==sent)return@launch
            val ok=runCatching{publish(client,device,"ledctrl",if(target)"on" else "off")}.isSuccess
            if(ok){
                delay(1400)
                if(current!==client || status.value.lampRequest!==sent)return@launch
                runCatching{publish(client,device,"pushall","")}
                delay((sent.sentAt+6000-now()).coerceAtLeast(0L))
            }
            if(current!==client || status.value.lampRequest!==sent)return@launch
            // Keep the target visible and locked during verification. Never retry the write.
            val verifying=sent.copy(verifyAt=now())
            status.update{ if(it.lampRequest===sent)it.copy(lampRequest=verifying) else it }
            while(current===client && status.value.lampRequest===verifying){
                runCatching{publish(client,device,"pushall","")}
                delay(12000)
            }
        }
    }
    suspend fun send(cmd:String,arg:String,expectedPause:Report?=null)=withContext(Dispatchers.IO) {
        val c=printer
        val client=current?:throw DeviceError("打印机已断开")
        val link=status.value
        link.staleBlock(now())?.let{throw DeviceError(it)}
        if(expectedPause!=null && (cmd!="resume" || !link.report.sameLayerPause(expectedPause)))throw DeviceError("暂停层已变化")
        val valid=when(cmd) {
            "pause","print_speed" -> link.report.state=="RUNNING"
            "resume" -> link.report.state=="PAUSE"
            "stop" -> link.report.printing
            else -> true
        }
        if(!valid)throw DeviceError("当前${link.report.status}，无法${commandName(cmd)}")
        publish(client,c,cmd,arg)
    }
    internal val skipRequest=MutableStateFlow<SkipRequest?>(null)
    private fun finishSkip(request:SkipRequest,message:String){
        if(skipRequest.compareAndSet(request,null))(context as PanelApp).notice(message)
    }
    internal fun skip(plan:SkipPlan){
        val app=context as PanelApp
        val client=current?:return app.notice("打印机已断开")
        val device=printer
        val requested=now()
        val request=SkipRequest(plan,Commands.next())
        if(!skipRequest.compareAndSet(null,request))return app.notice("上一条跳件指令尚未确认")
        scope.launch(Dispatchers.IO){
            try{
                val link=status.value
                if(!app.foreground.value || app.black.value || now()-requested>1500)
                    throw DeviceError("面板状态已变化，请重新确认跳件")
                link.staleBlock(now())?.let{throw DeviceError(it)}
                val cached=previews.state.value
                if(cached?.source!=plan.source || cached.preview.plate!==plan.plate)
                    throw DeviceError("切片已变化，请重新选择")
                val packet=plan.packet(link.report,request.sequence)
                if(client!==current || !client.isConnected || skipRequest.value!==request)throw DeviceError("连接已变化，未发送跳件")
                client.publish("device/${device.serial}/request",packet.toByteArray(),0,false)
                // A command ACK is not a skipped-object report. Only refresh telemetry.
                repeat(2){
                    delay(if(it==0)1200 else 4000)
                    if(skipRequest.value!==request || client!==current)return@launch
                    runCatching{publish(client,device,"pushall","")}
                }
                delay(5500)
                finishSkip(request,request.timeoutMessage())
            }catch(e:DeviceError){finishSkip(request,e.detail)}
            catch(e:Exception){finishSkip(request,"跳件通信中断，结果未知，请核对机身状态")}
        }
    }
    private val lastAxisQuery=java.util.concurrent.atomic.AtomicLong(-5000L)
    internal fun refreshAxes(){
        val session=current ?: return
        val device=printer
        val last=lastAxisQuery.get()
        val t=now()
        if(!status.value.online || t-last<4000 || !lastAxisQuery.compareAndSet(last,t))return
        scope.launch(Dispatchers.IO){
            if(session===current)runCatching{publish(session,device,"pushall","")}
        }
    }
    private fun verifyFan(session:MqttClient,device:Printer,index:Int,sent:FanRequest){
        scope.launch(Dispatchers.IO){
            delay(1400)
            if(session!==current || status.value.fanRequests[index]!==sent)return@launch
            runCatching{publish(session,device,"pushall","")}
            delay((sent.sentAt+6000-now()).coerceAtLeast(0L))
            val verifying=sent.copy(verifyAt=now())
            status.update{it.setFan(index,sent,verifying)}
            while(session===current && status.value.fanRequests[index]===verifying){
                runCatching{publish(session,device,"pushall","")}
                delay(12000)
            }
        }
    }
    internal val manualUntil=MutableStateFlow(0L)
    internal val dryRequest=MutableStateFlow<Pair<String,Manual.Dry>?>(null)
    private fun verifyDryer(session:MqttClient,device:Printer,request:Pair<String,Manual.Dry>){
        scope.launch(Dispatchers.IO){
            val action=request.second
            try{
                // Only refresh telemetry. Never retry a heating command on timeout.
                for(i in 1..24){
                    delay(500)
                    if(current!==session || dryRequest.value!=request)return@launch
                    val dryer=status.value.report.dryers[action.unit] ?: return@launch
                    if(action.confirmedBy(dryer))return@launch
                    if(dryer.stage in 5..6 || (!action.stop && dryer.restriction!=null && dryer.reasons?.firstOrNull() !in listOf(4,6))){
                        (context as PanelApp).notice(dryer.restriction ?: dryer.status)
                        return@launch
                    }
                    if(i==2 || i==12)runCatching{publish(session,device,"pushall","")}
                }
                (context as PanelApp).notice("未确认烘干状态，请查看机身")
            }finally{dryRequest.compareAndSet(request,null)}
        }
    }
    // G-code ACKs only identify the sequence. Keep a small, bounded set of
    // recent manual actions so a refusal can name the axis, heater or fan.
    private val recentActions=object:LinkedHashMap<String,String>(){
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,String>)=size>16
    }
    private val sending=java.util.concurrent.atomic.AtomicBoolean(false)
    internal suspend fun operate(action:Manual,confirmed:Report) {
        val session=current ?: throw DeviceError("请先连接打印机")
        val device=printer
        val requested=now()
        if(!sending.compareAndSet(false,true))throw DeviceError("上一条指令正在发送")
        val index=(action as? Manual.Fan)?.channel?.minus(1)
        var fan=if(action is Manual.Fan)FanRequest(action.percent) else null
        try {
            // Claim on the UI thread before the sheet clears its slider draft.
            if(index!=null){
                status.update{if(current===session)it.setFan(index,null,fan) else it}
                if(status.value.fanRequests[index]!==fan)throw DeviceError("风速尚未确认")
            }
            withContext(Dispatchers.IO) {
                val link=status.value
                val time=now()
                if(session!==current || !session.isConnected || time-requested>1500 ||
                    !(context as PanelApp).foreground.value || context.black.value)
                    throw DeviceError("连接状态变化，请重新操作")
                if(!device.ready || printer!=device || confirmed.connectionId!=generation ||
                    link.report.connectionId!=generation || confirmed.rack!=link.report.rack ||
                    confirmed.kind!=link.report.kind)throw DeviceError("打印机已变化，请重新确认")
                if(time<manualUntil.value)throw DeviceError("请等待上一次操作完成")
                (link.staleBlock(time) ?: action.blocked(link.report))?.let{throw DeviceError(it)}
                if(confirmed.state!=link.report.state || confirmed.error!=link.report.error)
                    throw DeviceError("打印状态已变化，请重新确认")
                val sequence=Commands.next()
                val packet=action.packet(link.report,sequence,confirmedUnloadFault=confirmed.failedUnload)
                val request=if(action is Manual.Dry)sequence to action else null
                if(request!=null && !dryRequest.compareAndSet(null,request))throw DeviceError("正在确认烘干状态")
                if(action is Manual.Change && dryRequest.value!=null)throw DeviceError("正在确认烘干状态")
                if(index!=null){
                    val claim=checkNotNull(fan)
                    val sent=claim.copy(sentAt=now())
                    status.update{it.setFan(index,claim,sent)}
                    fan=sent
                    if(current!==session || status.value.fanRequests[index]!==sent)throw DeviceError("连接状态变化，请重新操作")
                }
                manualUntil.value=time+action.holdMs
                synchronized(recentActions){recentActions[sequence]=action.labelFor(link.report.kind)}
                session.publish("device/${device.serial}/request",packet.toByteArray(),0,false)
                if(request!=null)verifyDryer(session,device,request)
                if(index!=null)verifyFan(session,device,index,checkNotNull(fan))
                if(action===Manual.Home)scope.launch(Dispatchers.IO){
                    for(wait in listOf(10000L,15000L,5000L)){
                        delay(wait)
                        if(current!==session)return@launch
                        refreshAxes()
                    }
                }
            }
        }catch(e:Exception){
            if(action is Manual.Dry)dryRequest.update{if(it?.second===action)null else it}
            if(index!=null)status.update{it.setFan(index,fan,null)}
            throw e
        }finally{sending.set(false)}
    }
    internal fun attachUsage(book:FilamentBook,id:Long,key:ModelKey,usage:List<Portion>){
        synchronized(book){
            val currentReport=status.value.report
            val active=currentReport.modelKey()
            if(book!==stock || book.runId()!=id ||
                active.plate!=null && active.plate!=key.plate ||
                active.name.isNotBlank() && key.name.isNotBlank() && active.name!=key.name)return
            book.attach(id,usage,currentReport)
            status.update{if(stock===book)it.copy(report=book.decorate(it.report)) else it}
        }
    }
    internal fun calibrate(book:FilamentBook?,spool:Spool,value:Stock?){
        if(book==null)throw DeviceError("请先连接打印机")
        synchronized(book){
            val link=status.value
            val live=link.report.slots.find{it.number==spool.number}
            if(stock!==book || !link.online || live?.stockKey!=spool.stockKey || !link.report.hasReel(spool.number))
                throw DeviceError("料卷已变化，请重新选择")
            book.set(live,value)
            status.update{if(stock===book)it.copy(report=book.decorate(it.report)) else it}
        }
    }
    internal suspend fun writeWeight(book:FilamentBook?,spool:Spool,total:Int,left:Int){
        val session=current ?: throw DeviceError("请先连接打印机")
        val device=printer
        if(book==null || !sending.compareAndSet(false,true))throw DeviceError("请等待上一条指令完成")
        try{
            withContext(Dispatchers.IO){
                val link=status.value
                val t=now()
                if(book!==stock || session!==current || !session.isConnected || !(context as PanelApp).visible ||
                    context.black.value || link.controlBlock(t)!=null || t<manualUntil.value)
                    throw DeviceError("请等待设备空闲并确认连接")
                val payload=weightPacket(link.report,spool,total,left,Commands.next())
                manualUntil.value=t+2000
                session.publish("device/${device.serial}/request",payload.toByteArray(),0,false)
                delay(500)
                if(session===current)runCatching{publish(session,device,"pushall","")}
                val answer=withTimeoutOrNull(8000){
                    status.first {v->
                        v.online && v.at>t && v.report.slots.any{it.number==spool.number && it.stockKey==spool.stockKey &&
                            it.capacity==total && it.grams==left}
                    }
                }
                if(answer==null || session!==current)throw DeviceError("未收到设备克数确认，可重新读取或改为本机管理")
                calibrate(book,spool,null)
            }
        }finally{sending.set(false)}
    }
    internal suspend fun <T> withHistory(expected:Printer,block:suspend InternalModels.()->T):T{
        if(printer!=expected || !status.value.online)throw DeviceError("打印机已切换或离线")
        expected.requireCard(current?.isConnected==true)
        return InternalModels.use(expected,tls(expected,6000),block)
    }
    internal fun card():SdCard{
        val p=printer
        p.requireCard(current?.isConnected==true && status.value.online)
        return SdCard(p,tls(p,990))
    }
    internal suspend fun startPrint(plan:PrintPlan,expected:Printer,usage:List<Portion>,original:ReprintKey?=null,preview:ModelPreview?=null)=withContext(Dispatchers.IO){
        val session=current ?: throw DeviceError("请先连接打印机")
        if(!expected.canStartFile)throw DeviceError("请先连接打印机")
        if(expected!=printer || !sending.compareAndSet(false,true))throw DeviceError("连接或操作状态变化，请重试")
        try{
            val time=now()
            val rows=if(plan.item.internalStorage)withHistory(expected){list()} else card().list(plan.item.parent)
            val live=rows.singleOrNull{it.path==plan.item.path}
            if(live!=plan.item)throw DeviceError("文件已变化，请刷新后重新选择")
            ensureActive()
            val t=now()
            val link=status.value
            if(session!==current || !session.isConnected || printer!=expected || link.report.kind!=expected.kind || t-time>15000 ||
                !(context as PanelApp).foreground.value || context.black.value)throw DeviceError("确认已失效，请重新检查任务")
            if(t<manualUntil.value)throw DeviceError("请等待上一次操作完成")
            (link.staleBlock(t) ?: plan.blocked(link.report,original))?.let{throw DeviceError(it)}
            val payload=plan.packet(link.report,Commands.next(),original)
            manualUntil.value=t+30000L
            session.publish("device/${expected.serial}/request",payload.toByteArray(),0,false)
            stock?.let{book->synchronized(book){
                if(printer==expected && session===current){
                    book.planned(plan,usage,t)
                    sentPreview=preview?.takeIf{it.interactive && it.plate==plan.plate}?.let{SentModel(plan.item,it,t)}
                }
            }}
        }finally{sending.set(false)}
    }
    fun camera(show:Boolean){
        if(show && video?.isActive==true) return
        videoGeneration++;video?.cancel();video=null;frame.value=Frame()
        val g=videoGeneration
        val c=printer
        if(!show || !c.ready) return
        video=scope.launch(Dispatchers.IO){
            while(isActive) {
                try {
                    (tls(c,6000).createSocket() as SSLSocket).use { s ->
                        s.soTimeout=9000
                        s.connect(InetSocketAddress(c.ip,6000),6000)
                        s.startHandshake()
                        s.outputStream.write(Commands.cameraAuth(c.code))
                        val input=DataInputStream(s.inputStream.buffered())
                        while(isActive){
                            val bytes=Commands.jpeg(input)
                            val size=BitmapFactory.Options().apply{inJustDecodeBounds=true}
                            BitmapFactory.decodeByteArray(bytes,0,bytes.size,size)
                            check(size.outWidth in 1..2560 && size.outHeight in 1..1440)
                            val bmp=checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
                            if(g==videoGeneration) frame.value=Frame(bmp,"实时")
                        }
                    }
                } catch(e:Exception) {
                    if(g==videoGeneration) frame.value=Frame(note="相机无响应 · 正在重连")
                    delay(5000)
                }
            }
        }
    }
}
