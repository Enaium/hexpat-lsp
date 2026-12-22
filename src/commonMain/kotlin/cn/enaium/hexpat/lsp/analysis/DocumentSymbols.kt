package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.DocumentSymbol
import cn.enaium.lsp.model.SymbolKind
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode

/** Builds the hierarchical outline (structure view) for a hexpat document. */
object DocumentSymbols {
    private val SKIPPED = setOf(
        "parameter",
        "template_parameter",
        "parameter_list",
    )

    fun compute(file: HexpatFile): List<DocumentSymbol> =
        collectChildren(file, file.root).map { toDocumentSymbol(file, it) }

    private fun collectChildren(file: HexpatFile, root: SyntaxNode): List<Decl> {
        if (root.type == "function_declaration") return emptyList()
        val result = ArrayList<Decl>()
        fun visit(current: SyntaxNode) {
            for (child in current.children) {
                if (child.type == "comment") continue
                val decl = file.analysis.declarationOf(child)
                if (decl != null) {
                    if (decl.type !in SKIPPED) result.add(decl)
                } else if (child.children.isNotEmpty()) {
                    visit(child)
                }
            }
        }
        visit(root)
        return result.sortedBy { it.node.startByte }
    }

    private fun toDocumentSymbol(file: HexpatFile, decl: Decl): DocumentSymbol {
        val source = file.source
        val children = collectChildren(file, decl.node)
        return DocumentSymbol(
            name = if (decl.type == "namespace_declaration") decl.qualifiedName ?: decl.name else decl.name,
            kind = symbolKind(decl),
            range = source.byteRange(decl.node.startByte, decl.node.endByte),
            selectionRange = source.byteRange(decl.nameNode.startByte, decl.nameNode.endByte),
            detail = detail(decl),
            children = if (children.isEmpty()) null else children.map { toDocumentSymbol(file, it) },
        )
    }

    fun symbolKind(decl: Decl): Int = when (decl.type) {
        "function_declaration" -> SymbolKind.Function
        "struct_declaration", "union_declaration", "bitfield_declaration" -> SymbolKind.Struct
        "enum_declaration" -> SymbolKind.Enum
        "enum_entry" -> SymbolKind.EnumMember
        "using_declaration" -> SymbolKind.Class
        "namespace_declaration" -> SymbolKind.Namespace
        "variable_declarator", "pointer_declarator" ->
            if (isFieldDeclaration(decl)) SymbolKind.Field else SymbolKind.Variable

        "bitfield_field" -> SymbolKind.Field
        "template_parameter" -> SymbolKind.TypeParameter
        "parameter" -> SymbolKind.Variable
        else -> SymbolKind.Variable
    }

    fun detail(decl: Decl): String = when (decl.type) {
        "function_declaration" -> "function"
        "struct_declaration" -> "struct"
        "union_declaration" -> "union"
        "enum_declaration" -> "enum"
        "enum_entry" -> "enumerator"
        "bitfield_declaration" -> "bitfield"
        "using_declaration" -> "type alias"
        "namespace_declaration" -> "namespace"
        "bitfield_field" -> "field"
        "template_parameter" -> "type"
        "parameter" -> "parameter"
        "variable_declarator", "pointer_declarator" ->
            if (isFieldDeclaration(decl)) "field" else "variable"

        else -> decl.type.substringBefore('_')
    }
}
