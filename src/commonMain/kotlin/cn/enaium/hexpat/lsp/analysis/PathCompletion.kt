package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.protocol.isAbsolutePath
import cn.enaium.hexpat.lsp.protocol.normalizePath
import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.LexicalScanner
import cn.enaium.hexpat.lsp.syntax.LexicalState
import cn.enaium.hexpat.lsp.workspace.Workspace

enum class PathCompletionKind(val separator: Char, val closingDelimiter: Char?) {
    INCLUDE_QUOTED('/', '"'),
    INCLUDE_ANGLE('/', '>'),
    IMPORT_DOTTED('.', null),
    IMPORT_STRING('/', '"'),
}

data class PathCompletionContext(
    val kind: PathCompletionKind,
    val query: String,
    val basePath: String,
    val queryStartOffset: Int,
    val openingDelimiterToInsert: Char? = null,
)

data class PathSuggestion(
    val lookupString: String,
    val directory: Boolean,
    val path: String,
    val typeText: String,
)

/**
 * Detects and resolves include/import path completion contexts for
 * `#include "..."`, `#include <...>`, dotted `import` and string `import`.
 */
class PathCompletion(private val workspace: Workspace) {

    fun detect(text: CharSequence, offset: Int): PathCompletionContext? {
        if (offset < 0 || offset > text.length) return null
        val lineStart = findLineStart(text, offset)
        val lineEnd = findLineEnd(text, lineStart)
        if (offset > lineEnd) return null
        val line = text.subSequence(lineStart, lineEnd)
        val relative = offset - lineStart
        val context = detectInclude(line, lineStart, relative) ?: detectImport(line, lineStart, relative) ?: return null
        val state = LexicalScanner.stateAt(text, offset)
        if (state == LexicalState.CODE) return context
        // Quoted include/import paths are string literals.
        if (state == LexicalState.STRING &&
            (context.kind == PathCompletionKind.INCLUDE_QUOTED || context.kind == PathCompletionKind.IMPORT_STRING)
        ) {
            return context
        }
        // `#include <//server/share/...>` contains `//` inside the angle path.
        if (context.kind == PathCompletionKind.INCLUDE_ANGLE && state == LexicalState.LINE_COMMENT) return context
        return null
    }

    fun suggestions(file: HexpatFile, context: PathCompletionContext): List<PathSuggestion> {
        val baseDirectories = resolveBaseDirectories(file, context)
        if (baseDirectories.isEmpty()) return emptyList()

        val currentFileKey = if (isAbsolutePath(file.source.path)) pathKey(file.source.path) else null
        val byLookup = LinkedHashMap<String, PathSuggestion>()
        val dottedImport = context.kind == PathCompletionKind.IMPORT_DOTTED

        for (directory in baseDirectories) {
            for (child in workspace.fs.list(directory)) {
                if (child.name.startsWith(".")) continue
                val suggestion = if (child.isDirectory) {
                    PathSuggestion(
                        lookupString = child.name,
                        directory = true,
                        path = normalizePath(child.path),
                        typeText = "folder",
                    )
                } else {
                    if (!HexpatFileResolver.isPatternFileName(child.name)) continue
                    val childPath = normalizePath(child.path)
                    if (currentFileKey != null && pathKey(childPath) == currentFileKey) continue
                    val lookupString = if (dottedImport) {
                        HexpatFileResolver.stripPatternExtension(child.name)
                    } else {
                        child.name
                    }
                    if (lookupString.isEmpty()) continue
                    val extension = extensionOf(child.name)
                    PathSuggestion(
                        lookupString = lookupString,
                        directory = false,
                        path = childPath,
                        typeText = if (extension != null) ".$extension" else "file",
                    )
                }
                val existing = byLookup[suggestion.lookupString]
                if (existing == null || (!existing.directory && suggestion.directory)) {
                    byLookup[suggestion.lookupString] = suggestion
                }
            }
        }

        return byLookup.values.sortedWith(
            compareBy<PathSuggestion> { if (it.directory) 0 else 1 }
                .thenBy { it.lookupString.lowercase() }
                .thenBy { it.lookupString },
        )
    }

