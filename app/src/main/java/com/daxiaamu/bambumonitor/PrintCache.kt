package com.daxiaamu.bambumonitor

import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// A print is scoped to one printer connection and one inventory run. Progress,
// pauses and incoming temperature reports do not change the source.
internal data class PrintSource(val connection:Int,val run:Long,val key:ModelKey){
    fun matches(r:Report):Boolean {
        if(!r.printing || r.connectionId!=connection)return false
        val next=r.modelKey()
        // PREPARE often lacks the timestamp or cloud id. FilamentBook also
        // increments run on a restart, even for the same filename.
        return next.name==key.name && next.file==key.file && next.plate==key.plate &&
            (key.task.isBlank() || key.task=="0" || key.task==next.task) &&
            (key.start==null || key.start==next.start)
    }
}
// Estimated overall completion, weighted by stage. No timer advances it while
// the printer stalls. Only the view can confirm that the first frame arrived.
internal class ModelLoad(ready:Boolean=false){
    private val value=MutableStateFlow(if(ready)85 else 0)
    val percent=value.asStateFlow()
    private fun advance(start:Int,end:Int,done:Long,total:Long){
        if(total<=0L)return
        val next=start+((end-start)*done.coerceIn(0L,total)/total).toInt()
        if(next>value.value)value.update{maxOf(it,next)}
    }
    fun downloaded(bytes:Long,total:Long)=advance(0,60,bytes,total)
    fun parsed(bytes:Long,total:Long)=advance(60,85,bytes,total)
    fun uploaded(bytes:Int,total:Int)=advance(85,98,bytes.toLong(),total.toLong())
}

internal data class CachedPrint(val source:PrintSource,val preview:ModelPreview,val load:ModelLoad,val evicted:Boolean=false)

// Only the IO worker owns the file. A cancelled download must finish closing its
// sockets and both readers before the file is removed. Never use it to start a job.
internal class PrintCache(
    private val scope:CoroutineScope,private val directory:File,
    private val download:suspend (PrintSource,File,ModelLoad)->Plate,
    private val usage:suspend (PrintSource,File,Plate)->Unit
){
    // The cache has no cross-process identity. Remove leftovers from a killed process.
    private val cleaned=scope.async(Dispatchers.IO){
        directory.mkdirs()
        directory.listFiles()?.filter{it.name.startsWith("task-") && it.name.endsWith(".tmp")}?.forEach{it.delete()}
    }
    private val result=MutableStateFlow<CachedPrint?>(null)
    val state=result.asStateFlow()
    private class Session(val source:PrintSource){
        var load=ModelLoad()
        val requests=Channel<Unit>(Channel.CONFLATED)
        lateinit var job:Job
        var usageAt=Long.MAX_VALUE
        var retryAt=Long.MAX_VALUE
        var failures=0
        var loading=false
        var needsUsage=false
        var at=0L
    }
    private var current:Session?=null

    @Synchronized fun clear(){
        current?.job?.cancel()
        current=null
        result.value=null
    }

    @Synchronized fun observe(r:Report,run:Long,at:Long,needsUsage:Boolean,seed:ModelPreview?=null){
        if(!r.printing){
            if(r.state.isNotBlank())clear()
            return
        }
        val source=PrintSource(r.connectionId,run,r.modelKey())
        val previous=current?.source
        // A fast printer can report RUNNING while the start command is still
        // being acknowledged. Prefer the confirmed local model over a pending fetch.
        val local=seed?.takeIf{it.interactive}
        if(previous==null || previous.run!=run || !previous.matches(r) ||
            local!=null && result.value?.preview?.interactive!=true){
            clear()
            if(r.name.isBlank() && r.gcodeFile.isBlank())return
            val s=Session(source)
            current=s
            val ready=local
            if(ready!=null)s.load=ModelLoad(true)
            result.value=CachedPrint(source,ready?:ModelPreview(note="读取模型…"),s.load)
            s.job=scope.launch(Dispatchers.IO){serve(s)}
            if(ready==null)request(s)
        }
        val s=current?:return
        s.at=at
        if(needsUsage && (!s.needsUsage || at>=s.usageAt) && !s.loading){
            s.usageAt=at+60_000L
            request(s)
        }
        s.needsUsage=needsUsage
        if(at>=s.retryAt && !s.loading)request(s)
    }

    private fun request(s:Session){
        s.loading=true
        s.retryAt=Long.MAX_VALUE
        s.requests.trySend(Unit)
    }

    @Synchronized fun retry(source:PrintSource){
        val s=current?:return
        if(s.source!=source || s.loading)return
        s.load=ModelLoad()
        result.value=CachedPrint(source,ModelPreview(note="读取模型…"),s.load)
        request(s)
    }

    @Synchronized fun trim(){
        val active=result.value?:return
        if(current?.loading==false && active.preview.print!=null)
            result.value=CachedPrint(active.source,ModelPreview(plate=active.preview.plate),active.load,evicted=true)
    }

    @Synchronized private fun publish(s:Session,preview:ModelPreview){
        if(current===s)result.value=CachedPrint(s.source,preview,s.load)
    }

    private suspend fun serve(s:Session){
        var file:File?=null
        var plate:Plate?=null
        try{
            cleaned.await()
            for(signal in s.requests){
                val existing=synchronized(this){
                    if(current!==s)return
                    result.value?.preview?.takeIf{it.interactive}
                }
                try{
                    if(!directory.exists())directory.mkdirs()
                    val tmp=file?:File.createTempFile("task-",".tmp",directory).also{file=it}
                    if(existing==null && s.failures>0){
                        s.load=ModelLoad()
                        publish(s,ModelPreview(note="读取模型…"))
                    }
                    val selected=plate?.takeIf{tmp.length()>0}?:download(s.source,tmp,s.load).also{plate=it}
                    currentCoroutineContext().ensureActive()
                    coroutineScope {
                        if(synchronized(this@PrintCache){
                            if(s.needsUsage)s.usageAt=s.at+60_000L
                            s.needsUsage
                        })launch{usage(s.source,tmp,selected)}
                        if(existing==null){
                            s.load.downloaded(1,1)
                            publish(s,ModelPreview(selected,note="生成 3D…"))
                            val model=platePreview(tmp,selected,load=s.load)
                            if(model.interactive)s.load.parsed(1,1)
                            publish(s,model)
                        }
                    }
                }catch(e:CancellationException){throw e}
                catch(e:Exception){
                    if(plate==null){file?.delete();file=null}
                    if(existing==null)publish(s,ModelPreview(note=(e as? DeviceError)?.detail?:"读取失败"))
                    synchronized(this){
                        if(++s.failures<=3)s.retryAt=s.at+when(s.failures){1->3000L;2->15000L;else->60000L}
                    }
                }finally{
                    synchronized(this){
                        s.loading=false
                        if(current===s && s.needsUsage && s.usageAt==Long.MAX_VALUE && plate!=null)request(s)
                    }
                }
            }
        }finally{file?.delete()}
    }
}
