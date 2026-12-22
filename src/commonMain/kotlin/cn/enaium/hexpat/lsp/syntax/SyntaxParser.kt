package cn.enaium.hexpat.lsp.syntax

import cn.enaium.hexpat.lsp.platform.stderrWrite
import cn.enaium.treesitter.languages.hexpat.TreeSitterHexpat
import io.github.treesitter.ktreesitter.Language
import io.github.treesitter.ktreesitter.Node
import io.github.treesitter.ktreesitter.Parser

/**
 * Wraps the native tree-sitter hexpat parser and snapshots each parse into a
 * pure-Kotlin [SyntaxNode] tree (named and anonymous nodes).
 *
 * Parser and trees are not thread-safe; the language server uses one instance
 * from its single request-processing thread.
 */
class SyntaxParser {
    private val parser: Parser

    init {
        val language = Language(TreeSitterHexpat.language())
        parser = Parser(language)
    }

    fun parse(source: SourceText): HexpatFile {
        return try {
            val tree = parser.parse(source.text)
            val issues = ArrayList<SyntaxIssue>()
            val root = convert(tree.rootNode, null, false, issues, MAX_SYNTAX_ISSUES)
            HexpatFile(source, root, issues)
        } catch (t: Throwable) {
            stderrWrite("hexpat-lsp: parse failed: ${t.message}\n")
            val issue = SyntaxIssue(0, 0, "Parser failure: ${t.message ?: t::class.simpleName}", false, "ERROR")
            val root = SyntaxNode("program", 0, source.byteLength, true, false, false, null, emptyList())
            HexpatFile(source, root, listOf(issue))
        }
    }

    private fun convert(
        node: Node,
        fieldName: String?,
        insideError: Boolean,
        issues: MutableList<SyntaxIssue>,
        maxIssues: Int,
    ): SyntaxNode {
        val isError = node.isError
        val isMissing = node.isMissing
        if (!insideError && issues.size < maxIssues) {
            if (isError) {
                issues.add(
                    SyntaxIssue(
                        startByte = node.startByte.toInt(),
                        endByte = node.endByte.toInt(),
                        message = "Syntax error",
                        missing = false,
                        type = node.type,
                    )
                )
            } else if (isMissing) {
                issues.add(
                    SyntaxIssue(
                        startByte = node.startByte.toInt(),
                        endByte = node.endByte.toInt(),
                        message = "Missing '${node.type}'",
                        missing = true,
                        type = node.type,
                    )
                )
            }
        }
        val children = node.children
        val converted = ArrayList<SyntaxNode>(children.size)
        val childInsideError = insideError || isError
        var index = 0
        for (child in children) {
            val childField = node.fieldNameForChild(index.toUInt())
            val convertedChild = convert(child, childField, childInsideError, issues, maxIssues)
            converted.add(convertedChild)
            index++
        }
        val result = SyntaxNode(
            type = node.type,
            startByte = node.startByte.toInt(),
            endByte = node.endByte.toInt(),
            isNamed = node.isNamed,
            isError = isError,
            isMissing = isMissing,
            fieldName = fieldName,
            children = converted,
        )
        for (child in converted) child.parent = result
        return result
    }

    companion object {
        const val MAX_SYNTAX_ISSUES: Int = 100
    }
}
