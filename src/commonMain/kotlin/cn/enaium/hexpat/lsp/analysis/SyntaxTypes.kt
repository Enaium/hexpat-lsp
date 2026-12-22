package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.syntax.SyntaxNode

/** Declaration elements that also open a lexical scope. */
val NAMED_SCOPE_DECLARATION_TYPES: Set<String> = setOf(
    "function_declaration",
    "struct_declaration",
    "union_declaration",
    "enum_declaration",
    "bitfield_declaration",
    "namespace_declaration",
    "using_declaration",
)

/** Scope elements that are not named declarations. */
val NON_NAMED_SCOPE_TYPES: Set<String> = setOf(
    "program",
    "block",
    "for_statement",
    "match_case",
)

val SCOPE_NODE_TYPES: Set<String> = NAMED_SCOPE_DECLARATION_TYPES + NON_NAMED_SCOPE_TYPES

/** Node types that introduce a named declaration captured by [Decl]. */
val DECLARATION_TYPES: Set<String> = NAMED_SCOPE_DECLARATION_TYPES + setOf(
    "using_declaration",
    "variable_declarator",
    "pointer_declarator",
    "enum_entry",
    "parameter",
    "bitfield_field",
    "template_parameter",
)

/** Node types of type declarations and aliases. */
val TYPE_DECLARATION_TYPES: Set<String> = setOf(
    "struct_declaration",
    "union_declaration",
    "enum_declaration",
    "bitfield_declaration",
    "using_declaration",
)

/** Type declarations and template parameters usable in type position. */
fun isTypeLikeDeclaration(declaration: Decl): Boolean =
    declaration.type in TYPE_DECLARATION_TYPES || declaration.type == "template_parameter"

/** Declaration nodes whose body block declares struct/union/bitfield fields. */
val FIELD_CONTAINER_TYPES: Set<String> = setOf(
    "struct_declaration",
    "union_declaration",
    "bitfield_declaration",
)

/** Declaration node types that represent fields of a struct, union or bitfield. */
val FIELD_DECLARATION_TYPES: Set<String> = setOf(
    "variable_declarator",
    "pointer_declarator",
    "bitfield_field",
)

/** Parent node types whose identifier children are names, not references. */
val NON_REFERENCE_NAME_PARENTS: Set<String> = setOf(
    "attribute_item",
    "import_declaration",
    "macro_statement",
)

val QUALIFIED_NAME_PARENTS: Set<String> = setOf(
    "namespace_declaration",
    "attribute_item",
    "import_declaration",
)

val BUILTIN_TYPE_NAMES: Set<String> = setOf(
    "auto", "any", "u8", "u16", "u24", "u32", "u48", "u64", "u96", "u128",
    "s8", "s16", "s24", "s32", "s48", "s64", "s96", "s128",
    "float", "double", "bool", "char", "char16", "str",
)

val KNOWN_EXTENSIONS: List<String> = listOf(".hexpat", ".pat", ".hexinc")

/** Returns the nearest enclosing scope of [node]'s parent (matching the IntelliJ plugin). */
fun owningScope(node: SyntaxNode): SyntaxNode? {
    var current = node.parent
    while (current != null) {
        if (current.type in SCOPE_NODE_TYPES) return current
        current = current.parent
    }
    return null
}

fun isScopeNode(node: SyntaxNode): Boolean = node.type in SCOPE_NODE_TYPES

/** True when the declaration lives only inside a private local/field scope. */
fun isVisibleExport(decl: Decl): Boolean {
    val scope = owningScope(decl.node)
    if (scope == null) {
        val parent = decl.node.parent ?: return false
        return parent.type == "program"
    }
    if (scope.type == "program") return true
    return scope.type == "block" && scope.parent?.type == "namespace_declaration"
}

fun matchesName(decl: Decl, name: String): Boolean {
    if (decl.name != name) return false
    // A multi-segment namespace (e.g. `namespace std::core`) exposes its full
    // qualified prefix, not its terminal segment as an unqualified symbol.
    if (decl.type == "namespace_declaration") {
        val qualified = decl.qualifiedName ?: return true
        return qualified.split("::").count { it.isNotEmpty() } <= 1
    }
    return true
}

/**
 * Nearest enclosing type declaration that owns [node] as a field. Conditional
 * blocks (if/match/for) inside a struct do not hide its fields from member
 * lookup, while nested type/function declarations do.
 */
fun enclosingFieldContainer(node: SyntaxNode): SyntaxNode? {
    var current = node.parent
    while (current != null) {
        if (current.type in NAMED_SCOPE_DECLARATION_TYPES) {
            return current.takeIf { it.type in FIELD_CONTAINER_TYPES }
        }
        current = current.parent
    }
    return null
}

/** True when [decl] is a field inside a struct, union or bitfield body (including conditionals). */
fun isFieldDeclaration(decl: Decl): Boolean {
    if (decl.type !in FIELD_DECLARATION_TYPES) return false
    return enclosingFieldContainer(decl.node) != null
}

/** True for an opaque forward declaration such as `using FText;`. */
fun isForwardUsingDeclaration(decl: Decl): Boolean =
    decl.type == "using_declaration" && decl.node.childByFieldName("type") == null

/** True for variables declared at file or namespace scope. */
fun isGlobalDeclaration(decl: Decl): Boolean {
    val scope = owningScope(decl.node) ?: return false
    if (scope.type == "program") return true
    return scope.type == "block" && scope.parent?.type == "namespace_declaration"
}
