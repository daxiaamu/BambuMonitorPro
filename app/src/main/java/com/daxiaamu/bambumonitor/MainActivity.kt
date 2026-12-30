package com.daxiaamu.bambumonitor

import android.os.Bundle
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import android.view.MotionEvent
import android.view.WindowManager

import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity:ComponentActivity(){
    val app get()=application as PanelApp
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { MaterialTheme(colorScheme=PanelColors) {
            val black by app.black.collectAsState()
            LaunchedEffect(black){
                window.attributes=window.attributes.apply{screenBrightness=if(black) 0f else -1f}
                val bars=WindowCompat.getInsetsController(window,window.decorView)
                bars.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            }
            Box(Modifier.fillMaxSize().background(BG)){
                Workbench(this@MainActivity,black)
                if(black) Box(Modifier.fillMaxSize().background(Color.Black))
            }
        } }
    }
    internal var homeRequest by mutableIntStateOf(0)
        private set
    override fun onNewIntent(intent:android.content.Intent){
        super.onNewIntent(intent)
        app.touch()
        if(intent.action==android.content.Intent.ACTION_MAIN && intent.hasCategory(android.content.Intent.CATEGORY_HOME))
            homeRequest++
    }
    private var consume=false
    override fun dispatchTouchEvent(ev:MotionEvent):Boolean {
        if(ev.actionMasked==MotionEvent.ACTION_DOWN) consume=app.black.value
        app.touch()
        return consume || super.dispatchTouchEvent(ev)
    }
    override fun onPostResume(){
        super.onPostResume()
        app.updates.start(this)
    }
    internal val session=Any()
    override fun onStart(){super.onStart();app.resumePanel(session)}
    override fun onStop(){app.leavePanel(session);super.onStop()}
}

val sample=Report("RUNNING","螺旋花瓶 · Spiral Vase",68,48,314,460,219.8,220,55.2,55,true,2,
    listOf(Spool(0,"PLA","61E4B0",68),Spool(1,"PETG","EEB164",45),Spool(2,"ABS","E5ECF5",81),Spool(3,"PLA","47CDF7",36,transparent=true)).map{it.copy(capacity=1000)},0,wifi="-48 dBm",homeBits=7,amsState=0,fans=listOf(80,60,30),
    amsHumidity=mapOf(0 to AmsHumidity(percent=32,level=2)),editWeight=true,
    amsTemps=mapOf(0 to 26.0),chamberTemp=38.0,kind=PrinterKind.P1S)

internal const val FILE_BROWSER=6
internal const val FULL_PRINTER=7

