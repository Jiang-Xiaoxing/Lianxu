package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Only for fixtures testing the final reply: exercise C1 with valid synthetic wire payloads.
 * Tests of extraction/appraisal itself keep their own clients and failure injection. */
internal fun syntheticCompanionStage(request:TextChatRequest):TextChatResult? {
    val system=request.messages.filter{it.role=="system"}.joinToString{it.content}
    if("[companion.interpret.v2]" in system)return TextChatResult.Success(JSONObject()
        .put("quote",request.latestUserText()).put("memory","")
        .put("emotion","unknown").put("valence",0).put("relationship","none")
        .put("control","none").put("targets",JSONArray()).put("reconsider",JSONObject.NULL)
        .put("claimKind","interaction").put("controlIntent","none").put("requestQuote","").toString())
    if("[companion.appraise.v1]" in system)return TextChatResult.Success(RoleModelPayload.json(
        JSONObject(request.messages.last{it.role=="user"}.content).getJSONObject("current_source").getLong("turnId")))
    return null
}

/** The user's own words in the latest user message; clock prefix and thinking language stay program-owned. */
internal fun TextChatRequest.latestUserText()=messages.last{it.role=="user"}.let{it.content.substring(it.sourcePrefix)}

/**
 * 查资料最终回复的背景参考区：刚查到的公开资料、这次没查成或没找到。
 * 命中就说明这是一次查资料回复，而不是普通聊天或整理步。
 */
internal fun TextChatRequest.researchNote():String?=messages.firstOrNull{
    it.role=="system"&&!it.turnContext&&
        (ResearchReply.POINTS in it.content||ResearchReply.MISS in it.content||ResearchReply.EMPTY in it.content)
}?.content

/** Protocol C: true when this request already carries a successful record (raw tool result or the compact note). */
internal fun TextChatRequest.recordTaken()=messages.any{(it.role=="tool"&&it.name==CompanionRecord.NAME&&runCatching{JSONObject(it.content).optBoolean("success")}.getOrDefault(false))||it.content.startsWith(CompanionRecord.receiptNote)}

/** The current source turn: the record tool guide names it as 「当前来源 N」 (older contracts ended with a current_source JSON line). */
internal fun TextChatRequest.currentSourceTurn():Long {
    messages.lastOrNull{it.role=="user"}?.sourceMessageId?.toLongOrNull()?.let{return it}
    Regex("当前来源[ =：]*(\\d+)").find(tools.toString())?.let{return it.groupValues[1].toLong()}
    messages.firstOrNull{it.content.startsWith("[这一轮的笔记")}?.let{note->
        Regex("这条消息的编号是 (\\d+)，版本").find(note.content)?.let{return it.groupValues[1].toLong()}
    }
    val contract=requireNotNull(messages.firstOrNull{"[companion.reply.v1]" in it.content}){"no reply contract"}
    return JSONObject(contract.content.substringAfterLast('\n')).getJSONObject("current_source").getLong("turnId")
}

/** A well-behaved model fills 关系输入 whenever the record tool asks for it; ordinary chat is 普通信息 with nothing changed. */
internal fun TextChatRequest.withRelationInput(payload:JSONObject,source:Long):JSONObject {
    if("关系输入" in tools.toString()&&!payload.has("关系输入"))payload.put("关系输入",JSONObject(RelationInputContract.example(source)))
    return payload
}

/** Final-reply fixtures only emulate a record round when the request actually offers that tool. */
internal fun syntheticFinalReply(request:TextChatRequest,result:TextChatResult):TextChatResult {
    if(request.messages.none{"[companion.reply.v1]" in it.content})return result
    if(request.tools.none{toolNameOf(it)==CompanionRecord.NAME})return result
    if(result !is TextChatResult.Success||result.toolCalls.isNotEmpty())return result
    // The record receipt was already returned; this round is the visible plain-text answer.
    if(request.recordTaken())return result
    val source=request.currentSourceTurn()
    val payload=request.withRelationInput(JSONObject(RoleModelPayload.json(source)),source)
    // The experience guide now travels with the record tool, not the reply prompt.
    if("[companion.joint_experience.v1]" in request.tools.toString()){
        payload.put("experience",JSONObject().put("quote",request.latestUserText()).put("memory","")
            .put("emotion","unknown").put("valence",0).put("relationship","none").put("control","none").put("targets",JSONArray())
            .put("reconsider",JSONObject.NULL).put("claimKind","interaction").put("controlIntent","none").put("requestQuote",""))
    }
    return TextChatResult.Success("",listOf(ChatToolCall("synthetic-record",CompanionRecord.NAME,payload.toString())))
}

/** Test-only emulation of the production tool loop: runs companion_record, then asks for the plain reply. */
internal suspend fun recordLoop(request:TextChatRequest,record:(suspend(String)->Map<String,Any>)?,complete:suspend(TextChatRequest)->TextChatResult):TextChatResult {
    var messages=request.messages.toMutableList()
    repeat(4){
        val result=complete(request.copy(messages=messages.toList()))
        if(result !is TextChatResult.Success||result.toolCalls.isEmpty())return result
        val calls=result.toolCalls.filter{it.name==CompanionRecord.NAME}
        if(calls.isEmpty()||record==null)return result
        messages+=WireMessage("assistant",result.text,result.toolCalls)
        calls.forEach{call->messages+=WireMessage("tool",com.google.gson.Gson().toJson(record(call.arguments)),toolCallId=call.id,name=call.name)}
    }
    return complete(request.copy(messages=messages.toList()))
}

