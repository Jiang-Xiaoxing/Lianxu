package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.*
import kotlin.concurrent.thread

/** Bounded loopback TLS server. Reads the real POST body; never a trust-all socket. */
class TextTlsMock(val status:Int=200,val response:String="{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"【Mock HTTP】合成回复\",\"reasoning_content\":\"not-user-output\"}}]}",val delay:Long=0,val contentType:String="application/json",maxRequests:Int=1,responder:((String)->String)?=null,maxBodyBytes:Int=2*1024*1024,requestSink:((java.io.InputStream,Int)->Unit)?=null,declaredResponseBytes:Int?=null,shareTlsWith:TextTlsMock?=null):AutoCloseable {
    // Only paired endpoints of the same test share a localhost identity.
    private val tls:LoopbackTls=shareTlsWith?.tls ?: LoopbackTls()
    private val clientTls=tls.client
    private val server=tls.serverSockets.createServerSocket(0,5,InetAddress.getByName("127.0.0.1")) as SSLServerSocket
    val base="https://localhost:${server.localPort}/v1"
    val calls=AtomicInteger()
    @Volatile var headers="";private set
    @Volatile var body="";private set
    private val worker=thread(isDaemon=true){try{repeat(maxRequests){server.accept().use{socket->
        calls.incrementAndGet();val input=socket.getInputStream();val header=ByteArrayOutputStream()
        while(header.size()<65536){val b=input.read();if(b<0)break;header.write(b);if(header.size()>=4&&header.toByteArray().takeLast(4)==listOf<Byte>(13,10,13,10))break}
        headers=header.toString("UTF-8")
        val size=Regex("(?im)^content-length: (\\d+)").find(headers)?.groupValues?.get(1)?.toInt()?:0;require(size<=maxBodyBytes)
        if(requestSink!=null)requestSink(input,size)else{val data=ByteArray(size);DataInputStream(input).readFully(data);body=String(data,Charsets.UTF_8)}
        if(delay>0)Thread.sleep(delay)
        val bytes=(responder?.invoke(body)?:response).toByteArray(Charsets.UTF_8);socket.getOutputStream().apply{write(("HTTP/1.1 $status Result\r\nContent-Type: $contentType\r\nContent-Length: ${declaredResponseBytes ?: bytes.size}\r\nLocation: https://example.invalid/never-follow\r\nConnection: close\r\n\r\n").toByteArray());write(bytes);flush()}
    }}}catch(_:Exception){}}
    fun client(timeout:Int=3000)=HttpsTextChatClient(HttpsConnectionFactory{url->(url.openConnection() as HttpsURLConnection).apply{sslSocketFactory=clientTls.socketFactory}},timeout)
    /** Test-only URL routing to a certificate-verified loopback server, never production trust changes. */
    internal fun routedProviderClient(record:(java.net.URL)->Unit)=HttpsTextChatClient(HttpsConnectionFactory{url->record(url);(java.net.URL(base+url.path).openConnection() as HttpsURLConnection).apply{sslSocketFactory=clientTls.socketFactory}})
    internal fun embeddingClient()=HttpsMemoryEmbeddingClient(HttpsConnectionFactory{url->(url.openConnection() as HttpsURLConnection).apply{sslSocketFactory=clientTls.socketFactory}})
    override fun close(){server.close();worker.join(2000)}
}

class LiveChatFoundationTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val request=TextChatRequest(listOf(WireMessage("system","合成规则"),WireMessage("user","合成输入"),WireMessage("system","合成时间尾段")))
    @Test fun generatedLimitIsSentPerPurposeAndLargeMemoryLimitIsNotClampedTo8192():Unit=runBlocking{
        for(provider in listOf("mimo","openai","custom"))for(memory in listOf(false,true))TextTlsMock().use{s->
            val config=ModelConfig("budget","合成预算",provider,s.base,"synthetic-model",65536,4096,16384)
            val limit=if(memory)config.memoryOutputLimit()else config.outputTokens
            assertTrue(s.client().complete(config,"synthetic-key-only",request.copy(outputLimit=limit)) is TextChatResult.Success)
            val body=JSONObject(s.body);val parameter=if(provider in setOf("mimo","openai"))"max_completion_tokens"else"max_tokens"
            assertEquals(limit,body.getInt(parameter));assertFalse(body.has("contextTokens"));assertFalse(body.has("memoryOutputTokens"))
        }
    }
    @Test fun actualTlsPostAllPresetsAndAuthDifferences():Unit=runBlocking{
        val openAiReply="{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"【Mock HTTP】合成回复\",\"reasoning_content\":\"not-user-output\"}}]}"
        val anthropicReply="{\"content\":[{\"type\":\"text\",\"text\":\"【Mock HTTP】合成回复\"}],\"stop_reason\":\"end_turn\"}"
        val responsesReply="{\"id\":\"resp_mock\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"【Mock HTTP】合成回复\"}]}]}"
        for(p in ProviderPresets.all){
            val protocol=ChatWireProtocol.of(ModelConfig("mock","合成",p.id,p.base,"synthetic-model"))
            val messages=protocol==ChatWireProtocol.ANTHROPIC_MESSAGES
            val responses=protocol==ChatWireProtocol.OPENAI_RESPONSES
            TextTlsMock(response=if(messages)anthropicReply else if(responses)responsesReply else openAiReply).use{s->
                val cfg=ModelConfig("mock","合成",p.id,if(p.id=="opencode-go")p.base else s.base,"synthetic-model")
                assertEquals("【Mock HTTP】合成回复",((if(p.id=="opencode-go")s.routedProviderClient{} else s.client()).complete(cfg,"synthetic-key-only",request) as TextChatResult.Success).text)
                val path=if(p.id=="opencode-go")"/v1/inference/go/openai/v1/chat/completions" else if(messages)"/v1/messages" else if(responses)"/v1/responses" else "/v1/chat/completions"
                assertTrue(s.headers.startsWith("POST $path HTTP/1.1"))
                assertTrue(s.headers.contains(p.authHeader+": "+if(p.authHeader=="Authorization")"Bearer synthetic-key-only" else "synthetic-key-only",true))
                val json=JSONObject(s.body);assertEquals("synthetic-model",json.getString("model"));assertFalse(json.getBoolean("stream"));assertFalse(json.has("tools"))
                if(messages){
                    assertEquals("合成规则",json.getString("system"))
                    val content=json.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                    assertEquals("合成输入",content.getJSONObject(0).getString("text"));assertEquals("合成时间尾段",content.getJSONObject(1).getString("text"))
                }else if(responses){
                    assertEquals("合成规则",json.getString("instructions"))
                    assertEquals(false,json.getBoolean("store"))
                    assertEquals("synthetic-model",json.getString("model"))
                }else assertEquals("合成时间尾段",json.getJSONArray("messages").getJSONObject(2).getString("content"))
                assertTrue(json.has(if(p.id in setOf("openai","mimo"))"max_completion_tokens" else if(responses)"max_output_tokens" else "max_tokens"))
            }
        }
    }
    @Test fun responsesGoModelUsesResponsesEndpointWithSessionHeaders():Unit=runBlocking{
        val responsesReply="{\"id\":\"resp_mock\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"【Mock HTTP】合成回复\"}]}]}"
        TextTlsMock(response=responsesReply).use{s->
            val cfg=ModelConfig("mock","合成","opencode-go",ProviderPresets.get("opencode-go").base,"muse-spark-1.2-contributor")
            assertEquals(ChatWireProtocol.OPENAI_RESPONSES,ChatWireProtocol.of(cfg))
            assertEquals("【Mock HTTP】合成回复",(s.routedProviderClient{}.complete(cfg,"synthetic-key-only",request) as TextChatResult.Success).text)
        }
    }
    @Test fun errorsTimeoutNoThoughtOrToolSuccess():Unit=runBlocking{
        for((code,error) in listOf(401 to ChatFailure.UNAUTHORIZED,429 to ChatFailure.RATE_LIMIT,500 to ChatFailure.SERVER,302 to ChatFailure.REDIRECT))TextTlsMock(code,"synthetic-key-only raw-secret-error").use{s->
            val r=s.client().complete(ModelConfig("a","a","custom",s.base,"synthetic"),"synthetic-key-only",request)
            assertEquals(error,(r as TextChatResult.Failure).reason);assertFalse(r.toString().contains("synthetic-key-only"));assertEquals(1,s.calls.get())
        }
        for((body,error) in listOf(
            "not-json" to ChatFailure.FORMAT,
            "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"partial\"}}]}" to ChatFailure.TRUNCATED,
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"<think>private</think>\"}}]}" to ChatFailure.FORMAT,
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"unused\",\"tool_calls\":[{}]}}]}" to ChatFailure.TOOLS_UNAVAILABLE
        ))TextTlsMock(response=body).use{s->assertEquals(error,(s.client().complete(ModelConfig("a","a","custom",s.base,"synthetic"),"synthetic-key-only",request) as TextChatResult.Failure).reason)}
        TextTlsMock(delay=600).use{s->assertEquals(ChatFailure.TIMEOUT,(s.client(100).complete(ModelConfig("a","a","custom",s.base,"synthetic"),"synthetic-key-only",request) as TextChatResult.Failure).reason)}
        TextTlsMock().use{s->assertEquals(ChatFailure.TLS,(HttpsTextChatClient(timeoutMillis=2000).complete(ModelConfig("a","a","custom",s.base,"synthetic"),"synthetic-key-only",request) as TextChatResult.Failure).reason)}
    }
    @Test fun pairedLoopbackClientRejectsAnUnrelatedTestServer():Unit=runBlocking{
        TextTlsMock().use { vision ->
            val client=vision.client()
            TextTlsMock(shareTlsWith=vision).use { chat ->
                val config=ModelConfig("a","a","custom",chat.base,"synthetic")
                assertTrue(client.complete(config,"synthetic-key-only",request) is TextChatResult.Success)
                assertEquals(1,chat.calls.get())
                TextTlsMock().use { unrelated ->
                    val result=client.complete(config.copy(baseUrl=unrelated.base),"synthetic-key-only",request)
                    assertEquals(ChatFailure.TLS,(result as TextChatResult.Failure).reason)
                    assertTrue(unrelated.headers.isEmpty())
                }
            }
        }
    }
    @Test fun clientCancellationReturnsBeforeLateServer():Unit=runBlocking{
        TextTlsMock(delay=900).use{s->
            var accepted=0
            val job=launch{val result=s.client().complete(ModelConfig("a","a","custom",s.base,"synthetic"),"synthetic-key-only",request);if(result is TextChatResult.Success)accepted++}
            withTimeout(3000){while(s.calls.get()==0)delay(10)}
            withTimeout(500){job.cancelAndJoin()};delay(1000);assertEquals(0,accepted)
        }
    }
    @Test fun ledgerMigrationRetryCancellationRestartAndIsolation():Unit=runBlocking{
        val name="ledger-${System.nanoTime()}.db";var store=Store(context,name)
        try{
            val a=Friend("a","甲","合成");val b=Friend("b","乙","合成");store.add(listOf(a,b),false)
            store.exchange(a,"legacy-user","legacy-demo");val old=store.messages()
            store.writableDatabase.execSQL("DROP TABLE chat_turns");store.writableDatabase.version=1;store.close();store=Store(context,name)
            assertEquals(old,store.messages());var ledger=ChatLedger(store,"session-old")
            assertTrue(ledger.completedMessages("a").isEmpty())
            val first=ledger.begin("a","only-a","cfg","same-id");assertEquals(first,ledger.begin("a","only-a","cfg","same-id"))
            val lease=ChatAttemptLease();lease.cancel();assertFalse(ledger.finish(first.id,first.attempt,"late",lease));ledger.cancel(first.id,first.attempt)
            val second=ledger.retry(first.id,"cfg")!!;assertEquals(2,second.attempt);assertFalse(ledger.finish(first.id,first.attempt,"late-old"))
            val snapshot=ledger.context(second.id);assertTrue(ledger.finish(second.id,second.attempt,"only-a-reply",expectedStamp=snapshot.stamp));assertFalse(ledger.finish(second.id,second.attempt,"duplicate"))
            val other=ledger.begin("b","only-b","cfg");ledger.finish(other.id,other.attempt,"only-b-reply")
            assertEquals(listOf("only-a","only-a-reply"),ledger.completedMessages("a").map{it.text});assertTrue(ledger.completedMessages("b").none{it.text.contains("only-a")})
            val interrupted=ledger.begin("a","restart-input","cfg");store.close();store=Store(context,name);ledger=ChatLedger(store,"session-new");assertEquals(1,ledger.recoverInterrupted());assertEquals(TurnState.INTERRUPTED,ledger.all().single{it.id==interrupted.id}.state)
            val resumed=ledger.retry(interrupted.id,"cfg")!!;val contextBefore=ledger.context(resumed.id)
            store.writableDatabase.execSQL("UPDATE messages SET body='edited' WHERE id=?",arrayOf(resumed.userMessageId));assertFalse(ledger.finish(resumed.id,resumed.attempt,"stale",expectedStamp=contextBefore.stamp));ledger.fail(resumed.id,resumed.attempt,ChatFailure.SOURCE_CHANGED)
            assertTrue(store.messages().containsAll(old))
        }finally{store.close();context.deleteDatabase(name)}
    }
}
