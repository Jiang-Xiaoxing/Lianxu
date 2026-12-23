package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class MessageResendTest {
    private val own=Message(42,"role","原话",true,1)
    private val latest=ChatTurn("turn","role",42,null,TurnState.SUPERSEDED,1,"model",null)

    @Test fun retryOnlyUnansweredLatestStoppedTurnsIncludingImageOnly(){
        for(state in listOf(TurnState.CANCELLED,TurnState.FAILED,TurnState.INTERRUPTED,TurnState.SUPERSEDED)){
            val turn=latest.copy(state=state)
            assertEquals(MessageResend.RETRY,own.copy(text="").resendAction(turn))
            assertEquals(MessageResend.SEND_TEXT,own.resendAction(turn.copy(assistantMessageId=43)))
            assertEquals(MessageResend.SEND_TEXT,own.resendAction(turn.copy(userMessageId=44)))
        }
        assertNull(own.resendAction(latest.copy(state=TurnState.PENDING)))
        assertNull(own.copy(mine=false).resendAction(latest))
        assertNull(own.copy(deleted=true).resendAction(latest))
        assertEquals(MessageResend.RETRY,own.copy(text="【已撤回】").resendAction(latest))
        assertNull(own.copy(text="").resendAction(null))
    }

    @Test fun latestCompletedUserAndAssistantShareInPlaceRegeneration(){
        val completed=latest.copy(state=TurnState.COMPLETED,assistantMessageId=43)
        assertEquals(MessageResend.REGENERATE,own.resendAction(completed))
        assertEquals(MessageResend.REGENERATE,own.copy(text="").resendAction(completed))
        val assistant=Message(43,"role","原回复",false,2)
        assertEquals(MessageResend.REGENERATE,assistant.resendAction(completed))
        assertNull(assistant.resendAction(completed.copy(assistantMessageId=99)))
        assertNull(assistant.resendAction(latest.copy(state=TurnState.FAILED,assistantMessageId=43)))
        // Earlier user text is a new text send; pure media has no button; earlier assistant never regenerates.
        assertEquals(MessageResend.SEND_TEXT,own.resendAction(completed.copy(userMessageId=44)))
        assertNull(own.copy(text="").resendAction(completed.copy(userMessageId=44)))
        val olderAssistant=Message(41,"role","更早回复",false,2)
        assertNull(olderAssistant.resendAction(completed))
    }
}
