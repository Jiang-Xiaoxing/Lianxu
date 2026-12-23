package app.lianxu.independent

import org.json.JSONObject
import app.lianxu.independent.ThinkingMode.*
import org.junit.Assert.*
import org.junit.Test

/** 思考参数表与合并规则：只验本地请求体，不打开网络，也不调用真实 API。 */
class ThinkingFieldsTest {
    private val deepSeekBase="https://api.deepseek.com/v1"
    private val goBase="https://opencode.ai/inference/go/openai/v1"
    private val customBase="https://my-gateway.example.com/v1"

    private fun config(provider:String,base:String,model:String,mode:ThinkingMode,custom:String="")=
        ModelConfig("t","合成",provider,base,model,thinkingMode=mode.key,thinkingCustom=custom)

    private fun deepSeek(mode:ThinkingMode,model:String="deepseek-flash",base:String=deepSeekBase)=
        config("deepseek",base,model,mode)

    private fun go(mode:ThinkingMode,model:String="glm-5.3",base:String=goBase)=
        config("opencode-go",base,model,mode)

    private fun bodyOf(c:ModelConfig):JSONObject {
        val request=TextChatRequest(listOf(WireMessage("user","hi")),outputLimit=256)
        return ChatWire.body(c,request,false)
    }

    private fun firstText(body:JSONObject):String {
        val content=body.getJSONArray("messages").getJSONObject(0).get("content")
        return if(content is org.json.JSONArray) content.getJSONObject(0).getString("text") else content as String
    }

    private fun assertNoThinkingFields(body:JSONObject,label:String=""){
        for(key in listOf("thinking","reasoning_effort","enable_thinking","thinking_budget","reasoning"))
            assertFalse("$label 不应写 $key",body.has(key))
    }

    private fun assertCommonBody(body:JSONObject,model:String,tokenLimitField:String="max_tokens"){
        assertEquals(model,body.getString("model"))
        assertFalse(body.getBoolean("stream"))
        assertEquals(256,body.getInt(tokenLimitField))
        assertEquals("hi",firstText(body))
    }

    @Test fun deepSeekFlashSendsThinkingAndEffortForLowHighMax(){
        for(mode in listOf(ThinkingMode.LOW,ThinkingMode.HIGH,ThinkingMode.MAX)){
            val body=bodyOf(deepSeek(mode))
            assertCommonBody(body,"deepseek-flash")
            val thinking=body.getJSONObject("thinking")
            assertEquals(1,thinking.length())
            assertEquals("enabled",thinking.getString("type"))
            assertEquals(mode.key,body.getString("reasoning_effort"))
            assertFalse(body.has("enable_thinking"))
        }
    }

    @Test fun deepSeekOffOnlyWritesDisabledThinking(){
        val body=bodyOf(deepSeek(ThinkingMode.OFF))
        assertCommonBody(body,"deepseek-flash")
        val thinking=body.getJSONObject("thinking")
        assertEquals(1,thinking.length())
        assertEquals("disabled",thinking.getString("type"))
        assertFalse(body.has("reasoning_effort"))
        assertFalse(body.has("enable_thinking"))
    }

    @Test fun deepSeekDefaultWritesNothing(){
        val body=bodyOf(deepSeek(ThinkingMode.DEFAULT))
        assertCommonBody(body,"deepseek-flash")
        assertNoThinkingFields(body,"deepseek-flash/default")
    }

    @Test fun goModelsSendOnlyReasoningEffortForLowHighMax(){
        for(model in listOf("glm-5.3","deepseek-v4.1-flash")){
            for(mode in listOf(ThinkingMode.LOW,ThinkingMode.HIGH,ThinkingMode.MAX)){
                val body=bodyOf(go(mode,model))
                assertCommonBody(body,model)
                assertEquals(mode.key,body.getString("reasoning_effort"))
                assertFalse("$model/$mode 不应写 thinking",body.has("thinking"))
                assertFalse(body.has("enable_thinking"))
            }
        }
    }

    @Test fun goOffAndDefaultSendNoReasoningFields(){
        for(model in listOf("glm-5.3","deepseek-v4.1-flash")){
            for(mode in listOf(ThinkingMode.OFF,ThinkingMode.DEFAULT)){
                val body=bodyOf(go(mode,model))
                assertCommonBody(body,model)
                assertNoThinkingFields(body,"$model/$mode")
            }
        }
    }

    @Test fun legacyOnMapsToHighOnBothVerifiedRoutes(){
        val direct=bodyOf(deepSeek(ThinkingMode.ON))
        assertEquals("enabled",direct.getJSONObject("thinking").getString("type"))
        assertEquals("high",direct.getString("reasoning_effort"))

        val gateway=bodyOf(go(ThinkingMode.ON))
        assertEquals("high",gateway.getString("reasoning_effort"))
        assertFalse(gateway.has("thinking"))
    }

