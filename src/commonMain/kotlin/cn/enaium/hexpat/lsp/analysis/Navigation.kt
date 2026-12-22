package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.DocumentHighlight
import cn.enaium.lsp.model.DocumentHighlightKind
import cn.enaium.lsp.model.DocumentLink
import cn.enaium.lsp.model.Hover
import cn.enaium.lsp.model.HoverContents
import cn.enaium.lsp.model.Location
import cn.enaium.lsp.model.MarkupContent
import cn.enaium.lsp.model.MarkupKind
import cn.enaium.lsp.model.Position
import cn.enaium.lsp.model.PrepareRenameResult
import cn.enaium.lsp.model.PrepareRenameResultEither
import cn.enaium.lsp.model.Range
import cn.enaium.lsp.model.TextEdit
import cn.enaium.lsp.model.WorkspaceEdit
import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode
import cn.enaium.hexpat.lsp.workspace.Workspace

/** Target found under the cursor. */
sealed interface ResolvedTarget {
    val span: ByteSpan

    data class Symbol(val decl: Decl, override val span: ByteSpan) : ResolvedTarget
    data class Macro(val macro: MacroInfo, override val span: ByteSpan) : ResolvedTarget
    data class File(val path: String, override val span: ByteSpan) : ResolvedTarget
    data class FileReference(
        val rawPath: String,
        val resolvedPath: String?,
        val dotted: Boolean,
        val relativeFirst: Boolean,
        override val span: ByteSpan,
    ) : ResolvedTarget
}

private data class Occurrence(val file: HexpatFile, val span: ByteSpan)

/** Navigation, hover, references, rename, links and selection ranges. */
class Navigation(private val workspace: Workspace) {
    private val resolver get() = workspace.resolver

    // ------------------------------------------------------------------
    // Cursor target resolution
    // ------------------------------------------------------------------

    fun findTarget(file: HexpatFile, position: Position): ResolvedTarget? {
        val source = file.source
        val charOffset = source.positionToOffset(position)
        val byteOffset = source.byteOffsetOfChar(charOffset)
        val analysis = file.analysis

        for (node in analysis.includeNodes) {
            if (byteOffset < node.startByte || byteOffset > node.endByte) continue
            val parsed = HexpatParsing.parseIncludeDirective(file.textOf(node)) ?: continue
            val baseChar = source.charOffsetOfByte(node.startByte)
            val startByte = source.byteOffsetOfChar(baseChar + parsed.pathStart)
            val endByte = source.byteOffsetOfChar(baseChar + parsed.pathEnd)
            if (byteOffset in startByte..endByte) {
                val resolved = workspace.resolveFile(file, parsed.path, dotted = false, relativeFirst = !parsed.angle)
                return ResolvedTarget.FileReference(
                    rawPath = parsed.path,
                    resolvedPath = resolved,
                    dotted = false,
                    relativeFirst = !parsed.angle,
                    span = ByteSpan(startByte, endByte),
                )
            }
        }

        for (info in analysis.imports) {
            val node = info.node
            if (byteOffset < node.startByte || byteOffset > node.endByte) continue
            var hit: ByteSpan? = info.pathRanges.firstOrNull { byteOffset in it.start..it.end }
            if (hit == null) hit = info.aliasRange?.takeIf { byteOffset in it.start..it.end }
            if (hit != null) {
                val resolved = workspace.resolveFile(
                    file,
                    info.path,
                    dotted = !info.pathIsString,
                    relativeFirst = true,
                )
                return ResolvedTarget.FileReference(
                    rawPath = info.path,
                    resolvedPath = resolved,
                    dotted = !info.pathIsString,
                    relativeFirst = true,
                    span = hit,
                )
            }
        }

        for (macro in analysis.macros) {
            if (byteOffset in macro.nameStartByte..macro.nameEndByte) {
                return ResolvedTarget.Macro(macro, ByteSpan(macro.nameStartByte, macro.nameEndByte))
            }
        }

        val identifier = file.identifierAt(charOffset)
        if (identifier != null) {
            val span = ByteSpan(identifier.startByte, identifier.endByte)
            if (resolver.isDeclarationName(identifier)) {
                val owner = resolver.declarationOwnerNode(identifier)
                val decl = analysis.declarationOf(owner)
                if (decl != null) {
                    if (decl.type == "namespace_declaration" && file.textOf(identifier) != decl.name) {
                        return null
                    }
                    return ResolvedTarget.Symbol(decl, span)
                }
                if (owner?.type == "macro_statement") {
                    workspace.resolveMacro(file, file.textOf(identifier))?.let {
                        return ResolvedTarget.Macro(it, span)
                    }
                }
                return null
            }
            return when (val resolved = resolver.resolve(identifier, file)) {
                is Resolved.Symbol -> {
                    // Multi-segment namespace prefixes resolve to the namespace
                    // declaration, but only its terminal name is a real symbol
                    // token for navigation/rename purposes.
                    if (resolved.decl.type == "namespace_declaration" &&
                        file.textOf(identifier) != resolved.decl.name
                    ) {
                        null
                    } else {
                        ResolvedTarget.Symbol(resolved.decl, span)
                    }
                }
                is Resolved.Macro -> ResolvedTarget.Macro(resolved.macro, span)
                is Resolved.FileTarget -> ResolvedTarget.File(resolved.path, span)
                null -> null
            }
        }

        val node = file.nodeAtChar(charOffset)
        val keyword = keywordType(node)
        if (keyword != null) {
            val span = ByteSpan(node.startByte, node.endByte)
            val target = keywordTarget(file, node, keyword)
            if (target != null) return ResolvedTarget.Symbol(target, span)
        }
        return null
    }

