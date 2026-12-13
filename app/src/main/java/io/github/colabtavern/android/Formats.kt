package io.github.colabtavern.android

import java.io.*
import java.util.Base64
import java.util.zip.ZipInputStream
import org.json.*
import org.yaml.snakeyaml.*
import org.yaml.snakeyaml.constructor.SafeConstructor

object Formats {
    private const val MAX=12*1024*1024
    private fun readBounded(input:InputStream,limit:Int=MAX):ByteArray{
        val buf=ByteArray(32768)
        val output=ByteArrayOutputStream()
        while(true){
            val n=input.read(buf)
            if(n<0)break
            if(output.size()+n>limit)throw Notice("文件超出导入上限")
            output.write(buf,0,n)
        }
        return output.toByteArray()
    }
    fun read(name:String,input:InputStream):String {
        val ext=name.substringAfterLast('.').lowercase()
        val stream=input.buffered()
        stream.mark(16)
        val head=ByteArray(8)
        stream.read(head)
        stream.reset()
        if(head[0].toInt()==-119 && String(head,1,3)=="PNG")return png(readBounded(stream,32*1024*1024))
        if(String(head,0,2)=="PK" || ext in listOf("charx","byaf","zip")){
            ZipInputStream(stream).use {zip->
                val items=JSONArray()
                var card:JSONObject?=null
                var remaining=MAX
                var unpacked=64*1024*1024
                var entries=0
                while(true){
                    val entry=zip.nextEntry ?: break
                    if(++entries>400)throw Notice("压缩包内容过多")
                    if(entry.isDirectory)continue
                    val file=entry.name.substringAfterLast('/').lowercase()
                    val data=readBounded(zip,unpacked)
                    unpacked-=data.size
                    if(!file.endsWith(".json"))continue
                    remaining-=data.size
                    if(remaining<0)throw Notice("卡片文本超过 12 MiB")
                    val part=runCatching {JSONObject(String(data,Charsets.UTF_8).removePrefix("\uFEFF"))}.getOrNull() ?: continue
                    if(file=="card.json")card=part else items.put(part)
                }
                if(card!=null)return card.toString()
                if(items.length()==0)throw Notice("未找到可解析的卡片 JSON")
                return items.toString()
            }
        }
        val data=String(readBounded(stream),Charsets.UTF_8).removePrefix("\uFEFF")
        if(ext=="yml" || ext=="yaml"){
            val limits=LoaderOptions().apply{maxAliasesForCollections=0;nestingDepthLimit=40;codePointLimit=MAX}
            val parsed=Yaml(SafeConstructor(limits)).load<Any>(data)
            if(parsed !is Map<*,*> && parsed !is List<*>)throw Notice("无法识别 YAML")
            return JSONObject.wrap(parsed)?.toString() ?: throw Notice("YAML 内容无效")
        }
        return data
    }

    fun png(bytes:ByteArray):String {
        val input=DataInputStream(ByteArrayInputStream(bytes))
        input.readLong()
        var fallback:String?=null
        while(input.available()>=12){
            val size=input.readInt()
            val type=input.readInt()
            if(size<0 || size>input.available()-4)throw Notice("PNG 数据损坏")
            if(type==0x74455874 && size<MAX){
                val chunk=ByteArray(size)
                input.readFully(chunk)
                val zero=chunk.indexOf(0)
                if(zero in 1..32){
                    val key=String(chunk,0,zero).lowercase()
                    if(key=="ccv3" || key=="chara"){
                        val value=runCatching{JSONObject(String(Base64.getMimeDecoder().decode(
                            chunk.copyOfRange(zero+1,size)),Charsets.UTF_8)).toString()}.getOrNull()
                        if(value!=null){if(key=="ccv3")return value else fallback=value}
                    }
                }
            }else input.skipBytes(size)
            input.readInt()
            if(type==0x49454E44)break
        }
        return fallback ?: throw Notice("PNG 未包含可识别的角色卡")
    }
}
