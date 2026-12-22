package cn.enaium.hexpat.lsp.server

import cn.enaium.lsp.TextDocumentService
import cn.enaium.lsp.model.CodeActionParams
import cn.enaium.lsp.model.CodeActionResult
import cn.enaium.lsp.model.CompletionItem
import cn.enaium.lsp.model.CompletionParams
import cn.enaium.lsp.model.CompletionResult
import cn.enaium.lsp.model.DeclarationParams
import cn.enaium.lsp.model.DefinitionParams
import cn.enaium.lsp.model.DidChangeTextDocumentParams
import cn.enaium.lsp.model.DidCloseTextDocumentParams
import cn.enaium.lsp.model.DidOpenTextDocumentParams
import cn.enaium.lsp.model.DidSaveTextDocumentParams
import cn.enaium.lsp.model.DocumentFormattingParams
import cn.enaium.lsp.model.DocumentHighlight
import cn.enaium.lsp.model.DocumentHighlightParams
import cn.enaium.lsp.model.DocumentLink
import cn.enaium.lsp.model.DocumentLinkParams
import cn.enaium.lsp.model.DocumentSymbol
import cn.enaium.lsp.model.DocumentSymbolParams
import cn.enaium.lsp.model.DocumentSymbolResult
import cn.enaium.lsp.model.Documentation
import cn.enaium.lsp.model.FoldingRange
import cn.enaium.lsp.model.FoldingRangeRequestParams
import cn.enaium.lsp.model.Hover
import cn.enaium.lsp.model.HoverParams
import cn.enaium.lsp.model.Location
import cn.enaium.lsp.model.LocationResult
import cn.enaium.lsp.model.MarkupContent
import cn.enaium.lsp.model.MarkupKind
import cn.enaium.lsp.model.ParameterInformation
import cn.enaium.lsp.model.ParameterLabel
import cn.enaium.lsp.model.Position
import cn.enaium.lsp.model.PrepareRenameParams
import cn.enaium.lsp.model.PrepareRenameResultEither
import cn.enaium.lsp.model.Range
import cn.enaium.lsp.model.ReferenceParams
import cn.enaium.lsp.model.RenameParams
import cn.enaium.lsp.model.SelectionRange
import cn.enaium.lsp.model.SelectionRangeParams
import cn.enaium.lsp.model.SemanticTokens
import cn.enaium.lsp.model.SemanticTokensDeltaParams
import cn.enaium.lsp.model.SemanticTokensParams
import cn.enaium.lsp.model.SemanticTokensRangeParams
import cn.enaium.lsp.model.SemanticTokensResult
import cn.enaium.lsp.model.SignatureHelp
import cn.enaium.lsp.model.SignatureHelpParams
import cn.enaium.lsp.model.SignatureInformation
import cn.enaium.lsp.model.SymbolInformation
import cn.enaium.lsp.model.TextEdit
import cn.enaium.lsp.model.TypeDefinitionParams
import cn.enaium.lsp.model.WorkspaceEdit
import cn.enaium.hexpat.lsp.analysis.DocComments
import cn.enaium.hexpat.lsp.analysis.DocumentSymbols
import cn.enaium.hexpat.lsp.analysis.FoldingRanges
import cn.enaium.hexpat.lsp.analysis.Formatter
import cn.enaium.hexpat.lsp.analysis.HexpatCodeActions
import cn.enaium.hexpat.lsp.analysis.SelectionRangeResult
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.workspace.Workspace

