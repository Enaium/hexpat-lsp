package cn.enaium.hexpat.lsp

import cn.enaium.hexpat.lsp.analysis.ByteSpan
import cn.enaium.hexpat.lsp.analysis.HexpatFileResolver
import cn.enaium.hexpat.lsp.analysis.HexpatParsing
import cn.enaium.hexpat.lsp.analysis.Resolved
import cn.enaium.hexpat.lsp.syntax.SourceText
import cn.enaium.lsp.model.Position
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CoreResolutionTest {
    private val source = """
        enum Opcode : u8 {
            Nop = 0x00,
            Load = 0x10 ... 0x1F,
        };

        struct Header<T> {
            u32 magic;
            T payload;
            u32 computed = magic;
            u8 *ptr : u32;
        };

        bitfield Flags {
            active : 1;
            if (active == 1)
                u8 rest : 4;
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
                u32 local = 1;
                u32 nested = local + input;
                u32 result = My::NS::helper(local);
                result = result + nested;
            }
            u32 after = local;
            return after;
        };

        u32 global = process(1, 2);
    """.trimIndent()

    private fun file() = TestFixture.parse(source)

    @Test
    fun `parses hexpat tree and declarations`() {
        val file = file()
        assertTrue(file.syntaxIssues.isEmpty(), "unexpected syntax issues: ${file.syntaxIssues}")
        assertEquals("program", file.root.type)
        val header = file.declarations("Header").single()
        assertEquals("struct_declaration", header.type)
        assertEquals("Header", file.textOf(header.nameNode))
        val t = file.declarations("T").single()
        assertEquals("template_parameter", t.type)
        val magic = file.declarations("magic").single()
        assertEquals("variable_declarator", magic.type)
        val ns = file.declarations("NS").single()
        assertEquals("namespace_declaration", ns.type)
        assertEquals("My::NS", ns.qualifiedName)
        val ptr = file.declarations("ptr").single()
        assertEquals("pointer_declarator", ptr.type)
        val opcode = file.declarations("Nop").single()
        assertEquals("enum_entry", opcode.type)
    }

    @Test
    fun `syntax errors are reported`() {
        val file = TestFixture.parse("struct Broken { u32 ; }; fn (")
        assertTrue(file.syntaxIssues.isNotEmpty())
    }

    @Test
    fun `parameters and function references resolve`() {
        val file = file()
        val workspace = TestWorkspace(emptyMap()).workspace
        val resolver = workspace.resolver
        val process = file.declarations("process").single()
        val inputDecl = file.declarations("input").first()
        val inputUsage = file.identifiers("input").last()
        assertEquals(inputDecl.key, (resolver.resolve(inputUsage, file) as Resolved.Symbol).decl.key)

        val helperDecl = file.declarations("helper").single()
        val localUsage = file.identifiers("helper").first { it !== helperDecl.nameNode }
        assertEquals(helperDecl.key, (resolver.resolve(localUsage, file) as Resolved.Symbol).decl.key)

        val processUsage = file.identifiers("process").first { it !== process.nameNode }
        assertEquals(process.key, (resolver.resolve(processUsage, file) as Resolved.Symbol).decl.key)
    }

    @Test
    fun `lexical scopes shadow outer declarations`() {
        val file = file()
        val workspace = TestWorkspace(emptyMap()).workspace
        val resolver = workspace.resolver
        val locals = file.declarations("local")
        assertEquals(2, locals.size)
        val outer = locals.minBy { it.node.startByte }
        val inner = locals.maxBy { it.node.startByte }
        // Inside the if-block, `local` resolves to the inner declaration.
        val usages = file.identifiers("local")
        val nested = usages.filter { u ->
            val resolved = resolver.resolve(u, file) as? Resolved.Symbol
            resolved?.decl?.key == inner.key
        }
        assertTrue(nested.isNotEmpty())
        val afterUsage = usages.last()
        assertEquals(outer.key, (resolver.resolve(afterUsage, file) as Resolved.Symbol).decl.key)
    }

    @Test
    fun `types templates fields aliases and bitfield fields resolve`() {
        val file = file()
        val workspace = TestWorkspace(emptyMap()).workspace
        val resolver = workspace.resolver
        val magicDecl = file.declarations("magic").single()
        val computedValue = file.identifiers("magic").first { it !== magicDecl.nameNode }
        assertEquals(magicDecl.key, (resolver.resolve(computedValue, file) as Resolved.Symbol).decl.key)

        val payloadDecl = file.declarations("payload").single()
        val tDecl = file.declarations("T").single()
        val tUsage = file.identifiers("T").first { it !== tDecl.nameNode }
        assertEquals(tDecl.key, (resolver.resolve(tUsage, file) as Resolved.Symbol).decl.key)
        assertEquals("T", resolver.declaredTypeName(payloadDecl))

        val headerFieldMagic = file.identifiers("magic").last()
        assertEquals(magicDecl.key, (resolver.resolve(headerFieldMagic, file) as Resolved.Symbol).decl.key)

        val activeDecl = file.declarations("active").single()
        val activeUsage = file.identifiers("active").first { it !== activeDecl.nameNode }
        assertEquals(activeDecl.key, (resolver.resolve(activeUsage, file) as Resolved.Symbol).decl.key)

        val headerAlias = file.declarations("Alias").single()
        val headerVar = file.declarations("header").single()
        assertEquals("Alias", resolver.declaredTypeName(headerVar))
        assertEquals("Header<u32>", HexpatFileResolver.let { file.source.sliceBytes(headerAlias.node.startByte, headerAlias.node.endByte).substringAfter("=").trim().trimEnd(';') })
    }

    @Test
    fun `qualified identifiers resolve through enum and namespace members`() {
        val file = file()
        val workspace = TestWorkspace(emptyMap()).workspace
        val resolver = workspace.resolver
        val nop = file.declarations("Nop").single()
        val opcode = file.declarations("Opcode").single()
        val opcodeSegments = file.identifiers("Opcode")
        // second occurrence is inside Opcode::Nop
        val qualifiedOpcode = opcodeSegments.last()
        assertEquals(opcode.key, (resolver.resolve(qualifiedOpcode, file) as Resolved.Symbol).decl.key)
        val nopUsage = file.identifiers("Nop").first { it !== nop.nameNode }
        assertEquals(nop.key, (resolver.resolve(nopUsage, file) as Resolved.Symbol).decl.key)

        val helperDecl = file.declarations("helper").single()
        val helperUsage = file.identifiers("helper").first { it !== helperDecl.nameNode }
        assertEquals(helperDecl.key, (resolver.resolve(helperUsage, file) as Resolved.Symbol).decl.key)

        val nsDecl = file.declarations("NS").single()
        val mySegment = file.identifiers("My").last()
        assertEquals(nsDecl.key, (resolver.resolve(mySegment, file) as Resolved.Symbol).decl.key)
        val nsSegment = file.identifiers("NS").first { it !== nsDecl.nameNode }
        assertEquals(nsDecl.key, (resolver.resolve(nsSegment, file) as Resolved.Symbol).decl.key)
    }

    @Test
    fun `macro references resolve from define directives`() {
        val file = TestFixture.parse(
            """
            #define MAGIC 42
            fn main() {
                return MAGIC;
            };
            """.trimIndent()
        )
        val workspace = TestWorkspace(emptyMap()).workspace
        assertEquals("MAGIC", file.analysis.macros.single().name)
        val usage = file.identifiers("MAGIC").single()
        val resolved = workspace.resolver.resolve(usage, file)
        assertTrue(resolved is Resolved.Macro)
        assertEquals("MAGIC", (resolved as Resolved.Macro).macro.name)
    }

    @Test
    fun `type inference resolves struct members and aliases`() {
        val file = TestFixture.parse(
            """
            struct Header {
                u32 magic;
                u16 version;
            };
            using HeaderAlias = Header;
            fn main() {
                HeaderAlias header;
                u32 value = header.magic;
                Header h2;
                u16 v = h2.version;
                return value;
            };
            """.trimIndent()
        )
        val workspace = TestWorkspace(emptyMap()).workspace
        val resolver = workspace.resolver
        val magicField = file.declarations("magic").single()
        val magicUsage = file.identifiers("magic").last()
        assertEquals(magicField.key, (resolver.resolve(magicUsage, file) as Resolved.Symbol).decl.key)
        val versionField = file.declarations("version").single()
        val versionUsage = file.identifiers("version").last()
        assertEquals(versionField.key, (resolver.resolve(versionUsage, file) as Resolved.Symbol).decl.key)
        assertEquals("u32", resolver.declaredTypeName(magicField))
    }

    @Test
    fun `include and import parsing`() {
        val include = HexpatParsing.parseIncludeDirective("#include <std/core.pat>")!!
        assertEquals("std/core.pat", include.path)
        assertTrue(include.angle)
        assertTrue(HexpatParsing.parseIncludeDirective("#include \"local.hexpat\"")!!.path == "local.hexpat")

        val dotted = HexpatParsing.parseImportDeclaration("import std.mem;")!!
        assertEquals("std.mem", dotted.path)
        assertEquals(listOf("std", "mem"), dotted.pathSegments)
        assertNull(dotted.alias)
        assertTrue(!dotted.pathIsString)

        val alias = HexpatParsing.parseImportDeclaration("import std.ctype as c;")!!
        assertEquals("std.ctype", alias.path)
        assertEquals("c", alias.alias)

        val wildcard = HexpatParsing.parseImportDeclaration("import * from pe as Executable;")!!
        assertTrue(wildcard.wildcard)
        assertEquals("pe", wildcard.path)
        assertEquals("Executable", wildcard.alias)

        val stringImport = HexpatParsing.parseImportDeclaration("import \"tools/match.pat\";")!!
        assertTrue(stringImport.pathIsString)
        assertEquals("tools/match.pat", stringImport.path)
        assertEquals(listOf("tools/match.pat"), stringImport.pathSegments)
    }

    @Test
    fun `resolves symbols through includes imports aliases and wildcard imports`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to """
                    #include "local.hexpat"
                    import std.mem;
                    import std.ctype as c;
                    import * from pe as Executable;

                    fn run(u32 value) {
                        u32 a = helper(value);
                        u32 b = std::mem::align(value, 4);
                        bool d = c::isdigit(value);
                        Executable pattern @ 0x00;
                        u32 n = nestedValue;
                        u32 g = localValue;
                        return a + b + n + g;
                    };
                """.trimIndent(),
                "local.hexpat" to """
                    #include "nested.hexpat"
                    u32 localValue = 1;
                    fn helper(u32 v) {
                        return v + nestedValue;
                    };
                """.trimIndent(),
                "nested.hexpat" to "u32 nestedValue = 2;",
                "std/mem.hexpat" to """
                    namespace auto std::mem {
                        fn align(u32 value, u32 alignment) {
                            return value;
                        };
                    };
                """.trimIndent(),
                "std/ctype.hexpat" to """
                    namespace auto std::ctype {
                        fn isdigit(u8 value) {
                            return value >= 0;
                        };
                    };
                """.trimIndent(),
                "pe.hexpat" to "u8 mz;",
            )
        )
        val workspace = tree.workspace
        val main = tree.open("main.hexpat")
        val local = tree.open("local.hexpat")
        val nested = tree.open("nested.hexpat")
        val stdMem = tree.open("std/mem.hexpat")
        val stdCtype = tree.open("std/ctype.hexpat")
        val pe = tree.open("pe.hexpat")
        val resolver = workspace.resolver

        assertTrue(workspace.importedFiles(main).any { it.source.path.endsWith("/nested.hexpat") })

        val helperDecl = local.declarations("helper").single()
        val helperUsage = main.identifiers("helper").single()
        assertEquals(helperDecl.key, (resolver.resolve(helperUsage, main) as Resolved.Symbol).decl.key)

        val localValueDecl = local.declarations("localValue").single()
        assertEquals(localValueDecl.key, (resolver.resolve(main.identifiers("localValue").single(), main) as Resolved.Symbol).decl.key)

        val nestedDecl = nested.declarations("nestedValue").single()
        assertEquals(nestedDecl.key, (resolver.resolve(main.identifiers("nestedValue").single(), main) as Resolved.Symbol).decl.key)

        val alignDecl = stdMem.declarations("align").single()
        assertEquals(alignDecl.key, (resolver.resolve(main.identifiers("align").single(), main) as Resolved.Symbol).decl.key)

        val stdSegment = main.identifiers("std").single { it.parent?.type == "qualified_identifier" }
        val stdResolved = resolver.resolve(stdSegment, main)
        assertTrue(stdResolved is Resolved.FileTarget && stdResolved.path.endsWith("/std/mem.hexpat"))
        val memSegment = main.identifiers("mem").single { it.parent?.type == "qualified_identifier" }
        val memResolved = resolver.resolve(memSegment, main)
        assertTrue(memResolved is Resolved.FileTarget && memResolved.path.endsWith("/std/mem.hexpat"))
        val cSegment = main.identifiers("c").single { it.parent?.type == "qualified_identifier" }
        val cResolved = resolver.resolve(cSegment, main)
        assertTrue(cResolved is Resolved.FileTarget && cResolved.path.endsWith("/std/ctype.hexpat"))

        val isdigitDecl = stdCtype.declarations("isdigit").single()
        assertEquals(isdigitDecl.key, (resolver.resolve(main.identifiers("isdigit").single(), main) as Resolved.Symbol).decl.key)

        val executableUsage = main.identifiers("Executable").single { it.parent?.type != "import_declaration" }
        val executableResolved = resolver.resolve(executableUsage, main)
        assertTrue(executableResolved is Resolved.FileTarget)
        assertTrue((executableResolved as Resolved.FileTarget).path.endsWith("/pe.hexpat"))
        assertTrue(pe.declarations("mz").isNotEmpty())
    }

    @Test
    fun `source text maps bytes chars and positions`() {
        val text = "u32 x = \"héllo\";\n// 你好\n"
        val source = SourceText(text, "file:///x.hexpat", "/x.hexpat")
        val byteLen = text.encodeToByteArray().size
        assertEquals(byteLen, source.byteLength)
        for (i in 0..text.length) {
            val b = source.byteOffsetOfChar(i)
            assertEquals(i, source.charOffsetOfByte(b))
        }
        val pos = source.offsetToPosition(text.indexOf("//"))
        assertEquals(1, pos.line)
        assertEquals(0, pos.character)
        assertEquals(text.indexOf("//"), source.positionToOffset(pos))
        val second = source.offsetToPosition(text.indexOf("你"))
        assertEquals(1, second.line)
        assertEquals(3, second.character)
    }
}
