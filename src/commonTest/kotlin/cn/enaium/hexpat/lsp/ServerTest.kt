package cn.enaium.hexpat.lsp

import cn.enaium.lsp.LanguageClient
import cn.enaium.lsp.LanguageServerLauncher
import cn.enaium.lsp.jsonrpc.MessageTransport
import cn.enaium.lsp.model.CodeActionContext
import cn.enaium.lsp.model.CodeActionParams
import cn.enaium.lsp.model.CodeActionResult
import cn.enaium.lsp.model.CompletionItem
import cn.enaium.lsp.model.CompletionItemKind
import cn.enaium.lsp.model.CompletionParams
import cn.enaium.lsp.model.CompletionResult
import cn.enaium.lsp.model.DidChangeTextDocumentParams
import cn.enaium.lsp.model.DidChangeConfigurationParams
import cn.enaium.lsp.model.DidChangeWatchedFilesParams
import cn.enaium.lsp.model.DidCloseTextDocumentParams
import cn.enaium.lsp.model.FileChangeType
import cn.enaium.lsp.model.FileEvent
import cn.enaium.lsp.model.DidOpenTextDocumentParams
import cn.enaium.lsp.model.DocumentFormattingParams
import cn.enaium.lsp.model.DocumentHighlightKind
import cn.enaium.lsp.model.DocumentHighlightParams
import cn.enaium.lsp.model.DocumentLinkParams
import cn.enaium.lsp.model.DocumentSymbolCapabilities
import cn.enaium.lsp.model.DocumentSymbolParams
import cn.enaium.lsp.model.DocumentSymbolResult
import cn.enaium.lsp.model.Documentation
import cn.enaium.lsp.model.ExecuteCommandParams
import cn.enaium.lsp.model.FoldingRangeRequestParams
import cn.enaium.lsp.model.FormattingOptions
import cn.enaium.lsp.model.HoverContents
import cn.enaium.lsp.model.HoverParams
import cn.enaium.lsp.model.InitializeParams
import cn.enaium.lsp.model.ClientCapabilities
import cn.enaium.lsp.model.LocationResult
import cn.enaium.lsp.model.SymbolInformation
import cn.enaium.lsp.model.MarkupContent
import cn.enaium.lsp.model.Position
import cn.enaium.lsp.model.PrepareRenameParams
import cn.enaium.lsp.model.PrepareRenameResultEither
import cn.enaium.lsp.model.PublishDiagnosticsParams
import cn.enaium.lsp.model.Range
import cn.enaium.lsp.model.ReferenceContext
import cn.enaium.lsp.model.ReferenceParams
import cn.enaium.lsp.model.RenameParams
import cn.enaium.lsp.model.Save
import cn.enaium.lsp.model.SelectionRangeParams
import cn.enaium.lsp.model.SemanticTokensParams
import cn.enaium.lsp.model.SignatureHelpParams
import cn.enaium.lsp.model.TextDocumentContentChangeEvent
import cn.enaium.lsp.model.TextDocumentClientCapabilities
import cn.enaium.lsp.model.TextDocumentIdentifier
import cn.enaium.lsp.model.TextDocumentItem
import cn.enaium.lsp.model.TextDocumentSyncKind
import cn.enaium.lsp.model.TextEdit
import cn.enaium.lsp.model.TextDocumentSync
import cn.enaium.lsp.model.VersionedTextDocumentIdentifier
import cn.enaium.lsp.model.WorkspaceFolder
import cn.enaium.lsp.model.WorkspaceSymbolParams
import cn.enaium.lsp.model.WorkspaceSymbolResult
import cn.enaium.hexpat.lsp.analysis.DiagnosticCodes
import cn.enaium.hexpat.lsp.server.HexpatLanguageServer
import cn.enaium.hexpat.lsp.workspace.Workspace
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class RecordingClient : LanguageClient {
    val published = ArrayList<PublishDiagnosticsParams>()

    override fun publishDiagnostics(params: PublishDiagnosticsParams) {
        published.add(params)
    }

    fun last(): PublishDiagnosticsParams = published.last()
}

private fun positionOf(source: String, needle: String, occurrence: Int = 0, delta: Int = 0): Position {
    var index = -1
    var from = 0
    repeat(occurrence + 1) {
        index = source.indexOf(needle, from)
        require(index >= 0) { "needle '$needle' not found" }
        from = index + 1
    }
    val offset = index + delta
    var line = 0
    var lineStart = 0
    for (i in 0 until offset) {
        if (source[i] == '\n') {
            line++
            lineStart = i + 1
        }
    }
    return Position(line, offset - lineStart)
}

private fun applyEdit(source: String, edit: TextEdit): String {
    val map = cn.enaium.hexpat.lsp.syntax.SourceText(source, "file:///x", "/x")
    val start = map.positionToOffset(edit.range.start)
    val end = map.positionToOffset(edit.range.end)
    return source.substring(0, start) + edit.newText + source.substring(end)
}

class ServerTest {
    private fun rootUri(): String = "file:///root"