    @Test fun lowercaseKeysAndEffectiveModeFollowEachVerifiedRoute(){
        assertEquals(ThinkingMode.DEFAULT,ThinkingFields.mode("default"))
        assertEquals(ThinkingMode.OFF,ThinkingFields.mode("off"))
        assertEquals(ThinkingMode.ON,ThinkingFields.mode("on"))
        assertEquals(ThinkingMode.LOW,ThinkingFields.mode("low"))
        assertEquals(ThinkingMode.HIGH,ThinkingFields.mode("high"))
        assertEquals(ThinkingMode.MAX,ThinkingFields.mode("max"))
        assertEquals(ThinkingMode.DEFAULT,ThinkingFields.mode("nonsense"))

        assertEquals(listOf(ThinkingMode.DEFAULT,ThinkingMode.OFF,ThinkingMode.LOW,ThinkingMode.HIGH,ThinkingMode.MAX),ThinkingFields.options(deepSeek(ThinkingMode.DEFAULT)))
        assertEquals(listOf(ThinkingMode.DEFAULT,ThinkingMode.OFF,ThinkingMode.LOW,ThinkingMode.HIGH,ThinkingMode.MAX),ThinkingFields.options(deepSeek(ThinkingMode.DEFAULT,base="https://api.deepseek.com")))
        assertEquals(listOf(ThinkingMode.DEFAULT,ThinkingMode.LOW,ThinkingMode.HIGH,ThinkingMode.MAX),ThinkingFields.options(go(ThinkingMode.DEFAULT)))

        for(mode in listOf(ThinkingMode.LOW,ThinkingMode.HIGH,ThinkingMode.MAX)){
            assertEquals(mode,ThinkingFields.effectiveMode(deepSeek(mode)))
            assertEquals(mode,ThinkingFields.effectiveMode(go(mode)))
        }
        assertEquals(ThinkingMode.OFF,ThinkingFields.effectiveMode(deepSeek(ThinkingMode.OFF)))
        assertEquals(ThinkingMode.DEFAULT,ThinkingFields.effectiveMode(go(ThinkingMode.OFF)))
        assertEquals(ThinkingMode.HIGH,ThinkingFields.effectiveMode(deepSeek(ThinkingMode.ON)))
        assertEquals(ThinkingMode.HIGH,ThinkingFields.effectiveMode(go(ThinkingMode.ON)))
    }

    @Test fun wrongGatewayOrUnverifiedModelOnlyFollowsDefault(){
        val routes=listOf(
            deepSeek(ThinkingMode.LOW,base="https://api.deepseek.com.example/v1"),
            deepSeek(ThinkingMode.LOW,base="https://proxy.example/v1"),
            deepSeek(ThinkingMode.LOW,model="deepseek-chat"),
            go(ThinkingMode.LOW,base="https://opencode.ai/v1"),
            go(ThinkingMode.LOW,model="glm-5.2"),
            config("opendesign-go",ProviderPresets.get("opendesign-go").base,"mimo-v2.6-pro",ThinkingMode.HIGH),
            config("openai",deepSeekBase,"deepseek-flash",ThinkingMode.LOW)
        )
        for(route in routes){
            assertEquals(listOf(ThinkingMode.DEFAULT),ThinkingFields.options(route))
            for(mode in ThinkingMode.entries){
                val stored=route.copy(thinkingMode=mode.key)
                assertEquals("${route.providerId}/${route.baseUrl}/${route.modelId}/$mode",ThinkingMode.DEFAULT,ThinkingFields.effectiveMode(stored))
                assertNoThinkingFields(bodyOf(stored),"${route.providerId}/${route.baseUrl}/${route.modelId}/$mode")
            }
        }
    }

    // 未确知路由完全不发思考参数：不再按服务商名称或旧字段规则猜测。
    @Test fun unknownRouteNeverSendsAnyThinkingFields(){
        val route=config("zhipu-cn","https://open.bigmodel.cn/api/paas/v4","glm-4.7",ThinkingMode.LOW)
        assertEquals(listOf(ThinkingMode.DEFAULT),ThinkingFields.options(route))
        for(mode in ThinkingMode.entries){
            assertNoThinkingFields(bodyOf(route.copy(thinkingMode=mode.key)),"zhipu-cn/$mode")
        }
    }

    @Test fun customPresetMergesTheWholeSnippet(){
        val body=bodyOf(config("custom",customBase,"my-model",ThinkingMode.DEFAULT,"""{"reasoning_effort":"high","thinking":{"type":"disabled"}}"""))
        assertEquals("high",body.getString("reasoning_effort"))
        assertEquals("disabled",body.getJSONObject("thinking").getString("type"))
        assertCommonBody(body,"my-model")
    }

    @Test fun customSnippetCannotOverwriteProgramFields(){
        val error=ThinkingFields.customError("""{"model":"hijack","reasoning_effort":"low"}""")
        assertNotNull(error);assertTrue(error!!.contains("model"))
        val body=bodyOf(config("custom",customBase,"my-model",ThinkingMode.DEFAULT,"""{"model":"hijack","max_tokens":1}"""))
        assertEquals("my-model",body.getString("model"))
        assertEquals(256,body.getInt("max_tokens"))
    }

    @Test fun customSnippetRejectsNonObjectsAndBrokenJson(){
        assertNotNull(ThinkingFields.customError("reasoning_effort=high"))
        assertNotNull(ThinkingFields.customError("""{"reasoning_effort":}"""))
        assertNotNull(ThinkingFields.customError("{}"))
        assertNull(ThinkingFields.customError(""))
        assertNull(ThinkingFields.customError("""{"reasoning_effort":"high"}"""))
    }

