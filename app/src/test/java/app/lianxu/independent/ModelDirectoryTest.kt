package app.lianxu.independent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelDirectoryTest {
 @Test fun changedBaseCannotSendItsCredentialToThePresetCatalog(){
  val preset=ProviderPresets.get("opencode-go")
  assertNull(ModelDirectoryRules.url(config("opencode-go","https://different.example.invalid/v1"),preset,true))
  assertNull(ModelDirectoryRules.url(config("opencode-go",preset.base+"/other-tenant"),preset,true))
  assertEquals(preset.modelsUrl,ModelDirectoryRules.url(config("opencode-go",preset.base+"/"),preset,true))
 }
 private fun config(p:String,base:String=ProviderPresets.get(p).base)=ModelConfig("c","synthetic",p,base,"synthetic-model")
 @Test fun goDirectoryUsesTheDocumentedAbsoluteAddress(){
  val go=ProviderPresets.get("opencode-go")
  assertEquals("https://opencode.ai/inference/go/v1/models",ModelDirectoryRules.url(config("opencode-go"),go,true))
  assertEquals("https://api.siliconflow.cn/v1/models",ModelDirectoryRules.url(config("silicon-cn"),ProviderPresets.get("silicon-cn"),true))
  assertEquals("https://openrouter.ai/api/v1/key",ModelDirectoryRules.url(config("openrouter","https://openrouter.ai/api/v1"),ProviderPresets.get("openrouter"),false))
  assertNull(ModelDirectoryRules.url(config("opencode-go"),go,false))
 }
 @Test fun goChatCatalogKeepsChatMessagesResponsesRoutes(){
  val entries=listOf(
   ModelDirectoryEntry("deepseek-v4.1-flash",setOf("chat-completions")),
   ModelDirectoryEntry("claude-haiku-5-5",setOf("messages")),
   ModelDirectoryEntry("grok-4.7",setOf("responses")),
   ModelDirectoryEntry("gemini-4-argon",setOf("responses")),
   ModelDirectoryEntry("glm-5.3",setOf("chat-completions")),
   ModelDirectoryEntry("glm-5.3",setOf("chat-completions")),
   ModelDirectoryEntry("qwen4-max",setOf("messages")),
   ModelDirectoryEntry("step-5",setOf("chat-completions")),
   ModelDirectoryEntry("glm-5.4",setOf("chat-completions")),
   ModelDirectoryEntry("text-embedding-3-small",setOf("embeddings")),
   ModelDirectoryEntry("qwen3-embedding-8b",setOf("embeddings"))
  )
  assertEquals(listOf("deepseek-v4.1-flash","claude-haiku-5-5","grok-4.7","gemini-4-argon","glm-5.3","qwen4-max","step-5","glm-5.4"),ModelDirectoryParser.ids(entries,setOf("chat-completions","messages","responses")))
  assertEquals(listOf("text-embedding-3-small","qwen3-embedding-8b"),ModelDirectoryParser.ids(entries,setOf("embeddings")))
  assertEquals(entries.map{it.id}.distinct(),ModelDirectoryParser.ids(entries,null))
 }
 @Test fun apiKindsComeFromTheDeclaredObjectKeys(){
  assertEquals(setOf("chat-completions","messages","responses"),ModelDirectoryParser.apis(JSONObject("""{"id":"x","api":{"chat-completions":{},"messages":{"supported":true},"responses":{},"embeddings":null}}""")))
  assertEquals(emptySet<String>(),ModelDirectoryParser.apis(JSONObject("""{"id":"y"}""")))
 }
 @Test fun anthropicCatalogUsesTheVersionedModelsRoute(){
  val preset=ProviderPresets.get("anthropic")
  assertEquals("https://api.anthropic.com/v1/models",ModelDirectoryRules.url(config("anthropic","https://api.anthropic.com/v1"),preset,true))
  assertEquals("https://api.anthropic.com/v1/models",ModelDirectoryRules.url(config("anthropic","https://api.anthropic.com"),preset,true))
  assertEquals("https://api.anthropic.com/v1/models",ModelDirectoryRules.url(config("anthropic","https://api.anthropic.com/v1"),preset,false))
  assertEquals("https://relay.example.com/v1/models",ModelDirectoryRules.url(config("custom-anthropic","https://relay.example.com"),ProviderPresets.get("custom-anthropic"),true))
 }
 @Test fun responsesCatalogUsesTheVersionedModelsRoute(){assertEquals("https://relay.example.com/v1/models",ModelDirectoryRules.url(config("custom-responses","https://relay.example.com"),ProviderPresets.get("custom-responses"),true));assertEquals("https://relay.example.com/v1/models",ModelDirectoryRules.url(config("custom-responses","https://relay.example.com/v1/responses"),ProviderPresets.get("custom-responses"),true))}
  @Test fun unsafeBlankAndOverlongIdsAreDropped(){val chat=setOf("chat-completions")
  val entries=listOf(ModelDirectoryEntry("",chat),ModelDirectoryEntry("bad id",chat),ModelDirectoryEntry("ok-id_1",chat),ModelDirectoryEntry("x".repeat(201),chat))
  assertEquals(listOf("ok-id_1"),ModelDirectoryParser.ids(entries,null))
 }
}
