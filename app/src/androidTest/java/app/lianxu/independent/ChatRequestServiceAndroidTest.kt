package app.lianxu.independent

import android.app.NotificationManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Two real system notifications and service lifecycle, no transport or model. */
class ChatRequestServiceAndroidTest {
    @Test fun stoppingOneRequestKeepsTheOtherThenTimeoutClearsIt(){
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use{runBlocking{
            val manager=app.getSystemService(NotificationManager::class.java)
            withContext(Dispatchers.Main.immediate){
                val reasons=mutableListOf<String>()
                fun request():ChatRequestOwner.Attempt {
                    lateinit var attempt:ChatRequestOwner.Attempt
                    attempt=ChatRequestOwner.begin(app){reason->reasons+=reason;ChatRequestOwner.release(attempt)}
                    return attempt
                }
                val a=request();val b=request()
                try{
                    withTimeout(8000){assertTrue(a.started.await());assertTrue(b.started.await())}
                    fun notifications()=manager.activeNotifications.filter{it.id==a.notificationId||it.id==b.notificationId}
                    withTimeout(8000){while(notifications().size!=2)delay(30)}
                    notifications().single{it.id==a.notificationId}.notification.actions.single().actionIntent.send()
                    withTimeout(8000){while(notifications().map{it.id}!=listOf(b.notificationId))delay(30)}
                    assertEquals(setOf(b.id),ChatRequestOwner.active.keys)
                    requireNotNull(ChatRequestOwner.service).onTimeout(1,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    withTimeout(8000){while(notifications().isNotEmpty()||ChatRequestOwner.service!=null)delay(30)}
                    assertTrue(ChatRequestOwner.active.isEmpty());assertEquals(listOf("notification_stop","service_timeout"),reasons)
                }finally{ChatRequestOwner.release(a);ChatRequestOwner.release(b)}
            }
        }}
    }

    @Test fun attachedVoiceHelperKeepsServiceAliveThenStopsWithItsNotification(){
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use{runBlocking{
            val manager=app.getSystemService(NotificationManager::class.java)
            val reasons=mutableListOf<String>()
            lateinit var chat:ChatRequestOwner.Attempt
            chat=withContext(Dispatchers.Main.immediate){
                ChatRequestOwner.begin(app){reason->reasons+="chat:$reason";ChatRequestOwner.release(chat)}
            }
            var voice:ChatRequestOwner.Attempt?=null
            try{
                withTimeout(8000){assertTrue(chat.started.await())}
                voice=withContext(Dispatchers.Main.immediate){
                    requireNotNull(ChatRequestOwner.attach("正在生成语音"){reason->reasons+="voice:$reason";ChatRequestOwner.release(voice)})
                }
                val attached=requireNotNull(voice)
                withTimeout(8000){while(manager.activeNotifications.none{it.id==attached.notificationId})delay(30)}
                withContext(Dispatchers.Main.immediate){ChatRequestOwner.release(chat)}
                withTimeout(8000){
                    while(ChatRequestOwner.service==null||manager.activeNotifications.none{it.id==attached.notificationId})delay(30)
                }
                assertTrue(chat.id !in ChatRequestOwner.active)
                assertEquals(setOf(attached.id),ChatRequestOwner.active.keys)
                manager.activeNotifications.single{it.id==attached.notificationId}.notification.actions.single().actionIntent.send()
                withTimeout(8000){while(ChatRequestOwner.service!=null||ChatRequestOwner.active.isNotEmpty())delay(30)}
                assertEquals(listOf("voice:notification_stop"),reasons)
            }finally{
                withContext(Dispatchers.Main.immediate){
                    ChatRequestOwner.release(chat)
                    ChatRequestOwner.release(voice)
                }
            }
        }}
    }
}
