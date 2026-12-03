package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class UpdatesPresentationTest {
    @Test fun build81ShowsInnerWorldChangesAndKeepsThePreviousVersion() {
        val build = InstalledBuild("app.lianxu.independent", "1.0.8", 81)
        val note = requireNotNull(UpdatesPresentation.current(build))
        val latest=InstalledBuild("app.lianxu.independent","1.0.8",84)
        val current=requireNotNull(UpdatesPresentation.current(latest))
        assertEquals(current,LocalReleaseNotes.forRelease("1.0.8"))
        assertEquals(83L,UpdatesPresentation.history(latest,current).first().code)
        assertEquals(current.changes,UpdatesPresentation.noticeSummary(current))
        assertEquals(note.changes, UpdatesPresentation.noticeSummary(note))
        assertTrue(note.changes.any { "内心与记忆" in it })
        assertEquals(80L, UpdatesPresentation.history(build, note).first().code)
    }

    @Test fun build79ShowsNewStickerNoticeAndRetainsBuild78History(){
        val note = requireNotNull(LocalReleaseNotes.forVersion(79))
        assertEquals(note, LocalReleaseNotes.pending(79, LocalUpdateReceipt(78)))
        assertEquals(78L, UpdatesPresentation.history(InstalledBuild("app.lianxu.independent", "1.0.8", 79), note).first().code)
        assertTrue(UpdatesPresentation.noticeSummary(note).all { it.length <= 32 })
        for (word in listOf("GIF", "一键补全", "两轮", "轻抽屉", "大括号", "1 至 100", "恢复"))
            assertTrue(word, UpdatesPresentation.summary(note).any { word in it })
    }

    @Test fun release108HasShortHighlightsAndPreservesPreviousEntry(){
        val note=requireNotNull(LocalReleaseNotes.forVersion(78L))
        assertEquals("1.0.8",note.version)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertTrue(highlights.size in 6..7)
        assertTrue(highlights.all{it.length<=32})
        for(word in listOf("万轮长聊发送","暖纸记忆规则","40 / 30","分批建索引","派生总结","服务商和地址","旧草稿","流式回复","缩略图","重试"))
            assertTrue(word,highlights.any{word in it})
        val details=UpdatesPresentation.summary(note)
        for(word in listOf("近期保留 40 轮","每批总结 30 轮","自定义轮数","手输正整数","后台运行提示","顶部横幅与锁屏显示","步骤卡","来源快照","版本 22","版本 23","v2","v1","已读时间","仅角色设定","思考标签","角色包","每批总结轮数","逐批补跑","主动消息","引用","时间参考","工具说明","最末尾","纯文字","辅助看图","逐字引用","对应消息","就地重试","原样再发","输入框草稿")) assertTrue(word,details.any{word in it})
        assertTrue(note.limits.any{"不要卸载" in it && "67 至 77" in it})
        assertEquals(1, LocalReleaseNotes.history(78L).count { it.version == "1.0.8" })
        assertTrue(note.limits.any { "67 至 76 未逐包实测" in it })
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
