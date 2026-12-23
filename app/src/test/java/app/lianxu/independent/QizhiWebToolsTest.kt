package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QizhiWebToolsTest {
    private fun evidence(url: String, text: String = "公开正文") =
        ResearchEvidence("公开页面", url, "网页正文：$text", body = text, layer = "网页正文")

    private class FakeGateway(var current: List<ResearchTarget>) : QizhiWebGateway {
        val reads = mutableListOf<Pair<ResearchTarget, String>>()
        var onRead: suspend (ResearchTarget, String) -> List<ResearchEvidence> = { _, _ -> emptyList() }
        var afterRead: (() -> List<ResearchTarget>)? = null
        override suspend fun targets(): List<ResearchTarget> = current
        override suspend fun read(target: ResearchTarget, question: String): List<ResearchEvidence> {
            reads += target to question
            afterRead?.let { current = it() }
            return onRead(target, question)
        }
    }

    private val searchTarget = ResearchTarget("search", "搜索公开网页（只返回摘要）", "rev-search:rev-read")
    private val readTarget = ResearchTarget("read", "读取指定 HTTPS 网页正文", "rev-read", acceptsQuery = false)
    private val browserTarget = ResearchTarget("browser", "浏览器", "rev-browser", acceptsQuery = false)
    private val pluginTarget = ResearchTarget("plugin.tool", "插件", "rev-plugin")

    @Test fun toolsOnlyExposeSearchAndReadTargetsFromRegistry() = runBlocking {
        val gateway = FakeGateway(listOf(browserTarget, pluginTarget, searchTarget, readTarget))
        val runner = QizhiWebTargetRunner(gateway)
        val tools = runner.tools()
        assertEquals("rev-search:rev-read", tools.searchRevision)
        assertEquals("rev-read", tools.readRevision)
        assertTrue(tools.searchAvailable && tools.readAvailable && tools.any)
        assertEquals(QizhiWebTools(), QizhiWebTargetRunner(FakeGateway(listOf(browserTarget))).tools())
    }

    @Test fun searchAndReadPassTheRawTargetWithoutRenderer() = runBlocking {
        val gateway = FakeGateway(listOf(searchTarget, readTarget))
        gateway.onRead = { target, question ->
            if (target.id == "search") listOf(ResearchEvidence("结果", "https://docs.example.com/a", "搜索结果：$question", layer = "搜索结果"))
            else listOf(evidence(question))
        }
        val runner = QizhiWebTargetRunner(gateway)
        val search = runner.search("官方文档", searchTarget.revision)
        assertTrue(search is QizhiWebOutcome.Success)
        assertEquals(1, (search as QizhiWebOutcome.Success).items.size)

        val read = runner.read("https://docs.example.com/a", readTarget.revision)
        assertTrue(read is QizhiWebOutcome.Success)
        assertEquals(listOf(searchTarget to "官方文档", readTarget to "https://docs.example.com/a"), gateway.reads)
    }

    @Test fun changedRevisionBeforeCallIsRevokedWithoutCallingNetwork() = runBlocking {
        val gateway = FakeGateway(listOf(searchTarget, readTarget))
        val runner = QizhiWebTargetRunner(gateway)
        val search = runner.search("官方文档", "stale-search-rev")
        assertTrue(search is QizhiWebOutcome.Revoked)
        val read = runner.read("https://docs.example.com/a", "stale-read-rev")
        assertTrue(read is QizhiWebOutcome.Revoked)
        assertTrue(gateway.reads.isEmpty())
    }

    @Test fun revocationDuringCallDiscardsLateResult() = runBlocking {
        for (useSearch in listOf(true, false)) {
            val gateway = FakeGateway(listOf(searchTarget, readTarget))
            gateway.onRead = { _, _ -> listOf(evidence("https://docs.example.com/a")) }
            gateway.afterRead = { emptyList() }
            val runner = QizhiWebTargetRunner(gateway)
            val outcome = if (useSearch) runner.search("官方文档", searchTarget.revision)
            else runner.read("https://docs.example.com/a", readTarget.revision)
            assertTrue(outcome is QizhiWebOutcome.Revoked)
        }
    }

    @Test fun failuresMapToSafeCodesAndRevocationWinsWhenTargetDisappears() = runBlocking {
        val gateway = FakeGateway(listOf(searchTarget, readTarget))
        gateway.onRead = { _, _ -> throw BrowserReadUnavailable("需要浏览器") }
        val runner = QizhiWebTargetRunner(gateway)
        val needsBrowser = runner.read("https://docs.example.com/a", readTarget.revision)
        assertTrue(needsBrowser is QizhiWebOutcome.Failed)
        assertEquals("needs_browser", (needsBrowser as QizhiWebOutcome.Failed).code)

        gateway.onRead = { _, _ -> throw IOException("broken") }
        val failed = runner.search("官方文档", searchTarget.revision)
        assertTrue(failed is QizhiWebOutcome.Failed)
        assertEquals("failed", (failed as QizhiWebOutcome.Failed).code)

        gateway.onRead = { _, _ -> throw IOException("late failure") }
        gateway.afterRead = { listOf(readTarget.copy(revision = "rev-read-2")) }
        val revoked = runner.read("https://docs.example.com/a", readTarget.revision)
        assertTrue(revoked is QizhiWebOutcome.Revoked)
    }

    @Test fun cancellationPropagatesThroughTargetRunner() = runBlocking {
        val gateway = FakeGateway(listOf(searchTarget))
        gateway.onRead = { _, _ -> throw CancellationException("stop") }
        val error = runCatching { QizhiWebTargetRunner(gateway).search("官方文档", searchTarget.revision) }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }

    @Test fun outboundPolicyAllowsOnlySafeQueriesAndExplicitOrSearchLinks() {
        assertTrue(QizhiWebPolicy.queryAllowed("恋叙 使用指南"))
        assertTrue(QizhiWebPolicy.queryAllowed("查".repeat(120)))
        assertFalse(QizhiWebPolicy.queryAllowed("查".repeat(121)))
        assertFalse(QizhiWebPolicy.queryAllowed("  "))
        assertFalse(QizhiWebPolicy.queryAllowed("SESSDATA=raw_secret"))
        assertFalse(QizhiWebPolicy.queryAllowed("token=[已脱敏]"))
        assertFalse(QizhiWebPolicy.queryAllowed("打开 C:\\Users\\alice\\secret.txt"))
        assertFalse(QizhiWebPolicy.queryAllowed("路径 /data/data/app/db"))
        assertTrue(QizhiWebPolicy.queryAllowed("查询\r\n公开资料"))
        assertFalse(QizhiWebPolicy.queryAllowed("api_key=raw_plain"))
        assertFalse(QizhiWebPolicy.queryAllowed("secret: raw_plain"))
        assertFalse(QizhiWebPolicy.queryAllowed("QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo="))
        assertFalse(QizhiWebPolicy.queryAllowed("A1b2C3d4E5f6G7h8I9j0K1l2M3n4"))
        assertTrue(QizhiWebPolicy.urlAllowed("https://docs.example.com/guide/start"))
        assertFalse(QizhiWebPolicy.urlAllowed("http://docs.example.com/guide"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://docs.example.com/a?token=raw"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://docs.example.com/a?SESSDATA=raw"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://docs.example.com/a?api_key=raw"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://docs.example.com/a?key=raw"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://docs.example.com/a?%74oken=raw"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://docs.example.com/a#access_token=raw"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://docs.example.com/a#sig=raw"))
        assertFalse(QizhiWebPolicy.urlAllowed("https://user:pass@docs.example.com/a"))

        val links = QizhiWebPolicy.explicitHttpsLinks(
            "看看（https://docs.example.com/guide/start）。以及 https://en.wikipedia.org/wiki/Lianxu_(app)，还有 http://plain.example.com/x，以及 https://docs.example.com/bad?token=raw_secret",
        )
        assertEquals(
            setOf(
                "https://docs.example.com/guide/start",
                "https://en.wikipedia.org/wiki/Lianxu_(app)",
            ),
            links,
        )
        assertEquals("https://docs.example.com/", QizhiWebPolicy.canonicalHttpsUrl("https://docs.example.com"))
        assertNull(QizhiWebPolicy.canonicalHttpsUrl("http://docs.example.com"))
        assertEquals("docs.example.com", QizhiWebPolicy.publicDomain("https://Docs.Example.com:8443/guide?x=1"))
    }

    @Test fun inFlightSearchOrReadIsCancelledImmediatelyWhenTargetIsRevoked() = runBlocking {
        for (useSearch in listOf(true, false)) {
            val started = CompletableDeferred<Unit>()
            val gateway = FakeGateway(listOf(searchTarget, readTarget))
            gateway.onRead = { _, _ ->
                started.complete(Unit)
                awaitCancellation()
            }
            val runner = QizhiWebTargetRunner(gateway)
            val job = async {
                if (useSearch) runner.search("官方文档", searchTarget.revision)
                else runner.read("https://docs.example.com/a", readTarget.revision)
            }
            withTimeout(2000) { started.await() }
            QizhiWebRevocationRegistry.revoke(listOf(if (useSearch) searchTarget else readTarget))
            val outcome = withTimeout(2000) { job.await() }
            assertTrue("useSearch=$useSearch outcome=$outcome", outcome is QizhiWebOutcome.Revoked)
            assertTrue(gateway.reads.size == 1)
        }
    }
}