    @Test fun anthropicOfficialRulesFollowTheDocumentedModelFamilies() {
        val base = "https://api.anthropic.com/v1"
        assertEquals(listOf(DEFAULT, OFF, ON, LOW, MEDIUM, HIGH, MAX), ThinkingFields.options(config("anthropic", base, "claude-haiku-5-5", DEFAULT)))
        assertEquals(listOf(DEFAULT, ON, LOW, MEDIUM, HIGH, MAX), ThinkingFields.options(config("anthropic", "https://api.anthropic.com", "claude-sonnet-5-5", DEFAULT)))
        assertEquals(listOf(DEFAULT, OFF, LOW, MEDIUM, HIGH, MAX), ThinkingFields.options(config("anthropic", base, "claude-sonnet-4-5", DEFAULT)))
        assertEquals(listOf(DEFAULT, OFF, LOW, MEDIUM, HIGH, MAX), ThinkingFields.options(config("anthropic", base, "claude-3-7-sonnet-latest", DEFAULT)))
        assertEquals(listOf(DEFAULT), ThinkingFields.options(config("anthropic", base, "claude-3-5-haiku-20241022", DEFAULT)))
        assertEquals(listOf(DEFAULT), ThinkingFields.options(config("anthropic", "https://relay.example.com/v1", "claude-haiku-5-5", DEFAULT)))
        assertEquals(listOf(DEFAULT), ThinkingFields.options(config("custom-anthropic", "https://relay.example.com", "claude-haiku-5-5", DEFAULT)))
        assertNoThinkingFields(bodyOf(config("anthropic", base, "claude-3-5-haiku-20241022", HIGH)))
    }

    @Test fun anthropicAdaptiveAndBudgetBodiesMatchTheirDocumentedShapes() {
        val base = "https://api.anthropic.com/v1"
        val adaptive = bodyOf(config("anthropic", base, "claude-haiku-5-5", HIGH))
        assertEquals("adaptive", adaptive.getJSONObject("thinking").getString("type"))
        assertEquals("high", adaptive.getJSONObject("output_config").getString("effort"))
        val wide = ChatWire.body(config("anthropic", base, "claude-sonnet-4-5", MEDIUM), TextChatRequest(listOf(WireMessage("user", "hi")), outputLimit = 65536), false)
        assertEquals("enabled", wide.getJSONObject("thinking").getString("type"))
        assertEquals(4096, wide.getJSONObject("thinking").getInt("budget_tokens"))
        assertFalse(wide.has("output_config"))
        val tight = ChatWire.body(config("anthropic", base, "claude-sonnet-4-5", HIGH), TextChatRequest(listOf(WireMessage("user", "hi")), outputLimit = 4096), false)
        assertFalse(tight.has("thinking"))
        val sonnet = config("anthropic", base, "claude-sonnet-4-5", MEDIUM).copy(outputTokens = 65536)
        assertTrue(ThinkingFields.describe(sonnet).contains("budget_tokens"))
        assertTrue(ThinkingFields.describe(sonnet.copy(outputTokens = 2048)).contains("输出上限太小"))
    }

    @Test fun goClaudeRouteUsesAnthropicFieldsWhileOtherGoAnthropicModelsStayDefault() {
        val route = go(HIGH, "claude-haiku-5-5")
        assertEquals(listOf(DEFAULT, OFF, ON, LOW, MEDIUM, HIGH, MAX), ThinkingFields.options(route))
        val body = bodyOf(route)
        assertEquals("adaptive", body.getJSONObject("thinking").getString("type"))
        assertEquals("high", body.getJSONObject("output_config").getString("effort"))
        assertFalse(body.has("reasoning_effort"))
        assertEquals("disabled", bodyOf(go(OFF, "claude-haiku-5-5")).getJSONObject("thinking").getString("type"))
        for (model in listOf("qwen4-max", "qwen3.7-plus", "minimax-m3")) {
            assertEquals(model, listOf(DEFAULT), ThinkingFields.options(go(HIGH, model)))
            assertNoThinkingFields(bodyOf(go(HIGH, model)), model)
        }
        assertTrue(ThinkingFields.describe(route).contains("output_config"))
    }

