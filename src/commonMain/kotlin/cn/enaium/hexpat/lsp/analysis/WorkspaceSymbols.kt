package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.Location
import cn.enaium.lsp.model.SymbolLocation
import cn.enaium.lsp.model.WorkspaceSymbol
import cn.enaium.lsp.model.WorkspaceSymbolResult
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.workspace.Workspace

/** Searches exported declarations across open, imported and workspace files. */
class WorkspaceSymbols(private val workspace: Workspace) {
    fun search(query: String): WorkspaceSymbolResult {
        val files = LinkedHashMap<String, HexpatFile>()
        fun add(file: HexpatFile) {
            val key = workspace.fileKey(file)
            if (!files.containsKey(key)) files[key] = file
        }
        for (doc in workspace.openDocuments()) add(doc.parsed)
        for (path in workspace.workspaceFiles()) {
            workspace.parsedForPath(path)?.let(::add)
        }

        val symbols = ArrayList<WorkspaceSymbol>()
        val needle = query.trim()
        for (file in files.values) {
            val analysis = file.analysis
            for (decl in analysis.declarations) {
                if (symbols.size >= MAX_RESULTS) break
                if (!isVisibleExport(decl)) continue
                if (needle.isNotEmpty() &&
                    !decl.name.contains(needle, ignoreCase = true) &&
                    decl.qualifiedName?.contains(needle, ignoreCase = true) != true
                ) {
                    continue
                }
                val location = Location(
                    uri = file.source.uri,
                    range = file.source.byteRange(decl.nameNode.startByte, decl.nameNode.endByte),
                )
                symbols.add(
                    WorkspaceSymbol(
                        name = decl.name,
                        kind = DocumentSymbols.symbolKind(decl),
                        location = SymbolLocation.LocationValue(location),
                        containerName = containerName(decl),
                    )
                )
            }
        }
        return WorkspaceSymbolResult.Symbols(symbols)
    }

    private fun containerName(decl: Decl): String? {
        var current = decl.node.parent
        while (current != null) {
            val ancestor = decl.file.analysis.declarationOf(current)
            if (ancestor != null && ancestor.type in DECLARATION_TYPES) {
                return if (ancestor.type == "namespace_declaration") {
                    ancestor.qualifiedName ?: ancestor.name
                } else {
                    ancestor.name
                }
            }
            current = current.parent
        }
        return null
    }

    companion object {
        private const val MAX_RESULTS = 500
    }
}