@Composable fun Workbench(activity:MainActivity,black:Boolean){
    val app=activity.app
    val cfg by app.config.collectAsState()
    val link by app.bambu.status.collectAsState()
    val sensor by app.cameraNote.collectAsState()
    val update by app.updates.state.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var updateDetail by remember(tab){mutableStateOf<ReleaseInfo?>(null)}
    var demo by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(activity.homeRequest){
        if(activity.homeRequest>0){tab=0;demo=false;updateDetail=null}
    }
    var mock by remember { mutableStateOf(sample) }
    val report=if(demo) mock else link.report
    val online=demo || link.online
    val lamp=if(demo)Reading(mock.light) else link.lamp
    val send:(String,String)->Unit={cmd,arg->
        if(!demo) app.command(cmd,arg) else mock=when(cmd){
            "pause"->mock.copy(state="PAUSE")
            "resume"->mock.copy(state="RUNNING")
            "stop"->mock.copy(state="IDLE")
            "ledctrl"->mock.copy(light=arg=="on")
            "print_speed"->mock.copy(speed=arg.toInt())
            else->mock
        }
    }

    val operate:(Manual)->Unit={action->
        if(demo){
            mock=when(action){
                is Manual.Fan->mock.copy(fans=mock.fans.toMutableList().apply{set(action.channel-1,action.percent)})
                is Manual.Change->mock.copy(tray=action.to)
                is Manual.Heat->if(action.bed)mock.copy(bedTarget=action.target,bed=action.target.toDouble())
                    else mock.copy(nozzleTarget=action.target,nozzle=action.target.toDouble())
                Manual.Home->mock.copy(homeBits=7)
                else->mock
            }
            app.notice("演示 · ${action.label}")
        }else app.scope.launch{
            try{app.bambu.operate(action,report);if(action !is Manual.Fan && action !is Manual.Dry)app.notice("已发送 · ${action.labelFor(report.kind)}")}
            catch(e:Exception){app.notice(if(e is DeviceError)e.detail else "发送异常，请核对设备状态，勿重复操作")}
        }
    }
    val owner by app.panelOwner.collectAsState()
    val foreground=owner===activity.session
    val prefs=remember{app.getSharedPreferences("monitor_page",0)}
    var saved by remember(demo){mutableStateOf(if(demo)null else MonitorPage.read(prefs.getString("last",null)))}
    // A new print temporarily takes priority over the idle preference. Manual
    // choices survive pauses, late filenames, layer changes and cache retries.
    var selected by rememberSaveable(demo,report.connectionId,report.printRun,report.printing){
        mutableStateOf<MonitorPage?>(null)
    }
    val page=MonitorPage.resolve(report.printing,saved,selected)
    val selectPage:(MonitorPage)->Unit={next->
        selected=next
        saved=next
        if(!demo)prefs.edit().putString("last",next.name).apply()
    }
    val stream=foreground && !black && !demo && cfg.printer.ready &&
        (tab==0 || tab==FULL_PRINTER) && page==MonitorPage.CAMERA
    DisposableEffect(stream,cfg.printer){
        if(app.panelOwner.value===activity.session)app.bambu.camera(stream)
        onDispose {
            if(app.panelOwner.value===activity.session)app.bambu.camera(false)
        }
    }
    BackHandler(tab!=0 || demo){ if(tab!=0)tab=0 else demo=false }
    var adding by remember { mutableStateOf(false) }
    val go:(Int)->Unit={ next->
        adding=false
        if(next==3)demo=false
        tab=next
    }
    var fans by remember(tab,demo){mutableStateOf(false)}
    LaunchedEffect(foreground,black){if(!foreground || black)fans=false}
    if(fans)FanSheet(report,demo,link,app,{fans=false},operate)
    val mockDevices=remember(demo){DemoDevices()}
    val viewingModel=foreground && !black && (tab==0 || tab==FULL_PRINTER) && page==MonitorPage.MODEL
    val model=rememberHomeModel(app,report,demo,online,viewingModel)
    val prepare=foreground && !black && tab!=FILE_BROWSER && !(tab==FULL_PRINTER && viewingModel) &&
        (!demo || viewingModel)
    val startup=rememberPreviewStart(if((prepare || viewingModel) && model!=null && !demo)report.modelKey() else null,
        model?.preview?.note?.endsWith("…")==true)
    PrepareHomeFrame(model,report,prepare,viewingModel,startup)
    CompositionLocalProvider(LocalPreviewStart provides startup,LocalModel provides model,LocalPreviewActive provides (foreground && !black)){
    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()){
        if(tab==FULL_PRINTER) CameraPanel(app,report,lamp,online,demo,true,Modifier.fillMaxSize(),
            page,selectPage,send,go)
        else Row(Modifier.fillMaxSize()){
            SideRail(if(tab==FILE_BROWSER)0 else tab,update.unread,go)
            Column(Modifier.weight(1f)){
                val header:@Composable (@Composable ()->Unit)->Unit={leading->
                    StatusLine(tab,if(demo || !cfg.printer.ready)"P1S" else (report.rack ?: cfg.printer.rack)?.model ?: cfg.printer.kind?.title ?: "拓竹",report,lamp,online,demo,update.latest!=null,update.unread,
                        if(cfg.detect) sensor else "",go,send,{fans=true},{adding=true},leading){demo=false;tab=0}
                }
                if(tab!=FILE_BROWSER)header {}
                key(tab,demo) {
                    when(tab){
                        0-> Dashboard(app,report,lamp,online,link.message,demo,mockDevices,page,selectPage,send,go,
                            {go(2);adding=!demo && cfg.devices.isEmpty()},{plan->
                                if(demo)mock=sample.copy(name=plan.item.name,progress=0,layer=1,plateIndex=plan.plate.number)
                            }){mock=sample;demo=true}
                        2-> if(demo)DemoDeviceGrid(mockDevices) else DevicesPage(app,adding){adding=it}
                        3-> {
                            val detail=updateDetail
                            if(detail==null)SettingsPage(activity,{updateDetail=it}){tab=0}
                            else key(detail.key){UpdateDetails(activity,detail){updateDetail=null}}
                        }
                        FILE_BROWSER-> CardPage(app,link,report,demo,foreground && !black,onHome={go(0)},header=header){plan->
                            if(demo)mock=sample.copy(name=plan.item.name,progress=0,layer=1,plateIndex=plan.plate.number)
                            tab=0
                        }
                        4,5-> Controls(app,tab,report,link,demo,foreground && !black,operate){spool->
                            if(demo)mock=mock.copy(slots=mock.slots.map{if(it.number==spool.number)spool else it})
                        }
                    }
                }
            }
        }
    }
    }
    LayerPausePrompt(app,link,foreground && !black && !demo)
}

