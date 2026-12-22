package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode
import cn.enaium.hexpat.lsp.workspace.Workspace

/** Result of resolving an identifier or import binding. */
sealed interface Resolved {
    data class Symbol(val decl: Decl) : Resolved
    data class Macro(val macro: MacroInfo) : Resolved
    data class FileTarget(val path: String) : Resolved
}

/**
 * Lexical and cross-file symbol resolution for hexpat, ported from the
 * IntelliJ plugin's `HexpatResolver` / `HexpatTypeInference`.
 */
class Resolver(private val workspace: Workspace) {

    // ------------------------------------------------------------------
    // Identifier classification
    // ------------------------------------------------------------------

    fun isDeclarationName(identifier: SyntaxNode): Boolean {
        val parent = identifier.parent ?: return false
        val parentType = parent.type
        if (parentType in NON_REFERENCE_NAME_PARENTS) return true
        if (parentType in DECLARATION_TYPES) {
            return parent.childByFieldName("name") === identifier
        }
        if (parentType == "qualified_identifier") {
            return parent.parent?.type in QUALIFIED_NAME_PARENTS
        }
        return false
    }

    fun isReferenceIdentifier(identifier: SyntaxNode): Boolean = !isDeclarationName(identifier)

    fun declarationOwnerNode(identifier: SyntaxNode): SyntaxNode? {
        val parent = identifier.parent ?: return null
        return if (parent.type == "qualified_identifier") parent.parent else parent
    }

    // ------------------------------------------------------------------
    // Entry point
    // ------------------------------------------------------------------

    fun resolve(identifier: SyntaxNode, file: HexpatFile): Resolved? {
        if (isDeclarationName(identifier)) return null
        val parent = identifier.parent
        if (parent?.type == "qualified_identifier") {
            val segments = parent.children.filter { it.type == "identifier" }
            // ImHex exposes its intrinsic functions through the built-in `builtin::` namespace.
            if (segments.isNotEmpty() && identifierText(file, segments.first()) == BUILTIN_NAMESPACE) return null
            val index = segments.indexOfFirst { it === identifier }
            if (index >= 0) {
                resolveQualifiedLocally(segments, index, file)?.let { return Resolved.Symbol(it) }
                resolveQualifiedThroughImports(file, segments, index)?.let { return it }
                resolveQualifiedCrossFile(identifier, file, segments, index)?.let { return it }
                if (index == segments.lastIndex) {
                    globalFallback(identifier, file)?.let { return Resolved.Symbol(it) }
                }
                return null
            }
        }

        if (isMemberProperty(identifier)) {
            val member = identifier.parent ?: return null
            val objectNode = objectOfMember(member) ?: return null
            val objectType = typeNameOfExpression(objectNode, file)
            if (objectType == null) {
                // Unknown receiver type: keep the name-based member fallback.
                memberFieldFallback(identifier, file)?.let { return Resolved.Symbol(it) }
                return null
            }
            if (objectType == DYNAMIC_BUILTIN_TYPE || objectType.startsWith("builtin::")) return null
            val typeDeclaration = resolveTypeName(identifier, file, objectType)
            if (typeDeclaration != null) {
                // The receiver type is known: never fall back to unrelated
                // fields or scoped symbols when the member does not exist.
                findMember(typeDeclaration, identifierText(file, identifier))?.let { return Resolved.Symbol(it) }
                if (typeDeclaration.type == "template_parameter") {
                    memberFieldFallback(identifier, file)?.let { return Resolved.Symbol(it) }
                }
                return null
            }
            memberFieldFallback(identifier, file)?.let { return Resolved.Symbol(it) }
            return null
        }

        resolveSimple(identifier, file)?.let { return Resolved.Symbol(it) }
        resolveImportAlias(identifier, file)?.let { return it }
        findInImportedFiles(file, identifierText(file, identifier))?.let { return Resolved.Symbol(it) }
        workspace.resolveMacro(file, identifierText(file, identifier))?.let { return Resolved.Macro(it) }
        attributeMemberFallback(identifier, file)?.let { return Resolved.Symbol(it) }
        return null
    }

    /**
     * Attribute arguments are evaluated in the context of the declaration they
     * annotate (for example `[[color(std::format(..., r, g, b))]]` on a
     * bitfield refers to its fields and template parameters).
     */
    private fun attributeMemberFallback(identifier: SyntaxNode, file: HexpatFile): Decl? {
        var current = identifier.parent
        var depth = 0
        var attribute: SyntaxNode? = null
        while (current != null && depth < 64) {
            if (current.type == "attribute") {
                attribute = current
                break
            }
            current = current.parent
            depth++
        }
        val attributeNode = attribute ?: return null
        val ownerNode = attributeNode.parent ?: return null
        val owner = file.analysis.declarationOf(ownerNode) ?: return null
        val name = identifierText(file, identifier)
        membersOf(Resolved.Symbol(owner)).firstOrNull { it.name == name }?.let { return it }
        for (child in ownerNode.children) {
            if (child.type != "template_parameter_list") continue
            for (parameter in child.children) {
                if (parameter.type != "template_parameter") continue
                val decl = file.analysis.declarationOf(parameter) ?: continue
                if (decl.name == name) return decl
            }
        }
        return null
    }

