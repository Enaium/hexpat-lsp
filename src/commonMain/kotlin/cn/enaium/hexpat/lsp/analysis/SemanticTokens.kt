package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.Range
import cn.enaium.lsp.model.SemanticTokens
import cn.enaium.lsp.model.SemanticTokensLegend
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode
import cn.enaium.hexpat.lsp.workspace.Workspace

data class SemanticToken(
    val startChar: Int,
    val endChar: Int,
    val type: Int,
    val modifiers: Int,
)

/**
 * Produces LSP semantic tokens: identifiers classified semantically (declarations,
 * references, members, macros, attributes), plus built-in types, keywords,
 * comments, strings and numbers as fallback syntax coloring.
 */
class SemanticTokens(private val workspace: Workspace) {
    private val resolver get() = workspace.resolver

    fun legend(): SemanticTokensLegend = SemanticTokensLegend(
        tokenTypes = TOKEN_TYPE_NAMES,
        tokenModifiers = TOKEN_MODIFIER_NAMES,
    )

    fun rawTokens(file: HexpatFile): List<SemanticToken> {
        val tokens = ArrayList<SemanticToken>()
        val source = file.source
        for (leaf in file.root.leaves()) {
            val startChar = source.charOffsetOfByte(leaf.startByte)
            val endChar = source.charOffsetOfByte(leaf.endByte)
            if (endChar <= startChar) continue
            when (leaf.type) {
                "comment" -> addCommentTokens(file, leaf, startChar, tokens)
                "string", "char_literal" -> tokens.add(SemanticToken(startChar, endChar, STRING, 0))
                "number", "float_constant" -> tokens.add(SemanticToken(startChar, endChar, NUMBER, 0))
                "builtin_type" -> tokens.add(SemanticToken(startChar, endChar, TYPE, DEFAULT_LIBRARY))
                "identifier" -> {
                    val classification = classifyIdentifier(file, leaf) ?: continue
                    tokens.add(SemanticToken(startChar, endChar, classification.first, classification.second))
                }
                else -> {
                    val classification = classifyNonIdentifier(leaf) ?: continue
                    tokens.add(SemanticToken(startChar, endChar, classification.first, classification.second))
                }
            }
        }
        return tokens
    }

    fun full(file: HexpatFile): SemanticTokens =
        SemanticTokens(resultId = null, data = encode(file, rawTokens(file)))

    fun range(file: HexpatFile, range: Range): SemanticTokens {
        val start = file.source.positionToOffset(range.start)
        val end = file.source.positionToOffset(range.end)
        val selected = rawTokens(file).filter { it.startChar < end && it.endChar > start }
        return SemanticTokens(resultId = null, data = encode(file, selected))
    }

    private fun addCommentTokens(file: HexpatFile, leaf: SyntaxNode, startChar: Int, out: MutableList<SemanticToken>) {
        val text = file.textOf(leaf)
        var offset = 0
        while (offset <= text.length) {
            val newline = text.indexOf('\n', offset)
            var lineEnd = if (newline < 0) text.length else newline
            if (lineEnd > offset && text[lineEnd - 1] == '\r') lineEnd--
            if (lineEnd > offset) {
                out.add(SemanticToken(startChar + offset, startChar + lineEnd, COMMENT, 0))
            }
            if (newline < 0) break
            offset = newline + 1
        }
    }

    private fun classifyNonIdentifier(leaf: SyntaxNode): Pair<Int, Int>? {
        val type = leaf.type
        if (type in BUILTIN_TYPE_NAMES) return TYPE to DEFAULT_LIBRARY
        return when (type) {
            "nan", "inf" -> NUMBER to 0
            "preproc_define", "preproc_undef" -> MACRO to 0
            "preproc_include", "preproc_ifdef", "preproc_ifndef", "preproc_endif", "preproc_error", "preproc_pragma" ->
                KEYWORD to 0

            in KEYWORD_LEAF_TYPES -> KEYWORD to 0
            else -> if (type in KEYWORD_WORDS) KEYWORD to 0 else null
        }
    }

    private fun classifyIdentifier(file: HexpatFile, identifier: SyntaxNode): Pair<Int, Int>? {
        if (resolver.isDeclarationName(identifier)) {
            val owner = resolver.declarationOwnerNode(identifier) ?: return null
            return when (owner.type) {
                "function_declaration" -> FUNCTION to DECLARATION
                "struct_declaration", "union_declaration", "bitfield_declaration" -> STRUCT to DECLARATION
                "using_declaration" -> TYPE to DECLARATION
                "enum_declaration" -> ENUM to DECLARATION
                "namespace_declaration" -> NAMESPACE to DECLARATION
                "enum_entry" -> ENUM_MEMBER to (DECLARATION or READONLY)
                "parameter" -> PARAMETER to DECLARATION
                "template_parameter" -> TYPE_PARAMETER to DECLARATION
                "variable_declarator", "pointer_declarator" -> {
                    val decl = file.analysis.declarationOf(owner)
                    val base = if (decl != null && isFieldDeclaration(decl)) PROPERTY else VARIABLE
                    var modifiers = DECLARATION
                    if (decl != null && isGlobalDeclaration(decl)) modifiers = modifiers or STATIC
                    base to modifiers
                }
                "bitfield_field" -> PROPERTY to DECLARATION
                "macro_statement" -> MACRO to 0
                "attribute_item" -> DECORATOR to 0
                "import_declaration" -> NAMESPACE to 0
                else -> null
            }
        }
        return when (val resolved = resolver.resolve(identifier, file)) {
            is Resolved.Macro -> MACRO to 0
            is Resolved.FileTarget -> NAMESPACE to 0
            is Resolved.Symbol -> classifyResolvedDeclaration(resolved.decl)
            null -> syntacticUsage(identifier)
        }
    }

