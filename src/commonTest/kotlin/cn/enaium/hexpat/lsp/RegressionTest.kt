package cn.enaium.hexpat.lsp

import cn.enaium.hexpat.lsp.analysis.CompletionEngine
import cn.enaium.hexpat.lsp.analysis.FoldingRanges
import cn.enaium.hexpat.lsp.analysis.HexpatCodeActions
import cn.enaium.hexpat.lsp.analysis.Navigation
import cn.enaium.hexpat.lsp.analysis.PathCompletion
import cn.enaium.hexpat.lsp.analysis.PathCompletionKind
import cn.enaium.hexpat.lsp.analysis.Resolved
import cn.enaium.hexpat.lsp.analysis.ResolvedTarget
import cn.enaium.hexpat.lsp.analysis.SemanticTokens
import cn.enaium.hexpat.lsp.analysis.SignatureInfo
import cn.enaium.hexpat.lsp.syntax.LexicalScanner
import cn.enaium.hexpat.lsp.syntax.LexicalState
import cn.enaium.hexpat.lsp.workspace.LibraryPaths
import cn.enaium.lsp.model.CompletionItem
import cn.enaium.lsp.model.CompletionResult
import cn.enaium.lsp.model.FoldingRangeKind
import cn.enaium.lsp.model.Position
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun completionItems(result: CompletionResult): List<CompletionItem> = when (result) {
    is CompletionResult.ListValue -> result.value.items
    is CompletionResult.Items -> result.value
}

private fun positionOfChar(source: String, index: Int): Position {
    var line = 0
    var lineStart = 0
    for (i in 0 until index) {
        if (source[i] == '\n') {
            line++
            lineStart = i + 1
        }
    }
    return Position(line, index - lineStart)
}

