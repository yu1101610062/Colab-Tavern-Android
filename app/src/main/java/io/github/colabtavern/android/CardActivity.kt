package io.github.colabtavern.android

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.webkit.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

import org.json.*

/** Untrusted cards get a separate renderer, no host bridge, no local file or network access. */
class CardActivity:ComponentActivity() {
    private lateinit var web:WebView
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        val data=(application as Tavern).vault.json("panel")
        val scripts=data.optBoolean("scripts")
        val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        ViewCompat.setOnApplyWindowInsetsListener(root){v,i->
            val inset=i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(inset.left,inset.top,inset.right,inset.bottom)
            i
        }
        val controls=LinearLayout(this)
        controls.addView(Button(this).apply{text="关闭";setOnClickListener{finish()}})
        if(scripts)controls.addView(Button(this).apply{
            text="应用本次变量"
            setOnClickListener{
                web.evaluateJavascript("window.__vars"){raw->
                    val result=if(raw.length<=200000)runCatching{JSONObject(raw)}.getOrNull() else null
                    if(result==null)Toast.makeText(this@CardActivity,"变量无效或超过上限",Toast.LENGTH_SHORT).show()
                    else {
                        val value=obj("id" to data.getString("id"),"vars" to result)
                        setResult(RESULT_OK,Intent().putExtra("result",value.toString()))
                        finish()
                    }
                }
            }
        })
        root.addView(controls)
        web=WebView(this)
        root.addView(web,LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        web.settings.apply{
            allowFileAccess=false
            allowContentAccess=false
            blockNetworkLoads=true
            javaScriptEnabled=scripts
            domStorageEnabled=false
            javaScriptCanOpenWindowsAutomatically=false
            cacheMode=WebSettings.LOAD_NO_CACHE
        }
        web.webViewClient=object:WebViewClient(){
            override fun shouldOverrideUrlLoading(view:WebView,r:WebResourceRequest)=true
            override fun shouldInterceptRequest(view:WebView,r:WebResourceRequest)=
                WebResourceResponse("text/plain","utf-8",403,"Blocked",emptyMap(),null)
        }
        CookieManager.getInstance().setAcceptCookie(false)
        val script=if(scripts)"'unsafe-inline'" else "'none'"
        val csp="default-src 'none'; img-src data:; style-src 'unsafe-inline'; script-src $script; form-action 'none'; base-uri 'none'; frame-src 'none'; connect-src 'none'"
        val intro="""<!doctype html><meta charset=utf-8><meta http-equiv="Content-Security-Policy" content="$csp"><meta name=viewport content="width=device-width,initial-scale=1">"""
        val shim=if(scripts)assets.open("runtime/panel.js").bufferedReader().use{it.readText()} else ""
        val html=data.remove("html") as? String ?: ""
        val payload=JSONObject.quote(data.toString()).replace("<","\\u003c")
        web.loadDataWithBaseURL(null,intro+"<script>window.__context = JSON.parse($payload);\n$shim</script>"+html,"text/html","utf-8",null)
    }
    override fun onDestroy(){
        web.stopLoading()
        web.destroy()
        super.onDestroy()
    }
}