    private fun detectInclude(line: CharSequence, lineStart: Int, relative: Int): PathCompletionContext? {
        var cursor = 0
        while (cursor < line.length && isHorizontalSpace(line[cursor])) cursor++
        if (cursor >= line.length || line[cursor] != '#') return null
        cursor++
        while (cursor < line.length && isHorizontalSpace(line[cursor])) cursor++
        if (!startsWith(line, "include", cursor)) return null
        cursor += "include".length
        if (cursor < line.length && isIdentifierPart(line[cursor])) return null
        val hadSeparator = cursor < line.length && isHorizontalSpace(line[cursor])
        while (cursor < line.length && isHorizontalSpace(line[cursor])) cursor++
        if (relative < cursor) return null

        if (cursor >= line.length) {
            return if (hadSeparator && relative == line.length) {
                PathCompletionContext(
                    kind = PathCompletionKind.INCLUDE_QUOTED,
                    query = "",
                    basePath = "",
                    queryStartOffset = lineStart + relative,
                    openingDelimiterToInsert = '"',
                )
            } else {
                null
            }
        }

        return when (line[cursor]) {
            '"' -> quotedPathContext(line, lineStart, cursor, relative, PathCompletionKind.INCLUDE_QUOTED)
            '<' -> quotedPathContext(line, lineStart, cursor, relative, PathCompletionKind.INCLUDE_ANGLE)
            else -> null
        }
    }

    private fun detectImport(line: CharSequence, lineStart: Int, relative: Int): PathCompletionContext? {
        var cursor = 0
        while (cursor < line.length && isHorizontalSpace(line[cursor])) cursor++
        if (!startsWith(line, "import", cursor)) return null
        cursor += "import".length
        if (cursor < line.length && isIdentifierPart(line[cursor])) return null
        var hadSeparator = cursor < line.length && isHorizontalSpace(line[cursor])
        while (cursor < line.length && isHorizontalSpace(line[cursor])) cursor++
        if (relative < cursor) return null

        if (cursor < line.length && line[cursor] == '*') {
            cursor++
            while (cursor < line.length && isHorizontalSpace(line[cursor])) cursor++
            if (!startsWith(line, "from", cursor)) return null
            cursor += "from".length
            if (cursor < line.length && isIdentifierPart(line[cursor])) return null
            hadSeparator = cursor < line.length && isHorizontalSpace(line[cursor])
            while (cursor < line.length && isHorizontalSpace(line[cursor])) cursor++
            if (relative < cursor) return null
        }

        val pathStart = cursor
        if (pathStart >= line.length) {
            if (!hadSeparator) return null
            return PathCompletionContext(
                kind = PathCompletionKind.IMPORT_DOTTED,
                query = "",
                basePath = "",
                queryStartOffset = lineStart + relative,
            )
        }

        if (line[pathStart] == '"') {
            return quotedPathContext(line, lineStart, pathStart, relative, PathCompletionKind.IMPORT_STRING)
        }

        val typed = line.substring(pathStart, relative)
        if (typed.isEmpty()) {
            return PathCompletionContext(
                kind = PathCompletionKind.IMPORT_DOTTED,
                query = "",
                basePath = "",
                queryStartOffset = lineStart + pathStart,
            )
        }
        if (!typed.all { it.isLetterOrDigit() || it == '_' || it == '.' }) return null

        val lastDot = typed.lastIndexOf('.')
        val basePath = if (lastDot >= 0) typed.substring(0, lastDot + 1) else ""
        val query = typed.substring(lastDot + 1)
        return PathCompletionContext(
            kind = PathCompletionKind.IMPORT_DOTTED,
            query = query,
            basePath = basePath,
            queryStartOffset = lineStart + pathStart + lastDot + 1,
        )
    }

    private fun quotedPathContext(
        line: CharSequence,
        lineStart: Int,
        delimiterIndex: Int,
        relative: Int,
        kind: PathCompletionKind,
    ): PathCompletionContext? {
        val delimiter = line[delimiterIndex]
        val closing = if (delimiter == '<') '>' else '"'
        val contentStart = delimiterIndex + 1
        var contentEnd = contentStart
        while (contentEnd < line.length && line[contentEnd] != closing) contentEnd++
        if (relative < contentStart || relative > contentEnd) return null

        val typed = line.substring(contentStart, relative).replace('\\', '/')
        val lastSeparator = typed.lastIndexOf('/')
        val query = typed.substring(lastSeparator + 1)
        val basePath = typed.substring(0, lastSeparator + 1)
        return PathCompletionContext(
            kind = kind,
            query = query,
            basePath = basePath,
            queryStartOffset = lineStart + contentStart + lastSeparator + 1,
        )
    }

