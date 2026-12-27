package app.lianxu.independent

import java.time.Instant
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*

class ImmediateMemoryEvidenceTest {
    private fun proof(id:Long,text:String,at:String="2026-11-14T15:00:00Z",zone:String="Asia/Shanghai",role:String="role")=
        MemoryEvidence(SourceRef(role,id,1),"user",text,text,Instant.parse(at).toEpochMilli(),zone)
    private val birthday=proof(1,"我的生日是5月20日")
    private val confirmation=proof(3,"确认，记住吧","2026-11-16T15:00:00Z")
    private fun wire(p:MemoryEvidence,role:String="user")=WireMessage(role,p.snapshot,sourceMessageId=p.source.turnId.toString())
    private fun args(alias:String="S2",text:String="我的生日是5月20日",time:String?="5月20日",type:String?="birthday")=
        JSONObject().put("op","add").put("content",text).put("category","STATE_FACT").put("about","USER").put("evidence",org.json.JSONArray().put(alias)).apply{
            time?.let{put("time_text",it)};type?.let{put("date_type",it)}
        }
    private fun aliases(vararg previous:MemoryEvidence)=ImmediateMemoryEvidence.aliases(confirmation,previous.toList(),previous.map{wire(it)}+WireMessage("user",confirmation.snapshot))
    private fun rejected(code:String,block:()->Unit){assertEquals(code,(runCatching(block).exceptionOrNull() as? ProcessingRejected)?.code)}
    @Test fun currentMessageWithStoredIdStaysVisibleWithoutAppendingAReminder(){
        val request=TextChatRequest(listOf(wire(confirmation)))
        val outgoing=CompanionPrompt.forSend(request,emptyList())
        val sent=outgoing.messages.single();assertEquals(confirmation.snapshot,sent.content);assertEquals(confirmation.source.turnId.toString(),sent.sourceMessageId)
        assertEquals(confirmation,ImmediateMemoryEvidence.aliases(confirmation,emptyList(),outgoing.messages)["S1"])
        assertTrue(ImmediateMemoryEvidence.visible(confirmation,outgoing.messages,true))
        // Legacy queued/stored requests may still carry the old suffix; matching keeps tolerating it.
        val legacy=sent.copy(content=confirmation.snapshot+"\n\n"+CompanionPrompt.THINKING_REMINDER)
        assertTrue(ImmediateMemoryEvidence.visible(confirmation,listOf(legacy),true))
        assertEquals(confirmation,ImmediateMemoryEvidence.aliases(confirmation,emptyList(),listOf(legacy))["S1"])
    }
    @Test fun reminderHandlingKeepsIdentityVerbatimHistoryAndLiteralUserTextGuards(){
        val sent=wire(confirmation).copy(content=confirmation.snapshot+"\n\n"+CompanionPrompt.THINKING_REMINDER)
        assertFalse(ImmediateMemoryEvidence.visible(confirmation,listOf(sent),false))
        for(other in listOf(sent.copy(sourceMessageId="999"),sent.copy(role="assistant"),sent.copy(content="另一句原话\n\n"+CompanionPrompt.THINKING_REMINDER),sent.copy(sourcePrefix=sent.content.length+1)))assertFalse(ImmediateMemoryEvidence.visible(confirmation,listOf(other),true))
        val literal=proof(5,"用户逐字引用：\n\n"+CompanionPrompt.THINKING_REMINDER)
        assertTrue(ImmediateMemoryEvidence.visible(literal,listOf(wire(literal)),true));assertTrue(ImmediateMemoryEvidence.visible(literal,listOf(wire(literal)),false))
    }
    @Test fun previousBirthdayThenConfirmationSavesOriginalSourceWithoutInventedYear(){
        val available=aliases(birthday);val op=args();val source=ImmediateMemoryEvidence.select(op,available)
        val staged=ImmediateMemoryEvidence.stamp(source,op)
        val verified=ImmediateMemoryEvidence.revalidate(staged,listOf(birthday,confirmation))
        val dates=ImmediateMemoryEvidence.dates(staged,verified)
        val memory=StoredMemory("memory","role",MemoryCategory.STATE_FACT,op.getString("content"),evidence=listOf(verified),dateType="birthday",eventDate=dates.first,annualMonthDay=dates.second,about=MemoryAbout.USER)
        assertNull(memory.eventDate);assertEquals("05-20",memory.annualMonthDay)
        assertEquals(birthday,memory.evidence.single());assertNotEquals(confirmation.source,memory.evidence.single().source)
        assertEquals(birthday,StoredMemory.from(memory.json()).evidence.single())
    }
    @Test fun tomorrowUsesOriginalDayAndTimeZoneAcrossMidnight(){
        val old=proof(1,"我明天去看展","2026-11-15T04:30:00Z","America/New_York") // Nov 14 locally.
        val op=args(text="我明天去看展",time="明天",type="day")
        val source=ImmediateMemoryEvidence.select(op,aliases(old))
        assertEquals("2026-11-15" to null,ImmediateMemoryEvidence.dates(op,source))
        assertEquals("2026-11-17",MemoryDates.resolve("明天",confirmation.sourceAt,confirmation.zone))
    }
    @Test fun priorNonDateFactCanStillHaveNoDate(){
        val old=proof(1,"我不吃香菜");val op=args(text=old.snapshot,time=null,type=null)
        assertEquals(null to null,ImmediateMemoryEvidence.dates(op,ImmediateMemoryEvidence.select(op,aliases(old))))
    }
    @Test fun onlyVisibleVerbatimUserMessagesOfSameRoleReceiveAliases(){
        val other=proof(8,"别的角色原话",role="other");val omitted=proof(9,"没有送入上下文")
        val visible=listOf(wire(birthday,"assistant"),wire(other),WireMessage("system",omitted.snapshot),WireMessage("user",confirmation.snapshot))
        assertEquals(setOf("S1"),ImmediateMemoryEvidence.aliases(confirmation,listOf(birthday,other,omitted),visible).keys)
        val changed=wire(birthday).copy(content="模型改写的摘要")
        assertEquals(setOf("S1"),ImmediateMemoryEvidence.aliases(confirmation,listOf(birthday),listOf(changed,WireMessage("user",confirmation.snapshot))).keys)
    }
    @Test fun missingCurrentInputDoesNotRenameHistoricalSourceAsS1(){
        assertEquals(setOf("S2"),ImmediateMemoryEvidence.aliases(confirmation,listOf(birthday),listOf(wire(birthday))).keys)
    }
    @Test fun blankSnapshotAliasesAreExcludedSoMediaTurnsRejectEmptyQuotesBeforeStaging(){
        val current=proof(9,"")
        val history=proof(8,"").copy(source=SourceRef("role",8,1))
        val currentWire=WireMessage("user","",sourceMessageId="9",imageRefs=listOf(ChatImageRef("role",9,"a/b.png","image/png","h1",1,1)))
        val historyWire=WireMessage("user","",sourceMessageId="8",imageRefs=listOf(ChatImageRef("role",8,"a/c.png","image/png","h2",1,1)))
        assertTrue(ImmediateMemoryEvidence.visible(current,listOf(currentWire),true))
        val available=ImmediateMemoryEvidence.aliases(current,listOf(history),listOf(historyWire,currentWire))
        assertTrue(available.isEmpty())
        rejected("EVIDENCE"){ImmediateMemoryEvidence.select(JSONObject().put("op","add"),available)}
        rejected("EVIDENCE"){ImmediateMemoryEvidence.select(JSONObject().put("op","add").put("evidence",org.json.JSONArray().put("S1")),mapOf("S1" to current))}
        assertEquals(birthday,ImmediateMemoryEvidence.select(args(),aliases(confirmation,birthday)))
    }
    @Test fun sourceRemovedEditedOrRelocatedBeforeCommitIsRejected(){
        val staged=ImmediateMemoryEvidence.stamp(birthday,args())
        rejected("SOURCE_CHANGED"){ImmediateMemoryEvidence.revalidate(staged,listOf(confirmation))}
        listOf(birthday.copy(source=birthday.source.copy(version=2)),birthday.copy(snapshot="改过的原话"),birthday.copy(zone="UTC"),birthday.copy(sourceAt=birthday.sourceAt+1),birthday.copy(source=birthday.source.copy(characterId="other"))).forEach{
            rejected("SOURCE_CHANGED"){ImmediateMemoryEvidence.revalidate(staged,listOf(it))}
        }
    }
    @Test fun sourceNoLongerInOutgoingContextCannotBeUsed(){
        val captured=aliases(birthday)
        val outgoing=listOf(WireMessage("user",confirmation.snapshot))
        val available=captured.filter{(alias,p)->ImmediateMemoryEvidence.visible(p,outgoing,alias=="S1")}
        rejected("EVIDENCE"){ImmediateMemoryEvidence.select(args(),available)}
        assertEquals(confirmation,ImmediateMemoryEvidence.select(args(alias="S1"),available))
    }
    @Test fun fabricatedOrMultipleAliasesAreRejected(){
        rejected("EVIDENCE"){ImmediateMemoryEvidence.select(args(alias="S999"),aliases(birthday))}
        rejected("EVIDENCE"){ImmediateMemoryEvidence.select(args().put("evidence",org.json.JSONArray().put("S1").put("S2")),aliases(birthday))}
    }
    @Test fun missingDateIsOptionalButConcreteDayCannotBeAHabit(){
        for(op in listOf(args(time=null,type=null),args(time=""))){
            assertEquals(null to null,ImmediateMemoryEvidence.dates(op,birthday))
        }
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(args(type="habit"),birthday)}
    }
    @Test fun timeMustBeInTheChosenSourceNotInAnotherAvailableMessage(){
        val op=args(alias="S1")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(op,confirmation)}
        assertEquals(null to "05-20",ImmediateMemoryEvidence.dates(op,birthday))
    }
    @Test fun relativeBirthdayDoesNotInventBirthYearAndImpossibleDateStaysEmpty(){
        val old=proof(1,"明天是我生日")
        assertEquals(null to "11-15",ImmediateMemoryEvidence.dates(args(text=old.snapshot,time="明天"),old))
        val invalid=proof(1,"生日是4月31日")
        assertEquals(null to null,ImmediateMemoryEvidence.dates(args(text=invalid.snapshot,time="4月31日"),invalid))
    }
    @Test fun feedbackUsesSelectedSourceAndNeverSuggestsDroppingDate(){
        val op=args();assertTrue(ToolArgumentDiagnosis.diagnoseMemoryUpdate(op,confirmation.snapshot,emptySet(),aliases(birthday)).isEmpty())
        val wrong=op.put("evidence",org.json.JSONArray().put("S1"))
        val failure=ToolArgumentDiagnosis.writeFailure("agent_memory_update",wrong.toString(),confirmation.snapshot,emptySet(),mapOf("success" to false,"error" to "DATE_EVIDENCE"),ProcessingRejected("DATE_EVIDENCE"),aliases(birthday))
        val detail=failure["detail"].toString();assertTrue(detail.contains("所选"));assertFalse(detail.contains("应为空"));assertEquals("DATE_EVIDENCE",failure["error"])
        val missing=args(time=null);val p=ToolArgumentDiagnosis.diagnoseMemoryUpdate(missing,confirmation.snapshot,emptySet(),aliases(birthday))
        assertFalse(p.any{it.field=="time_text"})
    }
    @Test fun inheritedContentIsNotMistakenForANewDatedClaim(){
        val op=JSONObject().put("op","cancel").put("date_type","day")
        assertNull(ImmediateMemoryEvidence.dateProblem(op,confirmation))
    }
    @Test fun weekdayPlansKeepTheirTextWithoutInventingADate(){
        for(time in listOf("周日","周日上午十点")){
            val claim=proof(1,"${time}去木棉书店")
            assertEquals(null to null,ImmediateMemoryEvidence.dates(args(text=claim.snapshot,time=time,type="day"),claim))
        }
    }
    @Test fun historicalNonDatePreferenceCanBeExtractedAndParaphrasedWithoutOtherFactsDate(){
        val old=proof(1,"我明天去看展，我不吃香菜")
        val text="饮食偏好是不吃香菜";val op=args(text=text,time=null,type=null).put("quote","我不吃香菜")
        val fact=ImmediateMemoryEvidence.quote(ImmediateMemoryEvidence.select(op,aliases(old)),op)
        assertEquals("我不吃香菜",fact.quote);assertEquals(old.snapshot,fact.snapshot)
        assertEquals(null to null,ImmediateMemoryEvidence.dates(op,fact))
        val memory=StoredMemory("pref","role",MemoryCategory.PREFERENCE_BOUNDARY,text,evidence=listOf(fact),about=MemoryAbout.USER)
        assertEquals(text,StoredMemory.from(memory.json()).text);assertNotEquals(text,fact.quote)
        val staged=ImmediateMemoryEvidence.stamp(fact,op)
        assertEquals(fact,ImmediateMemoryEvidence.revalidate(staged,listOf(old)))
        val withoutQuote=args(text="我不吃香菜",time=null,type=null)
        assertEquals(null to null,ImmediateMemoryEvidence.dates(withoutQuote,ImmediateMemoryEvidence.quote(old,withoutQuote)))
    }
    @Test fun inheritedBirthdayTypeIsResolvedBeforeBothStageAndCommit(){
        val old=proof(1,"明天是我生日");val raw=args(text=old.snapshot,time="明天",type=null)
        val effective=ImmediateMemoryEvidence.withDateType(raw,"birthday")
        assertEquals("birthday",effective.getString("date_type"))
        assertEquals(null to "11-15",ImmediateMemoryEvidence.dates(effective,old))
    }
    @Test fun wrongQuoteFeedbackNamesQuoteAndKeepsRealRejection(){
        val old=proof(1,"我不吃香菜");val op=args(text="我对花生过敏",time=null,type=null).put("quote","我对花生过敏")
        rejected("USER_EVIDENCE"){ImmediateMemoryEvidence.quote(old,op)}
        val result=ToolArgumentDiagnosis.writeFailure("agent_memory_update",op.toString(),confirmation.snapshot,emptySet(),mapOf("success" to false,"error" to "USER_EVIDENCE"),ProcessingRejected("USER_EVIDENCE"),aliases(old))
        assertEquals("USER_EVIDENCE",result["error"]);assertTrue(result["detail"].toString().contains("quote"))
    }
    @Test fun missingDateIsAllowedButExplicitDateCannotBeShortened(){
        val old=proof(1,"明天，我去看展")
        val op=args(text="我计划去看展",time=null,type="day").put("quote",old.snapshot)
        assertEquals(null to null,ImmediateMemoryEvidence.dates(op,ImmediateMemoryEvidence.quote(old,op)))
        val november=proof(1,"我的生日是11月20日")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(args(text=november.snapshot,time="1月20日"),november)}
        assertEquals(null to "11-20",ImmediateMemoryEvidence.dates(args(text=november.snapshot,time="11月20日"),november))
    }
    @Test fun datedParaphraseWithPromptExampleKeepsDateFromOriginalSource(){
        val old=proof(1,"明天，我去看展","2026-11-15T04:30:00Z","America/New_York") // Nov 14 locally.
        val op=JSONObject("""{"op":"add","content":"我计划去看展","quote":"明天，我去看展","evidence":["S2"],"time_text":"明天","date_type":"day"}""")
        val selected=ImmediateMemoryEvidence.quote(ImmediateMemoryEvidence.select(op,aliases(old)),op)
        val staged=ImmediateMemoryEvidence.stamp(selected,op)
        val verified=ImmediateMemoryEvidence.revalidate(staged,listOf(old,confirmation))
        val dates=ImmediateMemoryEvidence.dates(staged,verified)
        assertEquals("2026-11-15" to null,dates)
        assertNotEquals(MemoryDates.resolve("明天",confirmation.sourceAt,confirmation.zone),dates.first)
        val memory=StoredMemory("exhibition","role",MemoryCategory.STATE_FACT,op.getString("content"),evidence=listOf(verified),eventDate=dates.first,dateType="day",about=MemoryAbout.USER)
        val restored=StoredMemory.from(memory.json())
        assertEquals("我计划去看展",restored.text);assertEquals("2026-11-15",restored.eventDate)
        assertEquals(old.snapshot,restored.evidence.single().quote);assertEquals(old.snapshot,restored.evidence.single().snapshot)
        assertEquals(old.source,restored.evidence.single().source);assertEquals(old.zone,restored.evidence.single().zone)
    }
    @Test fun currentNonDateParaphraseDoesNotBorrowAnotherFactsDate(){
        val current=proof(3,"我喜欢喝茶。明天去看展。")
        val op=args(alias="S1",text="我爱喝茶",time=null,type=null)
        val fact=ImmediateMemoryEvidence.quote(current,op)
        assertEquals(null to null,ImmediateMemoryEvidence.dates(op,fact))
    }
    @Test fun inheritedHabitConflictFeedbackUsesTheValidatorReason(){
        val old=proof(1,"明天去看展");val raw=args(text=old.snapshot,time="明天",type=null)
        val effective=ImmediateMemoryEvidence.withDateType(raw,"habit")
        val error=runCatching{ImmediateMemoryEvidence.dates(effective,old)}.exceptionOrNull() as ProcessingRejected
        val response=ToolArgumentDiagnosis.writeFailure("agent_memory_update",raw.toString(),old.snapshot,emptySet(),mapOf("success" to false,"error" to error.code),error,mapOf("S2" to old))
        assertTrue(response["detail"].toString().contains("date_type"));assertTrue(response["detail"].toString().contains("habit"))
    }
    @Test fun normalizedDateMustMatchTheSameVerbatimOccurrence(){
        val source=proof(1,"原定11月20日，改为１月２０日")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(args(text=source.snapshot,time="1月20日"),source)}
        assertEquals(null to "01-20",ImmediateMemoryEvidence.dates(args(text=source.snapshot,time="１月２０日"),source))
    }
    @Test fun suppliedTimeStoresEffectiveDayEvenWithoutInheritedType(){
        assertEquals("day",ImmediateMemoryEvidence.withDateType(args(time="明天",type=null),null).getString("date_type"))
        assertFalse(ImmediateMemoryEvidence.withDateType(args(time=null,type=null),"birthday").has("date_type"))
    }
    @Test fun jsonNullTimeTextAndDateTypeAreAbsentAcrossStageDiagnosisAndInheritance(){
        val raw=JSONObject().put("op","update").put("target","M1").put("time_text",JSONObject.NULL).put("date_type",JSONObject.NULL)
        assertFalse(ImmediateMemoryEvidence.withDateType(raw,"birthday").has("date_type"))
        assertFalse(ImmediateMemoryEvidence.withDateType(raw,"birthday").has("time_text"))
        assertEquals(null to null,ImmediateMemoryEvidence.dates(raw,birthday))
        assertTrue(ToolArgumentDiagnosis.diagnoseMemoryUpdate(raw,confirmation.snapshot,setOf("M1"),aliases(birthday)).isEmpty())
        val dateOnly=JSONObject("""{"op":"update","target":"M1","content":null,"category":null,"about":null,"time_text":null,"date_type":null}""")
        assertTrue(ToolArgumentDiagnosis.diagnoseMemoryUpdate(dateOnly,confirmation.snapshot,setOf("M1"),aliases(birthday)).isEmpty())
    }
    @Test fun quotedPriorMessageUsesItsOwnClockForLog23(){
        val current=proof(795,"知道吗？","2026-11-16T04:30:00Z")
        for((word,day) in listOf("今天" to "2026-11-14","明天" to "2026-11-15")){
            val old=proof(794,"嘻嘻，帮我记一下，${word}是重要的日子","2026-11-15T04:30:00Z","America/New_York")
            val available=ImmediateMemoryEvidence.aliases(current,listOf(old),listOf(wire(old),wire(current)))
            for(evidence in listOf(null,org.json.JSONArray(),org.json.JSONArray().put("S1"))){
                val op=args(time=word,type="day").put("quote",old.snapshot).apply{remove("evidence");if(evidence!=null)put("evidence",evidence)}
                val found=ImmediateMemoryEvidence.quote(ImmediateMemoryEvidence.select(op,available),op)
                assertEquals(old,found)
                assertEquals(day to null,ImmediateMemoryEvidence.dates(op,found))
                assertEquals(old,ImmediateMemoryEvidence.revalidate(ImmediateMemoryEvidence.stamp(found,op),listOf(old,current)))
            }
        }
    }
    @Test fun exactQuotePrefersCurrentThenNewestVisibleSource(){
        val newer=proof(22,"我不吃香菜");val older=proof(10,"我不吃香菜")
        val available=aliases(newer,older);val op=JSONObject().put("quote","不吃香菜")
        assertEquals(newer,ImmediateMemoryEvidence.select(op,available))
        assertEquals(older,ImmediateMemoryEvidence.select(op,available+("S1" to older)))
        for(text in listOf("我讨厌香菜","不吃香菜确认","助手说爱吃辣")){
            op.put("quote",text)
            rejected("USER_EVIDENCE"){ImmediateMemoryEvidence.quote(ImmediateMemoryEvidence.select(op,available),op)}
        }
        op.put("quote",newer.snapshot).put("evidence",org.json.JSONArray().put("795"))
        rejected("EVIDENCE"){ImmediateMemoryEvidence.select(op,available)}
        val issue=ToolArgumentDiagnosis.diagnoseMemoryUpdate(op,confirmation.snapshot,emptySet(),available).single{it.field=="evidence"}
        assertTrue("可省略不填" in issue.expected);assertFalse("S2" in issue.expected)
    }
    @Test fun omittedOrEmptyEvidenceUsesOnlyVisibleCurrentUser(){
        for(args in listOf(JSONObject(),JSONObject().put("evidence",org.json.JSONArray()))){
            assertEquals(confirmation,ImmediateMemoryEvidence.select(args,mapOf("S1" to confirmation)))
            rejected("EVIDENCE"){ImmediateMemoryEvidence.select(args,mapOf("S2" to birthday))}
        }
        rejected("EVIDENCE"){ImmediateMemoryEvidence.select(JSONObject().put("evidence","S1"),mapOf("S1" to confirmation))}
    }
    @Test fun candidateConfirmationUsesProposalThenLaterOperationsUseJustWrittenVersion(){
        val original=StoredMemory("m","role",MemoryCategory.STATE_FACT,"旧生日",dateType="birthday",annualMonthDay="05-20",evidence=listOf(birthday))
        val proposed=original.copy(text="新候选生日",annualMonthDay="11-20")
        val confirmed=ImmediateMemoryEvidence.base(original,proposed)!!
        assertEquals("11-20",confirmed.annualMonthDay)
        val justWritten=confirmed.copy(text="本次明确改过的新正文",annualMonthDay="12-20",version=2)
        val afterSecondOperation=ImmediateMemoryEvidence.base(justWritten,proposed,true)!!
        assertEquals(justWritten,afterSecondOperation);assertEquals("12-20",afterSecondOperation.annualMonthDay)
        rejected("SOURCE_CHANGED"){ImmediateMemoryEvidence.base(null,proposed,true)}
    }
    @Test fun birthdayCanBeExtractedFromALongerSourceAndKeepOriginalClock(){
        val old=proof(1,"今天聊得很开心。我的生日是5月20日，你帮我记一下吧。")
        val op=args(text="生日为5月20日").put("quote","我的生日是5月20日")
        val proof=ImmediateMemoryEvidence.quote(ImmediateMemoryEvidence.select(op,aliases(old)),op)
        assertEquals(null to "05-20",ImmediateMemoryEvidence.dates(op,proof))
        assertEquals(old.source,proof.source);assertEquals(old.sourceAt,proof.sourceAt);assertEquals(old.zone,proof.zone)
        assertEquals(old.snapshot,proof.snapshot)
    }
    @Test fun selectedQuoteCannotMakeAPartialMonthIntoAFullDate(){
        val old=proof(1,"生日是11月20日，确认一下")
        val op=args(text="生日为1月20日",time="1月20日").put("quote","1月20日")
        val quoted=ImmediateMemoryEvidence.quote(old,op)
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(op,quoted)}
        val other=proof(2,"我不吃香菜")
        rejected("USER_EVIDENCE"){ImmediateMemoryEvidence.quote(other,args().put("quote","5月20日"))}
        val both=proof(1,"原定11月20日，改为1月20日")
        val misplaced=args(text="生日为1月20日",time="1月20日").put("quote","1月20日，改为")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(misplaced,ImmediateMemoryEvidence.quote(both,misplaced))}
    }
    @Test fun updateOnlyDatedQuoteStillRequiresDateMetadataWithoutChangingInheritedBody(){
        val old=proof(1,"明天去看展")
        val op=JSONObject().put("op","update").put("quote",old.snapshot)
        assertEquals(null to null,ImmediateMemoryEvidence.dates(op,ImmediateMemoryEvidence.quote(old,op)))
    }
    @Test fun timeOfDayExpressionsAllowWholePhrasesButRejectClippedOrAmbiguousDates(){
        val dayArgs={expression:String,type:String->JSONObject().put("op","add").put("time_text",expression).put("date_type",type)}
        val tomorrow=proof(10,"明天白天去复查","2026-11-15T04:30:00Z","America/New_York")
        assertEquals("2026-11-15" to null,ImmediateMemoryEvidence.dates(dayArgs("明天白天","day"),tomorrow))
        val longEvent=proof(11,"明天白天把书还你","2026-11-15T04:30:00Z","America/New_York")
        assertEquals(null to null,ImmediateMemoryEvidence.dates(dayArgs("明天白天把书还你","day"),longEvent))
        assertEquals("2026-11-15" to null,ImmediateMemoryEvidence.dates(dayArgs("明天","day"),longEvent))
        val clipped=proof(12,"大前天白天").copy(quote="前天白天")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(dayArgs("前天白天","day"),clipped)}
        val shortened=proof(13,"2001年2月29日").copy(quote="2月29日")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.dates(dayArgs("2月29日","birthday"),shortened)}
        val twoDates=proof(14,"5月20日和6月1日")
        assertEquals(null to null,ImmediateMemoryEvidence.dates(dayArgs("5月20日和6月1日","birthday"),twoDates))
    }
    @Test fun batchCrossLineQuoteMatchesAdjacentSourcesAndNeverUsesBlankSticker(){
        val m9=proof(9,"周六我想去植物园","2026-11-14T10:00:00Z")
        val m10=proof(10,"顺便带一壶桂花乌龙","2026-11-14T10:01:00Z")
        val m11=proof(11,"就在北门集合吧","2026-11-14T10:02:00Z")
        val sticker12=proof(12,"","2026-11-14T10:03:00Z")
        val stickerWire=WireMessage("user","",sourceMessageId="12",imageRefs=listOf(ChatImageRef("role",12,"a/s.png","image/png","h-cat",1,1)))
        val wireList=listOf(wire(m9),wire(m10),wire(m11),stickerWire)
        val available=ImmediateMemoryEvidence.aliases(sticker12,listOf(m9,m10,m11),wireList)
        assertFalse("blank sticker S1 must stay excluded",available.containsKey("S1"))

        val batchRange=9L..12L
        for(evArg in listOf(null,org.json.JSONArray().put("S1"))){
            val op=JSONObject().put("op","add").put("content","周六去植物园带桂花乌龙")
                .put("quote","周六我想去植物园\n顺便带一壶桂花乌龙")
                .put("category","EXPERIENCE_MEMORY").put("about","USER")
            if(evArg!=null)op.put("evidence",evArg)
            val selected=ImmediateMemoryEvidence.quoteSelected(
                ImmediateMemoryEvidence.selectWithBatch(op,available,batchRange),op
            )
            assertEquals(m10.source,selected.primary.source)
            assertEquals("顺便带一壶桂花乌龙",selected.primary.quote)
            assertEquals(listOf(m9.source),selected.extras.map{it.source})
            assertEquals("周六我想去植物园",selected.extras.single().quote)
            assertTrue(selected.all.none{it.source==sticker12.source})

            val staged=ImmediateMemoryEvidence.stampAll(selected,JSONObject(op.toString()))
            assertTrue(staged.has("extra_sources"))
            val verified=ImmediateMemoryEvidence.revalidateAll(staged,listOf(m9,m10,m11,sticker12))
            assertEquals(selected,verified)
        }
    }
    @Test fun batchCrossLineQuoteAcrossMidnightSelectsUniqueTimeWordSource(){
        val m9=proof(9,"明天我要去医院复查","2026-11-14T15:59:00Z","Asia/Shanghai") // Nov 14 23:59 CST
        val m10=proof(10,"记得带病历本","2026-11-14T16:01:00Z","Asia/Shanghai") // Nov 15 00:01 CST
        val available=ImmediateMemoryEvidence.aliases(m10,listOf(m9),listOf(wire(m9),wire(m10)))
        val batchRange=9L..10L
        val op=JSONObject().put("op","add").put("content","明天去医院复查记得带病历本")
            .put("quote","明天我要去医院复查\n记得带病历本")
            .put("time_text","明天").put("date_type","day")
            .put("category","COMMITMENT_OPEN").put("about","USER")
        val selected=ImmediateMemoryEvidence.quoteSelected(
            ImmediateMemoryEvidence.selectWithBatch(op,available,batchRange),op
        )
        assertEquals(m9.source,selected.primary.source)
        assertEquals("2026-11-15" to null,ImmediateMemoryEvidence.dates(op,selected.primary))
        assertEquals(listOf(m10.source),selected.extras.map{it.source})

        // Both messages carry "明天" -> ambiguous, must reject DATE_EVIDENCE instead of guessing.
        val m10Dup=proof(10,"明天记得带病历本","2026-11-14T16:01:00Z","Asia/Shanghai")
        val dupAvailable=ImmediateMemoryEvidence.aliases(m10Dup,listOf(m9),listOf(wire(m9),wire(m10Dup)))
        val dupOp=JSONObject(op.toString()).put("quote","明天我要去医院复查\n明天记得带病历本")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.selectWithBatch(dupOp,dupAvailable,batchRange)}

        // Neither message carries "明天" -> must reject DATE_EVIDENCE.
        val missOp=JSONObject(op.toString()).put("time_text","后天")
        rejected("DATE_EVIDENCE"){ImmediateMemoryEvidence.selectWithBatch(missOp,available,batchRange)}
    }
    @Test fun batchCrossLineExtraSourceModifiedOrDeletedFailsRevalidateAll(){
        val m9=proof(9,"周六去公园")
        val m10=proof(10,"带一张野餐垫")
        val available=ImmediateMemoryEvidence.aliases(m10,listOf(m9),listOf(wire(m9),wire(m10)))
        val op=JSONObject().put("op","add").put("content","周六带野餐垫去公园")
            .put("quote","周六去公园\n带一张野餐垫")
        val selected=ImmediateMemoryEvidence.quoteSelected(
            ImmediateMemoryEvidence.selectWithBatch(op,available,9L..10L),op
        )
        val staged=ImmediateMemoryEvidence.stampAll(selected,JSONObject(op.toString()))
        assertEquals(selected,ImmediateMemoryEvidence.revalidateAll(staged,listOf(m9,m10)))
        rejected("SOURCE_CHANGED"){ImmediateMemoryEvidence.revalidateAll(staged,listOf(m10))}
        listOf(
            m9.copy(snapshot="周六不去公园"),
            m9.copy(source=m9.source.copy(version=2)),
            m9.copy(sourceAt=m9.sourceAt+1),
            m9.copy(zone="UTC"),
        ).forEach{tampered->
            rejected("SOURCE_CHANGED"){ImmediateMemoryEvidence.revalidateAll(staged,listOf(tampered,m10))}
        }
    }
    @Test fun nonBatchOldTurnOrSkippedMessageCrossLineQuoteIsRejected(){
        val old5=proof(5,"旧轮次第一句")
        val m9=proof(9,"连发第一句")
        val m10=proof(10,"连发中间句")
        val m11=proof(11,"连发第三句")
        val available=ImmediateMemoryEvidence.aliases(m11,listOf(old5,m9,m10),listOf(wire(old5),wire(m9),wire(m10),wire(m11)))
        val batchRange=9L..11L

        // Crosses non-batch old turn (5 -> 9)
        val oldOp=JSONObject().put("op","add").put("quote","旧轮次第一句\n连发第一句")
        val oldSel=ImmediateMemoryEvidence.selectWithBatch(oldOp,available,batchRange)
        rejected("USER_EVIDENCE"){ImmediateMemoryEvidence.quoteSelected(oldSel,oldOp)}

        // Skips middle message (9 -> 11)
        val skipOp=JSONObject().put("op","add").put("quote","连发第一句\n连发第三句")
        val skipSel=ImmediateMemoryEvidence.selectWithBatch(skipOp,available,batchRange)
        rejected("USER_EVIDENCE"){ImmediateMemoryEvidence.quoteSelected(skipSel,skipOp)}

        // Reversed order (10 -> 9)
        val revOp=JSONObject().put("op","add").put("quote","连发中间句\n连发第一句")
        val revSel=ImmediateMemoryEvidence.selectWithBatch(revOp,available,batchRange)
        rejected("USER_EVIDENCE"){ImmediateMemoryEvidence.quoteSelected(revSel,revOp)}
    }
    @Test fun toolArgumentDiagnosisUsesBatchRangeForCrossLineQuotes(){
        val m9=proof(9,"周六去公园")
        val m10=proof(10,"带一张野餐垫")
        val available=ImmediateMemoryEvidence.aliases(m10,listOf(m9),listOf(wire(m9),wire(m10)))
        val valid=JSONObject().put("op","add").put("content","周六带野餐垫去公园")
            .put("quote","周六去公园\n带一张野餐垫")
            .put("category","EXPERIENCE_MEMORY").put("about","USER")
        assertTrue(ToolArgumentDiagnosis.diagnoseMemoryUpdate(valid,m10.snapshot,emptySet(),available,9L..10L).isEmpty())
        assertFalse(ToolArgumentDiagnosis.diagnoseMemoryUpdate(valid,m10.snapshot,emptySet(),available,null).isEmpty())
    }
    @Test fun batchCrossLineMatchDoesNotExplodeOnRepeatedLines(){
        val repeated=List(60){"好"}.joinToString("\n")
        val msgs=(1L..8L).map{id->proof(id,repeated)}
        val blankS1=proof(9L,"")
        val stickerWire=WireMessage("user","",sourceMessageId="9",imageRefs=listOf(ChatImageRef("role",9L,"a/s.png","image/png","h-cat",1,1)))
        val available=ImmediateMemoryEvidence.aliases(blankS1,msgs,msgs.map(::wire)+stickerWire)
        val failingQuote=List(60){"好"}.joinToString("\n")+"\n错"
        val args=JSONObject().put("op","add").put("quote",failingQuote)
        val startNs=System.nanoTime()
        rejected("EVIDENCE"){ImmediateMemoryEvidence.selectWithBatch(args,available,1L..9L)}
        val elapsedMs=(System.nanoTime()-startNs)/1_000_000L
        assertTrue("expected fast pruning (< 500ms), got ${elapsedMs}ms",elapsedMs<500L)
    }
}
