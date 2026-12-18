package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class UpdatesPresentationTest {
    @Test fun release204(){
        val latest=InstalledBuild("app.lianxu.independent","2.0.4",204)
        val note=requireNotNull(UpdatesPresentation.current(latest))
        assertEquals(note,LocalReleaseNotes.forRelease("2.0.4"))
        assertEquals(204L,note.code)
        assertEquals("2.0.4",note.version)
        assertEquals("恋叙 2.0.4",note.title)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(5,highlights.size)
        assertTrue(highlights.all{it.isNotBlank()})
        val summary=UpdatesPresentation.summary(note)
        assertEquals(5,summary.size)
        assertTrue(summary.all{it.isNotBlank()})
        assertEquals(6,note.changes.size)
        assertTrue(note.changes.all{it.isNotBlank()})
        assertEquals(2,note.limits.size)
        assertTrue(note.limits.all{it.isNotBlank()})
        assertTrue(note.changes.any{"向量建档" in it&&"移动网络" in it&&"自动中止" in it})
        assertTrue(note.changes.any{"按意思搜记忆" in it&&"意思相近的回忆" in it&&"不消耗网费" in it})
        assertTrue(note.changes.any{"Emoji + 表情包" in it&&"整枚复合表情" in it&&"上次停留标签" in it})
        assertTrue(note.changes.any{"语音导演" in it&&"句尾标点" in it&&"减少尾字含糊" in it})
        assertTrue(note.changes.any{"短时追问" in it&&"混合尾标" in it&&"围栏内容" in it})
        assertTrue(note.changes.any{"没记住" in it&&"待确认" in it&&"撤权" in it})
        assertTrue(highlights.any{"向量建档" in it&&"随时停止" in it})
        assertTrue(highlights.any{"按意思搜记忆" in it&&"不重复联网" in it})
        assertTrue(highlights.any{"Emoji" in it&&"表情包" in it&&"光标插入" in it})
        assertTrue(highlights.any{"语音导演" in it&&"句尾停顿" in it&&"静默补齐" in it})
        assertTrue(highlights.any{"混合" in it&&"短时追问" in it&&"没记住" in it})
        assertTrue(summary.any{"向量建档" in it&&"本地占用空间" in it&&"移动网络" in it})
        assertTrue(summary.any{"按意思" in it&&"不消耗网费" in it})
        assertTrue(summary.any{"Emoji + 表情包" in it&&"整枚复合表情" in it})
        assertTrue(summary.any{"戏感力度" in it&&"静默补齐句尾标点" in it})
        assertTrue(summary.any{"短时追问" in it&&"没记住" in it&&"撤权" in it})
        assertTrue(note.limits.any{"向量模型" in it&&"不影响聊天与记忆读写" in it})
        assertTrue(note.limits.any{"角色回复副本" in it&&"外部语音服务" in it})
        assertEquals(203L,UpdatesPresentation.history(latest,note).first().code)
        assertEquals("2.0.3",LocalReleaseNotes.forVersion(203)?.version)
        assertEquals(203L,LocalReleaseNotes.forRelease("2.0.3")?.code)
    }

    @Test fun release203(){
        val latest=InstalledBuild("app.lianxu.independent","2.0.3",203)
        val note=requireNotNull(UpdatesPresentation.current(latest))
        assertEquals(note,LocalReleaseNotes.forRelease("2.0.3"))
        assertEquals(203L,note.code)
        assertEquals("2.0.3",note.version)
        assertEquals("恋叙 2.0.3",note.title)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(4,highlights.size)
        assertTrue(highlights.all{it.isNotBlank()})
        val summary=UpdatesPresentation.summary(note)
        assertEquals(4,summary.size)
        assertTrue(summary.all{it.isNotBlank()})
        assertEquals(4,note.changes.size)
        assertTrue(note.changes.all{it.isNotBlank()})
        assertEquals(2,note.limits.size)
        assertTrue(note.limits.all{it.isNotBlank()})
        assertTrue(note.changes.any{"2,048" in it&&"短锁分页" in it&&"安全熔断" in it})
        assertTrue(note.changes.any{"64 条" in it&&"16 条" in it&&"15 秒" in it&&"2 秒" in it})
        assertTrue(note.changes.any{"OpenCode Go · 向量" in it&&"模型名" in it})
        assertTrue(note.changes.any{"已更新旧记忆" in it&&"（已更新）" in it})
        assertTrue(highlights.any{"2,048" in it&&"不卡聊天" in it})
        assertTrue(highlights.any{"16 条" in it&&"64 条" in it})
        assertTrue(highlights.any{"重复触发" in it&&"删改复核" in it})
        assertTrue(highlights.any{"模型用途页" in it&&"已更新旧记忆" in it})
        assertTrue(summary.any{"2,048" in it&&"短锁分页" in it})
        assertTrue(summary.any{"OpenCode Go · 向量" in it&&"模型名" in it})
        assertTrue(note.limits.any{"向量模型" in it})
        assertTrue(note.limits.any{"Android 15" in it&&"v28" in it})
        assertEquals(202L,UpdatesPresentation.history(latest,note).first().code)
        assertEquals("2.0.2",LocalReleaseNotes.forVersion(202)?.version)
        assertEquals(202L,LocalReleaseNotes.forRelease("2.0.2")?.code)
    }

    @Test fun release202IsConsolidatedWithCleanHighlightsAndDirectlyFollows201(){
        val latest=InstalledBuild("app.lianxu.independent","2.0.2",202)
        val note=requireNotNull(UpdatesPresentation.current(latest))
        assertEquals(note,LocalReleaseNotes.forRelease("2.0.2"))
        assertEquals(202L,note.code)
        assertEquals("2.0.2",note.version)
        assertEquals("恋叙 2.0.2",note.title)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(5,highlights.size)
        assertTrue(highlights.all{it.isNotBlank()})
        val summary=UpdatesPresentation.summary(note)
        assertEquals(5,summary.size)
        assertTrue(summary.all{it.isNotBlank()})
        assertEquals(5,note.changes.size)
        assertTrue(note.changes.all{it.isNotBlank()})
        assertEquals(2,note.limits.size)
        assertTrue(note.limits.all{it.isNotBlank()})
        assertTrue(note.changes.any{"主动联系" in it&&"v28" in it})
        assertTrue(note.changes.any{"返回自循环" in it&&"系统返回键" in it})
        assertTrue(note.changes.any{"显示两遍" in it&&"独立过渡短句" in it})
        assertTrue(note.changes.any{"M 编号" in it&&"异事一成一败" in it})
        assertTrue(note.changes.any{"gemini-embedding-2" in it&&"/embeddings/models" in it})
        assertTrue(highlights.any{"主动联系" in it&&"核心记忆" in it})
        assertTrue(highlights.any{"OpenCode Go" in it&&"OpenRouter" in it})
        assertTrue(summary.any{"gemini-embedding-2" in it&&"/embeddings/models" in it})
        assertTrue(note.limits.any{"向量模型" in it})
        assertTrue(note.limits.any{"Android 15" in it})
        assertEquals(201L,UpdatesPresentation.history(latest,note).first().code)
        assertEquals("2.0.1",LocalReleaseNotes.forVersion(201)?.version)
        assertEquals(201L,LocalReleaseNotes.forRelease("2.0.1")?.code)
    }

    @Test fun release201IsConsolidatedWithCleanHighlightsAndDirectlyFollows200(){
        val latest=InstalledBuild("app.lianxu.independent","2.0.1",201)
        val note=requireNotNull(UpdatesPresentation.current(latest))
        assertEquals(note,LocalReleaseNotes.forRelease("2.0.1"))
        assertEquals(201L,note.code)
        assertEquals("2.0.1",note.version)
        assertEquals("恋叙 2.0.1",note.title)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(5,highlights.size)
        assertTrue(highlights.all{it.length<=32})
        val summary=UpdatesPresentation.summary(note)
        assertEquals(5,summary.size)
        assertEquals(8,note.changes.size)
        assertTrue(note.changes.size>summary.size)
        assertTrue(note.limits.any{"请勿先卸载" in it})
        assertTrue(note.limits.any{"v28" in it})
        assertEquals(200L,UpdatesPresentation.history(latest,note).first().code)
        assertEquals("2.0.0",LocalReleaseNotes.forVersion(200)?.version)
    }

    @Test fun release200IsConsolidatedWithCleanHighlightsAndDirectlyFollows108(){
        val latest=InstalledBuild("app.lianxu.independent","2.0.0",200)
        val note=requireNotNull(UpdatesPresentation.current(latest))
        assertEquals(note,LocalReleaseNotes.forRelease("2.0.0"))
        assertEquals(200L,note.code)
        assertEquals("恋叙 2.0.0",note.title)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(5,highlights.size)
        assertTrue(highlights.all{it.length<=32})
        for(word in listOf("小剧场","纪念册","语音","搜索","思考","表情","联网","逐气泡","自由续约"))
            assertTrue(word,highlights.any{word in it})
        val summary=UpdatesPresentation.summary(note)
        assertEquals(5,summary.size)
        assertEquals(10,note.changes.size)
        assertTrue(note.changes.size>summary.size)
        assertTrue(note.changes.any{"展示型角色名片" in it})
        assertTrue(note.changes.any{"小剧场" in it&&"纪念册" in it})
        assertTrue(note.changes.any{"自由续约" in it})
        assertTrue(summary.any{"展示型角色名片" in it})
        assertFalse((note.changes+summary).any{"角色印象卡" in it})
        assertTrue(note.limits.any{"不要卸载" in it||"请勿先卸载" in it})
        assertTrue(note.limits.any{"v28" in it})
        assertEquals(85L,UpdatesPresentation.history(latest,note).first().code)
        assertEquals("1.0.8",LocalReleaseNotes.forVersion(85)?.version)
    }

    @Test fun release108IsConsolidatedWithCleanHighlightsAndDirectlyFollows107(){
        val latest=InstalledBuild("app.lianxu.independent","1.0.8",85)
        val note=requireNotNull(UpdatesPresentation.current(latest))
        assertEquals(note,LocalReleaseNotes.forRelease("1.0.8"))
        assertEquals(85L,note.code)
        assertEquals("1.0.8",note.version)
        assertEquals("恋叙 1.0.8",note.title)
        val highlights=UpdatesPresentation.noticeSummary(note)
        assertEquals(5,highlights.size)
        assertTrue(highlights.all{it.length<=32})
        for(word in listOf("表情包","回复延迟","朗读","内心与记忆","暖纸","长聊"))
            assertTrue(word,highlights.any{word in it})
        val summary=UpdatesPresentation.summary(note)
        assertEquals(5,summary.size)
        assertTrue(summary.any{"设置 → 回复延迟" in it})
        assertTrue(summary.any{"设置 → 记忆规则" in it})
        assertTrue(note.changes.size>summary.size)
        assertTrue(note.limits.any{"不要卸载" in it})
        assertTrue(note.limits.any{"重新开启" in it})
        assertEquals(1,LocalReleaseNotes.history(85L).count{it.version=="1.0.8"})
        assertEquals(66L,UpdatesPresentation.history(latest,note).first().code)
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