    private fun createServer(tree: TestWorkspace, initializationOptions: JsonElement? = null): Pair<HexpatLanguageServer, RecordingClient> {
        val server = HexpatLanguageServer(tree.workspace)
        val client = RecordingClient()
        server.attachClient(client)
        server.initialize(
            InitializeParams(
                capabilities = ClientCapabilities(
                    textDocument = TextDocumentClientCapabilities(
                        documentSymbol = DocumentSymbolCapabilities(hierarchicalDocumentSymbolSupport = true),
                    ),
                ),
                rootUri = rootUri(),
                workspaceFolders = listOf(WorkspaceFolder(rootUri(), "root")),
                initializationOptions = initializationOptions,
            )
        )
        return server to client
    }

    private fun open(server: HexpatLanguageServer, tree: TestWorkspace, path: String, text: String? = null, version: Int = 1) {
        val source = text ?: tree.fs.readText(tree.absolutePath(path)) ?: error("missing $path")
        val uri = tree.uri(path)
        server.textDocumentService()!!.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(uri, "hexpat", version, source))
        )
    }

    @Test
    fun `initialize advertises capabilities and applies initialization options`() {
        val tree = TestWorkspace(mapOf("main.hexpat" to "u32 x;"))
        val options = buildJsonObject {
            put("hexpat", buildJsonObject { put("includePaths", JsonArray(listOf(JsonPrimitive("/custom/includes")))) })
        }
        val (server, _) = createServer(tree, options)
        assertEquals(listOf("/custom/includes"), tree.workspace.config.includePaths)
        val init = server.initialize(
            InitializeParams(
                capabilities = ClientCapabilities(),
                workspaceFolders = listOf(WorkspaceFolder(rootUri(), "root")),
            )
        )
        val caps = init.capabilities
        assertEquals("hexpat-lsp", init.serverInfo?.name)
        val sync = (caps.textDocumentSync as TextDocumentSync.Options).value
        assertEquals(true, sync.openClose)
        assertEquals(TextDocumentSyncKind.Full, sync.change)
        assertEquals(true, (sync.save as Save.Options).value.includeText)
        val fileOperations = caps.workspace?.fileOperations
        assertNotNull(fileOperations?.didCreate)
        assertNotNull(fileOperations?.didRename)
        assertNotNull(fileOperations?.didDelete)
        assertTrue(fileOperations!!.didCreate!!.filters.any { it.pattern.glob == "**/*.hexpat" })
        assertNotNull(caps.hoverProvider)
        assertNotNull(caps.completionProvider)
        assertTrue(caps.completionProvider!!.triggerCharacters!!.containsAll(listOf(".", ":")))
        assertEquals(true, caps.completionProvider!!.resolveProvider)
        assertNotNull(caps.signatureHelpProvider)
        assertNotNull(caps.definitionProvider)
        assertNotNull(caps.declarationProvider)
        assertNotNull(caps.typeDefinitionProvider)
        assertNotNull(caps.referencesProvider)
        assertNotNull(caps.documentHighlightProvider)
        assertNotNull(caps.documentSymbolProvider)
        assertNotNull(caps.workspaceSymbolProvider)
        assertNotNull(caps.codeActionProvider)
        assertNotNull(caps.documentFormattingProvider)
        assertNotNull(caps.renameProvider)
        assertNotNull(caps.documentLinkProvider)
        assertNotNull(caps.foldingRangeProvider)
        assertNotNull(caps.selectionRangeProvider)
        assertEquals(listOf("hexpat.createFile"), caps.executeCommandProvider!!.commands)
        val semantic = caps.semanticTokensProvider!!
        assertTrue("type" in semantic.legend.tokenTypes)
        assertTrue("declaration" in semantic.legend.tokenModifiers)
        assertEquals(true, (semantic.full as cn.enaium.lsp.model.BooleanOrDelta.Enabled).value)
        assertEquals(true, (semantic.range as cn.enaium.lsp.model.BooleanOrRaw.Enabled).value)
        assertEquals(listOf("/root"), tree.workspace.roots)
    }

    @Test
    fun `didOpen publishes diagnostics and didChange updates them`() {
        val tree = TestWorkspace(mapOf("main.hexpat" to "u32 x = nope;"))
        val (server, client) = createServer(tree)
        val service = server.textDocumentService()!!
        val uri = tree.uri("main.hexpat")
        open(server, tree, "main.hexpat")
        assertEquals(1, client.published.size)
        val first = client.last()
        assertEquals(uri, first.uri)
        assertEquals(1, first.version)
        assertTrue(first.diagnostics.any {
            (it.code as? cn.enaium.lsp.model.DiagnosticCode.StringValue)?.value == DiagnosticCodes.UNRESOLVED_REFERENCE
        })

        // Full-document change clears the diagnostic.
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(uri, 2),
                listOf(TextDocumentContentChangeEvent(range = null, rangeLength = null, text = "u32 x = 1;")),
            )
        )
        assertEquals(2, client.last().version)
        assertTrue(client.last().diagnostics.isEmpty())

        // Incremental change introduces a fresh unresolved reference.
        val range = Range(Position(0, 8), Position(0, 9))
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(uri, 3),
                listOf(TextDocumentContentChangeEvent(range = range, rangeLength = 1, text = "missing")),
            )
        )
        assertTrue(client.last().diagnostics.any {
            (it.message as? Documentation.StringValue)?.value == "Unresolved reference 'missing'"
        }, client.last().diagnostics.map { (it.message as? Documentation.StringValue)?.value }.toString())
        assertEquals("u32 x = missing;", tree.workspace.openDocument(uri)!!.text)

        // didClose clears diagnostics.
        service.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri)))
        assertTrue(client.last().diagnostics.isEmpty())
        assertNull(tree.workspace.openDocument(uri))
    }

    @Test
    fun `navigation hover references rename and highlights cross files`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to """
                    #include "local.hexpat"
                    import std.mem;

                    fn run(u32 v) {
                        u32 a = helper(v);
                        return std::mem::align(a, 4);
                    };
                """.trimIndent(),
                "local.hexpat" to """
                    /** Helper docs. */
                    fn helper(u32 v) {
                        return v;
                    };
                """.trimIndent(),
                "std/mem.hexpat" to """
                    namespace auto std::mem {
                        fn align(u32 value, u32 alignment) {
                            return value;
                        };
                    };
                """.trimIndent(),
            )
        )
        val (server, _) = createServer(tree)
        val service = server.textDocumentService()!!
        val mainText = tree.fs.readText("/root/main.hexpat")!!
        open(server, tree, "main.hexpat")
        val uri = tree.uri("main.hexpat")

        // Definition across #include.
        val helperPos = positionOf(mainText, "helper(")
        val helperDef = service.definition(cn.enaium.lsp.model.DefinitionParams(TextDocumentIdentifier(uri), helperPos)) as LocationResult.Locations
        val helperLocation = helperDef.value.single()
        assertEquals(tree.uri("local.hexpat"), helperLocation.uri)
        assertEquals(1, helperLocation.range.start.line)
        assertEquals(3, helperLocation.range.start.character)
        assertEquals(9, helperLocation.range.end.character)

        // Definition on qualified import file segments and members.
        val stdPos = positionOf(mainText, "std::mem::align")
        val stdDef = service.definition(cn.enaium.lsp.model.DefinitionParams(TextDocumentIdentifier(uri), stdPos)) as LocationResult.Locations
        assertEquals(tree.uri("std/mem.hexpat"), stdDef.value.single().uri)
        val alignPos = positionOf(mainText, "align(", delta = 2)
        val alignDef = service.definition(cn.enaium.lsp.model.DefinitionParams(TextDocumentIdentifier(uri), alignPos)) as LocationResult.Locations
        assertEquals(tree.uri("std/mem.hexpat"), alignDef.value.single().uri)
        assertEquals(1, alignDef.value.single().range.start.line)

        // Declaration request behaves like definition.
        val declResult = service.declaration(cn.enaium.lsp.model.DeclarationParams(TextDocumentIdentifier(uri), helperPos)) as LocationResult.Locations
        assertEquals(helperLocation, declResult.value.single())

        // Hover shows signature and doc comment from the included file.
        val hover = service.hover(HoverParams(TextDocumentIdentifier(uri), helperPos))!!
        val hoverContent = (hover.contents as HoverContents.Markup).value as MarkupContent
        assertEquals("markdown", hoverContent.kind)
        assertTrue(hoverContent.value.contains("fn helper(u32 v)"))
        assertTrue(hoverContent.value.contains("Helper docs."))
        assertEquals(helperPos.line, hover.range!!.start.line)

        // Hover on include path shows the resolved target.
        val includePos = positionOf(mainText, "local.hexpat")
        val includeHover = service.hover(HoverParams(TextDocumentIdentifier(uri), includePos))!!
        val includeContent = (includeHover.contents as HoverContents.Markup).value as MarkupContent
        assertTrue(includeContent.value.contains("/root/local.hexpat"))

        // References include the usage in main and the declaration in local.
        val references = service.references(
            ReferenceParams(TextDocumentIdentifier(uri), helperPos, context = ReferenceContext(includeDeclaration = true))
        )!!
        assertEquals(2, references.size)
        assertTrue(references.any { it.uri == tree.uri("main.hexpat") })
        assertTrue(references.any { it.uri == tree.uri("local.hexpat") && it.range.start.line == 1 })

        // References without declaration only contain the usage.
        val usagesOnly = service.references(
            ReferenceParams(TextDocumentIdentifier(uri), helperPos, context = ReferenceContext(includeDeclaration = false))
        )!!
        assertEquals(listOf(tree.uri("main.hexpat")), usagesOnly.map { it.uri })

        // Document highlight marks the usage read and the declaration write.
        val highlights = service.documentHighlight(DocumentHighlightParams(TextDocumentIdentifier(uri), helperPos))!!
        assertEquals(1, highlights.size)
        assertEquals(DocumentHighlightKind.Read, highlights.single().kind)

        // Rename edits both the declaration and the usage.
        val prepare = service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri), helperPos))
        assertTrue(prepare is PrepareRenameResultEither.Result)
        assertEquals("helper", (prepare as PrepareRenameResultEither.Result).value.placeholder)
        val renameEdit = service.rename(RenameParams(TextDocumentIdentifier(uri), helperPos, newName = "assist"))!!
        val changes = renameEdit.changes!!
        assertEquals(2, changes.size)
        assertEquals(1, changes[tree.uri("main.hexpat")]!!.size)
        assertEquals("assist", changes[tree.uri("main.hexpat")]!!.single().newText)
        assertEquals(1, changes[tree.uri("local.hexpat")]!!.size)
        val renamedLocal = applyEdit(tree.fs.readText("/root/local.hexpat")!!, changes[tree.uri("local.hexpat")]!!.single())
        assertTrue(renamedLocal.contains("fn assist(u32 v)"))

        // Invalid rename names are rejected; keywords cannot be renamed.
        assertNull(service.rename(RenameParams(TextDocumentIdentifier(uri), helperPos, newName = "1bad")))
        assertNull(service.rename(RenameParams(TextDocumentIdentifier(uri), helperPos, newName = "struct")))
        assertNull(service.rename(RenameParams(TextDocumentIdentifier(uri), helperPos, newName = "u32")))
        assertNull(service.rename(RenameParams(TextDocumentIdentifier(uri), helperPos, newName = "if")))
        val thisSource = "struct S {\n    u32 f;\n    fn m() { return this.f; };\n};"
        val thisTree = TestWorkspace(mapOf("main.hexpat" to thisSource))
        val (thisServer, _) = createServer(thisTree)
        thisServer.textDocumentService()!!.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(thisTree.uri("main.hexpat"), "hexpat", 1, thisSource))
        )
        val thisPos = positionOf(thisSource, "this.f", delta = 1)
        assertNull(thisServer.textDocumentService()!!.prepareRename(PrepareRenameParams(TextDocumentIdentifier(thisTree.uri("main.hexpat")), thisPos)))
        // Hover on `this` shows the enclosing type.
        val thisHover = thisServer.textDocumentService()!!.hover(HoverParams(TextDocumentIdentifier(thisTree.uri("main.hexpat")), thisPos))!!
        val thisMarkdown = ((thisHover.contents as HoverContents.Markup).value as MarkupContent).value
        assertTrue(thisMarkdown.contains("struct S"), thisMarkdown)
    }

    @Test
    fun `type definition resolves declared types and aliases`() {
        val source = """
            struct Header {
                u32 magic;
            };
            using Alias = Header;
            fn main() {
                Alias header;
                u32 value = header.magic;
                return value;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val (server, _) = createServer(tree)
        val service = server.textDocumentService()!!
        open(server, tree, "main.hexpat")
        val uri = tree.uri("main.hexpat")

        val headerPos = positionOf(source, "header;", delta = 1)
        val headerType = service.typeDefinition(cn.enaium.lsp.model.TypeDefinitionParams(TextDocumentIdentifier(uri), headerPos)) as LocationResult.Locations
        assertEquals(0, headerType.value.single().range.start.line)
        // On the alias declaration, type definition follows to the underlying type.
        val aliasDeclPos = positionOf(source, "Alias = Header", delta = 1)
        val aliasType = service.typeDefinition(cn.enaium.lsp.model.TypeDefinitionParams(TextDocumentIdentifier(uri), aliasDeclPos)) as LocationResult.Locations
        assertEquals(0, aliasType.value.single().range.start.line)
        // A field usage's type definition reaches the field's declared type; u32 is built-in so no location.
        val magicPos = positionOf(source, "header.magic", delta = 8)
        assertNull(service.typeDefinition(cn.enaium.lsp.model.TypeDefinitionParams(TextDocumentIdentifier(uri), magicPos)))
    }

    @Test
    fun `completion signature help and resolve work through the service`() {
        val source = """
            /** Adds values.
             * @param left left operand
             * @param right right operand
             * @return sum
             */
            fn add(u8 left, u32 right) {
                return left + right;
            };
            struct Header {
                u32 magic;
            };
            fn main() {
                Header h;
                h.
            };
        """.trimIndent()
        // Complete the `h.` line with a member expression plus a call for signature help.
        val memberSource = source + "\nfn use() {\n    return add(1, 2);\n};"
        val tree = TestWorkspace(mapOf("main.hexpat" to memberSource))
        val (server, _) = createServer(tree)
        val service = server.textDocumentService()!!
        open(server, tree, "main.hexpat")
        val uri = tree.uri("main.hexpat")

        // Global completion includes keywords, built-in types, functions and fields.
        val global = service.completion(CompletionParams(TextDocumentIdentifier(uri), positionOf(memberSource, "fn main", delta = 4)))!!
        val globalItems = (global as CompletionResult.ListValue).value.items
        val u8 = globalItems.first { it.label == "u8" }
        assertEquals(CompletionItemKind.TypeParameter, u8.kind)
        assertEquals("type", u8.detail)
        val add = globalItems.first { it.label == "add" }
        assertEquals(CompletionItemKind.Function, add.kind)
        assertEquals("function", add.detail)
        // resolveCompletionItem adds documentation lazily.
        assertNull(add.documentation)
        val resolved = service.resolveCompletionItem(add)!!
        val doc = (resolved.documentation as Documentation.Markup).value
        assertTrue(doc.value.contains("Adds values."))
        assertTrue(doc.value.contains("- `left` — left operand"))

        // Qualified completion after `h.` returns the struct field.
        val dotPos = positionOf(memberSource, "h.\n", delta = 2)
        val qualified = service.completion(CompletionParams(TextDocumentIdentifier(uri), dotPos))!!
        val qualifiedItems = (qualified as CompletionResult.ListValue).value.items
        assertEquals(listOf("magic"), qualifiedItems.map { it.label })
        assertEquals(CompletionItemKind.Field, qualifiedItems.single().kind)

        // Signature help at the second argument of add(1, 2).
        val callPos = positionOf(memberSource, "add(1, 2)", delta = 7)
        val help = service.signatureHelp(SignatureHelpParams(TextDocumentIdentifier(uri), callPos))!!
        val signature = help.signatures.single()
        assertEquals("add(u8 left, u32 right)", signature.label)
        assertEquals(1, help.activeParameter)
        assertEquals(1, signature.activeParameter)
        val signatureDoc = (signature.documentation as Documentation.Markup).value
        assertTrue(signatureDoc.value.contains("Adds values."))
        assertEquals(2, signature.parameters!!.size)
    }

    @Test
    fun `formatting symbols folding links selection and semantic tokens through the service`() {
        val source = """
            #include "local.hexpat"
            import std.mem;
            struct Header{u32 magic;};
            fn run(u32 value){return std::mem::align(value,4);};
        """.trimIndent()
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to source,
                "local.hexpat" to "u32 localValue;",
                "std/mem.hexpat" to "namespace auto std::mem {\n    fn align(u32 value, u32 alignment) { return value; };\n};",
            )
        )
        val (server, _) = createServer(tree)
        val service = server.textDocumentService()!!
        open(server, tree, "main.hexpat")
        val uri = tree.uri("main.hexpat")

        // Formatting returns a single full-document edit with normalised spacing/indentation.
        val formatting = service.formatting(
            DocumentFormattingParams(
                textDocument = TextDocumentIdentifier(uri),
                options = FormattingOptions(tabSize = 4, insertSpaces = true),
            )
        )!!
        assertEquals(1, formatting.size)
        val formatted = applyEdit(source, formatting.single())
        assertEquals(
            """
            #include "local.hexpat"
            import std.mem;
            struct Header {
                u32 magic;
            };
            fn run(u32 value) {
                return std::mem::align(value, 4);
            };
            """.trimIndent(),
            formatted,
        )

        // Apply the formatted text (as a client would) before exercising range/symbol features.
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(uri, 2),
                listOf(TextDocumentContentChangeEvent(range = null, rangeLength = null, text = formatted)),
            )
        )

        // Document symbols.
        val symbols = service.documentSymbol(DocumentSymbolParams(textDocument = TextDocumentIdentifier(uri)))!!
            .map { (it as DocumentSymbolResult.Symbol).value }
        assertEquals(listOf("Header", "run"), symbols.map { it.name })
        assertEquals(listOf("magic"), symbols[0].children!!.map { it.name })

        // Folding.
        val folds = service.foldingRange(FoldingRangeRequestParams(TextDocumentIdentifier(uri)))!!
        assertTrue(folds.any { it.startLine == 2 && it.endLine == 4 })
        assertTrue(folds.any { it.startLine == 5 && it.endLine == 7 })

        // Document links for include and import.
        val links = service.documentLink(DocumentLinkParams(textDocument = TextDocumentIdentifier(uri)))!!
        assertTrue(links.any { it.target == tree.uri("local.hexpat") })
        val memLinks = links.filter { it.target == tree.uri("std/mem.hexpat") }
        assertTrue(memLinks.size >= 2, "expected links for std and mem segments")

        // Selection ranges expand from the identifier to the file.
        val selection = service.selectionRange(
            SelectionRangeParams(TextDocumentIdentifier(uri), listOf(positionOf(formatted, "Header", delta = 1)))
        )!!.single()
        assertTrue(selection.range.start.line == 2)
        var current = selection.parent
        var depth = 0
        while (current != null) {
            depth++
            current = current.parent
        }
        assertTrue(depth >= 2, "selection parent depth was $depth")

        // Semantic tokens.
        val semantic = service.semanticTokensFull(SemanticTokensParams(textDocument = TextDocumentIdentifier(uri)))!!
        assertTrue(semantic.data.isNotEmpty())
        assertEquals(0, semantic.data.size % 5)
        val rangeTokens = service.semanticTokensRange(
            cn.enaium.lsp.model.SemanticTokensRangeParams(
                textDocument = TextDocumentIdentifier(uri),
                range = Range(Position(0, 0), Position(1, 0)),
            )
        )!!
        assertEquals(0, rangeTokens.data.size % 5)
        assertTrue(rangeTokens.data.size < semantic.data.size)
        val delta = service.semanticTokensFullDelta(
            cn.enaium.lsp.model.SemanticTokensDeltaParams(
                textDocument = TextDocumentIdentifier(uri),
                previousResultId = "prev",
            )
        )
        assertTrue(delta is cn.enaium.lsp.model.SemanticTokensResult.Tokens)
    }

    @Test
    fun `code actions create missing files and remove duplicate declarations`() {
        val source = """
            #include "generated/missing.hexpat"
            import missing.module;
            struct Header {
                u32 value;
                u32 value;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val (server, client) = createServer(tree)
        val service = server.textDocumentService()!!
        val workspaceService = server.workspaceService()!!
        open(server, tree, "main.hexpat")
        val uri = tree.uri("main.hexpat")
        assertTrue(client.last().diagnostics.isNotEmpty())

        // Code action on the unresolved include path.
        val includePathPos = positionOf(source, "generated/missing.hexpat")
        val includeActions = service.codeAction(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                Range(includePathPos, includePathPos),
                CodeActionContext(diagnostics = emptyList()),
            )
        )!!.map { (it as CodeActionResult.Action).value }
        val createInclude = includeActions.first { it.title.contains("generated/missing.hexpat") }
        assertEquals("hexpat.createFile", createInclude.command!!.command)
        assertEquals(listOf(uri, "generated/missing.hexpat", "false"), createInclude.command!!.arguments!!.map {
            (it as JsonPrimitive).content
        })
        val executed = workspaceService.executeCommand(
            ExecuteCommandParams(command = createInclude.command!!.command, arguments = createInclude.command!!.arguments)
        )
        assertEquals(JsonPrimitive(true), executed)
        assertTrue(tree.fs.isFile("/root/generated/missing.hexpat"))
        // Re-published diagnostics no longer report the include.
        assertTrue(client.last().diagnostics.none {
            (it.code as? cn.enaium.lsp.model.DiagnosticCode.StringValue)?.value == DiagnosticCodes.UNRESOLVED_INCLUDE
        })

        // Code action on the unresolved import path.
        val importPathPos = positionOf(source, "missing.module")
        val importActions = service.codeAction(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                Range(importPathPos, importPathPos),
                CodeActionContext(diagnostics = emptyList()),
            )
        )!!.map { (it as CodeActionResult.Action).value }
        val createImport = importActions.first { it.title.contains("missing.module") }
        assertEquals("true", (createImport.command!!.arguments!![2] as JsonPrimitive).content)
        workspaceService.executeCommand(ExecuteCommandParams(command = createImport.command!!.command, arguments = createImport.command!!.arguments))
        assertTrue(tree.fs.isFile("/root/missing/module.hexpat"))

        // Duplicate declaration quick fix returns an edit deleting the duplicate field.
        val duplicatePos = positionOf(source, "value;", occurrence = 1, delta = 1)
        val duplicateActions = service.codeAction(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                Range(duplicatePos, duplicatePos),
                CodeActionContext(diagnostics = emptyList()),
            )
        )!!.map { (it as CodeActionResult.Action).value }
        val removal = duplicateActions.first { it.title == "Remove duplicate declaration" }
        val edit = removal.edit!!.changes!![uri]!!.single()
        val updated = applyEdit(source, edit)
        val valueCount = Regex("u32 value;").findAll(updated).count()
        assertEquals(1, valueCount)

        // The duplicate diagnostic disappears once the document is updated.
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(uri, 2),
                listOf(TextDocumentContentChangeEvent(range = null, rangeLength = null, text = updated)),
            )
        )
        assertTrue(client.last().diagnostics.none {
            (it.code as? cn.enaium.lsp.model.DiagnosticCode.StringValue)?.value == DiagnosticCodes.DUPLICATE_DECLARATION
        })
    }

    @Test
    fun `workspace symbols and configuration updates work`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to "struct Header { u32 magic; };\nfn helper() { return 1; };",
                "other.hexpat" to "enum Kind : u8 { One };",
                "std/mem.hexpat" to "fn local_fn() {};",
            )
        )
        val (server, _) = createServer(tree)
        val workspaceService = server.workspaceService()!!
        val all = (workspaceService.symbol(WorkspaceSymbolParams(query = "")) as WorkspaceSymbolResult.Symbols).value
        val names = all.map { it.name }
        assertTrue("Header" in names)
        assertTrue("helper" in names)
        assertTrue("Kind" in names)
        // Enum entries are not exported workspace symbols.
        assertTrue("One" !in names)
        // Nested struct fields are not workspace symbols.
        assertTrue("magic" !in names)
        // Query filters case-insensitively.
        val filtered = (workspaceService.symbol(WorkspaceSymbolParams(query = "head")) as WorkspaceSymbolResult.Symbols).value
        assertEquals(listOf("Header"), filtered.map { it.name })

        // didChangeConfiguration updates include paths and re-publishes diagnostics.
        val stored = tree.fs.readText("/root/main.hexpat")!!
        val extraTree = TestWorkspace(mapOf("main.hexpat" to "#include <std/custom.pat>\n"))
        extraTree.fs.addFile("/libs/includes/std/custom.pat", "u32 customValue;")
        val (libServer, libClient) = createServer(extraTree)
        libServer.textDocumentService()!!.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(extraTree.uri("main.hexpat"), "hexpat", 1, extraTree.fs.readText("/root/main.hexpat")!!)
            )
        )
        assertTrue(libClient.last().diagnostics.any {
            (it.code as? cn.enaium.lsp.model.DiagnosticCode.StringValue)?.value == DiagnosticCodes.UNRESOLVED_INCLUDE
        })
        libServer.workspaceService()!!.didChangeConfiguration(
            DidChangeConfigurationParams(
                settings = buildJsonObject {
                    put("hexpat", buildJsonObject {
                        put("includePaths", JsonArray(listOf(JsonPrimitive("/libs/includes"))))
                    })
                }
            )
        )
        assertTrue(extraTree.workspace.config.includePaths.contains("/libs/includes"))
        assertTrue(libClient.last().diagnostics.isEmpty(), "expected diagnostics to refresh after configuration")
        assertNotNull(stored)
    }

    @Test
    fun `stdio framing transport round trips json-rpc messages`() {
        // Exercise the real LanguageServerLauncher handler wiring with a queued in-memory transport.
        val source = "struct Header { u32 magic; };\nfn main() { Header h; return h.magic; };"
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val server = HexpatLanguageServer(tree.workspace)
        val inbound = ArrayDeque<String>()
        val outbound = ArrayList<String>()
        val transport = object : MessageTransport {
            override fun send(message: String) {
                outbound.add(message)
            }

            override fun receive(): String? = if (inbound.isEmpty()) null else inbound.removeFirst()
        }
        val uri = tree.uri("main.hexpat")
        inbound.add(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":null,"rootUri":"file:///root","capabilities":{},"workspaceFolders":[{"uri":"file:///root","name":"root"}]}}"""
        )
        inbound.add("""{"jsonrpc":"2.0","method":"initialized","params":{}}""")
        inbound.add(
            """{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"$uri","languageId":"hexpat","version":1,"text":${JsonPrimitive(source)}}}}"""
        )
        val hoverPos = positionOf(source, "magic;", occurrence = 1, delta = 1)
        inbound.add(
            """{"jsonrpc":"2.0","id":2,"method":"textDocument/hover","params":{"textDocument":{"uri":"$uri"},"position":{"line":${hoverPos.line},"character":${hoverPos.character}}}}"""
        )
        val defPos = positionOf(source, "h;", delta = 0)
        inbound.add(
            """{"jsonrpc":"2.0","id":3,"method":"textDocument/definition","params":{"textDocument":{"uri":"$uri"},"position":{"line":${defPos.line},"character":${defPos.character}}}}"""
        )
        inbound.add("""{"jsonrpc":"2.0","id":4,"method":"shutdown"}""")

        val launcher = LanguageServerLauncher(transport, server)
        server.attachClient(launcher.client)
        launcher.listen()

        assertTrue(outbound.isNotEmpty())
        val parsed = outbound.map { Json.parseToJsonElement(it).jsonObject }
        val initResponse = parsed.first { it["id"]?.jsonPrimitive?.content == "1" }
        val capabilities = initResponse["result"]!!.jsonObject["capabilities"]!!.jsonObject
        assertTrue("hoverProvider" in capabilities)
        assertTrue("semanticTokensProvider" in capabilities)
        assertTrue(parsed.any { it["method"]?.jsonPrimitive?.content == "textDocument/publishDiagnostics" })
        val hoverResponse = parsed.first { it["id"]?.jsonPrimitive?.content == "2" }
        val hoverMarkdown = hoverResponse["result"]!!.jsonObject["contents"]!!.jsonObject["value"]!!.jsonPrimitive.content
        assertTrue(hoverMarkdown.contains("magic"), hoverMarkdown)
        val defResponse = parsed.first { it["id"]?.jsonPrimitive?.content == "3" }
        assertTrue(defResponse["result"] is JsonArray, "defResponse=$defResponse")
        val shutdownResponse = parsed.first { it["id"]?.jsonPrimitive?.content == "4" }
        assertNull(shutdownResponse["error"])
    }

    @Test
    fun `watched file changes invalidate cached imports and republish diagnostics`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to "import lib.mod;\nfn run() { return helper(); };",
                "lib/mod.hexpat" to "fn helper() { return 1; };",
            )
        )
        val (server, client) = createServer(tree)
        open(server, tree, "main.hexpat")
        val mainUri = tree.uri("main.hexpat")
        assertTrue(client.last().diagnostics.isEmpty(), client.last().diagnostics.toString())

        // Change the imported file behind the server's back; the watcher notification invalidates caches.
        tree.fs.addFile("/root/lib/mod.hexpat", "fn other() { return 1; };")
        server.workspaceService()!!.didChangeWatchedFiles(
            DidChangeWatchedFilesParams(
                changes = listOf(FileEvent(uri = tree.uri("lib/mod.hexpat"), type = FileChangeType.Changed))
            )
        )
        assertEquals(mainUri, client.last().uri)
        assertTrue(client.last().diagnostics.any {
            (it.message as? Documentation.StringValue)?.value == "Unresolved reference 'helper'"
        }, client.last().diagnostics.map { (it.message as? Documentation.StringValue)?.value }.toString())
    }

    @Test
    fun `macro references hover and rename update define and usages`() {
        val source = "#define MAGIC 42\nfn main() {\n    return MAGIC;\n};\nfn bare() {\n    MAGIC\n};"
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val (server, _) = createServer(tree)
        val service = server.textDocumentService()!!
        open(server, tree, "main.hexpat")
        val uri = tree.uri("main.hexpat")
        val usagePos = positionOf(source, "MAGIC;", delta = 1)
        val barePos = positionOf(source, "MAGIC\n", delta = 1)
        val definitionPos = positionOf(source, "MAGIC 42", delta = 1)

        assertNotNull(service.hover(HoverParams(TextDocumentIdentifier(uri), definitionPos)))
        assertNotNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri), definitionPos)))
        val definitionRename = service.rename(RenameParams(TextDocumentIdentifier(uri), definitionPos, newName = "VALUE"))!!
        assertEquals(3, definitionRename.changes!![uri]!!.size)
        val definitionRefs = service.references(
            ReferenceParams(TextDocumentIdentifier(uri), definitionPos, context = ReferenceContext(includeDeclaration = true))
        )!!
        assertEquals(3, definitionRefs.size)

        val hover = service.hover(HoverParams(TextDocumentIdentifier(uri), usagePos))!!
        val markdown = ((hover.contents as HoverContents.Markup).value as MarkupContent).value
        assertTrue(markdown.contains("#define MAGIC 42"), markdown)
        val bareHover = service.hover(HoverParams(TextDocumentIdentifier(uri), barePos))!!
        assertTrue(((bareHover.contents as HoverContents.Markup).value as MarkupContent).value.contains("#define MAGIC 42"))

        // References include the return usage and the bare macro statement usage.
        val refs = service.references(
            ReferenceParams(TextDocumentIdentifier(uri), usagePos, context = ReferenceContext(includeDeclaration = false))
        )!!
        assertEquals(2, refs.size)

        val rename = service.rename(RenameParams(TextDocumentIdentifier(uri), usagePos, newName = "VALUE"))!!
        val edits = rename.changes!![uri]!!
        assertEquals(3, edits.size)
        assertTrue(edits.all { it.newText == "VALUE" })
        assertEquals(listOf(0, 2, 5), edits.map { it.range.start.line }.sorted())
        var updated = source
        for (edit in edits.sortedByDescending { it.range.start.line * 10_000 + it.range.start.character }) {
            updated = applyEdit(updated, edit)
        }
        assertTrue(updated.contains("#define VALUE 42"), updated)
        assertTrue(updated.contains("return VALUE;"), updated)
        assertTrue(updated.contains("fn bare() {\n    VALUE\n};"), updated)
    }

    @Test
    fun `opening and editing imported documents refreshes dependent diagnostics`() {
        val mainSource = "import lib.mod;\nfn run() { return helper(); };"
        val tree = TestWorkspace(mapOf("main.hexpat" to mainSource))
        val (server, client) = createServer(tree)
        val service = server.textDocumentService()!!
        val mainUri = tree.uri("main.hexpat")
        open(server, tree, "main.hexpat")
        assertTrue(client.last().diagnostics.any {
            (it.code as? cn.enaium.lsp.model.DiagnosticCode.StringValue)?.value == DiagnosticCodes.UNRESOLVED_IMPORT
        })

        val libUri = tree.uri("lib/mod.hexpat")
        val libSource = "fn helper() { return 1; };"
        tree.fs.addFile("/root/lib/mod.hexpat", libSource)
        service.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(libUri, "hexpat", 1, libSource))
        )
        val mainAfterOpen = client.published.last { it.uri == mainUri }
        assertTrue(mainAfterOpen.diagnostics.isEmpty(), mainAfterOpen.diagnostics.toString())

        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(libUri, 2),
                listOf(TextDocumentContentChangeEvent(range = null, rangeLength = null, text = "fn other() { return 1; };")),
            )
        )
        val mainAfterChange = client.published.last { it.uri == mainUri }
        assertTrue(mainAfterChange.diagnostics.any {
            (it.message as? Documentation.StringValue)?.value == "Unresolved reference 'helper'"
        }, mainAfterChange.diagnostics.map { (it.message as? Documentation.StringValue)?.value }.toString())
    }

    @Test
    fun `document symbols flatten when hierarchical support is absent`() {
        val tree = TestWorkspace(
            mapOf("main.hexpat" to "struct Header { u32 magic; };\nfn helper() { return 1; };")
        )
        val server = HexpatLanguageServer(tree.workspace)
        server.attachClient(RecordingClient())
        server.initialize(
            InitializeParams(
                capabilities = ClientCapabilities(),
                rootUri = rootUri(),
                workspaceFolders = listOf(WorkspaceFolder(rootUri(), "root")),
            )
        )
        open(server, tree, "main.hexpat")
        val uri = tree.uri("main.hexpat")
        val symbols = server.textDocumentService()!!.documentSymbol(
            DocumentSymbolParams(textDocument = TextDocumentIdentifier(uri))
        )!!
        assertTrue(symbols.all { it is DocumentSymbolResult.SymbolInfo }, symbols.toString())
        val infos: List<SymbolInformation> = symbols.map { (it as DocumentSymbolResult.SymbolInfo).value }
        assertEquals(listOf("Header", "magic", "helper"), infos.map { it.name })
        val header = infos.first { it.name == "Header" }
        assertNull(header.containerName)
        assertEquals(uri, header.location.uri)
        val magic = infos.first { it.name == "magic" }
        assertEquals("Header", magic.containerName)
        assertEquals(uri, magic.location.uri)
        val helper = infos.first { it.name == "helper" }
        assertNull(helper.containerName)
    }

}