class RegressionTest {
    @Test
    fun `using template parameters stay scoped to the alias`() {
        val source = """
            u32 T = 1;
            using Box<T> = T;
            fn f() {
                return T;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val usage = file.identifiers("T").last()
        val resolved = tree.workspace.resolver.resolve(usage, file)
        assertTrue(resolved is Resolved.Symbol)
        assertEquals("variable_declarator", (resolved as Resolved.Symbol).decl.type)
        val template = file.declarations("T").first { it.type == "template_parameter" }
        assertTrue(file.analysis.exports["T"].orEmpty().none { it.key == template.key })
    }

    @Test
    fun `unqualified names do not resolve to multi segment namespace tails and prefix rename is rejected`() {
        val source = """
            u32 NS = 1;
            namespace auto My::NS {
                fn helper() {
                    return 1;
                };
            };
            fn f() {
                return NS;
            };
            fn g() {
                return My::NS::helper();
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val usageOffset = source.indexOf("return NS") + "return ".length
        val usage = file.identifiers("NS").first { it.startByte == usageOffset }
        val resolved = tree.workspace.resolver.resolve(usage, file)
        assertTrue(resolved is Resolved.Symbol)
        assertEquals("variable_declarator", (resolved as Resolved.Symbol).decl.type)

        val navigation = Navigation(tree.workspace)
        val prefixIndex = source.indexOf("My::NS")
        val prefixPosition = positionOfChar(source, prefixIndex)
        assertNull(navigation.findTarget(file, prefixPosition))
        assertNull(navigation.prepareRename(file, prefixPosition))
        assertNull(navigation.rename(file, prefixPosition, "Renamed"))
        val usagePrefixIndex = source.indexOf("My::NS::helper")
        assertNull(navigation.findTarget(file, positionOfChar(source, usagePrefixIndex)))

        val helperIndex = source.indexOf("My::NS::helper") + "My::NS::".length
        val helperTarget = navigation.findTarget(file, positionOfChar(source, helperIndex))
        assertTrue(helperTarget is ResolvedTarget.Symbol)
        assertEquals("helper", (helperTarget as ResolvedTarget.Symbol).decl.name)
    }

    @Test
    fun `known receiver type does not fall back to unrelated fields or local symbols`() {
        val source = """
            struct A {
                u32 size;
            };
            struct B {
                u32 count;
            };
            fn f(B b) {
                u32 missing = 0;
                u32 first = b.size;
                u32 second = b.missing;
                return b.size + first + second;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val sizeProperties = file.identifiers("size").filter { it.startByte > source.indexOf("fn f") }
        assertEquals(2, sizeProperties.size)
        for (property in sizeProperties) {
            assertNull(tree.workspace.resolver.resolve(property, file))
        }
        val missingProperties = file.identifiers("missing").filter { it.startByte > source.indexOf("fn f") }
        assertEquals(2, missingProperties.size)
        for (property in missingProperties) {
            assertNull(tree.workspace.resolver.resolve(property, file))
        }
    }

    @Test
    fun `macro definition is a navigation and rename target`() {
        val source = "#define MAGIC 42\nfn main() {\n    return MAGIC;\n};\n"
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val navigation = Navigation(tree.workspace)
        val definition = positionOfChar(source, source.indexOf("MAGIC"))
        val target = navigation.findTarget(file, definition)
        assertTrue(target is ResolvedTarget.Macro)
        assertNotNull(navigation.hover(file, definition))
        val prepared = navigation.prepareRename(file, definition)
        assertNotNull(prepared)
        val rename = navigation.rename(file, definition, "VALUE")
        assertNotNull(rename)
        val edits = rename.changes!![file.source.uri]!!
        assertEquals(2, edits.size)
        assertEquals(listOf(0, 2), edits.map { it.range.start.line }.sorted())
    }

    @Test
    fun `code actions keep all duplicate declaration quick fixes`() {
        val source = """
            struct A {
                u32 value;
                u32 value;
            };
            struct B {
                u32 count;
                u32 count;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val actions = HexpatCodeActions.compute(
            tree.workspace,
            file,
            file.source.byteRange(0, file.source.byteLength),
        )
        val removals = actions.filter { it.title == "Remove duplicate declaration" }
        assertEquals(2, removals.size)
        assertTrue(removals.all { it.edit?.changes?.get(file.source.uri)?.size == 1 })
    }

    @Test
    fun `signature parameter index handles separators comments and triple quoted chars`() {
        val info = SignatureInfo(TestWorkspace(emptyMap()).workspace)
        val numberSeparator = "(0x10'0000, 2)"
        assertEquals(1, info.parameterIndex(numberSeparator, numberSeparator.lastIndexOf('2')))
        val tripleQuote = "(''', 2)"
        assertEquals(1, info.parameterIndex(tripleQuote, tripleQuote.lastIndexOf('2')))
        val blockComment = "(/* , */ 1, 2)"
        assertEquals(1, info.parameterIndex(blockComment, blockComment.lastIndexOf('2')))
        val lineComment = "(1 // ,\n, 2)"
        assertEquals(1, info.parameterIndex(lineComment, lineComment.lastIndexOf('2')))
    }

    @Test
    fun `lexical scanner ignores numeric separators and triple quoted chars`() {
        val numeric = "u32 id = 0x10'0000; // comment"
        val commentStart = numeric.indexOf("//") + 3
        assertTrue(LexicalScanner.isInComment(numeric, commentStart))
        assertEquals(LexicalState.CODE, LexicalScanner.stateAt("char quote = '''; obj.", "char quote = '''; obj.".length))

        val afterSeparator = "u32 a = 0x10'0000; obj."
        assertEquals(LexicalState.CODE, LexicalScanner.stateAt(afterSeparator, afterSeparator.length))
    }

    @Test
    fun `completion is suppressed in strings and works after digit separators`() {
        val tree = TestWorkspace(mapOf("main.hexpat" to ""))
        val stringSource = "fn f() { str s = \"<caret>\"; };"
        val (stringText, stringOffset) = withCaret(stringSource)
        val stringFile = tree.open("main.hexpat", stringText)
        val stringItems = completionItems(CompletionEngine(tree.workspace).completion(stringFile, stringOffset))
        assertTrue(stringItems.isEmpty(), stringItems.map { it.label }.toString())

        val memberSource = "struct S { u32 field; };\nfn f(S s) {\n    u32 a = 0x10'0000;\n    return s.<caret>;\n};"
        val (memberText, memberOffset) = withCaret(memberSource)
        val memberFile = tree.open("main.hexpat", memberText)
        val memberItems = completionItems(CompletionEngine(tree.workspace).completion(memberFile, memberOffset))
        assertTrue(memberItems.any { it.label == "field" }, memberItems.map { it.label }.toString())
    }

    @Test
    fun `qualified completion after parent uses the member expression object type`() {
        val source = """
            struct Outer {
                u32 outerField;
                struct Inner {
                    u32 innerField;
                };
            };
            fn f(Inner inner) {
                return inner.parent.<caret>;
            };
        """.trimIndent()
        val (text, offset) = withCaret(source)
        val tree = TestWorkspace(mapOf("main.hexpat" to text))
        val file = tree.open("main.hexpat", text)
        val items = completionItems(CompletionEngine(tree.workspace).completion(file, offset))
        val labels = items.map { it.label }
        assertTrue(labels.contains("outerField"), labels.toString())
        assertFalse(labels.contains("innerField"), labels.toString())
    }

    @Test
    fun `path completion stays within the workspace root`() {
        val tree = TestWorkspace(
            mapOf("project/main.hexpat" to "import b"),
            roots = listOf("/root"),
        )
        tree.fs.addDirectory("/bin")
        tree.fs.addFile("/root/project/bin.hexpat", "u8 binValue;")
        val (source, offset) = withCaret("import b<caret>")
        val file = tree.open("project/main.hexpat", source)
        val context = PathCompletion(tree.workspace).detect(source, offset)!!
        val suggestions = PathCompletion(tree.workspace).suggestions(file, context)
        val binEntries = suggestions.filter { it.lookupString == "bin" }
        assertTrue(binEntries.isNotEmpty(), suggestions.toString())
        assertTrue(binEntries.none { it.directory }, binEntries.toString())
    }

    @Test
    fun `folding finds block comments after digit separators and semantic tokens classify nan inf`() {
        val source = "u32 id = 0x10'0000; /* multi\nline */\nfloat a = nan;\nfloat b = inf;\n"
        val file = TestFixture.parse(source)
        val folds = FoldingRanges.compute(file)
        assertTrue(folds.any { it.kind == FoldingRangeKind.Comment && it.startLine == 0 && it.endLine == 1 }, folds.toString())
        val tokens = SemanticTokens(TestWorkspace(emptyMap()).workspace).rawTokens(file)
        val nanOffset = source.indexOf("nan")
        val infOffset = source.indexOf("inf")
        assertTrue(tokens.any { it.startChar == nanOffset && it.type == SemanticTokens.NUMBER }, tokens.toString())
        assertTrue(tokens.any { it.startChar == infOffset && it.type == SemanticTokens.NUMBER }, tokens.toString())
    }

    @Test
    fun `struct inheritance conditional fields and forward using resolution`() {
        val source = """
            struct Base {
                u32 baseField;
            };
            using Later;
            struct Derived : Base {
                if (true)
                    u32 conditionalField;
                u32 data[baseField];
            };
            struct Later {
                u32 laterField;
            };
            Derived d;
            Later later;
            fn f() {
                return d.conditionalField + d.baseField + later.laterField;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        assertEquals(0, file.syntaxIssues.size, file.syntaxIssues.toString())
        val derived = file.declarations("Derived").single()
        assertTrue(tree.workspace.resolver.membersOf(Resolved.Symbol(derived)).any { it.name == "baseField" })
        val refs = file.identifiers("baseField").filterNot { tree.workspace.resolver.isDeclarationName(it) }
        assertTrue(refs.size >= 2)
        assertTrue(refs.all { tree.workspace.resolver.resolve(it, file) != null })
        val laterField = file.identifiers("laterField").last()
        assertTrue(tree.workspace.resolver.resolve(laterField, file) != null)
        val duplicates = file.analysis.duplicates.map { it.name }
        assertTrue(duplicates.isEmpty(), duplicates.toString())
    }

    @Test
    fun `qualified completion resolves local multi segment namespace prefixes`() {
        val base = """
            namespace auto My::NS {
                fn helper() {
                    return 1;
                };
            };
            fn f() {
                return My::<caret>;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to ""))
        val (text, offset) = withCaret(base)
        val file = tree.open("main.hexpat", text)
        val items = completionItems(CompletionEngine(tree.workspace).completion(file, offset)).map { it.label }
        assertTrue("NS" in items, items.toString())

        val (partialText, partialOffset) = withCaret(base.replace("My::<caret>", "My::N<caret>"))
        val partialFile = tree.open("main.hexpat", partialText)
        val partial = completionItems(CompletionEngine(tree.workspace).completion(partialFile, partialOffset)).map { it.label }
        assertTrue("NS" in partial, partial.toString())

        val (fullText, fullOffset) = withCaret(base.replace("My::<caret>", "My::NS::<caret>"))
        val fullFile = tree.open("main.hexpat", fullText)
        val full = completionItems(CompletionEngine(tree.workspace).completion(fullFile, fullOffset)).map { it.label }
        assertTrue("helper" in full, full.toString())
    }

    @Test
    fun `template parameter type definition resolves for fields typed T`() {
        val source = """
            struct Box<T> {
                T value;
            };
            fn f(Box<u8> box) {
                return box.value;
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val usageOffset = source.indexOf("box.value") + "box.".length
        val location = Navigation(tree.workspace).typeDefinitionLocation(file, positionOfChar(source, usageOffset))
        assertNotNull(location)
        assertEquals(0, location.range.start.line)
        assertEquals(source.indexOf("T>"), location.range.start.character)
    }

    @Test
    fun `untitled documents do not offer filesystem create file fixes`() {
        val source = "#include \"missing.hexpat\"\n"
        val workspace = TestWorkspace(emptyMap()).workspace
        val file = TestFixture.parse(source, uri = "untitled:Untitled-1", path = "untitled:Untitled-1")
        val actions = HexpatCodeActions.compute(workspace, file, file.source.byteRange(0, file.source.byteLength))
        assertTrue(actions.none { it.command != null }, actions.toString())
        assertFalse(HexpatCodeActions.executeCreateFile(workspace, "untitled:Untitled-1", "missing.hexpat", false))
    }

    @Test
    fun `duplicate removal skips comments when finding adjacent commas`() {
        val source = "struct S { u32 a, /* keep? */ a; };"
        val file = TestFixture.parse(source)
        val duplicate = file.analysis.duplicates.single()
        val span = HexpatCodeActions.duplicateRemovalSpan(file, duplicate)
        val updated = file.source.sliceBytes(0, span.start) + file.source.sliceBytes(span.end, file.source.byteLength)
        assertEquals("struct S { u32 a; };", updated)
    }

    @Test
    fun `absolute include paths fall back to known pattern extensions`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to "#include \"/root/lib/target\"",
                "lib/target.hexpat" to "u32 targetValue;",
            ),
            roots = listOf("/root"),
        )
        val file = tree.open("main.hexpat")
        val resolved = tree.workspace.resolveFile(file, "/root/lib/target", dotted = false, relativeFirst = false)
        assertEquals("/root/lib/target.hexpat", resolved)
        val diagnostics = cn.enaium.hexpat.lsp.analysis.HexpatDiagnostics.build(tree.workspace, file)
        assertTrue(diagnostics.isEmpty(), diagnostics.map { it.message }.toString())
    }

    @Test
    fun `unc library paths keep their leading double slash and angle include completion works`() {
        val dirs = LibraryPaths.candidateIncludeDirectories(
            osName = "Windows",
            env = mapOf("LOCALAPPDATA" to "C:/Users/Test/AppData/Local"),
            userHome = "C:/Users/Test",
            additionalFolders = listOf("//server/share/imhex"),
        )
        assertTrue("//server/share/imhex/includes" in dirs, dirs.toString())

        val (source, offset) = withCaret("#include <//server/share/foo<caret>")
        assertFalse(LexicalScanner.isInComment(source, offset))
        val tree = TestWorkspace(emptyMap())
        val context = PathCompletion(tree.workspace).detect(source, offset)
        assertNotNull(context)
        assertEquals(PathCompletionKind.INCLUDE_ANGLE, context.kind)
        assertTrue(context.basePath.startsWith("//server/share/"), context.basePath)
    }
}
