package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode

/**
 * Formats hexpat source using the same token-spacing rules and indentation
 * model as the IntelliJ plugin: existing line breaks are preserved (blank
 * lines capped at one), block bodies are placed on their own indented lines,
 * continuation lists are indented, and punctuation/operator spacing is
 * normalised.
 */
object Formatter {
    internal val BLOCK_CONTAINERS = setOf("block", "match_body", "enum_body")
    internal val CONTINUATION_CONTAINERS = setOf(
        "parameter_list",
        "argument_list",
        "template_parameter_list",
        "template_argument_list",
    )

    data class SpacingRule(val spaces: Int, val minLineFeeds: Int = 0)

    private val NO_SPACE_BEFORE = setOf(
        ";", ",", ")", "]", "}", ".", "::",
    )
    private val NO_SPACE_AFTER = setOf(
        "(", "[", ".", "::",
    )
    private val CONTROL_PAREN_KEYWORDS = setOf(
        "if", "while", "for", "match", "try", "catch", "sizeof", "addressof",
    )
    private val BINARY_OPERATORS = setOf(
        "=", "+", "-", "*", "/", "%", "&", "|", "^", "~", "!",
        "==", "!=", "<=", ">=", "&&", "||", "^^",
        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=",
        "?", "@",
    )

    /** Pure spacing rule between two adjacent tokens under [parentType]. */
    fun rule(parentType: String?, left: String, right: String): SpacingRule {
        if (left.isEmpty() || right.isEmpty()) return SpacingRule(0)
        val parentIsBlock = parentType in BLOCK_CONTAINERS
        if (parentIsBlock && left == "{" && right == "}") return SpacingRule(0, 0)
        if (parentIsBlock && (left == "{" || left == ";" || left == "}")) return SpacingRule(0, 1)
        if (parentIsBlock && parentType == "enum_body" && left == ",") return SpacingRule(0, 1)
        if (parentIsBlock && right == "}") return SpacingRule(0, 1)

        if (parentType?.contains("unary_expression") == true) return SpacingRule(0)
        if (parentType == "pointer_declarator" && left == "*") return SpacingRule(0)
        if ((left == "<" && right == "<") || (left == ">" && right == ">")) return SpacingRule(0)
        val binary = parentType?.contains("binary_expression") == true
        if (binary && (left == "<" || left == ">" || right == "<" || right == ">" || left == "<=" || left == ">=" || right == "<=" || right == ">=")) {
            return SpacingRule(1)
        }
        if (right == "<" || right == ">") return SpacingRule(0)
        if (left == "<") return SpacingRule(0)
        if (right == "[[") return SpacingRule(1)
        if (left == "..." || right == "...") return SpacingRule(1)
        if (right == ":") return SpacingRule(if (parentType == "match_case") 0 else 1)
        if (right in NO_SPACE_BEFORE) return SpacingRule(0)
        if (left in NO_SPACE_AFTER) return SpacingRule(0)
        if (left == "," || left == ":") return SpacingRule(1)
        if (left == "{" || right == "{") return SpacingRule(1)
        if (left == ">" && (right == "{" || isWordChar(right.firstOrNull()))) return SpacingRule(1)
        if (right == "(") {
            return SpacingRule(if (left in CONTROL_PAREN_KEYWORDS) 1 else 0)
        }
        if (left in BINARY_OPERATORS || right in BINARY_OPERATORS) return SpacingRule(1)
        if (left == ";" || left == "}") return SpacingRule(1)
        if (isWordChar(left.lastOrNull()) && isWordChar(right.firstOrNull())) return SpacingRule(1)
        if (left == ")" && isWordChar(right.firstOrNull())) return SpacingRule(1)
        return SpacingRule(0)
    }

