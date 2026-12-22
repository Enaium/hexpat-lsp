package cn.enaium.hexpat.lsp.analysis

/** Pure parsers for preprocessor directives and import statements. */
object HexpatParsing {
    private val IMPORT_PATTERN = Regex(
        """^\s*import\s+(?:(\*)\s+from\s+)?("(?:[^"\\]|\\.)*"|[^\s;]+)(?:\s+as\s+([A-Za-z_][A-Za-z0-9_]*(?:::[A-Za-z_][A-Za-z0-9_]*)*))?\s*;?\s*$""",
    )

    private val MACRO_PATTERN = Regex(
        """^\s*#\s*define\s+([A-Za-z_][A-Za-z0-9_]*)(?:\(([^)]*)\))?(?:\s+(.*))?$""",
    )

    /**
     * Parses a `#include` directive token. Character offsets in the result are
     * relative to [text].
     */
    fun parseIncludeDirective(text: String): ParsedInclude? {
        val hash = text.indexOf('#')
        if (hash < 0) return null
        var cursor = hash + 1
        while (cursor < text.length && text[cursor].isWhitespace()) cursor++
        if (!text.startsWith("include", cursor)) return null
        cursor += "include".length
        while (cursor < text.length && text[cursor].isWhitespace() && text[cursor] != '\n' && text[cursor] != '\r') {
            cursor++
        }
        if (cursor >= text.length) return null
        val angle: Boolean
        val start: Int
        val end: Int
        when (text[cursor]) {
            '<' -> {
                angle = true
                start = cursor + 1
                val close = text.indexOf('>', start)
                end = if (close < 0) text.length else close
            }
            '"' -> {
                angle = false
                start = cursor + 1
                val close = text.indexOf('"', start)
                end = if (close < 0) text.length else close
            }
            else -> {
                angle = false
                start = cursor
                var stop = cursor
                while (stop < text.length && !text[stop].isWhitespace()) stop++
                end = stop
            }
        }
        if (end <= start) return null
        return ParsedInclude(
            path = text.substring(start, end),
            pathStart = start,
            pathEnd = end,
            angle = angle,
        )
    }

    /**
     * Parses an `import` declaration token into path segments, optional alias
     * and wildcard flag. Ranges are character indices relative to [text].
     */
    fun parseImportDeclaration(text: String): ParsedImport? {
        val match = IMPORT_PATTERN.matchEntire(text) ?: return null
        val pathGroup = match.groups[2] ?: return null
        val rawPath = pathGroup.value
        val wildcard = match.groups[1] != null
        val alias = match.groups[3]?.value
        val pathIsString = rawPath.length >= 2 && rawPath.startsWith("\"") && rawPath.endsWith("\"")
        val path = if (pathIsString) rawPath.substring(1, rawPath.length - 1) else rawPath
        val pathSegments = if (pathIsString) {
            listOf(path)
        } else {
            path.split('.').filter { it.isNotEmpty() }
        }

        val pathRanges = ArrayList<IntRange>()
        val rawStart = pathGroup.range.first
        if (pathIsString) {
            val start = rawStart + 1
            val end = rawStart + rawPath.length - 1
            if (end > start) pathRanges.add(start until end)
        } else {
            var cursor = rawStart
            for (segment in path.split('.')) {
                if (segment.isNotEmpty()) pathRanges.add(cursor until cursor + segment.length)
                cursor += segment.length + 1
            }
        }
        val aliasRange = match.groups[3]?.range
        return ParsedImport(
            path = path,
            pathSegments = pathSegments,
            alias = alias,
            wildcard = wildcard,
            pathIsString = pathIsString,
            pathRanges = pathRanges,
            aliasRange = aliasRange,
        )
    }

    /** Parses a `#define` directive token (names, optional parameters and body). */
    fun parseMacroDefinition(text: String): ParsedMacro? {
        val match = MACRO_PATTERN.matchEntire(text) ?: return null
        val nameGroup = match.groups[1] ?: return null
        val parametersGroup = match.groups[2]
        val parameters = parametersGroup?.value?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
        val body = match.groups[3]?.value?.trim().orEmpty()
        return ParsedMacro(
            name = nameGroup.value,
            nameRange = nameGroup.range,
            parameters = parameters,
            body = body,
        )
    }
}