    @Test fun customAnthropicSnippetMergesIntoTheMessagesBodyAndProgramFieldsStayProtected() {
        val body = bodyOf(config("custom-anthropic", "https://relay.example.com/anthropic", "relay-model", DEFAULT, """{"thinking":{"type":"disabled"},"top_k":5}"""))
        assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
        assertEquals(5, body.getInt("top_k"))
        assertEquals("relay-model", body.getString("model"))
        assertEquals(256, body.getInt("max_tokens"))
        assertNull(ThinkingFields.customError("""{"system":"x"}""", anthropic = false))
        assertNotNull(ThinkingFields.customError("""{"system":"x"}""", anthropic = true))
        assertTrue(validModelMetadata(config("custom", customBase, "legacy-model", DEFAULT, """{"system":"legacy"}""")))
        assertFalse(validModelMetadata(config("custom-anthropic", "https://relay.example.com/anthropic", "relay-model", DEFAULT, """{"system":"hijack"}""")))
        val guarded = bodyOf(config("custom-anthropic", "https://relay.example.com/anthropic", "relay-model", DEFAULT, """{"system":"hijack","top_k":1}"""))
        assertFalse(guarded.has("system"))
        assertFalse(guarded.has("top_k"))

        // Custom enabled thinking budget must be skipped on small-output requests (e.g. sticker auto-labeling at 256 tokens).
        val budgeted = config("custom-anthropic", "https://relay.example.com/anthropic", "relay-model", DEFAULT, """{"thinking":{"type":"enabled","budget_tokens":4096},"top_k":5}""")
        val smallBody = ChatWire.body(budgeted, TextChatRequest(listOf(WireMessage("user", "hi")), outputLimit = 256), false)
        assertFalse(smallBody.has("thinking"))
        assertEquals(5, smallBody.getInt("top_k"))
        val largeBody = ChatWire.body(budgeted, TextChatRequest(listOf(WireMessage("user", "hi")), outputLimit = 8192), false)
        assertEquals(4096, largeBody.getJSONObject("thinking").getInt("budget_tokens"))

        // Claude Sonnet 5.5 and Opus 5.5 reject thinking.type=disabled, so OFF falls back to DEFAULT.
        for (modelId in listOf("claude-sonnet-5-5", "claude-opus-5-5")) {
            val route = config("anthropic", "https://api.anthropic.com/v1", modelId, OFF)
            assertFalse(OFF in ThinkingFields.options(route))
            assertEquals(DEFAULT, ThinkingFields.effectiveMode(route))
            assertNoThinkingFields(bodyOf(route), modelId)
        }
    }

    @Test fun unknownStoredModeFallsBackToDefault(){
        assertEquals(ThinkingMode.DEFAULT,ThinkingFields.mode("nonsense"))
        assertEquals(ThinkingMode.OFF,ThinkingFields.mode("off"))
    }

    @Test fun savedConfigKeepsThinkingButOldConfigStillLoads(){
        val withThinking=deepSeek(ThinkingMode.OFF)
        assertEquals(withThinking,withThinking.copy())
        assertEquals(ThinkingMode.DEFAULT.key,ModelConfig("t","a","deepseek",deepSeekBase,"deepseek-flash").thinkingMode)
        assertEquals("",ModelConfig("t","a","deepseek",deepSeekBase,"deepseek-flash").thinkingCustom)
    }
    @Test fun everyOfficialPresetHasAWireContractAndDefaultSendsNothing() {
        val scenarios = mapOf(
            "deepseek" to Triple("deepseek-v4.1-flash-1017", HIGH, """{"thinking":{"type":"enabled"},"reasoning_effort":"high"}"""),
            "opencode-go" to Triple("hy4", OFF, """{"reasoning_effort":"none"}"""),
            "opendesign-go" to Triple("minimax-m4", MEDIUM, """{"reasoning_effort":"medium"}"""),
            "openai" to Triple("gpt-5.6-terra", OFF, """{"reasoning_effort":"none"}"""),
            "openrouter" to Triple("anthropic/claude-sonnet-5", HIGH, """{"reasoning":{"effort":"high"}}"""),
            "gemini" to Triple("gemini-4-neon", MEDIUM, """{"reasoning_effort":"medium"}"""),
            "mimo" to Triple("mimo-v2.6-pro", ON, """{"thinking":{"type":"enabled"}}"""),
            "zhipu-cn" to Triple("GLM-5.3-FlashX", LOW, """{"thinking":{"type":"enabled"},"reasoning_effort":"low"}"""),
            "moonshot" to Triple("kimi-k3", MAX, """{"reasoning_effort":"max"}"""),
            "moonshot-cn" to Triple("kimi-k2.6", OFF, """{"thinking":{"type":"disabled"}}"""),
            "minimax-cn" to Triple("MiniMax-M3", ON, """{"thinking":{"type":"adaptive"}}"""),
            "minimax-intl" to Triple("MiniMax-M3.1-Flash", MEDIUM, """{"reasoning_effort":"medium"}"""),
            "stepfun-cn" to Triple("step-5", MAX, """{"reasoning_effort":"max"}"""),
            "stepfun-intl" to Triple("step-3.5-flash", LOW, """{"reasoning_effort":"low"}"""),
            "ark-cn" to Triple("doubao-seed-2-1-pro-260915", OFF, """{"reasoning_effort":"none"}"""),
            "bailian-cn" to Triple("deepseek-v4.1-flash", HIGH, """{"enable_thinking":true,"reasoning_effort":"high"}"""),
            "silicon-cn" to Triple("Pro/deepseek-ai/DeepSeek-V4", OFF, """{"enable_thinking":false}"""),
            "tokenhub-cn" to Triple("hy3", OFF, """{"thinking":{"type":"disabled"}}"""),
            "tokenhub-intl" to Triple("hy4-flash", ON, """{"thinking":{"type":"enabled"}}"""),
            "qianfan" to Triple("ernie-5.5-flash-preview", MEDIUM, """{"thinking":{"type":"enabled"},"reasoning_effort":"medium"}"""),
            "anthropic" to Triple("claude-haiku-5-5", HIGH, """{"thinking":{"type":"adaptive"},"output_config":{"effort":"high"}}"""),
            "custom-anthropic" to Triple("relay-model", DEFAULT, "{}")
        )
        assertEquals(ProviderPresets.all.map { it.id }.toSet() - setOf("custom", "custom-responses"), scenarios.keys)
        scenarios.forEach { (provider, scenario) ->
            val (model, mode, json) = scenario
            val route = config(provider, ProviderPresets.get(provider).base, model, mode)
            assertTrue(provider, mode in ThinkingFields.options(route))
            val actual = bodyOf(route)
            val tokenLimit = if (provider in setOf("openai", "mimo")) "max_completion_tokens" else "max_tokens"
            assertCommonBody(actual, model, tokenLimit)
            val baseline = bodyOf(route.copy(thinkingMode = DEFAULT.key))
            assertNoThinkingFields(baseline, provider)
            val expected = JSONObject(json)
            expected.keys().forEach { key -> assertEquals("$provider/$key", expected.get(key).toString(), actual.get(key).toString()) }
            assertEquals(provider, expected.keys().asSequence().toSet(), actual.keys().asSequence().toSet() - baseline.keys().asSequence().toSet())
        }
    }