internal data class SpotlightPrefsSnapshot(val had:Boolean,val value:Boolean)

/** Test-only: hides the first-run spotlight unless a dedicated spotlight test explicitly re-enables it. */
internal fun suppressSpotlightForTest(context:android.content.Context):SpotlightPrefsSnapshot {
    val prefs=context.getSharedPreferences(QizhiPreferences.PREFS_NAME,android.content.Context.MODE_PRIVATE)
    val snapshot=SpotlightPrefsSnapshot(prefs.contains(QizhiPreferences.KEY_SPOTLIGHT_SEEN),prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN,false))
    prefs.edit().putBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN,true).commit()
    return snapshot
}

internal fun restoreSpotlightForTest(context:android.content.Context,snapshot:SpotlightPrefsSnapshot) {
    val prefs=context.getSharedPreferences(QizhiPreferences.PREFS_NAME,android.content.Context.MODE_PRIVATE)
    prefs.edit().apply{
        if(snapshot.had)putBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN,snapshot.value)
        else remove(QizhiPreferences.KEY_SPOTLIGHT_SEEN)
    }.commit()
}

/** Old seeded roles exist only in explicit synthetic fixtures, never in a fresh production database. */
internal fun seedLegacyTestRoles(context:android.content.Context,database:String)=runBlocking {
    val store=Store(context,database)
    try {
        store.add(listOf(Friend("seed-lin","林间","合成旧角色甲"),Friend("seed-an","时安","合成旧角色乙")),true)
    }finally{store.close()}
}

/** Instrumentation-only data/client injection; no credentials or fake reply in the production default. */
class MockChatFixture(private val clientFactory:(()->TextChatClient)?=null,private val base:String="https://example.invalid/v1",private val wrapFinalReply:Boolean=true,private val spotlightSeen:Boolean=true,private val seedLegacyRoles:Boolean=true):ExternalResource(){
    private val id=System.nanoTime().toString()
    val namespace="mock-chat-$id"
    val database="mock-chat-$id.db"
    private lateinit var previousDatabase:String
    private lateinit var previousNamespace:String
    private lateinit var previousClient:()->TextChatClient
    private lateinit var previousFeed:suspend () -> ReleaseManifest
    private var previousSpotlightHad=false
    private var previousSpotlightValue=false
    override fun before(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val spotlightPrefs=context.getSharedPreferences(QizhiPreferences.PREFS_NAME,android.content.Context.MODE_PRIVATE)
        previousSpotlightHad=spotlightPrefs.contains(QizhiPreferences.KEY_SPOTLIGHT_SEEN)
        previousSpotlightValue=spotlightPrefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN,false)
        spotlightPrefs.edit().putBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN,spotlightSeen).commit()
        previousDatabase=AppServices.databaseName;previousNamespace=AppServices.vaultNamespace;previousClient=AppServices.createTextClient
        AppServices.databaseName=database;AppServices.vaultNamespace=namespace
        previousFeed = AppServices.releaseFeed
        AppServices.releaseFeed = { throw java.io.IOException("更新服务未接入此测试夹具") }
        if(seedLegacyRoles)seedLegacyTestRoles(context,database)
        QizhiSessionStore.clearForNamespace(context,database,namespace)
        ChatVoiceDelivery.clearBatchNotices()
        runBlocking { val store=Store(context,database); try {
            val code=InstalledBuild.read(context).versionCode
            if(LocalReleaseNotes.forVersion(code)!=null)LocalUpdateRepository(store).acknowledge(code)
        } finally { store.close() } }
        ModelVault(context,namespace).apply{
            save(ModelConfig("fixture","合成测试服务","custom",base,"synthetic-model"),"synthetic-key-only")
            setPurpose(ModelPurpose.CHAT,"fixture")
        }
        val delegateFactory=clientFactory?:{object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                check(key=="synthetic-key-only")
                syntheticCompanionStage(request)?.let{return it}
                return TextChatResult.Success("【Mock API 测试】"+request.latestUserText())
            }
        }}
        AppServices.createTextClient={val delegate=delegateFactory();if(!wrapFinalReply)delegate else object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=syntheticFinalReply(request,delegate.complete(config,key,request))
        }}
    }
    override fun after(){
        AppServices.releaseFeed = previousFeed
        AppServices.createTextClient=previousClient;AppServices.databaseName=previousDatabase;AppServices.vaultNamespace=previousNamespace
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val spotlightPrefs=context.getSharedPreferences(QizhiPreferences.PREFS_NAME,android.content.Context.MODE_PRIVATE)
        spotlightPrefs.edit().apply{
            if(previousSpotlightHad)putBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN,previousSpotlightValue)
            else remove(QizhiPreferences.KEY_SPOTLIGHT_SEEN)
        }.commit()
        ModelVault(context,namespace).let{v->v.list().forEach{v.delete(it.id)}}
        QizhiSessionStore.clearForNamespace(context,database,namespace)
        ChatVoiceDelivery.clearBatchNotices()
        context.deleteDatabase(database)
    }
}
