package io.github.colabtavern.android

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.*
import java.net.Socket
import java.util.Base64
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

class LocalTest {
    private fun get(g:Gateway,path:String,body:String="",key:String=""):String {
        return Socket("127.0.0.1",g.port).use{s->
            s.soTimeout=4000
            val query=if(body=="")"GET" else "POST"
            val head="$query $path HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $key\r\n"+
                "Content-Length: ${body.toByteArray().size}\r\nContent-Type: application/json\r\n\r\n"
            s.getOutputStream().write((head+body).toByteArray())
            s.getInputStream().bufferedReader().readText()
        }
    }

    @Test fun gatewayRoutesAndSse(){
        val fake=Engine{request,completion,emit->
            assertFalse(request.has("token"))
            emit(obj("model" to MODEL,"mode" to if(completion)"text" else "chat"))
        }
        Gateway(fake,obj("port" to 0)).use{g->
            assertTrue(get(g,"/health").contains("200 OK"))
            assertTrue(get(g,"/v1/models").contains(MODEL))
            assertTrue(get(g,"/admin").contains("404 Error"))
            val s=get(g,"/v1/chat/completions","""{"stream":true,"messages":[],"token":"ignored"}""")
            assertTrue(s.contains("text/event-stream"))
            assertTrue(s.contains("chat"))
            assertTrue(s.endsWith("data: [DONE]\n\n"))
            assertTrue(get(g,"/v1/completions","""{"prompt":"云"}""").contains("text"))
        }
    }
    @Test fun optionalKeyAndOffline(){
        Gateway(Inference{null},obj("port" to 0,"key" to "sample")).use{g->
            assertTrue(get(g,"/health").contains("401 Error"))
            assertTrue(get(g,"/health",key="sample").contains("200 OK"))
            assertTrue(get(g,"/v1/chat/completions","{}","sample").contains("503 Error"))
        }
    }
    @Test fun pngV3Priority(){
        val data=ByteArrayOutputStream()
        DataOutputStream(data).use{out->
            out.writeLong(0x89504e470d0a1a0auL.toLong())
            for(k in listOf("chara","ccv3")){
                val t=(k+"\u0000"+Base64.getEncoder().encodeToString(obj("name" to k).toString().toByteArray())).toByteArray()
                out.writeInt(t.size);out.writeBytes("tEXt");out.write(t);out.writeInt(0)
            }
        }
        assertEquals("ccv3",JSONObject(Formats.read("card.png",data.toByteArray().inputStream())).getString("name"))
    }
    @Test fun archivesAndYaml(){
        val data=ByteArrayOutputStream()
        ZipOutputStream(data).use{zip->
            zip.putNextEntry(ZipEntry("nested/card.json"))
            zip.write("""{"name":"角色","unknown":true}""".toByteArray())
        }
        assertTrue(JSONObject(Formats.read("test.charx",data.toByteArray().inputStream())).getBoolean("unknown"))
        assertEquals("角色",JSONObject(Formats.read("test.yml","name: 角色\n".byteInputStream())).getString("name"))
    }
}