    @Test fun forcedThinkingRoutesNeverSendIncompatibleOffOrMedium() {
        val cases = mapOf(
            "zhipu-cn" to "GLM-5.4", "opencode-go" to "glm-5.3", "opendesign-go" to "glm-5.3-flash",
            "moonshot" to "kimi-k3.1-pro", "bailian-cn" to "ZHIPU/GLM-5.4", "ark-cn" to "glm-5-4-261123"
        )
        for ((p, model) in cases) for (mode in listOf(OFF, MEDIUM)) {
            val config = config(p, ProviderPresets.get(p).base, model, mode)
            assertEquals(DEFAULT, ThinkingFields.effectiveMode(config))
            assertNoThinkingFields(bodyOf(config), "$p/$model/$mode")
        }
        for ((p, model) in listOf("minimax-cn" to "MiniMax-M4", "openai" to "gpt-6.2-sol",
            "bailian-cn" to "MiniMax/MiniMax-M3.1-Flash", "gemini" to "gemini-4-hydrogen")) {
            assertNoThinkingFields(bodyOf(config(p, ProviderPresets.get(p).base, model, OFF)), "$p/$model")
        }
    }

    @Test fun catalogTransportAndUntunableModelsDoNotAcquireEffort() {
        for (model in listOf("gpt-6-luna", "gpt-5.6-luna", "gemini-4-argon",
            "mimo-v2.6-pro", "kimi-k3", "step-5", "iceman-contributor-free")) {
            val route = go(HIGH, model)
            assertEquals(model, listOf(DEFAULT), ThinkingFields.options(route))
            assertNoThinkingFields(bodyOf(route), model)
        }
        val noControl = config("opendesign-go", ProviderPresets.get("opendesign-go").base, "mimo-v2.6-pro", ON)
        assertTrue(ThinkingFields.describe(noControl).contains("原档位不适用"))
        assertTrue(ThinkingFields.describe(noControl).contains("未提供推理强度调节"))
        assertTrue(ThinkingFields.describe(noControl.copy(baseUrl = "https://example.invalid/v1")).contains("尚未适配"))
        assertTrue(ThinkingFields.describe(go(MEDIUM, "minimax-m4")).contains("reasoning_effort=medium"))
        for (model in listOf("openrouter/auto", "openrouter/free", "openai/gpt-5-chat", "openai/o1-mini",
            "google/gemini-3.1-flash-lite-image", "qwen/qwen-tts")) {
            assertNoThinkingFields(bodyOf(config("openrouter", ProviderPresets.get("openrouter").base, model, HIGH)), model)
        }
        assertNoThinkingFields(bodyOf(config("ark-cn", ProviderPresets.get("ark-cn").base, "ep-20261209-fixture", HIGH)))
        for ((p, model) in listOf("silicon-cn" to "Qwen/Qwen3-Embedding-4B", "silicon-cn" to "Qwen/Qwen3-30B-A3B-Instruct-2507",
            "bailian-cn" to "qwen3.7-max-preview", "bailian-cn" to "qwen3.7-max-2026-05-17")) {
            assertNoThinkingFields(bodyOf(config(p, ProviderPresets.get(p).base, model, ON)), model)
        }
    }

    @Test fun verifiedRootsAllowExplicitHttpsPortAndRejectNearMatches() {
        assertEquals("high", bodyOf(go(HIGH, base = "https://OPENCODE.ai:443/inference/go/openai/v1/"))
            .getString("reasoning_effort"))
        assertEquals("low", bodyOf(deepSeek(LOW, base = "https://API.DEEPSEEK.COM:443/v1/"))
            .getString("reasoning_effort"))
        val workspace = "https://my-ws.cn-beijing.maas.aliyuncs.com:443/compatible-mode/v1/"
        val alibaba = config("bailian-cn", workspace, "kimi-k3.1-pro", MEDIUM)
        assertEquals("medium", bodyOf(alibaba).getString("reasoning_effort"))
        for (base in listOf(
            "http://my-ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
            "https://my-ws.cn-beijing.maas.aliyuncs.com.evil/compatible-mode/v1",
            "https://my-ws.cn-beijing.maas.aliyuncs.com:444/compatible-mode/v1",
            "https://user@my-ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
            "https://my-ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1?q=1",
            "https://my-ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1#fragment",
            "https://my-ws.cn-beijing.maas.aliyuncs.com/compatible-mode/%76%31",
            "https://dashscope.aliyuncs.com/v1"
        )) assertNoThinkingFields(bodyOf(alibaba.copy(baseUrl = base)), base)
    }