    fun format(file: HexpatFile, tabSize: Int, insertSpaces: Boolean): String {
        val source = file.source
        val text = source.text
        val leaves = file.root.leaves().filter { it.endByte > it.startByte }.toList()
        if (leaves.isEmpty()) return text

        val indentSize = if (tabSize in 1..16) tabSize else 4
        val indentUnit = if (insertSpaces) " ".repeat(indentSize) else "\t"
        val lineSeparator = if (text.contains("\r\n")) "\r\n" else "\n"

        val output = StringBuilder(text.length + 64)
        var lineStart = true

        // Leading gap (whitespace before the first token).
        val first = leaves.first()
        val leading = source.sliceBytes(0, first.startByte)
        val leadingNewlines = minOf(countLineBreaks(leading), 2)
        if (leadingNewlines > 0) output.append(lineSeparator.repeat(leadingNewlines))

        for (index in leaves.indices) {
            val leaf = leaves[index]
            if (lineStart) {
                val levels = indentLevels(leaf)
                if (levels > 0) output.append(indentUnit.repeat(levels))
            }
            val leafText = source.sliceBytes(leaf.startByte, leaf.endByte)
            output.append(leafText)
            lineStart = false
            if (leafText.endsWith("\n")) lineStart = true

            if (index == leaves.lastIndex) break
            val next = leaves[index + 1]
            val leftText = leafText
            val rightText = source.sliceBytes(next.startByte, next.endByte)
            val gap = source.sliceBytes(leaf.endByte, next.startByte)
            val gapNewlines = countLineBreaks(gap)
            val rule = spacingFor(leaf, next, leftText, rightText, gap)
            val newlines = when {
                gapNewlines > 0 -> maxOf(minOf(gapNewlines, 2), rule.minLineFeeds)
                rule.minLineFeeds > 0 -> rule.minLineFeeds
                else -> 0
            }
            if (newlines > 0) {
                output.append(lineSeparator.repeat(newlines))
                lineStart = true
            } else if (rule.spaces > 0) {
                output.append(" ".repeat(rule.spaces))
            }
        }

        // Trailing gap: keep at most one trailing blank line, drop spaces.
        val last = leaves.last()
        val trailing = source.sliceBytes(last.endByte, source.byteLength)
        val trailingNewlines = minOf(countLineBreaks(trailing), 2)
        if (trailingNewlines > 0) output.append(lineSeparator.repeat(trailingNewlines))

        return output.toString()
    }

    private fun spacingFor(
        leftNode: SyntaxNode,
        rightNode: SyntaxNode,
        leftText: String,
        rightText: String,
        gap: String,
    ): SpacingRule {
        val leftComment = isCommentLeaf(leftNode)
        val rightComment = isCommentLeaf(rightNode)
        if (leftComment || rightComment) {
            if (leftComment && rightComment) return SpacingRule(1)
            if (rightComment) {
                return SpacingRule(if (leftText == "(" || leftText == "[" || leftText == "{") 0 else 1)
            }
            return SpacingRule(
                if (rightText == ")" || rightText == "]" || rightText == "}" ||
                    rightText == "," || rightText == ";"
                ) 0 else 1
            )
        }
        if (leftNode.type.startsWith("preproc_") || rightNode.type.startsWith("preproc_")) {
            return SpacingRule(0)
        }
        val parentType = commonAncestorType(leftNode, rightNode)
        return rule(parentType, leftText, rightText)
    }

    private fun isCommentLeaf(node: SyntaxNode): Boolean =
        node.type == "comment" || node.firstLeafOrSelf().type == "comment"

    private fun SyntaxNode.firstLeafOrSelf(): SyntaxNode {
        var current = this
        while (current.children.isNotEmpty()) current = current.children.first()
        return current
    }

    private fun commonAncestorType(left: SyntaxNode, right: SyntaxNode): String? {
        val chain = ArrayList<SyntaxNode>()
        var current: SyntaxNode? = left
        while (current != null) {
            chain.add(current)
            current = current.parent
        }
        var other: SyntaxNode? = right
        while (other != null) {
            if (chain.any { it === other }) return other.type
            other = other.parent
        }
        return null
    }

    private fun indentLevels(leaf: SyntaxNode): Int {
        var levels = 0
        var node: SyntaxNode? = leaf.parent
        while (node != null) {
            val type = node.type
            if (type in BLOCK_CONTAINERS || type in CONTINUATION_CONTAINERS) {
                val boundary = node.firstLeaf() === leaf || node.lastLeaf() === leaf
                if (!boundary) levels++
            } else if (type == "if_statement" || type == "while_statement" || type == "for_statement") {
                val bodies = node.children.filter {
                    it.fieldName == "consequence" || it.fieldName == "alternative" || it.fieldName == "body"
                }
                if (bodies.any { it.type != "block" && containsNode(it, leaf) }) levels++
            } else if (type == "match_case") {
                val body = node.childByFieldName("body")
                if (body != null && body.type != "block" && containsNode(body, leaf)) levels++
            }
            node = node.parent
        }
        return levels
    }

    private fun containsNode(ancestor: SyntaxNode, node: SyntaxNode): Boolean {
        var current: SyntaxNode? = node
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent
        }
        return false
    }

    private fun countLineBreaks(text: String): Int {
        if (text.isEmpty()) return 0
        var count = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r') {
                count++
                if (i + 1 < text.length && text[i + 1] == '\n') i++
            } else if (c == '\n') {
                count++
            }
            i++
        }
        return count
    }

    private fun isWordChar(ch: Char?): Boolean =
        ch != null && (ch.isLetterOrDigit() || ch == '_' || ch == '"' || ch == '\'')
}
