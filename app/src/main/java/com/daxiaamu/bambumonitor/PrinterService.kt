package com.daxiaamu.bambumonitor

import android.app.*
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class PrintNotice(val state:String,val percent:Int?=null,val minutes:Int?=null){
    val text get()=buildList {
        add(state)
        percent?.let{add("$it%")}
        minutes?.let{add("剩余 $it 分钟")}
    }.joinToString(" · ")
}

internal fun Link.printNotice():PrintNotice{
    if(!online)return PrintNotice(if(message=="尚未连接")"正在连接打印机" else message)
    val r=report
    val title=if(r.hasPrintFault)r.faultTitle else r.status
    return if(r.printing)PrintNotice(title,r.progress?.takeIf{it in 0..100},r.left?.takeIf{it>0})
        else PrintNotice(title)
}

internal fun Report.finishedAfter(previous:Report):Boolean {
    if(state!="FINISH" || hasPrintFault || !previous.printing || previous.connectionId!=connectionId)return false
    // Local jobs can have no task ID or use 0 as a placeholder.
    return taskId.isBlank() || taskId=="0" || previous.taskId.isBlank() || previous.taskId=="0" || taskId==previous.taskId
}

internal const val SUCCESS_CHANNEL="print_success"
internal const val SUCCESS_NOTIFICATION=13

private fun android.content.Context.openPanelIntent():PendingIntent {
    val open=Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    return PendingIntent.getActivity(this,2,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

internal fun PanelApp.notifyPrintSuccess(printer:Printer,report:Report){
    val cfg=config.value
    if(!cfg.printSuccessAlert || cfg.printer!=printer || !printer.ready)return
    val manager=getSystemService(NotificationManager::class.java)
    try{
        if(!NotificationManagerCompat.from(this).areNotificationsEnabled())return
        if(Build.VERSION.SDK_INT>=26 && manager.getNotificationChannel(SUCCESS_CHANNEL)==null){
            val channel=NotificationChannel(SUCCESS_CHANNEL,"打印成功",NotificationManager.IMPORTANCE_DEFAULT)
            channel.setSound(Settings.System.DEFAULT_NOTIFICATION_URI,AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            manager.createNotificationChannel(channel)
        }
        val name=report.name.ifBlank{report.gcodeFile.substringAfterLast('/')}.ifBlank{"打印任务已完成"}
        val note=NotificationCompat.Builder(this,SUCCESS_CHANNEL).setSmallIcon(R.drawable.logo)
            .apply{if(Build.VERSION.SDK_INT<26)setSound(Settings.System.DEFAULT_NOTIFICATION_URI)}
            .setContentTitle("打印成功").setContentText(name)
            .setCategory(Notification.CATEGORY_STATUS).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openPanelIntent()).setAutoCancel(true)
            .apply{report.timing.duration()?.let{setSubText("耗时 $it")}}
            .build()
        manager.notify(SUCCESS_NOTIFICATION,note)
    }catch(_:SecurityException){
        // The system can revoke notification permission between the check and notify().
    }
}

/** Keep the MQTT session independent of both the activity and the optional camera. */
class PrinterService:Service(){
    private val app get()=application as PanelApp
    private var updates:Job?=null
    override fun onBind(intent:Intent?):IBinder?=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        val printer=app.config.value.printer
        if(!printer.ready){
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager=getSystemService(NotificationManager::class.java)
        if(Build.VERSION.SDK_INT>=26)manager.createNotificationChannel(
            NotificationChannel("printer","打印机连接",NotificationManager.IMPORTANCE_LOW))
        val pending=openPanelIntent()
        fun notification(info:PrintNotice)=NotificationCompat.Builder(this,"printer").setSmallIcon(R.drawable.logo)
            .setContentTitle("拓竹工作台 · ${info.text}").setContentText("正在监听打印状态 · 点此返回工作台")
            .setContentIntent(pending).setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply{
                info.percent?.let{setProgress(100,it,false)}
                setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        val initial=app.bambu.status.value.printNotice()
        try{startForeground(12,notification(initial))}catch(e:Exception){
            app.notice("后台连接启动失败，请在前台使用工作台")
            stopSelf()
            return START_NOT_STICKY
        }
        app.monitoring.value=true
        app.backgroundPolicy()
        app.bambu.connect(printer)
        updates?.cancel()
        updates=app.scope.launch{
            var shown=initial
            app.bambu.status.map{it.printNotice()}.distinctUntilChanged().collect{info->
                if(info!=shown){
                    runCatching{manager.notify(12,notification(info))}.onSuccess{shown=info}
                    delay(1000)
                }
            }
        }
        return START_STICKY
    }
    override fun onDestroy(){
        updates?.cancel()
        app.monitoring.value=false
        app.backgroundPolicy()
        super.onDestroy()
    }
}