    @Test fun bailianStreamOnlyModelsNeverSendTheSwitchInNonStreamingCalls() {
        val route = config("bailian-cn", ProviderPresets.get("bailian-cn").base, "qwen3.5-27b", ON)
        val request = TextChatRequest(listOf(WireMessage("user", "synthetic")))
        assertTrue(ImageWire.body(route, request, stream = true).getBoolean("enable_thinking"))
        assertNoThinkingFields(ImageWire.body(route, request, stream = false))
        assertTrue(ThinkingFields.describe(route).contains("仅在流式请求中"))
    }

    @Test fun trueOnWinsBeforeLegacyOnToHighAndStampsKeepRawKeys(){val mimo=config("mimo",ProviderPresets.get("mimo").base,"mimo-v2.6-pro",ON);val medium=config("opendesign-go",ProviderPresets.get("opendesign-go").base,"minimax-m4",MEDIUM);for(route in listOf(mimo,mimo.copy(thinkingMode=OFF.key),medium,go(ON))){val saved=route.copy(contextTokens=64000,outputTokens=4096);assertTrue(saved.providerId+"/"+saved.thinkingMode,validModelMetadata(saved));val originalStamp=stableDigest(saved.toString());assertTrue(saved.matchesReceivedStamp(originalStamp));assertFalse(saved.copy(thinkingMode=DEFAULT.key).matchesReceivedStamp(originalStamp))};assertEquals(ON,ThinkingFields.effectiveMode(mimo));assertEquals(HIGH,ThinkingFields.effectiveMode(go(ON)));assertEquals(DEFAULT,ThinkingFields.effectiveMode(config("qianfan",ProviderPresets.get("qianfan").base,"glm-5.3",ON)))}

    @Test fun opencodeGoResponsesModelsSendReasoningEffort() {
        for ((model, modes) in listOf(
            "muse-spark-1.2-contributor" to listOf(DEFAULT, LOW, MEDIUM, HIGH),
            "muse-spark-1.3-contributor" to listOf(DEFAULT, LOW, MEDIUM, HIGH),
            "muse-ember-1.1-free" to listOf(DEFAULT, LOW, MEDIUM, HIGH, MAX),
            "subq-savant-1.4-free" to listOf(DEFAULT, LOW, HIGH, MAX),
            "grok-4.7" to listOf(DEFAULT, LOW, MEDIUM, HIGH)
        )) {
            val route = go(DEFAULT, model)
            assertEquals(model, modes, ThinkingFields.options(route))
            for (mode in modes) {
                val body = bodyOf(go(mode, model))
                // 每个档位都要摘要：默认档只发 summary，其余档位再追加 effort。
                val reasoning = body.getJSONObject("reasoning")
                assertEquals("$model/$mode", "auto", reasoning.getString("summary"))
                if (mode == DEFAULT) {
                    assertEquals("$model/$mode", 1, reasoning.length())
                    assertFalse("$model/$mode", reasoning.has("effort"))
                } else {
                    assertEquals("$model/$mode", mode.key, reasoning.getString("effort"))
                    assertEquals("$model/$mode", 2, reasoning.length())
                }
                assertFalse("$model/$mode", body.has("reasoning_effort"))
                assertFalse("$model/$mode", body.has("thinking"))
            }
        }
        assertEquals(DEFAULT, ThinkingFields.effectiveMode(go(OFF, "muse-spark-1.2-contributor")))
        assertEquals(HIGH, ThinkingFields.effectiveMode(go(ON, "muse-spark-1.2-contributor")))
    }

    @Test fun responsesDescribeMentionsTheSummaryItActuallySends() {
        val route = go(DEFAULT, "muse-spark-1.3-contributor")
        assertEquals("思考强度跟随模型默认，会发送 reasoning={summary:auto} 请求思考摘要。", ThinkingFields.describe(route))
        val medium = ThinkingFields.describe(go(MEDIUM, "muse-spark-1.3-contributor"))
        assertTrue(medium, medium.startsWith("会发送 reasoning={"))
        assertTrue(medium, medium.contains("summary:auto") && medium.contains("effort:medium"))
        assertTrue(medium, medium.startsWith("会发送 "))
        // 不适用档位回落到默认时，文案同样如实说明仍会请求摘要。
        val fallback = ThinkingFields.describe(go(OFF, "grok-4.7"))
        assertTrue(fallback, fallback.startsWith("原档位不适用于当前模型或地址。"))
        assertTrue(fallback, fallback.contains("reasoning={summary:auto}"))
        // 非 Responses 编码的默认档仍然如实说明「不写思考参数」。
        assertTrue(ThinkingFields.describe(go(DEFAULT, "glm-5.3")).contains("请求里不写思考参数"))
        assertTrue(ThinkingFields.describe(config("openrouter", ProviderPresets.get("openrouter").base, "openrouter/auto", DEFAULT))
            .contains("请求里不写思考参数"))
    }

