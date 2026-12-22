package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.Diagnostic
import cn.enaium.lsp.model.DiagnosticCode
import cn.enaium.lsp.model.DiagnosticSeverity
import cn.enaium.lsp.model.Documentation
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode
import cn.enaium.hexpat.lsp.workspace.Workspace

object DiagnosticCodes {
    const val SYNTAX_ERROR = "syntax-error"
    const val UNRESOLVED_REFERENCE = "unresolved-reference"
    const val UNRESOLVED_INCLUDE = "unresolved-include"
    const val UNRESOLVED_IMPORT = "unresolved-import"
    const val MALFORMED_INCLUDE = "malformed-include"
    const val MALFORMED_IMPORT = "malformed-import"
    const val MALFORMED_DEFINE = "malformed-define"
    const val DUPLICATE_DECLARATION = "duplicate-declaration"
}

/**
 * Builds LSP diagnostics for a file: tree-sitter syntax errors, unresolved
 * include/import targets, malformed directives, unresolved references and
 * duplicate declarations.
 */
object HexpatDiagnostics {
    private const val MAX_UNRESOLVED = 500
    private const val MAX_SYNTAX = 100

    fun build(workspace: Workspace, file: HexpatFile): List<Diagnostic> {
        val source = file.source
        val resolver = workspace.resolver
        val analysis = file.analysis
        val diagnostics = ArrayList<Diagnostic>()
        val seen = HashSet<String>()

        fun add(
            startByte: Int,
            endByte: Int,
            severity: Int,
            code: String,
            message: String,
        ) {
            val start = startByte.coerceIn(0, source.byteLength)
            val end = endByte.coerceIn(start, source.byteLength)
            val range = source.byteRange(start, end)
            val key = "${range.start.line}:${range.start.character}:${range.end.line}:${range.end.character}:$code:$message"
            if (!seen.add(key)) return
            diagnostics.add(
                Diagnostic(
                    range = range,
                    severity = severity,
                    code = DiagnosticCode.StringValue(code),
                    source = "hexpat",
                    message = Documentation.StringValue(message),
                )
            )
        }

        // Tree-sitter syntax errors and missing tokens.
        for (issue in file.syntaxIssues.take(MAX_SYNTAX)) {
            add(
                startByte = issue.startByte,
                endByte = issue.endByte,
                severity = DiagnosticSeverity.Error,
                code = DiagnosticCodes.SYNTAX_ERROR,
                message = issue.message,
            )
        }

        // Includes.
        for (node in analysis.includeNodes) {
            val parsed = HexpatParsing.parseIncludeDirective(file.textOf(node))
            if (parsed == null) {
                add(
                    node.startByte,
                    node.endByte,
                    DiagnosticSeverity.Warning,
                    DiagnosticCodes.MALFORMED_INCLUDE,
                    "Malformed include directive",
                )
                continue
            }
            val target = workspace.resolveFile(file, parsed.path, dotted = false, relativeFirst = !parsed.angle)
            if (target == null) {
                val baseChar = source.charOffsetOfByte(node.startByte)
                val startByte = source.byteOffsetOfChar(baseChar + parsed.pathStart)
                val endByte = source.byteOffsetOfChar(baseChar + parsed.pathEnd)
                add(
                    startByte,
                    endByte,
                    DiagnosticSeverity.Warning,
                    DiagnosticCodes.UNRESOLVED_INCLUDE,
                    "Cannot resolve include '${parsed.path}'",
                )
            }
        }

        // Imports.
        for (node in analysis.importNodes) {
            val parsed = HexpatParsing.parseImportDeclaration(file.textOf(node))
            if (parsed == null) {
                add(
                    node.startByte,
                    node.endByte,
                    DiagnosticSeverity.Warning,
                    DiagnosticCodes.MALFORMED_IMPORT,
                    "Malformed import directive",
                )
                continue
            }
            val target = workspace.resolveFile(
                file,
                parsed.path,
                dotted = !parsed.pathIsString,
                relativeFirst = true,
            )
            if (target == null) {
                val baseChar = source.charOffsetOfByte(node.startByte)
                val range = if (parsed.pathRanges.isNotEmpty()) {
                    val first = parsed.pathRanges.first()
                    val last = parsed.pathRanges.last()
                    source.byteOffsetOfChar(baseChar + first.first) to
                        source.byteOffsetOfChar(baseChar + last.last + 1)
                } else {
                    node.startByte to node.endByte
                }
                add(
                    range.first,
                    range.second,
                    DiagnosticSeverity.Warning,
                    DiagnosticCodes.UNRESOLVED_IMPORT,
                    "Cannot resolve import '${parsed.path}'",
                )
            }
        }

        // Defines.
        for (node in analysis.defineNodes) {
            if (HexpatParsing.parseMacroDefinition(file.textOf(node)) == null) {
                add(
                    node.startByte,
                    node.endByte,
                    DiagnosticSeverity.Warning,
                    DiagnosticCodes.MALFORMED_DEFINE,
                    "Malformed #define directive",
                )
            }
        }

        // Unresolved references.
        var unresolvedCount = 0
        for (identifier in analysis.identifiers) {
            if (unresolvedCount >= MAX_UNRESOLVED) break
            if (!resolver.isReferenceIdentifier(identifier)) continue
            if (hasImportAncestor(identifier)) continue
            if (isBuiltinNamespaceIdentifier(file, identifier)) continue
            if (resolver.resolve(identifier, file) != null) continue
            if (resolver.isDynamicMemberAccess(identifier, file)) continue
            add(
                identifier.startByte,
                identifier.endByte,
                DiagnosticSeverity.Warning,
                DiagnosticCodes.UNRESOLVED_REFERENCE,
                "Unresolved reference '${file.textOf(identifier)}'",
            )
            unresolvedCount++
        }

        // Duplicate declarations in the same lexical scope.
        for (duplicate in analysis.duplicates) {
            add(
                duplicate.nameNode.startByte,
                duplicate.nameNode.endByte,
                DiagnosticSeverity.Warning,
                DiagnosticCodes.DUPLICATE_DECLARATION,
                "Duplicate declaration '${duplicate.name}'",
            )
        }

        return diagnostics.sortedWith(
            compareBy<Diagnostic> { it.range.start.line }
                .thenBy { it.range.start.character }
                .thenBy { it.range.end.line }
                .thenBy { it.range.end.character }
        )
    }

    private fun isBuiltinNamespaceIdentifier(file: HexpatFile, identifier: SyntaxNode): Boolean {
        val parent = identifier.parent ?: return false
        if (parent.type != "qualified_identifier") return false
        val first = parent.children.firstOrNull { it.type == "identifier" } ?: return false
        return file.textOf(first) == Resolver.BUILTIN_NAMESPACE
    }

    private fun hasImportAncestor(element: SyntaxNode): Boolean {
        var current = element.parent
        var depth = 0
        while (current != null && depth < 8) {
            if (current.type == "import_declaration") return true
            current = current.parent
            depth++
        }
        return false
    }
}
