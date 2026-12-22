package cn.enaium.hexpat.lsp

import cn.enaium.hexpat.lsp.analysis.DiagnosticCodes
import cn.enaium.hexpat.lsp.analysis.DocumentSymbols
import cn.enaium.hexpat.lsp.analysis.FoldingRanges
import cn.enaium.hexpat.lsp.analysis.HexpatDiagnostics
import cn.enaium.hexpat.lsp.analysis.Resolved
import cn.enaium.hexpat.lsp.analysis.SemanticTokens
import cn.enaium.hexpat.lsp.analysis.SignatureInfo
import cn.enaium.hexpat.lsp.analysis.SemanticToken
import cn.enaium.lsp.model.DiagnosticCode
import cn.enaium.lsp.model.Documentation
import cn.enaium.lsp.model.FoldingRangeKind
import cn.enaium.lsp.model.SymbolKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LanguageServicesTest {
    @Test
    fun `folding ranges cover multiline blocks match bodies and comments`() {
        val source = """
            /* multi
               line */
            fn main() {
                if (true) {
                    return 1;
                }
            };
            fn one() { return 1; };
            enum E : u8 {
                A,
                B,
            };
        """.trimIndent()
        val file = TestFixture.parse(source)
        val ranges = FoldingRanges.compute(file)
        assertTrue(ranges.any { it.kind == FoldingRangeKind.Comment && it.startLine == 0 && it.endLine == 1 })
        assertTrue(ranges.any { it.kind == null && it.startLine == 2 && it.endLine == 6 })
        assertTrue(ranges.any { it.startLine == 3 && it.endLine == 5 })
        assertTrue(ranges.any { it.startLine == 8 && it.endLine == 11 })
        // Single-line blocks and functions are not folded.
        assertTrue(ranges.none { it.startLine == 7 && it.endLine == 7 })
        assertTrue(ranges.none { it.startLine == 3 && it.endLine == 3 })
    }

    @Test
    fun `document symbols build the structure outline`() {
        val source = """
            struct Header {
                u32 magic;
                u16 version;
            };
            fn main() {
                return 1;
            };
            namespace auto My::NS {
                enum Kind : u8 {
                    One,
                };
            };
        """.trimIndent()
        val file = TestFixture.parse(source)
        val symbols = DocumentSymbols.compute(file)
        assertEquals(listOf("Header", "main", "My::NS"), symbols.map { it.name })
        assertEquals(SymbolKind.Struct, symbols[0].kind)
        assertEquals("struct", symbols[0].detail)
        assertEquals(listOf("magic", "version"), symbols[0].children!!.map { it.name })
        assertTrue(symbols[0].children!!.all { it.kind == SymbolKind.Field && it.detail == "field" })
        assertEquals(SymbolKind.Function, symbols[1].kind)
        assertTrue(symbols[1].children.isNullOrEmpty())
        assertEquals(SymbolKind.Namespace, symbols[2].kind)
        assertEquals("My::NS", symbols[2].name)
        val kind = symbols[2].children!!.single()
        assertEquals("Kind", kind.name)
        assertEquals(SymbolKind.Enum, kind.kind)
        assertEquals(listOf("One"), kind.children!!.map { it.name })
        assertEquals(SymbolKind.EnumMember, kind.children!!.single().kind)

        // Selection range covers only the name; range covers the whole declaration.
        val header = symbols[0]
        assertEquals(0, header.range.start.line)
        assertEquals(0, header.range.start.character)
        assertEquals(3, header.range.end.line)
        assertEquals(7, header.selectionRange.start.character)
        assertEquals(13, header.selectionRange.end.character)
    }

    @Test
    fun `semantic tokens classify declarations usages and syntax`() {
        val source = """
            enum Opcode : u8 {
                Nop,
            };
            struct Header<T> {
                u32 magic;
                T payload;
            };
            #define MAGIC 42
            Header<u8> header @ 0x10;
            fn process(u32 input) {
                u32 local = input + 1;
                Opcode op = Opcode::Nop;
                header.magic = local;
                return local + MAGIC;
            };
            u32 global = process(1);
            u32 raw @ 0x00 [[inline]];
        """.trimIndent()
        val file = TestFixture.parse(source)
        val workspace = TestWorkspace(emptyMap()).workspace
        val generator = SemanticTokens(workspace)
        val tokens = generator.rawTokens(file)
        val sourceText = file.source

        fun tokenFor(node: cn.enaium.hexpat.lsp.syntax.SyntaxNode): SemanticToken? {
            val start = sourceText.charOffsetOfByte(node.startByte)
            return tokens.firstOrNull { it.startChar == start && it.endChar == sourceText.charOffsetOfByte(node.endByte) }
        }

        fun tokenForIdentifier(text: String, occurrence: Int): SemanticToken {
            val ids = file.identifiers(text)
            return tokenFor(ids[occurrence]) ?: error("no token for $text#$occurrence")
        }

        val processDecl = file.declarations("process").single()
        assertEquals(SemanticTokens.FUNCTION, tokenFor(processDecl.nameNode)!!.type)
        assertTrue(tokenFor(processDecl.nameNode)!!.modifiers and SemanticTokens.DECLARATION != 0)
        val processUsage = file.identifiers("process").first { it !== processDecl.nameNode }
        assertEquals(SemanticTokens.FUNCTION, tokenFor(processUsage)!!.type)
        assertEquals(0, tokenFor(processUsage)!!.modifiers)

        val headerDecl = file.declarations("Header").single()
        assertEquals(SemanticTokens.STRUCT, tokenFor(headerDecl.nameNode)!!.type)
        val headerUsage = file.identifiers("Header").first { it !== headerDecl.nameNode }
        assertEquals(SemanticTokens.STRUCT, tokenFor(headerUsage)!!.type)

        val templateDecl = file.declarations("T").single()
        assertEquals(SemanticTokens.TYPE_PARAMETER, tokenFor(templateDecl.nameNode)!!.type)
        val templateUsage = file.identifiers("T").first { it !== templateDecl.nameNode }
        assertEquals(SemanticTokens.TYPE_PARAMETER, tokenFor(templateUsage)!!.type)

        val magicField = file.declarations("magic").single()
        assertEquals(SemanticTokens.PROPERTY, tokenFor(magicField.nameNode)!!.type)
        assertTrue(tokenFor(magicField.nameNode)!!.modifiers and SemanticTokens.DECLARATION != 0)
        val magicUsage = file.identifiers("magic").last()
        assertEquals(SemanticTokens.PROPERTY, tokenFor(magicUsage)!!.type)

        val inputDecl = file.declarations("input").first()
        assertEquals(SemanticTokens.PARAMETER, tokenFor(inputDecl.nameNode)!!.type)
        val inputUsage = file.identifiers("input").first { it !== inputDecl.nameNode }
        assertEquals(SemanticTokens.PARAMETER, tokenFor(inputUsage)!!.type)

        val localDecl = file.declarations("local").first()
        assertEquals(SemanticTokens.VARIABLE, tokenFor(localDecl.nameNode)!!.type)
        assertTrue(tokenFor(localDecl.nameNode)!!.modifiers and SemanticTokens.DECLARATION != 0)
        assertEquals(SemanticTokens.VARIABLE, tokenFor(file.identifiers("local").first { it !== localDecl.nameNode })!!.type)

        val globalDecl = file.declarations("global").single()
        assertEquals(SemanticTokens.VARIABLE, tokenFor(globalDecl.nameNode)!!.type)
        assertTrue(tokenFor(globalDecl.nameNode)!!.modifiers and SemanticTokens.STATIC != 0)

        val opcodeDecl = file.declarations("Opcode").single()
        assertEquals(SemanticTokens.ENUM, tokenFor(opcodeDecl.nameNode)!!.type)
        val opcodeUsage = file.identifiers("Opcode").first { it !== opcodeDecl.nameNode }
        assertEquals(SemanticTokens.ENUM, tokenFor(opcodeUsage)!!.type)

        val nopDecl = file.declarations("Nop").single()
        assertEquals(SemanticTokens.ENUM_MEMBER, tokenFor(nopDecl.nameNode)!!.type)
        assertTrue(tokenFor(nopDecl.nameNode)!!.modifiers and SemanticTokens.READONLY != 0)
        val nopUsage = file.identifiers("Nop").first { it !== nopDecl.nameNode }
        assertEquals(SemanticTokens.ENUM_MEMBER, tokenFor(nopUsage)!!.type)

        val inlineNode = file.identifiers("inline").single()
        assertEquals(SemanticTokens.DECORATOR, tokenFor(inlineNode)!!.type)

        val macroUsage = file.identifiers("MAGIC").single()
        assertEquals(SemanticTokens.MACRO, tokenFor(macroUsage)!!.type)

        // Built-in types and keywords get fallback highlighting.
        val u32Node = file.root.namedDescendants(true).first { it.type == "builtin_type" && file.textOf(it) == "u32" }
        val u32Token = tokenFor(u32Node)!!
        assertEquals(SemanticTokens.TYPE, u32Token.type)
        assertTrue(u32Token.modifiers and SemanticTokens.DEFAULT_LIBRARY != 0)
        val fnLeaf = file.root.leaves().first { it.type == "fn" }
        assertEquals(SemanticTokens.KEYWORD, tokenFor(fnLeaf)!!.type)

        // Encoding produces valid non-negative delta data.
        val data = generator.full(file).data
        assertTrue(data.isNotEmpty())
        assertEquals(0, data.size % 5)
        var previousLine = 0
        var previousChar = 0
        for (i in data.indices step 5) {
            val deltaLine = data[i]
            val deltaChar = data[i + 1]
            val length = data[i + 2]
            val type = data[i + 3]
            assertTrue(deltaLine >= 0)
            if (deltaLine == 0) assertTrue(deltaChar >= 0)
            assertTrue(length > 0)
            assertTrue(type in generator.legend().tokenTypes.indices)
            previousLine += deltaLine
            previousChar = if (deltaLine == 0) previousChar + deltaChar else deltaChar
        }
        assertTrue(previousLine >= 0 && previousChar >= 0)

        // Range requests only return tokens in range.
        val firstLineRange = cn.enaium.lsp.model.Range(
            cn.enaium.lsp.model.Position(0, 0),
            cn.enaium.lsp.model.Position(1, 0),
        )
        val rangeData = generator.range(file, firstLineRange).data
        assertTrue(rangeData.isNotEmpty())
        assertTrue(rangeData.size < data.size)
    }

    @Test
    fun `semantic tokens split multiline comments into per-line tokens`() {
        val file = TestFixture.parse("/* first\n   second\n   third */\nu32 x;")
        val generator = SemanticTokens(TestWorkspace(emptyMap()).workspace)
        val tokens = generator.rawTokens(file).filter { it.type == SemanticTokens.COMMENT }
        assertEquals(3, tokens.size)
        val data = generator.full(file).data
        assertEquals(0, data.size % 5)
    }

    @Test
    fun `signature help extracts function signature and parameter index`() {
        val source = """
            fn add(u8 left, u32 right) {
                return left + right;
            };
            fn main() {
                return add(1, 2);
            };
        """.trimIndent()
        val file = TestFixture.parse(source)
        val workspace = TestWorkspace(emptyMap()).workspace
        val signatureInfo = SignatureInfo(workspace)
        val callOffset = source.indexOf("add(1, 2)") + "add(1, ".length
        val call = signatureInfo.findCall(file, callOffset)
        assertNotNull(call)
        val signature = signatureInfo.signatureFor(file, call)!!
        assertEquals("add", signature.functionName)
        assertEquals(listOf("u8 left", "u32 right"), signature.parameters)
        assertNotNull(signature.declaration)
        assertEquals(1, signatureInfo.parameterIndex("(1, 2)", 4))
        assertEquals(0, signatureInfo.parameterIndex("(1, 2)", 2))
        assertEquals(1, signatureInfo.parameterIndex("(foo(1, 2), 3)", 13))
        assertEquals(0, signatureInfo.parameterIndex("(\"a,b\", 2)", 4))
        assertEquals(1, signatureInfo.parameterIndex("('a', 2)", 5))
    }

    @Test
    fun `diagnostics report syntax errors unresolved references missing imports and duplicates`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to """
                    #include "does/not/exist.hexpat"
                    #include <>
                    import missing.module;
                    #define
                    u32 value = unknownIdentifier;
                    struct Header {
                        u32 field;
                        u32 field;
                    };
                    fn main() {
                        u32 local;
                        u32 local;
                        return value;
                    };
                """.trimIndent(),
            )
        )
        val file = tree.open("main.hexpat")
        val diagnostics = HexpatDiagnostics.build(tree.workspace, file)
        fun codes() = diagnostics.mapNotNull { (it.code as? DiagnosticCode.StringValue)?.value }
        assertTrue(DiagnosticCodes.UNRESOLVED_INCLUDE in codes(), codes().toString())
        assertTrue(DiagnosticCodes.MALFORMED_INCLUDE in codes(), codes().toString())
        assertTrue(DiagnosticCodes.UNRESOLVED_IMPORT in codes(), codes().toString())
        assertTrue(DiagnosticCodes.MALFORMED_DEFINE in codes(), codes().toString())
        assertTrue(DiagnosticCodes.UNRESOLVED_REFERENCE in codes(), codes().toString())
        assertTrue(DiagnosticCodes.DUPLICATE_DECLARATION in codes(), codes().toString())
        val unresolved = diagnostics.first { (it.code as? DiagnosticCode.StringValue)?.value == DiagnosticCodes.UNRESOLVED_REFERENCE }
        val message = (unresolved.message as Documentation.StringValue).value
        assertTrue(message.contains("unknownIdentifier"), message)
        val duplicates = diagnostics.filter { (it.code as? DiagnosticCode.StringValue)?.value == DiagnosticCodes.DUPLICATE_DECLARATION }
        assertEquals(2, duplicates.size)
        assertTrue(duplicates.all { (it.message as Documentation.StringValue).value.contains("Duplicate declaration") })
        for (diagnostic in diagnostics) {
            assertEquals("hexpat", diagnostic.source)
            assertNotNull(diagnostic.severity)
        }
    }

    @Test
    fun `valid files produce no diagnostics`() {
        val source = """
            enum Opcode : u8 {
                Nop = 0x00,
            };

            struct Header<T> {
                u32 magic;
                T payload;
            };

            using Alias = Header<u32>;

            namespace auto My::NS {
                fn helper(u32 x) {
                    return x;
                };
            };

            fn process(u32 input, u32 count) {
                Alias header @ 0x00;
                u32 local = input + count;
                Opcode op = Opcode::Nop;
                u32 memberValue = header.magic;
                if (local > 0) {
                    u32 nested = local + input;
                    u32 result = My::NS::helper(local);
                    return result + nested + memberValue;
                }
                return local;
            };

            u32 global = process(1, 2);
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val diagnostics = HexpatDiagnostics.build(tree.workspace, file)
        val summary = diagnostics.joinToString("\n") {
            "${(it.code as? DiagnosticCode.StringValue)?.value}: ${(it.message as Documentation.StringValue).value} @ ${it.range.start.line}:${it.range.start.character}"
        }
        assertTrue(diagnostics.isEmpty(), "expected no diagnostics, got:\n$summary")
    }

    @Test
    fun `template parameters of separate using aliases and attribute arguments are not false positives`() {
        val source = """
            namespace auto type {
                using Hex<T> = T;
                using Oct<T> = T;
                bitfield RGBA<auto R, auto G, auto B, auto A> {
                    r : R;
                    g : G;
                    b : B;
                } [[color(r, g, b), sealed]];
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val diagnostics = HexpatDiagnostics.build(tree.workspace, file)
        val summary = diagnostics.joinToString("\n") {
            "${(it.code as? DiagnosticCode.StringValue)?.value}: ${(it.message as Documentation.StringValue).value} @ ${it.range.start.line}:${it.range.start.character}"
        }
        assertTrue(diagnostics.isEmpty(), "expected no diagnostics, got:\n$summary")

        val field = file.declarations("r").single()
        val usage = file.identifiers("r").first { it !== field.nameNode }
        val resolved = tree.workspace.resolver.resolve(usage, file)
        assertTrue(resolved is Resolved.Symbol)
        assertEquals(field.key, (resolved as Resolved.Symbol).decl.key)
    }

    @Test
    fun `real ImHex RGBA bitfield attribute arguments resolve to fields`() {
        val source = """
            namespace auto type {
                bitfield RGBA<auto R, auto G, auto B, auto A> {
                    r : R;
                    g : G;
                    b : B;
                    if (A > 0) a : A;
                } [[sealed, color(std::format("{0:02X}", r, g, b))]];
            };
        """.trimIndent()
        val tree = TestWorkspace(mapOf("main.hexpat" to source))
        val file = tree.open("main.hexpat")
        val diagnostics = HexpatDiagnostics.build(tree.workspace, file)
        val unresolved = diagnostics.filter { (it.code as? DiagnosticCode.StringValue)?.value == DiagnosticCodes.UNRESOLVED_REFERENCE }
        assertTrue(unresolved.none { (it.message as Documentation.StringValue).value.contains("'r'") || (it.message as Documentation.StringValue).value.contains("'g'") || (it.message as Documentation.StringValue).value.contains("'b'") }, unresolved.map { (it.message as Documentation.StringValue).value }.toString())
    }

    @Test
    fun `syntax errors become error diagnostics`() {
        val file = TestFixture.parse("struct Broken { u32 ; }; fn (")
        val diagnostics = HexpatDiagnostics.build(TestWorkspace(emptyMap()).workspace, file)
        assertTrue(diagnostics.any { (it.code as? DiagnosticCode.StringValue)?.value == DiagnosticCodes.SYNTAX_ERROR })
        assertTrue(diagnostics.any { it.severity == cn.enaium.lsp.model.DiagnosticSeverity.Error })
    }

    @Test
    fun `unresolved member falls back to field declarations elsewhere in the file`() {
        val file = TestFixture.parse(
            """
            struct A {
                u32 shared;
            };
            fn main() {
                A a;
                return a.shared;
            };
            """.trimIndent()
        )
        val workspace = TestWorkspace(emptyMap()).workspace
        val field = file.declarations("shared").first()
        val usage = file.identifiers("shared").last()
        val resolved = workspace.resolver.resolve(usage, file)
        assertTrue(resolved is Resolved.Symbol)
        assertEquals(field.key, (resolved as Resolved.Symbol).decl.key)
    }
}
