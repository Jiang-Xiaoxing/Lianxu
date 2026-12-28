package app.lianxu.independent

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.ExternalResource

/** Synthetic UI regression: opening, renaming or changing style must keep the effective role definition. */
class LegacyRoleEditorUiTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val database="legacy-editor-${System.nanoTime()}.db"
    private lateinit var previous:String
    private lateinit var vm:AppState
    @get:Rule(order=0)val fixture=object:ExternalResource(){
        override fun before(){previous=AppServices.databaseName;AppServices.databaseName=database}
        override fun after(){if(::vm.isInitialized)vm.processing.store.close();context.deleteDatabase(database);AppServices.databaseName=previous}
    }
    @get:Rule(order=1)val ui=createAndroidComposeRule<ComponentActivity>()
    @Before fun show(){
        ui.runOnUiThread{
            ui.activity.enableEdgeToEdge()
            vm=ViewModelProvider(ui.activity,object:ViewModelProvider.Factory{
            @Suppress("UNCHECKED_CAST")override fun <T:androidx.lifecycle.ViewModel> create(modelClass:Class<T>):T=
                AppState(ui.activity.application,object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("No network allowed")},"no-vault-$database") as T
        })[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
        runBlocking{LocalUpdateRepository(vm.processing.store).acknowledge(InstalledBuild.read(context).versionCode)}
        ui.setContent{LianxuTheme{Lianxu(vm)}}
    }
    private fun open(friend:Friend,prompts:RolePrompts){
        runBlocking{
            val store=vm.processing.store
            store.add(listOf(if(friend.bio.isBlank())friend.copy(bio="合成旧数据占位") else friend),false)
            // Current creation requires a biography; construct the older/imported shape only in this isolated fixture.
            if(friend.bio.isBlank())store.writableDatabase.update("friends",android.content.ContentValues().apply{put("bio",friend.bio)},"id=?",arrayOf(friend.id))
            store.updateRolePrompts(friend.id){prompts};vm.refreshProcessing()
        }
        ui.runOnIdle{vm.open("detail",friend.id);vm.open("role-prompts",friend.id)}
        ui.waitUntil(10000){runCatching{ui.onNodeWithTag("config-save").assertIsEnabled();true}.getOrDefault(false)}
    }
    private fun verifySave(friend:Friend,prompts:RolePrompts=RolePrompts(),styleOnly:Boolean=false){
        val expected=prompts.definition(friend)
        open(friend,prompts)
        ui.onNodeWithTag("role-definition").assertTextContains(expected,substring=true)
        if(styleOnly){
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.onNodeWithTag("role-expression").performScrollTo().performTextReplacement("新的合成说话方式")
        }
        else ui.onNodeWithTag("role-name").performTextReplacement("仅修改名字")
        ui.onNodeWithTag("config-save").performClick()
        ui.waitUntil(10000){!vm.busy&&vm.page=="detail"}
        val savedFriend=vm.friends.single{it.id==friend.id}
        val saved=runBlocking{vm.rolePrompts(friend.id)}
        assertEquals(expected,saved.characterDefinition)
        assertEquals(friend.bio,savedFriend.bio);assertEquals(friend.prompt,savedFriend.prompt)
        assertEquals(if(styleOnly)friend.name else "仅修改名字",savedFriend.name)
        assertEquals(if(styleOnly)"新的合成说话方式" else prompts.expression,saved.expression)
        val ready=CompanionPrompt.build(savedFriend,saved,emptyList(),"合成消息") as PromptBuild.Ready
        val system=ready.request.messages.first{it.role=="system"}.content
        assertTrue(system.contains(expected))
        if(prompts.characterDefinition.isNotBlank()){
            assertFalse(system.contains(friend.bio));assertFalse(system.contains(friend.prompt))
        }
    }
    private fun shot(name:String) {
        ui.waitForIdle()
        val bmp=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(context.getExternalFilesDir(null),"$name.png").outputStream().use {
            check(bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
        }
        bmp.recycle()
    }
    private fun tab(index:Int) {
        ui.onNodeWithTag("role-tab-$index").performClick()
        ui.onNodeWithTag("role-tab-$index").assertIsSelected()
    }
    @Test fun pageAndIndicatorMoveTogetherBeforeFingerRelease() {
        open(Friend("gesture","林澈","合成角色"),RolePrompts())
        val first=ui.onNodeWithTag("tab-panel-0",useUnmergedTree=true)
        val second=ui.onNodeWithTag("tab-panel-1",useUnmergedTree=true)
        val mover=ui.onNodeWithTag("role-tab-indicator",useUnmergedTree=true)
        val initial=mover.fetchSemanticsNode().boundsInRoot
        val width=first.fetchSemanticsNode().boundsInRoot.width
        ui.onRoot().performTouchInput {
            down(androidx.compose.ui.geometry.Offset(width*.79f,height*.65f))
            moveBy(androidx.compose.ui.geometry.Offset(-width*.10f,0f),32)
            moveBy(androidx.compose.ui.geometry.Offset(-width*.23f,0f),64)
        }
        try {
            val visible=second.fetchSemanticsNode().boundsInRoot.width / width
            val slide=(mover.fetchSemanticsNode().boundsInRoot.left-initial.left)/initial.width
            assertTrue("手指未抬起时应可见两页，下一页比例 $visible",visible in .1f.. .6f)
            assertEquals("滑块跟随页面",visible,slide,.03f)
        } finally {
            ui.onRoot().performTouchInput {
                moveBy(androidx.compose.ui.geometry.Offset(-width*.36f,0f),32)
                up()
            }
        }
        ui.onNodeWithTag("role-tab-1").assertIsSelected()
        second.performTouchInput { swipeRight(startX=width*.2f,endX=width*.8f) }
        ui.onNodeWithTag("role-tab-0").assertIsSelected()
    }
    @Test fun agreementHintOnlyAppearsInAnEmptyEditor() {
        val first = Friend("agreement-hint", "林澈", "在旧书店工作。")
        open(first, RolePrompts())
        tab(3)
        ui.onNodeWithTag("prompt-mod-custom-tail").performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
        val agreement = "我想静一静时，请给我一点时间。"
        ui.onNodeWithTag("prompt-editor-input").performTextReplacement(agreement)
        ui.onNodeWithTag("prompt-editor-done").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("config-save").performClick()
        ui.waitUntil(10000) { !vm.busy && vm.page == "detail" }
        val saved = runBlocking { vm.rolePrompts(first.id) }
        assertEquals(agreement, saved.customTail)
        val ready = CompanionPrompt.build(first, saved, emptyList(), "合成消息") as PromptBuild.Ready
        val sent = CompanionPrompt.forSend(ready.request, emptyList())
        assertTrue(sent.messages.any { it.tailSlot && agreement in it.content })
    }
    @Test fun fourTabsKeepDraftsSelectionAndRoleScopedThinking() {
        val first=Friend("synthetic-role-a","林澈","在旧书店工作，喜欢散步。")
        val other=Friend("synthetic-role-b","晴川","合成角色乙")
        val store=vm.processing.store
        runBlocking {
            store.add(listOf(other),false)
            store.updateRolePrompts(other.id){it.copy(thinkingPrompt="乙的思考")}
        }
        open(first,RolePrompts(extra="原有聊天约定",initialRelationship="在书店相识"))
        shot("role")
        ui.onNodeWithTag("role-name").performTextReplacement("新名字")
        ui.waitForIdle()
        ui.onNodeWithTag("tab-panel-0").performTouchInput { swipeLeft(startX=width*.8f,endX=width*.2f) }
        ui.onNodeWithTag("role-tab-1").assertIsSelected()
        ui.onNodeWithTag("role-thinking").assertDoesNotExist()
        shot("dialogue")
        tab(2)
        ui.onNodeWithTag("role-initial-relationship").assertTextContains("在书店相识")
        shot("relationship")
        tab(3)
        ui.onNodeWithTag("prompt-mod-thinking").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("prompt-editor-input").assertTextEquals(CompanionPrompt.DEFAULT_THINKING_BODY)
        ui.onNodeWithTag("prompt-editor-input").performTextReplacement("按 {{character}} 的口吻想。")
        ui.onNodeWithTag("prompt-editor-done").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("prompt-mod-legacy-extra").performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("prompt-editor-input").assertTextContains("原有聊天约定")
        ui.onNodeWithTag("prompt-editor-input").performTextReplacement("新的聊天约定")
        ui.onNodeWithTag("prompt-editor-done").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
        shot("agreement")
        tab(0)
        ui.onNodeWithTag("role-name").assertTextContains("新名字")
        ui.onNodeWithTag("config-save").performClick()
        ui.waitUntil(10000){!vm.busy && vm.page=="detail"}
        val saved=runBlocking{vm.rolePrompts(first.id)}
        assertEquals("新的聊天约定",saved.extra)
        assertEquals("按 {{character}} 的口吻想。",saved.thinkingPrompt)
        val request=(CompanionPrompt.build(vm.friends.single{it.id==first.id},saved,emptyList(),"合成输入") as PromptBuild.Ready).request
        val sent=CompanionPrompt.forSend(request,emptyList())
        val thinking=sent.messages.first().content
        assertTrue(thinking.contains("[内心独白]\n按 新名字 的口吻想。"))
        assertEquals(1,sent.messages.count{it.turnContext&&it.tailSlot})
        assertTrue(sent.messages.none{it.thinkingContext})
        val user=sent.messages.single{it.role=="user"}
        assertEquals("合成输入",user.content.substring(user.sourcePrefix))
        for (blank in listOf(false,true)) {
            ui.runOnIdle{vm.open("role-prompts",first.id)}
            tab(3)
            ui.onNodeWithTag("prompt-mod-thinking").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
            if(blank) {
                ui.onNodeWithTag("prompt-editor-clear").performClick()
            } else {
                ui.onNodeWithTag("prompt-editor-reset").performClick()
                ui.onNodeWithTag("prompt-editor-input").assertTextEquals(CompanionPrompt.DEFAULT_THINKING_BODY)
            }
            ui.onNodeWithTag("prompt-editor-done").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10000){!vm.busy && vm.page=="detail"}
            val updated=runBlocking{vm.rolePrompts(first.id)}
            assertEquals("",updated.thinkingPrompt)
            assertEquals(blank,updated.thinkingCleared)
            assertEquals("乙的思考",runBlocking{vm.rolePrompts(other.id)}.thinkingPrompt)
        }
    }
    @Test fun dualLegacyFieldsSurviveRename()=verifySave(Friend("both","旧角色","旧简介\n完整第二行","旧自写要求"))
    @Test fun biographyOnlySurvivesRename()=verifySave(Friend("bio","旧角色","只有旧简介",""))
    @Test fun promptOnlySurvivesRename()=verifySave(Friend("prompt","旧角色","","只有旧自写要求"))
    @Test fun explicitDefinitionKeepsPriority()=verifySave(Friend("new","新角色","不应合入的旧简介","不应合入的旧要求"),RolePrompts(characterDefinition="明确的新角色设定",expression="原表达"))
    @Test fun styleOnlySaveKeepsBothLegacyFields()=verifySave(Friend("style","旧角色","说话方式编辑前的简介","说话方式编辑前的要求"),styleOnly=true)
    @Test fun cancellingAllDefinitionVariantsLeavesStoredFieldsUntouched(){
        val cases=listOf(
            Friend("cancel-both","旧角色","旧简介","旧要求") to RolePrompts(),
            Friend("cancel-bio","旧角色","旧简介","") to RolePrompts(),
            Friend("cancel-prompt","旧角色","","旧要求") to RolePrompts(),
            Friend("cancel-new","新角色","旧简介","旧要求") to RolePrompts(characterDefinition="新设定")
        )
        for((friend,prompts) in cases){
            open(friend,prompts)
            val original=runBlocking{vm.processing.store.preference(RolePromptStore.key(friend.id),"")}
            ui.onNodeWithTag("role-name").performTextReplacement("未保存名字")
            ui.onNodeWithTag("role-definition").performScrollTo().performTextReplacement("未保存设定")
            ui.onNodeWithTag("back").performClick()
            assertEquals(friend,vm.friends.single{it.id==friend.id})
            assertEquals(original,runBlocking{vm.processing.store.preference(RolePromptStore.key(friend.id),"")})
        }
    }
}
