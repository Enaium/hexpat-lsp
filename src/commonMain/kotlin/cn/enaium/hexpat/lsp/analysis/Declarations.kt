package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode

data class ByteSpan(val start: Int, val end: Int)

/** Identity of a declaration across re-parses and files. */
data class DeclKey(
    val path: String,
    val nameStartByte: Int,
    val type: String,
) {
    companion object {
        fun of(decl: Decl): DeclKey = DeclKey(
            path = pathKey(decl.file.source.path),
            nameStartByte = decl.nameNode.startByte,
            type = decl.type,
        )
    }
}

/** Indexed fields of one struct/union/bitfield (or all fields of a file). */
class FieldMembers(
    val all: List<Decl>,
    val byName: Map<String, List<Decl>>,
)

/** Identity of a `#define` macro across re-parses and files. */
data class MacroKey(
    val path: String,
    val nameStartByte: Int,
) {
    companion object {
        fun of(macro: MacroInfo): MacroKey = MacroKey(
            path = pathKey(macro.file.source.path),
            nameStartByte = macro.nameStartByte,
        )
    }
}

/** A named declaration in a hexpat file. */
class Decl(
    val file: HexpatFile,
    val node: SyntaxNode,
    val nameNode: SyntaxNode,
    val type: String,
    val name: String,
    val qualifiedName: String? = null,
) {
    val key: DeclKey by lazy(LazyThreadSafetyMode.NONE) { DeclKey.of(this) }
}

/** Parsed `#define` metadata (the whole directive is a single grammar token). */
class MacroInfo(
    val file: HexpatFile,
    val node: SyntaxNode,
    val name: String,
    val nameStartByte: Int,
    val nameEndByte: Int,
    val parameters: List<String>?,
    val body: String,
) {
    val key: MacroKey by lazy(LazyThreadSafetyMode.NONE) { MacroKey.of(this) }
}

/** Parsed `#include` directive with absolute byte range of its path. */
class IncludeInfo(
    val node: SyntaxNode,
    val path: String,
    val pathStartByte: Int,
    val pathEndByte: Int,
    val angle: Boolean,
)

/** Parsed `import` declaration with absolute byte ranges of path segments and alias. */
class ImportInfo(
    val node: SyntaxNode,
    val path: String,
    val pathSegments: List<String>,
    val alias: String?,
    val wildcard: Boolean,
    val pathIsString: Boolean,
    val pathRanges: List<ByteSpan>,
    val aliasRange: ByteSpan?,
)

/** An import binding exposed for qualified-name resolution. */
class ImportBinding(
    val keySegments: List<String>,
    val path: String,
    val pathIsString: Boolean,
    val wildcard: Boolean,
    val targetPath: String?,
)

/** Direct include/import dependency information of one file. */
class FileDependencies(
    val directPaths: List<String>,
    val bindings: List<ImportBinding>,
)

/** Syntax-level parse of `#include ...` (character offsets relative to the token). */
data class ParsedInclude(
    val path: String,
    val pathStart: Int,
    val pathEnd: Int,
    val angle: Boolean,
)

/** Syntax-level parse of an `import` declaration (character offsets relative to the declaration). */
data class ParsedImport(
    val path: String,
    val pathSegments: List<String>,
    val alias: String?,
    val wildcard: Boolean,
    val pathIsString: Boolean,
    val pathRanges: List<IntRange>,
    val aliasRange: IntRange?,
)

/** Syntax-level parse of `#define` (character offsets relative to the token). */
data class ParsedMacro(
    val name: String,
    val nameRange: IntRange,
    val parameters: List<String>?,
    val body: String,
)
