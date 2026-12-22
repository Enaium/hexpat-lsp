package cn.enaium.hexpat.lsp

import cn.enaium.hexpat.lsp.analysis.Resolved
import cn.enaium.hexpat.lsp.analysis.Resolver
import cn.enaium.hexpat.lsp.platform.PlatformEnv
import cn.enaium.hexpat.lsp.workspace.LibraryPaths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LibraryPathsTest {
    @Test
    fun `discovers macOS installation user data and configured folders`() {
        val paths = LibraryPaths.candidateIncludeDirectories(
            osName = "Mac OS X",
            env = mapOf("PATH" to ""),
            userHome = "/Users/tester",
            executablePaths = listOf("/Applications/ImHex.app/Contents/MacOS/imhex"),
            additionalFolders = listOf("/opt/custom-libs", "/opt/direct/includes"),
        )
        assertTrue("/Applications/ImHex.app/Contents/MacOS/includes" in paths)
        assertTrue("/Users/tester/Library/Application Support/imhex/includes" in paths)
        assertTrue("/opt/custom-libs/includes" in paths)
        assertTrue("/opt/direct/includes" in paths)
        assertTrue("/opt/direct/includes/includes" in paths)
    }

    @Test
    fun `discovers Linux xdg directories and executable prefix`() {
        val paths = LibraryPaths.candidateIncludeDirectories(
            osName = "Linux",
            env = mapOf(
                "XDG_DATA_HOME" to "/home/tester/.data",
                "XDG_DATA_DIRS" to "/usr/local/share:/usr/share",
                "FLATPAK_ID" to "org.werwolv.ImHex",
                "PATH" to "",
            ),
            userHome = "/home/tester",
            executablePaths = listOf("/usr/bin/imhex"),
        )
        assertTrue("/home/tester/.data/imhex/includes" in paths)
        assertTrue("/usr/local/share/imhex/includes" in paths)
        assertTrue("/usr/share/imhex/includes" in paths)
        assertTrue("/opt/imhex/includes" in paths)
        assertTrue("/app/share/imhex/includes" in paths)
        assertTrue("/home/tester/.var/app/org.werwolv.ImHex/data/imhex/includes" in paths)
        assertTrue("/usr/bin/includes" in paths)
        assertTrue("/usr/share/imhex/includes" in paths)
    }

    @Test
    fun `discovers Windows local app data and program files`() {
        val paths = LibraryPaths.candidateIncludeDirectories(
            osName = "Windows 11",
            env = mapOf(
                "LOCALAPPDATA" to "C:/Users/tester/AppData/Local",
                "ProgramFiles" to "C:/Program Files",
                "ProgramFiles(x86)" to "C:/Program Files (x86)",
                "PATH" to "",
            ),
            userHome = "C:/Users/tester",
            executablePaths = listOf("C:/Program Files/ImHex/imhex.exe"),
        )
        assertTrue("C:/Users/tester/AppData/Local/imhex/includes" in paths)
        assertTrue("C:/Users/tester/AppData/Local/Programs/ImHex/includes" in paths)
        assertTrue("C:/Program Files/ImHex/includes" in paths)
        assertTrue("C:/Program Files (x86)/ImHex/includes" in paths)
        assertTrue("C:/Program Files/share/imhex/includes" in paths)
    }

    @Test
    fun `parses additional folders from ImHex settings`() {
        val json = """
            {
              "hex.builtin.setting.folders": {
                "hex.builtin.setting.folders": ["/first/lib", "C:/second/lib"]
              }
            }
        """.trimIndent()
        assertEquals(listOf("/first/lib", "C:/second/lib"), LibraryPaths.parseAdditionalFolders(json))
        assertTrue(LibraryPaths.parseAdditionalFolders("not json").isEmpty())
        assertTrue(LibraryPaths.parseAdditionalFolders("{}").isEmpty())
        assertTrue(LibraryPaths.parseAdditionalFolders("""{"hex.builtin.setting.folders": {}}""").isEmpty())
    }

    @Test
    fun `discovers existing include directories from system paths settings and env`() {
        val fs = InMemoryFileSystem()
        fs.addFile("/home/tester/.local/share/imhex/includes/std/io.pat", "")
        fs.addFile("/custom/libs/includes/extra/thing.pat", "")
        fs.addFile("/configured/includes/conf.pat", "")
        fs.addFile("/env/includes/env.pat", "")
        fs.addFile(
            "/home/tester/.config/imhex/config/settings.json",
            """{"hex.builtin.setting.folders":{"hex.builtin.setting.folders":["/custom/libs"]}}""",
        )
        val env = PlatformEnv("Linux", "/home/tester", mapOf("HEXPAT_INCLUDE_PATH" to "/env/includes").let { map -> map::get })
        val libraryPaths = LibraryPaths(fs, env) { listOf("/configured/includes") }
        val dirs = libraryPaths.includeDirectories()
        assertTrue("/home/tester/.local/share/imhex/includes" in dirs)
        assertTrue("/custom/libs/includes" in dirs)
        assertTrue("/configured/includes" in dirs)
        assertTrue("/env/includes" in dirs)
        assertTrue(dirs.none { it.contains("/nonexistent") })

        // Cache is reset on demand.
        fs.addFile("/configured/includes2/x.pat", "")
        libraryPaths.resetCache()
        val env2 = PlatformEnv("Linux", "/home/tester", mapOf("HEXPAT_INCLUDE_PATH" to "/configured/includes2").let { map -> map::get })
        val paths2 = LibraryPaths(fs, env2) { emptyList() }.includeDirectories()
        assertTrue("/configured/includes2" in paths2)
    }

    @Test
    fun `resolves internal libraries through imports aliases and includes`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to """
                    import std.mem;
                    import std.io;
                    import std.ctype as c;
                    #include <std/io.pat>

                    fn run(u32 value) {
                        std::mem::Endian endian = std::mem::Endian::Native;
                        u128 aligned = std::mem::align_to(4, value);
                        std::print("{}", aligned);
                        bool digit = c::isdigit('7');
                        return aligned;
                    };
                """.trimIndent(),
                "/libs/includes/std/mem.pat" to """
                    namespace auto std::mem {
                        using Section = u128;
                        enum Endian : u8 {
                            Native = 0,
                            Big = 1,
                            Little = 2,
                        };
                        fn align_to(u128 alignment, u128 value) {
                            return value;
                        };
                    };
                """.trimIndent(),
                "/libs/includes/std/io.pat" to """
                    namespace auto std {
                        fn print(auto fmt, auto ... args) {
                            return 0;
                        };
                    };
                """.trimIndent(),
                "/libs/includes/std/ctype.pat" to """
                    namespace auto std::ctype {
                        fn isdigit(char c) {
                            return c >= '0' && c <= '9';
                        };
                    };
                """.trimIndent(),
            ),
            includeDirectories = listOf("/libs/includes"),
        )
        val workspace = tree.workspace
        val main = tree.open("main.hexpat")
        val resolver: Resolver = workspace.resolver

        assertEquals(
            "/libs/includes/std/mem.pat",
            workspace.resolveFile(main, "std.mem", dotted = true, relativeFirst = true),
        )
        assertEquals(
            "/libs/includes/std/ctype.pat",
            workspace.resolveFile(main, "std.ctype", dotted = true, relativeFirst = true),
        )
        assertEquals(
            "/libs/includes/std/io.pat",
            workspace.resolveFile(main, "std/io.pat", dotted = false, relativeFirst = false),
        )

        val importedPaths = workspace.importedFiles(main).map { it.source.path }
        assertTrue("/libs/includes/std/mem.pat" in importedPaths)
        assertTrue("/libs/includes/std/io.pat" in importedPaths)
        assertTrue("/libs/includes/std/ctype.pat" in importedPaths)

        val stdMem = workspace.parsedForPath("/libs/includes/std/mem.pat")!!
        val stdCtype = workspace.parsedForPath("/libs/includes/std/ctype.pat")!!
        val stdIo = workspace.parsedForPath("/libs/includes/std/io.pat")!!

        // c::isdigit resolves via the import alias.
        val cSegment = main.identifiers("c").single { it.parent?.type == "qualified_identifier" }
        val cResolved = resolver.resolve(cSegment, main)
        assertTrue(cResolved is Resolved.FileTarget && cResolved.path.endsWith("/std/ctype.pat"))

        val isdigitDecl = stdCtype.declarations("isdigit").single()
        val isdigitUsage = main.identifiers("isdigit").single()
        assertEquals(isdigitDecl.key, (resolver.resolve(isdigitUsage, main) as Resolved.Symbol).decl.key)

        // std::mem::Endian and its enum entry resolve through the namespace import.
        val endianDecl = stdMem.declarations("Endian").single()
        val nativeDecl = stdMem.declarations("Native").single()
        val endianUsages = main.identifiers("Endian")
        assertEquals(2, endianUsages.size)
        for (usage in endianUsages) {
            val resolved = resolver.resolve(usage, main)
            assertTrue(resolved is Resolved.Symbol)
            assertEquals(endianDecl.key, (resolved as Resolved.Symbol).decl.key)
        }
        val nativeUsage = main.identifiers("Native").single()
        assertEquals(nativeDecl.key, (resolver.resolve(nativeUsage, main) as Resolved.Symbol).decl.key)

        // std::mem::align_to resolves through the import binding.
        val alignDecl = stdMem.declarations("align_to").single()
        val alignUsage = main.identifiers("align_to").single()
        assertEquals(alignDecl.key, (resolver.resolve(alignUsage, main) as Resolved.Symbol).decl.key)

        // std::print resolves through the namespace path of the included/imported file.
        val printDecl = stdIo.declarations("print").single()
        val printUsage = main.identifiers("print").single()
        assertEquals(printDecl.key, (resolver.resolve(printUsage, main) as Resolved.Symbol).decl.key)
    }

    @Test
    fun `resolves transitive internal library imports`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to """
                    import type.base;
                    import hex.core;

                    fn run(hex::core::Selection selection) {
                        type::Hex<u32> hexValue;
                        hex::core::Selection current = hex::core::get_selection();
                        std::print("{}", current.size);
                        return current.valid;
                    };
                """.trimIndent(),
                "/libs/includes/type/base.pat" to """
                    #pragma once
                    import std.io;
                    import std.math;
                    namespace auto type {
                        using Hex<T> = T;
                    };
                """.trimIndent(),
                "/libs/includes/std/io.pat" to """
                    namespace auto std {
                        fn print(auto fmt, auto ... args) { return 0; };
                    };
                """.trimIndent(),
                "/libs/includes/std/math.pat" to """
                    namespace auto std::math {
                        fn max(auto a, auto b) { return a; };
                    };
                """.trimIndent(),
                "/libs/includes/hex/core.pat" to """
                    #pragma once
                    import hex.impl.imhex_check;
                    namespace auto hex::core {
                        struct Selection {
                            bool valid;
                            u64 address, size;
                        };
                        fn get_selection() {
                            Selection result;
                            return result;
                        };
                    };
                """.trimIndent(),
                "/libs/includes/hex/impl/imhex_check.pat" to "#pragma once\n",
            ),
            includeDirectories = listOf("/libs/includes"),
        )
        val workspace = tree.workspace
        val main = tree.open("main.hexpat")
        val resolver = workspace.resolver
        val importedPaths = workspace.importedFiles(main).map { it.source.path }
        assertTrue("/libs/includes/hex/impl/imhex_check.pat" in importedPaths)
        assertTrue("/libs/includes/std/io.pat" in importedPaths)
        assertTrue("/libs/includes/std/math.pat" in importedPaths)

        val hexCore = workspace.parsedForPath("/libs/includes/hex/core.pat")!!
        val typeBase = workspace.parsedForPath("/libs/includes/type/base.pat")!!
        val stdIo = workspace.parsedForPath("/libs/includes/std/io.pat")!!

        val selection = hexCore.declarations("Selection").single()
        val selectionUsages = main.identifiers("Selection")
        assertEquals(2, selectionUsages.size)
        for (usage in selectionUsages) {
            val resolved = resolver.resolve(usage, main)
            assertTrue(resolved is Resolved.Symbol, "unresolved Selection usage")
            assertEquals(selection.key, (resolved as Resolved.Symbol).decl.key)
        }
        // Fields of Selection are reachable via member access on a qualified type.
        val validField = hexCore.declarations("valid").single()
        val validUsage = main.identifiers("valid").single()
        assertEquals(validField.key, (resolver.resolve(validUsage, main) as Resolved.Symbol).decl.key)
        val sizeField = hexCore.declarations("size").single()
        val sizeUsage = main.identifiers("size").single()
        assertEquals(sizeField.key, (resolver.resolve(sizeUsage, main) as Resolved.Symbol).decl.key)

        val hexAlias = typeBase.declarations("Hex").single()
        val hexUsage = main.identifiers("Hex").single()
        assertEquals(hexAlias.key, (resolver.resolve(hexUsage, main) as Resolved.Symbol).decl.key)

        val getSelection = hexCore.declarations("get_selection").single()
        val getSelectionUsage = main.identifiers("get_selection").single()
        assertEquals(getSelection.key, (resolver.resolve(getSelectionUsage, main) as Resolved.Symbol).decl.key)

        val printDecl = stdIo.declarations("print").single()
        val printUsage = main.identifiers("print").single()
        assertEquals(printDecl.key, (resolver.resolve(printUsage, main) as Resolved.Symbol).decl.key)
        assertNotNull(resolver.resolve(main.identifiers("print").single(), main))
    }

    @Test
    fun `project library files take precedence over internal libraries`() {
        val tree = TestWorkspace(
            mapOf(
                "main.hexpat" to "import std.mem;\nu32 value = local_align(4);",
                "std/mem.hexpat" to "fn local_align(u32 x) { return x; };",
                "/libs/includes/std/mem.pat" to "fn internal_align(u32 x) { return x; };",
            ),
            includeDirectories = listOf("/libs/includes"),
        )
        val workspace = tree.workspace
        val main = tree.open("main.hexpat")
        val imported = workspace.importedFiles(main)
        assertEquals(1, imported.size)
        assertEquals("/root/std/mem.hexpat", imported.single().source.path)
        val decl = imported.single().declarations("local_align").single()
        val usage = main.identifiers("local_align").single()
        assertEquals(decl.key, (workspace.resolver.resolve(usage, main) as Resolved.Symbol).decl.key)
    }
}
