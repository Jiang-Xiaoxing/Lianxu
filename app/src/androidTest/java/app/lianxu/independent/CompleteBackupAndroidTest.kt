package app.lianxu.independent

import android.content.ContentValues
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream

/** Only isolated synthetic databases, opaque fixture files and fake credentials. */
class CompleteBackupAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private data class Fixture(val store:Store,val repo:ProcessingRepository,val vault:ModelVault,val backup:BackupRepository,val name:String)
    private val fixtures=mutableListOf<Fixture>();private lateinit var f:Fixture
    private suspend fun fixture():Fixture {
        val name="backup-${System.nanoTime()}";val s=Store(context,"$name.db");val p=ProcessingRepository(s);val v=ModelVault(context,name,s)
        return Fixture(s,p,v,BackupRepository(s,v),name).also{fixtures+=it}
    }
    @Before fun setup()=runBlocking{f=fixture();f.store.add(listOf(Friend("a","合成甲","成年角色甲","原人设"),Friend("b","合成乙","另一角色")),false);seed()}
    @After fun cleanup(){fixtures.forEach{x->x.vault.list().forEach{x.vault.delete(it.id)};x.store.close();context.deleteDatabase("${x.name}.db");java.io.File(context.noBackupFilesDir,x.name).deleteRecursively();QizhiSessionStore.clearForNamespace(context,"${x.name}.db",x.name)}}
    @Test fun theaterSwitchAndMemoryRoundTripWithoutOpenScenes():Unit=runBlocking{
        val theater=TheaterRepository(f.repo)
        theater.finish(theater.save("a",TheaterSettings()),"我们合写了灯塔番外")
        theater.save("a",TheaterSettings("只在本机的戏台"))
        f.store.setPreference(ToolboxPreferences.THEATER_KEY,"1")
        val target=fixture()
        roundTrip(target,all=true)
        assertTrue(ToolboxPreferences.theaterEnabled(target.store))
        val restored=target.store.friends().single{it.name=="合成甲"}.id
        assertNull(TheaterRepository(target.repo).session(restored))
        val memory=target.repo.memories(restored).single{it.tags==listOf("番外故事")}
        assertTrue(memory.manual && !memory.core && memory.evidence.isEmpty())
        assertEquals(MemoryAbout.BOTH,memory.about)
        assertEquals(MemoryCategory.EXPERIENCE_MEMORY,memory.category)
        assertTrue(memory.text.startsWith("【合写虚构番外】"))
        val localScene=TheaterRepository(target.repo).save(restored,TheaterSettings())
        TheaterRepository(target.repo).begin(localScene.id,"待清场",null)
        f.repo.tx{db->db.delete("preferences","key=?",arrayOf(ToolboxPreferences.THEATER_KEY))}
        roundTrip(target,all=true)
        assertFalse(ToolboxPreferences.theaterEnabled(target.store))
        assertNull(TheaterRepository(target.repo).session(restored))
        assertTrue(TheaterRepository(target.repo).turns(localScene.id).isEmpty())
    }
    private fun config(id:String="service",endpoint:String="https://example.invalid/v1")=ModelConfig(id,"合成服务","custom",endpoint,"fake-model",32000,1024)
    private suspend fun turn(id:String="a",body:String="合成原话"):SourceDialogue {val l=ChatLedger(f.store);val t=l.begin(id,body,"service");check(l.finish(t.id,1,"合成回复，这是完整测试回答。"));return f.repo.sources(id).last()}
    private suspend fun seed(){
        f.store.setPreference(ChatUnread.KEY_PREFIX+"a","2")
        val source=turn();turn("b","其他角色的原话")
        val m=StoredMemory("memory-a","a",MemoryCategory.STATE_FACT,"合成事实",core=true,locked=true,about=MemoryAbout.USER,evidence=listOf(MemoryEvidence(source.source,"user",source.user.text,source.user.text,source.user.created,source.zone)))
        val n=m.copy(id="memory-b",text="另一条合成事实")
        f.repo.tx{db->f.repo.saveMemory(db,m);f.repo.saveMemory(db,n);f.repo.candidate(db,"a",m.id,m,"需要确认","candidate-a")
            db.insertOrThrow("candidate_injections",null,ContentValues().apply{put("candidate_id","candidate-a");put("friend_id","a");put("user_message_id",source.user.id)})
        }
        f.store.setPreference(RolePromptStore.key("a"),RolePromptStore.encode(RolePrompts(expression="合成语气",examples=listOf(DialogueExample(source.user.text,requireNotNull(source.assistant).text)),examplesEnabled=true)))
        f.store.setPreference("role-examples:a",JSONObject().put("state","ACTIVE").put("optedIn",true).put("selected",org.json.JSONArray().put(JSONObject().put("id",source.requestId).put("revision",1).put("pair",JSONObject().put("user",source.user.text).put("assistant",requireNotNull(source.assistant).text)))).toString())
        f.store.setPreference("memory-associations-v1:a","""[{"character":"a","source":"memory-a","source_version":1,"target":"memory-b","target_version":1,"kind":"explicit_reference","reason":"合成关联","quote":"合成原话","target_quote":"合成事实","batch":"old-batch"}]""")
        f.store.setPreference("memory-reference-v1:a:${source.user.id}","""{"format":1,"memoryIds":["memory-a"]}""")
        f.store.setPreference("nickname","合成用户");f.store.setPreference("compact","true")
        RoleAssets(f.repo).put("a",RoleAssets.Asset("avatar.png","avatar","image/png",byteArrayOf(1,2,3,4)))
        RoleAssets(f.repo).put("a",RoleAssets.Asset("attachments/note.bin","attachment","application/octet-stream",byteArrayOf(9,8,7)))
        f.vault.save(config(),"synthetic-key-original");f.vault.setPurpose(ModelPurpose.CHAT,"service")
    }
    /** 带密钥的备份必须用备份密码封存（至少 BackupKeySeal.MIN_PASSWORD 位）；这里用一条 16 位以上的合成密码。 */
    @Test fun fullBackupRestoresIdleAndLegacyRoundSettings()=runBlocking {
        val key=ReplyAccountingQueue.LOCAL_PREFIX+"a"
        val target=fixture()
        f.store.setPreference(key,"1000")
        for(minutes in listOf<Int?>(null,0,30)){
            val saved=MemoryRules(reviewRounds=7,reviewIdleMinutes=minutes?:15)
            val json=saved.json().put("version",3)
            if(minutes==null)json.remove("reviewIdleMinutes")
            f.store.setPreference(MemoryRules.KEY,json.toString())
            roundTrip(target,all=true)
            assertEquals(saved,target.repo.memoryRules().first)
            assertEquals("",target.store.preference(key,""))
        }
    }
    @Test fun thinkingDisplayPreferenceRoundTripsDefaultsForLegacyAndRejectsInvalidValues()=runBlocking{
        f.store.setPreference(ThinkingDisplay.KEY,"collapsed")
        val target=fixture();roundTrip(target,all=true)
        assertEquals("collapsed",target.store.preference(ThinkingDisplay.KEY,""))
        assertEquals(ThinkingDisplay.COLLAPSED,ThinkingDisplay.current(target.store))
        f.repo.tx{db->db.delete("preferences","key=?",arrayOf(ThinkingDisplay.KEY))}
        val legacy=fixture();roundTrip(legacy,all=true)
        assertEquals("",legacy.store.preference(ThinkingDisplay.KEY,""))
        assertEquals(ThinkingDisplay.EXPAND,ThinkingDisplay.current(legacy.store))
        f.backup.export(null,false).use{export->
            export.root["preferences"].asJsonObject.addProperty(ThinkingDisplay.KEY,"bogus")
            assertTrue(runCatching{legacy.backup.preview(pack(export),"REPLACE")}.isFailure)
            export.root["preferences"].asJsonObject.addProperty(ThinkingDisplay.KEY,"hidden")
            assertTrue(runCatching{legacy.backup.preview(pack(export),"REPLACE")}.isSuccess)
        }
    }
    @Test fun fullBackupRestoresThinkingKeysAndLegacyOmissions() = runBlocking {
        val fixtures = listOf(
            ModelConfig("effort", "合成强度", "opendesign-go", ProviderPresets.get("opendesign-go").base,
                "minimax-m4", 128000, 8192, thinkingMode = "medium"),
            ModelConfig("enabled", "合成开启", "mimo", ProviderPresets.get("mimo").base,
                "mimo-v2.6-pro", 128000, 8192, thinkingMode = "on"),
            ModelConfig("disabled", "合成关闭", "mimo", ProviderPresets.get("mimo").base,
                "mimo-v2.6-pro", 128000, 8192, thinkingMode = "off"),
            config("legacy")
        )
        fixtures.forEach { f.vault.save(it, "synthetic-only") }
        val target = fixture()
        f.backup.export().use { exported ->
            val legacy = exported.root["models"].asJsonArray.map { it.asJsonObject["config"].asJsonObject }
                .single { it["id"].asString == "legacy" }
            legacy.remove("thinkingMode")
            legacy.remove("thinkingCustom")
            pack(exported).use { archive ->
                target.backup.commit(target.backup.preview(archive, "REPLACE"), true)
            }
        }
        for (original in fixtures) {
            val restored = target.vault.list().single { it.id == original.id }
            assertEquals(original.thinkingMode, restored.thinkingMode)
            assertTrue(restored.matchesReceivedStamp(stableDigest(original.toString())))
        }
    }

    @Test fun legacyResponsesIncludeConfigSurvivesColdVaultReadAndFullBackup()=runBlocking {
        val legacy=ModelConfig("legacy-responses","合成旧版 Responses","custom-responses","https://relay.example.com/v1","relay-model",
            128000,4096,thinkingMode="high",thinkingCustom="""{"include":["reasoning.encrypted_content"]}""")
        f.vault.save(legacy,"synthetic-only")
        // Cold Vault read after cache invalidation must keep the old persisted row, not skip it.
        ModelVaultCache.invalidate(f.name)
        val cold=ModelVault(context,f.name,f.store).list().single{it.id==legacy.id}
        assertEquals(legacy,cold)
        assertEquals(legacy.thinkingCustom,cold.thinkingCustom)
        assertNull(ThinkingFields.persistedCustomError(cold.thinkingCustom,responses=true))
        assertNotNull(ThinkingFields.runtimeConflict(cold))

        // 2.0.0-style full backup export/import restores the same original config and can re-export it.
        val target=fixture()
        f.backup.export().use { exported ->
            val rawConfig=exported.root["models"].asJsonArray.map{it.asJsonObject["config"].asJsonObject}
                .single{it["id"].asString==legacy.id}
            assertEquals(legacy.thinkingCustom,rawConfig["thinkingCustom"].asString)
            pack(exported).use { archive -> target.backup.commit(target.backup.preview(archive,"REPLACE"),true) }
        }
        ModelVaultCache.invalidate(target.name)
        val imported=ModelVault(context,target.name,target.store).list().single{it.id==legacy.id}
        assertEquals(legacy,imported)
        assertEquals(legacy.thinkingCustom,imported.thinkingCustom)
        val conflict=ThinkingFields.runtimeConflict(imported)
        assertNotNull(conflict);assertTrue(conflict!!.contains("include"))
        assertTrue(validModelMetadata(imported))
        // Re-export from the restored vault still carries the legacy custom JSON unchanged.
        target.backup.export().use { reexported ->
            val again=reexported.root["models"].asJsonArray.map{it.asJsonObject["config"].asJsonObject}
                .single{it["id"].asString==legacy.id}
            assertEquals(legacy.thinkingCustom,again["thinkingCustom"].asString)
        }
    }

    @Test fun fullBackupRoundTripsExplicitVectorAndDefaultsLegacyChat() = runBlocking {
        val vector = config("relay-vector").copy(embedding = true)
        f.vault.save(vector, "synthetic-only")
        f.vault.setPurpose(ModelPurpose.EMBEDDING, vector.id)
        val target = fixture()
        f.backup.export().use { exported ->
            val configs = exported.root["models"].asJsonArray.associate {
                val config = it.asJsonObject["config"].asJsonObject
                config["id"].asString to config
            }
            assertTrue(configs.getValue(vector.id)["embedding"].asBoolean)
            assertFalse(configs.getValue("service").has("embedding"))
            pack(exported).use { archive -> target.backup.commit(target.backup.preview(archive, "REPLACE"), true) }
        }
        val restored = target.vault.list().associateBy { it.id }
        assertEquals(vector, restored[vector.id])
        assertFalse(restored.getValue("service").embedding)
        assertEquals("service", target.vault.purposeId(ModelPurpose.CHAT))
        assertEquals(vector.id, target.vault.purposeId(ModelPurpose.EMBEDDING))
    }

    @Test fun researchSelectionAndLegacyBackups() = runBlocking {
        val access = ModelAccess(f.vault)
        val inherited = requireNotNull(access.researchCredential())
        assertEquals("service", inherited.config.id)
        for (keys in listOf(false, true)) {
            f.backup.export(includeKeys=keys,password=if(keys) pw() else null).use {
                assertFalse(it.root["selections"].asJsonObject.has("research"))
            }
            val target = fixture()
            roundTrip(target, all=true, keys=keys)
            assertEquals("", target.vault.purposeId(ModelPurpose.RESEARCH))
        }
        f.vault.save(config("helper"), "synthetic-helper")
        f.vault.setPurpose(ModelPurpose.RESEARCH,"helper")
        assertFalse(access.researchCurrent(inherited.stamp))
        for (keys in listOf(false,true)) {
            val target = fixture()
            roundTrip(target, all=true, keys=keys)
            assertEquals("helper",target.vault.purposeId(ModelPurpose.RESEARCH))
            if (keys) assertEquals("helper",ModelAccess(target.vault).researchCredential()?.config?.id)
            else assertNull(ModelAccess(target.vault).researchCredential())
        }
        f.backup.export("a").use { assertEquals(0,it.root["selections"].asJsonObject.size()) }
        f.vault.delete("helper")
        assertEquals("service", access.researchCredential()?.config?.id)
        assertFalse(access.researchCurrent(inherited.stamp))
    }
    private fun pw()="合成备份密码-synthetic-0123456789".toCharArray()
    private fun pack(export:BackupRepository.Export):BackupArchive.Package=BackupArchive.read(ByteArrayOutputStream().also{BackupArchive.write(export.root,export.files,it)}.toByteArray().inputStream())
    private suspend fun roundTrip(target:Fixture,all:Boolean=false,keys:Boolean=false):List<String>{val p=pack(f.backup.export(if(all)null else "a",keys,if(keys)pw()else null));return target.backup.commit(target.backup.preview(p,if(all)"REPLACE"else"ADD"),all,password=if(keys)pw()else null)}
    private suspend fun seedWaitAndContactErrors(role: String): Map<String,String> {
        val turn = ChatLedger(f.store).begin(role,"待回复","service",waiting=true)
        val preferences = mutableMapOf(ReplyDelay.WAIT_PREFIX+role to "${turn.id}:${turn.userMessageId}")
        f.repo.tx { db ->
            for (n in 1..2) {
                val opportunity = "failed-$role-$n"
                db.execSQL("""INSERT INTO companion_opportunities(id,role,revision,epoch,policy_version,not_before,expires_at,reason,state)
                    VALUES(?,?,0,0,1,10,20,'合成联系','failed')""",arrayOf(opportunity,role))
                val key = ContactFailures.errorKey(opportunity)
                val detail = "合成失败详情 $opportunity"
                db.execSQL("INSERT INTO preferences(key,value) VALUES(?,?)",arrayOf(key,detail))
                preferences[key] = detail
            }
        }
        return preferences
    }

    private suspend fun assertRolePreferences(values: Map<String,String>, present: Boolean) {
        for ((key,value) in values) assertEquals(key,if(present) value else "",f.store.preference(key,""))
    }

    @Test fun singleRoleReplacementClearsOnlyItsWaitAndContactErrors(): Unit = runBlocking {
        pack(f.backup.export("a")).use { saved ->
            val target = seedWaitAndContactErrors("a")
            val other = seedWaitAndContactErrors("b")
            assertRolePreferences(target,true)
            f.backup.commit(f.backup.preview(saved,"REPLACE","a"),true)
            assertRolePreferences(target,false)
            assertRolePreferences(other,true)
        }
    }

    @Test fun roleDeletionClearsOnlyItsWaitAndContactErrors(): Unit = runBlocking {
        val target = seedWaitAndContactErrors("a")
        val other = seedWaitAndContactErrors("b")
        assertRolePreferences(target,true)
        f.backup.deleteRole(f.backup.previewRoleDeletion("a"),true)
        assertRolePreferences(target,false)
        assertRolePreferences(other,true)
    }

    @Test fun replacingOrDeletingARoleRemovesOnlyItsPostedChatNotifications():Unit=runBlocking{
        val manager=context.getSystemService(android.app.NotificationManager::class.java)
        check(manager.areNotificationsEnabled()){"此用例需要专属模拟器测试包的通知权限"}
        MessageNotifications.ensureChannel(manager)
        val ids=listOf(700001,700002)
        suspend fun present(id:Int)=manager.activeNotifications.any{it.tag==ChatReplyNotifications.TAG&&it.id==id}
        fun post(id:Int,role:String){
            val extras=android.os.Bundle().apply{putString(CompanionNotifications.ROLE,role)}
            manager.notify(ChatReplyNotifications.TAG,id,android.app.Notification.Builder(context,CompanionNotifications.CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("合成回复").addExtras(extras).build())
        }
        try{
            val p=pack(f.backup.export("a"))
            post(ids[0],"a");post(ids[1],"b")
            withTimeout(5000){while(!present(ids[0])||!present(ids[1]))delay(25)}
            f.backup.commit(f.backup.preview(p,"REPLACE","a"),true)
            withTimeout(5000){while(present(ids[0]))delay(25)};assertTrue(present(ids[1]))
            f.backup.deleteRole(f.backup.previewRoleDeletion("b"),true)
            withTimeout(5000){while(present(ids[1]))delay(25)}
        }finally{ids.forEach{manager.cancel(ChatReplyNotifications.TAG,it)}}
    }
    @Test fun theTwoHundredAndFirstToolReceiptStillRoundTrips():Unit=runBlocking{
        val turn=f.repo.sources("a").first()
        fun receipt(n:Int)=ChatToolActivity("r$n",1,"读取","success",kind=ChatToolActivity.READ)
        f.repo.tx{db->
            db.execSQL("INSERT OR REPLACE INTO preferences VALUES(?,?)",arrayOf(ChatToolJournal.key(turn.requestId),Gson().toJson((1..200).map(::receipt))))
            ChatToolJournal.put(db,turn.requestId,receipt(201))
            assertEquals((2..201).map{"r$it"},ChatToolJournal.read(db,turn.requestId).map{it.id})
        }
        val other=fixture();val role=roundTrip(other).single()
        assertEquals(200,ChatLedger(other.store).all().single{it.friendId==role}.toolActivities.size)
    }
    @Test fun settingsEditsRefreshGeneratedBioAndRetainAnImportedIndependentBio()=runBlocking {
        for((id,bio) in listOf("generated" to "原设定","custom" to "独立简介")){
            f.store.addConfigured(Friend(id,id,bio),RolePrompts(characterDefinition="原设定"))
            f.store.saveConfigured(id,id){it.copy(characterDefinition="新设定")}
        }
        val friends=f.store.friends().associateBy{it.id}
        assertEquals("新设定",friends.getValue("generated").bio);assertEquals("独立简介",friends.getValue("custom").bio)
    }
    @Test fun sourceChangeCancelsOnlyUnverifiedAutomaticPlans()=runBlocking{
        val turn=f.repo.sources("a").first()
        val unrelated=turn(body="另一条约定").source
        suspend fun setup(prefix:String){f.repo.tx{db->
            for(key in listOf("daily:$prefix","daily:failed:$prefix","daily:manual:$prefix",prefix)){
                val cited=key==prefix
                db.insertOrThrow("companion_opportunities",null,ContentValues().apply{
                    put("id",key);put("kind",if(cited||key.startsWith("daily:manual:"))"remind" else "wake");put("role","a");if(cited)put("source_id",unrelated.turnId)
                    put("revision",if(cited)unrelated.version else 0L);put("epoch",0);put("policy_version",1);put("not_before",10);put("expires_at",20);put("reason","测试");put("state",when(key){"daily:$prefix"->"running";"daily:failed:$prefix"->"failed";else->"queued"})
                })
            }
        }}
        for(prefix in listOf("forget","retract")){
            setup(prefix)
            if(prefix=="forget")CompanionRepository(f.store).forget("a",turn.source.turnId)
            else {val changes=SourceChanges(f.repo);changes.confirm(changes.preview("a",unrelated.turnId,"user","修订约定",false))}
            val states=f.repo.read{db->db.rawQuery("SELECT id,state FROM companion_opportunities WHERE role='a'",null).use{c->buildMap{while(c.moveToNext())put(c.getString(0),c.getString(1))}}}
            assertEquals("cancelled",states["daily:failed:$prefix"]);assertEquals("cancelled",states["daily:$prefix"]);assertEquals("queued",states["daily:manual:$prefix"])
            assertEquals(if(prefix=="forget")"queued"else"cancelled",states[prefix])
        }
    }
    @Test fun restorePreservesRealReadTimesAndSetsOnlyLocalWatermark()=runBlocking{
        val source=turn(body="带已读事实的原话")
        val previous=f.repo.sources("a").first()
        f.repo.tx{db->for((row,time) in listOf(previous to null,source to 12345L)){
            db.insertOrThrow("companion_receipts",null,ContentValues().apply{
                put("role","a");put("message_id",row.assistant!!.id);put("delivery","unknown");put("read_at",time)
            })
        }}
        val target=fixture();val role=roundTrip(target).single()
        val times=target.repo.read{db->db.rawQuery("SELECT read_at FROM companion_receipts WHERE role=? ORDER BY message_id",arrayOf(role)).use{c->buildList{while(c.moveToNext())add(if(c.isNull(0))null else c.getLong(0))}}}
        assertEquals(listOf(null,12345L),times)
        val messages=target.store.messagesFor(role);val watermark=target.store.preference(ChatUnread.KEY_PREFIX+role,"0").toLong()
        assertEquals(messages.maxOf{it.id},watermark);assertEquals(0,ChatUnread.count(ChatUnread.settled(messages,emptySet()),watermark))
    }
    @Test fun originalQuoteStaysOnScreenWhileModelUsesEditedTextOrOmitsWithdrawal()=runBlocking{
        val original=turn(body="原话：火车七点开").user
        val ledger=ChatLedger(f.store);val quote=ChatReplyQuote(original.id,true,"火车七点开")
        val reply=ledger.begin("a","提到旧行程","service",quote=quote)
        assertEquals(quote,ledger.context(reply.id).quote);assertTrue(ledger.finish(reply.id,1,"行"))
        val edits=SourceChanges(f.repo);edits.confirm(edits.preview("a",original.id,"user","火车九点开",false))
        val next=ledger.begin("a","复核","service",quote=quote)
        assertEquals("火车九点开",ledger.context(next.id).quote?.snippet)
        assertEquals("火车九点开",ledger.context(next.id).recentQuotes[reply.userMessageId]?.snippet)
        assertEquals(quote,ledger.all().single{it.id==reply.id}.replyQuote)
        edits.confirm(edits.preview("a",original.id,"user","",true))
        assertNull(ledger.context(next.id).quote);assertTrue(ledger.context(next.id).recentQuotes.isEmpty())
    }
    @Test fun quoteSurvivesRoleImportAndRejectsMissingTarget()=runBlocking {
        val ledger=ChatLedger(f.store)
        val original=turn(body="需要引用的旧消息").user
        val quote=ChatReplyQuote(original.id,true,original.text)
        val t=ledger.begin("a","引用后的回答","service",quote=quote)
        assertEquals(quote,ledger.begin("a","引用后的回答","service",id=t.id,quote=quote).replyQuote)
        assertTrue(ledger.finish(t.id,1,"已收到"))
        val other=fixture()
        val role=roundTrip(other).single()
        val restored=other.store.messages().single { it.friendId==role && it.text==original.text }
        val restoredTurn=ChatLedger(other.store).all().single { it.replyQuote!=null }
        assertNotEquals(t.id,restoredTurn.id)
        assertEquals(quote.copy(messageId=restored.id),restoredTurn.replyQuote)
        val export=f.backup.export("a")
        export.root["roles"].asJsonArray.single().asJsonObject["preferences"].asJsonObject
            .addProperty(ChatReplyQuote.PREFIX+t.id,quote.copy(messageId=Long.MAX_VALUE).encode())
        assertTrue(runCatching { other.backup.preview(pack(export),"ADD") }.isFailure)
    }
    @Test fun manualTimesSurviveEditsAndReplanningWithAutomaticPlanningOff()=runBlocking {
        val at=java.time.LocalDate.now().atTime(23,30).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        var clock=at
        val core=CompanionRepository(f.store){clock}
        core.setPolicy("a",true,"test")
        f.store.savePreference(ContactSchedule.WAKE,"0")
        f.repo.tx{db->ContactSchedule.add(db,"a","remind",at+60000,"联系",ContactSchedule.allocate(db,"a"))}
        f.repo.tx{db->CompanionRepository.bump(db,"a")}
        assertEquals(1,core.queuedForRole("a").single().number)
        assertNull(core.reconcileWake())
    }
    @Test fun v26FullBackupWithoutContactColumnsRestoresOldLimitAndQuietHours():Unit=runBlocking{
        val target=fixture()
        val core=CompanionRepository(f.store)
        core.setPolicy("a",true,"test")
        val oldQuiet=QuietHours(true,1335,405)
        f.backup.export(null).use{export->
            val prefs=export.root["preferences"].asJsonObject
            listOf(ContactSchedule.CAP,ContactSchedule.WAKE,ContactSchedule.FOLLOW).forEach{prefs.remove(it)}
            prefs.addProperty(DailyPlanSettings.KEY,"0,600,5")
            prefs.addProperty(QuietHours.KEY,oldQuiet.encode())
            export.root["roles"].asJsonArray.forEach{v->
                val tables=v.asJsonObject["tables"].asJsonObject
                tables["companion_state"].asJsonArray.forEach{it.asJsonObject.remove("next_r")}
                tables["companion_opportunities"].asJsonArray.forEach{row->
                    for(name in listOf("kind","r_number","memory_id","local_minute","request_key","repeats"))row.asJsonObject.remove(name)
                }
            }
            val pack=pack(export)
            target.backup.commit(target.backup.preview(pack,"REPLACE"),true)
        }
        assertEquals("5",target.store.preference(ContactSchedule.CAP,""))
        assertEquals("0",target.store.preference(ContactSchedule.WAKE,""))
        assertEquals(oldQuiet.encode(),target.store.preference(QuietHours.KEY,""))
        assertTrue(CompanionRepository(target.store).queued().isEmpty())
    }
    @Test fun fullRestoreResumesOnlyFutureDefinitionsAndPreservesRSequence():Unit=runBlocking{
        val now=System.currentTimeMillis()
        val core=CompanionRepository(f.store){now}
        core.setPolicy("a",true,"test")
        f.repo.tx{db->
            ContactSchedule.add(db,"a","say",now-1000,"已经错过",ContactSchedule.allocate(db,"a"))
            ContactSchedule.add(db,"a","say",now+3600000,"准时见",ContactSchedule.allocate(db,"a"))
            ContactSchedule.add(db,"a","followup",now+600000,"临时追问")
        }
        val target=fixture()
        roundTrip(target,all=true)
        val role=target.store.friends().single{it.name=="合成甲"}.id
        val restored=CompanionRepository(target.store){now}
        assertEquals("awaiting_user_resume",restored.policy(role))
        assertTrue(restored.queuedForRole(role).isEmpty())
        restored.setPolicy(role,true,"test")
        val saved=restored.queuedForRole(role).single()
        assertEquals("准时见",saved.reason)
        assertEquals(2,saved.number)
        assertEquals(3,target.repo.tx{ContactSchedule.allocate(it,role)})
    }
    @Test fun dailyAgendaSurvivesBackupAsInactiveHistory()=runBlocking {
        val zone = java.time.ZoneId.systemDefault()
        val started = java.time.LocalDate.now(zone).plusDays(1).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        var now = started
        val core=CompanionRepository(f.store){now}
        core.setPolicy("a",true,"test")
        val q=QuietHours(false,1310,430)
        f.store.savePreference(QuietHours.KEY,q.encode())
        f.store.savePreference(ContactSchedule.CAP,"3")
        f.repo.tx{db->ContactSchedule.add(db,"a","remind",now+1800000,"昨天的话题",ContactSchedule.allocate(db,"a"))}
        val point=core.queued().single()
        for(all in listOf(false,true)){
            val target=fixture();roundTrip(target,all)
            val restored=CompanionRepository(target.store)
            assertTrue(restored.queued().isEmpty());assertNull(restored.reconcileWake())
            if(all)assertEquals("3",target.store.preference(ContactSchedule.CAP,""))
            if(all)assertEquals(q,QuietHours.decode(target.store.preference(QuietHours.KEY,"")))
        }
        now=point.notBefore
        val due=requireNotNull(core.claim(point.id,"test"))
        val text="刚想起你说的那首歌。\n\n我有点好奇后来怎么样了。"
        val sent = requireNotNull(core.conclude(due,"test",OpportunityDecision("send","接着昨天的话题",text),core.snapshot("a")){true})
        assertEquals(2,ChatBubbleSegments.forMessage(text,false).size)
        assertEquals(1,core.contactPace("a",now).streak)
        assertEquals(1,point.number)
        suspend fun reply(): Long {
            val id = turn("a", "嗯嗯好").user.id
            f.repo.tx { db -> db.execSQL("UPDATE messages SET created=? WHERE id=?", arrayOf(now, id)) }
            return id
        }
        suspend fun deleteMessage(id: Long) = f.repo.tx { db ->
            db.execSQL("INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,2,1)", arrayOf(id))
        }
        val replyId = reply()
        assertEquals(0, core.contactPace("a", now).streak)
        deleteMessage(replyId)
        assertEquals(1, core.contactPace("a", now).streak)
        val ledger=ChatLedger(f.store)
        assertTrue(core.contactHistory("a").any { it.id==sent })
        assertTrue(ledger.completedMessages("a").any { it.id==sent })
        core.forget("a",sent)
        assertFalse(core.contactHistory("a").any { it.id==sent })
        assertFalse(ledger.completedMessages("a").any { it.id==sent })
        assertTrue(f.store.messages().any { it.id==sent && it.text==text })
        deleteMessage(sent)
        assertEquals(0, core.contactPace("a", now).today)
        assertEquals(0, core.contactPace("a", now).streak)

    }

    @Test fun learningControlsAndDisputedNoteTravelWithRoleAndFullBackup()=runBlocking{
        val seed=LearningRecordsFixture(f.store)
        seed.now=System.currentTimeMillis()
        val turn=seed.proposeHabit()
        val learning=seed.core.learningRecords("a").single().state
        seed.core.controlLearning("a",learning.id,"pin")
        seed.core.controlLearning("a",learning.id,"pause")
        val ref=learning.source
        assertEquals(turn.userMessageId,ref.turnId)
        f.repo.tx{db->
            val proposal=JsonParser.parseString(db.rawQuery("SELECT proposal FROM companion_sources WHERE role=? AND source_id=?",arrayOf("a",ref.turnId.toString())).use{it.moveToFirst();it.getString(0)}).asJsonObject
            proposal.add("innerNote",Gson().toJsonTree(ReviewInnerNote("想一起读完这本书",seed.now)))
            db.execSQL("UPDATE companion_sources SET proposal=? WHERE role=? AND source_id=?",arrayOf<Any>(proposal.toString(),"a",ref.turnId))
        }
        assertTrue(seed.core.correctInnerNote(ref))
        for(all in listOf(false,true)){
            val target=fixture()
            val ids=roundTrip(target,all)
            val id=if(all)ids.first{restored->target.store.friends().first{it.id==restored}.name=="合成甲"} else ids.single()
            val core=CompanionRepository(target.store){seed.now}
            val restored=core.learningRecords(id).single().state
            assertTrue(restored.pinned);assertEquals("paused",restored.state);assertEquals("chat",restored.origin)
            assertNull(core.relationship(id).innerNote)
            val record=target.repo.read{db->db.rawQuery("SELECT proposal FROM companion_sources WHERE role=? AND source_id=?",arrayOf(id,restored.source.turnId.toString())).use{it.moveToFirst();Gson().fromJson(it.getString(0),ExperienceProposal::class.java)}}
            assertTrue(requireNotNull(record.innerNote).disputed)
            core.controlLearning(id,restored.id,"resume")
            assertEquals("已记牢",core.learningRecords(id).single().state.familiarity)
            core.forget(id,restored.source.turnId);assertTrue(core.learningRecords(id).isEmpty())
            target.backup.deleteRole(target.backup.previewRoleDeletion(id),true)
            assertEquals("",target.store.preference(LearningControls.key(id),""))
        }
    }
    @Test fun completeRoleRoundTripPreservesSourcesExamplesAssociationsAssets()=runBlocking{
        val other=fixture();val id=roundTrip(other).single();val memories=other.repo.memories(id);assertEquals(2,memories.size);assertTrue(memories.all{it.friendId==id&&it.evidence.all{e->e.source.characterId==id}})
        assertEquals(listOf("avatar.png","attachments/note.bin").sorted(),RoleAssets(other.repo).list(id).map{it.path}.sorted());assertArrayEquals(byteArrayOf(1,2,3,4),RoleAssets(other.repo).list(id).first{it.kind=="avatar"}.bytes)
        val prompts=RolePromptStore.decode(other.store.preference(RolePromptStore.key(id),""));assertEquals("合成语气",prompts.expression);assertTrue(prompts.examplesEnabled)
        assertTrue(other.store.preference("role-examples:$id","").contains("ACTIVE"));assertEquals(1,other.repo.read{MemoryAssociations(other.repo).read(it,id)}.size)
        val friend=other.store.friends().single{it.id==id}
        val reply=(CompanionPrompt.build(friend,prompts,emptyList(),"本轮独立问题") as PromptBuild.Ready).request.messages
        assertFalse(reply.any{"[语气示例]" in it.content})
        val userRows=reply.filter{it.role=="user"}
        assertEquals(1,userRows.size)
        val clockRow=reply[reply.indexOf(userRows.single())-1]
        assertTrue(clockRow.role=="system"&&clockRow.historyNote&&clockRow.turnContext&&clockRow.content.startsWith("[当前时间] "))
        assertEquals(listOf("本轮独立问题"),userRows.map{it.content})
        assertEquals(listOf(0),userRows.map{it.sourcePrefix})
        assertTrue(other.vault.list().isEmpty())
    }
    @Test fun fullBackupKeepsCustomThinkingAndLegacyDefaultPerRole()=runBlocking {
        f.store.updateRolePrompts("a"){it.copy(thinkingPrompt="说话前先理清头绪。",extra="旧聊天约定")}
        val target=fixture()
        roundTrip(target,all=true)
        val restored=target.store.friends().associateBy { it.name }
        suspend fun prompts(name:String):RolePrompts {
            val key=RolePromptStore.key(restored.getValue(name).id)
            return RolePromptStore.decode(target.store.preference(key,""))
        }
        assertEquals("说话前先理清头绪。",prompts("合成甲").thinkingPrompt)
        assertEquals("旧聊天约定",prompts("合成甲").extra)
        assertEquals("",prompts("合成乙").thinkingPrompt)
    }
    @Test fun roleReplaceOnlyTouchesExplicitTarget()=runBlocking{
        f.repo.tx { db ->
            for (role in listOf("a","b")) MemoryVectorStore.put(db,role,"memory","model","fingerprint",doubleArrayOf(1.0))
        }
        f.store.setPreference(ChatUnread.KEY_PREFIX+"b","99")
        val oldB=f.store.friends().first{it.id=="b"};val p=pack(f.backup.export("a"));assertTrue(runCatching{f.backup.preview(p,"REPLACE")}.isFailure)
        val plan=f.backup.preview(p,"REPLACE","b");assertTrue(runCatching{f.backup.commit(plan)}.isFailure);assertEquals(oldB,f.store.friends().first{it.id=="b"})
        f.backup.commit(plan,true);assertEquals(f.store.messagesFor("b").maxOf{it.id}.toString(),f.store.preference(ChatUnread.KEY_PREFIX+"b",""));assertEquals("2",f.store.preference(ChatUnread.KEY_PREFIX+"a",""));assertEquals(2,f.repo.memories("b").size);assertEquals(2,f.repo.memories("a").size);assertEquals("synthetic-key-original",f.vault.secret("service"))
        f.repo.read { db ->
            assertTrue(MemoryVectorStore.fingerprints(db,"b","model").isEmpty())
            assertEquals(mapOf("memory" to "fingerprint"),MemoryVectorStore.fingerprints(db,"a","model"))
        }
    }
    @Test fun resourcesLargerThanCursorWindowRoundTripWithoutBlobFailure()=runBlocking{
        val resource=ByteArray(3*1024*1024){((it*31+7)%251).toByte()}
        RoleAssets(f.repo).put("a",RoleAssets.Asset("attachments/large.bin","attachment","application/octet-stream",resource))
        assertArrayEquals(resource,RoleAssets(f.repo).list("a").single{it.path.endsWith("large.bin")}.bytes)
        val other=fixture();val id=roundTrip(other).single()
        assertEquals(RoleArchive.hash(resource),RoleArchive.hash(RoleAssets(other.repo).list(id).single{it.path.endsWith("large.bin")}.bytes))
    }
    @Test fun allWithKeysRestoresSettingsCredentialsAndResourcesWithoutCalls()=runBlocking{
        val other=fixture()
        other.store.add(listOf(Friend("old","旧角色","旧设定")),false)
        other.repo.tx { db -> MemoryVectorStore.put(db,"old","memory","model","fingerprint",doubleArrayOf(1.0)) }
        roundTrip(other,true,true)
        assertTrue(other.repo.read { db -> db.rawQuery("SELECT 1 FROM memory_vectors",null).use { !it.moveToFirst() } })
        assertEquals("synthetic-key-original",other.vault.secret("service"));assertEquals("service",other.vault.purposeId(ModelPurpose.CHAT));assertEquals("合成用户",other.store.preference("nickname",""))
        assertEquals(f.store.friends().size,other.store.friends().size);assertEquals(2,other.repo.read{db->db.rawQuery("SELECT count(*) FROM role_assets",null).use{it.moveToFirst();it.getInt(0)}})
        assertTrue(other.repo.read{db->db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name IN ('relationship_state','relationship_history','relationship_jobs')",null).use{!it.moveToFirst()}})
    }
    @Test fun independentOutputBudgetsRoundTripAndLegacyBackupStillInherits()=runBlocking{
        val separate=config().copy(contextTokens=65536,outputTokens=4096,memoryOutputTokens=16384)
        f.vault.save(separate,"synthetic-key-original")
        val target=fixture();roundTrip(target,true,true)
        assertEquals(separate,target.vault.list().single());assertEquals(16384,target.vault.list().single().memoryOutputLimit())
        val legacy=f.backup.export(null,true,pw())
        legacy.root["models"].asJsonArray[0].asJsonObject["config"].asJsonObject.remove("memoryOutputTokens")
        val oldTarget=fixture();val p=pack(legacy)
        oldTarget.backup.commit(oldTarget.backup.preview(p,"REPLACE"),true,password=pw())
        val old=oldTarget.vault.list().single()
        assertEquals(65536,old.contextTokens);assertEquals(4096,old.outputTokens);assertEquals(4096,old.memoryOutputLimit())
    }
    @Test fun replyModeRestoresAndMissingLegacyFieldDefaultsToStreaming()=runBlocking {
        val saved=config().copy(streamReplies=false)
        f.vault.save(saved,"synthetic-key-original")
        val restored=fixture()
        roundTrip(restored,true,true)
        assertEquals(saved,restored.vault.list().single())
        val export=f.backup.export(null,true,pw())
        val config=export.root["models"].asJsonArray[0].asJsonObject["config"].asJsonObject
        assertFalse(config["streamReplies"].asBoolean)
        config.addProperty("streamReplies","false")
        assertTrue(runCatching { f.backup.preview(pack(export),"REPLACE") }.isFailure)
        config.remove("streamReplies")
        val legacy=fixture()
        legacy.backup.commit(legacy.backup.preview(pack(export),"REPLACE"),true,password=pw())
        assertTrue(legacy.vault.list().single().streamReplies)
    }
    @Test fun invalidMemoryBudgetIsRejectedBeforeRestoreChangesAnything()=runBlocking{
        val export=f.backup.export(null,true,pw())
        export.root["models"].asJsonArray[0].asJsonObject["config"].asJsonObject.addProperty("memoryOutputTokens",-1)
        val before=f.vault.stamp();val friends=f.store.friends()
        assertTrue(runCatching{f.backup.preview(pack(export),"REPLACE")}.isFailure)
        assertEquals(before,f.vault.stamp());assertEquals(friends,f.store.friends())
    }
    @Test fun noKeysExportNeverContainsFakeSecretAndExactEndpointRetainsLocalKey()=runBlocking{
        val export=f.backup.export(null,false);assertFalse(export.root.toString().contains("synthetic-key-original"))
        val other=fixture();other.vault.save(config(),"synthetic-destination-key")
        val p=pack(export);other.backup.commit(other.backup.preview(p,"REPLACE"),true)
        assertEquals("synthetic-destination-key",other.vault.secret("service"))
    }
    @Test fun endpointChangeNeverRebindsExistingKey()=runBlocking{
        val other=fixture();other.vault.save(config(endpoint="https://other.invalid/v1"),"synthetic-keep-local")
        roundTrip(other,true,false)
        assertEquals("",other.vault.secret("service"));val retained=other.vault.list().single{it.baseUrl=="https://other.invalid/v1"};assertEquals("synthetic-keep-local",other.vault.secret(retained.id));assertNotEquals(retained.id,other.vault.purposeId(ModelPurpose.CHAT))
    }
    @Test fun allAddOnlyImportsRolesAndKeepsSettingsAndCredentials()=runBlocking{
        val other=fixture();other.store.setPreference("nickname","原昵称");other.vault.save(config(endpoint="https://keep.invalid/v1"),"synthetic-local")
        val p=pack(f.backup.export(null,true,pw()));val before=other.store.friends().size;other.backup.commit(other.backup.preview(p,"ADD"))
        assertEquals(before+f.store.friends().size,other.store.friends().size);assertEquals("原昵称",other.store.preference("nickname",""));assertEquals("synthetic-local",other.vault.secret("service"));assertEquals("https://keep.invalid/v1",other.vault.list().single().baseUrl)
    }
    @Test fun cancelledAndFailedRestoreKeepDatabaseAndVaultAtomic()=runBlocking{
        val p=pack(f.backup.export(null,true,pw()));val plan=f.backup.preview(p,"REPLACE");val friends=f.store.friends();val before=f.vault.stamp()
        val lease=ChatAttemptLease();lease.cancel();assertTrue(runCatching{f.backup.commit(plan,true,lease,password=pw())}.isFailure)
        assertTrue(runCatching{f.backup.commit(plan,true,checkpoint={error("synthetic transaction interruption")},password=pw())}.isFailure)
        assertEquals(friends,f.store.friends());assertEquals(before,f.vault.stamp());assertEquals("synthetic-key-original",f.vault.secret("service"))
    }
    @Test fun fullReplaceClearsOnlyQizhiSessionAndKeepsBackupExportClean()=runBlocking{
        val target=fixture()
        val seed=QizhiStoredSession("conv-old",3,listOf(
            QizhiChatMessage.User(1,"合成旧栖枝问题"),
            QizhiChatMessage.Assistant(2,"合成旧栖枝回答",actions=listOf(QizhiAction.OPEN_GUIDE)),
        ))
        val targetSession=QizhiSessionStore(context,target.store,target.name)
        targetSession.save(seed)
        assertNotNull(targetSession.load())
        val sourceSession=QizhiSessionStore(context,f.store,f.name)
        sourceSession.save(seed)
        val exported=f.backup.export(null,false).use{export->
            assertFalse(export.root.toString().contains("合成旧栖枝问题"))
            assertTrue(export.files.keys.none{"qizhi-session" in it})
            pack(export)
        }
        val roleAPackage=pack(f.backup.export("a"))
        val addedId=target.backup.commit(target.backup.preview(roleAPackage,"ADD")).single()
        assertNotNull("add import must keep the steward session",targetSession.load())
        val singlePlan=target.backup.preview(roleAPackage,"REPLACE",addedId)
        target.backup.commit(singlePlan,true)
        assertNotNull("single role replacement must keep the steward session",targetSession.load())
        val cancelledLease=ChatAttemptLease();cancelledLease.cancel()
        assertTrue(runCatching{target.backup.commit(target.backup.preview(exported,"REPLACE"),true,cancelledLease)}.isFailure)
        assertNotNull("failed full restore must keep the steward session",targetSession.load())
        val generationBefore=target.store.preference(target.vault.generationKey,"")
        target.backup.commit(target.backup.preview(exported,"REPLACE"),true)
        assertTrue(target.store.preference(target.vault.generationKey,"")!=generationBefore)
        assertFalse(QizhiSessionStore.fileIn(context.noBackupFilesDir,target.store.databaseFileName,target.name).exists())
        assertNull(targetSession.load())
        target.backup.export(null,false).use{export->
            assertFalse(export.root.toString().contains("合成旧栖枝问题"))
            assertTrue(export.files.keys.none{"qizhi-session" in it})
        }
    }
    @Test fun fullReplaceKeepsEpochWhenSqliteRejectsPublication()=runBlocking {
        val plan=f.backup.preview(pack(f.backup.export(null,false)),"REPLACE")
        val friends=f.store.friends()
        val generation=f.store.preference(f.vault.generationKey,"")
        val epoch=AppMutationGate.epoch()
        f.store.writableDatabase.execSQL("""CREATE TRIGGER reject_generation BEFORE INSERT ON preferences
            WHEN NEW.key='${f.vault.generationKey}' BEGIN SELECT RAISE(ABORT,'reject publication'); END""")
        val failure=runCatching{f.backup.commit(plan,true)}.exceptionOrNull()
        assertTrue(failure.toString(),failure is android.database.sqlite.SQLiteConstraintException)
        assertEquals(epoch,AppMutationGate.epoch())
        assertEquals(friends,f.store.friends())
        assertEquals(generation,f.store.preference(f.vault.generationKey,""))
    }
    @Test fun fullReplacePublishesEpochAndFinishesVaultAfterStickerCleanupFails()=runBlocking {
        val plan=f.backup.preview(pack(f.backup.export(null,false)),"REPLACE")
        val db=f.store.writableDatabase
        db.execSQL("INSERT INTO sticker_assets VALUES(?,?,?,?,?,?)",arrayOf<Any>("0".repeat(64),"image/png",1,1,1,1))
        db.execSQL("""CREATE TRIGGER reject_collection BEFORE DELETE ON sticker_assets
            BEGIN SELECT RAISE(ABORT,'reject collection'); END""")
        val epoch=AppMutationGate.epoch()
        val version=ModelVaultCache.version(f.name)
        val roles=f.backup.commit(plan,true)
        assertEquals(epoch+1,AppMutationGate.epoch())
        assertEquals(roles.toSet(),f.store.friends().map{it.id}.toSet())
        assertTrue(roles.none{it=="a" || it=="b"})
        assertTrue(ModelVaultCache.version(f.name)>version)
        assertEquals(1,db.rawQuery("SELECT count(*) FROM sticker_assets",null).use{it.moveToFirst();it.getInt(0)})
    }
    @Test fun unrelatedChangesLeaveSingleRolePreviewsValidAndContentChangesAreRejected()=runBlocking{
        val p=pack(f.backup.export("a"));val plan=f.backup.preview(p,"ADD");f.store.setPreference("nickname","新昵称");turn("b","预览期间收到的其他角色原话");assertEquals(1,f.backup.commit(plan).size)
        val replace=f.backup.preview(p,"REPLACE","a");turn("b","其他角色的新消息");assertEquals(listOf("a"),f.backup.commit(replace,true))
        val stale=f.backup.preview(p,"REPLACE","a");turn("a","目标角色的新消息");assertTrue(runCatching{f.backup.commit(stale,true)}.isFailure)
        val next=f.backup.preview(p,"ADD");p.roles[0].asJsonObject["character"].asJsonObject.addProperty("name","外部原包变化")
        assertNotEquals("外部原包变化",next.pack.roles[0].asJsonObject["character"].asJsonObject["name"].asString)
        next.pack.roles[0].asJsonObject["character"].asJsonObject.addProperty("name","篡改预览副本");assertTrue(runCatching{f.backup.commit(next)}.isFailure)
    }
    @Test fun crossRoleBatchAndCandidateInjectionRejectedBeforeWriting()=runBlocking{
        val before=f.store.friends()
        for(kind in 0..1){val export=f.backup.export("a");val tables=export.root["roles"].asJsonArray[0].asJsonObject["tables"].asJsonObject
            if(kind==0){tables["memory_operations"].asJsonArray.add(JsonObject().apply{addProperty("batch_id","external-other-role-batch");addProperty("op_key","malicious");addProperty("json","{}");addProperty("digest","fake");add("result_id",JsonNull.INSTANCE);add("result_version",JsonNull.INSTANCE)})}
            else tables["candidate_injections"].asJsonArray[0].asJsonObject.addProperty("candidate_id","external-other-role-candidate")
            assertTrue(runCatching{f.backup.preview(pack(export),"ADD")}.isFailure)
        }
        assertEquals(before,f.store.friends())
    }
    @Test fun pendingChatIsRestoredAsInterruptedNotResumed()=runBlocking{
        ChatLedger(f.store).begin("a","尚未完成的合成消息","service");val other=fixture();val id=roundTrip(other).single()
        assertTrue(ChatLedger(other.store).all().filter{it.friendId==id}.none{it.state==TurnState.PENDING});assertTrue(other.store.messages().any{it.friendId==id&&it.text=="尚未完成的合成消息"})
    }
    @Test fun importedFailedBatchIsArchivedAndCannotReplayOrBlockNewBatches()=runBlocking{
        val batches=MemoryBatchRepository(f.repo);val work=batches.prepare("a",f.repo.sources("a"),"synthetic-stamp")
        batches.beginAttempt(work,"synthetic");batches.fail(work,"FORMAT")
        val other=fixture();val id=roundTrip(other).single();val restored=MemoryBatchRepository(other.repo)
        assertNull(restored.pending(id));val history=other.repo.read{db->db.rawQuery("SELECT state,json FROM memory_batches WHERE friend_id=?",arrayOf(id)).use{it.moveToFirst();it.getString(0) to MemoryWork.from(JSONObject(it.getString(1)))}}
        assertEquals("ARCHIVED",history.first);assertTrue(history.second.existingVersions.keys.all{key->other.repo.memories(id).any{it.id==key}})
        repeat(2){val l=ChatLedger(other.store);if(it>0){val t=l.begin(id,"新的合成原话","unused");check(l.finish(t.id,1,"新的合成回复。"))}
            val pending=other.repo.sources(id,other.repo.cursor(id));val next=restored.prepare(id,pending,"synthetic-new");restored.beginAttempt(next,"new-session");restored.complete(next,emptySet(),0,next.id);assertNull(restored.pending(id))
        }
    }
    /** 「内部判断提示」删掉后，旧全部备份和旧角色包里多出的 internalPrompt/internalEnabled/thinkingNone 仍能导入，只是不再使用。 */
    @Test fun oldBackupsWithRetiredInternalPromptFieldsStillImport()=runBlocking{
        val key=RolePromptStore.key("a");val raw=JSONObject(f.store.preference(key,"{}")).put("internalPrompt","旧的内部规则").put("internalEnabled",true).put("thinkingNone",false)
        f.store.setPreference(key,raw.toString())
        val other=fixture();val id=roundTrip(other).single()
        val restored=RolePromptStore.decode(other.store.preference(RolePromptStore.key(id),""))
        assertEquals(RolePromptStore.decode(raw.toString()),restored)
        val sent=(CompanionPrompt.build(other.store.friends().first{it.id==id},restored,emptyList(),"hi") as PromptBuild.Ready).request.messages
        assertFalse(sent.any{"内部判断提示" in it.content||"旧的内部规则" in it.content})
        val old=RoleArchiveRepository(f.store);val root=old.export("a",true)
        root["prompts"].asJsonObject.apply{addProperty("internalPrompt","旧的内部规则");addProperty("internalEnabled",true);addProperty("thinkingNone",false)}
        val p=BackupArchive.read(ByteArrayOutputStream().also{RoleArchive.write(root,it)}.toByteArray().inputStream())
        val count=f.store.friends().size;old.commit(old.preview(p.legacy!!,null));assertEquals(count+1,f.store.friends().size)
    }
    @Test fun legacyPackageStillRecognizedAndImportable()=runBlocking{
        val old=RoleArchiveRepository(f.store);val bytes=ByteArrayOutputStream().also{RoleArchive.write(old.export("a",true),it)}.toByteArray();val p=BackupArchive.read(bytes.inputStream());assertNotNull(p.legacy)
        val count=f.store.friends().size;old.commit(old.preview(p.legacy!!,null));assertEquals(count+1,f.store.friends().size)
    }
    @Test fun schemaFourUpgradeAddsResourceStorageWithoutChangingData()=runBlocking{
        val other=fixture();other.store.add(listOf(Friend("existing","合成旧角色","升级夹具")),false);other.store.writableDatabase.execSQL("DROP TABLE role_assets");other.store.writableDatabase.version=4;other.store.close()
        val reopened=Store(context,"${other.name}.db");try{assertEquals("existing",reopened.friends().single().id);RoleAssets(ProcessingRepository(reopened)).put("existing",RoleAssets.Asset("avatar.png","avatar","image/png",byteArrayOf(1)))}finally{reopened.close()}
    }
    @Test fun deletingOneRoleClearsAllItsDataAndKeepsOtherRoleAndGlobalConfig()=runBlocking{
        val beforeOther=f.backup.export("b").root.toString();val vault=f.vault.stamp()
        val plan=f.backup.previewRoleDeletion("a")
        f.backup.deleteRole(plan,true)
        assertEquals("",f.store.preference(ChatUnread.KEY_PREFIX+"a",""))
        assertEquals(listOf("b"),f.store.friends().map{it.id})
        assertEquals(beforeOther,f.backup.export("b").root.toString());assertEquals(vault,f.vault.stamp())
        assertEquals("合成用户",f.store.preference("nickname",""))
        assertTrue(f.repo.memories("a").isEmpty());assertTrue(f.store.messages().none{it.friendId=="a"})
        assertTrue(f.repo.read{db->db.rawQuery("PRAGMA foreign_key_check",null).use{!it.moveToFirst()}})
        assertEquals("",f.store.preference(RolePromptStore.key("a"),""));assertEquals("",f.store.preference("role-examples:a",""))
        assertTrue(RoleAssets(f.repo).list("a").isEmpty())
    }
    @Test fun cancelledFailedOrStaleDeletionCannotPartlyRemoveRole()=runBlocking{
        val before=f.backup.export("a").root.toString();val plan=f.backup.previewRoleDeletion("a")
        assertTrue(runCatching{f.backup.deleteRole(plan,false)}.isFailure)
        val cancelled=ChatAttemptLease();cancelled.cancel()
        assertTrue(runCatching{f.backup.deleteRole(plan,true,cancelled)}.isFailure)
        assertTrue(runCatching{f.backup.deleteRole(plan,true){error("synthetic transaction failure")}}.isFailure)
        assertEquals(before,f.backup.export("a").root.toString())
        f.store.updateRolePrompts("a"){it.copy(expression="变更后的合成表达")}
        assertTrue(runCatching{f.backup.deleteRole(plan,true)}.isFailure)
        assertTrue(f.store.friends().any{it.id=="a"})
    }
    @Test fun lateDeletedRoleReplyFailsWhileOtherRoleInflightReplyCanFinish()=runBlocking{
        val ledger=ChatLedger(f.store);val a=ledger.begin("a","合成在途甲","service");val b=ledger.begin("b","合成在途乙","service")
        val epoch=AppMutationGate.epoch();f.backup.deleteRole(f.backup.previewRoleDeletion("a"),true)
        assertEquals(epoch,AppMutationGate.epoch());assertFalse(ledger.finish(a.id,1,"不应出现的迟到回复"))
        assertTrue(ledger.finish(b.id,1,"其他角色正常完成"));assertTrue(f.store.messages().any{it.friendId=="b"&&it.text=="其他角色正常完成"})
        assertTrue(runCatching{f.store.updateRolePrompts("a"){it.copy(expression="迟到写入")}}.isFailure)
        assertEquals("",f.store.preference(RolePromptStore.key("a"),""))
    }
    @Test fun lateEmbeddingResultCannotRecreateDeletedRoleCache()=runBlocking{
        f.vault.setPurpose(ModelPurpose.EMBEDDING,"service")
        val started=CompletableDeferred<Int>();val reply=CompletableDeferred<List<DoubleArray>>()
        val index=MemoryVectorIndex(f.repo,ModelAccess(f.vault),object:MemoryEmbeddingClient{
            override suspend fun embed(credential:ModelCredential,texts:List<String>,timeout:Int):List<DoubleArray>{started.complete(texts.size);return reply.await()}
        })
        val work=async(Dispatchers.Default){index.index("a")}
        val count=withTimeout(5000){started.await()}
        f.backup.deleteRole(f.backup.previewRoleDeletion("a"),true)
        reply.complete(List(count){doubleArrayOf(1.0,0.5)})
        withTimeout(5000){work.await()}
        assertEquals("",f.store.preference("memory-vectors-v1:a",""));assertTrue(f.store.friends().none{it.id=="a"})
    }
    @Test fun fullBackupCarriesTheRecallMarkerAndRestoreNeverReopensRecall()=runBlocking{
        val marker=MemoryForgetting.RECALL_DEFAULT_MIGRATED
        assertEquals("新库建好就带着迁移标记","true",f.store.preference(marker,""))
        f.repo.saveMemoryRules(MemoryRules(proactiveRecall=false))
        // 平常用着就会有的显示回执、关系缓存和核心记忆挑选，也不能让全部备份停下。
        val turnId=ChatLedger(f.store).all().first{it.friendId=="a"}.id
        f.store.setPreference("chat_tool_display:$turnId","[]");f.store.setPreference("relationship-cache:a","head");f.store.setPreference("relationship-cache:a:feeling","{}");f.store.setPreference("memory-core-set:a","[]")
        val export=f.backup.export(null,false)
        assertEquals("全部备份不再因这个标记停下，并把它当全局设置带走","true",export.root["preferences"].asJsonObject[marker].asString)
        val other=fixture();other.backup.commit(other.backup.preview(pack(export),"REPLACE"),true)
        assertEquals("true",other.store.preference(marker,""));assertFalse("恢复后主动回想保持关闭",other.repo.memoryRules().first.proactiveRecall)
        // 没带标记的旧备份恢复后也补上标记，迁移不会再把主动回想打开。
        export.root["preferences"].asJsonObject.remove(marker)
        val old=fixture();old.store.writableDatabase.delete("preferences","key=?",arrayOf(marker))
        old.backup.commit(old.backup.preview(pack(export),"REPLACE"),true)
        assertEquals("true",old.store.preference(marker,""));assertFalse(old.repo.memoryRules().first.proactiveRecall)
    }
    private fun pills(turn:String):List<ChatToolActivity> {
        val saved=ChatToolActivity("pill-1",1,"嗯…我记住了","success","先写的一句",kind=ChatToolActivity.WRITE,tool="agent_memory_update",reasoningAt=3,reasoningKnown=true,operation="op-1",memoryId="memory-a")
        val read=ChatToolActivity("pill-2",1,"让我想一想","success",kind=ChatToolActivity.READ,tool="agent_recall_search")
        val running=ChatToolActivity("pill-3",1,"让我查一下聊天记录","running",kind=ChatToolActivity.READ,tool="agent_history_search")
        return listOf(saved,read,running).onEach{ChatToolJournal.put(f.store.writableDatabase,turn,it)}
    }
    @Test fun oldRoundToolPillsTravelWithTheBackupAndShowAfterRestore()=runBlocking{
        val turn=ChatLedger(f.store).all().first{it.friendId=="a"}
        val (saved,read,running)=pills(turn.id)
        // 全部备份、覆盖恢复：轮次和记忆都换了新编号，胶囊跟着轮次回来，记忆链接跟着记忆走。
        val other=fixture();other.backup.commit(other.backup.preview(pack(f.backup.export(null,false)),"REPLACE"),true)
        val id=other.store.friends().single{it.name=="合成甲"}.id
        val restored=ChatToolJournal.read(other.store.readableDatabase,ChatLedger(other.store).all().single{it.friendId==id}.id)
        val memory=other.repo.memories(id).single{it.text=="合成事实"}.id
        assertEquals(listOf(saved.copy(memoryId=memory),read,running.copy(state="unknown",detail="本轮已结束，操作结果未确认")),restored)
        assertTrue("恢复后已记下的胶囊照常能点开",restored.first().canOpenMemory)
        // 单个角色备份新增进来也一样带回。
        val third=fixture();val added=third.backup.commit(third.backup.preview(pack(f.backup.export("a")),"ADD")).single()
        assertEquals(3,ChatToolJournal.read(third.store.readableDatabase,ChatLedger(third.store).all().single{it.friendId==added}.id).size)
        // 关系缓存、核心挑选这些能重算的仍不进备份。
        f.store.setPreference("relationship-cache:a","head");f.store.setPreference("memory-core-set:a","[]")
        f.store.setPreference("memory-vectors-v1:a","x".repeat(3*1024*1024))
        val keys=f.backup.export(null,false).root["roles"].asJsonArray.flatMap{it.asJsonObject["preferences"].asJsonObject.keySet()}
        assertTrue(ChatToolJournal.key(turn.id) in keys);assertTrue(keys.none{it.startsWith("relationship-cache:")||it.startsWith("memory-core-set:")})
    }
    @Test fun replaceClearsOnlyTargetVoiceAndStartsAtTheRestoredWatermark()=runBlocking{
        val turn=turn()
        val voice=BreezeVoiceAccount(context)
        val prefs=context.getSharedPreferences("breezeblue-roles",android.content.Context.MODE_PRIVATE)
        val target="replace-target"
        f.store.add(listOf(Friend(target,"旧角色","测试")),false)
        voice.enable(target,true)
        prefs.edit().putString("voice:old:$target","fixture").putString("blocked:old:$target","fixture").apply()
        try{
            val plan=f.backup.preview(pack(f.backup.export("a")),"REPLACE",target)
            f.backup.commit(plan,true)
            assertFalse(voice.enabled(target));assertFalse(prefs.contains("voice:old:$target"));assertFalse(prefs.contains("blocked:old:$target"))
            assertTrue(f.store.messagesFor(target).any{it.text==turn.user.text})
            assertEquals(f.store.messagesFor(target).maxOf{it.id}.toString(),f.store.preference(ChatUnread.KEY_PREFIX+target,""))
        }finally{voice.clearRole(target)}
    }
    @Test fun unknownPreferenceStillBlocksExportWithOversizedCache()=runBlocking{
        f.store.setPreference("relationship-cache:a","x".repeat(3*1024*1024))
        f.store.setPreference("unclassified-setting","value")
        assertTrue(runCatching{f.backup.export()}.exceptionOrNull()?.message.orEmpty().contains("尚未分类"))
    }
    @Test fun aTamperedToolPillIsRejectedBeforeRestoreWrites()=runBlocking{
        val turn=ChatLedger(f.store).all().first{it.friendId=="a"};pills(turn.id)
        val export=f.backup.export("a")
        export.root["roles"].asJsonArray[0].asJsonObject["preferences"].asJsonObject.addProperty(ChatToolJournal.key(turn.id),"""[{"id":"x","attempt":1,"title":"让我想一想","state":"running","extra":true}]""")
        val other=fixture();val before=other.store.friends()
        assertTrue(runCatching{other.backup.preview(pack(export),"ADD")}.isFailure)
        assertEquals(before,other.store.friends())
    }

    @Test fun phaseTwoCopiesEventsWithRemappedProofAndPortableCorrection():Unit=runBlocking {
        val turn=ChatLedger(f.store).begin("a","明天要带小猫复诊","test")
        val core=CompanionRepository(f.store)
        val ref=core.sourceFor(turn);assertTrue(ChatLedger(f.store).finish(turn.id,1,"好"))
        val at=System.currentTimeMillis()
        fun event(id:String,slot:Int,text:String)=InnerEvent(id,"one",slot,"thought","care","create",null,null,"model",null,text,at,at,
            listOf(InnerEvidence(ref,RelationshipBackup.hash("明天要带小猫复诊"))))
        f.repo.tx{db->
            InnerEvents.insert(db,"a",event("open",1,"挂念小猫"))
            InnerEvents.insert(db,"a",event("private",2,"绝不能出现在备份的错误推断"))
            InnerEvents.insert(db,"a",event("mood",0,"等小猫回来").copy(kind="atmosphere",topic=null,op="set",tone=null))
        }
        assertTrue(core.editInner("a","private","correct"))
        for(all in listOf(false,true)){
            val target=fixture()
            f.backup.export(if(all)null else "a").use{assertFalse(it.root.toString().contains("绝不能出现在备份的错误推断"))}
            roundTrip(target,all)
            val role=target.store.friends().single{it.name=="合成甲"}.id
            val state=CompanionRepository(target.store).innerWorld(role)
            assertEquals("等小猫回来",state.atmosphere?.line);assertNull(state.atmosphere?.tone)
            assertEquals("挂念小猫",state.thoughts.single().line);assertNotEquals("open",state.thoughts.single().id)
            assertEquals(role,state.thoughts.single().evidence.single().ref.characterId)
            assertEquals("明天要带小猫复诊",target.store.message(state.thoughts.single().evidence.single().ref.turnId)?.text)
            target.repo.read{db->assertEquals(1,android.database.DatabaseUtils.longForQuery(db,"SELECT count(*) FROM inner_events WHERE role=? AND op='correct'",arrayOf(role)).toInt())}
        }
    }

    private data class BubbleTurn(val source:SourceDialogue,val turnId:String,val assistantId:Long,val body:String,val layout:String,val parts:List<ReplyPart>)
    private suspend fun seedBubbleTurn():BubbleTurn {
        val ledger=ChatLedger(f.store)
        val parts=listOf(ReplyPart("第一段气泡。",false),ReplyPart("第二段气泡。",false))
        val body=OrderedChatReply.body(parts);val layout=OrderedChatReply.encode(parts)
        val t=ledger.begin("a","带两个气泡的原话","service")
        assertTrue(ledger.finishWithMemory(t.id,t.attempt,body,onCompleted={db->OrderedChatReply.save(db,t.id,layout)}))
        val dialogue=f.repo.sources("a").last()
        val assistant=requireNotNull(dialogue.assistant)
        val evidence=MemoryEvidence(dialogue.source,"assistant",assistant.text,assistant.text,assistant.created,dialogue.zone)
        f.repo.tx{db->f.repo.saveMemory(db,StoredMemory("memory-assistant-evidence","a",MemoryCategory.STATE_FACT,"基于助手旧回复",
            evidence=listOf(evidence),about=MemoryAbout.BOTH))}
        return BubbleTurn(dialogue,t.id,assistant.id,body,layout,parts)
    }
    private suspend fun legacyArchiveRoundTrip() {
        val old=RoleArchiveRepository(f.store);val root=old.export("a",true)
        val pkg=RoleArchive.read(ByteArrayOutputStream().also{RoleArchive.write(root,it)}.toByteArray().inputStream())
        val other=fixture();val repo=RoleArchiveRepository(other.store)
        repo.commit(repo.preview(pkg,null))
        assertEquals(1,other.store.friends().size)
    }

    @Test fun partialBubbleEditWithStaleAssistantEvidenceSurvivesBackupAndLegacyArchive()=runBlocking {
        val data=seedBubbleTurn()
        val changes=SourceChanges(f.repo)
        val plan=changes.previewChatBubbleDeletion(f.store.message(data.assistantId)!!,1,"text",data.layout)
        changes.confirmChatDeletion(plan,false)
        assertFalse(f.store.message(data.assistantId)!!.text.contains("第二段气泡"))
        val memory=f.repo.memories("a").single{it.id=="memory-assistant-evidence"}
        assertFalse("原地部分删气泡后旧助手证据记忆应失效",memory.valid)
        val target=fixture()
        roundTrip(target,all=true)
        val restored=target.store.friends().single{it.name=="合成甲"}.id
        val restoredMemory=target.repo.memories(restored).single{it.text=="基于助手旧回复"}
        assertFalse(restoredMemory.valid)
        legacyArchiveRoundTrip()
    }

    @Test fun regeneratedSuccessWithNewAssistantIdSurvivesBackupAndLegacyArchive()=runBlocking {
        val data=seedBubbleTurn()
        val changes=SourceChanges(f.repo)
        val preview=changes.previewRegeneration(f.store.message(data.assistantId)!!)
        changes.confirmRegeneration(preview,false,"service")
        val newAssistant=f.repo.tx{db->
            val id=db.insertOrThrow("messages",null,ContentValues().apply{
                put("friend_id","a");put("body","重生成成功回复");put("mine",0);put("created",System.currentTimeMillis()+5000)
            })
            db.execSQL("UPDATE chat_turns SET state='COMPLETED',assistant_message_id=?,error_code=NULL WHERE id=?",arrayOf<Any>(id,data.turnId))
            id
        }
        assertNotEquals(data.assistantId,newAssistant)
        val target=fixture();roundTrip(target,all=true)
        val restored=target.store.friends().single{it.name=="合成甲"}.id
        assertTrue(target.store.messages().any{it.friendId==restored&&it.text=="重生成成功回复"})
        assertTrue(target.repo.memories(restored).any{it.text=="基于助手旧回复"&&!it.valid})
        legacyArchiveRoundTrip()
    }

    @Test fun regeneratedFailureWithoutAssistantSurvivesBackupAndLegacyArchive()=runBlocking {
        val data=seedBubbleTurn()
        val changes=SourceChanges(f.repo)
        val preview=changes.previewRegeneration(f.store.message(data.assistantId)!!)
        changes.confirmRegeneration(preview,false,"service")
        f.repo.tx{db->db.execSQL("UPDATE chat_turns SET state='FAILED',error_code='NETWORK',assistant_message_id=NULL WHERE id=?",arrayOf(data.turnId))}
        val target=fixture();roundTrip(target,all=true)
        val restored=target.store.friends().single{it.name=="合成甲"}.id
        assertTrue(ChatLedger(target.store).all().any{it.friendId==restored&&it.state==TurnState.FAILED})
        assertTrue(target.repo.memories(restored).any{it.text=="基于助手旧回复"&&!it.valid})
        legacyArchiveRoundTrip()
    }

    @Test fun pausedSummarySurvivesBackupRestoreAndKeepsContinuePrompt()=runBlocking {
        f.repo.saveMemoryRules(MemoryRules(adaptiveContext=true))
        val batches=MemoryBatchRepository(f.repo)
        batches.markPaused("a")
        assertEquals("1",f.store.preference(MemoryBatchRepository.PAUSE_PREFIX+"a",""))
        val export=f.backup.export(null,false)
        export.use { out->
            val role=out.root["roles"].asJsonArray.map{it.asJsonObject}.single{it["character"].asJsonObject["id"].asString=="a"}
            assertEquals("1",role["preferences"].asJsonObject[MemoryBatchRepository.PAUSE_PREFIX+"a"].asString)
        }
        val target=fixture();roundTrip(target,all=true)
        val restored=target.store.friends().single{it.name=="合成甲"}.id
        val targetBatches=MemoryBatchRepository(target.repo)
        assertTrue(targetBatches.paused(restored))
        assertEquals("1",target.store.preference(MemoryBatchRepository.PAUSE_PREFIX+restored,""))
        val rules=target.repo.memoryRules().first
        assertTrue(rules.adaptiveContext)
        val guard=ChatSummaryGuard.evaluate(rules,70,null,summarizing=false,hasUnacknowledgedReview=false,showRunning=false,paused=true,needsSummary=true)
        assertEquals(ChatSummaryGuard.State.Warning,guard.state)
        assertEquals("继续总结",guard.primary)
        val probeScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        try{
            var calls=0
            val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;return TextChatResult.Success("不应自动总结")}}
            val run=MemoryEngine(probeScope,target.repo,ModelAccess(target.vault),client,{}).ensureRoom(restored,historyBudget=128000)
            assertFalse(run.success);assertEquals("MANUAL_RETRY",run.code);assertEquals(0,calls)
        }finally{probeScope.cancel()}

        val singleTarget=fixture()
        val p=pack(f.backup.export("a"))
        singleTarget.backup.commit(singleTarget.backup.preview(p,"ADD"),false)
        val singleRole=singleTarget.store.friends().single().id
        assertTrue(MemoryBatchRepository(singleTarget.repo).paused(singleRole))
        assertEquals("1",singleTarget.store.preference(MemoryBatchRepository.PAUSE_PREFIX+singleRole,""))

        val tampered=f.backup.export("a")
        tampered.use{out->
            val role=out.root["roles"].asJsonArray[0].asJsonObject
            role["preferences"].asJsonObject.addProperty(MemoryBatchRepository.PAUSE_PREFIX+"a","1700000000000")
            assertTrue(runCatching{f.backup.preview(pack(out),"ADD")}.isFailure)
        }
    }

}
