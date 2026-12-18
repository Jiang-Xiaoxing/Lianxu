package app.lianxu.independent
import org.junit.Assert.*
import org.junit.Test

class ProviderCatalogTest {
 private fun config(p:String,m:String,base:String=ProviderPresets.get(p).base)=ModelConfig("c","synthetic",p,base,m)
 @Test fun uniquePresetsAndLegacyAddressesRemainUnchanged(){
  assertEquals(24,ProviderPresets.all.size);assertEquals(ProviderPresets.all.size,ProviderPresets.all.map{it.id}.toSet().size)
  mapOf("moonshot" to "https://api.moonshot.ai/v1","silicon-cn" to "https://api.siliconflow.cn/v1","deepseek" to "https://api.deepseek.com","minimax-cn" to "https://api.minimax.cn/v1","minimax-intl" to "https://api.minimax.io/v1").forEach{(id,url)->assertEquals(url,ProviderPresets.get(id).base)}
  assertEquals("custom",ProviderPresets.get("unrecognized-old-id").id)
 }
 @Test fun newUrlsAndAuthAreExplicit(){
  mapOf("gemini" to "https://generativelanguage.googleapis.com/v1beta/openai","tokenhub-cn" to "https://tokenhub.tencentmaas.com/v1","tokenhub-intl" to "https://tokenhub-intl.tencentmaas.com/v1","qianfan" to "https://qianfan.baidubce.com/v2","stepfun-cn" to "https://api.stepfun.com/v1","stepfun-intl" to "https://api.stepfun.ai/v1","moonshot-cn" to "https://api.moonshot.cn/v1","opencode-go" to "https://opencode.ai/inference/go/openai/v1").forEach{(id,url)->val p=ProviderPresets.get(id);assertEquals(url,p.base);assertEquals("Authorization",p.authHeader);assertNull(ConfigRules.urlError(p.base))}
  assertNull(ProviderPresets.get("opencode-go").modelsPath);assertEquals("https://opencode.ai/inference/go/v1/models",ProviderPresets.get("opencode-go").modelsUrl);assertTrue(ProviderPresets.get("opencode-go").openAiChatModelsOnly);assertNull(ConfigRules.urlError(ProviderPresets.get("opencode-go").modelsUrl!!))
 }
 @Test fun regionsGroupWithoutDuplicatingBrands(){val groups=ProviderCatalog.groups(false,all=true);assertEquals(20,groups.size);for(n in listOf("腾讯 TokenHub","Moonshot / Kimi","阶跃星辰","MiniMax"))assertEquals(2,groups.single{it.name==n}.regions.size)}
 @Test fun openDesignGoUsesItsOwnBearerEndpointForCatalogAndConnectionTest() {
  val preset = ProviderPresets.get("opendesign-go")
  val route = config("opendesign-go", "deepseek-v4.1-flash")
  assertEquals("https://amr-link.open-design.ai/v1", preset.base)
  assertEquals("Authorization", preset.authHeader)
  assertEquals("models", preset.modelsPath)
  assertEquals("models", preset.testPath)
  for (fetchModels in listOf(true, false)) {
   assertEquals("https://amr-link.open-design.ai/v1/models", ModelDirectoryRules.url(route, preset, fetchModels))
  }
  val request = TextChatRequest(listOf(WireMessage("user", "synthetic")))
  assertFalse(ProviderCatalog.info(preset).sessionHeader)
  assertTrue(ProviderRequestMetadata.headers(route, request).isEmpty())
  assertFalse(ProviderRequestMetadata.blockedGoPreset(route))
  val defaultBody = ImageWire.body(route, request, stream = false)
  val highBody = ImageWire.body(route.copy(thinkingMode = "high"), request, stream = true)
  assertFalse(defaultBody.has("reasoning_effort"))
  assertEquals("high", highBody.getString("reasoning_effort"))
  assertFalse(highBody.has("thinking"))
  assertFalse(highBody.has("reasoning"))
  val mimo = route.copy(modelId = "mimo-v2.6-pro", thinkingMode = "on")
  assertFalse(ImageWire.body(mimo, request, stream = false).has("thinking"))
 }
 @Test fun openDesignGoAliasesFindOnlyItsChatGroup() {
  val preset = ProviderPresets.get("opendesign-go")
  assertEquals("OpenDesign Go", preset.label)
  for (query in listOf("opendesign", "opendesigngo", "corouter", "amr-link")) {
   val group = ProviderCatalog.groups(embedding = false, query = query).single()
   assertEquals(query, "OpenDesign Go", group.name)
   assertEquals(query, listOf(preset), group.regions)
  }
  assertTrue(ProviderCatalog.groups(embedding = true, query = "corouter").isEmpty())
 }
 @Test fun commonListStaysSmallAndSearchFindsNewAliases(){assertEquals(5,ProviderCatalog.groups(false).size);mapOf("谷歌" to "gemini","腾讯 新加坡" to "tokenhub-intl","文心" to "qianfan","opencodego" to "opencode-go","月之暗面" to "moonshot-cn","stepfun" to "stepfun-cn").forEach{(q,id)->assertTrue(q,ProviderCatalog.groups(false,q).flatMap{it.regions}.any{it.id==id})}}
 @Test fun embeddingServicesRequireDocumentedTextSupport(){val ids=ProviderCatalog.groups(true,all=true).flatMap{it.regions}.map{it.id};assertTrue(ids.containsAll(listOf("silicon-cn","openai","bailian-cn","zhipu-cn","gemini","tokenhub-cn","tokenhub-intl","qianfan","custom")));assertFalse(ids.any{it in setOf("ark-cn","opendesign-go","stepfun-cn","deepseek","anthropic","custom-anthropic","custom-responses")});assertTrue("opencode-go" in ids)}
 @Test fun modelIdsAreNotGuessedByEmbeddingSubstring(){assertEquals(ProviderModelKind.UNKNOWN,ProviderCatalog.modelKind(config("gemini","imaginary-embedding-unknown")));assertEquals(ProviderModelKind.TEXT_EMBEDDING,ProviderCatalog.modelKind(config("gemini","gemini-embedding-001")));assertEquals(ProviderModelKind.TEXT_EMBEDDING,ProviderCatalog.modelKind(config("silicon-cn","Qwen/Qwen3-Embedding-4B")))}
 @Test fun multimodalProtocolsAreNotSentToTextEndpoint(){for(c in listOf(config("ark-cn","doubao-embedding-vision-251215"),config("tokenhub-cn","kinfra-vl-embedding-8b"),config("bailian-cn","qwen3-vl-embedding")))assertEquals(ProviderModelKind.OTHER_PROTOCOL,ProviderCatalog.modelKind(c))}
 @Test fun overriddenAndCustomUrlsStayUnknownButEditable(){assertEquals(ProviderModelKind.UNKNOWN,ProviderCatalog.modelKind(config("gemini","gemini-embedding-001","https://example.invalid/original/v1")));assertEquals(ProviderModelKind.UNKNOWN,ProviderCatalog.modelKind(config("custom","my-vector-model","https://example.invalid/v1")));assertNull(ConfigRules.validate("custom","https://example.invalid/v1","my-vector-model","synthetic-only"))}
 @Test fun nonVectorPurposesExcludeBothKindsOfVectorsUnlessPreviouslySelected(){
     val chat=config("custom","old-text").copy(id="chat",baseUrl="https://example.invalid/v1")
     val known=config("gemini","gemini-embedding-001").copy(id="known")
     val explicit=chat.copy(id="explicit",embedding=true)
     val configs=listOf(chat,known,explicit)
     for (purpose in ModelPurpose.entries - ModelPurpose.EMBEDDING) {
         assertEquals(listOf(chat),ProviderCatalog.configurations(configs,purpose,""))
         assertEquals(listOf(chat,explicit),ProviderCatalog.configurations(configs,purpose,explicit.id))
     }
 }
 @Test fun goUsesTruthfulStableConversationMetadata(){val request=TextChatRequest(listOf(WireMessage("user","synthetic")),conversationId=ProviderRequestMetadata.conversation("role-a"));val first=ProviderRequestMetadata.headers(config("opencode-go","synthetic-model"),request);assertEquals("Lianxu (Android; companion-chat)",first["User-Agent"]);assertEquals(first,ProviderRequestMetadata.headers(config("opencode-go","synthetic-model"),request.copy(outputLimit=2049)));assertNotEquals(request.conversationId,ProviderRequestMetadata.conversation("role-b"));assertFalse(first["User-Agent"]!!.contains("coding-agent"));assertTrue(ProviderRequestMetadata.headers(config("custom","m","https://example.invalid/v1"),request).isEmpty())}
 @Test fun savedCurrentGoRouteIsRecognizedWithoutRewritingIt(){val c=config("custom","m","https://opencode.ai/inference/go/openai/v1/");assertTrue(ProviderRequestMetadata.headers(c,TextChatRequest(listOf(WireMessage("user","s")))).containsKey("x-opencode-session"));assertTrue(c.baseUrl.endsWith("/"))}
 @Test fun sessionHeaderCannotCarryInjectedText(){try{TextChatRequest(listOf(WireMessage("user","s")),conversationId="x\r\nInjected:yes");fail()}catch(_:IllegalArgumentException){}}
 @Test fun newEmbeddingLimitsBindToExactEndpointsAndNeverTruncate(){
  val t=config("tokenhub-cn","kinfra-text-embedding-4b");val limits=MemoryEmbeddingLimits.of(t);assertEquals(128,limits.items);assertEquals(2000,limits.inputChars);assertTrue(runCatching{limits.batches(t,listOf("a".repeat(2001)))}.isFailure);assertEquals(2048,MemoryEmbeddingLimits.of(t.copy(baseUrl="https://example.invalid/v1")).items)
  val g=config("gemini","gemini-embedding-001");assertEquals(2048,MemoryEmbeddingLimits.of(g).inputTokens);assertEquals(listOf(1,1),MemoryEmbeddingLimits.of(g).batches(g,listOf("a","b")).map{it.size})
  val b=config("qianfan","embedding-v1");assertEquals(384,MemoryEmbeddingLimits.of(b).inputTokens);assertEquals(16,MemoryEmbeddingLimits.of(b).items);assertTrue(runCatching{MemoryEmbeddingLimits.of(b).batches(b,listOf("a".repeat(1001)))}.isFailure)
 }
 @Test fun workspaceTextModelsUseOnlyTheDocumentedBailianHost(){assertEquals(ProviderModelKind.TEXT_EMBEDDING,ProviderCatalog.modelKind(config("bailian-cn","text-embedding-v4","https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1")));assertEquals(ProviderModelKind.UNKNOWN,ProviderCatalog.modelKind(config("bailian-cn","text-embedding-v4","https://workspaceXcn-beijingXmaasXaliyuncsXcom/compatible-mode/v1")))}
 @Test fun customOfficialHostCannotBypassKnownMultimodalProtocol(){for((id,model) in mapOf("ark-cn" to "doubao-embedding-vision-251215","tokenhub-cn" to "kinfra-vl-embedding-8b","bailian-cn" to "qwen3-vl-embedding")){val c=config("custom",model,ProviderPresets.get(id).base);assertEquals(ProviderModelKind.OTHER_PROTOCOL,ProviderCatalog.modelKind(c))}}
 @Test fun goTargetAcceptsOnlyParsedHttpsDefaultOriginAndExactRawPath(){
  for(url in listOf("https://opencode.ai/inference/go/openai/v1","https://OPENCODE.AI/inference/go/openai/v1/","HTTPS://OpEnCoDe.Ai:443/inference/go/openai/v1///")){assertTrue(url,ProviderRequestMetadata.verifiedGoBase(url));assertNull(ConfigRules.urlError(url))}
 }
 @Test fun goTargetRejectsSimilarHostsPortsUserinfoAndAlternatePaths(){
  for(url in listOf("http://opencode.ai/inference/go/openai/v1","https://opencode.ai.evil/inference/go/openai/v1","https://evil-opencode.ai/inference/go/openai/v1","https://opencode.ai./inference/go/openai/v1","https://opencode.ai:8443/inference/go/openai/v1","https://u@opencode.ai/inference/go/openai/v1","https://opencode.ai@evil.invalid/inference/go/openai/v1","https://opencode.ai/inference/openai/v1","https://opencode.ai/zen/go/v1","https://opencode.ai/Inference/go/openai/v1","https://opencode.ai/inference/go/openai/v1/../v1","https://opencode.ai/%69nference/go/openai/v1","https://opencode.ai/inference/go/openai/v1?x=y","https://opencode.ai/inference/go/openai/v1#x"))assertFalse(url,ProviderRequestMetadata.verifiedGoBase(url))
 }
 @Test fun presetIdentityCannotForwardGoSessionToAnotherHost(){val c=config("opencode-go","m","https://example.invalid/v1");assertTrue(ProviderRequestMetadata.headers(c,TextChatRequest(listOf(WireMessage("user","s")))) .isEmpty());assertTrue(ProviderRequestMetadata.blockedGoPreset(c));assertEquals(ProviderRequestMetadata.GO_UNVERIFIED_NOTICE,ProviderRequestMetadata.compatibilityNotice(c));assertEquals("https://example.invalid/v1",c.baseUrl)}
 @Test fun anthropicPresetsUseXApiKeyAndSitBeforeTheCustomFallback(){
   val a=ProviderPresets.get("anthropic");assertEquals("Anthropic · Claude",a.label);assertEquals("https://api.anthropic.com/v1",a.base);assertEquals("x-api-key",a.authHeader);assertEquals("models",a.modelsPath)
   val c=ProviderPresets.get("custom-anthropic");assertEquals("",c.base);assertEquals("x-api-key",c.authHeader);assertEquals("models",c.modelsPath)
   assertEquals("custom",ProviderPresets.all.last().id);assertEquals("custom-responses",ProviderPresets.all[ProviderPresets.all.size-2].id);assertEquals("custom-anthropic",ProviderPresets.all[ProviderPresets.all.size-3].id)
  }
  @Test fun anthropicPresetsAppearOnlyInAllServicesOrSearchNeverVectors(){
   val all=ProviderCatalog.groups(false,all=true).flatMap{it.regions}.map{it.id}
   assertTrue(all.containsAll(listOf("anthropic","custom-anthropic","custom-responses")))
   assertFalse(ProviderCatalog.groups(false).flatMap{it.regions}.any{it.id in setOf("anthropic","custom-anthropic","custom-responses")})
   assertEquals(setOf("anthropic","custom-anthropic"),ProviderCatalog.groups(false,"anthropic").flatMap{it.regions}.map{it.id}.toSet())
   assertTrue(ProviderCatalog.groups(true,"anthropic").isEmpty())
   assertTrue(ProviderCatalog.groups(true,all=true).flatMap{it.regions}.none{it.id in setOf("anthropic","custom-anthropic","custom-responses")})
   assertEquals("Anthropic",ProviderCatalog.info(ProviderPresets.get("anthropic")).family)
   assertEquals("自定义 Anthropic 兼容",ProviderCatalog.info(ProviderPresets.get("custom-anthropic")).family)
   assertEquals(ProviderCapability.UNKNOWN,ProviderCatalog.info(ProviderPresets.get("custom-anthropic")).chat)
  }
  @Test fun goVectorModelsUnlockOnlyOnTheVerifiedGoBase(){
   val go="https://opencode.ai/inference/go/openai/v1"
   for(id in listOf("text-embedding-3-small","qwen3-embedding-8b")){
    assertEquals(id,ProviderModelKind.TEXT_EMBEDDING,ProviderCatalog.modelKind(config("opencode-go",id,go)))
    assertEquals(id,ProviderModelKind.UNKNOWN,ProviderCatalog.modelKind(config("opencode-go",id,"https://opencode.ai/zen/go/v1")))
   }
   assertEquals(ProviderModelKind.UNKNOWN,ProviderCatalog.modelKind(config("opencode-go","glm-5.3",go)))
   assertEquals("OpenCode Go",ProviderCatalog.info(ProviderPresets.get("opencode-go")).family)
  }
  @Test fun unrelatedCustomHostHasNoGoHeaderOrGoBlock(){val c=config("custom","m","https://example.invalid/v1");assertTrue(ProviderRequestMetadata.headers(c,TextChatRequest(listOf(WireMessage("user","s")))).isEmpty());assertFalse(ProviderRequestMetadata.blockedGoPreset(c));assertNull(ProviderRequestMetadata.compatibilityNotice(c))}
 @Test fun customResponsesIsManualAndNeverAVector(){val preset=ProviderPresets.get("custom-responses");assertEquals("自定义 OpenAI Responses 兼容",preset.label);assertEquals("Authorization",preset.authHeader);assertTrue(ProviderCatalog.isManual(preset));assertTrue(ProviderCatalog.groups(true,all=true).flatMap{it.regions}.none{it.id=="custom-responses"})}
  @Test fun legacyOpenCodeRouteKept(){val c=config("custom","m","https://opencode.ai/zen/go/v1");assertFalse(ProviderRequestMetadata.blockedGoPreset(c));assertNotNull(ProviderRequestMetadata.compatibilityNotice(c));assertTrue(ProviderRequestMetadata.headers(c,TextChatRequest(listOf(WireMessage("user","s")))).isEmpty());assertEquals("https://opencode.ai/zen/go/v1",c.baseUrl)}
  @Test fun openRouterAndGeminiEmbeddingModelsAreDocumentedAndRouted(){
   val goBase="https://opencode.ai/inference/go/openai/v1"
   assertEquals(ProviderModelKind.TEXT_EMBEDDING,ProviderCatalog.modelKind(config("opencode-go","gemini-embedding-2",goBase)))
   assertEquals(ProviderModelKind.UNKNOWN,ProviderCatalog.modelKind(config("opencode-go","gemini-embedding-2","https://opencode.ai/zen/go/v1")))
   val info=ProviderCatalog.info(ProviderPresets.get("openrouter"))
   assertEquals("OpenRouter",info.family);assertEquals(ProviderCapability.DOCUMENTED,info.embedding)
   assertTrue(info.textModels.containsAll(setOf("openai/text-embedding-3-small","openai/text-embedding-3-large","qwen/qwen3-embedding-8b","google/gemini-embedding-001","baai/bge-m3")))
   for(id in info.textModels)assertEquals(id,ProviderModelKind.TEXT_EMBEDDING,ProviderCatalog.modelKind(config("openrouter",id)))
   val preset=ProviderPresets.get("openrouter")
   val vector=config("openrouter","openai/text-embedding-3-small").copy(embedding=true)
   assertEquals("https://openrouter.ai/api/v1/embeddings/models",ModelDirectoryRules.url(vector,preset,true))
   assertEquals("https://openrouter.ai/api/v1/models",ModelDirectoryRules.url(vector.copy(embedding=false),preset,true))
   assertEquals("https://openrouter.ai/api/v1/key",ModelDirectoryRules.url(vector,preset,false))
   assertEquals("https://example.invalid/v1/embeddings/models",ModelDirectoryRules.url(vector.copy(baseUrl="https://example.invalid/v1/"),preset,true))
  }
  @Test fun embeddingGroupsShowDocumentedProvidersDirectlyInPriorityOrder(){
   val ids=ProviderCatalog.groups(true).flatMap{it.regions}.map{it.id}
   val expected=listOf("opencode-go","silicon-cn","openrouter","bailian-cn","zhipu-cn","openai","gemini","tokenhub-cn","tokenhub-intl","qianfan","custom")
   assertEquals(expected,ids)
   assertTrue(ids.containsAll(listOf("opencode-go","openrouter","zhipu-cn","qianfan","tokenhub-cn","custom")))
   assertFalse(ids.any{it in setOf("ark-cn","opendesign-go","stepfun-cn","deepseek","anthropic","custom-anthropic","custom-responses")})
   assertEquals(expected,ProviderCatalog.groups(true,all=true).flatMap{it.regions}.map{it.id})
   assertEquals(expected,ProviderCatalog.groups(true,query="").flatMap{it.regions}.map{it.id})
   assertEquals(listOf("openrouter"),ProviderCatalog.groups(true,"openrouter").flatMap{it.regions}.map{it.id})
   assertEquals(listOf("silicon-cn","deepseek","bailian-cn","gemini","custom"),ProviderCatalog.groups(false).flatMap{it.regions}.map{it.id})
  }
}
