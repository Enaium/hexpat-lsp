package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.CompletionItem
import cn.enaium.lsp.model.CompletionItemKind
import cn.enaium.lsp.model.CompletionItemLabelDetails
import cn.enaium.lsp.model.CompletionList
import cn.enaium.lsp.model.CompletionResult
import cn.enaium.lsp.model.Documentation
import cn.enaium.lsp.model.MarkupContent
import cn.enaium.lsp.model.MarkupKind
import cn.enaium.lsp.model.TextEdit
import cn.enaium.lsp.model.TextEditOrInsert
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.LexicalScanner
import cn.enaium.hexpat.lsp.syntax.LexicalState
import cn.enaium.hexpat.lsp.workspace.Workspace
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * Completion for hexpat: keywords, built-in types, declarations and macros in
 * the current and imported files, qualified members after `.`/`::`, and
 * include/import paths.
 */
class CompletionEngine(private val workspace: Workspace) {
    private val pathCompletion = PathCompletion(workspace)
    private val qualifiedCompletion = QualifiedCompletion(workspace)

    fun completion(file: HexpatFile, offsetChar: Int): CompletionResult {
        val text = file.source.text
        val offset = offsetChar.coerceIn(0, text.length)
        // Path contexts are checked first so quoted include/import paths and
        // UNC angle paths (whose `//` looks like a comment) still complete.
        val pathContext = pathCompletion.detect(text, offset)
        if (pathContext != null) {
            return result(pathItems(file, pathContext, offset))
        }
        if (LexicalScanner.stateAt(text, offset) != LexicalState.CODE) {
            return result(emptyList())
        }

        val qualifiedContext = qualifiedCompletion.detect(file, offset)
        if (qualifiedContext != null) {
            val prefix = qualifiedContext.prefix
            val items = ArrayList<CompletionItem>()
            val seen = HashSet<String>()
            for (segment in qualifiedContext.namespaceChildren) {
                if (prefix.isNotEmpty() && !segment.startsWith(prefix, ignoreCase = true)) continue
                if (seen.add(segment)) items.add(namespaceSegmentItem(segment))
            }
            val owner = qualifiedContext.owner
            if (owner != null) {
                for (member in workspace.resolver.membersOf(owner)) {
                    if (member.name in seen) continue
                    if (prefix.isNotEmpty() && !member.name.startsWith(prefix, ignoreCase = true)) continue
                    seen.add(member.name)
                    items.add(declarationItem(member))
                }
            }
            return result(items)
        }

        val items = ArrayList<CompletionItem>()
        for (keyword in KEYWORDS) {
            items.add(keywordItem(keyword))
        }
        val seen = HashSet<String>()
        for (declaration in file.analysis.declarations) {
            if (seen.add(declaration.name)) {
                items.add(declarationItem(declaration))
            }
        }
        for (macro in file.analysis.macros) {
            if (seen.add(macro.name)) {
                items.add(macroItem(macro))
            }
        }
        for (imported in workspace.importedFiles(file)) {
            for (declaration in imported.analysis.declarations) {
                if (!isVisibleExport(declaration)) continue
                if (seen.add(declaration.name)) {
                    items.add(declarationItem(declaration))
                }
            }
            for (macro in imported.analysis.macros) {
                if (seen.add(macro.name)) {
                    items.add(macroItem(macro))
                }
            }
        }
        return result(items)
    }