/** Handles all text document requests and notifications. */
class HexpatTextDocumentService(
    private val context: ServerContext,
) : TextDocumentService {
    private val workspace: Workspace get() = context.workspace

    private fun parsedFile(uri: String): HexpatFile? = workspace.parsedForUri(uri)

    // ------------------------------------------------------------------
    // Document lifecycle
    // ------------------------------------------------------------------

    override fun didOpen(params: DidOpenTextDocumentParams) {
        val document = params.textDocument
        workspace.openDocument(document.uri, document.text, document.version)
        // Opening a document may supply a previously missing import target or
        // unsaved contents for other open documents.
        context.publishAllOpen(document.uri)
    }

    override fun didChange(params: DidChangeTextDocumentParams) {
        val document = params.textDocument
        val changes = params.contentChanges.map { it.range to it.text }
        val updated = workspace.changeDocument(document.uri, document.version, changes) ?: return
        // Other open documents may import this document and see changed symbols.
        context.publishAllOpen(updated.uri)
    }

    override fun didSave(params: DidSaveTextDocumentParams) {
        val uri = params.textDocument.uri
        val document = workspace.saveDocument(uri, params.text)
        if (document != null) {
            // Other open documents may import this file, so refresh all of them.
            context.publishAllOpen(uri)
        } else {
            workspace.onWatchedFilesChanged(listOf(uri to 2))
            context.publishAllOpen()
        }
    }

    override fun didClose(params: DidCloseTextDocumentParams) {
        val uri = params.textDocument.uri
        workspace.closeDocument(uri)
        context.clearDiagnostics(uri)
        // Dependents fall back to the on-disk version of the closed document.
        context.publishAllOpen()
    }

    // ------------------------------------------------------------------
    // Completion
    // ------------------------------------------------------------------

    override fun completion(params: CompletionParams): CompletionResult? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        val offset = file.source.positionToOffset(params.position)
        return context.completion.completion(file, offset)
    }

    override fun resolveCompletionItem(unresolved: CompletionItem): CompletionItem? =
        context.completion.resolve(unresolved)

    // ------------------------------------------------------------------
    // Hover and signature help
    // ------------------------------------------------------------------

    override fun hover(params: HoverParams): Hover? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return context.navigation.hover(file, params.position)
    }

    override fun signatureHelp(params: SignatureHelpParams): SignatureHelp? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        val offset = file.source.positionToOffset(params.position)
        val call = context.signatureInfo.findCall(file, offset) ?: return null
        val signature = context.signatureInfo.signatureFor(file, call) ?: return null
        val argumentList = context.signatureInfo.argumentListOf(call) ?: return null
        val argumentStart = file.source.charOffsetOfByte(argumentList.startByte)
        val index = context.signatureInfo.parameterIndex(file.textOf(argumentList), offset - argumentStart)
        val active = if (index in signature.parameters.indices) index else null
        val documentation = signature.declaration
            ?.let { DocComments.renderDocMarkdown(DocComments.extractBefore(it.file, it.node)) }
            ?.let { Documentation.Markup(MarkupContent(MarkupKind.Markdown, it)) }
        val parameters = signature.parameters.map {
            ParameterInformation(label = ParameterLabel.StringValue(it))
        }
        val information = SignatureInformation(
            label = signature.display(),
            documentation = documentation,
            parameters = parameters,
            activeParameter = active,
        )
        return SignatureHelp(
            signatures = listOf(information),
            activeSignature = 0,
            activeParameter = active,
        )
    }

    // ------------------------------------------------------------------
    // Navigation
    // ------------------------------------------------------------------

    private fun definitionResult(file: HexpatFile, position: Position, typeDefinition: Boolean): LocationResult? {
        val location = if (typeDefinition) {
            context.navigation.typeDefinitionLocation(file, position)
        } else {
            val target = context.navigation.findTarget(file, position) ?: return null
            context.navigation.definitionLocation(target)
        } ?: return null
        return LocationResult.Locations(listOf(location))
    }

    override fun declaration(params: DeclarationParams): LocationResult? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return definitionResult(file, params.position, typeDefinition = false)
    }

    override fun definition(params: DefinitionParams): LocationResult? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return definitionResult(file, params.position, typeDefinition = false)
    }

    override fun typeDefinition(params: TypeDefinitionParams): LocationResult? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return definitionResult(file, params.position, typeDefinition = true)
    }

    override fun references(params: ReferenceParams): List<cn.enaium.lsp.model.Location>? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        val target = context.navigation.findTarget(file, params.position) ?: return emptyList()
        return context.navigation.references(file, target, params.context.includeDeclaration)
    }

    override fun documentHighlight(params: DocumentHighlightParams): List<DocumentHighlight>? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return context.navigation.documentHighlights(file, params.position)
    }

    // ------------------------------------------------------------------
    // Symbols, links, folding
    // ------------------------------------------------------------------

    override fun documentSymbol(params: DocumentSymbolParams): List<DocumentSymbolResult>? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        val symbols = DocumentSymbols.compute(file)
        if (context.hierarchicalDocumentSymbols) {
            return symbols.map { DocumentSymbolResult.Symbol(it) }
        }
        val flat = ArrayList<DocumentSymbolResult>()
        fun flatten(items: List<DocumentSymbol>, container: String?) {
            for (symbol in items) {
                flat.add(
                    DocumentSymbolResult.SymbolInfo(
                        SymbolInformation(
                            name = symbol.name,
                            kind = symbol.kind,
                            tags = symbol.tags,
                            deprecated = symbol.deprecated,
                            location = Location(file.source.uri, symbol.range),
                            containerName = container,
                        )
                    )
                )
                symbol.children?.let { flatten(it, symbol.name) }
            }
        }
        flatten(symbols, null)
        return flat
    }

    override fun foldingRange(params: FoldingRangeRequestParams): List<FoldingRange>? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return FoldingRanges.compute(file)
    }

    override fun documentLink(params: DocumentLinkParams): List<DocumentLink>? {
        val file = parsedFile(params.textDocument.uri) ?: return emptyList()
        return context.navigation.documentLinks(file)
    }

    override fun selectionRange(params: SelectionRangeParams): List<SelectionRange>? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return params.positions.map { position ->
            val result = context.navigation.selectionRange(file, position)
                ?: SelectionRangeResult(Range(position, position), null)
            result.toLsp()
        }
    }

    private fun SelectionRangeResult.toLsp(): SelectionRange =
        SelectionRange(range = range, parent = parent?.toLsp())

    // ------------------------------------------------------------------
    // Formatting and rename
    // ------------------------------------------------------------------

    override fun formatting(params: DocumentFormattingParams): List<TextEdit>? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        val formatted = Formatter.format(
            file = file,
            tabSize = params.options.tabSize,
            insertSpaces = params.options.insertSpaces,
        )
        if (formatted == file.source.text) return emptyList()
        val fullRange = Range(
            Position(0, 0),
            file.source.offsetToPosition(file.source.text.length),
        )
        return listOf(TextEdit(range = fullRange, newText = formatted))
    }

    override fun rename(params: RenameParams): WorkspaceEdit? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return context.navigation.rename(file, params.position, params.newName)
    }

    override fun prepareRename(params: PrepareRenameParams): PrepareRenameResultEither? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return context.navigation.prepareRename(file, params.position)
    }

    // ------------------------------------------------------------------
    // Code actions and semantic tokens
    // ------------------------------------------------------------------

    override fun codeAction(params: CodeActionParams): List<CodeActionResult>? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return HexpatCodeActions.compute(workspace, file, params.range).map { CodeActionResult.Action(it) }
    }

    override fun semanticTokensFull(params: SemanticTokensParams): SemanticTokens? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return context.semanticTokens.full(file)
    }

    override fun semanticTokensRange(params: SemanticTokensRangeParams): SemanticTokens? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return context.semanticTokens.range(file, params.range)
    }

    override fun semanticTokensFullDelta(params: SemanticTokensDeltaParams): SemanticTokensResult? {
        val file = parsedFile(params.textDocument.uri) ?: return null
        return SemanticTokensResult.Tokens(context.semanticTokens.full(file))
    }
}
