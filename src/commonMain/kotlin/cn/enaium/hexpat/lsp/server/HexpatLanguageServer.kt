package cn.enaium.hexpat.lsp.server

import cn.enaium.lsp.LanguageClient
import cn.enaium.lsp.LanguageServer
import cn.enaium.lsp.TextDocumentService
import cn.enaium.lsp.WorkspaceService
import cn.enaium.lsp.model.BooleanOrDelta
import cn.enaium.lsp.model.BooleanOrRaw
import cn.enaium.lsp.model.CodeActionKind
import cn.enaium.lsp.model.CodeActionOptions
import cn.enaium.lsp.model.CodeActionProvider
import cn.enaium.lsp.model.CompletionOptions
import cn.enaium.lsp.model.DeclarationProvider
import cn.enaium.lsp.model.DefinitionProvider
import cn.enaium.lsp.model.DocumentFormattingProvider
import cn.enaium.lsp.model.DocumentHighlightProvider
import cn.enaium.lsp.model.DocumentLinkOptions
import cn.enaium.lsp.model.DocumentSymbolProvider
import cn.enaium.lsp.model.ExecuteCommandOptions
import cn.enaium.lsp.model.FileOperationFilter
import cn.enaium.lsp.model.FileOperationOptions
import cn.enaium.lsp.model.FileOperationPattern
import cn.enaium.lsp.model.FileOperationRegistrationOptions
import cn.enaium.lsp.model.FoldingRangeProvider
import cn.enaium.lsp.model.HoverProvider
import cn.enaium.lsp.model.InitializeParams
import cn.enaium.lsp.model.InitializeResult
import cn.enaium.lsp.model.PositionEncodingKind
import cn.enaium.lsp.model.ReferencesProvider
import cn.enaium.lsp.model.RenameOptions
import cn.enaium.lsp.model.RenameProvider
import cn.enaium.lsp.model.Save
import cn.enaium.lsp.model.SaveOptions
import cn.enaium.lsp.model.SelectionRangeProvider
import cn.enaium.lsp.model.SemanticTokensWithRegistrationOptions
import cn.enaium.lsp.model.ServerCapabilities
import cn.enaium.lsp.model.ServerInfo
import cn.enaium.lsp.model.SignatureHelpOptions
import cn.enaium.lsp.model.StringOrBoolean
import cn.enaium.lsp.model.TextDocumentSync
import cn.enaium.lsp.model.TextDocumentSyncKind
import cn.enaium.lsp.model.TextDocumentSyncOptions
import cn.enaium.lsp.model.TypeDefinitionProvider
import cn.enaium.lsp.model.WorkspaceFoldersOptions
import cn.enaium.lsp.model.WorkspaceServerCapabilities
import cn.enaium.lsp.model.WorkspaceSymbolProvider
import cn.enaium.hexpat.lsp.analysis.HexpatCodeActions
import cn.enaium.hexpat.lsp.platform.platformCwd
import cn.enaium.hexpat.lsp.protocol.FileUris
import cn.enaium.hexpat.lsp.protocol.isAbsolutePath
import cn.enaium.hexpat.lsp.protocol.normalizePath
import cn.enaium.hexpat.lsp.workspace.ServerConfig
import cn.enaium.hexpat.lsp.workspace.Workspace
import kotlin.system.exitProcess

