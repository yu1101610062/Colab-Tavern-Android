package io.github.colabtavern.android

import android.accounts.Account
import android.content.Intent
import com.google.android.gms.auth.api.identity.*
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.*
import java.util.concurrent.TimeUnit

private const val PREFIX = "https://www.googleapis.com/auth/"
private const val FILE_SCOPE = PREFIX+"drive.file"
private val colabScopes = listOf(PREFIX+"colaboratory", "openid", PREFIX+"userinfo.email")

class GoogleAuth(private val app:Tavern) {
    private val client by lazy { Identity.getAuthorizationClient(app) }
    private val gate=Mutex()
    @Volatile var pending:CompletableDeferred<AuthorizationResult>? = null
    val profile get() = app.vault.json("identity")
    fun result(data:Intent?) {
        val waiting=pending ?: return
        if(data==null) waiting.completeExceptionally(Notice("已取消授权"))
        else try { waiting.complete(client.getAuthorizationResultFromIntent(data)) }
        catch(e:Exception){waiting.completeExceptionally(e)}
    }

    private suspend fun authorize(scopes:List<String>, activity:MainActivity?=null, pick:Boolean=false,
                                  select:Boolean=false):AuthorizationResult = gate.withLock {
        val request=AuthorizationRequest.builder().setRequestedScopes(scopes.map(::Scope))
            .setOptOutIncludingGrantedScopes(true)
        val email=profile.optString("email")
        if(select) request.setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
        else if(email.isNotBlank()) request.setAccount(Account(email,"com.google"))
        if(pick) request.setPrompt(AuthorizationRequest.Prompt.CONSENT)
            .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER,"true")
            .addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_MULTIPLE,"true")
        var response=Tasks.await(client.authorize(request.build()),35,TimeUnit.SECONDS)
        if(response.hasResolution()){
            if(activity==null) throw Notice("请在前台重新连接 Google 账号")
            val done=CompletableDeferred<AuthorizationResult>()
            pending=done
            try {
                val intent=response.pendingIntent ?: throw Notice("Google 授权请求失败")
                withContext(Dispatchers.Main) { activity.authorize(intent) }
                response=withTimeout(300000) { done.await() }
            } finally {pending=null}
        }
        if(response.accessToken.isNullOrBlank()) throw Notice("Google 未返回授权")
        val approved=response.grantedScopes.toSet()
        if(scopes.contains(FILE_SCOPE)){
            if(approved != setOf(FILE_SCOPE)) throw Notice("未获得独立的 Drive 文件权限")
        } else if(!approved.contains(colabScopes.first())) throw Notice("缺少 Colab 管理授权")
        response
    }
    suspend fun login(activity:MainActivity) {
        val active=app.vault.get("lease").isNotEmpty()
        val result=authorize(colabScopes,activity,select=!active)
        val u=api("https://www.googleapis.com/oauth2/v3/userinfo",token=result.accessToken!!)
        val sub=u.getString("sub")
        if(active && sub!=profile.optString("sub")) throw Notice("请先用原账号释放已有实例")
        app.vault.put("identity",obj("sub" to sub,"email" to u.getString("email")).toString())
    }
    suspend fun revoke() {
        if(app.vault.get("lease").isNotEmpty()) throw Notice("请先释放实例")
        val req=RevokeAccessRequest.builder().setAccount(Account(profile.getString("email"),"com.google"))
            .setScopes((colabScopes+FILE_SCOPE).map(::Scope)).build()
        Tasks.await(client.revokeAccess(req),35,TimeUnit.SECONDS)
        app.vault.put("identity","")
    }
    suspend fun drive(activity:MainActivity?=null,pick:Boolean=false):String {
        requireAccount()
        return authorize(listOf(FILE_SCOPE),activity,pick).accessToken!!
    }
    private fun requireAccount(){
        if(profile.optString("email").isEmpty()) throw Notice("请先连接 Google 账号")
    }
    suspend fun clear(token:String) {
        Tasks.await(client.clearToken(ClearTokenRequest.builder().setToken(token).build()),20,TimeUnit.SECONDS)
    }
    suspend fun colab(path:String,method:String="GET",body:JSONObject?=null):JSONObject {
        requireAccount()
        require(path.startsWith("/v1") && !path.contains(".."))
        repeat(2){ i ->
            val token=authorize(colabScopes).accessToken!!
            try { return api(COLAB+path,method,token,body) }
            catch(e:RemoteError){ if(e.code!=401 || i==1) throw e; clear(token) }
        }
        throw Notice("请重新授权")
    }
    suspend fun specs()=colab("/v1beta/runtimespecs").objects("runtimeSpecs")
        .filter { it.optBoolean("eligible") }.map { it.getJSONObject("key") }
}

class DriveFiles(val token:String) {
    private fun list(query:String):List<JSONObject> {
        val result=mutableListOf<JSONObject>()
        var next=""
        do {
            val u="$DRIVE/files".toHttpUrl().newBuilder()
                .addQueryParameter("q","trashed=false and ($query)")
                .addQueryParameter("fields","nextPageToken,files(id,name,size,sha256Checksum,parents,appProperties)")
                .addQueryParameter("pageSize","1000")
            if(next.isNotEmpty()) u.addQueryParameter("pageToken",next)
            val page=api(u.build().toString(),token=token)
            result.addAll(page.objects("files"))
            next=page.optString("nextPageToken")
        }while(next.isNotEmpty())
        return result
    }
    fun index(model:JSONObject, folder:String?=null):JSONObject {
        val files=model.objects("files")
        val pending=files.associateBy { it.getString("name") }
        val available=if(folder!=null) list("'$folder' in parents")
            else list("mimeType!='application/vnd.google-apps.folder'")
        val cache=JSONObject()
        for(f in available){
            val name=f.optString("name")
            val spec=pending[name] ?: continue
            if(f.optLong("size")!=spec.getLong("size")) continue
            val hash=spec.getString("digest")
            if(!hash.startsWith("git:") && f.optString("sha256Checksum")!=hash) continue
            if(hash.startsWith("git:") && f.optJSONObject("appProperties")?.optString("source")!=hash) continue
            cache.put(name,f.getString("id"))
        }
        return cache
    }
    fun quota():Long{
        val q=api("$DRIVE/about?fields=storageQuota",token=token).getJSONObject("storageQuota")
        return if(!q.has("limit")) -1 else q.getLong("limit")-q.optLong("usage")
    }
    fun target(preset:String):String {
        var parent="root"
        for(name in listOf("colab_models","glm-steam-320b-a18b-v2",preset)){
            val existing=list("mimeType='application/vnd.google-apps.folder' and name='$name' and '$parent' in parents")
            if(existing.size>1) throw Notice("云盘存在多个同名目录 $name，请先整理")
            parent=existing.firstOrNull()?.getString("id") ?: api("$DRIVE/files","POST",token,
                obj("name" to name,"parents" to JSONArray().put(parent),"mimeType" to "application/vnd.google-apps.folder")).getString("id")
        }
        return parent
    }
}
