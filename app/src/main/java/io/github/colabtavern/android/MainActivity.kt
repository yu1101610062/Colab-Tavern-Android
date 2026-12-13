package io.github.colabtavern.android

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.*
import android.widget.Toast
import androidx.activity.*
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.lifecycle.lifecycleScope
import com.longbridge.nsh.NshView
import kotlinx.coroutines.*
import org.json.*
import java.util.concurrent.TimeUnit

class MainActivity:ComponentActivity() {
    private val app get()=application as Tavern
    private lateinit var view:NshView
    private val session get()=app.session
    private val signIn=registerForActivityResult(StartIntentSenderForResult()){ app.auth.result(it.data) }
    fun authorize(p:PendingIntent){signIn.launch(IntentSenderRequest.Builder(p).build())}
    private val permissions=registerForActivityResult(RequestMultiplePermissions()){results->
        if(results.containsValue(false)) app.warn("系统权限未完全授予，通知或局域网可能不可用")
    }
    private val incoming=registerForActivityResult(OpenMultipleDocuments()){uris ->
        lifecycleScope.launch(Dispatchers.IO) {
            for(uri in uris){
                try{
                    val name=contentResolver.query(uri,arrayOf("_display_name"),null,null,null)?.use{
                        if(it.moveToFirst()) it.getString(0) else null
                    } ?: "import"
                    val data=contentResolver.openInputStream(uri)?.use {Formats.read(name,it)} ?: throw Notice("无法打开文件")
                    app.emit("import",obj("name" to name,"text" to data))
                }catch(e:Exception){app.warn("导入失败 · "+e.safe())}
            }
        }
    }
    private var exportText:String?=null
    private val outgoing=registerForActivityResult(CreateDocument("application/octet-stream")){uri->
        val data=exportText
        exportText=null
        if(uri!=null && data!=null) lifecycleScope.launch(Dispatchers.IO){
            try{
                (contentResolver.openOutputStream(uri,"wt") ?: throw Notice("无法创建文件")).bufferedWriter().use{ it.write(data) }
                app.warn("已导出明文文件，请妥善保管")
            }catch(e:Exception){app.warn(e.safe())}
        }
    }
    private val panel=registerForActivityResult(StartActivityForResult()){
        if(it.resultCode==RESULT_OK) it.data?.getStringExtra("result")?.let{v->app.emit("variables",JSONObject(v))}
        app.vault.put("panel","")
    }
    private val deliver:(String,String)->Unit={name,data->runOnUiThread{if(!isDestroyed)view.send(name,data)}}

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        view=NshView(this)
        setContentView(view)
        view.setErrorListener { if(BuildConfig.DEBUG) android.util.Log.e("Tavern",it.take(240)) }
        app.notifyUi=deliver
        view.handle("tavern"){arg, reply->
            lifecycleScope.launch {
                try{
                    val data=withContext(Dispatchers.IO){ dispatch(JSONObject(arg as String)).toString() }
                    reply.resolve(data)
                }catch(e:Exception){if(!isDestroyed)reply.reject(e.safe())}
            }
        }
        if(!view.loadAssetBundle("nsh")) Toast.makeText(this,"NSH 界面加载失败",Toast.LENGTH_LONG).show()
        onBackPressedDispatcher.addCallback(this){
            if(!view.handleBack()) view.send("back","{}")
        }
        if(!session.running && app.vault.get("lease").isNotEmpty()) app.scope.launch {session.recover()}
    }
    override fun onDestroy(){
        if(app.notifyUi===deliver) app.notifyUi=null
        view.destroy()
        super.onDestroy()
    }
    private fun overview()=obj("profile" to app.auth.profile,"state" to session.snapshot(),
        "config" to app.vault.json("config"),"catalog" to app.catalog,"doze" to app.vault.get("doze"))
    private suspend fun dispatch(r:JSONObject):JSONObject {
        when(r.getString("op")){
            "background" -> withContext(Dispatchers.Main){moveTaskToBack(true)}
            "init" -> return overview()
            "read" -> return obj("text" to app.vault.get("ui_"+r.getString("name")))
            "write" -> app.vault.put("ui_"+r.getString("name"),r.getString("text"))
            "login","logout" -> {
                if(session.running) throw Notice("请先停止任务")
                if(r.getString("op")=="login")app.auth.login(this) else app.auth.revoke()
                return overview()
            }
            "specs" -> return obj("items" to JSONArray(app.auth.specs()))
            "drive" -> {
                val drive=DriveFiles(app.auth.drive(this,r.optBoolean("pick")))
                val cache=drive.index(app.catalog.getJSONObject(r.getString("preset")))
                return obj("count" to cache.length(),"free" to drive.quota())
            }
            "start" -> {
                if(session.running || app.vault.get("lease").isNotEmpty()) throw Notice("请先释放上一次任务")
                val mode=r.getString("mode")
                val preset=r.getString("preset")
                val token=if(mode=="stage" || r.optBoolean("drive")) app.auth.drive(this) else null
                if(Build.VERSION.SDK_INT>=33) withContext(Dispatchers.Main){
                    permissions.launch(arrayOf("android.permission.POST_NOTIFICATIONS"))
                }
                app.scope.launch {try{session.start(mode,preset,token)}catch(e:Exception){app.warn(e.safe())}}
            }
            "stop" -> session.stop()
            "recover" -> session.recover()
            "config" -> {
                val c=r.getJSONObject("value")
                if(c.optInt("idle",-1) !in 0..1440 || c.optInt("port") !in 1024..65535 ||
                    !c.optString("key").matches(Regex("[!-~]{0,160}"))) throw Notice("检查空闲时间、端口和密钥（英文可见字符）")
                if(c.optBoolean("lan") && c.optBoolean("api") && Build.VERSION.SDK_INT>=37) withContext(Dispatchers.Main){
                    permissions.launch(arrayOf("android.permission.ACCESS_LOCAL_NETWORK"))
                }
                app.vault.put("config",c.toString())
                session.config=c
                session.listen()
                return overview()
            }
            "doze" -> {
                doze(r.getBoolean("enable"))
                return overview()
            }
            "generate" -> {
                val id=r.getString("id")
                session.inference.run(r.getJSONObject("body").put("stream",true),id=id){
                    app.emit("chunk",it.put("requestId",id))
                }
            }
            "cancel" -> session.inference.cancel(r.getString("id"))
            "open" -> withContext(Dispatchers.Main){incoming.launch(arrayOf("*/*"))}
            "export" -> withContext(Dispatchers.Main){
                exportText=r.getString("text")
                outgoing.launch(r.getString("name"))
            }
            "card" -> {
                val payload=r.getJSONObject("data").toString()
                if(payload.length>2000000)throw Notice("交互卡片超过大小上限")
                app.vault.put("panel",payload)
                withContext(Dispatchers.Main){panel.launch(Intent(this@MainActivity,CardActivity::class.java))}
            }
            "help" -> withContext(Dispatchers.Main){
                val url=if(r.optBoolean("balance")) "https://colab.research.google.com/" else
                    "https://github.com/yu1101610062/Colab-Tavern-Android/blob/main/docs/SETUP.md"
                startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))
            }
            "clear" -> {
                if(session.running || app.vault.get("lease").isNotEmpty()) throw Notice("请先释放实例")
                if(app.vault.get("doze")=="added") doze(false)
                app.vault.erase()
                withContext(Dispatchers.Main){recreate()}
            }
            else -> throw Notice("未知操作")
        }
        return JSONObject()
    }
    @Synchronized private fun doze(enable:Boolean){
        val managed=app.vault.get("doze")=="added"
        if(!enable && !managed)return
        if(enable && getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)){
            if(!managed) throw Notice("系统已豁免本应用，无需修改")
            return
        }
        val sign=if(enable)"+" else "-"
        val p=ProcessBuilder("su","-c","cmd deviceidle whitelist $sign$packageName").start()
        if(!p.waitFor(25,TimeUnit.SECONDS)){p.destroyForcibly();throw Notice("等待 root 超时")}
        if(p.exitValue()!=0)throw Notice("系统没有授予 root 或修改失败")
        app.vault.put("doze",if(enable)"added" else "")
    }
}
