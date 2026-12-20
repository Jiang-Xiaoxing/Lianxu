package app.lianxu.independent
import org.junit.Test
import org.junit.Assert.*
class ModelKeyDraftTest {
    private val config=ModelConfig("test","test","deepseek","https://api.deepseek.com","test")
    @Test fun savedKeyIsReadAndUnchangedSaveDoesNotWrite(){
        val key=ModelKeyDraft.resolve(config,config,"",saved={"synthetic"})
        assertEquals("synthetic",key)
        assertFalse(ModelKeyDraft.needsWrite(config,config,key,key))
    }
    @Test fun replacementWinsAndRequiresWrite(){
        val key=ModelKeyDraft.resolve(config,config,"new",saved={error("must not read")})
        assertEquals("new",key)
        assertTrue(ModelKeyDraft.needsWrite(config,config,"old",key))
    }
    @Test fun urlEditKeepsSavedKeyWhileProviderIdOrNewConfigCannotReuseIt(){
        val urlChanged=config.copy(baseUrl="https://other.invalid")
        assertEquals("synthetic",ModelKeyDraft.resolve(config,urlChanged,"",saved={"synthetic"}))
        assertEquals("synthetic",ModelKeyDraft.resolve(config,urlChanged,"",saved={"synthetic"},allowSaved=true))
        assertEquals("",ModelKeyDraft.resolve(config,config.copy(providerId="custom"),"",saved={error("must not read")}))
        assertEquals("",ModelKeyDraft.resolve(config,config.copy(id="other"),"",saved={error("must not read")}))
        assertEquals("",ModelKeyDraft.resolve(null,config,"",saved={error("must not read")}))
    }
    @Test fun allowSavedFalseLocksOutAtoBtoAKeyRevivalUntilReentered(){
        val switchedBack=config.copy(providerId="mimo").copy(providerId=config.providerId)
        assertEquals("",ModelKeyDraft.resolve(config,switchedBack,"",saved={error("must not read")},allowSaved=false))
        assertEquals("",ModelKeyDraft.resolve(config,config,"",saved={error("must not read")},allowSaved=false))
        assertEquals("new",ModelKeyDraft.resolve(config,config,"new",saved={error("must not read")},allowSaved=false))
    }
    @Test fun inputOrNavigationInvalidatesEvenWhenInputIsCleared(){
        val draft=ModelKeyDraft();val first=draft.ticket()
        assertTrue(draft.accepts(first));draft.invalidate();assertFalse(draft.accepts(first))
        val next=draft.ticket();draft.invalidate();assertFalse(draft.accepts(next))
    }
}
