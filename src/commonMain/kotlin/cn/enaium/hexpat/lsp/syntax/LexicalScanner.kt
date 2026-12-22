package cn.enaium.hexpat.lsp.syntax

/** Lexical states relevant to comment/literal-aware editing helpers. */
enum class LexicalState {
    CODE,
    LINE_COMMENT,
    BLOCK_COMMENT,
    STRING,
    CHAR,
}

/**
 * Comment/string scanner shared by path completion, qualified completion and
 * completion suppression. Purely text based so it works on incomplete input.
 */
object LexicalScanner {
    /** True for a hexpat numeric digit separator such as `0x10'0000`. */
    fun isDigitSeparator(text: CharSequence, index: Int): Boolean {
        if (index <= 0 || index + 1 >= text.length) return false
        return text[index] == '\'' &&
            text[index - 1].isLetterOrDigit() &&
            text[index + 1].isLetterOrDigit()
    }

    /** True when [index] is inside an `#include <...>` path (e.g. a UNC path starting `//`). */
    fun isInsideAngleIncludePath(text: CharSequence, index: Int): Boolean {
        var lineStart = index
        while (lineStart > 0 && text[lineStart - 1] != '\n' && text[lineStart - 1] != '\r') lineStart--
        var i = lineStart
        while (i < index && (text[i] == ' ' || text[i] == '\t')) i++
        if (i >= index || text[i] != '#') return false
        i++
        while (i < index && (text[i] == ' ' || text[i] == '\t')) i++
        if (i + 7 > index || !matchesAt(text, i, "include")) return false
        i += 7
        if (i < index && (text[i].isLetterOrDigit() || text[i] == '_')) return false
        while (i < index && (text[i] == ' ' || text[i] == '\t')) i++
        if (i >= index || text[i] != '<') return false
        i++
        while (i < index) {
            if (text[i] == '>') return false
            i++
        }
        return true
    }

    private fun matchesAt(text: CharSequence, index: Int, value: String): Boolean {
        if (index + value.length > text.length) return false
        for (i in value.indices) if (text[index + i] != value[i]) return false
        return true
    }

    fun stateAt(text: CharSequence, offset: Int): LexicalState {
        val end = offset.coerceIn(0, text.length)
        var state = LexicalState.CODE
        var i = 0
        while (i < end) {
            val c = text[i]
            when (state) {
                LexicalState.CODE -> when {
                    c == '/' && i + 1 < end && text[i + 1] == '/' && !isInsideAngleIncludePath(text, i) -> {
                        state = LexicalState.LINE_COMMENT
                        i += 2
                    }
                    c == '/' && i + 1 < end && text[i + 1] == '*' -> {
                        state = LexicalState.BLOCK_COMMENT
                        i += 2
                    }
                    c == '"' -> {
                        state = LexicalState.STRING
                        i++
                    }
                    c == '\'' -> when {
                        isDigitSeparator(text, i) -> i++
                        i + 2 < end && text[i + 1] == '\'' && text[i + 2] == '\'' -> i += 3
                        else -> {
                            state = LexicalState.CHAR
                            i++
                        }
                    }
                    else -> i++
                }
                LexicalState.LINE_COMMENT -> {
                    if (c == '\n') state = LexicalState.CODE
                    i++
                }
                LexicalState.BLOCK_COMMENT -> {
                    if (c == '*' && i + 1 < end && text[i + 1] == '/') {
                        state = LexicalState.CODE
                        i += 2
                    } else {
                        i++
                    }
                }
                LexicalState.STRING -> when {
                    c == '\\' -> i += 2
                    c == '"' || c == '\n' -> {
                        state = LexicalState.CODE
                        i++
                    }
                    else -> i++
                }
                LexicalState.CHAR -> when {
                    c == '\\' -> i += 2
                    c == '\'' || c == '\n' -> {
                        state = LexicalState.CODE
                        i++
                    }
                    else -> i++
                }
            }
        }
        return state
    }

    fun isInComment(text: CharSequence, offset: Int): Boolean {
        val state = stateAt(text, offset)
        return state == LexicalState.LINE_COMMENT || state == LexicalState.BLOCK_COMMENT
    }
}
