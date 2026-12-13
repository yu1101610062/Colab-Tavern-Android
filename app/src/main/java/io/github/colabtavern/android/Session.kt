package io.github.colabtavern.android

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex

import org.json.JSONObject
import java.util.concurrent.TimeUnit

fun now()=System.currentTimeMillis()
const val CHANNEL="tavern-runtime"
const val STOP="io.github.colabtavern.android.STOP"

class Session(val app:Tavern) {
    private val lock=Mutex()
    private val lease get() = app.vault.json("lease")
    @Volatile private var kernel:Kernel?=null
    @Volatile private var gateway:Gateway?=null
    @Volatile private var cancelled=false
    @Volatile private var message=""
    @Volatile private var state=obj("phase" to "off")
    @Volatile private var started=0L
    @Volatile private var driveToken:String?=null
    @Volatile private var ready=false
    @Volatile var config=JSONObject()
    val inference=Inference { if(ready) kernel else null }
    val running get() = lock.isLocked
    fun snapshot()=JSONObject(state.toString()).put("started",started).put("portOpen",gateway!=null)
        .put("pending",app.vault.get("lease").isNotEmpty())
    fun report(data:JSONObject){
        state=data
        app.emit("state",snapshot())
    }
    private fun checkStop(){if(cancelled) throw Notice(message.ifEmpty{"用户停止"})}
    fun stop(reason:String="用户停止"){
        message=reason
        cancelled=true
        ready=false
        inference.cancel()
        gateway?.close()
        gateway=null
        runCatching {kernel?.post(obj("action" to "stop"))}
        kernel?.stop()
        if(!running && lease.has("id")) app.scope.launch {recover()}
    }
    @Synchronized fun listen(){
        gateway?.close()
        gateway=null
        if(ready && config.optBoolean("api",true)){
            try { gateway=Gateway(inference,config) }
            catch(e:Exception){app.warn("端口无法绑定，请检查监听权限或换一个端口。内置聊天仍可用")}
        }
    }
    private fun onEvent(event:JSONObject){
        when(event.getString("event")){
            "state" -> {
                val next=event.getJSONObject("state")
                val phase=next.getString("phase")
                if(phase=="ready" && !ready && !cancelled){
                    driveToken=null
                    ready=true
                    listen()
                }
                report(next)
                if(phase=="failed" || phase=="complete") stop(next.getString("message"))
            }
            "reauth" -> app.scope.launch {
                try {
                    val expired=driveToken ?: return@launch
                    app.auth.clear(expired)
                    driveToken=app.auth.drive()
                    kernel?.post(obj("action" to "drive","token" to driveToken))
                } catch(e:Exception){stop("Drive 重新授权失败")}
            }
            else -> inference.accept(event)
        }
    }
    private fun scheduleRecovery() {
        val job=OneTimeWorkRequestBuilder<Reconcile>().setInitialDelay(4,TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR,2,TimeUnit.MINUTES).build()
        WorkManager.getInstance(app).enqueueUniqueWork("release",ExistingWorkPolicy.REPLACE,job)
    }
    suspend fun start(mode:String,preset:String,token:String?) {
        if(!lock.tryLock()) throw Notice("已有任务正在运行")
        try {
            if(lease.has("id")) throw Notice("请先释放上次的实例")
            if(mode !in listOf("stage","serve") || !app.catalog.has(preset) || (mode=="serve" && preset!="iq4_xs"))
                throw Notice("无效的模型任务")
            config=app.vault.json("config")
            cancelled=false
            message=""
            started=0
            report(obj("phase" to "checking","message" to "检查算力资格与云盘缓存"))
            val stage=mode=="stage"
            val spec=app.auth.specs().sortedByDescending { it.optString("shape")=="SHAPE_HIGHMEM" }.firstOrNull {
                if(stage) it.optString("variant")=="VARIANT_CPU" && it.optString("shape")=="SHAPE_HIGHMEM"
                else it.optString("variant")=="VARIANT_GPU" && it.optString("accelerator").equals("G4",true)
            } ?: throw Notice(if(stage) "当前账号没有高内存 CPU 资格" else "当前账号没有 G4 资格")
            val task=obj("action" to "start","mode" to mode,"preset" to preset)
            val model=app.catalog.getJSONObject(preset)
            if(token!=null){
                try {
                    val drive=DriveFiles(token)
                    val folder=if(stage) drive.target(preset) else null
                    val cache=drive.index(model,folder)
                    val needed=model.objects("files").filterNot {cache.has(it.getString("name"))}.sumOf {it.getLong("size")}
                    if(stage && needed==0L){report(obj("phase" to "off","message" to "云盘已有完整缓存，没有申请实例"));return}
                    if(stage){
                        val free=drive.quota()
                        if(free>=0 && free<needed) throw Notice("云盘空间不足，没有申请实例")
                    }
                    if(stage || cache.length()>0){
                        task.put("cache",cache).put("folder",folder)
                        driveToken=token
                    }
                } catch(e:Exception){
                    if(stage) throw e
                    app.warn("云盘不可用，本次使用 Hugging Face")
                }
            } else if(stage) throw Notice("预存需要 Drive 授权")
            checkStop()
            val sid="ct-"+uuid()
            val request=uuid()
            started=now()
            val record=obj("id" to sid,"request" to request,"at" to started,"account" to app.auth.profile.getString("sub"))
            app.vault.put("lease",record.toString())
            scheduleRecovery()
            try {
                app.startForegroundService(Intent(app,SessionService::class.java))
                checkStop()
                report(obj("phase" to "creating","message" to "申请 "+if(stage)"高内存 CPU" else "G4"))
                val op=app.auth.colab("/v1beta/runtimes?runtimeId=$sid&requestId=$request","POST",obj("runtimeSpec" to spec))
                record.put("op",op.optString("name"))
                app.vault.put("lease",record.toString())
                var current=op
                val deadline=now()+240000
                while(!current.optBoolean("done")){
                    checkStop()
                    if(now()>deadline) throw Notice("实例申请超时")
                    delay(2500)
                    current=app.auth.colab("/v1/"+op.getString("name"))
                }
                if(current.has("error")) {
                    record.put("rejected",true)
                    app.vault.put("lease",record.toString())
                    throw Notice("Colab 拒绝创建，检查额度和库存 · "+current.getJSONObject("error").optInt("code"))
                }
                record.put("assigned",true)
                app.vault.put("lease",record.toString())
                checkStop()
                runKernel(sid,task)
            } catch(e:Exception) {
                if(message.isBlank()) message=e.safe()
                throw e
            } finally {
                ready=false
                gateway?.close()
                gateway=null
                inference.cancel()
                runCatching {kernel?.post(obj("action" to "stop"))}
                kernel?.stop()
                kernel=null
                release()
            }
        } catch(e:Exception){
            val problem=message.ifBlank { e.safe() }
            if(lease.has("id")) report(obj("phase" to "unconfirmed","message" to "$problem · 释放尚未确认"))
            else if(!state.optString("message").endsWith("已确认无活动实例")) report(obj("phase" to "off","message" to problem))
        } finally {
            driveToken=null
            started=0
            if(!lease.has("id")) app.stopService(Intent(app,SessionService::class.java))
            lock.unlock()
        }
    }
    private suspend fun runKernel(sid:String, task:JSONObject){
        var kernelId:String?=null
        var dispatched=false
        var failures=0
        var downSince=now()
        while(!cancelled){
            try {
                report(obj("phase" to "connecting","message" to if(dispatched)"重连原实例" else "初始化 Jupyter"))
                val info=app.auth.colab("/v1beta/runtimes/$sid").getJSONObject("connectionInfo")
                checkStop()
                val conn=Kernel(app,sid,::onEvent)
                kernel=conn
                conn.connect(info,kernelId){kernelId=it}
                checkStop()
                fun ping()=conn.post(obj("action" to "ping","idle" to config.optInt("idle",30)))
                ping()
                if(!dispatched){
                    conn.post(task.put("token",driveToken))
                    task.remove("token")
                    dispatched=true
                }
                while(!cancelled && !conn.closed.isCompleted && now()<conn.expiry-60000){
                    if(now()-conn.lastAck>42000) throw Notice("心跳超时")
                    if(now()-conn.lastAck<20000) { downSince=now(); failures=0 }
                    ping()
                    withTimeoutOrNull(15000) {conn.closed.await()}
                }
            } catch(e:Exception) {
                if(!dispatched && kernelId!=null) throw e
                if(!cancelled) app.warn("连接失败 · "+e.safe())
            } finally {
                ready=false
                gateway?.close()
                gateway=null
                inference.cancel()
                kernel?.stop()
                kernel=null
            }
            if(!cancelled){
                if(++failures>6 || now()-downSince>125000) throw Notice("无法恢复原实例")
                delay(3000)
            }
        }
    }
    private suspend fun release():Boolean {
        val rec=lease
        val id=rec.optString("id")
        if(id.isBlank()) return true
        if(!id.matches(Regex("ct-[a-f0-9-]{36}")) || rec.optString("account")!=app.auth.profile.optString("sub")) return false
        report(obj("phase" to "stopping","message" to "正在核验实例释放结果"))
        val path="/v1beta/runtimes/$id"
        repeat(3){
            try {
                val confirmed=rec.optBoolean("assigned") || rec.optBoolean("rejected") ||
                    (rec.optString("op").isNotBlank() && app.auth.colab("/v1/"+rec.getString("op")).optBoolean("done"))
                val present=try{app.auth.colab(path);true}catch(e:RemoteError){if(e.code==404)false else throw e}
                if(present) app.auth.colab("$path?allowMissing=true","DELETE")
                if(confirmed || present || (rec.optString("op").isBlank() && now()-rec.getLong("at")>240000)){
                    try { app.auth.colab(path) }
                    catch(e:RemoteError){
                        if(e.code!=404) throw e
                        app.vault.put("lease","")
                        started=0
                        report(obj("phase" to "off","message" to (message.ifBlank{"任务结束"}+" · 已确认无活动实例")))
                        app.stopService(Intent(app,SessionService::class.java))
                        return true
                    }
                }
            } catch(_:Exception) { }
            delay(2000)
        }
        report(obj("phase" to "unconfirmed","message" to "释放未确认，请检查网络与 Google 授权"))
        return false
    }
    suspend fun recover():Boolean {
        if(!lock.tryLock()) return false
        return try{release()}finally{lock.unlock()}
    }
}

