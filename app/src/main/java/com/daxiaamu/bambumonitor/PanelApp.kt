package com.daxiaamu.bambumonitor

import android.Manifest
import androidx.core.content.ContextCompat
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.*
import android.content.pm.PackageManager

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.widget.Toast
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class Vault(context:Context) {
    private val prefs=context.getSharedPreferences("panel",0)
    private val alias="panel.config.v1"
    private val key:SecretKey by lazy {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getKey(alias,null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }
    fun save(c:Config) {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key)
        val bytes=cipher.iv+cipher.doFinal(c.encode().toByteArray())
        prefs.edit().putString("sealed",Base64.getEncoder().encodeToString(bytes)).apply()
    }
    fun load():Config {
        val raw=prefs.getString("sealed",null)?:return Config()
        val bytes=Base64.getDecoder().decode(raw)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes.copyOf(12)))
        return Config.decode(String(cipher.doFinal(bytes,12,bytes.size-12)))
    }
}
data class Reading(val on:Boolean?=null,val busy:Boolean=false,val note:String="等待同步",
                   val pending:Boolean?=null,val unconfirmed:Boolean=false,val climate:Climate?=null) {
    val displayed get()=pending ?: on
    val canToggle get()=on!=null && !busy && !unconfirmed
    internal fun afterClimateRead(value:Climate?,error:String?=null):Reading =
        if(value!=null && value.available) Reading(note="",climate=value)
        else Reading(note=error ?: value?.issue?.ifBlank{null} ?: "暂无数据",climate=climate,unconfirmed=true)
    internal fun begin(target:Boolean?):Reading? {
        if(busy || target!=null && unconfirmed)return null
        return copy(busy=true,pending=target,note="")
    }
    internal fun failed(reason:String)=Reading(on=on,note=reason,unconfirmed=true)
}
internal class Routine {
    private val engine=Automation()
    private var last:Boolean?=null
    private var retry=0L
    private var lastDesired:Boolean?=null
    private var lastArrival=0L
    var nextRead=0L

    fun next(d:Device,at:Long,person:Boolean?,arrivalAt:Long,report:Report?,state:Reading?):Boolean?{
        val desired=engine.decide(d,at,person,report)?:return null
        // A new visit must send an explicit ON even if the cached reading and
        // the last acknowledged command both say ON. Never fight an external
        // override by reasserting the same target on every poll.
        if(desired!=lastDesired || (d.rule==Rule.PERSON && desired && arrivalAt!=lastArrival)){
            if(d.rule==Rule.PERSON)last=null
            lastArrival=arrivalAt
            lastDesired=desired
            retry=0L
        }
        if(state?.busy==true || state?.unconfirmed==true || at<retry || desired==last)return null
        return desired
    }
    fun manual(){last=lastDesired}
    fun completed(value:Boolean,actual:Boolean?,at:Long){
        // An old OFF response must not postpone an arrival queued during it.
        if(value!=lastDesired)return
        if(actual==value){last=value;retry=0L}
        else retry=at+if(actual==null)30_000L else 15_000L
    }
}
class PanelApp:Application() {
    val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    internal val updates by lazy { PanelUpdates(this,scope) }
    val config=MutableStateFlow(Config())
    val readings=MutableStateFlow(mapOf<String,Reading>())
    private val switches=SwitchMonitor(scope,readings)
    val person=MutableStateFlow<Boolean?>(null)
    internal var arrivalAt=0L
    val cameraNote=MutableStateFlow("未启用")
    val black=MutableStateFlow(false)
    private val connection=lazy { Bambu(this,scope) }
    val bambu by connection