    private fun identifierText(file: HexpatFile, identifier: SyntaxNode): String = file.textOf(identifier)

    // ------------------------------------------------------------------
    // Member / qualified resolution
    // ------------------------------------------------------------------

    private fun isMemberProperty(identifier: SyntaxNode): Boolean {
        val parent = identifier.parent ?: return false
        if (parent.type != "member_expression") return false
        val property = parent.childByFieldName("property")
        if (property != null) return property === identifier
        val last = parent.children.lastOrNull { it.type == "identifier" || it.type == "parent" }
        return last === identifier
    }

    private fun objectOfMember(member: SyntaxNode): SyntaxNode? =
        member.childByFieldName("object")
            ?: run {
                val children = member.children
                val dotIndex = children.indexOfFirst { it.type == "." }
                if (dotIndex <= 0) null else children.take(dotIndex).lastOrNull { it.type != "comment" }
            }

    private fun memberFieldFallback(identifier: SyntaxNode, file: HexpatFile): Decl? {
        val name = identifierText(file, identifier)
        file.analysis.allFields.byName[name]?.firstOrNull()?.let { return it }
        for (imported in workspace.importedFiles(file)) {
            imported.analysis.allFields.byName[name]?.firstOrNull()?.let { return it }
        }
        // With weak `auto` inference, pattern functions sometimes access template
        // parameters as members (e.g. `entry_point.parent_id`).
        file.analysis.declarations.firstOrNull {
            it.type == "template_parameter" && it.name == name
        }?.let { return it }
        for (imported in workspace.importedFiles(file)) {
            imported.analysis.declarations.firstOrNull {
                it.type == "template_parameter" && it.name == name
            }?.let { return it }
        }
        return null
    }

    fun findMember(declaration: Decl, name: String): Decl? =
        findMemberInternal(declaration, name, HashSet())

