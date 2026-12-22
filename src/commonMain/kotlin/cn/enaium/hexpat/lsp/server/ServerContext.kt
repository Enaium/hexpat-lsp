package cn.enaium.hexpat.lsp.server

import cn.enaium.lsp.LanguageClient
import cn.enaium.lsp.model.PublishDiagnosticsParams
import cn.enaium.hexpat.lsp.analysis.CompletionEngine
import cn.enaium.hexpat.lsp.analysis.HexpatDiagnostics
import cn.enaium.hexpat.lsp.analysis.Navigation
import cn.enaium.hexpat.lsp.analysis.SemanticTokens
import cn.enaium.hexpat.lsp.analysis.SignatureInfo
import cn.enaium.hexpat.lsp.analysis.WorkspaceSymbols
import cn.enaium.hexpat.lsp.workspace.OpenDocument
import cn.enaium.hexpat.lsp.workspace.Workspace

/** Shared server state and feature engines. */
class ServerContext(
    val workspace: Workspace,
) {
    var client: LanguageClient? = null
    var shutdownRequested: Boolean = false
    var hierarchicalDocumentSymbols: Boolean = false

    val navigation: Navigation = Navigation(workspace)
    val completion: CompletionEngine = CompletionEngine(workspace)
    val signatureInfo: SignatureInfo = SignatureInfo(workspace)
    val semanticTokens: SemanticTokens = SemanticTokens(workspace)
    val workspaceSymbols: WorkspaceSymbols = WorkspaceSymbols(workspace)

    fun publishDiagnostics(document: OpenDocument) {
        val diagnostics = HexpatDiagnostics.build(workspace, document.parsed)
        client?.publishDiagnostics(
            PublishDiagnosticsParams(
                uri = document.uri,
                diagnostics = diagnostics,
                version = document.version,
            )
        )
    }

    fun publishAllOpen(priorityUri: String? = null) {
        val documents = workspace.openDocuments()
        for (document in documents) {
            if (document.uri != priorityUri) publishDiagnostics(document)
        }
        if (priorityUri != null) {
            documents.firstOrNull { it.uri == priorityUri }?.let(::publishDiagnostics)
        }
    }

    fun clearDiagnostics(uri: String) {
        client?.publishDiagnostics(PublishDiagnosticsParams(uri = uri, diagnostics = emptyList()))
    }
}
