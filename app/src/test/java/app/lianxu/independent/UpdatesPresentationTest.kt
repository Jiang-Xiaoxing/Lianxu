package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class UpdatesPresentationTest {
    @Test fun release108HasShortHighlightsAndPreservesPreviousEntry(){
        val note=requireNotNull(LocalReleaseNotes.forVersion(74L))
        assertEquals("1.0.8",note.version)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(9,highlights.size)
        assertTrue("新消息横幅" in highlights[0])
        assertTrue("未读数字" in highlights[1])
        assertTrue("向右弹入" in highlights[2])
        assertTrue(highlights.all{it.length<=32})
        for(word in listOf("复制一份","地址和密钥","长按","朗读","直达设置","思考提示移到末尾","图片和视频观察","记忆总结卡住","积压超限","逐字引用原话","按原话时间","停止免提示","自己气泡重发","就地重试","保留草稿")) assertTrue(word,highlights.any{word in it})
        val details=UpdatesPresentation.summary(note)
        for(word in listOf("每批总结轮数","逐批补跑","主动消息","引用","时间参考","工具说明","最末尾","纯文字","辅助看图","逐字引用","对应消息","就地重试","原样再发","输入框草稿")) assertTrue(word,details.any{word in it})
        assertTrue(note.limits.any{"不要卸载" in it && "67 至 73" in it})
        assertEquals("1.0.7",LocalReleaseNotes.forVersion(66)?.version)
    }

    @Test fun release107HasThreeShortHighlightsAndPreservesPreviousEntry(){
        val note=requireNotNull(LocalReleaseNotes.forVersion(66))
        assertEquals("1.0.7",note.version)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(3,highlights.size)
        assertTrue(highlights.all{it.length<=32})
        for(word in listOf("暖纸","引用回复","免打扰","音色库")) assertTrue(word,highlights.any{word in it})
        assertTrue(note.limits.any{"不要卸载" in it})
        assertEquals("1.0.6",LocalReleaseNotes.forVersion(65)?.version)
    }

    @Test fun release106HasThreeShortHighlightsAndPreservesPreviousEntry(){
        val note=requireNotNull(LocalReleaseNotes.forVersion(65))
        assertEquals("1.0.6",note.version)
        assertEquals(3,UpdatesPresentation.noticeSummary(note).size)
        assertTrue(UpdatesPresentation.noticeSummary(note).all{it.length<=32})
        assertTrue(note.changes.any{"整体翻新前台聊天" in it})
        assertTrue(UpdatesPresentation.noticeSummary(note).any{"先进入主页" in it})
        assertTrue(UpdatesPresentation.noticeSummary(note).any{"DeepSeek" in it})
        assertTrue(note.changes.any{"不诱导排他依赖" in it})
        assertEquals("1.0.5",LocalReleaseNotes.forVersion(64)?.version)
    }
    @Test fun release105HasThreeShortHighlightsAndPreservesPreviousEntry(){
        val note=requireNotNull(LocalReleaseNotes.forVersion(64))
        assertEquals("1.0.5",note.version)
        assertEquals(3,UpdatesPresentation.noticeSummary(note).size)
        assertTrue(UpdatesPresentation.noticeSummary(note).all{it.length<=32})
        assertTrue(note.changes.any{"辅助看图全面沿用" in it})
        assertTrue(note.changes.any{"一键跳转" in it})
        assertEquals("1.0.4",LocalReleaseNotes.forVersion(63)?.version)
    }
    @Test fun mediaReleaseHasThreeShortHighlightsAndPreservesThePreviousEntry(){
        val note=requireNotNull(LocalReleaseNotes.forVersion(63))
        assertEquals("1.0.4",note.version)
        assertEquals(3,UpdatesPresentation.noticeSummary(note).size)
        assertTrue(UpdatesPresentation.noticeSummary(note).all{it.length<=32})
        assertTrue(note.changes.any{"每秒抽取一帧" in it})
        assertTrue(note.changes.any{"本机滚动记录" in it})
        assertEquals("1.0.3",LocalReleaseNotes.forVersion(62)?.version)
    }
    @Test fun creationReleaseSummaryKeepsFullChangesAndLimits(){
        val note=LocalReleaseNotes.forVersion(62)!!
        assertEquals("1.0.3",note.version);assertEquals(6,note.changes.size)
        assertEquals(3,UpdatesPresentation.noticeSummary(note).size)
        assertTrue(UpdatesPresentation.noticeSummary(note).all{it.length<=32})
        assertTrue(note.changes.any{"记忆整理和识图" in it});assertTrue(note.limits.any{"不能自动保证" in it})
        assertTrue(note.limits.any{"不要卸载" in it})
    }
    @Test fun startupHighlightsAreBriefAndDoNotReplaceFullVersionFacts(){
        val note=LocalReleaseNotes.forVersion(61)!!
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(3,highlights.size)
        assertTrue(highlights.all{it.length<=32})
        assertTrue(highlights.joinToString("").length<UpdatesPresentation.summary(note).joinToString("").length)
        assertEquals(7,note.changes.size)
        assertEquals(3,note.limits.size)
        assertTrue(note.limits.any{"没有修复" in it})
        assertTrue(highlights.none{"主动联系" in it||"准点" in it})
    }
    @Test fun startupHighlightsStayMatchedToEachOtherKnownVersion(){
        LocalReleaseNotes.history(60).forEach{note->
            assertEquals(UpdatesPresentation.summary(note),UpdatesPresentation.noticeSummary(note))
        }
    }
    @Test fun localExperienceIsNotAddedToPublishedVersionFacts(){
        val published=LocalReleaseNotes.forVersion(60)!!
        assertEquals("1.0.1",published.version)
        assertEquals(4,published.changes.size)
        assertFalse(published.changes.any{"分页" in it||"暖灰棕" in it})
        assertEquals(3,UpdatesPresentation.experienceFor(60)!!.size)
    }
    @Test fun experienceIsOnlyShownForItsActualBaseBuild(){
        for(code in listOf(0L,16L,59L,61L,99L))assertNull(UpdatesPresentation.experienceFor(code))
    }
    @Test fun latestSummariesKeepOriginalRecordsAvailable(){
        for(code in listOf(59L,60L)){
            val original=LocalReleaseNotes.forVersion(code)!!
            assertEquals(3,UpdatesPresentation.summary(original).size)
            assertTrue(original.changes.size>UpdatesPresentation.summary(original).size)
            assertTrue(original.limits.isNotEmpty())
        }
    }
    @Test fun olderVersionsKeepEveryOriginalChangeAndWarning(){
        val history=LocalReleaseNotes.history(60)
        assertEquals(60L,history.first().code)
        assertEquals(16L,history.last().code)
        assertTrue(history.none{it.version=="0.9.0"||it.version=="0.8.0"})
        history.forEach{assertTrue(UpdatesPresentation.summary(it).size in 1..3);assertTrue(it.changes.isNotEmpty());assertTrue(it.limits.isNotEmpty())}
        assertEquals(17,LocalReleaseNotes.forVersion(58)!!.changes.size)
        assertTrue(LocalReleaseNotes.forVersion(16)!!.limits.any{"没有密码保护" in it})
    }
}
