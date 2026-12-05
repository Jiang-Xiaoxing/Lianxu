package app.lianxu.independent

import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class ResearchJourneyTest {
    private val inst=InstrumentationRegistry.getInstrumentation()
    private val gate=CompletableDeferred<Unit>()
    private val entered=CompletableDeferred<Unit>()
    private var fail=false
    @Volatile private var finalFails=false
    private val reads=java.util.concurrent.atomic.AtomicInteger()
    private val history=CopyOnWriteArrayList<TextChatRequest>()
    private val role="seed-lin"
    private val question="帮我查一下河边书店几点关门"
    private val finding="河边书店周六营业到九点。"
    private val source=object:ResearchSource {
        override val id="fixture-bookshop"
        override suspend fun read(question:String,observeImage:suspend (WireImage)->String):List<ResearchEvidence>{
            reads.incrementAndGet();entered.complete(Unit);gate.await()
            if(fail)error("合成慢源故障")
            return listOf(ResearchEvidence("河边书店 · 营业时间","https://example.invalid/bookshop",finding))
        }
    }
    @get:Rule(order=0) val fixture=MockChatFixture(clientFactory={object:TextChatClient {
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            syntheticCompanionStage(request)?.let{return it}
            val system=request.messages.first().content
            if(system.startsWith("[research.review]")){
                check(config.id=="helper" && request.messages.size==2 && "晚饭" !in request.messages.last().content)
                return TextChatResult.Success(finding)
            }
            if(system.startsWith("[research.reply]")){
                check(config.id=="fixture");if(finalFails)error("合成回复故障");return TextChatResult.Success(finding)
            }
            val input=request.latestUserText()
            if(question in input && request.tools.any{toolNameOf(it)==ResearchRuntime.TOOL})
                return TextChatResult.Success("",listOf(ChatToolCall("dispatch",ResearchRuntime.TOOL,"{\"question\":\"河边书店周六几点关门？\"}")))
            history+=request
            return TextChatResult.Success(if("刚才查到" in input && request.messages.any{finding in it.content})"刚查到九点关门。" else "听到了，"+input.takeLast(16))
        }
    }},wrapFinalReply=false)
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private lateinit var vm:AppState
    @Before fun prepare(){
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("cmd statusbar collapse")).use{it.readBytes()}
        AppServices.researchSource=source
        val vault=ModelVault(inst.targetContext,fixture.namespace)
        vault.save(vault.list().first().copy(id="helper",name="资料小助手"),"fixture-helper")
        vault.setPurpose(ModelPurpose.RESEARCH,"helper")
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(30000){vm.ready}
        runBlocking {vm.processing.store.setPreference(ReplyDelay.KEY,"0")}
        ui.runOnIdle{vm.open("chat",role)}
    }
    @After fun cleanup(){gate.complete(Unit);AppServices.researchSource=null}
    private fun send(text:String) {
        ui.waitUntil(10000){vm.isReadingChat(role) && vm.chatInputAvailable && !vm.summaryGuard(role,false).sendBlocked}
        val input=ui.onNodeWithTag("message-input")
        input.performTextReplacement(text)
        input.assertTextContains(text,substring=true)
        val button=ui.onNodeWithTag("send-message")
        ui.waitUntil(10000){runCatching { button.assertIsEnabled() }.isSuccess}
        button.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        try {
            ui.waitUntil(35000){ !vm.isReplying(role) && vm.messages.any{it.friendId==role && it.mine && it.text==text} }
        } catch(error:AssertionError) {
            throw AssertionError("role="+vm.activeId+" page="+vm.page+" sending="+vm.isReplying(role)+
                " turns="+vm.turns.map{it.state to it.failure}+" ownMessages="+vm.messages.count{it.friendId==role&&it.mine},error)
        }
        assertEquals(TurnState.COMPLETED,vm.turns.last{it.friendId==role}.state)
    }
    private fun shot(name:String){
        if (name!="02-running") ui.activityRule.scenario.onActivity { activity ->
            val window=activity.window
            androidx.core.view.WindowCompat.getInsetsController(window,window.decorView).hide(androidx.core.view.WindowInsetsCompat.Type.ime())
        }
        ui.waitForIdle();Thread.sleep(360)
        val dir=File(inst.targetContext.getExternalFilesDir(null),"research-shots").apply{mkdirs()}
        val bitmap=inst.uiAutomation.takeScreenshot()
        try{File(dir,name+".png").outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}finally{bitmap.recycle()}
    }
    @Test fun slowLookupKeepsChatLiveAndAnswersFollowup(){
        ui.runOnIdle{vm.open("models-purposes")}
        ui.onNodeWithTag("purpose-select-research").assertIsDisplayed();shot("01-purpose")
        ui.runOnIdle{vm.open("chat",role)}
        send(question)
        ui.waitUntil(12000){entered.isCompleted}
        ui.onNodeWithTag("research-capsule").assertIsDisplayed();shot("02-running")
        ui.onNodeWithTag("research-capsule").performClick()
        ui.onNodeWithTag("research-process").assertIsDisplayed();shot("03-process")
        ui.onNodeWithTag("research-capsule").performClick()
        send("晚饭吃什么好");send("那我们吃番茄炒蛋")
        assertEquals(1,vm.researchRows.count{it.role==role})
        gate.complete(Unit)
        ui.waitUntil(20000){vm.researchRows.any{it.state=="done" && it.message>0} && vm.messages.any{it.text==finding}}
        val row=vm.researchRows.single{it.role==role}
        assertTrue(row.message>vm.turns.last{it.friendId==role}.assistantMessageId!!)
        ui.onNodeWithTag("research-receipt-done").performScrollTo().assertIsDisplayed();shot("04-receipt")
        ui.onNodeWithTag("research-receipt-done").performClick()
        ui.onNodeWithTag("research-sources").performScrollTo().assertIsDisplayed();shot("05-sources")
        ui.onNodeWithTag("research-origin").assertTextContains(question,substring=true)
        val manager=inst.targetContext.getSystemService(NotificationManager::class.java)
        assertFalse(manager.activeNotifications.any{it.tag==ChatReplyNotifications.TAG && it.id==row.message.toInt()})
        send("刚才查到几点？")
        assertTrue(vm.messages.any{!it.mine && it.text=="刚查到九点关门。"})
        assertEquals(1,vm.messages.count{it.text==finding})
    }
    @Test fun lastStepRetryReusesEvidenceWithoutAnotherLookup() {
        finalFails=true;send(question);gate.complete(Unit)
        ui.waitUntil(20000){vm.researchRows.any{it.state=="failed" && it.message>0}}
        assertEquals(3,vm.researchRows.last().steps)
        assertEquals(1,ResearchEvidence.decode(vm.researchRows.last().evidence).size)
        finalFails=false;ui.onNodeWithTag("research-retry").performScrollTo().performClick()
        ui.waitUntil(20000){vm.researchRows.any{it.state=="done" && it.message>0}}
        assertEquals(1,reads.get());assertEquals(4,vm.researchRows.last().steps)
    }
    @Test fun queuedLookupFinishesThroughOrdinaryWorkManager() {
        val store=vm.processing.store
        val vault=ModelVault(inst.targetContext,fixture.namespace,store)
        val id=runBlocking {
            val ledger=ChatLedger(store)
            val turn=ledger.begin(role,"回退到普通后台作业","fixture")
            val stamp=requireNotNull(ModelAccess(vault).researchCredential()).stamp
            val task=ResearchTasks(store).submit(turn,"书店几点关门",source.id,stamp){true}
            ledger.finish(turn.id,1,"我来查")
            ResearchRuntime.recover(store,vault)
            task
        }
        ui.waitUntil(30000){entered.isCompleted}
        gate.complete(Unit)
        ui.waitUntil(30000){vm.researchRows.any{it.id==id && it.state=="done" && it.message>0}}
        val jobs=androidx.work.WorkManager.getInstance(inst.targetContext).getWorkInfosForUniqueWork("research-"+id)
        assertTrue(jobs.get().isNotEmpty())
        assertEquals(1,vm.messages.count{it.text==finding})
    }
    @Test fun cancelFromProcessCardLeavesChatUsable() {
        send(question)
        ui.waitUntil(12000){entered.isCompleted}
        ui.onNodeWithTag("research-capsule").performClick()
        ui.onNodeWithText("取消这次查询").performClick()
        ui.waitUntil(20000){vm.researchRows.any{it.state=="cancelled" && it.message>0}}
        gate.complete(Unit)
        send("就聊聊今天吧")
        assertTrue(vm.messages.none{it.text==finding})
        assertEquals(1,vm.researchRows.count{it.message>0})
    }
    @Test fun failedReceiptHasDurableRetry(){
        fail=true;send(question);gate.complete(Unit)
        ui.waitUntil(20000){vm.researchRows.any{it.state=="failed" && it.message>0}}
        ui.onNodeWithTag("research-retry").performScrollTo().assertIsDisplayed();shot("06-retry")
        fail=false;ui.onNodeWithTag("research-retry").performClick()
        ui.waitUntil(20000){vm.researchRows.any{it.state=="done" && it.message>0}}
        assertEquals(1,vm.messages.count{it.text==finding})
        assertEquals(4,vm.researchRows.last().steps)
    }
    @Test fun differentRoleAndBackgroundNotificationOpenOriginalMessage(){
        send(question);ui.waitUntil(12000){entered.isCompleted}
        ui.runOnIdle{vm.open("chat","seed-an")}
        ui.onNodeWithTag("research-capsule").assertDoesNotExist()
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME")).use{it.readBytes()}
        ui.waitUntil(10000){vm.chatHostLifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)==false}
        gate.complete(Unit)
        val manager=inst.targetContext.getSystemService(NotificationManager::class.java)
        fun resultNotice()=manager.activeNotifications.firstOrNull{it.tag==ChatReplyNotifications.TAG &&
            it.notification.extras.getString(CompanionNotifications.ROLE)==role &&
            it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()==finding}
        ui.waitUntil(30000){resultNotice()!=null}
        val note=requireNotNull(resultNotice())
        assertEquals(finding,note.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        val msg=note.id.toLong()
        assertTrue(note.id>0)
        fun shell(command:String){
            android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        }
        val automation=inst.uiAutomation
        val info=automation.serviceInfo
        val flags=info.flags
        try {
        info.flags=flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo=info
        shell("cmd statusbar expand-notifications")
        var bounds:android.graphics.Rect?=null
        fun visible(node:android.view.accessibility.AccessibilityNodeInfo):android.graphics.Rect? {
            if(node.isVisibleToUser && node.text?.contains(finding)==true) {
                return android.graphics.Rect().also{node.getBoundsInScreen(it)}
            }
            for(index in 0 until node.childCount) node.getChild(index)?.let{visible(it)}?.let{return it}
            return null
        }
        repeat(80){
            if(bounds==null){
                val roots=listOfNotNull(automation.rootInActiveWindow)+automation.windows.mapNotNull{it.root}
                bounds=roots.filter{it.packageName=="com.android.systemui"}.firstNotNullOfOrNull(::visible)
                if(bounds==null)Thread.sleep(150)
            }
        }
        if(bounds==null) {
            val screen=automation.takeScreenshot()
            try { File(inst.targetContext.getExternalFilesDir(null),"notification-diagnostic.png").outputStream().use{screen.compress(Bitmap.CompressFormat.PNG,100,it)} }
            finally { screen.recycle() }
        }
        val target=requireNotNull(bounds){"通知栏未显示查询结果"}
        shell("input tap "+target.centerX()+" "+target.centerY())
        ui.waitUntil(25000){vm.isReadingChat(role) && vm.messages.any{it.id==msg && it.text==finding}}
        ui.onNodeWithText(finding).assertExists()
        } finally {
            info.flags=flags
            automation.serviceInfo=info
            shell("cmd statusbar collapse")
        }
    }
}
