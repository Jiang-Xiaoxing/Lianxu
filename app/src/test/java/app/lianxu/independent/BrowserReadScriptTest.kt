package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class BrowserReadScriptTest {
    @Test fun acceptedProgramsKeepTheObservedTextSourceAndRunWithOneLiteralGet() {
        val code="""
            fetch("/public/article.json").then(response => response.json()).then(data => {
                const headline = document.querySelector("#headline");
                headline.textContent = data.article.title;
                document.getElementById('summary').innerText = '摘要：' + data.article.summary;
            });
        """.trimIndent()
        val script=BrowserReadScript.parse(code)
        assertEquals("/public/article.json",script.resource)
        assertTrue(script.javascript.contains("article . summary"))
        assertNull(BrowserReadScript.parse("document.querySelector('main').textContent='动态公告';").resource)
        val async=BrowserReadScript.parse("""
            async function render() {
                const response = await fetch('/notice');
                const news = await response.text();
                document.querySelector('.notice').textContent = news;
            }
            render();
        """.trimIndent())
        assertEquals("/notice",async.resource)
    }

    @Test fun unrecognisedScriptActionsAreNeverExecutedOrConvertedToReads() {
        val rejected=listOf(
            "fetch('/public', {method:'POST'})",
            "document.querySelector('form').submit()",
            "window.open('/public')",
            "document.getElementById('x').innerHTML='<b>hello</b>'",
            "document.title='first'; navigator.geolocation.getCurrentPosition()",
            "fetch('/public').then(r=>r.json()).then(d=>{document.title=d.constructor;})",
            "document.title='ok'; document.cookie='key=value'",
            "while(true){}"
        )
        rejected.forEach { script -> assertThrows(BrowserReadUnavailable::class.java) { BrowserReadScript.parse(script) } }
    }
}