    @Test fun legacyResponsesIncludeStaysReadableButStillRejectedForEditsAndRuntime(){
        val base="https://relay.example.com/v1"
        val legacyRaw="""{"include":["reasoning.encrypted_content"]}"""
        val legacy=config("custom-responses",base,"relay-model",HIGH,legacyRaw)
        assertTrue(validModelMetadata(legacy))
        assertNull(ThinkingFields.persistedCustomError(legacyRaw,responses=true))
        // Current edit/save, runtime conflict and description still reject protected include.
        assertNotNull(ThinkingFields.customError(legacyRaw,responses=true))
        assertTrue(ThinkingFields.customError(legacyRaw,responses=true)!!.contains("include"))
        assertNotNull(ThinkingFields.runtimeConflict(legacy))
        assertTrue(ThinkingFields.runtimeConflict(legacy)!!.contains("include"))
        assertEquals("当前自定义推理参数有误，请修正或清空。",ThinkingFields.describe(legacy))
        // Sending never writes the legacy protected include field from custom JSON.
        val body=ChatWire.body(legacy,TextChatRequest(listOf(WireMessage("user","hi")),outputLimit=256),false)
        assertFalse(body.has("include"))
        // Other protected fields and malformed JSON stay invalid for persistence too.
        assertNotNull(ThinkingFields.persistedCustomError("""{"store":false}""",responses=true))
        assertNotNull(ThinkingFields.persistedCustomError("""{"instructions":"x"}""",responses=true))
        assertNotNull(ThinkingFields.persistedCustomError("""{"system":"x"}""",anthropic=true))
        assertNotNull(ThinkingFields.persistedCustomError("""{"include":[]""",responses=true))
        // Non-Responses protocols retain their exact protected set.
        assertNotNull(ThinkingFields.persistedCustomError("""{"system":"x"}""",anthropic=true))
        assertNull(ThinkingFields.persistedCustomError("""{"include":["x"]}""",anthropic=false,responses=false))
    }

    @Test fun describePrefersActiveCustomReasoningAndReportsInvalidCustom(){
        val valid=config("opencode-go",ProviderPresets.get("opencode-go").base,"glm-5.3",HIGH,"""{"reasoning_effort":"low"}""")
        assertEquals("已启用自定义推理参数，将按下方自定义字段发送。",ThinkingFields.describe(valid))
        val validResponses=config("custom-responses","https://relay.example.com/v1","relay",HIGH,"""{"reasoning":{"effort":"low"}}""")
        assertEquals("已启用自定义推理参数，将按下方自定义字段发送。",ThinkingFields.describe(validResponses))
        val invalidResponses=config("custom-responses","https://relay.example.com/v1","relay",HIGH,"""{"store":false}""")
        assertEquals("当前自定义推理参数有误，请修正或清空。",ThinkingFields.describe(invalidResponses))
        val invalidAnthropic=config("anthropic",ProviderPresets.get("anthropic").base,"claude-haiku-5-5",HIGH,"""{"system":"hijack"}""")
        assertEquals("当前自定义推理参数有误，请修正或清空。",ThinkingFields.describe(invalidAnthropic))
    }

    @Test fun customResponsesSnippetMergesAndProtectsProgramFields() {
        val base = "https://relay.example.com/v1"
        val body = bodyOf(config("custom-responses", base, "relay-model", DEFAULT, """{"reasoning":{"effort":"high"},"top_k":5}"""))
        assertEquals("high", body.getJSONObject("reasoning").getString("effort"))
        assertEquals(5, body.getInt("top_k"))
        assertNull(ThinkingFields.customError("""{"reasoning":{"effort":"high"}}""", responses = true))
        assertNotNull(ThinkingFields.customError("""{"instructions":"x"}""", responses = true))
        assertNotNull(ThinkingFields.customError("""{"input":[]}""", responses = true))
        assertNotNull(ThinkingFields.customError("""{"max_output_tokens":1}""", responses = true))
        assertNotNull(ThinkingFields.customError("""{"store":false}""", responses = true))
        assertNull(ThinkingFields.customError("""{"instructions":"x"}"""))
        assertTrue(validModelMetadata(config("custom-responses", base, "m", DEFAULT, """{"reasoning":{"effort":"high"}}""")))
        assertFalse(validModelMetadata(config("custom-responses", base, "m", DEFAULT, """{"store":false}""")))
        assertTrue(validModelMetadata(config("custom", customBase, "m", DEFAULT, """{"store":false}""")))
    }