    @Suppress("DEPRECATION","OVERRIDE_DEPRECATION")
    override fun onTrimMemory(level:Int){
        super.onTrimMemory(level)
        if(connection.isInitialized() && (level==TRIM_MEMORY_RUNNING_CRITICAL || level>=TRIM_MEMORY_BACKGROUND))
            bambu.previews.trim()
    }
    internal val photo by lazy { printerPhoto(resources) }
    private val vault by lazy { Vault(this) }
    private val routines=mutableMapOf<String,Routine>()
    private val intent get()=Intent(this,PresenceService::class.java)
    val foreground=MutableStateFlow(false)
    // Android may start a replacement Activity before calling onStop on the old one.
    internal val panelOwner=MutableStateFlow<Any?>(null)
    private val printerIntent get()=Intent(this,PrinterService::class.java)
    val monitoring=MutableStateFlow(false)
    var visible=false
    var asleep=false
    var touched=0L
    var sensorActive=false
    private var active=false
    private var pendingStop:Job?=null
    val admin get()=ComponentName(this,PanelAdmin::class.java)
    val policy get()=getSystemService(DevicePolicyManager::class.java)
    val authorized get()=policy.isAdminActive(admin)
    override fun onCreate() {
        super.onCreate()
        scope.launch(Dispatchers.Default){photo}
        config.value=runCatching { vault.load() }.getOrElse { notice("本机密钥不可用，请重新配置");Config() }
        scope.launch {
            while(isActive){
                if(active) tick()
                delay(1000)
            }
        }
    }
    fun notice(msg:String){ scope.launch { Toast.makeText(this@PanelApp,msg,Toast.LENGTH_SHORT).show() } }
    fun save(next:Config):Boolean {
        try { vault.save(next) } catch(e:Exception){notice("系统安全存储不可用，未保存");return false}
        val old=config.value
        val unchanged=next.devices.filter { it in old.devices && when(it.route){
            Route.HA -> next.haToken==old.haToken && next.haUrl==old.haUrl
            Route.MI -> next.mi==old.mi
            Route.LAN -> true
        } && !(it.rule==Rule.AMS && next.printer!=old.printer) }.map { it.key }.toSet()
        routines.keys.retainAll(unchanged)
        switches.retain(unchanged)
        readings.value=readings.value.filterKeys { it in unchanged }
        config.value=next
        if(active) bambu.connect(next.printer)
        if(next.printer!=old.printer)syncPrinterService()
        if(next.detect!=old.detect) sensor()
        return true
    }
    internal fun syncPrinterService(fromSystem:Boolean=false){
        if(!config.value.printer.ready)stopService(printerIntent)
        else if((visible || fromSystem) && !monitoring.value)runCatching{ContextCompat.startForegroundService(this,printerIntent)}
            .onFailure{notice("系统未允许后台连接")}
    }
    fun resumePanel(owner:Any){
        panelOwner.value=owner
        pendingStop?.cancel()
        visible=true; active=true; asleep=false; foreground.value=true
        touch()
        bambu.connect(config.value.printer)
        syncPrinterService()
        sensor()
    }
    fun leavePanel(owner:Any){
        if(panelOwner.value!==owner)return
        panelOwner.value=null
        bambu.camera(false)
        pendingStop?.cancel()
        visible=false; foreground.value=false
        pendingStop=scope.launch {
            delay(1400)
            if(!visible && !asleep)backgroundPolicy()
        }
    }
    internal fun backgroundPolicy(){
        if(visible || asleep)return
        active=monitoring.value || sensorActive
        if(!monitoring.value)bambu.disconnect()
        if(!sensorActive)person.value=null
        black.value=false
    }
    fun touch(){ touched=now();black.value=false }
    fun hasCameraPermission()=checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED
    fun sensor(){
        if(!config.value.detect){
            stopService(intent);person.value=null;black.value=false;cameraNote.value="未启用"
        } else if(visible && !sensorActive) {
            if(!hasCameraPermission()) {
                cameraNote.value="缺少相机权限";return
            }
            runCatching { ContextCompat.startForegroundService(this,intent) }.onFailure { cameraNote.value="启动失败，请重新开启" }
        }
    }
    fun command(cmd:String,arg:String=""){
        if(cmd=="ledctrl"){bambu.setLamp(arg=="on");return}
        scope.launch {
            runCatching { bambu.send(cmd,arg) }.onSuccess { notice("已发送，等待打印机反馈") }
                .onFailure { notice((it as? DeviceError)?.detail?:"${commandName(cmd)}通信失败，请核对打印机状态") }
        }
    }
    private fun tick(){
        val link=bambu.status.value
        val report=link.report.takeIf { link.online && now()-link.at<35000 }
        val due=mutableListOf<Device>()
        config.value.devices.forEach { d ->
            val r=routines.getOrPut(d.key){Routine()}
            if(d.isMeter){
                if(now()>=r.nextRead && readings.value[d.key]?.busy!=true)due+=d
                return@forEach
            }
            val desired=r.next(d,now(),person.value,arrivalAt,report,readings.value[d.key])
            if(desired!=null)sync(d,desired,true)
        }
        switches.poll(config.value,visible && !black.value && !asleep)
        if(due.isNotEmpty())syncMeters(due)
    }
    private fun syncMeters(devices:List<Device>){
        val cfg=config.value
        val pending=devices.filter{it.isMeter && it in cfg.devices && readings.value[it.key]?.busy!=true}
            .associateWith{routines.getOrPut(it.key){Routine()}}
        if(pending.isEmpty())return
        val before=readings.value
        readings.value=before+pending.keys.associate{it.key to (before[it.key]?:Reading()).copy(busy=true)}
        val ha=pending.keys.filter{it.route==Route.HA}
        val cloud=pending.keys.filter{it.route==Route.MI}
        fun refresh(group:List<Device>,read:()->Map<String,Climate>)=scope.launch {
            val result=try { Result.success(withContext(Dispatchers.IO){read()}) }
                catch(e:CancellationException){throw e}
                catch(e:Exception){Result.failure(e)}
            val next=readings.value.toMutableMap()
            for(device in group){
                val routine=pending.getValue(device)
                val key=device.key
                if(routines[key]!==routine)continue
                routine.nextRead=now()+60_000
                val value=result.getOrNull()?.get(key)
                next[key]=(before[key] ?: Reading()).afterClimateRead(value,result.exceptionOrNull()?.explain())
            }
            readings.value=next
        }
        if(cloud.isNotEmpty())refresh(cloud){Xiaomi(cfg.mi).climates(cloud)}
        for(d in ha)refresh(listOf(d)){mapOf(d.key to Home.climate(cfg,d))}
    }
    fun sync(d:Device,value:Boolean?=null,automatic:Boolean=false) {
        val cfg=config.value
        if(d !in cfg.devices) return
        if(value==null){
            if(d.isMeter)syncMeters(listOf(d)) else switches.poll(cfg,awake=true,manual=d)
            return
        }
        if(d.isMeter)return
        val r=routines.getOrPut(d.key){ Routine() }
        val old=readings.value[d.key]?:Reading()
        if(!automatic && (!old.canToggle || old.on==value))return
        val started=old.begin(value) ?: return
        if(!automatic)r.manual()
        switches.beginWrite(d.key)
        fun show(v:Reading) { readings.value=readings.value+(d.key to v) }
        show(started)
        scope.launch {
            val result=runCatching { withContext(Dispatchers.IO){
                fun read()=if(d.route==Route.MI) Xiaomi(cfg.mi).state(d,null,fresh=true) else operate(cfg,d)
                val result=operate(cfg,d,value)
                val first=if(d.route==Route.HA)result else {
                    delay(800)
                    read()
                }
                if(first==value)first else {
                    // A slow gateway may still report the pre-command state.
                    delay(1200)
                    read()
                }
            } }
            if(routines[d.key]!==r) return@launch
            switches.afterWrite(d.key,result.isFailure)
            if(automatic)r.completed(value,result.getOrNull(),now())
            result.onSuccess { state ->
                if(state!=value) {
                    show(Reading(state,note="设备仍为"+if(state)"开启" else "关闭"))
                } else {
                    show(Reading(state,note=""))
                }
            }.onFailure {
                show(old.failed(it.explain()))
            }
        }
    }
}
