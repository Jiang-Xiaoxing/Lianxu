package app.lianxu.independent

import android.app.Application
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], manifest=Config.NONE, application=Application::class)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class DelayedStickerRetryTest {
    @Test fun retryIncludesUnlabelledStickerBeforeLastText() = runBlocking {
        val store=Store(RuntimeEnvironment.getApplication(),"delay-retry.db")
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val role=Friend("role","角色","测试")
            store.add(listOf(role),false)
            store.savePreference(ReplyDelay.KEY,"30")
            val bytes=Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aZXsAAAAASUVORK5CYII=")
            val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
            Stickers.directory(store).mkdirs()
            Stickers.file(store,hash).writeBytes(bytes)
            store.writableDatabase.execSQL("INSERT INTO sticker_assets VALUES(?,'image/png',?,1,1,1)",arrayOf<Any>(hash,bytes.size))
            store.writableDatabase.execSQL("INSERT INTO sticker_library VALUES('fixture',?,0,'','',1,0)",arrayOf(hash))

            val config=ModelConfig("fixture","测试","custom","https://example.invalid/v1","fixture",64000,1024)
            val vault=mock(ModelVault::class.java)
            `when`(vault.statusNamespace).thenReturn("fixture")
            for(purpose in ModelPurpose.entries) `when`(vault.purposeId(purpose)).thenReturn("")
            `when`(vault.purposeId(ModelPurpose.CHAT)).thenReturn(config.id)
            `when`(vault.list()).thenReturn(listOf(config))
            `when`(vault.secret(config.id)).thenReturn("fixture")
            `when`(vault.matchesCached(config)).thenReturn(true)
            val requests=CopyOnWriteArrayList<TextChatRequest>()
            val client=object:TextChatClient {
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                    requests+=request
                    return if(requests.size==1) TextChatResult.Failure(ChatFailure.NETWORK) else TextChatResult.Success("收到了")
                }
            }
            val repo=ProcessingRepository(store)
            val runner=ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
            val ledger=ChatLedger(store)
            suspend fun awaitIdle()=withTimeout(15000){while(withContext(Dispatchers.Main){role.id in runner.sending})delay(10)}
            withContext(Dispatchers.Main){runner.composerChanged(role.id,true);runner.sendSticker(role.id,StickerSnapshot(hash,"",""))}
            val first=withTimeout(15000){while(ledger.all().isEmpty())delay(10);ledger.all().single()}
            withContext(Dispatchers.Main){runner.send(role.id,"再看这句"){};runner.leaveChat(role.id)}
            awaitIdle()
            val failed=ledger.all().last()
            assertEquals(failed.failureDetail,ChatFailure.NETWORK,failed.failure)
            assertEquals(1,requests.size)
            withContext(Dispatchers.Main){assertTrue(runner.retry(failed))}
            awaitIdle()
            assertEquals(2,requests.size)
            for(request in requests){
                val message=request.messages.single{it.sourceMessageId==first.userMessageId.toString()}
                assertEquals("应附带延迟窗口内那张表情图",1,message.images.size)
                assertArrayEquals(bytes,message.images.single().bytes)
                assertFalse(message.content.contains("画面内容未知"))
            }
            assertEquals(TurnState.COMPLETED,ledger.all().last().state)
            assertEquals("",store.preference(ReplyDelay.BATCH_PREFIX+failed.id,""))
        } finally {scope.cancel();store.close()}
    }
}
