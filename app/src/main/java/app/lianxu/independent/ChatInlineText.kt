package app.lianxu.independent

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration

private const val INLINE_KIND_BOLD = 1
private const val INLINE_KIND_STRIKE = 2

private const val ACTION_OPEN_BOLD = 1
private const val ACTION_CLOSE_BOLD = 2
private const val ACTION_OPEN_STRIKE = 3
private const val ACTION_CLOSE_STRIKE = 4

private class OpenInlineMarker(val kind: Int, val pos: Int)

internal fun formatChatInlineText(raw: String, baseColor: Color): AnnotatedString {
    if ("**" !in raw && "~~" !in raw) return AnnotatedString(raw)
    val actions = HashMap<Int, Int>()
    var lineStart = 0
    val len = raw.length
    while (lineStart < len) {
        val nl = raw.indexOf('\n', lineStart)
        val lineEnd = if (nl == -1) len else nl
        scanInlineLine(raw, lineStart, lineEnd, actions)
        lineStart = if (nl == -1) len else nl + 1
    }
    if (actions.isEmpty()) return AnnotatedString(raw)
    val boldStyle = SpanStyle(fontWeight = FontWeight.Bold)
    val strikeStyle = SpanStyle(textDecoration = TextDecoration.LineThrough, color = baseColor.copy(alpha = 0.62f))
    val builder = AnnotatedString.Builder(len)
    var i = 0
    var runStart = 0
    while (i < len) {
        val action = actions[i]
        if (action != null) {
            if (i > runStart) builder.append(raw, runStart, i)
            when (action) {
                ACTION_OPEN_BOLD -> builder.pushStyle(boldStyle)
                ACTION_OPEN_STRIKE -> builder.pushStyle(strikeStyle)
                ACTION_CLOSE_BOLD, ACTION_CLOSE_STRIKE -> builder.pop()
            }
            i += 2
            runStart = i
        } else {
            i++
        }
    }
    if (len > runStart) builder.append(raw, runStart, len)
    return builder.toAnnotatedString()
}

private fun scanInlineLine(raw: String, start: Int, end: Int, actions: MutableMap<Int, Int>) {
    if (end - start < 5) return
    val stack = ArrayList<OpenInlineMarker>(2)
    var i = start
    while (i + 1 < end) {
        val ch = raw[i]
        val kind = when {
            ch == '*' && raw[i + 1] == '*' -> INLINE_KIND_BOLD
            ch == '~' && raw[i + 1] == '~' -> INLINE_KIND_STRIKE
            else -> 0
        }
        if (kind == 0) {
            i++
            continue
        }
        val canOpen = i + 2 < end && !raw[i + 2].isWhitespace()
        val canClose = i > start && !raw[i - 1].isWhitespace()
        val matchIdx = if (canClose) stack.indexOfFirst { it.kind == kind } else -1
        if (matchIdx != -1) {
            val open = stack[matchIdx]
            if (i > open.pos + 2) {
                actions[open.pos] = if (kind == INLINE_KIND_BOLD) ACTION_OPEN_BOLD else ACTION_OPEN_STRIKE
                actions[i] = if (kind == INLINE_KIND_BOLD) ACTION_CLOSE_BOLD else ACTION_CLOSE_STRIKE
                while (stack.size > matchIdx) stack.removeAt(stack.lastIndex)
                i += 2
                continue
            }
        }
        if (canOpen) {
            val existing = stack.indexOfFirst { it.kind == kind }
            if (existing != -1) {
                stack[existing] = OpenInlineMarker(kind, i)
            } else {
                stack.add(OpenInlineMarker(kind, i))
            }
        }
        i += 2
    }
}

@Composable
internal fun ChatInlineBubbleText(text: String, modifier: Modifier, color: Color) {
    val formatted = remember(text, color) { formatChatInlineText(text, color) }
    Text(formatted, modifier, style = MaterialTheme.typography.bodyLarge, color = color)
}
