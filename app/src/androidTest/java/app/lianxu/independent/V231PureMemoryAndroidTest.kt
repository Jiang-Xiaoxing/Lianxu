package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * 2.3.1 前台无编号纯净回忆与可见正文改删/预约绑定专项回归（覆盖 GPT ctx_ab6e6f772e00 全部 9 项约束）。
 */
class V231PureMemoryAndroidTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val cfg = ModelConfig("c", "合成", "custom", "https://example.invalid/v1", "mock", 64000, 2048)

    private fun withEnv(block: suspend (Store, ProcessingRepository, CompanionRepository, String) -> Unit) = runBlocking {
        val name = "v231-${System.nanoTime()}.db"
        val store = Store(ctx, name)
        try {
            val role = "r-231"
            store.addConfigured(Friend(role, "晚星", "温和"), RolePrompts(characterDefinition = "成年合成角色"))
            val repo = ProcessingRepository(store)
            val core = CompanionRepository(store)
            repo.saveMemoryRules(MemoryRules(immediateWrite = true, proactiveRecall = false))
            block(store, repo, core, role)
        } finally {
            store.close()
            ctx.deleteDatabase(name)
        }
    }

    private suspend fun seedSource(store: Store, role: String, text: String): SourceRef {
        val ledger = ChatLedger(store)
        val t = ledger.begin(role, text, cfg.id)
        assertTrue(ledger.finish(t.id, t.attempt, "嗯嗯，我知道了。"))
        return SourceRef(role, t.userMessageId, 1L)
    }

    @Test fun foregroundPromptHasZeroIdsAndOneHopTargetTextWorksWithoutRecall() = withEnv { store, repo, core, role ->
        val src = seedSource(store, role, "我平时喜欢喝冰美式，也喜欢雨天去书店")
        val ev = MemoryEvidence(src, "user", "我平时喜欢喝冰美式，也喜欢雨天去书店", "我平时喜欢喝冰美式，也喜欢雨天去书店", System.currentTimeMillis(), "UTC")
        val mAuto = StoredMemory("tool-abcdef123456", role, MemoryCategory.PREFERENCE_BOUNDARY, "喜欢喝冰美式", about = MemoryAbout.USER, evidence = listOf(ev))
        val mManual = StoredMemory("manual-654321fedcba", role, MemoryCategory.STATE_FACT, "雨天喜欢去书店", manual = true, about = MemoryAbout.USER)
        val mCand = StoredMemory("tool-candtarget", role, MemoryCategory.STATE_FACT, "偶尔去花店", about = MemoryAbout.USER, evidence = listOf(ev))
        repo.tx { db ->
            repo.saveMemory(db, mAuto)
            repo.saveMemory(db, mManual)
            repo.saveMemory(db, mCand)
            repo.candidate(db, role, mCand.id, mCand.copy(text = "可能改去公园", version = 2), "核对", "batch-cand-999")
        }
        val input = "帮我把冰美式改成热拿铁，雨天书店这条删掉吧"
        val turn = ChatLedger(store).begin(role, input, cfg.id)
        val refs = repo.references(role, input, turn.userMessageId)
        val snap = core.snapshot(role, query = input, tokenBudget = 8000)
        val built = CompanionPrompt.build(
            Friend(role, "晚星", "温和"), RolePrompts(), emptyList(), input,
            refs.valid + CompanionPrompt.replyReferences(snap.references), refs.pending,
            pendingIds = refs.pendingIds, currentMessageId = turn.userMessageId,
        ) as PromptBuild.Ready

        var step = 0
        val tools = MemoryTools(repo, turn, input, refs, allowWrite = true) { true }
        val res = tools.run(cfg, "synthetic-only", built.request, object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                val all = request.messages.joinToString("\n") { it.content }
                if (step++ == 0) {
                    assertFalse(all.contains("tool-"))
                    assertFalse(all.contains("manual-"))
                    assertFalse(all.contains("batch-"))
                    assertFalse(all.contains("@1"))
                    assertFalse(all.contains("来源："))
                    assertFalse(all.contains("用户手动确认。"))
                    assertFalse(all.contains("[已有记忆编号]"))
                    assertFalse(all.contains("这段经历："))
                    assertFalse(all.contains("这次心情观察："))
                    assertTrue(all.contains("喜欢喝冰美式"))
                    assertTrue(all.contains("雨天喜欢去书店"))
                    assertFalse(request.tools.any { toolNameOf(it) == "agent_recall_search" })
                    return TextChatResult.Success(
                        "",
                        toolCalls = listOf(
                            ChatToolCall("u1", "agent_memory_update", """{"op":"update","target_text":"喜欢喝冰美式","content":"改喝热拿铁","category":"PREFERENCE_BOUNDARY","about":"USER","quote":"改成热拿铁"}"""),
                            ChatToolCall("r1", "agent_memory_update", """{"op":"retract","target_text":"雨天喜欢去书店","quote":""}"""),
                        ),
                    )
                }
                return TextChatResult.Success("好呀，以后就记着你喝热拿铁啦。")
            }
        })
        assertTrue(res is TextChatResult.Success)
        assertTrue(ChatLedger(store).finishWithMemory(turn.id, turn.attempt, "好呀", onCompleted = { tools.commit(it) }))
        val rows = repo.memories(role).associateBy { it.id }
        assertEquals("改喝热拿铁", rows["tool-abcdef123456"]?.text)
        assertNull(rows["manual-654321fedcba"])
    }

    @Test fun recallStripsRawIdAndSameHopGuessOrShortNonExactAreRejected() = withEnv { store, repo, _, role ->
        repo.saveMemoryRules(MemoryRules(immediateWrite = true, proactiveRecall = true))
        val src = seedSource(store, role, "我爱喝咖啡")
        val ev = MemoryEvidence(src, "user", "我爱喝咖啡", "我爱喝咖啡", System.currentTimeMillis(), "UTC")
        val m1 = StoredMemory("tool-recall-1", role, MemoryCategory.PREFERENCE_BOUNDARY, "喜欢喝咖啡", about = MemoryAbout.USER, evidence = listOf(ev))
        val m2 = StoredMemory("tool-short-2", role, MemoryCategory.STATE_FACT, "养猫", about = MemoryAbout.USER, evidence = listOf(ev))
        repo.tx { db -> repo.saveMemory(db, m1); repo.saveMemory(db, m2) }

        val input = "查一下咖啡，也试试短词和猜号"
        val turn = ChatLedger(store).begin(role, input, cfg.id)
        val refs = repo.references(role, input, turn.userMessageId)
        val built = TextChatRequest(listOf(
            WireMessage("system", "rules"),
            WireMessage("system", "核心记忆:\n现状事实：养猫", memoryIds = listOf(m2.id)),
            WireMessage("user", input, sourceMessageId = turn.userMessageId.toString()),
        ))
        val tools = MemoryTools(repo, turn, input, refs, allowWrite = true) { true }
        var step = 0
        val outputs = mutableListOf<String>()
        val res = tools.run(cfg, "synthetic-only", built, object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                request.messages.filter { it.role == "tool" }.forEach { outputs += it.content }
                return when (step++) {
                    0 -> TextChatResult.Success("", listOf(
                        ChatToolCall("g", "agent_memory_update", """{"op":"retract","target":"M1","quote":""}"""),
                        ChatToolCall("s", "agent_memory_update", """{"op":"retract","target_text":"咖啡","quote":""}"""),
                        ChatToolCall("exact", "agent_memory_update", """{"op":"retract","target_text":"养猫","quote":""}"""),
                        ChatToolCall("q", "agent_recall_search", """{"query":"咖啡"}"""),
                    ))
                    else -> TextChatResult.Success("好的")
                }
            }
        })
        assertTrue(res is TextChatResult.Success)
        assertTrue(outputs.any { it.contains("UNKNOWN_TARGET") })
        val recallJson = outputs.first { it.contains("喜欢喝咖啡") }
        assertFalse("recall output must strip raw id", recallJson.contains("tool-recall-1"))
        assertFalse("recall output must strip start_message_id", recallJson.contains("start_message_id"))
        assertTrue(ChatLedger(store).finishWithMemory(turn.id, turn.attempt, "好的", onCompleted = { tools.commit(it) }))
        assertNotNull("non-exact short query must not delete m1", repo.memories(role).firstOrNull { it.id == "tool-recall-1" })
        assertNull("exact short query must delete m2", repo.memories(role).firstOrNull { it.id == "tool-short-2" })
    }

    @Test fun ambiguousTargetReturnsMaxFiveSnippetsAndNextHopAliasSucceeds() = withEnv { store, repo, _, role ->
        val src = seedSource(store, role, "咖啡记录")
        val ev = MemoryEvidence(src, "user", "咖啡记录", "咖啡记录", System.currentTimeMillis(), "UTC")
        repo.tx { db ->
            repeat(7) { i ->
                repo.saveMemory(db, StoredMemory("tool-caf-$i", role, MemoryCategory.PREFERENCE_BOUNDARY, "周末喜欢喝咖啡店$i 的招牌冰美式" + "细节".repeat(65), about = MemoryAbout.USER, evidence = listOf(ev)))
            }
        }
        val input = "帮我忘掉咖啡店招牌冰美式"
        val turn = ChatLedger(store).begin(role, input, cfg.id)
        val refs = repo.references(role, input, turn.userMessageId)
        val built = CompanionPrompt.build(Friend(role, "晚星", "温和"), RolePrompts(), emptyList(), input, refs.valid, currentMessageId = turn.userMessageId) as PromptBuild.Ready
        val tools = MemoryTools(repo, turn, input, refs, allowWrite = true) { true }
        var step = 0
        var chosenRef = ""
        val res = tools.run(cfg, "synthetic-only", built.request, object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return when (step++) {
                    0 -> TextChatResult.Success("", listOf(ChatToolCall("a1", "agent_memory_update", """{"op":"retract","target_text":"招牌冰美式","quote":""}""")))
                    1 -> {
                        val toolMsg = JSONObject(request.messages.last { it.role == "tool" }.content)
                        assertEquals("AMBIGUOUS_TARGET", toolMsg.getString("error"))
                        val cands = toolMsg.getJSONArray("candidates")
                        assertEquals(5, cands.length())
                        assertTrue(cands.getJSONObject(0).getString("text").length <= 120)
                        chosenRef = cands.getJSONObject(0).getString("target")
                        TextChatResult.Success("", listOf(ChatToolCall("a2", "agent_memory_update", """{"op":"retract","target":"$chosenRef","quote":""}""")))
                    }
                    else -> TextChatResult.Success("好的")
                }
            }
        })
        assertTrue(res is TextChatResult.Success)
        assertTrue(chosenRef.startsWith("M"))
        assertTrue(ChatLedger(store).finishWithMemory(turn.id, turn.attempt, "好的", onCompleted = { tools.commit(it) }))
        assertEquals(6, repo.memories(role).size)
    }

    @Test fun lowClarityTraceForcesPendingAndTrimmedMemoryCannotMatchAndRevokeBlocksCommit() = withEnv { store, repo, _, role ->
        val src = seedSource(store, role, "海边往事")
        val ev = MemoryEvidence(src, "user", "海边往事", "海边往事", System.currentTimeMillis(), "UTC")
        val now = System.currentTimeMillis()
        val oldTime = now - 86_400_000L * 400
        val traceMem = StoredMemory("tool-trace", role, MemoryCategory.EXPERIENCE_MEMORY, "很久以前和朋友去过蓝色海边", about = MemoryAbout.USER, evidence = listOf(ev), createdAt = oldTime, trace = "蓝色海边")
        val trimmedMem = StoredMemory("tool-trim", role, MemoryCategory.STATE_FACT, "被裁剪掉的秘密笔记", about = MemoryAbout.USER, evidence = listOf(ev))
        repo.tx { db ->
            repo.saveMemory(db, traceMem)
            MemoryForgetting.put(db, traceMem, MemoryRecallState(oldTime, 0, 10.0, 15.0))
            repo.saveMemory(db, trimmedMem)
        }
        val input = "忘掉蓝色海边，也删掉秘密笔记"
        val turn = ChatLedger(store).begin(role, input, cfg.id)
        val refs = repo.references(role, input, turn.userMessageId)
        // Build a WireMessage containing ONLY traceMem (trimmedMem deliberately omitted as if trimmed by AdaptiveContext).
        val req = TextChatRequest(listOf(
            WireMessage("system", "rules"),
            WireMessage("system", "核心记忆:\n蓝色海边", memoryIds = listOf(traceMem.id)),
            WireMessage("user", input, sourceMessageId = turn.userMessageId.toString()),
        ))
        val tools = MemoryTools(repo, turn, input, refs, allowWrite = true) { true }
        var step = 0
        var sawTrimRejected = false
        var sawTracePending = false
        val res = tools.run(cfg, "synthetic-only", req, object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                if (step == 1) {
                    val toolContents = request.messages.filter { it.role == "tool" }.map { it.content }
                    sawTracePending = toolContents.any { it.contains("pending_confirmation") && it.contains("true") }
                    sawTrimRejected = toolContents.any { it.contains("UNKNOWN_TARGET") }
                }
                return if (step++ == 0) {
                    TextChatResult.Success("", listOf(
                        ChatToolCall("t1", "agent_memory_update", """{"op":"retract","target_text":"蓝色海边","quote":""}"""),
                        ChatToolCall("t2", "agent_memory_update", """{"op":"retract","target_text":"被裁剪掉的秘密笔记","quote":""}"""),
                    ))
                } else TextChatResult.Success("好的")
            }
        })
        assertTrue(res is TextChatResult.Success)
        assertTrue("low clarity trace retract must go pending", sawTracePending)
        assertTrue("trimmed memory must not be matched by target_text", sawTrimRejected)
        assertTrue(ChatLedger(store).finishWithMemory(turn.id, turn.attempt, "好的", onCompleted = { tools.commit(it) }))
        assertNotNull("trace memory must survive pending approval", repo.memories(role).firstOrNull { it.id == "tool-trace" })
        assertTrue(repo.candidates(role).any { it.targetId == "tool-trace" })

        // Revoking immediateWrite mid-turn rejects commit.
        val turn2 = ChatLedger(store).begin(role, "记住我喜欢雪糕", cfg.id)
        val refs2 = repo.references(role, "记住我喜欢雪糕", turn2.userMessageId)
        val tools2 = MemoryTools(repo, turn2, "记住我喜欢雪糕", refs2, allowWrite = true) { true }
        var step2 = 0
        tools2.run(cfg, "synthetic-only", TextChatRequest(listOf(WireMessage("system", "r"), WireMessage("user", "记住我喜欢雪糕", sourceMessageId = turn2.userMessageId.toString()))), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return if (step2++ == 0) {
                    TextChatResult.Success("", listOf(ChatToolCall("w2", "agent_memory_update", """{"op":"add","content":"喜欢雪糕","category":"PREFERENCE_BOUNDARY","about":"USER","quote":"喜欢雪糕"}""")))
                } else {
                    repo.saveMemoryRules(MemoryRules(immediateWrite = false))
                    TextChatResult.Success("好的")
                }
            }
        })
        assertFalse(repo.tx { db -> tools2.commit(db) })
        assertNull(repo.memories(role).firstOrNull { it.text == "喜欢雪糕" })
    }

    @Test fun appointmentToolBindsByMemoryTextAndDeduplicatesByResolvedEntityId() = withEnv { store, repo, _, role ->
        val now = System.currentTimeMillis()
        repo.tx { db ->
            db.execSQL("INSERT OR REPLACE INTO companion_state(role,policy,policy_version,epoch) VALUES(?,'enabled',1,1)", arrayOf(role))
        }
        val mem = repo.manualSave(role, null, "周五晚上要去听爵士演出", MemoryCategory.COMMITMENT_OPEN, false, false, MemoryAbout.USER)
        val turn = ChatLedger(store).begin(role, "周五记得提醒我去听爵士演出", cfg.id)
        val argsByText = JSONObject().put("action", "set").put("mode", "remind").put("when", "2小时后").put("content", "提醒听演出").put("memory_text", "听爵士演出")
        val argsById = JSONObject().put("action", "set").put("mode", "remind").put("when", "2小时后").put("content", "提醒听演出").put("memory_id", "M1")
        val r1 = AppointmentTool.run(repo, turn, argsByText, now, { if (it == "M1") mem.id else null }, resolveText = { q ->
            if ("爵士" in q) MemoryTextResolution.Unique(mem.id) else MemoryTextResolution.None
        }) { true }
        val r2 = AppointmentTool.run(repo, turn, argsById, now, { if (it == "M1") mem.id else null }, resolveText = { MemoryTextResolution.None }) { true }
        assertEquals(true, r1["success"])
        assertEquals(r1["id"], r2["id"])
        val count = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM companion_opportunities WHERE role=? AND memory_id=?", arrayOf(role, mem.id)).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(1, count)
    }

    @Test fun redTeamLowClarityAliasRecallPoolDrawerCaptureAndSessionIdStrip() = withEnv { store, repo, _, role ->
        repo.saveMemoryRules(MemoryRules(immediateWrite = true, proactiveRecall = true))
        val src = seedSource(store, role, "海边咖啡与冰美式记录")
        val ev = MemoryEvidence(src, "user", "海边咖啡与冰美式记录", "海边咖啡与冰美式记录", System.currentTimeMillis(), "UTC")
        val now = System.currentTimeMillis()
        val oldTime = now - 86_400_000L * 400
        val traceMem = StoredMemory("tool-rt-trace", role, MemoryCategory.EXPERIENCE_MEMORY, "很久以前和同学去过银色沙滩", about = MemoryAbout.USER, evidence = listOf(ev), createdAt = oldTime, trace = "银色沙滩")
        val traceDup1 = StoredMemory("tool-rt-dup1", role, MemoryCategory.EXPERIENCE_MEMORY, "很久以前在雾色灯塔吹过海风", about = MemoryAbout.USER, evidence = listOf(ev), createdAt = oldTime, trace = "雾色灯塔")
        val traceDup2 = StoredMemory("tool-rt-dup2", role, MemoryCategory.EXPERIENCE_MEMORY, "很久以前在雾色灯塔看过日落", about = MemoryAbout.USER, evidence = listOf(ev), createdAt = oldTime, trace = "雾色灯塔")
        val memA = StoredMemory("tool-rt-a", role, MemoryCategory.PREFERENCE_BOUNDARY, "周末常喝北角招牌冰美式", about = MemoryAbout.USER, evidence = listOf(ev))
        val memB = StoredMemory("tool-rt-b", role, MemoryCategory.PREFERENCE_BOUNDARY, "平日也爱喝南街招牌冰美式", about = MemoryAbout.USER, evidence = listOf(ev))
        val memDropped = StoredMemory("tool-rt-drop", role, MemoryCategory.STATE_FACT, "南街招牌冰美式" + "很长很长的背景细节".repeat(900) + "超长预算裁剪", about = MemoryAbout.USER, evidence = listOf(ev))
        repo.tx { db ->
            repo.saveMemory(db, traceMem)
            MemoryForgetting.put(db, traceMem, MemoryRecallState(oldTime, 0, 10.0, 15.0))
            repo.saveMemory(db, traceDup1)
            MemoryForgetting.put(db, traceDup1, MemoryRecallState(oldTime, 0, 10.0, 15.0))
            repo.saveMemory(db, traceDup2)
            MemoryForgetting.put(db, traceDup2, MemoryRecallState(oldTime, 0, 10.0, 15.0))
            repo.saveMemory(db, memA)
            repo.saveMemory(db, memB)
            repo.saveMemory(db, memDropped)
        }
        val input = "查一下银色沙滩、雾色灯塔和招牌冰美式，也查下聊天"
        val turn = ChatLedger(store).begin(role, input, cfg.id)
        val refs = repo.references(role, input, turn.userMessageId)
        // Start with only memA visible in prompt (memB & memDropped deliberately excluded to force recall).
        val req = TextChatRequest(listOf(
            WireMessage("system", "rules"),
            WireMessage("system", "核心记忆:\n偏好与边界 · 用户：周末常喝北角招牌冰美式", memoryIds = listOf(memA.id)),
            WireMessage("user", input, sourceMessageId = turn.userMessageId.toString()),
        ))
        val tools = MemoryTools(repo, turn, input, refs, allowWrite = true) { true }
        val tightCfg = cfg.copy(contextTokens = 64000, outputTokens = 2048)
        val activities = mutableListOf<ChatToolActivity>()
        val outboundToolPayloads = mutableListOf<String>()
        var step = 0
        var sawAmbiguous = false
        var ambiguousOut = ""
        var sawDupAmbiguous = false
        var sawDupAliasPending = false
        var sawTracePending = false
        var sawTailRejected = false
        val res = tools.run(tightCfg, "synthetic-only", req, object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                request.messages.filter { it.role == "tool" }.forEach { outboundToolPayloads += it.content }
                return when (step++) {
                    0 -> TextChatResult.Success("", listOf(
                        ChatToolCall("q-trace", "agent_recall_search", """{"query":"银色沙滩"}"""),
                        ChatToolCall("q-dup", "agent_recall_search", """{"query":"雾色灯塔"}"""),
                        ChatToolCall("q-hist", "agent_history_search", """{"query":"冰美式"}"""),
                        ChatToolCall("q-iced", "agent_recall_search", """{"query":"招牌冰美式"}"""),
                    ))
                    1 -> {
                        for (recallId in listOf("q-trace", "q-dup", "q-iced")) {
                            val recallJson = JSONObject(request.messages.first { it.role == "tool" && it.toolCallId == recallId }.content)
                            val rows = recallJson.getJSONArray("results")
                            assertTrue("$recallId should return rows", rows.length() > 0)
                            for (i in 0 until rows.length()) {
                                val row = rows.getJSONObject(i)
                                assertFalse("$recallId must strip memory_ref", row.has("memory_ref"))
                                assertFalse("$recallId must strip id", row.has("id"))
                                assertFalse("$recallId must strip start_message_id", row.has("start_message_id"))
                                assertFalse("$recallId must strip source_session_id", row.has("source_session_id"))
                            }
                        }
                        val icedJson = request.messages.first { it.role == "tool" && it.toolCallId == "q-iced" }.content
                        assertFalse("dropped oversized memory tail must not be leaked", icedJson.contains("超长预算裁剪"))
                        // Retract unique trace via target_text (must force pending), colliding traces via target_text (must trigger AMBIGUOUS_TARGET), "招牌冰美式" via target_text (must trigger AMBIGUOUS_TARGET), and clipped tail (must return UNKNOWN_TARGET).
                        TextChatResult.Success("", listOf(
                            ChatToolCall("r-trace", "agent_memory_update", """{"op":"retract","target_text":"银色沙滩","quote":""}"""),
                            ChatToolCall("r-dup", "agent_memory_update", """{"op":"retract","target_text":"雾色灯塔","quote":""}"""),
                            ChatToolCall("r-iced", "agent_memory_update", """{"op":"retract","target_text":"招牌冰美式","quote":""}"""),
                            ChatToolCall("r-tail", "agent_memory_update", """{"op":"retract","target_text":"超长预算裁剪","quote":""}"""),
                        ))
                    }
                    2 -> {
                        val tOut = request.messages.first { it.role == "tool" && it.toolCallId == "r-trace" }.content
                        val dupOut = request.messages.first { it.role == "tool" && it.toolCallId == "r-dup" }.content
                        val iOut = request.messages.first { it.role == "tool" && it.toolCallId == "r-iced" }.content
                        val tailOut = request.messages.first { it.role == "tool" && it.toolCallId == "r-tail" }.content
                        ambiguousOut = iOut
                        sawTracePending = tOut.contains("pending_confirmation") && tOut.contains("true")
                        sawAmbiguous = iOut.contains("AMBIGUOUS_TARGET")
                        sawTailRejected = tailOut.contains("UNKNOWN_TARGET")
                        val dupJson = JSONObject(dupOut)
                        sawDupAmbiguous = dupJson.optString("error") == "AMBIGUOUS_TARGET"
                        val dupTarget = dupJson.getJSONArray("candidates").getJSONObject(0).getString("target")
                        TextChatResult.Success("", listOf(
                            ChatToolCall("r-dup-alias", "agent_memory_update", """{"op":"retract","target":"$dupTarget","quote":""}"""),
                        ))
                    }
                    3 -> {
                        val dupAliasOut = request.messages.first { it.role == "tool" && it.toolCallId == "r-dup-alias" }.content
                        sawDupAliasPending = dupAliasOut.contains("pending_confirmation") && dupAliasOut.contains("true")
                        TextChatResult.Success("好的")
                    }
                    else -> TextChatResult.Success("好的")
                }
            }
        }, onToolActivity = { activities += it })
        assertTrue("expected Success, got: $res", res is TextChatResult.Success)
        assertTrue("retracting <20 clarity trace via target_text must go pending", sawTracePending)
        assertTrue("colliding <20 clarity traces must return AMBIGUOUS_TARGET", sawDupAmbiguous)
        assertTrue("retracting <20 clarity trace via disambiguation alias must go pending", sawDupAliasPending)
        assertTrue("recalled memB must join next-hop visibleTargets and trigger AMBIGUOUS_TARGET, got: $ambiguousOut", sawAmbiguous)
        assertTrue("clipped memory tail must not match target_text", sawTailRejected)
        outboundToolPayloads.forEach { payload ->
            assertFalse("outbound must strip source_session_id: $payload", payload.contains("source_session_id"))
            assertFalse("outbound must strip start_message_id: $payload", payload.contains("start_message_id"))
            assertFalse("outbound must strip memory_ref: $payload", payload.contains("memory_ref"))
            assertFalse("outbound must strip tool-rt- raw id: $payload", payload.contains("tool-rt-"))
        }
        val successRecall = activities.filter { it.tool == "agent_recall_search" && it.state == "success" }
        assertTrue("RecallContentCapture must preserve valid refs from internal output", successRecall.any { act ->
            val captured = act.recallRefs
            !captured.isNullOrEmpty() && captured.all { r -> r != null }
        })
        assertTrue(ChatLedger(store).finishWithMemory(turn.id, turn.attempt, "好的", onCompleted = { tools.commit(it) }))
        assertNotNull("trace memory must survive pending approval", repo.memories(role).firstOrNull { it.id == "tool-rt-trace" })
        assertNotNull("dup trace 1 must survive pending approval", repo.memories(role).firstOrNull { it.id == "tool-rt-dup1" })
        assertNotNull("dup trace 2 must survive pending approval", repo.memories(role).firstOrNull { it.id == "tool-rt-dup2" })
        assertNotNull("memA must not be deleted on ambiguous match", repo.memories(role).firstOrNull { it.id == "tool-rt-a" })
    }

    @Test fun redTeamWriteOffAppointmentSameHopGuardAndAcceptCandidatePreservesCore() = withEnv { store, repo, _, role ->
        // 1) immediateWrite=false + contactScheduling=true still allows AppointmentTool binding by memory_text.
        repo.saveMemoryRules(MemoryRules(immediateWrite = false, proactiveRecall = false))
        repo.tx { db ->
            db.execSQL("INSERT OR REPLACE INTO companion_state(role,policy,policy_version,epoch) VALUES(?,'enabled',1,1)", arrayOf(role))
        }
        val visible = repo.manualSave(role, null, "每周三傍晚去河边跑步", MemoryCategory.STATE_FACT, false, false, MemoryAbout.USER)
        val turnOff = ChatLedger(store).begin(role, "周三记得提醒我跑步", cfg.id)
        val refsOff = repo.references(role, "周三记得提醒我跑步", turnOff.userMessageId)
        val reqOff = CompanionPrompt.build(Friend(role, "晚星", "温和"), RolePrompts(), emptyList(), "周三记得提醒我跑步", refsOff.valid, currentMessageId = turnOff.userMessageId) as PromptBuild.Ready
        val toolsOff = MemoryTools(repo, turnOff, "周三记得提醒我跑步", refsOff, allowWrite = false, contactChanged = {}, contactTime = System.currentTimeMillis(), contactScheduling = true) { true }
        var stepOff = 0
        var offBoundOk = false
        toolsOff.run(cfg, "synthetic-only", reqOff.request, object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return if (stepOff++ == 0) {
                    TextChatResult.Success("", listOf(ChatToolCall("ap1", AppointmentTool.NAME, """{"action":"set","mode":"remind","when":"2小时后","content":"提醒跑步","memory_text":"去河边跑步"}""")))
                } else {
                    offBoundOk = JSONObject(request.messages.last { it.role == "tool" }.content).optBoolean("success")
                    TextChatResult.Success("好的")
                }
            }
        })
        assertTrue("AppointmentTool must bind visible memory_text even when immediateWrite=false", offBoundOk)
        val boundCount = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM companion_opportunities WHERE role=? AND memory_id=?", arrayOf(role, visible.id)).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(1, boundCount)
        assertTrue(ChatLedger(store).finish(turnOff.id, turnOff.attempt, "好的"))

        // 2) immediateWrite=true: same-hop add + appointment guessing M1 must fail.
        repo.saveMemoryRules(MemoryRules(immediateWrite = true, proactiveRecall = false))
        val turnSame = ChatLedger(store).begin(role, "明天去爬山提醒我", cfg.id)
        val refsSame = repo.references(role, "明天去爬山提醒我", turnSame.userMessageId)
        val reqSame = TextChatRequest(listOf(WireMessage("system", "r"), WireMessage("user", "明天去爬山提醒我", sourceMessageId = turnSame.userMessageId.toString())))
        val toolsSame = MemoryTools(repo, turnSame, "明天去爬山提醒我", refsSame, allowWrite = true, contactChanged = {}, contactTime = System.currentTimeMillis(), contactScheduling = true) { true }
        var stepSame = 0
        var sameHopApptFailed = false
        toolsSame.run(cfg, "synthetic-only", reqSame, object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return if (stepSame++ == 0) {
                    TextChatResult.Success("", listOf(
                        ChatToolCall("add1", "agent_memory_update", """{"op":"add","content":"明天去爬山","category":"COMMITMENT_OPEN","about":"USER","quote":"明天去爬山"}"""),
                        ChatToolCall("ap2", AppointmentTool.NAME, """{"action":"set","mode":"remind","when":"3小时后","content":"爬山","memory_id":"M1"}"""),
                    ))
                } else {
                    val apOut = JSONObject(request.messages.first { it.role == "tool" && it.toolCallId == "ap2" }.content)
                    sameHopApptFailed = !apOut.optBoolean("success")
                    TextChatResult.Success("好的")
                }
            }
        })
        assertTrue("same-hop AppointmentTool guessing M1 from sibling add must be rejected", sameHopApptFailed)

        // 3) P0-6: locked non-core modify candidate -> user sets core=true -> accept keeps core=true and locked=true.
        val target = repo.manualSave(role, null, "喜欢蓝莓蛋糕", MemoryCategory.PREFERENCE_BOUNDARY, core = false, locked = true, about = MemoryAbout.USER)
        repo.tx { db ->
            repo.candidate(db, role, target.id, target.copy(text = "改喜欢草莓蛋糕", core = false, locked = true), "锁定或核心记忆受保护", "cand-core-keep")
        }
        repo.chooseCore(role, target.id, target.version, true)
        val afterCore = repo.memories(role).single { it.id == target.id }
        assertTrue(afterCore.core)
        repo.resolveCandidate(role, "cand-core-keep", accept = true, expectedTargetVersion = afterCore.version)
        val finalMem = repo.memories(role).single { it.id == target.id }
        assertEquals("改喜欢草莓蛋糕", finalMem.text)
        assertTrue("accepting old non-core candidate must preserve latest core=true", finalMem.core)
        assertTrue("accepting candidate must preserve latest locked=true", finalMem.locked)
    }
}
