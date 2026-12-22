package cn.enaium.hexpat.lsp.syntax

import cn.enaium.hexpat.lsp.analysis.FileAnalysis

/** A syntax error or missing-token issue reported by tree-sitter. */
data class SyntaxIssue(
    val startByte: Int,
    val endByte: Int,
    val message: String,
    val missing: Boolean,
    val type: String,
)

/**
 * Parsed hexpat document. The tree retains `program` as its root and includes
 * anonymous tokens; line/byte mapping lives in [source].
 */
class HexpatFile internal constructor(
    val source: SourceText,
    val root: SyntaxNode,
    val syntaxIssues: List<SyntaxIssue>,
) {
    /** Lexical and semantic index. Built lazily and cached for this snapshot. */
    val analysis: FileAnalysis by lazy(LazyThreadSafetyMode.NONE) { FileAnalysis.build(this) }

    /** Deepest syntax node containing the UTF-16 [charOffset]. */
    fun nodeAtChar(charOffset: Int): SyntaxNode {
        val byte = source.byteOffsetOfChar(charOffset)
        var node = root.deepestNodeAt(byte)
        if (node === root && byte > 0) node = root.deepestNodeAt(byte - 1)
        return node
    }

    fun nodeAtByte(byteOffset: Int): SyntaxNode = root.deepestNodeAt(byteOffset)

    /**
     * Finds an identifier covering [charOffset]. When the offset falls exactly
     * at the end of an identifier (for example right before `(`), the
     * identifier is still returned.
     */
    fun identifierAt(charOffset: Int): SyntaxNode? {
        val byte = source.byteOffsetOfChar(charOffset)
        val node = nodeAtChar(charOffset)
        if (node.type == "identifier") return node
        var current: SyntaxNode? = node
        while (current != null) {
            val candidate = current.children.firstOrNull {
                it.type == "identifier" && it.startByte <= byte && byte <= it.endByte
            }
            if (candidate != null) return candidate
            current = current.parent
        }
        return null
    }

    /** Identifier immediately before [charOffset] (skipping nothing), if any. */
    fun identifierEndingAt(charOffset: Int): SyntaxNode? {
        val byte = source.byteOffsetOfChar(charOffset)
        if (byte <= 0) return null
        return identifierAt(charOffset - 1)?.takeIf { it.endByte == byte || byte in (it.startByte + 1)..it.endByte }
    }

    fun textOf(node: SyntaxNode): String = source.sliceBytes(node.startByte, node.endByte)
}
