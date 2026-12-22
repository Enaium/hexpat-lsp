package cn.enaium.hexpat.lsp

import cn.enaium.hexpat.lsp.analysis.CompletionEngine
import cn.enaium.hexpat.lsp.analysis.PathCompletion
import cn.enaium.hexpat.lsp.analysis.PathCompletionKind
import cn.enaium.hexpat.lsp.analysis.QualifiedCompletion
import cn.enaium.hexpat.lsp.analysis.QualifiedKind
import cn.enaium.hexpat.lsp.analysis.Resolved
import cn.enaium.hexpat.lsp.syntax.LexicalScanner
import cn.enaium.lsp.model.CompletionItem
import cn.enaium.lsp.model.CompletionItemKind
import cn.enaium.lsp.model.CompletionResult
import cn.enaium.lsp.model.Documentation
import cn.enaium.lsp.model.MarkupContent
import cn.enaium.lsp.model.MarkupKind
import cn.enaium.lsp.model.TextEditOrInsert
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompletionTest {
    private val internalFiles = mapOf(
        "/includes/std/io.pat" to "namespace auto std::io { fn print() {}; };",
        "/includes/hex/core.pat" to "namespace auto hex::core { fn get_selection() {}; };",
        "/includes/hex/impl/imhex_check.pat" to "namespace auto hex::impl::imhex_check {};",
        "/includes/type/base.pat" to "namespace auto type::base {};",
        "/includes/type/types/c.pat" to "namespace auto type::types::c {};",
    )

    private fun project(mainSource: String): TestWorkspace = TestWorkspace(
        mapOf(
            "main.hexpat" to mainSource,
            "local.hexpat" to "u32 localValue;",
            "pe.hexpat" to "u8 mz;",
            "lib/core.pat" to "u8 coreValue;",
            "std/mem.hexpat" to "namespace auto std::mem { fn align(u32 v) { return v; }; };",
            "std/ctype.hexpat" to "namespace auto std::ctype { fn isdigit(u8 v) { return v; }; };",
            "tools/match.pat" to "u8 matchValue;",
        ) + internalFiles,
        includeDirectories = listOf("/includes"),
    )

    private fun CompletionResult.items(): List<CompletionItem> = when (this) {
        is CompletionResult.ListValue -> value.items
        is CompletionResult.Items -> value
    }

    @Test
    fun `detects include path contexts`() {
        val tree = project("")
        val pathCompletion = PathCompletion(tree.workspace)
        val quoted = withCaret("#include \"lib/co<caret>\"")
        val quotedContext = pathCompletion.detect(quoted.first, quoted.second)!!
        assertEquals(PathCompletionKind.INCLUDE_QUOTED, quotedContext.kind)
        assertEquals("lib/", quotedContext.basePath)
        assertEquals("co", quotedContext.query)

        val angle = withCaret("#include <hex/<caret>")
        val angleContext = pathCompletion.detect(angle.first, angle.second)!!
        assertEquals(PathCompletionKind.INCLUDE_ANGLE, angleContext.kind)
        assertEquals("hex/", angleContext.basePath)
        assertEquals("", angleContext.query)

        val missing = withCaret("#include <caret>")
        val missingContext = pathCompletion.detect(missing.first, missing.second)!!
        assertEquals(PathCompletionKind.INCLUDE_QUOTED, missingContext.kind)
        assertEquals('"', missingContext.openingDelimiterToInsert)
        assertEquals("", missingContext.query)

        val completed = withCaret("#include \"local.hexpat\"<caret>")
        assertNull(pathCompletion.detect(completed.first, completed.second))
    }

    @Test
    fun `detects import dotted and string path contexts`() {
        val tree = project("")
        val pathCompletion = PathCompletion(tree.workspace)
        val dotted = withCaret("import std.me<caret>")
        val dottedContext = pathCompletion.detect(dotted.first, dotted.second)!!
        assertEquals(PathCompletionKind.IMPORT_DOTTED, dottedContext.kind)
        assertEquals("std.", dottedContext.basePath)
        assertEquals("me", dottedContext.query)

        val afterDot = withCaret("import std.<caret>")
        val afterDotContext = pathCompletion.detect(afterDot.first, afterDot.second)!!
        assertEquals("std.", afterDotContext.basePath)
        assertEquals("", afterDotContext.query)

        val wildcard = withCaret("import * from he<caret>")
        val wildcardContext = pathCompletion.detect(wildcard.first, wildcard.second)!!
        assertEquals(PathCompletionKind.IMPORT_DOTTED, wildcardContext.kind)
        assertEquals("he", wildcardContext.query)

        val stringPath = withCaret("import \"tools/ma<caret>\"")
        val stringContext = pathCompletion.detect(stringPath.first, stringPath.second)!!
        assertEquals(PathCompletionKind.IMPORT_STRING, stringContext.kind)
        assertEquals("tools/", stringContext.basePath)
        assertEquals("ma", stringContext.query)
    }

    @Test
    fun `does not trigger path completion outside path contexts or in comments`() {
        val tree = project("")
        val pathCompletion = PathCompletion(tree.workspace)
        for (marked in listOf(
            "import std.mem as <caret>c;",
            "import std.mem; <caret>",
            "u32 std = <caret>1;",
            "fn helper() { return <caret>std; };",
            "import \"tools/match.pat\"<caret>;",
            "/*\n    #include \"std/<caret>\"\n*/",
            "// #include \"std/<caret>\"",
            "/**\n * std::mem<caret>\n */",
            "/* import std.<caret> */",
        )) {
            val (source, offset) = withCaret(marked)
            assertNull(pathCompletion.detect(source, offset), marked)
        }

        for (marked in listOf(
            "#include \"std/<caret>\"",
            "import std.<caret>",
            "fn main() { <caret> }",
            "/* comment */ <caret>",
        )) {
            val (source, offset) = withCaret(marked)
            assertFalse(LexicalScanner.isInComment(source, offset), marked)
        }
    }

    @Test
    fun `completes include paths from project and internal libraries`() {
        val tree = project("#include \"std/<caret>")
        val (source, offset) = withCaret("#include \"std/<caret>")
        val file = tree.open("main.hexpat", source)
        val pathCompletion = PathCompletion(tree.workspace)
        val context = pathCompletion.detect(source, offset)!!
        val suggestions = pathCompletion.suggestions(file, context)
        assertTrue(suggestions.any { it.lookupString == "mem.hexpat" && !it.directory && it.typeText == ".hexpat" })
        assertTrue(suggestions.any { it.lookupString == "ctype.hexpat" && !it.directory })
        assertTrue(suggestions.any { it.lookupString == "io.pat" && !it.directory && it.typeText == ".pat" })

        val (angleSource, angleOffset) = withCaret("#include <hex/<caret>")
        val angleFile = tree.open("main.hexpat", angleSource)
        val angleContext = pathCompletion.detect(angleSource, angleOffset)!!
        val angleSuggestions = pathCompletion.suggestions(angleFile, angleContext)
        assertTrue(angleSuggestions.any { it.lookupString == "core.pat" && !it.directory })
        assertTrue(angleSuggestions.any { it.lookupString == "impl" && it.directory && it.typeText == "folder" })
        assertTrue(angleSuggestions.indexOfFirst { it.directory } < angleSuggestions.indexOfFirst { !it.directory })

        val (rootSource, rootOffset) = withCaret("#include <caret>")
        val rootFile = tree.open("main.hexpat", rootSource)
        val rootContext = pathCompletion.detect(rootSource, rootOffset)!!
        val rootSuggestions = pathCompletion.suggestions(rootFile, rootContext)
        assertTrue(rootSuggestions.any { it.lookupString == "local.hexpat" && !it.directory })
        assertTrue(rootSuggestions.any { it.lookupString == "lib" && it.directory })
        assertTrue(rootSuggestions.any { it.lookupString == "hex" && it.directory })
        assertTrue(rootSuggestions.none { it.lookupString == "main.hexpat" })
    }

    @Test
    fun `completes dotted import paths from project and internal libraries`() {
        val tree = project("import <caret>")
        val (source, offset) = withCaret("import <caret>")
        val file = tree.open("main.hexpat", source)
        val pathCompletion = PathCompletion(tree.workspace)
        val rootContext = pathCompletion.detect(source, offset)!!
        val rootSuggestions = pathCompletion.suggestions(file, rootContext)
        assertTrue(rootSuggestions.any { it.lookupString == "hex" && it.directory })
        assertTrue(rootSuggestions.any { it.lookupString == "std" && it.directory })
        assertTrue(rootSuggestions.any { it.lookupString == "type" && it.directory })
        assertTrue(rootSuggestions.any { it.lookupString == "local" && !it.directory })
        assertTrue(rootSuggestions.any { it.lookupString == "pe" && !it.directory })
        assertTrue(rootSuggestions.none { it.lookupString == "main" })

        val (stdSource, stdOffset) = withCaret("import std.<caret>")
        val stdFile = tree.open("main.hexpat", stdSource)
        val stdContext = pathCompletion.detect(stdSource, stdOffset)!!
        val stdSuggestions = pathCompletion.suggestions(stdFile, stdContext)
        assertTrue(stdSuggestions.any { it.lookupString == "mem" && !it.directory })
        assertTrue(stdSuggestions.any { it.lookupString == "ctype" && !it.directory })
        assertTrue(stdSuggestions.any { it.lookupString == "io" && !it.directory })

        val (deepSource, deepOffset) = withCaret("import hex.impl.<caret>")
        val deepFile = tree.open("main.hexpat", deepSource)
        val deepContext = pathCompletion.detect(deepSource, deepOffset)!!
        val deepSuggestions = pathCompletion.suggestions(deepFile, deepContext)
        assertEquals(listOf("imhex_check"), deepSuggestions.map { it.lookupString })

        val (wildcardSource, wildcardOffset) = withCaret("import * from st<caret>")
        val wildcardFile = tree.open("main.hexpat", wildcardSource)
        val wildcardContext = pathCompletion.detect(wildcardSource, wildcardOffset)!!
        val wildcardSuggestions = pathCompletion.suggestions(wildcardFile, wildcardContext)
        assertTrue(wildcardSuggestions.any { it.lookupString == "std" && it.directory })
    }

    @Test
    fun `path completion items insert separators and delimiters once`() {
        val tree = project("#include \"std/<caret>")
        val (source, offset) = withCaret("#include \"std/<caret>")
        val file = tree.open("main.hexpat", source)
        val engine = CompletionEngine(tree.workspace)
        val items = engine.completion(file, offset).items()
        val mem = items.firstOrNull { it.label == "mem.hexpat" }
        assertNotNull(mem)
        assertEquals(CompletionItemKind.File, mem.kind)
        assertEquals(".hexpat", mem.labelDetails?.description)
        val memEdit = (mem.textEdit as TextEditOrInsert.Edit).value
        assertEquals("mem.hexpat\"", memEdit.newText)
        assertEquals(file.source.offsetToPosition(offset), memEdit.range.end)

        // Existing closing quote is consumed by the edit instead of duplicated.
        val (closedSource, closedOffset) = withCaret("#include \"std/<caret>\"")
        assertEquals(closedSource.length, closedOffset + 1)
        val closedFile = tree.open("main.hexpat", closedSource)
        val closedItems = engine.completion(closedFile, closedOffset).items()
        val closedMem = closedItems.first { it.label == "mem.hexpat" }
        val closedEdit = (closedMem.textEdit as TextEditOrInsert.Edit).value
        assertEquals("mem.hexpat\"", closedEdit.newText)
        assertEquals(closedOffset + 1, closedFile.source.positionToOffset(closedEdit.range.end))

        // Directory inserts its separator and reports "/" as tail text.
        val (angleSource, angleOffset) = withCaret("#include <hex/<caret>")
        val angleItems = engine.completion(tree.open("main.hexpat", angleSource), angleOffset).items()
        val impl = angleItems.first { it.label == "impl" }
        assertEquals(CompletionItemKind.Folder, impl.kind)
        assertEquals("/", impl.labelDetails?.detail)
        assertEquals("folder", impl.labelDetails?.description)
        assertEquals("impl/", (impl.textEdit as TextEditOrInsert.Edit).value.newText)

        // Missing delimiter on an empty include inserts the opening quote too.
        val (emptySource, emptyOffset) = withCaret("#include <caret>")
        val emptyItems = engine.completion(tree.open("main.hexpat", emptySource), emptyOffset).items()
        val local = emptyItems.first { it.label == "local.hexpat" }
        assertEquals("\"local.hexpat\"", (local.textEdit as TextEditOrInsert.Edit).value.newText)

        // Dotted imports append "." for directories and no closing delimiter.
        val (dottedSource, dottedOffset) = withCaret("import <caret>")
        val dottedItems = engine.completion(tree.open("main.hexpat", dottedSource), dottedOffset).items()
        val std = dottedItems.first { it.label == "std" }
        assertEquals(".", std.labelDetails?.detail)
        assertEquals("std.", (std.textEdit as TextEditOrInsert.Edit).value.newText)
        val localImport = dottedItems.first { it.label == "local" }
        assertEquals("local", (localImport.textEdit as TextEditOrInsert.Edit).value.newText)
    }

    @Test
    fun `completion classifies built-in types as types and lists symbols and macros`() {
        val tree = project(
            """
            #define MAGIC 42
            struct Header {
                u32 magic;
            };
            fn helper(u32 value) {
                Header header;
                return value;
            };
            """.trimIndent()
        )
        val file = tree.open("main.hexpat")
        val engine = CompletionEngine(tree.workspace)
        val result = engine.completion(file, 0).items()
        val u8 = result.first { it.label == "u8" }
        assertEquals(CompletionItemKind.TypeParameter, u8.kind)
        assertEquals("type", u8.detail)
        val struct = result.first { it.label == "struct" }
        assertEquals(CompletionItemKind.Keyword, struct.kind)
        assertEquals("keyword", struct.detail)

        val header = result.first { it.label == "Header" }
        assertEquals(CompletionItemKind.Struct, header.kind)
        assertEquals("struct", header.detail)
        val magic = result.first { it.label == "magic" }
        assertEquals(CompletionItemKind.Field, magic.kind)
        assertEquals("field", magic.detail)
        val value = result.first { it.label == "value" }
        assertEquals(CompletionItemKind.Variable, value.kind)
        assertEquals("parameter", value.detail)
        val macro = result.first { it.label == "MAGIC" }
        assertEquals(CompletionItemKind.Constant, macro.kind)
        assertEquals("macro", macro.detail)
        // Names are deduplicated across declarations and macros.
        assertEquals(1, result.count { it.label == "MAGIC" })

        val resolved = engine.resolve(macro)
        val doc = (resolved.documentation as? Documentation.Markup)?.value
        assertNotNull(doc)
        assertEquals(MarkupKind.Markdown, doc.kind)
        assertTrue(doc.value.contains("#define MAGIC 42"))
    }

    @Test
    fun `completion includes visible declarations from imported files`() {
        val tree = project("import std.mem;\nimport lib.core;\nfn run() {\n    \n};")
        val file = tree.open("main.hexpat")
        val engine = CompletionEngine(tree.workspace)
        val items = engine.completion(file, 4).items()
        val align = items.firstOrNull { it.label == "align" }
        assertNotNull(align)
        assertEquals("function", align.detail)
        // std/mem.hexpat exports only its namespace and its members; nested fields are hidden.
        val coreValue = items.firstOrNull { it.label == "coreValue" }
        assertNotNull(coreValue)
        assertNull(items.firstOrNull { it.label == "v" })
    }

    @Test
    fun `completion is suppressed inside comments`() {
        val tree = project("/* comment\n<caret>\n*/")
        val (source, offset) = withCaret("/* comment\n<caret>\n*/")
        val file = tree.open("main.hexpat", source)
        val items = CompletionEngine(tree.workspace).completion(file, offset).items()
        assertTrue(items.isEmpty())
    }

    @Test
    fun `qualified completion resolves members from types aliases and imported namespaces`() {
        val tree = project("")
        val engine = CompletionEngine(tree.workspace)
        val qualified = QualifiedCompletion(tree.workspace)

        val structSource = "struct Header {\n    u32 magic;\n};\nfn main() {\n    Header h;\n    h."
        val structFile = tree.open("main.hexpat", structSource)
        val structContext = qualified.detect(structFile, structSource.length)!!
        assertEquals(QualifiedKind.MEMBER, structContext.kind)
        assertTrue(structContext.owner is Resolved.Symbol)
        assertEquals("", structContext.prefix)
        val structItems = engine.completion(structFile, structSource.length).items()
        assertEquals(listOf("magic"), structItems.map { it.label })
        assertEquals(CompletionItemKind.Field, structItems.single().kind)

        val aliasSource = "struct Header {\n    u32 magic;\n};\nusing Alias = Header;\nfn main() {\n    Alias h;\n    h."
        val aliasFile = tree.open("main.hexpat", aliasSource)
        val aliasItems = engine.completion(aliasFile, aliasSource.length).items()
        assertEquals(listOf("magic"), aliasItems.map { it.label })

        val nsSource = "import std.mem;\nfn main() {\n    std::mem::"
        val nsFile = tree.open("main.hexpat", nsSource)
        val nsContext = qualified.detect(nsFile, nsSource.length)!!
        assertEquals(QualifiedKind.NAMESPACE, nsContext.kind)
        val nsOwner = nsContext.owner as Resolved.Symbol
        assertEquals("namespace_declaration", nsOwner.decl.type)
        val nsItems = engine.completion(nsFile, nsSource.length).items()
        assertEquals(listOf("align"), nsItems.map { it.label })

        val aliasImportSource = "import std.ctype as c;\nfn main() {\n    c::"
        val aliasImportFile = tree.open("main.hexpat", aliasImportSource)
        val aliasContext = qualified.detect(aliasImportFile, aliasImportSource.length)!!
        val aliasOwner = aliasContext.owner as Resolved.Symbol
        assertEquals("namespace_declaration", aliasOwner.decl.type)
        val aliasImportedItems = engine.completion(aliasImportFile, aliasImportSource.length).items()
        assertEquals(listOf("isdigit"), aliasImportedItems.map { it.label })

        val prefixSource = "import std.mem;\nfn main() {\n    std::mem::al"
        val prefixFile = tree.open("main.hexpat", prefixSource)
        val prefixItems = engine.completion(prefixFile, prefixSource.length).items()
        assertEquals(listOf("align"), prefixItems.map { it.label })
    }

    @Test
    fun `member resolution follows qualified imported types`() {
        val tree = project(
            """
            import std.mem;
            fn main() {
                std::mem::Endian endian;
                return endian.Native;
            };
            """.trimIndent()
        )
        // Override std/mem.hexpat with an enum-containing namespace.
        tree.fs.addFile(
            "/root/std/mem.hexpat",
            "namespace auto std::mem {\n    enum Endian : u8 {\n        Native = 0,\n    };\n};",
        )
        val file = tree.open("main.hexpat")
        val imported = tree.open("std/mem.hexpat")
        val nativeEntry = imported.declarations("Native").single()
        val usage = file.identifiers("Native").single()
        val resolved = tree.workspace.resolver.resolve(usage, file)
        assertTrue(resolved is Resolved.Symbol)
        assertEquals(nativeEntry.key, (resolved as Resolved.Symbol).decl.key)
    }
}