@Composable private fun LayerPausePrompt(app:PanelApp,link:Link,visible:Boolean){
    val r=link.report
    if(!r.layerPause)return
    // Keep dismissal across screen sleep, tab switches and telemetry refreshes.
    var dismissed by rememberSaveable(r.connectionId,r.taskId,r.layer){mutableStateOf(false)}
    if(dismissed || !visible || !link.online)return
    var sending by remember(r.connectionId,r.taskId,r.layer){mutableStateOf(false)}
    var problem by remember(r.connectionId,r.taskId,r.layer){mutableStateOf("")}
    val scope=rememberCoroutineScope()
    val later={dismissed=true}
    Dialog(onDismissRequest=later,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Column(Modifier.padding(16.dp).widthIn(max=426.dp).fillMaxWidth()
            .background(SurfaceColor,PanelCardShape).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement=Arrangement.spacedBy(14.dp)){
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(10.dp)){
                Box(Modifier.size(38.dp).background(Amber.copy(alpha=.14f),RoundedCornerShape(10.dp)),
                    contentAlignment=Alignment.Center){Glyph(Icons.Rounded.Pause,Amber,26)}
                Txt("已到暂停层",20,White,true,Modifier.weight(1f))
                r.layer?.takeIf{it>0}?.let{Txt("第 ${it} 层",17,Amber)}
            }
            Column(verticalArrangement=Arrangement.spacedBy(5.dp)){
                if(r.name.isNotBlank())Txt(r.name,16,White,modifier=Modifier.basicMarquee())
                Txt("已按切片设置暂停，操作完成后请继续打印。",16,Muted,lines=3)
                if(problem.isNotBlank())Txt(problem,14,Amber,lines=2)
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                Action("稍后处理",Icons.Rounded.Schedule,Modifier.weight(1f),White,click=later)
                Action(if(sending)"等待确认" else "继续打印",Icons.Rounded.PlayArrow,Modifier.weight(1.15f),
                    enabled=!sending,filled=true){
                    if(!sending){
                        sending=true
                        problem=""
                        scope.launch{
                            try{
                                app.bambu.send("resume","",expectedPause=r)
                                // The dialog leaves composition when the printer confirms a state change.
                                delay(10_000)
                                problem="尚未收到恢复确认，请核对打印机状态。"
                            }catch(e:kotlinx.coroutines.CancellationException){throw e}
                            catch(e:Exception){problem="未能继续打印，请检查连接和打印机状态。"}
                            finally{sending=false}
                        }
                    }
                }
            }
        }
    }
}

private val printSpeeds=listOf("静音" to "50%","标准" to "100%","运动" to "124%","狂暴" to "166%")

