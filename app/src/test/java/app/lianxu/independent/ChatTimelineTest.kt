package app.lianxu.independent
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class ChatTimelineTest {
    @Test fun standaloneDeliverySeparatesAdjacentMessagesAndKeepsStableKeys(){
        val messages=(1L..5L).map{Message(it,"role","内容",false,60000L)}
        val rows=chatTimeline(messages,standalone=setOf(3L)).filterIsInstance<ChatRow.Group>()
        assertEquals(listOf(listOf(1L,2L),listOf(3L),listOf(4L,5L)),rows.map{g->g.value.messages.map{it.id}})
        assertEquals(listOf("group-1","group-3","group-4"),rows.map{it.key})
    }
    @Test fun groupsOnlySameRoleCharacterAndMinute(){
        fun m(id:Long,friend:String,mine:Boolean,time:Long)=Message(id,friend,"合成",mine,time)
        val groups=clusterMessages(listOf(m(1,"a",false,60000),m(2,"a",false,61000),m(3,"a",true,62000),m(4,"b",true,63000),m(5,"b",true,120000)),ZoneId.of("UTC"))
        assertEquals(listOf(2,1,1,1),groups.map{it.messages.size});assertEquals(4,groups.size)
    }
    @Test fun repeatedDaysKeepTimelineKeysUnique(){
        val messages=listOf(Message(1,"a","a",false,0),Message(2,"a","b",true,86400000),Message(3,"a","c",false,0))
        val rows=chatTimeline(messages);assertEquals(rows.size,rows.map{it.key}.distinct().size)
    }
    @Test fun deletedAnchorLeavesNoDateOrBubbleButKeepsCommittedMemoryPill(){
        val deleted=Message(1,"a","【已撤回】",false,0,deleted=true)
        val literal=Message(2,"a","【已撤回】",true,172800000)
        val pill=MemoryPill("batch","a",deleted.id,1,deleted.created)
        val rows=chatTimeline(listOf(deleted,literal),listOf(pill))
        assertEquals(listOf(literal.id),rows.filterIsInstance<ChatRow.Date>().map{it.firstId})
        assertEquals(listOf(literal),rows.filterIsInstance<ChatRow.Group>().flatMap{it.value.messages})
        val shape=rows.map{when(it){is ChatRow.Date->"date";is ChatRow.Group->"group-${it.value.id}";is ChatRow.Pill->"pill-${it.value.batchId}"}}
        assertEquals("无更早可见消息时胶囊停在最早消息之前",listOf("pill-batch","date","group-2"),shape)
    }
}