    fun resolve(item: CompletionItem): CompletionItem {
        val data = item.data as? JsonObject ?: return item
        val kind = (data["k"] as? JsonPrimitive)?.contentOrNull ?: return item
        val uri = (data["uri"] as? JsonPrimitive)?.contentOrNull ?: return item
        val file = workspace.parsedForUri(uri) ?: return item
        if (kind == "decl") {
            val start = (data["start"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: return item
            val type = (data["type"] as? JsonPrimitive)?.contentOrNull ?: return item
            val declaration = file.analysis.declarations.firstOrNull {
                it.node.startByte == start && it.type == type
            } ?: return item
            return item.copy(
                documentation = Documentation.Markup(
                    MarkupContent(MarkupKind.Markdown, DocComments.markdown(file, declaration))
                )
            )
        }
        if (kind == "macro") {
            val start = (data["start"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: return item
            val name = (data["name"] as? JsonPrimitive)?.contentOrNull ?: return item
            val macro = file.analysis.macros.firstOrNull { it.nameStartByte == start && it.name == name }
                ?: return item
            return item.copy(
                documentation = Documentation.Markup(
                    MarkupContent(MarkupKind.Markdown, DocComments.macroMarkdown(macro))
                )
            )
        }
        return item
    }

    private fun result(items: List<CompletionItem>): CompletionResult =
        CompletionResult.ListValue(CompletionList(isIncomplete = false, items = items))

    private fun keywordItem(keyword: String): CompletionItem {
        val isType = keyword in BUILTIN_TYPE_NAMES
        val typeText = if (isType) "type" else "keyword"
        return CompletionItem(
            label = keyword,
            labelDetails = CompletionItemLabelDetails(description = typeText),
            kind = if (isType) CompletionItemKind.TypeParameter else CompletionItemKind.Keyword,
            detail = typeText,
            filterText = keyword,
            sortText = "5_$keyword",
        )
    }

    private fun namespaceSegmentItem(name: String): CompletionItem = CompletionItem(
        label = name,
        labelDetails = CompletionItemLabelDetails(description = "namespace"),
        kind = CompletionItemKind.Module,
        detail = "namespace",
        filterText = name,
        sortText = "1_${name.lowercase()}",
    )

    private fun macroItem(macro: MacroInfo): CompletionItem = CompletionItem(
        label = macro.name,
        labelDetails = CompletionItemLabelDetails(description = "macro"),
        kind = CompletionItemKind.Constant,
        detail = "macro",
        filterText = macro.name,
        sortText = "2_${macro.name}",
        data = buildJsonObject {
            put("k", JsonPrimitive("macro"))
            put("uri", JsonPrimitive(macro.file.source.uri))
            put("start", JsonPrimitive(macro.nameStartByte))
            put("name", JsonPrimitive(macro.name))
        },
    )

    private fun declarationItem(declaration: Decl): CompletionItem {
        val typeText = completionTypeText(declaration)
        return CompletionItem(
            label = declaration.name,
            labelDetails = CompletionItemLabelDetails(description = typeText),
            kind = completionKind(declaration),
            detail = typeText,
            filterText = declaration.name,
            sortText = "1_${declaration.name}",
            data = buildJsonObject {
                put("k", JsonPrimitive("decl"))
                put("uri", JsonPrimitive(declaration.file.source.uri))
                put("start", JsonPrimitive(declaration.node.startByte))
                put("type", JsonPrimitive(declaration.type))
            },
        )
    }

    private fun pathItems(
        file: HexpatFile,
        context: PathCompletionContext,
        cursorChar: Int,
    ): List<CompletionItem> {
        val text = file.source.text
        val source = file.source
        val suggestions = pathCompletion.suggestions(file, context)
            .filter { it.lookupString.startsWith(context.query, ignoreCase = true) }
        val items = ArrayList<CompletionItem>(suggestions.size)
        for (suggestion in suggestions) {
            var replaceEnd = cursorChar
            val newText = StringBuilder()
            context.openingDelimiterToInsert?.let { newText.append(it) }
            newText.append(suggestion.lookupString)
            val nextChar = if (cursorChar < text.length) text[cursorChar] else null
            if (suggestion.directory) {
                val separator = context.kind.separator
                newText.append(separator)
                if (nextChar == separator) replaceEnd = cursorChar + 1
            } else {
                val closing = context.kind.closingDelimiter
                if (closing != null) {
                    if (nextChar == closing) {
                        newText.append(closing)
                        replaceEnd = cursorChar + 1
                    } else {
                        var lineEnd = cursorChar
                        while (lineEnd < text.length && text[lineEnd] != '\n') lineEnd++
                        var exists = false
                        for (i in cursorChar until lineEnd) {
                            if (text[i] == closing) {
                                exists = true
                                break
                            }
                        }
                        if (!exists) newText.append(closing)
                    }
                }
            }
            val startChar = context.queryStartOffset.coerceIn(0, cursorChar)
            val editRange = source.charRange(startChar, replaceEnd.coerceAtMost(text.length))
            val edit = TextEdit(range = editRange, newText = newText.toString())
            items.add(
                CompletionItem(
                    label = suggestion.lookupString,
                    labelDetails = CompletionItemLabelDetails(
                        detail = if (suggestion.directory) context.kind.separator.toString() else null,
                        description = suggestion.typeText,
                    ),
                    kind = if (suggestion.directory) CompletionItemKind.Folder else CompletionItemKind.File,
                    detail = suggestion.typeText,
                    filterText = suggestion.lookupString,
                    sortText = (if (suggestion.directory) "0_" else "1_") + suggestion.lookupString.lowercase(),
                    textEdit = TextEditOrInsert.Edit(edit),
                )
            )
        }
        return items
    }

    companion object {
        private val BUILTIN_TYPES: Set<String> = BUILTIN_TYPE_NAMES

        private val KEYWORD_ORDER: List<String> = listOf(
            "auto", "any",
            "u8", "u16", "u24", "u32", "u48", "u64", "u96", "u128",
            "s8", "s16", "s24", "s32", "s48", "s64", "s96", "s128",
            "float", "double", "bool", "char", "char16", "str",
            "if", "else", "while", "for", "match", "try", "catch", "break", "continue", "return",
            "struct", "union", "enum", "bitfield", "fn", "using", "namespace",
            "import", "from", "as",
            "ref", "const", "in", "out", "le", "be", "unsigned", "signed", "padding",
            "addressof", "sizeof", "typenameof",
            "this", "parent", "null", "true", "false", "nan", "inf",
        )

        val KEYWORDS: List<String> = KEYWORD_ORDER.distinct()

        fun completionKind(declaration: Decl): Int = when (declaration.type) {
            "function_declaration" -> CompletionItemKind.Function
            "struct_declaration", "union_declaration", "bitfield_declaration" -> CompletionItemKind.Struct
            "enum_declaration" -> CompletionItemKind.Enum
            "enum_entry" -> CompletionItemKind.EnumMember
            "using_declaration" -> CompletionItemKind.Class
            "namespace_declaration" -> CompletionItemKind.Module
            "parameter" -> CompletionItemKind.Variable
            "template_parameter" -> CompletionItemKind.TypeParameter
            "bitfield_field" -> CompletionItemKind.Field
            "variable_declarator", "pointer_declarator" ->
                if (isFieldDeclaration(declaration)) CompletionItemKind.Field else CompletionItemKind.Variable

            else -> CompletionItemKind.Text
        }

        fun completionTypeText(declaration: Decl): String = when (declaration.type) {
            "function_declaration" -> "function"
            "struct_declaration" -> "struct"
            "union_declaration" -> "union"
            "enum_declaration" -> "enum"
            "enum_entry" -> "constant"
            "bitfield_declaration" -> "bitfield"
            "bitfield_field" -> "field"
            "using_declaration" -> "type alias"
            "namespace_declaration" -> "namespace"
            "parameter" -> "parameter"
            "template_parameter" -> "type"
            "variable_declarator", "pointer_declarator" ->
                if (isFieldDeclaration(declaration)) "field" else "variable"

            else -> declaration.type.substringBefore('_')
        }
    }
}
