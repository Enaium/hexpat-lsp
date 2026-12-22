package cn.enaium.hexpat.lsp.server

import cn.enaium.lsp.WorkspaceService
import cn.enaium.lsp.model.CreateFilesParams
import cn.enaium.lsp.model.DeleteFilesParams
import cn.enaium.lsp.model.DidChangeConfigurationParams
import cn.enaium.lsp.model.DidChangeWatchedFilesParams
import cn.enaium.lsp.model.DidChangeWorkspaceFoldersParams
import cn.enaium.lsp.model.ExecuteCommandParams
import cn.enaium.lsp.model.FileChangeType
import cn.enaium.lsp.model.RenameFilesParams
import cn.enaium.lsp.model.WorkspaceEdit
import cn.enaium.lsp.model.WorkspaceSymbolParams
import cn.enaium.lsp.model.WorkspaceSymbolResult
import cn.enaium.hexpat.lsp.analysis.HexpatCodeActions
import cn.enaium.hexpat.lsp.protocol.FileUris
import cn.enaium.hexpat.lsp.protocol.normalizePath
import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.workspace.ServerConfig
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Handles all workspace requests and notifications. */
class HexpatWorkspaceService(
    private val context: ServerContext,
) : WorkspaceService {
    private val workspace get() = context.workspace

    override fun executeCommand(params: ExecuteCommandParams): JsonElement? {
        if (params.command != HexpatCodeActions.COMMAND_CREATE_FILE) return null
        val arguments = params.arguments ?: return JsonPrimitive(false)
        val uri = (arguments.getOrNull(0) as? JsonPrimitive)?.contentOrNull ?: return JsonPrimitive(false)
        val rawPath = (arguments.getOrNull(1) as? JsonPrimitive)?.contentOrNull ?: return JsonPrimitive(false)
        val dotted = (arguments.getOrNull(2) as? JsonPrimitive)?.booleanOrNull ?: false
        val created = HexpatCodeActions.executeCreateFile(workspace, uri, rawPath, dotted)
        if (created) context.publishAllOpen()
        return JsonPrimitive(created)
    }

    override fun symbol(params: WorkspaceSymbolParams): WorkspaceSymbolResult? =
        context.workspaceSymbols.search(params.query)

    override fun didChangeConfiguration(params: DidChangeConfigurationParams) {
        val includePaths = ServerConfig.parseIncludePaths(params.settings) ?: return
        workspace.setConfig(workspace.config.withIncludePaths(includePaths))
        workspace.invalidateDependencies()
        context.publishAllOpen()
    }

    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        workspace.onWatchedFilesChanged(params.changes.map { it.uri to it.type })
        context.publishAllOpen()
    }

    override fun didChangeWorkspaceFolders(params: DidChangeWorkspaceFoldersParams) {
        val current = workspace.roots.toMutableList()
        val removed = params.event.removed.mapNotNull { FileUris.uriToPath(it.uri)?.let(::normalizePath) }
        current.removeAll { root -> removed.any { pathKey(it) == pathKey(root) } }
        for (added in params.event.added) {
            val path = FileUris.uriToPath(added.uri)?.let(::normalizePath) ?: continue
            if (current.none { pathKey(it) == pathKey(path) }) current.add(path)
        }
        workspace.setRoots(current)
        workspace.invalidateWorkspaceFiles()
        workspace.invalidateDependencies()
        context.publishAllOpen()
    }

    override fun didCreateFiles(params: CreateFilesParams) {
        workspace.onWatchedFilesChanged(params.files.map { it.uri to FileChangeType.Created })
        context.publishAllOpen()
    }

    override fun didRenameFiles(params: RenameFilesParams) {
        val changes = ArrayList<Pair<String, Int>>()
        for (file in params.files) {
            changes.add(file.oldUri to FileChangeType.Deleted)
            changes.add(file.newUri to FileChangeType.Created)
        }
        workspace.onWatchedFilesChanged(changes)
        context.publishAllOpen()
    }

    override fun didDeleteFiles(params: DeleteFilesParams) {
        workspace.onWatchedFilesChanged(params.files.map { it.uri to FileChangeType.Deleted })
        context.publishAllOpen()
    }

    override fun willCreateFiles(params: CreateFilesParams): WorkspaceEdit? = null

    override fun willRenameFiles(params: RenameFilesParams): WorkspaceEdit? = null

    override fun willDeleteFiles(params: DeleteFilesParams): WorkspaceEdit? = null
}