    @Test fun opencodeGoChatCatalogInheritsTextContinuationAndNewFallbackModels() {
        fun catalog(mode:ThinkingMode,model:String,efforts:Set<String>?,reasoningField:String?=null,apis:Set<String> = setOf("chat-completions"),recommendedApi:String?=null)=
            go(mode,model).withCatalog(ModelDirectoryEntry(model,apis,recommendedApi,efforts,reasoningField=reasoningField))
        val reasoned=catalog(HIGH,"future-go-model",setOf("low","high","max"),"reasoning_content")
        assertEquals(listOf(DEFAULT,LOW,HIGH,MAX),ThinkingFields.options(reasoned))
        assertEquals("high",bodyOf(reasoned).getString("reasoning_effort"))
        assertTrue(ThinkingFields.supportsTextContinuation(reasoned))
        assertTrue(StructuredResponsePolicy.supportsReasoningContinuation(reasoned))
        // reasoning_field still enables continuation when the catalog lists no adjustable efforts.
        val noEffort=catalog(DEFAULT,"future-go-model",emptySet(),"reasoning_content")
        assertEquals(listOf(DEFAULT),ThinkingFields.options(noEffort))
        assertTrue(ThinkingFields.supportsTextContinuation(noEffort))
        // Directory without reasoning_field and outside the Go fallback table keeps continuation off.
        val plain=catalog(DEFAULT,"future-go-model",setOf("low","high"))
        assertEquals(listOf(DEFAULT,LOW,HIGH),ThinkingFields.options(plain))
        assertFalse(ThinkingFields.supportsTextContinuation(plain))
        // Online Chat Completions entries inherit fallback-table continuation even when efforts are listed.
        val step5=catalog(HIGH,"step-5",setOf("low","high","max"))
        assertEquals(listOf(DEFAULT,LOW,HIGH,MAX),ThinkingFields.options(step5))
        assertEquals("high",bodyOf(step5).getString("reasoning_effort"))
        assertTrue(ThinkingFields.supportsTextContinuation(step5))
        // No catalog keeps step-5 on the existing NONE contract.
        assertEquals(listOf(DEFAULT),ThinkingFields.options(go(HIGH,"step-5")))
        assertNoThinkingFields(bodyOf(go(HIGH,"step-5")),"step-5")
        // reasoning_field belongs to Chat Completions only, not Responses/Anthropic routes.
        val responses=catalog(DEFAULT,"future-go-model",setOf("low","high"),"reasoning_content",
            setOf("responses","chat-completions"),"responses")
        assertEquals(listOf(DEFAULT,LOW,HIGH),ThinkingFields.options(responses))
        assertFalse(ThinkingFields.supportsTextContinuation(responses))
        // Four new Go Chat models are present in the offline fallback table with the shared effort contract.
        for(model in listOf("kimi-k3.2-flash","deepseek-v4.1-flash-fast","glm-5.3-fast","kimi-k3.1-pro-fast")){
            val route=go(DEFAULT,model)
            assertEquals(model,listOf(DEFAULT,LOW,HIGH,MAX),ThinkingFields.options(route))
            assertTrue(model,ThinkingFields.supportsTextContinuation(route))
            for(mode in listOf(LOW,HIGH,MAX)){
                val body=bodyOf(go(mode,model))
                assertCommonBody(body,model)
                assertEquals(mode.key,body.getString("reasoning_effort"))
                assertFalse(body.has("thinking"))
            }
            for(mode in listOf(DEFAULT,OFF,MEDIUM)){
                assertCommonBody(bodyOf(go(mode,model)),model)
                assertNoThinkingFields(bodyOf(go(mode,model)),"$model/$mode")
            }
        }
    }

    @Test fun dotNestedCustomPairsApplyToChatResponsesAndAnthropicBodies() {
        val chatThinkingRaw = requireNotNull(ThinkingPair("thinking.type", "enabled").encode())
        val chatThinking = bodyOf(config("custom", customBase, "chat-model", DEFAULT, chatThinkingRaw))
        assertEquals("chat-model", chatThinking.getString("model"))
        assertEquals("enabled", chatThinking.getJSONObject("thinking").getString("type"))
        val chatEffort = bodyOf(config("custom", customBase, "chat-model", DEFAULT,
            requireNotNull(ThinkingPair("reasoning.effort", "high").encode())))
        assertEquals("high", chatEffort.getJSONObject("reasoning").getString("effort"))

        val responsesRaw = requireNotNull(ThinkingPair("reasoning.effort", "high").encode())
        val responses = bodyOf(config("custom-responses", "https://relay.example.com/v1", "relay-model", DEFAULT, responsesRaw))
        assertEquals("relay-model", responses.getString("model"))
        assertEquals("high", responses.getJSONObject("reasoning").getString("effort"))
        // Responses 协议把顶层 thinking 视为受保护字段：整段自定义不会写入请求体。
        val blockedResponses = bodyOf(config("custom-responses", "https://relay.example.com/v1", "relay-model", DEFAULT, chatThinkingRaw))
        assertFalse(blockedResponses.has("thinking"))
        assertFalse(blockedResponses.has("reasoning"))

        val anthropicAdaptiveRaw = requireNotNull(ThinkingPair("thinking.type", "adaptive").encode())
        val anthropicAdaptive = bodyOf(config("custom-anthropic", "https://relay.example.com/anthropic", "relay-model", DEFAULT, anthropicAdaptiveRaw))
        assertEquals("adaptive", anthropicAdaptive.getJSONObject("thinking").getString("type"))
        val anthropicEffortRaw = requireNotNull(ThinkingPair("output_config.effort", "high").encode())
        val anthropicEffort = bodyOf(config("custom-anthropic", "https://relay.example.com/anthropic", "relay-model", DEFAULT, anthropicEffortRaw))
        assertEquals("high", anthropicEffort.getJSONObject("output_config").getString("effort"))
        assertFalse(anthropicEffort.has("thinking"))

        // 直接调用 ThinkingFields.apply 也写入同样的单层点号嵌套结构。
        val direct = JSONObject().put("model", "relay-model")
        ThinkingFields.apply(direct, config("custom-responses", "https://relay.example.com/v1", "relay-model", DEFAULT, responsesRaw))
        assertEquals("high", direct.getJSONObject("reasoning").getString("effort"))
    }
}
