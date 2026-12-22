package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.LexicalScanner
import cn.enaium.hexpat.lsp.syntax.LexicalState
import cn.enaium.hexpat.lsp.syntax.SyntaxNode
import cn.enaium.hexpat.lsp.workspace.Workspace

enum class QualifiedKind(val separator: String) {
    MEMBER("."),
    NAMESPACE("::"),
}

data class QualifiedCompletionContext(
    val kind: QualifiedKind,
    val owner: Resolved?,
    val prefix: String,
    /** Next namespace segments below a local/imported namespace prefix. */
    val namespaceChildren: List<String> = emptyList(),
)

/**
 * Detects and resolves qualified completion after `.` (members) and `::`
 * (namespaces / files / enum members).
 */
class QualifiedCompletion(private val workspace: Workspace) {
    private val resolver get() = workspace.resolver

    fun detect(file: HexpatFile, offset: Int): QualifiedCompletionContext? {
        val text = file.source.text
        if (offset !in 0..text.length) return null
        if (LexicalScanner.stateAt(text, offset) != LexicalState.CODE) return null
        val before = text.substring(0, offset)
        if (before.endsWith("...")) return null
        val tail = before.takeLast(256)
        val match = QUALIFIED_TAIL.find(tail) ?: return null
        val tailStart = offset - minOf(256, before.length)
        val separatorStart = tailStart + match.groups[1]!!.range.first
        val separator = match.groupValues[1]
        val prefix = match.groupValues[2]
        val beforeSeparator = before.substring(0, separatorStart).trimEnd()
        if (beforeSeparator.isEmpty()) return null

        val baseEnd = beforeSeparator.length
        val baseNode = if (baseEnd > 0) file.nodeAtChar(baseEnd - 1) else null
        val keywordNode = baseNode?.takeIf { it.type == "this" || it.type == "parent" }
        val identifier = findIdentifier(baseNode)
        val resolved = identifier?.let { id ->
            resolver.resolve(id, file)
                ?: resolver.lookupName(id, file, file.textOf(id))?.let { Resolved.Symbol(it) }
        }
        val kind = if (separator == "::") QualifiedKind.NAMESPACE else QualifiedKind.MEMBER
        var owner: Resolved?
        var namespaceChildren: List<String> = emptyList()
        if (kind == QualifiedKind.NAMESPACE) {
            val namespaceView = namespaceView(file, beforeSeparator)
            if (namespaceView != null) {
                owner = namespaceView.owner
                namespaceChildren = namespaceView.children
            } else {
                owner = resolved ?: resolveQualifiedBase(file, beforeSeparator)
                val fileTarget = owner as? Resolved.FileTarget
                if (fileTarget != null) {
                    val baseName = TRAILING_NAME.find(beforeSeparator)?.groupValues?.get(1)
                    val targetFile = workspace.parsedForPath(fileTarget.path)
                    val namespace = if (baseName != null && targetFile != null) {
                        findNamespace(targetFile, baseName)
                    } else {
                        null
                    }
                    if (namespace != null) owner = Resolved.Symbol(namespace)
                }
            }
        } else {
            owner = memberOwner(file, identifier, keywordNode, resolved)
        }
        return QualifiedCompletionContext(kind, owner, prefix, namespaceChildren)
    }

    private data class NamespaceView(val owner: Resolved?, val children: List<String>)

    /**
     * Resolves a namespace prefix such as `My` for `namespace My::NS` and
     * returns both an exact namespace owner (if any) and the next namespace
     * segments directly below that prefix.
     */
    private fun namespaceView(file: HexpatFile, expression: String): NamespaceView? {
        val qualifiedName = TRAILING_NAME.find(expression.trimEnd())?.groupValues?.get(1) ?: return null
        val parts = qualifiedName.split("::").filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val owners = ArrayList<Decl>()
        val children = LinkedHashSet<String>()

        fun considerNamespace(declaration: Decl) {
            val path = namespacePath(declaration)
            if (path.size < parts.size) return
            for (i in parts.indices) {
                if (path[i] != parts[i]) return
            }
            if (path.size == parts.size) {
                if (owners.none { it.key == declaration.key }) owners.add(declaration)
            } else {
                children.add(path[parts.size])
            }
        }

        for (declaration in file.analysis.declarations) {
            if (declaration.type == "namespace_declaration") considerNamespace(declaration)
        }
        for (imported in workspace.importedFiles(file)) {
            for (declaration in imported.analysis.declarations) {
                if (declaration.type == "namespace_declaration") considerNamespace(declaration)
            }
        }

        var exactBindingTarget: String? = null
        for (binding in workspace.importBindings(file)) {
            val key = binding.keySegments
            if (key.size < parts.size) continue
            var matches = true
            for (i in parts.indices) {
                if (key[i] != parts[i]) {
                    matches = false
                    break
                }
            }
            if (!matches) continue
            if (key.size > parts.size) {
                children.add(key[parts.size])
            } else {
                binding.targetPath?.let { exactBindingTarget = it }
            }
        }

        if (owners.isNotEmpty()) return NamespaceView(Resolved.Symbol(owners.first()), children.toList())
        if (exactBindingTarget != null) {
            val targetFile = workspace.parsedForPath(exactBindingTarget!!)
            if (targetFile != null) {
                val all = targetFile.analysis.declarations.filter { it.type == "namespace_declaration" }
                val exact = all.firstOrNull { namespacePath(it) == parts } ?: all.singleOrNull()
                if (exact != null) return NamespaceView(Resolved.Symbol(exact), children.toList())
            }
        }
        if (children.isNotEmpty()) return NamespaceView(null, children.toList())
        return null
    }