    private fun resolveBaseDirectories(file: HexpatFile, context: PathCompletionContext): List<String> {
        val rawBase = context.basePath.replace('\\', '/')
        if (isAbsolutePath(rawBase)) {
            val normalized = normalizePath(rawBase)
            return if (workspace.fs.isDirectory(normalized)) listOf(normalized) else emptyList()
        }

        val relative = if (context.kind == PathCompletionKind.IMPORT_DOTTED) {
            rawBase.trimEnd('.')
                .split('.')
                .filter { it.isNotEmpty() }
                .joinToString("/")
        } else {
            rawBase.trim('/')
        }

        val result = LinkedHashSet<String>()
        for (root in rootsFor(file, context)) {
            HexpatFileResolver.resolveRelativeDirectory(workspace, root, relative)?.let(result::add)
        }
        return result.toList()
    }

    private fun rootsFor(file: HexpatFile, context: PathCompletionContext): List<String> {
        val fileDirectory = if (isAbsolutePath(file.source.path)) {
            HexpatFileResolver.containingDirectory(file.source.path)
        } else {
            null
        }
        val allAncestors = fileDirectory?.let(HexpatFileResolver::ancestorDirectories).orEmpty()
        val workspaceRoots = workspace.roots.map { normalizePath(it) }
        val ancestors: List<String> = if (allAncestors.isEmpty()) {
            emptyList()
        } else {
            val capped = ArrayList<String>()
            var reachedWorkspaceRoot = false
            for (directory in allAncestors) {
                if (isFilesystemRoot(directory)) {
                    if (workspaceRoots.any { pathKey(it) == pathKey(directory) }) {
                        capped.add(directory)
                        reachedWorkspaceRoot = true
                    }
                    break
                }
                capped.add(directory)
                if (workspaceRoots.any { pathKey(it) == pathKey(directory) }) {
                    reachedWorkspaceRoot = true
                    break
                }
            }
            if (reachedWorkspaceRoot) capped.toList() else listOfNotNull(fileDirectory)
        }
        val searchDirectories = HexpatFileResolver.searchDirectories(workspace).filterNot(::isFilesystemRoot)
        val relativeRequested = context.basePath.startsWith("./") ||
            context.basePath.startsWith("../") ||
            context.basePath == "." ||
            context.basePath == ".."
        val result = LinkedHashSet<String>()
        if (context.kind == PathCompletionKind.INCLUDE_ANGLE && !relativeRequested) {
            result.addAll(searchDirectories)
            result.addAll(ancestors)
        } else {
            result.addAll(ancestors)
            result.addAll(searchDirectories)
        }
        return result.toList()
    }

    private fun isFilesystemRoot(path: String): Boolean {
        if (path == "/") return true
        return Regex("^[A-Za-z]:/?$").matches(path) || Regex("^//[^/]+/[^/]+/?$").matches(path)
    }

    private fun extensionOf(name: String): String? {
        val index = name.lastIndexOf('.')
        if (index <= 0 || index >= name.length - 1) return null
        return name.substring(index + 1)
    }

    private fun findLineStart(text: CharSequence, offset: Int): Int {
        var index = offset.coerceAtMost(text.length)
        while (index > 0 && text[index - 1] != '\n') index--
        return index
    }

    private fun findLineEnd(text: CharSequence, lineStart: Int): Int {
        var index = lineStart
        while (index < text.length && text[index] != '\n') index++
        if (index > lineStart && text[index - 1] == '\r') index--
        return index
    }

    private fun startsWith(text: CharSequence, prefix: String, start: Int): Boolean {
        if (start + prefix.length > text.length) return false
        for (index in prefix.indices) {
            if (text[start + index] != prefix[index]) return false
        }
        return true
    }

    private fun isHorizontalSpace(char: Char): Boolean = char == ' ' || char == '\t'

    private fun isIdentifierPart(char: Char): Boolean = char.isLetterOrDigit() || char == '_'
}
