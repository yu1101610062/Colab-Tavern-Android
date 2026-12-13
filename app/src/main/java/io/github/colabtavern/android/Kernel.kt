package io.github.colabtavern.android

import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

fun uuid()=UUID.randomUUID().toString()

// A dedicated Jupyter kernel per assignment. Never submit credentials in execute_request.
class Kernel(private val app:Tavern, val id:String, private val onEvent:(JSONObject)->Unit) : WebSocketListener() {
    private val client=HTTP.newBuilder().pingInterval(15,TimeUnit.SECONDS).readTimeout(0,TimeUnit.SECONDS).build()
    private val session=uuid()
    private val comm=uuid()
    private var socket:WebSocket?=null
    private val opened=CompletableDeferred<Unit>()
    private val ready=CompletableDeferred<Unit>()
    val closed=CompletableDeferred<Unit>()
    private var boot=""
    @Volatile var lastAck=System.currentTimeMillis()
    var expiry=0L
    private var attached=false
    private fun send(kind:String,content:JSONObject):String {
        val mid=uuid()
        val msg=obj("channel" to "shell","header" to obj("msg_id" to mid,"msg_type" to kind,
            "session" to session,"username" to "tavern","version" to "5.3",
            "date" to java.time.Instant.now().toString()),
            "parent_header" to JSONObject(),"metadata" to JSONObject(),"content" to content)
        if(socket?.send(msg.toString())!=true) throw Notice("云端通道不可用")
        return mid
    }
    private fun attach(){
        send("comm_open",obj("comm_id" to comm,"target_name" to "colab_tavern","data" to JSONObject()))
    }
    fun post(cmd:JSONObject) {
        send("comm_msg",obj("comm_id" to comm,"data" to cmd))
    }
    private fun bootCode():String {
        require(id.matches(Regex("ct-[a-f0-9-]+")))
        val py=app.assets.open("runtime/agent.py").bufferedReader().use{it.readText()}
        val src=py+"\n_tavern_agent = Agent(json.loads("+JSONObject.quote(app.catalog.toString())+"), '$id', get_ipython())\n"
        val buf=ByteArrayOutputStream()
        GZIPOutputStream(buf).use { it.write(src.toByteArray()) }
        val encoded=Base64.encodeToString(buf.toByteArray(),Base64.NO_WRAP)
        return "import gzip,base64\nif '_tavern_agent' not in globals():\n    exec(gzip.decompress(base64.b64decode('$encoded')))"
    }
    suspend fun connect(info:JSONObject, existing:String?, created:(String)->Unit){
        val url=info.getString("url").trimEnd('/')
        require(url.startsWith("https://"))
        val token=info.getString("token")
        expiry=runCatching { java.time.Instant.parse(info.getString("expireTime")).toEpochMilli() }
            .getOrDefault(System.currentTimeMillis()+3000000)
        val endpoint="$url/api/kernels"
        val kernel=existing ?: api(endpoint,"POST",body=obj("name" to "python3"),proxy=token).getString("id").also(created)
        val request=Request.Builder().url("$endpoint/$kernel/channels?session_id=$session")
            .header("X-Colab-Runtime-Proxy-Token",token).build()
        socket=client.newWebSocket(request,this)
        withTimeout(60000){
            opened.await()
            if(existing==null){
                boot=send("execute_request",obj("code" to bootCode(),"silent" to true,"store_history" to false,
                    "user_expressions" to JSONObject(),"allow_stdin" to false,"stop_on_error" to true))
            } else attach()
            ready.await()
        }
    }
    override fun onOpen(webSocket:WebSocket,response:Response){opened.complete(Unit)}
    override fun onMessage(webSocket:WebSocket,text:String) {
        try {
            val m=JSONObject(text)
            val kind=m.getJSONObject("header").getString("msg_type")
            val c=m.getJSONObject("content")
            if(kind=="execute_reply" && m.optJSONObject("parent_header")?.optString("msg_id")==boot){
                if(c.optString("status")!="ok") throw Notice("云端初始化失败 · "+c.optString("ename").take(40))
                attach()
            }
            if(c.optString("comm_id")!=comm) return
            if(kind=="comm_close") throw Notice("云端控制通道已关闭")
            if(kind=="comm_msg"){
                val data=c.getJSONObject("data")
                if(data.optString("event")=="pong") lastAck=System.currentTimeMillis()
                if(!attached) {attached=true; ready.complete(Unit)}
                onEvent(data)
            }
        } catch(e:Exception){ disconnect(e); webSocket.cancel() }
    }
    override fun onClosing(webSocket:WebSocket,code:Int,reason:String){webSocket.close(code,null);disconnect()}
    override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?)=disconnect()
    fun stop(){socket?.cancel();disconnect()}
    private fun disconnect(e:Exception=Notice("云端连接中断")){
        opened.completeExceptionally(e)
        ready.completeExceptionally(e)
        closed.complete(Unit)
    }
}

// Never retry generation implicitly, including after a network switch.
class Inference(private val link:()->Kernel?):Engine {
    override suspend fun complete(body:JSONObject,completion:Boolean,sink:(JSONObject)->Unit) = run(body,completion,sink=sink)
    class Job(val id:String,val events:Channel<JSONObject>)
    @Volatile private var active:Job?=null
    @Synchronized fun accept(event:JSONObject) {
        val current=active ?: return
        if(event.optString("id")!=current.id) return
        if(current.events.trySend(event).isFailure) cancel(current.id)
    }
    @Synchronized fun cancel(id:String?=null){
        val current=active ?: return
        if(id!=null && id!=current.id) return
        current.events.close(Notice("生成已中止"))
        runCatching {link()?.post(obj("action" to "cancel","id" to current.id))}
        active=null
    }
    suspend fun run(body:JSONObject,completion:Boolean=false, id:String=uuid(), sink:(JSONObject)->Unit) {
        val job=Job(id,Channel(1024))
        val k=link() ?: throw Notice("请先在控制台手动启动模型")
        synchronized(this){ if(active!=null) throw Notice("单路模型正在生成"); active=job }
        try {
            k.post(obj("action" to "generate","body" to body,"id" to job.id,"completion" to completion))
            while(true){
                val event=withTimeout(330000){job.events.receive()}
                when(event.optString("event")){
                    "done" -> return
                    "chunk" -> sink(event.getJSONObject("value"))
                    "error" -> throw Notice(event.optString("message"))
                }
            }
        } finally { cancel(job.id) }
    }
}