    private fun namespacePath(declaration: Decl): List<String> {
        val segments = ArrayList<String>()
        var current: SyntaxNode? = declaration.node
        while (current != null) {
            if (current.type == "namespace_declaration") {
                val owner = declaration.file.analysis.declarationOf(current)
                val qualified = owner?.qualifiedName ?: owner?.name
                val parts = qualified?.split("::")?.filter { it.isNotEmpty() }.orEmpty()
                for (i in parts.indices.reversed()) segments.add(0, parts[i])
            }
            current = current.parent
        }
        return segments
    }

    private fun findNamespace(file: HexpatFile, name: String): Decl? {
        val namespaces = file.analysis.declarations.filter { it.type == "namespace_declaration" }
        return namespaces.firstOrNull { declaration ->
            val qualified = declaration.qualifiedName ?: return@firstOrNull false
            qualified == name || qualified.endsWith("::$name")
        } ?: namespaces.singleOrNull()
    }

    private fun memberOwner(
        file: HexpatFile,
        identifier: SyntaxNode?,
        keywordNode: SyntaxNode?,
        resolved: Resolved?,
    ): Resolved? {
        if (keywordNode != null) {
            val parentExpression = keywordNode.parent
            val expression = if (parentExpression?.type == "member_expression" &&
                parentExpression.childByFieldName("property") === keywordNode
            ) {
                parentExpression
            } else {
                keywordNode
            }
            val typeName = resolver.typeNameOfExpression(expression, file) ?: return null
            return resolver.resolveTypeName(expression, file, typeName)?.let { Resolved.Symbol(it) }
        }
        if (resolved == null) return null
        if (resolved is Resolved.Symbol) {
            val declaration = resolved.decl
            val typeName = resolver.declaredTypeName(declaration)
                ?: declaration.name.takeIf { declaration.type in TYPE_DECLARATION_TYPES }
            if (typeName != null) {
                resolver.resolveTypeName(declaration.node, declaration.file, typeName)
                    ?.let { return Resolved.Symbol(it) }
            }
            return Resolved.Symbol(declaration)
        }
        return resolved
    }

    private fun resolveQualifiedBase(file: HexpatFile, expression: String): Resolved? {
        val name = TRAILING_NAME.find(expression)?.groupValues?.get(1) ?: return null
        val endOffset = (expression.length - 1).coerceAtLeast(0)
        val node = file.nodeAtChar(endOffset)
        val context = findIdentifier(node) ?: return null
        val lastSegment = name.substringAfterLast("::")
        resolver.lookupName(context, file, lastSegment)?.let { return Resolved.Symbol(it) }
        return resolver.resolveTypeName(context, file, name)?.let { Resolved.Symbol(it) }
    }

    private fun findIdentifier(element: SyntaxNode?): SyntaxNode? {
        var current = element
        var depth = 0
        while (current != null && depth < 12) {
            if (current.type == "identifier") return current
            val candidate = current.children.firstOrNull { it.type == "identifier" }
            if (candidate != null) return candidate
            current = current.parent
            depth++
        }
        return null
    }

    companion object {
        private val QUALIFIED_TAIL = Regex("""(::|\.)\s*([A-Za-z_][A-Za-z0-9_]*)?$""")
        private val TRAILING_NAME = Regex("""([A-Za-z_][A-Za-z0-9_]*(?:::[A-Za-z_][A-Za-z0-9_]*)*)$""")
    }
}
