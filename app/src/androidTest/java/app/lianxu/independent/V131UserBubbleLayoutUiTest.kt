package app.lianxu.independent

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** v131: user media+text split rows get per-row avatars; quoted one-piece bubbles keep one avatar. */
class V131UserBubbleLayoutUiTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule(order=0) val fixture=MockChatFixture()
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private fun vm()=ViewModelProvider(ui.activity)[AppState::class.java]

    @Test fun mediaAndTextSplitRowsGetOwnAvatarsWhileQuotedBubbleKeepsSingleAvatar() {
        ui.waitUntil(15_000){vm().ready}
        val role="bubble-ui"
        val store=vm().processing.store
        var splitMessageId=0L
        var quotedMessageId=0L
        runBlocking {
            store.add(listOf(Friend(role,"合成气泡角色","合成设定")),false)
            val ledger=ChatLedger(store)
            val first=ChatImages.prepare(OriginalImageFixtures.picture(width=120,height=100).inputStream())
            val split=ledger.begin(role,"合成图片正文","fixture",image=first)
            first.close()
            assertTrue(ledger.finish(split.id,split.attempt,"图片回复"))
            splitMessageId=split.userMessageId
            val second=ChatImages.prepare(OriginalImageFixtures.picture(width=140,height=90).inputStream())
            val quoted=ledger.begin(role,"引用图片正文","fixture",image=second,quote=ChatReplyQuote(split.userMessageId,true,"合成图片正文"))
            second.close()
            assertTrue(ledger.finish(quoted.id,quoted.attempt,"引用回复"))
            quotedMessageId=quoted.userMessageId
            vm().refreshChat()
        }
        ui.runOnIdle{vm().open("chat",role)}
        ui.waitUntil(15_000){
            ui.onAllNodesWithTag("message-$splitMessageId").fetchSemanticsNodes().isNotEmpty()&&
                ui.onAllNodesWithTag("message-$quotedMessageId").fetchSemanticsNodes().isNotEmpty()
        }
        // Media and independent text are separate rows with distinct right avatars, media first.
        assertEquals(1,ui.onAllNodesWithTag("self-avatar-$splitMessageId",useUnmergedTree=true).fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithTag("self-avatar-$splitMessageId-1",useUnmergedTree=true).fetchSemanticsNodes().size)
        val mediaAvatar=ui.onNodeWithTag("self-avatar-$splitMessageId",useUnmergedTree=true).getUnclippedBoundsInRoot()
        val textAvatar=ui.onNodeWithTag("self-avatar-$splitMessageId-1",useUnmergedTree=true).getUnclippedBoundsInRoot()
        val textBubble=ui.onNodeWithTag("bubble-$splitMessageId-0",useUnmergedTree=true).getUnclippedBoundsInRoot()
        assertTrue("media row must sit above the independent text row",textAvatar.top.value>mediaAvatar.top.value+10f)
        assertEquals("text bubble must align with its own avatar row",textAvatar.top.value,textBubble.top.value,2f)
        assertEquals("text avatar stays 8dp right of its bubble",8f,textAvatar.left.value-textBubble.right.value,1.5f)
        // Quoted media+text stays one combined bubble with a single avatar.
        assertEquals(1,ui.onAllNodesWithTag("self-avatar-$quotedMessageId",useUnmergedTree=true).fetchSemanticsNodes().size)
        assertEquals(0,ui.onAllNodesWithTag("self-avatar-$quotedMessageId-1",useUnmergedTree=true).fetchSemanticsNodes().size)
        ui.onNodeWithTag("message-$quotedMessageId").assertExists()
    }
}
