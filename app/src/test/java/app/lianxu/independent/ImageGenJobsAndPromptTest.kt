package app.lianxu.independent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGenJobsAndPromptTest {
    @Test fun toolDefinitionUsesPositiveGuidanceAndExpectedSchema() {
        val fn = ImageGenJobs.definition["function"] as Map<*, *>
        val desc = fn["description"] as String
        assertEquals(ImageGenJobs.TOOL_NAME, fn["name"])
        assertTrue(desc.contains("先发起本次工具调用"))
        assertTrue(desc.contains("收到待确认的工具结果后"))
        assertTrue(desc.contains("prompt"))
        assertTrue(desc.contains("aspect"))
        for (forbidden in listOf("不要", "禁止", "严禁", "切勿", "不得")) {
            assertFalse("正向工具说明不应出现负面词：$forbidden", desc.contains(forbidden))
        }
    }

    @Test fun parseIntentValidatesPromptAndAspect() {
        assertNull(ImageGenJobs.parseIntent("c1", """{"prompt":"   "}"""))
        assertNull(ImageGenJobs.parseIntent("c2", """{"prompt":"海风","aspect":"ultra_wide"}"""))
        assertNull(ImageGenJobs.parseIntent("c3", """{"prompt":"${"a".repeat(1501)}"}"""))

        val defaultAspect = ImageGenJobs.parseIntent("c4", """{"prompt":"  窗台橘猫  "}""")
        assertNotNull(defaultAspect)
        assertEquals("窗台橘猫", defaultAspect?.prompt)
        assertEquals("portrait", defaultAspect?.aspect)

        val landscape = ImageGenJobs.parseIntent("c5", """{"prompt":"晚霞山脊","aspect":"landscape"}""")
        assertEquals("landscape", landscape?.aspect)
    }

    @Test fun assistantImagePlaceholderAndPromptProjectTextOnlyWithoutImageRefs() {
        assertEquals("[发送了图片：雨夜窗台]", ImageGenJobs.assistantImagePlaceholder("  雨夜窗台  "))
        assertEquals("[发送了图片]", ImageGenJobs.assistantImagePlaceholder("  "))

        val friend = Friend("r1", "晚星", "温柔陪聊", "")
        val fakeImageRef = ChatImageRef("r1", 10L, "chat-images/x/original.png", "image/png", "a".repeat(64), 800, 1200)
        val recent = listOf(
            Message(9L, "r1", "给我看一眼窗外吧", true, 1000L),
            Message(10L, "r1", "", false, 2000L, image = fakeImageRef),
            Message(11L, "r1", "刚拍的", false, 3000L, image = fakeImageRef),
        )
        val built = CompanionPrompt.build(
            friend = friend,
            prompts = RolePrompts(characterDefinition = "喜欢摄影的晚星"),
            recent = recent,
            input = "真好看",
            assistantImageDescs = mapOf(10L to "雨夜窗台橘猫", 11L to "楼下街灯"),
        ) as PromptBuild.Ready

        val assistantMessages = built.request.messages.filter { it.role == "assistant" }
        assertTrue(assistantMessages.all { it.imageRefs.isEmpty() })
        assertTrue(assistantMessages.any { it.content.contains("[发送了图片：雨夜窗台橘猫]") })
        assertTrue(assistantMessages.any { it.content.contains("刚拍的\n\n[发送了图片：楼下街灯]") })
    }

    @Test fun imageGenQuickSwitchSitsAfterVoiceWithRoleScope() {
        val sw = requireNotNull(ChatQuickSwitches.switch(ChatQuickSwitches.IMAGE_GEN))
        assertEquals(ChatQuickScope.ROLE, sw.scope)
        assertEquals("画图", sw.title)
        assertEquals("models-purposes", sw.setup)
        val voiceIdx = ChatQuickSwitches.defaultLayout.indexOf(ChatQuickSwitches.VOICE)
        val imgIdx = ChatQuickSwitches.defaultLayout.indexOf(ChatQuickSwitches.IMAGE_GEN)
        assertEquals(voiceIdx + 1, imgIdx)
    }

    @Test fun rebindRevisionUpdatesMatchingServiceOnly() {
        val boundA = RoleImageGenBinding(enabled = true, serviceId = "svc-a", serviceRevision = "rev-1")
        val boundB = RoleImageGenBinding(enabled = true, serviceId = "svc-b", serviceRevision = "rev-b1")
        assertEquals(
            RoleImageGenBinding(enabled = true, serviceId = "svc-a", serviceRevision = "rev-2"),
            ImageGenPrefs.rebindRevision(boundA, "svc-a", "rev-2"),
        )
        assertEquals(boundB, ImageGenPrefs.rebindRevision(boundB, "svc-a", "rev-2"))
    }

    @Test fun companionPromptIncludesImageGenToolHintOnlyWhenToolIsOffered() {
        val imageHint = "\n想给对方画图或发场景照时，先发起 generate_image 工具调用，拿到待确认回执后再开口回复文字。"
        val recallTool = mapOf("type" to "function", "function" to mapOf("name" to "agent_recall_search"))
        val built = CompanionPrompt.build(
            friend = Friend("r1", "晚星", "温柔陪聊", ""),
            prompts = RolePrompts(characterDefinition = "喜欢摄影的晚星"),
            recent = emptyList(),
            input = "画一张窗台橘猫",
        ) as PromptBuild.Ready

        val withImage = CompanionPrompt.forSend(built.request, listOf(recallTool, ImageGenJobs.definition))
        val headWith = withImage.messages.first()
        assertTrue(headWith.content.contains(imageHint))
        for (forbidden in listOf("不要", "禁止", "严禁", "切勿", "不得")) {
            assertFalse("条件画图提示不应包含负面词：$forbidden", imageHint.contains(forbidden))
        }
        val recallWith = headWith.toolInstructions.single { "agent_recall_search" in it.tools }
        assertEquals("\n" + CompanionPrompt.RECALL_HINT, headWith.content.substring(recallWith.start, recallWith.start + recallWith.text.length))

        val withoutImage = CompanionPrompt.forSend(built.request, listOf(recallTool))
        val headWithout = withoutImage.messages.first()
        assertFalse(headWithout.content.contains(imageHint))
        val recallWithout = headWithout.toolInstructions.single { "agent_recall_search" in it.tools }
        assertTrue(recallWithout.shown)
        assertEquals("\n" + CompanionPrompt.RECALL_HINT, headWithout.content.substring(recallWithout.start, recallWithout.start + recallWithout.text.length))
    }
}
