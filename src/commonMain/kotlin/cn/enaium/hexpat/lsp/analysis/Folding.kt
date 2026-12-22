package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.FoldingRange
import cn.enaium.lsp.model.FoldingRangeKind
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.LexicalScanner

/** Computes folding ranges for blocks, match/enum bodies, attributes and block comments. */
object FoldingRanges {
    private val BLOCK_CONTAINERS = setOf("block", "match_body", "enum_body")

    fun compute(file: HexpatFile): List<FoldingRange> {
        val descriptors = ArrayList<FoldingRange>()
        val source = file.source
        for (node in file.root.namedDescendants(true)) {
            if (node.startByte == node.endByte) continue
            val foldable = when (node.type) {
                in BLOCK_CONTAINERS, "attribute" -> spansMultipleLines(file, node.startByte, node.endByte)
                else -> false
            }
            if (!foldable) continue
            val startLine = source.positionAtByte(node.startByte).line
            val endLine = source.positionAtByte(node.endByte).line
            if (startLine < endLine) {
                descriptors.add(FoldingRange(startLine = startLine, endLine = endLine))
            }
        }
        addCommentFolds(file, descriptors)
        return descriptors.sortedWith(compareBy<FoldingRange> { it.startLine }.thenBy { it.endLine })
    }

    private fun spansMultipleLines(file: HexpatFile, startByte: Int, endByte: Int): Boolean {
        val slice = file.source.sliceBytes(startByte, endByte)
        return slice.indexOf('\n') >= 0 || slice.indexOf('\r') >= 0
    }

    private fun addCommentFolds(file: HexpatFile, descriptors: MutableList<FoldingRange>) {
        val text = file.source.text
        var index = 0
        while (index < text.length) {
            val c = text[index]
            if (c == '\'') {
                if (LexicalScanner.isDigitSeparator(text, index)) {
                    index++
                    continue
                }
                if (index + 2 < text.length && text[index + 1] == '\'' && text[index + 2] == '\'') {
                    index += 3
                    continue
                }
            }
            if (c == '"' || c == '\'') {
                val quote = c
                index++
                while (index < text.length) {
                    val current = text[index]
                    if (current == '\\') {
                        index += 2
                        continue
                    }
                    if (current == quote || current == '\n') {
                        index++
                        break
                    }
                    index++
                }
                continue
            }
            if (c == '/' && index + 1 < text.length && text[index + 1] == '/' &&
                !LexicalScanner.isInsideAngleIncludePath(text, index)
            ) {
                index += 2
                while (index < text.length && text[index] != '\n') index++
                continue
            }
            if (c == '/' && index + 1 < text.length && text[index + 1] == '*') {
                val start = index
                index += 2
                while (index + 1 < text.length && !(text[index] == '*' && text[index + 1] == '/')) index++
                if (index + 1 < text.length) index += 2 else index = text.length
                val end = index
                val slice = text.substring(start, end)
                if (slice.contains('\n') || slice.contains('\r')) {
                    val startLine = file.source.offsetToPosition(start).line
                    val endLine = file.source.offsetToPosition(end).line
                    if (startLine < endLine) {
                        descriptors.add(
                            FoldingRange(
                                startLine = startLine,
                                endLine = endLine,
                                kind = FoldingRangeKind.Comment,
                            )
                        )
                    }
                }
                continue
            }
            index++
        }
    }
}