class Reconcile(ctx:Context, params:WorkerParameters):CoroutineWorker(ctx,params) {
    override suspend fun doWork()=withContext(Dispatchers.IO){
        val s=(applicationContext as Tavern).session
        if(s.recover()) Result.success() else Result.retry()
    }
}

class SessionService:Service(){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    override fun onCreate(){
        super.onCreate()
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"云端算力",NotificationManager.IMPORTANCE_LOW))
        val back=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,1,Intent(this,SessionService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
        fun notification(msg:String)=Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.icon)
            .setContentTitle("Colab Tavern · 云端算力").setContentText(msg).setOngoing(true).setOnlyAlertOnce(true)
            .setShowWhen(true).setUsesChronometer(true).setWhen(start)
            .setContentIntent(back).addAction(Notification.Action.Builder(null,"停止并释放",stop).build()).build()
        startForeground(8,notification("正在申请实例"))
        scope.launch {
            while(isActive){
                delay(3000)
                val s=(application as Tavern).session.snapshot()
                val left=s.optInt("idleLeft",-1)
                manager.notify(8,notification(s.optString("message") + if(left>=0)" · 空闲剩余 ${left/60} 分" else ""))
            }
        }
    }
    private val start=now()
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent?.action==STOP) (application as Tavern).session.stop()
        return START_NOT_STICKY
    }
    override fun onDestroy(){scope.cancel();super.onDestroy()}
    override fun onBind(i:Intent?)=null
}
