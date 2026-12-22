package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode

/**
 * Pure, single-file analysis of a parsed hexpat document:
 * declarations, identifiers, macros, include/import directives, exported
 * symbols and duplicate declarations.
 */
class FileAnalysis private constructor(
    val file: HexpatFile,
    val declarations: List<Decl>,
    val declarationsByNode: Map<SyntaxNode, Decl>,
    val declarationsByName: Map<String, List<Decl>>,
    val identifiers: List<SyntaxNode>,
    val macros: List<MacroInfo>,
    val macrosByName: Map<String, List<MacroInfo>>,
    val defineNodes: List<SyntaxNode>,
    val includeNodes: List<SyntaxNode>,
    val includes: List<IncludeInfo>,
    val importNodes: List<SyntaxNode>,
    val imports: List<ImportInfo>,
    val exports: Map<String, List<Decl>>,
    val fieldsByContainer: Map<SyntaxNode, FieldMembers>,
    val functionLocals: Map<SyntaxNode, FieldMembers>,
    val allFields: FieldMembers,
    val duplicates: List<Decl>,
) {
    fun declarationOf(node: SyntaxNode?): Decl? = if (node == null) null else declarationsByNode[node]

    companion object {
        fun build(file: HexpatFile): FileAnalysis {
            val declarations = ArrayList<Decl>()
            val identifiers = ArrayList<SyntaxNode>()
            val macros = ArrayList<MacroInfo>()
            val defineNodes = ArrayList<SyntaxNode>()
            val includeNodes = ArrayList<SyntaxNode>()
            val includes = ArrayList<IncludeInfo>()
            val importNodes = ArrayList<SyntaxNode>()
            val imports = ArrayList<ImportInfo>()

            for (node in file.root.namedDescendants(true)) {
                if (node.type == "identifier") identifiers.add(node)
                if (node.type in DECLARATION_TYPES) {
                    declarationInfo(file, node)?.let { info ->
                        declarations.add(
                            Decl(
                                file = file,
                                node = node,
                                nameNode = info.nameNode,
                                type = node.type,
                                name = info.name,
                                qualifiedName = info.qualifiedName,
                            )
                        )
                    }
                }
                when (node.type) {
                    "preproc_include" -> {
                        includeNodes.add(node)
                        val parsed = HexpatParsing.parseIncludeDirective(file.textOf(node))
                        if (parsed != null) {
                            val baseChar = file.source.charOffsetOfByte(node.startByte)
                            val startByte = file.source.byteOffsetOfChar(baseChar + parsed.pathStart)
                            val endByte = file.source.byteOffsetOfChar(baseChar + parsed.pathEnd)
                            includes.add(
                                IncludeInfo(
                                    node = node,
                                    path = parsed.path,
                                    pathStartByte = startByte,
                                    pathEndByte = endByte,
                                    angle = parsed.angle,
                                )
                            )
                        }
                    }
                    "preproc_define" -> {
                        defineNodes.add(node)
                        val parsed = HexpatParsing.parseMacroDefinition(file.textOf(node))
                        if (parsed != null) {
                            val baseChar = file.source.charOffsetOfByte(node.startByte)
                            val nameStart = file.source.byteOffsetOfChar(baseChar + parsed.nameRange.first)
                            val nameEnd = file.source.byteOffsetOfChar(baseChar + parsed.nameRange.last + 1)
                            macros.add(
                                MacroInfo(
                                    file = file,
                                    node = node,
                                    name = parsed.name,
                                    nameStartByte = nameStart,
                                    nameEndByte = nameEnd,
                                    parameters = parsed.parameters,
                                    body = parsed.body,
                                )
                            )
                        }
                    }
                    "import_declaration" -> {
                        importNodes.add(node)
                        val parsed = HexpatParsing.parseImportDeclaration(file.textOf(node))
                        if (parsed != null) {
                            val baseChar = file.source.charOffsetOfByte(node.startByte)
                            fun span(range: IntRange): ByteSpan = ByteSpan(
                                file.source.byteOffsetOfChar(baseChar + range.first),
                                file.source.byteOffsetOfChar(baseChar + range.last + 1),
                            )
                            imports.add(
                                ImportInfo(
                                    node = node,
                                    path = parsed.path,
                                    pathSegments = parsed.pathSegments,
                                    alias = parsed.alias,
                                    wildcard = parsed.wildcard,
                                    pathIsString = parsed.pathIsString,
                                    pathRanges = parsed.pathRanges.map(::span),
                                    aliasRange = parsed.aliasRange?.let(::span),
                                )
                            )
                        }
                    }
                }
            }

            val declarationsByNode = HashMap<SyntaxNode, Decl>(declarations.size)
            val declarationsByName = HashMap<String, MutableList<Decl>>()
            for (decl in declarations) {
                declarationsByNode[decl.node] = decl
                if (decl.type == "namespace_declaration") {
                    val keys = LinkedHashSet<String>()
                    keys.add(decl.name)
                    decl.qualifiedName?.split("::")?.forEach { if (it.isNotEmpty()) keys.add(it) }
                    for (key in keys) declarationsByName.getOrPut(key) { ArrayList() }.add(decl)
                } else {
                    declarationsByName.getOrPut(decl.name) { ArrayList() }.add(decl)
                }
            }

            val macrosByName = LinkedHashMap<String, MutableList<MacroInfo>>()
            for (macro in macros) {
                macrosByName.getOrPut(macro.name) { ArrayList() }.add(macro)
            }

            val exports = LinkedHashMap<String, MutableList<Decl>>()
            for (decl in declarations) {
                if (!isVisibleExport(decl) || isForwardUsingDeclaration(decl)) continue
                val keys = LinkedHashSet<String>()
                keys.add(decl.name)
                if (decl.type == "namespace_declaration") {
                    decl.qualifiedName?.split("::")?.forEach { if (it.isNotEmpty()) keys.add(it) }
                }
                for (key in keys) exports.getOrPut(key) { ArrayList() }.add(decl)
            }

            val fieldGroups = LinkedHashMap<SyntaxNode, MutableList<Decl>>()
            val allFields = ArrayList<Decl>()
            for (decl in declarations) {
                if (decl.type !in FIELD_DECLARATION_TYPES) continue
                val container = enclosingFieldContainer(decl.node) ?: continue
                fieldGroups.getOrPut(container) { ArrayList() }.add(decl)
                allFields.add(decl)
            }
            fun indexFields(list: List<Decl>): FieldMembers {
                val byName = LinkedHashMap<String, MutableList<Decl>>()
                for (decl in list) byName.getOrPut(decl.name) { ArrayList() }.add(decl)
                return FieldMembers(list, byName.mapValues { it.value.toList() })
            }
            val fieldsByContainer = LinkedHashMap<SyntaxNode, FieldMembers>()
            for ((container, list) in fieldGroups) fieldsByContainer[container] = indexFields(list)

            // Variables declared inside nested blocks of a function stay visible
            // through the rest of that function in ImHex patterns.
            val localGroups = LinkedHashMap<SyntaxNode, MutableList<Decl>>()
            for (decl in declarations) {
                if (decl.type !in FIELD_DECLARATION_TYPES) continue
                var current: SyntaxNode? = decl.node.parent
                while (current != null && current.type !in NAMED_SCOPE_DECLARATION_TYPES) {
                    current = current.parent
                }
                if (current?.type == "function_declaration") {
                    localGroups.getOrPut(current) { ArrayList() }.add(decl)
                }
            }
            val functionLocals = LinkedHashMap<SyntaxNode, FieldMembers>()
            for ((function, list) in localGroups) functionLocals[function] = indexFields(list)

            val duplicates = computeDuplicates(declarations)

            return FileAnalysis(
                file = file,
                declarations = declarations,
                declarationsByNode = declarationsByNode,
                declarationsByName = declarationsByName.mapValues { it.value.toList() },
                identifiers = identifiers,
                macros = macros,
                macrosByName = macrosByName.mapValues { it.value.toList() },
                defineNodes = defineNodes,
                includeNodes = includeNodes,
                includes = includes,
                importNodes = importNodes,
                imports = imports,
                exports = exports.mapValues { it.value.toList() },
                fieldsByContainer = fieldsByContainer,
                functionLocals = functionLocals,
                allFields = indexFields(allFields),
                duplicates = duplicates,
            )
        }

        private fun computeDuplicates(declarations: List<Decl>): List<Decl> {
            // ImHex keeps type names, function names and value names in separate
            // namespaces (e.g. `CFHEADER CFHEADER @ 0;`), and enum entries may
            // intentionally reuse a label for several numeric values.
            fun namespaceOf(decl: Decl): String? = when (decl.type) {
                in TYPE_DECLARATION_TYPES -> "type"
                "function_declaration" -> "function"
                "enum_entry" -> null
                else -> "value"
            }
            val groups = LinkedHashMap<Triple<SyntaxNode?, String, String>, MutableList<Decl>>()
            for (decl in declarations) {
                if (decl.type == "namespace_declaration") continue
                if (isForwardUsingDeclaration(decl)) continue
                val namespace = namespaceOf(decl) ?: continue
                var scope = duplicateScopeOf(decl) ?: decl.node.parent
                if (decl.type == "template_parameter") {
                    // Template parameters of `using` aliases belong to that alias, even though
                    // `using_declaration` is not a lexical scope in its own right.
                    val owner = decl.node.parent?.parent
                    if (owner != null && owner.type == "using_declaration") scope = owner
                }
                groups.getOrPut(Triple(scope, namespace, decl.name)) { ArrayList() }.add(decl)
            }
            val duplicates = ArrayList<Decl>()
            for (group in groups.values) {
                if (group.size < 2) continue
                val sorted = group.sortedBy { it.nameNode.startByte }
                duplicates.addAll(sorted.drop(1))
            }
            return duplicates.sortedBy { it.nameNode.startByte }
        }

        /**
         * Scope used for duplicate-declaration checks. Matching the resolver's
         * lexical scopes, with one addition: the two branches of an `if`/`else`
         * (or a blockless `while` body) are mutually exclusive, so declarations
         * with the same name in separate branches are not duplicates.
         */
        private fun duplicateScopeOf(decl: Decl): SyntaxNode? {
            var current = decl.node.parent
            while (current != null) {
                if (isScopeNode(current)) return current
                val parent = current.parent ?: return current
                if (parent.type == "if_statement" &&
                    (current.fieldName == "consequence" || current.fieldName == "alternative")
                ) {
                    return current
                }
                if (parent.type == "while_statement" && current.fieldName == "body") {
                    return current
                }
                current = parent
            }
            return null
        }

        private fun declarationInfo(
            file: HexpatFile,
            node: SyntaxNode,
        ): DeclarationNameInfo? {
            if (node.type == "namespace_declaration") {
                val nameField = node.childByFieldName("name") ?: return null
                if (nameField.type == "qualified_identifier") {
                    val ids = nameField.children.filter { it.type == "identifier" }
                    if (ids.isEmpty()) return null
                    val last = ids.last()
                    return DeclarationNameInfo(
                        name = file.textOf(last),
                        nameNode = last,
                        qualifiedName = ids.joinToString("::") { file.textOf(it) },
                    )
                }
                if (nameField.type == "identifier") {
                    val name = file.textOf(nameField)
                    return DeclarationNameInfo(name, nameField, name)
                }
                return null
            }
            val id = node.childByFieldName("name") ?: return null
            if (id.type != "identifier") return null
            return DeclarationNameInfo(file.textOf(id), id, null)
        }

        private data class DeclarationNameInfo(
            val name: String,
            val nameNode: SyntaxNode,
            val qualifiedName: String?,
        )
    }
}
