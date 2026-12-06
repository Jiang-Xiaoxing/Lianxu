package app.lianxu.independent

/** Only these complete programs may run offline: assign visible text, optionally from one literal GET response. */
internal data class BrowserReadScript(val javascript: String, val resource: String?) {
    companion object {
        fun parse(source: String): BrowserReadScript = ReadProgram(source).parse()
    }
}

private class ReadProgram(private val source: String) {
    private val tokens = mutableListOf<String>()
    private var index = 0
    private var resource: String? = null
    private val elements = mutableSetOf<String>()
    private var payload: String? = null
    private var assignmentsSeen = 0

    private fun unsupported(): Nothing = throw BrowserReadUnavailable("这个网页需要运行未受约束的脚本，暂时读不到动态正文。")
    private fun checkProgram(ok: Boolean) { if (!ok) unsupported() }
    private fun take(token: String): Boolean = (tokens.getOrNull(index) == token).also { if (it) index++ }
    private fun expect(token: String) { if (!take(token)) unsupported() }
    private fun name(): String = tokens.getOrNull(index++)?.takeIf {
        identifier.matches(it) && it !in reserved
    } ?: unsupported()
    private fun string(): String {
        val raw = tokens.getOrNull(index++) ?: unsupported()
        if (!raw.startsWith('"')) unsupported()
        return raw.substring(1,raw.length-1)
    }

    // Do not pass through comments, escapes, template literals, regexes, or arbitrary expressions.
    private fun lex() {
        checkProgram(source.length <= 64*1024)
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            when {
                ch.isWhitespace() -> i++
                source.startsWith("//",i) -> i = source.indexOf('\n',i+2).let { if (it < 0) source.length else it+1 }
                source.startsWith("/*",i) -> {
                    val end = source.indexOf("*/",i+2)
                    checkProgram(end >= 0)
                    i = end+2
                }
                ch == '\'' || ch == '"' -> {
                    val end = source.indexOf(ch,i+1)
                    checkProgram(end > i)
                    val literal = source.substring(i+1,end)
                    checkProgram(literal.none { it == '\\' || it == '"' || it.code < 32 || it == '\u2028' || it == '\u2029' })
                    tokens += "\"$literal\""
                    i = end+1
                }
                ch.isLetter() || ch == '_' -> {
                    val start = i++
                    while (i < source.length && (source[i].isLetterOrDigit() || source[i]=='_')) i++
                    tokens += source.substring(start,i)
                }
                source.startsWith("=>",i) -> { tokens += "=>"; i+=2 }
                ch in "().,{};=+" -> { tokens += ch.toString(); i++ }
                else -> unsupported()
            }
            checkProgram(tokens.size <= 4000)
        }
    }

    fun parse(): BrowserReadScript {
        lex()
        when {
            take("async") -> {
                expect("function"); val function=name(); expect("("); expect(")"); expect("{")
                asyncBody(); expect("}"); take(";"); expect(function); expect("("); expect(")")
            }
            take("(") -> {
                expect("async"); expect("("); expect(")"); expect("=>"); expect("{"); asyncBody()
                expect("}"); expect(")"); expect("("); expect(")")
            }
            take("fetch") -> {
                readUrl()
                expect("."); expect("then"); expect("(")
                val response=arrow(); expect(response); readFormat(); expect(")")
                expect("."); expect("then"); expect("("); payload=arrow()
                if (take("{")) { assignments(); expect("}") } else assign()
                expect(")")
            }
            else -> assignments()
        }
        take(";")
        checkProgram(index==tokens.size && assignmentsSeen > 0)
        return BrowserReadScript(tokens.joinToString(" "),resource)
    }

    private fun asyncBody() {
        expect("const"); val response=name(); expect("="); expect("await"); expect("fetch"); readUrl(); take(";")
        expect("const"); payload=name(); checkProgram(payload!=response)
        expect("="); expect("await"); expect(response); readFormat(); take(";"); assignments()
    }

    private fun arrow():String {
        val wrapped=take("(")
        val arg=name()
        if (wrapped) expect(")")
        expect("=>")
        return arg
    }

    private fun readFormat() {
        expect("."); if (!take("json")) expect("text"); expect("("); expect(")")
    }

    private fun readUrl() {
        expect("("); resource=string(); expect(")")
        checkProgram(resource!!.length in 1..2048)
    }

    private fun assignments() {
        while (index < tokens.size && tokens[index]!="}") {
            if (take("const")) {
                val alias=name()
                checkProgram(alias!=payload && elements.add(alias))
                expect("="); expect("document"); expect("."); element()
            } else assign()
            if (!take(";")) break
        }
    }

    private fun element() {
        val byId=take("getElementById")
        if (!byId) expect("querySelector")
        expect("("); val selector=string(); expect(")")
        checkProgram((if(byId) idSelector else simpleSelector).matches(selector))
    }

    private fun textField() { if (!take("textContent")) expect("innerText") }

    private fun assign() {
        checkProgram(++assignmentsSeen <= 16)
        if (take("document")) {
            expect(".")
            if (!take("title")) { element(); expect("."); textField() }
        } else {
            checkProgram(name() in elements); expect("."); textField()
        }
        expect("="); value()
        var parts=1
        while(take("+")) {
            checkProgram(++parts <= 8)
            value()
        }
    }

    private fun value() {
        if(tokens.getOrNull(index)?.startsWith('"')==true) { string(); return }
        checkProgram(name()==payload)
        while(take(".")) name()
    }

    companion object {
        private val identifier=Regex("[A-Za-z_][A-Za-z0-9_]{0,79}")
        private val idSelector=Regex("[A-Za-z_][A-Za-z0-9_-]{0,79}")
        private val simpleSelector=Regex("[.#]?[A-Za-z_][A-Za-z0-9_-]{0,79}")
        private val reserved=setOf("document","window","globalThis","fetch","eval","Function","constructor",
            "prototype","__proto__","arguments","this","new","class","async","const","function","await","then")
    }
}
