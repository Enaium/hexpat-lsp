package cn.enaium.hexpat.lsp

import cn.enaium.hexpat.lsp.analysis.DocComments
import cn.enaium.hexpat.lsp.analysis.Formatter
import cn.enaium.hexpat.lsp.analysis.Formatter.SpacingRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DocsAndFormattingTest {
    @Test
    fun `spacing rules normalize blocks and operators`() {
        val blockStart = Formatter.rule("block", "{", "u32")
        assertEquals(SpacingRule(0, 1), blockStart)
        val blockEnd = Formatter.rule("block", ";", "}")
        assertEquals(SpacingRule(0, 1), blockEnd)
        assertEquals(SpacingRule(1), Formatter.rule("assignment_statement", "=", "1"))
        assertEquals(SpacingRule(1), Formatter.rule("parameter_list", ",", "u32"))
        assertEquals(SpacingRule(0), Formatter.rule("call_expression", "foo", "("))
        assertEquals(SpacingRule(1), Formatter.rule("if_statement", "if", "("))
        assertEquals(SpacingRule(0), Formatter.rule("qualified_identifier", "std", "::"))
        assertEquals(SpacingRule(0), Formatter.rule("unary_expression", "!", "flag"))
        assertEquals(SpacingRule(0), Formatter.rule("block", "{", "}"))
        assertEquals(SpacingRule(0), Formatter.rule("template_argument_list", "u32", ">"))
        assertEquals(SpacingRule(1), Formatter.rule("binary_expression", "a", "<"))
        assertEquals(SpacingRule(1), Formatter.rule("binary_expression", "a", ">"))
    }

    @Test
    fun `formats compact source with indentation and operator spacing`() {
        val file = TestFixture.parse("fn main(){u32 value=1+2;if(value>0){value=value-1;}return value;};")
        val formatted = Formatter.format(file, tabSize = 4, insertSpaces = true)
        assertEquals(
            """
            fn main() {
                u32 value = 1 + 2;
                if (value > 0) {
                    value = value - 1;
                }
                return value;
            };
            """.trimIndent(),
            formatted,
        )
        // Formatting is idempotent.
        assertEquals(formatted, Formatter.format(TestFixture.parse(formatted), 4, true))
    }

    @Test
    fun `formats structs enums attributes and template types`() {
        val source = """
            struct Header<T>{u32 magic;T payload;u8*ptr:u32;};
            enum Kind:u8{First=1,Second=2};
            u32 raw@0x00[[inline]];
            using Alias=Header<u32>;
            namespace auto My::NS{fn helper(u32 x){return x;};};
        """.trimIndent()
        val formatted = Formatter.format(TestFixture.parse(source), 4, true)
        val expected = """
            struct Header<T> {
                u32 magic;
                T payload;
                u8 *ptr : u32;
            };
            enum Kind : u8 {
                First = 1,
                Second = 2
            };
            u32 raw @ 0x00 [[inline]];
            using Alias = Header<u32>;
            namespace auto My::NS {
                fn helper(u32 x) {
                    return x;
                };
            };
        """.trimIndent()
        assertEquals(expected, formatted)
        assertEquals(formatted, Formatter.format(TestFixture.parse(formatted), 4, true))
    }

    @Test
    fun `keeps single-line expressions and indents continuation lists`() {
        val source = "fn add(u32 a,\nu32 b) {\nreturn a+b;\n};\n"
        val formatted = Formatter.format(TestFixture.parse(source), 4, true)
        assertEquals(
            "fn add(u32 a,\n    u32 b) {\n    return a + b;\n};\n",
            formatted,
        )
    }

    @Test
    fun `preserves existing breaks caps blank lines and supports tabs`() {
        val source = "fn main() {\n  u32 x=1;\n\n\n  return x;\n};\n"
        val spaces = Formatter.format(TestFixture.parse(source), 2, true)
        assertEquals("fn main() {\n  u32 x = 1;\n\n  return x;\n};\n", spaces)
        val tabs = Formatter.format(TestFixture.parse(source), 4, false)
        assertEquals("fn main() {\n\tu32 x = 1;\n\n\treturn x;\n};\n", tabs)
    }

    @Test
    fun `keeps empty blocks compact and formats comments`() {
        val source = "fn empty(){}\n// note\nfn one(){return 1;};\n"
        val formatted = Formatter.format(TestFixture.parse(source), 4, true)
        assertEquals(
            "fn empty() {}\n// note\nfn one() {\n    return 1;\n};\n",
            formatted,
        )
    }

    @Test
    fun `indents single-statement control flow bodies and match cases`() {
        val source = """
            bitfield Flags {
                active : 1;
                if (active == 1)
                u8 rest : 4;
            };
            fn pick(u32 value) {
                match (value) {
                    (1):
                    u32 one;
                    (_):
                    return 0;
                }
                while (value > 0)
                value = value - 1;
            };
        """.trimIndent()
        val formatted = Formatter.format(TestFixture.parse(source), 4, true)
        assertTrue(
            formatted.contains("    if (active == 1)\n        u8 rest : 4;"),
            formatted,
        )
        assertTrue(
            formatted.contains("        (1):\n            u32 one;"),
            formatted,
        )
        assertTrue(
            formatted.contains("    while (value > 0)\n        value = value - 1;"),
            formatted,
        )
        assertEquals(formatted, Formatter.format(TestFixture.parse(formatted), 4, true))
    }

    @Test
    fun `renders block doc comments as markdown`() {
        val file = TestFixture.parse(
            """
            /*!
                File level documentation.
            */
            namespace auto demo::core {
                /**
                    A type representing a selection.
                    Use `Selection` carefully.
                */
                struct Selection {
                    bool valid;
                };

                /**
                    Returns the current selection.
                    @param index The selection index
                    @param [flags] Extra flags
                    @return The current selection
                    @warning deprecated
                */
                fn get_selection(u32 index) {
                    return index;
                };

                enum Mode : u8 {
                    /**
                        First mode.
                    */
                    First = 0,
                };
            }
            """.trimIndent()
        )

        val selection = file.declarations("Selection").single()
        val selectionDoc = DocComments.markdown(file, selection)
        assertTrue(selectionDoc.contains("```hexpat\nstruct Selection\n```"))
        assertTrue(selectionDoc.contains("A type representing a selection. Use `Selection` carefully."))

        val function = file.declarations("get_selection").single()
        val functionDoc = DocComments.markdown(file, function)
        assertTrue(functionDoc.contains("```hexpat\nfn get_selection(u32 index)\n```"))
        assertTrue(functionDoc.contains("**Parameters**"))
        assertTrue(functionDoc.contains("- `index` — The selection index"))
        assertTrue(functionDoc.contains("- `[flags]` — Extra flags"))
        assertTrue(functionDoc.contains("**Returns:** The current selection"))
        assertTrue(functionDoc.contains("**Warning:** deprecated"))

        val enumEntry = file.declarations("First").single()
        val enumDoc = DocComments.markdown(file, enumEntry)
        assertTrue(enumDoc.contains("```hexpat\nenum entry First\n```"))
        assertTrue(enumDoc.contains("First mode."))

        val namespace = file.declarations("core").single()
        val namespaceDoc = DocComments.markdown(file, namespace)
        assertTrue(namespaceDoc.contains("```hexpat\nnamespace demo::core\n```"))
        assertTrue(namespaceDoc.contains("File level documentation."))

        // Quick info summary.
        val parsed = DocComments.parse(DocComments.extractBefore(file, function.node)!!)
        assertEquals("Returns the current selection.", DocComments.summary(parsed))
    }

    @Test
    fun `does not treat regular comments as documentation`() {
        val file = TestFixture.parse(
            """
            /* Ordinary comment. */
            u32 value = 1;

            fn plain() {
                return value;
            };
            """.trimIndent()
        )
        val value = file.declarations("value").single()
        val doc = DocComments.markdown(file, value)
        assertTrue(doc.contains("```hexpat\nvariable value\n```"))
        assertFalse(doc.contains("Ordinary comment."))
        assertNull(DocComments.extractBefore(file, file.declarations("plain").single().node))
        // `/**/` is not a doc comment.
        val emptyDoc = TestFixture.parse("/**/\nu32 x;")
        assertNull(DocComments.extractBefore(emptyDoc, emptyDoc.declarations("x").single().node))
    }

    @Test
    fun `doc comments render params and tags with trailing continuation lines`() {
        val file = TestFixture.parse(
            """
            /**
             * Helper.
             * @param value first line
             *   second line
             * @tparam T type parameter
             * @note see docs
             */
            fn f(u32 value) { return value; };
            """.trimIndent()
        )
        val function = file.declarations("f").single()
        val doc = DocComments.markdown(file, function)
        assertTrue(doc.contains("- `value` — first line second line"))
        assertTrue(doc.contains("- `T` — type parameter"))
        assertTrue(doc.contains("**Note:** see docs"))
    }

    @Test
    fun `macro signatures render defined body`() {
        val file = TestFixture.parse("#define ADD(a, b) ((a) + (b))\n")
        val macro = file.analysis.macros.single()
        assertEquals("#define ADD(a, b) ((a) + (b))", DocComments.macroSignature(macro))
        assertNotNull(DocComments.macroMarkdown(macro).let { it })
    }
}