/** ImHex Pattern Language language server. */
class HexpatLanguageServer(
    val context: ServerContext,
) : LanguageServer {
    constructor(workspace: Workspace = Workspace()) : this(ServerContext(workspace))

    private val textService = HexpatTextDocumentService(context)
    private val workspaceService = HexpatWorkspaceService(context)

    fun attachClient(client: LanguageClient) {
        context.client = client
    }

    override fun initialize(params: InitializeParams): InitializeResult {
        val roots = ArrayList<String>()
        params.workspaceFolders?.forEach { folder ->
            FileUris.uriToPath(folder.uri)?.let { roots.add(normalizePath(it)) }
        }
        if (roots.isEmpty()) {
            params.rootUri?.let { uri -> FileUris.uriToPath(uri)?.let { roots.add(normalizePath(it)) } }
            val rootPath = params.rootPath
            if (roots.isEmpty() && !rootPath.isNullOrBlank()) {
                roots.add(if (isAbsolutePath(rootPath)) normalizePath(rootPath) else normalizePath(rootPath, platformCwd()))
            }
        }
        context.workspace.setRoots(roots)

        ServerConfig.parseIncludePaths(params.initializationOptions)?.let { includePaths ->
            context.workspace.setConfig(context.workspace.config.withIncludePaths(includePaths))
        }
        context.hierarchicalDocumentSymbols =
            params.capabilities.textDocument?.documentSymbol?.hierarchicalDocumentSymbolSupport == true

        return InitializeResult(
            capabilities = capabilities(),
            serverInfo = ServerInfo(name = SERVER_NAME, version = SERVER_VERSION),
        )
    }

    override fun shutdown(): Any? {
        context.shutdownRequested = true
        return null
    }

    override fun exit() {
        exitProcess(if (context.shutdownRequested) 0 else 1)
    }

    override fun textDocumentService(): TextDocumentService = textService

    override fun workspaceService(): WorkspaceService = workspaceService

    override fun windowService(): cn.enaium.lsp.WindowService? = null

    private fun capabilities(): ServerCapabilities = ServerCapabilities(
        positionEncoding = PositionEncodingKind.Utf16,
        textDocumentSync = TextDocumentSync.Options(
            TextDocumentSyncOptions(
                openClose = true,
                change = TextDocumentSyncKind.Full,
                save = Save.Options(SaveOptions(includeText = true)),
            )
        ),
        hoverProvider = HoverProvider.Enabled(true),
        completionProvider = CompletionOptions(
            resolveProvider = true,
            triggerCharacters = listOf(".", ":", "/", "\\", "\"", "<"),
        ),
        signatureHelpProvider = SignatureHelpOptions(
            triggerCharacters = listOf("(", ","),
            retriggerCharacters = listOf(","),
        ),
        definitionProvider = DefinitionProvider.Enabled(true),
        typeDefinitionProvider = TypeDefinitionProvider.Enabled(true),
        referencesProvider = ReferencesProvider.Enabled(true),
        documentHighlightProvider = DocumentHighlightProvider.Enabled(true),
        documentSymbolProvider = DocumentSymbolProvider.Enabled(true),
        workspaceSymbolProvider = WorkspaceSymbolProvider.Enabled(true),
        codeActionProvider = CodeActionProvider.Options(
            CodeActionOptions(
                codeActionKinds = listOf(CodeActionKind.QuickFix),
                resolveProvider = false,
            )
        ),
        documentFormattingProvider = DocumentFormattingProvider.Enabled(true),
        renameProvider = RenameProvider.Options(RenameOptions(prepareProvider = true)),
        documentLinkProvider = DocumentLinkOptions(resolveProvider = false),
        foldingRangeProvider = FoldingRangeProvider.Enabled(true),
        declarationProvider = DeclarationProvider.Enabled(true),
        executeCommandProvider = ExecuteCommandOptions(
            commands = listOf(HexpatCodeActions.COMMAND_CREATE_FILE),
        ),
        workspace = WorkspaceServerCapabilities(
            workspaceFolders = WorkspaceFoldersOptions(
                supported = true,
                changeNotifications = StringOrBoolean.BooleanValue(true),
            ),
            fileOperations = FileOperationOptions(
                didCreate = fileOperationRegistration,
                didRename = fileOperationRegistration,
                didDelete = fileOperationRegistration,
            ),
        ),
        selectionRangeProvider = SelectionRangeProvider.Enabled(true),
        semanticTokensProvider = SemanticTokensWithRegistrationOptions(
            legend = context.semanticTokens.legend(),
            range = BooleanOrRaw.Enabled(true),
            full = BooleanOrDelta.Enabled(true),
        ),
    )

    companion object {
        const val SERVER_NAME = "hexpat-lsp"
        const val SERVER_VERSION = "1.0.0"

        private val fileOperationRegistration: FileOperationRegistrationOptions by lazy {
            FileOperationRegistrationOptions(
                filters = listOf("**/*.hexpat", "**/*.pat", "**/*.hexinc").map { glob ->
                    FileOperationFilter(
                        pattern = FileOperationPattern(glob = glob),
                        scheme = "file",
                    )
                }
            )
        }
    }
}