@Composable private fun SpeedSheet(current:Int?,close:()->Unit,choose:(Int)->Unit){
    Sheet("打印速度",close){
        BoxWithConstraints(Modifier.fillMaxWidth()){
            val columns=if(maxWidth>=360.dp)2 else 1
            Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(10.dp)){
                printSpeeds.indices.chunked(columns).forEach { row ->
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                        row.forEach { i ->
                            val (label,percent)=printSpeeds[i]
                            val selected=current==i+1
                            Row(Modifier.weight(1f).heightIn(min=56.dp).clip(PanelButtonShape)
                                .background(if(selected)Mint else Line)
                                .selectable(selected,role=Role.RadioButton){
                                    if(selected)close() else choose(i+1)
                                }.padding(horizontal=14.dp,vertical=10.dp),
                                verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                Txt(label,16,if(selected)BG else White,selected)
                                if(selected)Glyph(Icons.Rounded.Check,BG,21)
                                Spacer(Modifier.weight(1f))
                                Txt(percent,16,if(selected)BG else Muted,selected)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable internal fun panelHairline()=with(LocalDensity.current){1.toDp()}

@Composable fun PrintControls(app:PanelApp,demo:Boolean,r:Report,send:(String,String)->Unit){
    var skip by remember(demo,r.connectionId,r.printRun,r.modelKey()){mutableStateOf(false)}
    var mockSkipped by remember(demo,r.printRun){mutableStateOf(emptySet<Int>())}
    val pending by app.bambu.skipRequest.collectAsState()
    if(skip)SkipSheet(app,r,demo,mockSkipped,{mockSkipped=mockSkipped+it},{skip=false})
    var stop by remember{mutableStateOf(false)}
    var speed by remember(r.state){mutableStateOf(false)}
    Column(Modifier.fillMaxWidth()){
        val paused=r.state=="PAUSE"
        @Composable fun RowScope.control(label:String,icon:ImageVector,tint:Color,enabled:Boolean,action:()->Unit){
            Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(10.dp))
                .clickable(enabled=enabled,role=Role.Button,onClick=action),contentAlignment=Alignment.Center){
                Glyph(icon,if(enabled)tint else Muted.copy(.55f),23,label)
            }
        }
        val stroke=panelHairline()
        val separator=Muted.copy(.4f)
        HorizontalDivider(thickness=stroke,color=separator)
        Row(Modifier.fillMaxWidth().height(52.dp),verticalAlignment=Alignment.CenterVertically){
            val running=r.state=="RUNNING"
            control(if(paused)"继续" else "暂停",if(paused)Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                if(paused)Mint else White,paused || running){send(if(paused)"resume" else "pause","")}
            VerticalDivider(Modifier.height(20.dp),thickness=stroke,color=separator)
            control("停止",Icons.Rounded.Stop,Red,r.printing){stop=true}
            VerticalDivider(Modifier.height(20.dp),thickness=stroke,color=separator)
            if(r.kind==PrinterKind.P1S && r.rack==null){
                val waiting=!demo && pending!=null
                control(if(waiting)"正在确认跳件" else "跳件",if(waiting)Icons.Rounded.HourglassTop else SkipPartsIcon,
                    White,!waiting && (running || paused)){skip=true}
                VerticalDivider(Modifier.height(20.dp),thickness=stroke,color=separator)
            }
            val level=printSpeeds.getOrNull((r.speed?:0)-1)
            val tint=if(running)White else Muted
            Row(Modifier.weight(1.55f).fillMaxHeight().clip(RoundedCornerShape(10.dp))
                .clickable(enabled=running,role=Role.Button){speed=true},
                horizontalArrangement=Arrangement.spacedBy(4.dp,Alignment.CenterHorizontally),
                verticalAlignment=Alignment.CenterVertically){
                Glyph(Icons.Rounded.Speed,tint,18,level?.first?:"打印速度")
                BasicText(level?.second?:"–%",maxLines=1,style=TextStyle(color=tint,fontWeight=FontWeight.Normal),
                    autoSize=TextAutoSize.StepBased(minFontSize=12.sp,maxFontSize=15.sp))
            }
        }
    }
    if(stop) AlertDialog(onDismissRequest={stop=false},title={Txt("停止打印？",18,White,true)},
        text={Txt("当前任务将终止，无法从暂停位置继续。",15,Muted,lines=3)},
        confirmButton={TextButton(onClick={stop=false;send("stop","")}){Txt("确认停止",17,Red)}},
        dismissButton={TextButton(onClick={stop=false}){Txt("取消",15)}})
    if(speed && r.state=="RUNNING")SpeedSheet(r.speed,{speed=false}){level->
        if(speed){
            speed=false
            send("print_speed",level.toString())
        }
    }
}
