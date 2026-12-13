package io.github.colabtavern.android

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties as KP
import android.util.AtomicFile
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

const val MODEL = "TheDrummer/GLM-Steam-320B-A18B-v2"
const val COLAB = "https://colaboratory.googleapis.com"
const val DRIVE = "https://www.googleapis.com/drive/v3"
val HTTP = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(40,TimeUnit.SECONDS).followRedirects(false).retryOnConnectionFailure(false).build()

fun obj(vararg p:Pair<String,Any?>) = JSONObject().apply { p.forEach { put(it.first,it.second) } }
fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
fun JSONObject.objects(key:String) = optJSONArray(key)?.objects().orEmpty()
class RemoteError(val code:Int, reason:String): Exception("HTTP $code · $reason")
class Notice(msg:String):Exception(msg)
fun Throwable.safe() = when(this) {
    is RemoteError, is Notice -> message.orEmpty()
    is com.google.android.gms.common.api.ApiException -> "Google 授权失败 ($statusCode)，请核对签名、项目和账号"
    is java.io.IOException -> "网络或文件操作失败 · "+javaClass.simpleName
    else -> "操作失败 · "+javaClass.simpleName
}

fun api(url:String, method:String="GET", token:String?=null, body:JSONObject?=null,
        proxy:String?=null):JSONObject {
    val payload = if(method=="POST" || method=="PUT")
        (body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()) else null
    val req = Request.Builder().url(url).method(method,payload)
    if (token!=null) req.header("Authorization", "Bearer $token")
    if (proxy!=null) req.header("X-Colab-Runtime-Proxy-Token",proxy)
    HTTP.newCall(req.build()).execute().use {
        val data = it.body?.string().orEmpty().trim().removePrefix(")]}'").trim()
        if (!it.isSuccessful) {
            val reason = runCatching { JSONObject(data).getJSONObject("error").getString("status") }
                .getOrDefault("请求未成功").take(48)
            throw RemoteError(it.code, reason)
        }
        return if(data.isBlank()) JSONObject() else JSONObject(data)
    }
}

// File names are component constants. One atomic, authenticated record per library or conversation.
class Vault(val ctx:Context) {
    private val key by lazy {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getKey("ct-v1", null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("ct-v1",KP.PURPOSE_ENCRYPT or KP.PURPOSE_DECRYPT)
                .setBlockModes(KP.BLOCK_MODE_GCM).setEncryptionPaddings(KP.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    private fun record(name:String):AtomicFile {
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,100}")))
        return AtomicFile(File(ctx.noBackupFilesDir, "record-$name"))
    }
    @Synchronized fun get(name:String):String {
        val record=record(name)
        if (!record.baseFile.exists()) return ""
        val bytes=record.readFully()
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes,0,12))
        cipher.updateAAD(name.toByteArray())
        return cipher.doFinal(bytes,12,bytes.size-12).toString(Charsets.UTF_8)
    }
    fun json(name:String) = JSONObject(get(name).ifBlank { "{}" })
    @Synchronized fun put(name:String, text:String) {
        val record=record(name)
        if (text.isEmpty()) { record.delete(); return }
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key)
        cipher.updateAAD(name.toByteArray())
        val data=cipher.doFinal(text.toByteArray())
        val stream=record.startWrite()
        try {
            stream.write(cipher.iv)
            stream.write(data)
            record.finishWrite(stream)
        } catch(t:Throwable) { record.failWrite(stream); throw t }
    }
    @Synchronized fun erase() {
        ctx.noBackupFilesDir.listFiles()?.filter { it.name.startsWith("record-") }?.forEach { it.delete() }
    }
}

class Tavern: Application() {
    val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    val vault by lazy { Vault(this) }
    val auth by lazy { GoogleAuth(this) }
    val catalog by lazy { JSONObject(assets.open("runtime/catalog.json").bufferedReader().use { it.readText() }) }
    val session by lazy { Session(this) }
    @Volatile var notifyUi: ((String,String)->Unit)? = null
    fun emit(type:String, data:JSONObject) { notifyUi?.invoke(type,data.toString()) }
    fun warn(msg:String) = emit("warning",obj("text" to msg))
    override fun onCreate() {
        super.onCreate()
        if (getProcessName().endsWith(":cards")) android.webkit.WebView.setDataDirectorySuffix("cards")
    }
}
