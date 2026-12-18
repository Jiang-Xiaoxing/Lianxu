package app.lianxu.independent

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** v131/v127: sticker suggestions share draft-version single-flight and only clear the draft after ledger.begin commits. */
class V131StickerDraftRaceUiTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val calls=AtomicInteger()
    private val client=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            syntheticCompanionStage(request)?.let{return it}
            calls.incrementAndGet()
            return TextChatResult.Success("好")
        }
    }
    @get:Rule(order=0) val fixture=MockChatFixture({client})
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private fun vm()=ViewModelProvider(ui.activity)[AppState::class.java]
    private fun assertEmptyInput(){
        assertEquals("",ui.onNodeWithTag("message-input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    private fun addSticker(label:String):StickerEntry = runBlocking {
        val store=vm().processing.store
        assertTrue(Stickers.add(store,StickerFixtures.stillGif.inputStream()))
        val entry=Stickers.list(store.readableDatabase).single()
        if(label.isNotEmpty())assertTrue(Stickers.update(store.writableDatabase,entry,label))
        Stickers.list(store.readableDatabase).single()
    }

    private fun openAndWait(){
        ui.waitUntil(15_000){vm().ready}
        ui.runOnIdle{vm().foreground();vm().open("chat","seed-lin")}
        ui.waitUntil(15_000){ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty()}
    }

    @Test fun deletedStickerSuggestionClickKeepsDraftRefreshesCacheAndReleasesLock() {
        openAndWait()
        val entry=addSticker("抱抱")
        ui.onNodeWithTag("message-input").performTextInput("抱")
        ui.waitUntil(10_000){ui.onAllNodesWithTag("sticker-suggest-${entry.id}").fetchSemanticsNodes().isNotEmpty()}
        val store=vm().processing.store
        runBlocking{Stickers.remove(store,setOf(entry.id))}
        ui.onNodeWithTag("sticker-suggest-${entry.id}").performClick()
        ui.waitUntil(10_000){
            !vm().chatSending&&ui.onAllNodesWithTag("sticker-suggestion-bar").fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithTag("message-input").assertTextEquals("抱")
        assertEquals("抱",vm().chatDrafts.getValue("seed-lin").text.value)
        runBlocking{
            val own=vm().messages.filter{it.friendId=="seed-lin"&&it.mine}
            assertTrue("deleted sticker must not be sent",own.none{it.sticker!=null})
        }
        // The single-flight lock was released: the same draft version can now be sent as ordinary text.
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15_000){vm().turns.any{it.friendId=="seed-lin"&&it.state==TurnState.COMPLETED}}
        assertEmptyInput()
        assertTrue(vm().messages.any{it.friendId=="seed-lin"&&it.mine&&it.text=="抱"&&it.sticker==null})
    }

    @Test fun sameDraftVersionRepeatedSuggestionClicksSendOnceAndClearOnlyOnPersisted() {
        openAndWait()
        val entry=addSticker("抱抱")
        ui.onNodeWithTag("message-input").performTextInput("抱")
        ui.waitUntil(10_000){ui.onAllNodesWithTag("sticker-suggest-${entry.id}").fetchSemanticsNodes().isNotEmpty()}
        val blocked=CompletableDeferred<Any?>()
        ui.runOnIdle{
            val runner=AppState::class.java.getDeclaredMethod("getRunner").apply{isAccessible=true}.invoke(vm())
            val queue=ConversationRunner::class.java.getDeclaredField("inputs").apply{isAccessible=true}.get(runner)
            @Suppress("UNCHECKED_CAST")
            val tails=ChatInputQueue::class.java.getDeclaredField("tails").apply{isAccessible=true}.get(queue) as MutableMap<String,Any>
            tails["seed-lin"]=blocked
        }
        try{
            ui.onNodeWithTag("sticker-suggest-${entry.id}").performClick()
            ui.runOnIdle{
                val draft=vm().chatDrafts.getValue("seed-lin")
                assertEquals(draft.version.longValue,draft.submittedVersion.longValue)
                assertEquals("抱",draft.text.value)
                assertTrue("draft must stay until ledger.begin commits",vm().chatSending)
            }
            // Same draft version + still pending: a second click must not enqueue another send.
            ui.onNodeWithTag("sticker-suggest-${entry.id}").performClick()
            ui.runOnIdle{
                val draft=vm().chatDrafts.getValue("seed-lin")
                assertEquals(draft.version.longValue,draft.submittedVersion.longValue)
                assertEquals("抱",draft.text.value)
            }
            blocked.complete(null)
            ui.waitUntil(15_000){
                vm().turns.any{it.friendId=="seed-lin"&&it.state==TurnState.COMPLETED}&&ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitUntil(10_000){vm().chatDrafts["seed-lin"]?.text?.value.isNullOrEmpty()}
            assertEmptyInput()
            val own=vm().messages.filter{it.friendId=="seed-lin"&&it.mine}
            assertEquals("same draft version must send exactly once",1,own.size)
            assertNotNull(own.single().sticker)
            assertEquals(1,vm().turns.count{it.friendId=="seed-lin"})
            assertEquals(1,calls.get())
        }finally{blocked.complete(null)}
    }
}
