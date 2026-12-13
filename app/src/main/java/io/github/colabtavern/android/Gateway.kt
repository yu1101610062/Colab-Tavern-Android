package io.github.colabtavern.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.concurrent.*

// Strict one-request HTTP/1.1, bounded input. Never exposes the Jupyter or control API.
fun interface Engine {
    suspend fun complete(body:JSONObject,completion:Boolean,sink:(JSONObject)->Unit)
}

class Gateway(private val engine:Engine, config:JSONObject):Closeable {
    private val key=config.optString("key")
    private val pool=ThreadPoolExecutor(1,8,20,TimeUnit.SECONDS,SynchronousQueue())
    private val clients=ConcurrentHashMap.newKeySet<Socket>()
    private val server=ServerSocket().apply {
        reuseAddress=true
        bind(InetSocketAddress(if(config.optBoolean("lan")) "0.0.0.0" else "127.0.0.1",config.optInt("port",8081)),12)
    }
    val port get()=server.localPort
    init {
        Thread({
            while(!server.isClosed){
                val s=try {server.accept()}catch(_:IOException){break}
                clients.add(s)
                try{pool.execute{
                    try{s.use{handle(it)}} catch(_:Exception){} finally {clients.remove(s)}
                }}catch(_:RejectedExecutionException){clients.remove(s);s.close()}
            }
        },"tavern-http").apply {isDaemon=true;start()}
    }
    override fun close(){
        server.close()
        clients.forEach{runCatching{it.close()}}
        pool.shutdownNow()
    }
    private fun handle(s:Socket){
        s.soTimeout=10000
        val input=s.getInputStream().buffered()
        val output=s.getOutputStream().buffered()
        var sent=false
        fun write(text:String){output.write(text.toByteArray());output.flush()}
        fun respond(code:Int,body:String) {
            if(sent)return
            sent=true
            val type=if(code==200)"OK" else "Error"
            write("HTTP/1.1 $code $type\r\nContent-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body")
        }
        fun error(code:Int, msg:String)=respond(code,obj("error" to obj("message" to msg,"code" to code)).toString())
        var remaining=16384
        fun line():String {
            val v=StringBuilder()
            while(--remaining>0){
                val ch=input.read()
                if(ch<0)throw EOFException()
                if(ch==10)return v.toString().trimEnd('\r')
                v.append(ch.toChar())
            }
            throw IOException()
        }
        try {
            val req=line().split(" ")
            if(req.size!=3)return error(400,"请求格式错误")
            val headers=mutableMapOf<String,String>()
            while(true){
                val h=line()
                if(h.isEmpty())break
                val name=h.substringBefore(":").lowercase()
                if(name in headers || !h.contains(':'))return error(400,"请求头无效")
                headers[name]=h.substringAfter(':').trim()
            }
            if(key.isNotBlank() && !MessageDigest.isEqual(headers["authorization"].orEmpty().toByteArray(), "Bearer $key".toByteArray()))
                return error(401,"需要有效的 API Key")
            val path=req[1].substringBefore('?')
            if(req[0]=="GET" && path=="/health")return respond(200,"""{"status":"ok"}""")
            if(req[0]=="GET" && path=="/v1/models")return respond(200,
                """{"object":"list","data":[{"id":"$MODEL","object":"model","owned_by":"local","created":0}]}""")
            if(req[0]!="POST" || path !in listOf("/v1/chat/completions","/v1/completions"))
                return error(404,"接口不存在")
            if("transfer-encoding" in headers || headers["content-type"]?.substringBefore(';')?.trim()!="application/json")
                return error(415,"仅接受 application/json 和 Content-Length")
            val len=headers["content-length"]?.toIntOrNull() ?: 0
            if(len !in 2..4*1024*1024)return error(413,"请求超过限制或缺少长度")
            val buf=ByteArray(len)
            DataInputStream(input).readFully(buf)
            val src=JSONObject(String(buf,Charsets.UTF_8))
            val data=JSONObject()
            val fields=listOf("messages","prompt","stream","stream_options","temperature","top_p","min_p","top_k",
                "max_tokens","max_completion_tokens","frequency_penalty","presence_penalty","repeat_penalty","seed","stop",
                "reasoning_effort","response_format","tools","tool_choice")
            fields.filter{src.has(it)}.forEach{data.put(it,src.get(it))}
            if(data.toString().contains("\"image_url\""))return error(400,"仅支持文本")
            val stream=data.optBoolean("stream")
            runBlocking {
                engine.complete(data,path=="/v1/completions"){ piece ->
                    if(stream){
                        if(!sent){
                            sent=true
                            write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                        }
                        write("data: $piece\n\n")
                    } else respond(200,piece.toString())
                }
            }
            if(stream && sent) write("data: [DONE]\n\n")
            if(!sent)error(502,"空响应")
        }catch(e:Notice){error(503,e.safe())}catch(_:Exception){error(400,"请求失败")}
    }
}