    private fun findMemberInternal(
        declaration: Decl,
        name: String,
        visited: MutableSet<DeclKey>,
    ): Decl? {
        if (!visited.add(declaration.key)) return null
        if (declaration.type == "using_declaration") {
            if (isForwardUsingDeclaration(declaration)) return null
            val typeNode = declaration.node.childByFieldName("type") ?: return null
            val typeName = typeNameOfTypeNode(typeNode, declaration.file) ?: return null
            val target = resolveTypeName(declaration.node, declaration.file, typeName) ?: return null
            if (target.key == declaration.key) return null
            return findMemberInternal(target, name, visited)
        }
        if (declaration.type in FIELD_CONTAINER_TYPES) {
            findOwnField(declaration.node, declaration.file, name)?.let { return it }
            for (parameter in templateParametersOf(declaration)) {
                if (parameter.name == name) return parameter
            }
            for (base in baseTypeDeclarations(declaration)) {
                findMemberInternal(base, name, visited)?.let { return it }
            }
            return null
        }
        for (child in declaration.node.children) {
            if (isScopeNode(child) && declaration.file.analysis.declarationOf(child) == null) {
                val matches = ArrayList<Decl>()
                collectOwnedDeclarations(child, declaration.file, name, matches)
                pick(matches, Int.MAX_VALUE)?.let { return it }
            }
        }
        if (isScopeNode(declaration.node)) {
            val matches = ArrayList<Decl>()
            collectOwnedDeclarations(declaration.node, declaration.file, name, matches)
            pick(matches, Int.MAX_VALUE)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Simple and qualified resolution
    // ------------------------------------------------------------------

    private fun resolveSimple(identifier: SyntaxNode, file: HexpatFile): Decl? {
        val name = identifierText(file, identifier)
        val offset = identifier.startByte
        var scope = owningScope(identifier)
        while (scope != null) {
            lookupInScope(scope, file, name, offset)?.let { return it }
            scope = owningScope(scope)
        }
        return null
    }

    private fun lookupInScope(
        scope: SyntaxNode,
        file: HexpatFile,
        name: String,
        offset: Int,
        typeOnly: Boolean = false,
    ): Decl? {
        val matches = ArrayList<Decl>()
        collectOwnedDeclarations(scope, file, name, matches)
        val candidates = if (typeOnly) matches.filter(::isTypeLikeDeclaration) else matches
        pick(candidates, offset)?.let { return it }
        if (!typeOnly && scope.type in FIELD_CONTAINER_TYPES) {
            // Conditional fields of a struct/union/bitfield are visible anywhere in its body.
            file.analysis.fieldsByContainer[scope]?.byName?.get(name)?.let { fields ->
                pick(fields, offset)?.let { return it }
            }
            file.analysis.declarationOf(scope)?.let { container ->
                for (base in baseTypeDeclarations(container)) {
                    findMember(base, name)?.let { return it }
                }
            }
        } else if (!typeOnly && scope.type == "function_declaration") {
            // Locals declared in nested blocks remain visible through the function.
            file.analysis.functionLocals[scope]?.byName?.get(name)?.let { locals ->
                pick(locals, offset)?.let { return it }
            }
        }
        return null
    }

    private data class LocalNamespacePrefix(val decl: Decl, val consumed: Int)

    private fun findLocalNamespacePrefix(
        segments: List<SyntaxNode>,
        file: HexpatFile,
    ): LocalNamespacePrefix? {
        var best: LocalNamespacePrefix? = null
        for (decl in file.analysis.declarations) {
            if (decl.type != "namespace_declaration") continue
            val qualified = decl.qualifiedName ?: continue
            val parts = qualified.split("::").filter { it.isNotEmpty() }
            if (parts.size < 2 || parts.size > segments.size) continue
            var matches = true
            for (i in parts.indices) {
                if (identifierText(file, segments[i]) != parts[i]) {
                    matches = false
                    break
                }
            }
            if (!matches) continue
            if (best == null || parts.size > best!!.consumed) {
                best = LocalNamespacePrefix(decl, parts.size)
            }
        }
        return best
    }

    private fun resolveQualifiedLocally(
        segments: List<SyntaxNode>,
        index: Int,
        file: HexpatFile,
    ): Decl? {
        val namespacePrefix = findLocalNamespacePrefix(segments, file)
        if (namespacePrefix != null) {
            if (index < namespacePrefix.consumed) return namespacePrefix.decl
            var declaration = namespacePrefix.decl
            for (i in namespacePrefix.consumed..index) {
                val name = identifierText(file, segments[i])
                declaration = findMember(declaration, name) ?: return null
            }
            return declaration
        }
        var declaration: Decl? = null
        for (i in 0..index) {
            val segment = segments[i]
            val previous = declaration
            val resolved = if (previous == null) {
                resolveSimple(segment, file)
            } else {
                findMember(previous, identifierText(file, segment)) ?: return null
            }
            if (resolved == null) return null
            declaration = resolved
        }
        return declaration
    }

    private fun resolveQualifiedThroughImports(
        file: HexpatFile,
        segments: List<SyntaxNode>,
        index: Int,
    ): Resolved? {
        for (binding in workspace.importBindings(file)) {
            val key = binding.keySegments
            if (key.isEmpty() || key.size > segments.size) continue
            var matches = true
            for (i in key.indices) {
                if (identifierText(file, segments[i]) != key[i]) {
                    matches = false
                    break
                }
            }
            if (!matches) continue
            val target = binding.targetPath ?: continue
            if (index < key.size) return Resolved.FileTarget(target)
            var current: Resolved? = Resolved.FileTarget(target)
            for (i in key.size..index) {
                val owner = current ?: break
                current = resolveMemberInTarget(owner, identifierText(file, segments[i]))
            }
            if (current != null && current !is Resolved.FileTarget) return current
        }
        return null
    }

    private fun resolveQualifiedCrossFile(
        identifier: SyntaxNode,
        file: HexpatFile,
        segments: List<SyntaxNode>,
        index: Int,
    ): Resolved? {
        val imported = workspace.importedFiles(file)
        if (imported.isEmpty()) return null

        val namespaceMatch = matchNamespacePrefix(imported, file, segments, index)
        if (namespaceMatch != null) {
            var current: List<Resolved> = namespaceMatch.owners.map { Resolved.Symbol(it) }
            if (namespaceMatch.consumed > index) return current.firstOrNull()
            for (position in namespaceMatch.consumed..index) {
                val name = identifierText(file, segments[position])
                val next = ArrayList<Resolved>()
                for (owner in current) {
                    val member = findMemberOf(owner, name) ?: continue
                    if (next.none { sameResolved(it, member) }) next.add(member)
                }
                if (next.isEmpty()) {
                    val direct = findInImportedFiles(file, name) ?: return null
                    current = listOf(Resolved.Symbol(direct))
                } else {
                    current = next
                }
            }
            return current.firstOrNull()
        }

        var current: Resolved = findInImportedFiles(file, identifierText(file, segments[0]))?.let { Resolved.Symbol(it) }
            ?: return null
        if (index == 0) return current
        for (position in 1..index) {
            val owner = current
            val name = identifierText(file, segments[position])
            current = when (owner) {
                is Resolved.FileTarget -> findMemberOf(owner, name)
                is Resolved.Symbol -> findMember(owner.decl, name)?.let { Resolved.Symbol(it) }
                    ?: findInImportedFiles(file, name)?.let { Resolved.Symbol(it) }
                is Resolved.Macro -> null
            } ?: return null
        }
        return current
    }

    private data class NamespacePrefixMatch(
        val owners: List<Decl>,
        val consumed: Int,
    )

    private fun matchNamespacePrefix(
        imported: List<HexpatFile>,
        file: HexpatFile,
        segments: List<SyntaxNode>,
        index: Int,
    ): NamespacePrefixMatch? {
        val candidates = findVisible(file, identifierText(file, segments[0]), imported)
        var bestConsumed = 0
        val owners = ArrayList<Decl>()
        for (candidate in candidates) {
            if (candidate.type != "namespace_declaration") continue
            val qualified = candidate.qualifiedName ?: candidate.name
            val parts = qualified.split("::").filter { it.isNotEmpty() }
            if (parts.isEmpty() || parts.size > index + 1) continue
            var matches = true
            for (partIndex in parts.indices) {
                if (identifierText(file, segments[partIndex]) != parts[partIndex]) {
                    matches = false
                    break
                }
            }
            if (!matches) continue
            if (parts.size > bestConsumed) {
                bestConsumed = parts.size
                owners.clear()
                owners.add(candidate)
            } else if (parts.size == bestConsumed && owners.none { it.key == candidate.key }) {
                owners.add(candidate)
            }
        }
        if (bestConsumed == 0) return null
        return NamespacePrefixMatch(owners.toList(), bestConsumed)
    }

    private fun resolveImportAlias(identifier: SyntaxNode, file: HexpatFile): Resolved? {
        val name = identifierText(file, identifier)
        for (binding in workspace.importBindings(file)) {
            if (binding.targetPath != null && binding.keySegments.size == 1 && binding.keySegments[0] == name) {
                return Resolved.FileTarget(binding.targetPath)
            }
        }
        return null
    }

    private fun findInImportedFiles(file: HexpatFile, name: String): Decl? {
        val imported = workspace.importedFiles(file)
        if (imported.isEmpty()) return null
        val candidates = findVisible(file, name, imported)
        if (candidates.isEmpty()) return null
        val order = HashMap<String, Int>()
        imported.forEachIndexed { index, importedFile ->
            val key = workspace.fileKey(importedFile)
            if (!order.containsKey(key)) order[key] = index
        }
        var best: Decl? = null
        var bestOrder = Int.MAX_VALUE
        for (candidate in candidates) {
            val candidateOrder = order[workspace.fileKey(candidate.file)] ?: Int.MAX_VALUE
            if (best == null || candidateOrder < bestOrder) {
                best = candidate
                bestOrder = candidateOrder
            }
        }
        return best
    }

    private fun findVisible(file: HexpatFile, name: String, files: List<HexpatFile>): List<Decl> {
        val result = ArrayList<Decl>()
        for (target in files) {
            target.analysis.exports[name]?.let(result::addAll)
        }
        return result
    }

    private fun globalFallback(identifier: SyntaxNode, file: HexpatFile): Decl? {
        val name = identifierText(file, identifier)
        val matches = file.analysis.declarations.filter { matchesName(it, name) && !isForwardUsingDeclaration(it) }
        if (matches.isEmpty()) return null
        val topLevel = matches.filter { owningScope(it.node)?.type == "program" }
        return pick(topLevel.ifEmpty { matches }, identifier.startByte)
    }

    private fun resolveMemberInTarget(owner: Resolved, name: String): Resolved? = when (owner) {
        is Resolved.FileTarget -> workspace.parsedForPath(owner.path)
            ?.let { workspace.findSymbolInFile(it, name) }
            ?.let { Resolved.Symbol(it) }

        is Resolved.Symbol -> findMember(owner.decl, name)?.let { Resolved.Symbol(it) }
            ?: workspace.findSymbolInFile(owner.decl.file, name)?.let { Resolved.Symbol(it) }

        is Resolved.Macro -> null
    }

    private fun findMemberOf(owner: Resolved, name: String): Resolved? = when (owner) {
        is Resolved.FileTarget -> workspace.parsedForPath(owner.path)
            ?.let { workspace.findSymbolInFile(it, name) }
            ?.let { Resolved.Symbol(it) }

        is Resolved.Symbol -> findMember(owner.decl, name)?.let { Resolved.Symbol(it) }
        is Resolved.Macro -> null
    }

    private fun sameResolved(a: Resolved, b: Resolved): Boolean = when {
        a is Resolved.Symbol && b is Resolved.Symbol -> a.decl.key == b.decl.key
        a is Resolved.FileTarget && b is Resolved.FileTarget -> pathKey(a.path) == pathKey(b.path)
        a is Resolved.Macro && b is Resolved.Macro -> a.macro.key == b.macro.key
        else -> false
    }

    // ------------------------------------------------------------------
    // Scope-owned declaration collection
    // ------------------------------------------------------------------

    private fun collectOwnedDeclarations(
        element: SyntaxNode,
        file: HexpatFile,
        name: String,
        result: MutableList<Decl>,
    ) {
        val analysis = file.analysis
        for (child in element.children) {
            if (child.type == "comment") continue
            if (isScopeNode(child)) {
                val decl = analysis.declarationOf(child)
                if (decl != null && !isForwardUsingDeclaration(decl) && matchesName(decl, name)) result.add(decl)
                continue
            }
            val decl = analysis.declarationOf(child)
            if (decl != null && !isForwardUsingDeclaration(decl) && matchesName(decl, name)) result.add(decl)
            collectOwnedDeclarations(child, file, name, result)
        }
    }

    private fun pick(matches: List<Decl>, offset: Int): Decl? {
        if (matches.isEmpty()) return null
        var best: Decl? = null
        for (match in matches) {
            if (match.nameNode.startByte <= offset &&
                (best == null || match.nameNode.startByte >= best.nameNode.startByte)
            ) {
                best = match
            }
        }
        return best ?: matches.first()
    }

    // ------------------------------------------------------------------
    // Public lookups used by completion and navigation
    // ------------------------------------------------------------------

    fun lookupName(context: SyntaxNode, file: HexpatFile, name: String, typeOnly: Boolean = false): Decl? {
        lookupSimple(context, file, name, typeOnly)?.let { return it }
        val matches = file.analysis.declarations.filter {
            matchesName(it, name) &&
                !isForwardUsingDeclaration(it) &&
                (!typeOnly || isTypeLikeDeclaration(it))
        }
        return pick(matches, context.startByte)
    }

    private fun lookupSimple(
        context: SyntaxNode,
        file: HexpatFile,
        name: String,
        typeOnly: Boolean = false,
    ): Decl? {
        val offset = context.startByte
        var scope = owningScope(context)
        while (scope != null) {
            lookupInScope(scope, file, name, offset, typeOnly)?.let { return it }
            scope = owningScope(scope)
        }
        if (typeOnly) {
            return findInImportedFiles(file, name)?.takeIf(::isTypeLikeDeclaration)
        }
        return findInImportedFiles(file, name)
    }

    private fun lookupImportPath(context: SyntaxNode, file: HexpatFile, parts: List<String>): Resolved? {
        for (binding in workspace.importBindings(file)) {
            val key = binding.keySegments
            if (key.isEmpty() || key.size > parts.size) continue
            var matches = true
            for (i in key.indices) {
                if (parts[i] != key[i]) {
                    matches = false
                    break
                }
            }
            if (!matches) continue
            var current: Resolved = Resolved.FileTarget(binding.targetPath ?: continue)
            var resolved = true
            for (index in key.size until parts.size) {
                val next = findMemberOf(current, parts[index])
                if (next == null) {
                    resolved = false
                    break
                }
                current = next
            }
            if (resolved) return current
        }
        return null
    }

    // ------------------------------------------------------------------
    // Type inference
    // ------------------------------------------------------------------

    fun resolveTypeName(context: SyntaxNode, file: HexpatFile, rawTypeName: String): Decl? {
        val name = rawTypeName.trim()
            .substringBefore('<')
            .trim()
            .removePrefix("ref ").trim()
            .removePrefix("le ").trim()
            .removePrefix("be ").trim()
        if (name.isEmpty()) return null
        val parts = name.split("::").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.first() in BUILTIN_TYPE_NAMES) return null

        if (parts.size > 1) {
            resolveQualifiedTypeName(context, file, parts)?.let { return it }
        }
        var current: Resolved? = lookupName(context, file, parts.first(), typeOnly = parts.size == 1)
            ?.let { Resolved.Symbol(it) }
            ?: lookupImportPath(context, file, parts)
        if (current == null && parts.size > 1) return null
        if (parts.size == 1) {
            return (current as? Resolved.Symbol)?.decl?.takeIf(::isTypeLikeDeclaration)
        }
        for (index in 1 until parts.size) {
            val owner = current ?: return null
            current = findMemberOf(owner, parts[index])
        }
        return (current as? Resolved.Symbol)?.decl?.takeIf(::isTypeLikeDeclaration)
    }

    private fun resolveQualifiedTypeName(
        context: SyntaxNode,
        file: HexpatFile,
        parts: List<String>,
    ): Decl? {
        val last = parts.last()
        val expectedNamespace = parts.dropLast(1).joinToString("::")
        val candidates = ArrayList<Decl>()
        lookupName(context, file, last, typeOnly = true)?.let(candidates::add)
        val imported = workspace.importedFiles(file)
        if (imported.isNotEmpty()) {
            candidates.addAll(findVisible(file, last, imported).filter(::isTypeLikeDeclaration))
        }
        return candidates.firstOrNull { isTypeLikeDeclaration(it) && namespacePath(it) == expectedNamespace }
    }

    private fun namespacePath(declaration: Decl): String {
        val segments = ArrayList<String>()
        var current = declaration.node.parent
        while (current != null) {
            if (current.type == "namespace_declaration") {
                val ns = declaration.file.analysis.declarationOf(current)
                val qualified = ns?.qualifiedName ?: ns?.name
                val parts = qualified?.split("::")?.filter { it.isNotEmpty() }.orEmpty()
                if (parts.isNotEmpty()) {
                    for (i in parts.indices.reversed()) segments.add(0, parts[i])
                }
            }
            current = current.parent
        }
        return segments.joinToString("::")
    }

    fun typeNameOfExpression(element: SyntaxNode?, file: HexpatFile, depth: Int = 0): String? {
        if (element == null || depth > 16) return null
        val type = element.type
        if (type == "identifier") {
            val resolved = resolve(element, file) ?: return null
            if (resolved is Resolved.Symbol) {
                if (isAmbiguousDeclaration(resolved.decl, file)) return null
                return declaredTypeName(resolved.decl)
            }
            return null
        }
        if (type == "qualified_identifier") {
            val last = element.namedDescendants(true).lastOrNull {
                it.type == "identifier" && isReferenceIdentifier(it)
            } ?: return null
            val resolved = resolve(last, file) ?: return null
            return if (resolved is Resolved.Symbol) declaredTypeName(resolved.decl) else null
        }
        if (type == "member_expression") {
            val objectNode = element.childByFieldName("object")
                ?: element.children.takeWhile { it.type != "." }.lastOrNull()
                ?: return null
            val property = element.childByFieldName("property")
                ?: element.children.lastOrNull { it.type == "identifier" || it.type == "parent" }
                ?: return null
            val objectTypeName = typeNameOfExpression(objectNode, file, depth + 1) ?: return null
            if (objectTypeName == DYNAMIC_BUILTIN_TYPE) {
                return if (property.type == "identifier") DYNAMIC_BUILTIN_TYPE else null
            }
            val typeDeclaration = resolveTypeName(property, file, objectTypeName) ?: return null
            if (property.type == "parent") {
                val outer = enclosingParentDeclaration(typeDeclaration) ?: return null
                return declaredTypeName(outer)
            }
            if (property.type != "identifier") return null
            val memberName = typeNodeText(property, file)
            val matchingMembers = membersOf(Resolved.Symbol(typeDeclaration))
                .filter { it.name == memberName }
            if (matchingMembers.isNotEmpty()) {
                if (matchingMembers.size > 1 &&
                    matchingMembers.map { declaredTypeName(it) }.toSet().size > 1
                ) {
                    return null
                }
                return declaredTypeName(matchingMembers.first())
            }
            return if (hasDynamicMergedField(typeDeclaration)) DYNAMIC_BUILTIN_TYPE else null
        }
        if (type == "subscript_expression") {
            val objectNode = element.childByFieldName("object")
                ?: element.children.firstOrNull { it.type != "[" && it.type != "]" }
            return typeNameOfExpression(objectNode, file, depth + 1)
        }
        if (type == "parenthesized_expression") {
            val inner = element.children.firstOrNull { it.type != "(" && it.type != ")" }
            return typeNameOfExpression(inner, file, depth + 1)
        }
        if (type == "type" || type == "pointed_type") return typeNameOfTypeNode(element, file)
        if (type == "this") {
            val enclosing = enclosingTypeDeclaration(element) ?: return null
            return file.analysis.declarationOf(enclosing)?.name ?: typeNameOfTypeNode(enclosing, file)
        }
        if (type == "parent") {
            val enclosing = enclosingTypeDeclaration(element) ?: return null
            val enclosingDecl = file.analysis.declarationOf(enclosing) ?: return null
            val outer = enclosingParentDeclaration(enclosingDecl) ?: return null
            return declaredTypeName(outer)
        }
        val decl = file.analysis.declarationOf(element)
        return if (decl != null) declaredTypeName(decl) else null
    }

    private fun typeNodeText(node: SyntaxNode, file: HexpatFile): String = file.textOf(node)

    /**
     * True when [identifier] is a member access whose object type merges a
     * builtin/dynamic pattern field (for example `hex::type::Json` used by
     * ImHex's JSON/BSON libraries). Such member names are supplied at runtime.
     */
    fun isDynamicMemberAccess(identifier: SyntaxNode, file: HexpatFile): Boolean {
        if (!isMemberProperty(identifier)) return false
        val member = identifier.parent ?: return false
        val objectNode = objectOfMember(member) ?: return false
        val objectType = typeNameOfExpression(objectNode, file) ?: return false
        if (objectType == DYNAMIC_BUILTIN_TYPE || objectType.startsWith("builtin::")) return true
        val typeDeclaration = resolveTypeName(identifier, file, objectType) ?: return false
        return hasDynamicMergedField(typeDeclaration)
    }

    private fun hasDynamicMergedField(declaration: Decl): Boolean {
        if (declaration.type !in FIELD_CONTAINER_TYPES) return false
        val fields = declaration.file.analysis.fieldsByContainer[declaration.node]?.all ?: return false
        for (field in fields) {
            if (!hasAttributeNamed(field, "merge")) continue
            val typeName = declaredTypeName(field) ?: continue
            if (typeName.startsWith("builtin::")) return true
        }
        return false
    }

    private fun hasAttributeNamed(declaration: Decl, attributeName: String): Boolean {
        var node: SyntaxNode? = declaration.node
        var levels = 0
        while (node != null && levels < 4) {
            for (child in node.children) {
                if (child.type != "attribute") continue
                for (item in child.children) {
                    if (item.type != "attribute_item") continue
                    val nameNode = item.children.firstOrNull { it.type == "identifier" } ?: continue
                    if (identifierText(declaration.file, nameNode) == attributeName) return true
                }
            }
            val parent = node.parent ?: break
            if (parent.type in NAMED_SCOPE_DECLARATION_TYPES || parent.type == "block") break
            node = parent
            levels++
        }
        return false
    }

    /**
     * ImHex patterns may declare the same field/local in several conditional
     * branches with different types (for example match arms). Static typing
     * cannot pick one, so member access on such a name falls back to the weak
     * field-name lookup instead of rejecting a valid member.
     */
    private fun isAmbiguousDeclaration(declaration: Decl, file: HexpatFile): Boolean {
        if (declaration.type !in FIELD_DECLARATION_TYPES) return false
        val fieldContainer = enclosingFieldContainer(declaration.node)
        val candidates: List<Decl>? = if (fieldContainer != null) {
            file.analysis.fieldsByContainer[fieldContainer]?.byName?.get(declaration.name)
        } else {
            var current = declaration.node.parent
            while (current != null && current.type != "function_declaration") current = current.parent
            current?.let { file.analysis.functionLocals[it]?.byName?.get(declaration.name) }
        }
        if (candidates == null || candidates.size < 2) return false
        return candidates.map { declaredTypeName(it) }.toSet().size > 1
    }

    fun declaredTypeName(declaration: Decl): String? {
        val file = declaration.file
        if (declaration.type in TYPE_DECLARATION_TYPES) return declaration.name
        val direct = directTypeNode(declaration.node)
        if (direct != null) return typeNameOfTypeNode(direct, file)
        var parent = declaration.node.parent
        var steps = 0
        while (parent != null && steps < 6) {
            val parentType = parent.type
            if (parentType == "variable_declaration" ||
                parentType == "variable_declaration_no_semicolon" ||
                parentType == "parameter" ||
                parentType == "using_declaration" ||
                parentType == "pointer_declarator"
            ) {
                directTypeNode(parent)?.let { return typeNameOfTypeNode(it, file) }
            }
            if (parentType == "function_declaration") break
            parent = parent.parent
            steps++
        }
        return null
    }

    fun typeNameOfTypeNode(typeNode: SyntaxNode, file: HexpatFile): String? {
        if (typeNode.type != "type" && typeNode.type != "pointed_type") {
            return file.textOf(typeNode).takeIf { it.isNotBlank() }
        }
        val child = typeNode.children.firstOrNull {
            it.type == "builtin_type" || it.type == "identifier" || it.type == "qualified_identifier"
        } ?: return null
        return file.textOf(child).trim().takeIf { it.isNotEmpty() }
    }

    private fun directTypeNode(element: SyntaxNode): SyntaxNode? =
        element.children.firstOrNull { it.type == "type" || it.type == "pointed_type" }

    private fun enclosingTypeDeclaration(element: SyntaxNode): SyntaxNode? {
        var current = element.parent
        while (current != null) {
            if (current.type in TYPE_DECLARATION_TYPES) return current
            current = current.parent
        }
        return null
    }

    private fun enclosingParentDeclaration(typeDeclaration: Decl): Decl? {
        var current = typeDeclaration.node.parent
        while (current != null) {
            if (current.type in TYPE_DECLARATION_TYPES) {
                return typeDeclaration.file.analysis.declarationOf(current)
            }
            current = current.parent
        }
        return null
    }

    // ------------------------------------------------------------------
    // Members
    // ------------------------------------------------------------------

    fun membersOf(resolved: Resolved): List<Decl> = when (resolved) {
        is Resolved.Symbol -> membersOfDeclaration(resolved.decl)
        is Resolved.FileTarget -> workspace.parsedForPath(resolved.path)?.let { membersOfFile(it) }.orEmpty()
        is Resolved.Macro -> emptyList()
    }

    fun membersOfDeclaration(declaration: Decl): List<Decl> {
        val result = ArrayList<Decl>()
        val seen = HashSet<DeclKey>()
        val visitedTypes = HashSet<DeclKey>()
        collectMembersOfDeclaration(declaration, result, seen, visitedTypes)
        return result
    }

    private fun collectMembersOfDeclaration(
        declaration: Decl,
        result: MutableList<Decl>,
        seen: MutableSet<DeclKey>,
        visitedTypes: MutableSet<DeclKey>,
    ) {
        var target = declaration
        var guard = 0
        while (target.type == "using_declaration" && guard < 8) {
            if (isForwardUsingDeclaration(target)) return
            val typeNode = target.node.childByFieldName("type") ?: return
            val typeName = typeNameOfTypeNode(typeNode, target.file) ?: return
            val resolved = resolveTypeName(target.node, target.file, typeName) ?: return
            if (resolved.key == target.key) return
            target = resolved
            guard++
        }
        if (!visitedTypes.add(target.key)) return
        if (target.type in FIELD_CONTAINER_TYPES) {
            val own = target.file.analysis.fieldsByContainer[target.node]?.all.orEmpty()
            val takenNames = HashSet<String>()
            for (member in own) {
                takenNames.add(member.name)
                if (seen.add(member.key)) result.add(member)
            }
            for (parameter in templateParametersOf(target)) {
                if (takenNames.add(parameter.name) && seen.add(parameter.key)) result.add(parameter)
            }
            for (base in baseTypeDeclarations(target)) {
                val baseMembers = ArrayList<Decl>()
                collectMembersOfDeclaration(base, baseMembers, HashSet(), visitedTypes)
                for (member in baseMembers) {
                    if (member.name in takenNames) continue
                    takenNames.add(member.name)
                    if (seen.add(member.key)) result.add(member)
                }
            }
            return
        }
        val analysis = target.file.analysis
        for (element in analysis.declarations) {
            if (element.key == target.key) continue
            if (isForwardUsingDeclaration(element)) continue
            val scope = owningScope(element.node)
            if (scope === target.node || scope?.parent === target.node) {
                if (element.type != "parameter" && element.type != "template_parameter") {
                    if (seen.add(element.key)) result.add(element)
                }
            }
        }
    }

    private fun templateParametersOf(declaration: Decl): List<Decl> {
        val result = ArrayList<Decl>()
        for (child in declaration.node.children) {
            if (child.type != "template_parameter_list") continue
            for (parameter in child.children) {
                if (parameter.type != "template_parameter") continue
                declaration.file.analysis.declarationOf(parameter)?.let(result::add)
            }
        }
        return result
    }

    /** Guards base-type resolution against re-entering the same declaration. */
    private val resolvingBaseTypes = HashSet<DeclKey>()

    /** Direct and inherited base types of a struct/union/bitfield. */
    private fun baseTypeDeclarations(declaration: Decl): List<Decl> {
        if (declaration.type !in FIELD_CONTAINER_TYPES) return emptyList()
        if (!resolvingBaseTypes.add(declaration.key)) return emptyList()
        try {
            val result = ArrayList<Decl>()
            for (baseNode in declaration.node.childrenByFieldName("base")) {
                val baseName = typeNameOfTypeNode(baseNode, declaration.file) ?: continue
                val base = resolveTypeName(baseNode, declaration.file, baseName) ?: continue
                if (base.key == declaration.key) continue
                if (result.none { it.key == base.key }) result.add(base)
            }
            return result
        } finally {
            resolvingBaseTypes.remove(declaration.key)
        }
    }

    private fun findOwnField(container: SyntaxNode, file: HexpatFile, name: String): Decl? =
        file.analysis.fieldsByContainer[container]?.byName?.get(name)?.firstOrNull()

    fun membersOfFile(file: HexpatFile): List<Decl> {
        val seen = HashSet<DeclKey>()
        val result = ArrayList<Decl>()
        for (list in file.analysis.exports.values) {
            for (decl in list) {
                if (seen.add(decl.key)) result.add(decl)
            }
        }
        return result.sortedBy { it.nameNode.startByte }
    }

    companion object {
        const val BUILTIN_NAMESPACE = "builtin"
        private const val DYNAMIC_BUILTIN_TYPE = "builtin::__dynamic__"
    }
}