    private fun keywordType(node: SyntaxNode): String? {
        var current: SyntaxNode? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.type == "this" || current.type == "parent") return current.type
            current = current.parent
            depth++
        }
        return null
    }

    private fun keywordTarget(file: HexpatFile, keywordNode: SyntaxNode, keyword: String): Decl? {
        val parent = keywordNode.parent
        if (parent?.type == "member_expression" && parent.childByFieldName("property") === keywordNode) {
            // `object.parent`: the parent type of the object's type.
            val objectNode = parent.childByFieldName("object")
                ?: parent.children.takeWhile { it.type != "." }.lastOrNull()
            if (objectNode != null) {
                val typeName = resolver.typeNameOfExpression(objectNode, file)
                val typeDecl = typeName?.let { resolver.resolveTypeName(keywordNode, file, it) }
                if (typeDecl != null) {
                    val outer = outerTypeDeclaration(typeDecl)
                    if (outer != null) return outer
                }
            }
        }
        val enclosing = enclosingTypeDeclaration(file, keywordNode) ?: return null
        return if (keyword == "parent") outerTypeDeclaration(enclosing) else enclosing
    }

    private fun enclosingTypeDeclaration(file: HexpatFile, node: SyntaxNode): Decl? {
        var current = node.parent
        while (current != null) {
            if (current.type in TYPE_DECLARATION_TYPES) return file.analysis.declarationOf(current)
            current = current.parent
        }
        return null
    }

    private fun outerTypeDeclaration(decl: Decl): Decl? {
        var current = decl.node.parent
        while (current != null) {
            if (current.type in TYPE_DECLARATION_TYPES) return decl.file.analysis.declarationOf(current)
            current = current.parent
        }
        return null
    }

    // ------------------------------------------------------------------
    // Definitions
    // ------------------------------------------------------------------

    fun definitionLocation(target: ResolvedTarget): Location? = when (target) {
        is ResolvedTarget.Symbol -> {
            val decl = target.decl
            Location(
                uri = decl.file.source.uri,
                range = decl.file.source.byteRange(decl.nameNode.startByte, decl.nameNode.endByte),
            )
        }
        is ResolvedTarget.Macro -> {
            val macro = target.macro
            Location(
                uri = macro.file.source.uri,
                range = macro.file.source.byteRange(macro.nameStartByte, macro.nameEndByte),
            )
        }
        is ResolvedTarget.File -> Location(uri = workspace.uriForPath(target.path), range = zeroRange())
        is ResolvedTarget.FileReference -> target.resolvedPath?.let {
            Location(uri = workspace.uriForPath(it), range = zeroRange())
        }
    }

    fun typeDefinitionLocation(file: HexpatFile, position: Position): Location? {
        val target = findTarget(file, position) as? ResolvedTarget.Symbol ?: return null
        val decl = target.decl
        val typeDecl = (when {
            decl.type == "using_declaration" -> {
                val typeNode = decl.node.childByFieldName("type")
                val typeName = typeNode?.let { resolver.typeNameOfTypeNode(it, decl.file) }
                typeName?.let { resolver.resolveTypeName(decl.node, decl.file, it) } ?: decl
            }
            decl.type in TYPE_DECLARATION_TYPES -> decl
            else -> {
                val typeName = resolver.declaredTypeName(decl) ?: return null
                resolver.resolveTypeName(decl.node, decl.file, typeName)
            }
        }) ?: return null
        val resolvedType = unwrapTypeAlias(typeDecl)
        return Location(
            uri = resolvedType.file.source.uri,
            range = resolvedType.file.source.byteRange(resolvedType.nameNode.startByte, resolvedType.nameNode.endByte),
        )
    }

    private fun unwrapTypeAlias(declaration: Decl): Decl {
        var current = declaration
        var guard = 0
        while (current.type == "using_declaration" && guard < 8) {
            val typeNode = current.node.childByFieldName("type") ?: break
            val typeName = resolver.typeNameOfTypeNode(typeNode, current.file) ?: break
            val next = resolver.resolveTypeName(current.node, current.file, typeName) ?: break
            if (next.key == current.key) break
            current = next
            guard++
        }
        return current
    }

    // ------------------------------------------------------------------
    // References and highlights
    // ------------------------------------------------------------------

    private fun candidateFiles(contextFile: HexpatFile, extra: HexpatFile?): List<HexpatFile> {
        val result = LinkedHashMap<String, HexpatFile>()
        fun add(file: HexpatFile) {
            val key = workspace.fileKey(file)
            if (!result.containsKey(key)) result[key] = file
        }
        for (doc in workspace.openDocuments()) add(doc.parsed)
        add(contextFile)
        for (path in workspace.workspaceFiles()) {
            workspace.parsedForPath(path)?.let(::add)
        }
        for (imported in workspace.importedFiles(contextFile)) add(imported)
        if (extra != null) add(extra)
        return result.values.toList()
    }

    private fun occurrencesInFile(target: ResolvedTarget, file: HexpatFile): List<ByteSpan> {
        val result = ArrayList<ByteSpan>()
        val analysis = file.analysis
        when (target) {
            is ResolvedTarget.Symbol -> {
                val decl = target.decl
                val name = decl.name
                for (identifier in analysis.identifiers) {
                    if (file.textOf(identifier) != name) continue
                    if (resolver.isDeclarationName(identifier)) continue
                    val resolved = resolver.resolve(identifier, file)
                    if (resolved is Resolved.Symbol && resolved.decl.key == decl.key) {
                        result.add(ByteSpan(identifier.startByte, identifier.endByte))
                    }
                }
            }
            is ResolvedTarget.Macro -> {
                val macro = target.macro
                for (identifier in analysis.identifiers) {
                    if (file.textOf(identifier) != macro.name) continue
                    val resolvedMacro: MacroInfo? = if (resolver.isDeclarationName(identifier)) {
                        if (identifier.parent?.type == "macro_statement") {
                            workspace.resolveMacro(file, macro.name)
                        } else {
                            null
                        }
                    } else {
                        (resolver.resolve(identifier, file) as? Resolved.Macro)?.macro
                    }
                    if (resolvedMacro != null && resolvedMacro.key == macro.key) {
                        result.add(ByteSpan(identifier.startByte, identifier.endByte))
                    }
                }
            }
            else -> Unit
        }
        return result
    }

    private fun declarationOccurrence(target: ResolvedTarget): Occurrence? = when (target) {
        is ResolvedTarget.Symbol -> Occurrence(
            target.decl.file,
            ByteSpan(target.decl.nameNode.startByte, target.decl.nameNode.endByte),
        )
        is ResolvedTarget.Macro -> Occurrence(
            target.macro.file,
            ByteSpan(target.macro.nameStartByte, target.macro.nameEndByte),
        )
        else -> null
    }

    private fun collectedOccurrences(
        contextFile: HexpatFile,
        target: ResolvedTarget,
        includeDeclaration: Boolean,
    ): List<Occurrence> {
        val files = candidateFiles(
            contextFile,
            when (target) {
                is ResolvedTarget.Symbol -> target.decl.file
                is ResolvedTarget.Macro -> target.macro.file
                else -> null
            },
        )
        val occurrences = ArrayList<Occurrence>()
        val seen = HashSet<String>()
        fun add(file: HexpatFile, span: ByteSpan) {
            val key = "${file.source.uri}:${span.start}:${span.end}"
            if (seen.add(key)) occurrences.add(Occurrence(file, span))
        }
        if (includeDeclaration) {
            declarationOccurrence(target)?.let { add(it.file, it.span) }
        }
        for (file in files) {
            for (span in occurrencesInFile(target, file)) add(file, span)
        }
        return occurrences
    }

    fun references(contextFile: HexpatFile, target: ResolvedTarget, includeDeclaration: Boolean): List<Location> {
        if (target !is ResolvedTarget.Symbol && target !is ResolvedTarget.Macro) return emptyList()
        return collectedOccurrences(contextFile, target, includeDeclaration)
            .map { occurrence ->
                Location(
                    uri = occurrence.file.source.uri,
                    range = occurrence.file.source.byteRange(occurrence.span.start, occurrence.span.end),
                )
            }
            .sortedWith(
                compareBy<Location> { it.uri }
                    .thenBy { it.range.start.line }
                    .thenBy { it.range.start.character }
            )
    }

    fun documentHighlights(file: HexpatFile, position: Position): List<DocumentHighlight> {
        val target = findTarget(file, position) ?: return emptyList()
        val highlights = ArrayList<DocumentHighlight>()
        val occurrenceSpans = ArrayList<ByteSpan>()
        if (target is ResolvedTarget.Symbol && sameFile(target.decl.file, file)) {
            occurrenceSpans.add(ByteSpan(target.decl.nameNode.startByte, target.decl.nameNode.endByte))
        } else if (target is ResolvedTarget.Macro && sameFile(target.macro.file, file)) {
            occurrenceSpans.add(ByteSpan(target.macro.nameStartByte, target.macro.nameEndByte))
        }
        occurrenceSpans.addAll(occurrencesInFile(target, file))
        val seen = HashSet<String>()
        for (span in occurrenceSpans) {
            val key = "${span.start}:${span.end}"
            if (!seen.add(key)) continue
            val isDeclaration = when (target) {
                is ResolvedTarget.Symbol -> span.start == target.decl.nameNode.startByte &&
                    span.end == target.decl.nameNode.endByte && sameFile(target.decl.file, file)
                is ResolvedTarget.Macro -> span.start == target.macro.nameStartByte &&
                    span.end == target.macro.nameEndByte && sameFile(target.macro.file, file)
                else -> false
            }
            val kind = when {
                isDeclaration -> DocumentHighlightKind.Write
                isAssignmentTarget(file, span) -> DocumentHighlightKind.Write
                else -> DocumentHighlightKind.Read
            }
            highlights.add(
                DocumentHighlight(
                    range = file.source.byteRange(span.start, span.end),
                    kind = kind,
                )
            )
        }
        return highlights.sortedWith(
            compareBy<DocumentHighlight> { it.range.start.line }.thenBy { it.range.start.character }
        )
    }

    private fun isIdentifierSpan(file: HexpatFile, span: ByteSpan): Boolean =
        file.analysis.identifiers.any { it.startByte == span.start && it.endByte == span.end }

    private fun isRenameableTarget(file: HexpatFile, target: ResolvedTarget): Boolean = when (target) {
        is ResolvedTarget.Symbol -> isIdentifierSpan(file, target.span) &&
            file.source.sliceBytes(target.span.start, target.span.end) == target.decl.name

        is ResolvedTarget.Macro -> isIdentifierSpan(file, target.span) ||
            file.analysis.macros.any {
                it.nameStartByte == target.span.start && it.nameEndByte == target.span.end
            }

        else -> false
    }

    private fun sameFile(a: HexpatFile, b: HexpatFile): Boolean =
        pathKey(a.source.path) == pathKey(b.source.path)

    private fun isAssignmentTarget(file: HexpatFile, span: ByteSpan): Boolean {
        val identifier = file.analysis.identifiers.firstOrNull {
            it.startByte == span.start && it.endByte == span.end
        } ?: return false
        val parent = identifier.parent ?: return false
        if (parent.type == "assignment_statement" && parent.childByFieldName("left") === identifier) return true
        return false
    }

    // ------------------------------------------------------------------
    // Rename
    // ------------------------------------------------------------------

    fun prepareRename(file: HexpatFile, position: Position): PrepareRenameResultEither? {
        val target = findTarget(file, position) ?: return null
        if (!isRenameableTarget(file, target)) return null
        val placeholder: String
        when (target) {
            is ResolvedTarget.Symbol -> placeholder = target.decl.name
            is ResolvedTarget.Macro -> placeholder = target.macro.name
            else -> return null
        }
        if (placeholder.isEmpty()) return null
        return PrepareRenameResultEither.Result(
            PrepareRenameResult(
                range = file.source.byteRange(target.span.start, target.span.end),
                placeholder = placeholder,
            )
        )
    }

    fun rename(contextFile: HexpatFile, position: Position, newName: String): WorkspaceEdit? {
        if (!IDENTIFIER_REGEX.matches(newName)) return null
        if (newName in CompletionEngine.KEYWORDS || newName == "_") return null
        val target = findTarget(contextFile, position) ?: return null
        if (!isRenameableTarget(contextFile, target)) return null
        val currentName = when (target) {
            is ResolvedTarget.Symbol -> target.decl.name
            is ResolvedTarget.Macro -> target.macro.name
            else -> return null
        }
        if (newName == currentName) return WorkspaceEdit(changes = emptyMap())

        val occurrences = ArrayList<Occurrence>()
        declarationOccurrence(target)?.let(occurrences::add)
        occurrences.addAll(collectedOccurrences(contextFile, target, includeDeclaration = false))

        val editsByUri = LinkedHashMap<String, MutableList<TextEdit>>()
        val seen = HashSet<String>()
        for (occurrence in occurrences) {
            val file = occurrence.file
            val key = "${file.source.uri}:${occurrence.span.start}:${occurrence.span.end}"
            if (!seen.add(key)) continue
            val edit = TextEdit(
                range = file.source.byteRange(occurrence.span.start, occurrence.span.end),
                newText = newName,
            )
            editsByUri.getOrPut(file.source.uri) { ArrayList() }.add(edit)
        }
        val changes = LinkedHashMap<String, List<TextEdit>>()
        for ((uri, edits) in editsByUri) {
            changes[uri] = edits.sortedWith(
                compareBy<TextEdit> { it.range.start.line }
                    .thenBy { it.range.start.character }
                    .thenBy { it.range.end.line }
                    .thenBy { it.range.end.character }
            )
        }
        return WorkspaceEdit(changes = changes)
    }

    // ------------------------------------------------------------------
    // Document links
    // ------------------------------------------------------------------

    fun documentLinks(file: HexpatFile): List<DocumentLink> {
        val links = ArrayList<DocumentLink>()
        val source = file.source
        val analysis = file.analysis

        for (node in analysis.includeNodes) {
            val parsed = HexpatParsing.parseIncludeDirective(file.textOf(node)) ?: continue
            val baseChar = source.charOffsetOfByte(node.startByte)
            val startByte = source.byteOffsetOfChar(baseChar + parsed.pathStart)
            val endByte = source.byteOffsetOfChar(baseChar + parsed.pathEnd)
            val resolved = workspace.resolveFile(file, parsed.path, dotted = false, relativeFirst = !parsed.angle)
            links.add(
                DocumentLink(
                    range = source.byteRange(startByte, endByte),
                    target = resolved?.let { workspace.uriForPath(it) },
                    tooltip = if (resolved == null) "Cannot resolve '${parsed.path}'" else "Resolve to $resolved",
                )
            )
        }

        for (info in analysis.imports) {
            val resolved = workspace.resolveFile(
                file,
                info.path,
                dotted = !info.pathIsString,
                relativeFirst = true,
            )
            val targetUri = resolved?.let { workspace.uriForPath(it) }
            val tooltip = if (resolved == null) "Cannot resolve '${info.path}'" else "Resolve to $resolved"
            for (span in info.pathRanges) {
                links.add(
                    DocumentLink(
                        range = source.byteRange(span.start, span.end),
                        target = targetUri,
                        tooltip = tooltip,
                    )
                )
            }
            info.aliasRange?.let { span ->
                links.add(
                    DocumentLink(
                        range = source.byteRange(span.start, span.end),
                        target = targetUri,
                        tooltip = tooltip,
                    )
                )
            }
        }
        return links.sortedWith(
            compareBy<DocumentLink> { it.range.start.line }
                .thenBy { it.range.start.character }
                .thenBy { it.range.end.character }
        )
    }

    // ------------------------------------------------------------------
    // Hover
    // ------------------------------------------------------------------

    fun hover(file: HexpatFile, position: Position): Hover? {
        val target = findTarget(file, position) ?: return null
        val markdown = when (target) {
            is ResolvedTarget.Symbol -> DocComments.markdown(target.decl.file, target.decl)
            is ResolvedTarget.Macro -> DocComments.macroMarkdown(target.macro)
            is ResolvedTarget.File -> DocComments.signatureMarkdown(target.path)
            is ResolvedTarget.FileReference -> {
                val resolved = target.resolvedPath
                if (resolved == null) {
                    "Cannot resolve `${target.rawPath}`"
                } else {
                    "`${target.rawPath}`\n\nResolves to `$resolved`"
                }
            }
        }
        return Hover(
            contents = HoverContents.Markup(MarkupContent(MarkupKind.Markdown, markdown)),
            range = file.source.byteRange(target.span.start, target.span.end),
        )
    }

    // ------------------------------------------------------------------
    // Selection ranges
    // ------------------------------------------------------------------

    fun selectionRange(file: HexpatFile, position: Position): SelectionRangeResult? {
        val charOffset = file.source.positionToOffset(position)
        val node: SyntaxNode = file.nodeAtChar(charOffset)
        val spans = ArrayList<ByteSpan>()
        var current: SyntaxNode? = node
        while (current != null) {
            if (current.endByte > current.startByte) {
                val last = spans.lastOrNull()
                if (last == null || current.startByte < last.start || current.endByte > last.end) {
                    spans.add(ByteSpan(current.startByte, current.endByte))
                }
            }
            current = current.parent
        }
        if (spans.isEmpty()) return null
        var result: SelectionRangeResult? = null
        for (span in spans.asReversed()) {
            result = SelectionRangeResult(
                range = file.source.byteRange(span.start, span.end),
                parent = result,
            )
        }
        return result
    }

    private fun zeroRange(): Range = Range(Position(0, 0), Position(0, 0))

    companion object {
        private val IDENTIFIER_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    }
}

/** Lightweight selection range tree node (converted to LSP SelectionRange by the server). */
data class SelectionRangeResult(
    val range: Range,
    val parent: SelectionRangeResult? = null,
)