    private fun classifyResolvedDeclaration(decl: Decl): Pair<Int, Int>? {
        val base = when (decl.type) {
            "function_declaration" -> FUNCTION
            "struct_declaration", "union_declaration", "bitfield_declaration" -> STRUCT
            "enum_declaration" -> ENUM
            "using_declaration" -> TYPE
            "namespace_declaration" -> NAMESPACE
            "enum_entry" -> ENUM_MEMBER
            "parameter" -> PARAMETER
            "template_parameter" -> TYPE_PARAMETER
            "variable_declarator", "pointer_declarator" ->
                if (isFieldDeclaration(decl)) PROPERTY else VARIABLE

            "bitfield_field" -> PROPERTY
            else -> return null
        }
        var modifiers = 0
        if (decl.type == "enum_entry") modifiers = modifiers or READONLY
        if ((decl.type == "variable_declarator" || decl.type == "pointer_declarator") && isGlobalDeclaration(decl)) {
            modifiers = modifiers or STATIC
        }
        return base to modifiers
    }

    private fun syntacticUsage(identifier: SyntaxNode): Pair<Int, Int>? {
        val parent = identifier.parent ?: return null
        val parentType = parent.type
        val effectiveParent = if (parentType == "qualified_identifier") parent.parent else parent
        return when (effectiveParent?.type) {
            "type" -> TYPE to 0
            "call_expression" -> FUNCTION to 0
            "member_expression" -> {
                val property = effectiveParent.childByFieldName("property")
                val isProperty = if (property != null) {
                    property === identifier
                } else {
                    effectiveParent.children.lastOrNull { it.type == "identifier" } === identifier
                }
                if (isProperty) PROPERTY to 0 else null
            }
            "macro_statement" -> MACRO to 0
            "attribute_item" -> DECORATOR to 0
            else -> null
        }
    }

    fun encode(file: HexpatFile, tokens: List<SemanticToken>): List<Int> {
        if (tokens.isEmpty()) return emptyList()
        val source = file.source
        val sorted = tokens.sortedWith(compareBy<SemanticToken> { it.startChar }.thenBy { it.endChar })
        val data = ArrayList<Int>(sorted.size * 5)
        var previousLine = 0
        var previousChar = 0
        for (token in sorted) {
            if (token.endChar <= token.startChar) continue
            val start = source.offsetToPosition(token.startChar)
            val end = source.offsetToPosition(token.endChar)
            if (start.line != end.line) continue
            val deltaLine = start.line - previousLine
            val deltaChar = if (deltaLine == 0) start.character - previousChar else start.character
            if (deltaLine < 0 || (deltaLine == 0 && deltaChar < 0)) continue
            val length = end.character - start.character
            if (length <= 0) continue
            data.add(deltaLine)
            data.add(deltaChar)
            data.add(length)
            data.add(token.type)
            data.add(token.modifiers)
            previousLine = start.line
            previousChar = start.character
        }
        return data
    }

    companion object {
        const val NAMESPACE = 0
        const val TYPE = 1
        const val ENUM = 2
        const val ENUM_MEMBER = 3
        const val STRUCT = 4
        const val TYPE_PARAMETER = 5
        const val PARAMETER = 6
        const val VARIABLE = 7
        const val PROPERTY = 8
        const val FUNCTION = 9
        const val MACRO = 10
        const val DECORATOR = 11
        const val KEYWORD = 12
        const val COMMENT = 13
        const val STRING = 14
        const val NUMBER = 15

        val TOKEN_TYPE_NAMES: List<String> = listOf(
            "namespace", "type", "enum", "enumMember", "struct", "typeParameter",
            "parameter", "variable", "property", "function", "macro", "decorator",
            "keyword", "comment", "string", "number",
        )

        const val DECLARATION = 1 shl 0
        const val DEFINITION = 1 shl 1
        const val READONLY = 1 shl 2
        const val STATIC = 1 shl 3
        const val DEFAULT_LIBRARY = 1 shl 4
        const val DEPRECATED = 1 shl 5

        val TOKEN_MODIFIER_NAMES: List<String> = listOf(
            "declaration", "definition", "readonly", "static", "defaultLibrary", "deprecated",
        )

        private val KEYWORD_LEAF_TYPES: Set<String> = setOf(
            "this", "parent", "dollar", "null", "_", "boolean_literal", "true", "false",
        )

        private val KEYWORD_WORDS: Set<String> = setOf(
            "if", "else", "while", "for", "match", "try", "catch", "break", "continue", "return",
            "struct", "union", "enum", "bitfield", "fn", "using", "namespace",
            "import", "from", "as",
            "ref", "const", "in", "out", "le", "be", "unsigned", "signed", "padding",
            "addressof", "sizeof", "typenameof",
        ) + BUILTIN_TYPE_NAMES
    }
}
