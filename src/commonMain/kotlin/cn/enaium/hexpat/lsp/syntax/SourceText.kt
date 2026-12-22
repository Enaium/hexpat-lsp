package cn.enaium.hexpat.lsp.syntax

import cn.enaium.lsp.model.Position
import cn.enaium.lsp.model.Range

/**
 * An immutable text document snapshot with fast conversion between UTF-8 byte
 * offsets, UTF-16 character offsets and LSP line/character positions.
 *
 * Tree-sitter reports byte offsets; the LSP defaults to UTF-16 code units.
 */
class SourceText(
    val text: String,
    val uri: String,
    val path: String,
    val version: Int? = null,
) {
    val ascii: Boolean
    val byteLength: Int
    private val lineStarts: IntArray
    private val byteToChar: IntArray?
    private val charToByte: IntArray?

    init {
        var isAscii = true
        for (i in 0 until text.length) {
            if (text[i].code > 127) {
                isAscii = false
                break
            }
        }
        ascii = isAscii

        val starts = ArrayList<Int>()
        starts.add(0)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r') {
                if (i + 1 < text.length && text[i + 1] == '\n') i++
                starts.add(i + 1)
            } else if (c == '\n') {
                starts.add(i + 1)
            }
            i++
        }
        lineStarts = starts.toIntArray()

        if (isAscii) {
            byteLength = text.length
            byteToChar = null
            charToByte = null
        } else {
            val b2c = IntArray(text.length * 4 + 1)
            val c2b = IntArray(text.length + 1)
            var charIndex = 0
            var byteIndex = 0
            while (charIndex < text.length) {
                val first = text[charIndex]
                val firstCode = first.code
                var codePoint: Int
                var chars = 1
                if (firstCode in 0xD800..0xDBFF && charIndex + 1 < text.length) {
                    val secondCode = text[charIndex + 1].code
                    if (secondCode in 0xDC00..0xDFFF) {
                        codePoint = 0x10000 + ((firstCode - 0xD800) shl 10) + (secondCode - 0xDC00)
                        chars = 2
                    } else {
                        codePoint = 0xFFFD
                    }
                } else if (firstCode in 0xD800..0xDFFF) {
                    codePoint = 0xFFFD
                } else {
                    codePoint = firstCode
                }
                val bytes = when {
                    codePoint < 0x80 -> 1
                    codePoint < 0x800 -> 2
                    codePoint < 0x10000 -> 3
                    else -> 4
                }
                for (b in 0 until bytes) {
                    b2c[byteIndex + b] = charIndex
                }
                for (c in 0 until chars) {
                    c2b[charIndex + c] = byteIndex
                }
                byteIndex += bytes
                charIndex += chars
            }
            b2c[byteIndex] = text.length
            c2b[text.length] = byteIndex
            byteLength = byteIndex
            byteToChar = b2c
            charToByte = c2b
        }
    }

    val lineCount: Int get() = lineStarts.size

    fun lineStartOffset(line: Int): Int {
        val clamped = line.coerceIn(0, lineStarts.size - 1)
        return lineStarts[clamped]
    }

    /** UTF-16 offset of the end of [line], excluding its line terminator. */
    fun lineEndOffset(line: Int): Int {
        if (line < 0) return 0
        if (line >= lineStarts.size) return text.length
        var end = if (line + 1 < lineStarts.size) lineStarts[line + 1] else text.length
        while (end > lineStarts[line] && (text[end - 1] == '\n' || text[end - 1] == '\r')) end--
        return end
    }

    fun charOffsetOfByte(byteOffset: Int): Int {
        val clamped = byteOffset.coerceIn(0, byteLength)
        val map = byteToChar ?: return clamped.coerceAtMost(text.length)
        return map[clamped]
    }

    fun byteOffsetOfChar(charOffset: Int): Int {
        val clamped = charOffset.coerceIn(0, text.length)
        val map = charToByte ?: return clamped
        return map[clamped]
    }

    fun sliceBytes(startByte: Int, endByte: Int): String {
        val start = charOffsetOfByte(startByte)
        val end = charOffsetOfByte(endByte)
        if (end <= start) return ""
        return text.substring(start, end)
    }

    fun sliceChars(startChar: Int, endChar: Int): String {
        val start = startChar.coerceIn(0, text.length)
        val end = endChar.coerceIn(start, text.length)
        return text.substring(start, end)
    }

    fun offsetToPosition(charOffset: Int): Position {
        val offset = charOffset.coerceIn(0, text.length)
        var lo = 0
        var hi = lineStarts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (lineStarts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return Position(line = lo, character = offset - lineStarts[lo])
    }

    fun positionToOffset(position: Position): Int {
        if (position.line < 0) return 0
        if (position.line >= lineStarts.size) return text.length
        val start = lineStarts[position.line]
        val end = lineEndOffset(position.line)
        return (start + position.character.coerceAtLeast(0)).coerceIn(start, end)
    }

    fun positionAtByte(byteOffset: Int): Position = offsetToPosition(charOffsetOfByte(byteOffset))

    fun byteOffsetOfPosition(position: Position): Int = byteOffsetOfChar(positionToOffset(position))

    fun byteRange(startByte: Int, endByte: Int): Range =
        Range(positionAtByte(startByte), positionAtByte(endByte))

    fun charRange(startChar: Int, endChar: Int): Range =
        Range(offsetToPosition(startChar), offsetToPosition(endChar))

    fun lineOfByte(byteOffset: Int): Int = positionAtByte(byteOffset).line
}
