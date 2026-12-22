package cn.enaium.hexpat.lsp.analysis

import cn.enaium.lsp.model.CodeAction
import cn.enaium.lsp.model.CodeActionKind
import cn.enaium.lsp.model.Command
import cn.enaium.lsp.model.Range
import cn.enaium.lsp.model.TextEdit
import cn.enaium.lsp.model.WorkspaceEdit
import cn.enaium.hexpat.lsp.protocol.FileUris
import cn.enaium.hexpat.lsp.protocol.isAbsolutePath
import cn.enaium.hexpat.lsp.protocol.joinPath
import cn.enaium.hexpat.lsp.protocol.normalizePath
import cn.enaium.hexpat.lsp.protocol.parentPath
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode
import cn.enaium.hexpat.lsp.workspace.Workspace
import kotlinx.serialization.json.JsonPrimitive

/** Quick fixes: create missing include/import files and remove duplicate declarations. */
object HexpatCodeActions {
    const val COMMAND_CREATE_FILE = "hexpat.createFile"

    fun compute(
        workspace: Workspace,
        file: HexpatFile,
        range: Range,
    ): List<CodeAction> {
        val source = file.source
        val rangeStart = source.byteOffsetOfPosition(range.start)
        val rangeEnd = source.byteOffsetOfPosition(range.end)
        val actions = ArrayList<CodeAction>()
        val seen = HashSet<String>()
        val uri = file.source.uri
        val analysis = file.analysis
        val canCreateFiles = FileUris.uriToPath(uri) != null

        fun actionKey(action: CodeAction): String = buildString {
            append(action.title)
            append('|').append(action.command?.command.orEmpty())
            action.command?.arguments?.forEach { append('|').append(it.toString()) }
            val changes = action.edit?.changes ?: emptyMap()
            for (uri in changes.keys.sorted()) {
                append('|').append(uri)
                for (edit in changes.getValue(uri)) {
                    append('|')
                    append(edit.range.start.line).append(':').append(edit.range.start.character)
                    append('-')
                    append(edit.range.end.line).append(':').append(edit.range.end.character)
                    append('=').append(edit.newText)
                }
            }
        }

        fun add(action: CodeAction) {
            if (seen.add(actionKey(action))) actions.add(action)
        }

        fun intersects(span: ByteSpan): Boolean =
            span.start <= rangeEnd && span.end >= rangeStart

        // Missing include targets.
        for (node in analysis.includeNodes) {
            if (!canCreateFiles) continue
            val parsed = HexpatParsing.parseIncludeDirective(file.textOf(node)) ?: continue
            val resolved = workspace.resolveFile(file, parsed.path, dotted = false, relativeFirst = !parsed.angle)
            if (resolved != null) continue
            val baseChar = source.charOffsetOfByte(node.startByte)
            val span = ByteSpan(
                source.byteOffsetOfChar(baseChar + parsed.pathStart),
                source.byteOffsetOfChar(baseChar + parsed.pathEnd),
            )
            if (!intersects(span)) continue
            val title = "Create file '${parsed.path}'"
            add(
                CodeAction(
                    title = title,
                    kind = CodeActionKind.QuickFix,
                    isPreferred = true,
                    command = Command(
                        title = title,
                        command = COMMAND_CREATE_FILE,
                        arguments = listOf(
                            JsonPrimitive(uri),
                            JsonPrimitive(parsed.path),
                            JsonPrimitive(false),
                        ),
                    ),
                )
            )
        }

        // Missing import targets.
        for (info in analysis.imports) {
            if (!canCreateFiles) continue
            val resolved = workspace.resolveFile(
                file,
                info.path,
                dotted = !info.pathIsString,
                relativeFirst = true,
            )
            if (resolved != null) continue
            val span = if (info.pathRanges.isNotEmpty()) {
                ByteSpan(info.pathRanges.first().start, info.pathRanges.last().end)
            } else {
                ByteSpan(info.node.startByte, info.node.endByte)
            }
            if (!intersects(span)) continue
            val title = "Create file '${info.path}'"
            add(
                CodeAction(
                    title = title,
                    kind = CodeActionKind.QuickFix,
                    isPreferred = true,
                    command = Command(
                        title = title,
                        command = COMMAND_CREATE_FILE,
                        arguments = listOf(
                            JsonPrimitive(uri),
                            JsonPrimitive(info.path),
                            JsonPrimitive(!info.pathIsString),
                        ),
                    ),
                )
            )
        }

        // Duplicate declarations.
        for (duplicate in analysis.duplicates) {
            val span = ByteSpan(duplicate.nameNode.startByte, duplicate.nameNode.endByte)
            if (!intersects(span)) continue
            val deleteSpan = duplicateRemovalSpan(file, duplicate)
            val edit = TextEdit(
                range = source.byteRange(deleteSpan.start, deleteSpan.end),
                newText = "",
            )
            add(
                CodeAction(
                    title = "Remove duplicate declaration",
                    kind = CodeActionKind.QuickFix,
                    isPreferred = true,
                    edit = WorkspaceEdit(changes = mapOf(uri to listOf(edit))),
                )
            )
        }

        return actions
    }

    /** Byte range to delete when removing [declaration] (includes its semicolon or adjacent comma). */
    fun duplicateRemovalSpan(file: HexpatFile, declaration: Decl): ByteSpan {
        val node = declaration.node
        if (declaration.type == "variable_declarator" || declaration.type == "pointer_declarator") {
            val parent = node.parent
            if (parent?.type == "variable_declaration") {
                val declarators = parent.children.count {
                    it.type == "variable_declarator" || it.type == "pointer_declarator"
                }
                if (declarators <= 1) {
                    return ByteSpan(parent.startByte, parent.endByte)
                }
            }
        }
        val parent = node.parent
        if (parent != null) {
            val siblings = parent.children
            val index = siblings.indexOfFirst { it === node }
            if (index >= 0) {
                fun meaningful(from: Int, step: Int): SyntaxNode? {
                    var i = from
                    while (i in siblings.indices) {
                        val sibling = siblings[i]
                        if (sibling.type != "comment") return sibling
                        i += step
                    }
                    return null
                }
                val next = meaningful(index + 1, 1)
                if (next != null && file.textOf(next) == ",") {
                    return ByteSpan(node.startByte, next.endByte)
                }
                val previous = meaningful(index - 1, -1)
                if (previous != null && file.textOf(previous) == ",") {
                    return ByteSpan(previous.startByte, node.endByte)
                }
            }
        }
        return ByteSpan(node.startByte, node.endByte)
    }

    /**
     * Creates the missing pattern file named by [rawPath] and invalidates
     * workspace caches. Returns true when the file exists afterwards.
     */
    fun executeCreateFile(
        workspace: Workspace,
        uri: String,
        rawPath: String,
        dotted: Boolean,
    ): Boolean {
        if (FileUris.uriToPath(uri) == null) return false
        val file = workspace.openDocument(uri)?.parsed ?: workspace.parsedForUri(uri) ?: return false
        if (!isAbsolutePath(file.source.path)) return false
        val normalizedRaw = (if (dotted) rawPath.replace('.', '/') else rawPath)
            .trim()
            .trim('"')
            .replace('\\', '/')

        val targetPath: String
        if (isAbsolutePath(normalizedRaw)) {
            var absolute = normalizePath(normalizedRaw)
            val name = absolute.substringAfterLast('/')
            if (!HexpatFileResolver.isPatternFileName(name)) absolute += ".hexpat"
            targetPath = absolute
        } else {
            val containing = parentPath(normalizePath(file.source.path)) ?: return false
            val relative = normalizedRaw.removePrefix("./").trim('/')
            val segments = relative.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty()) return false
            val directory = segments.dropLast(1).fold(containing) { dir, segment -> joinPath(dir, segment) }
            val fileName = segments.last()
            val targetName = if (HexpatFileResolver.isPatternFileName(fileName)) fileName else "$fileName.hexpat"
            targetPath = joinPath(directory, targetName)
        }

        if (workspace.fs.exists(targetPath)) return true
        val directory = parentPath(targetPath) ?: return false
        if (!workspace.fs.exists(directory) && !workspace.fs.createDirectories(directory)) return false
        if (!workspace.fs.isDirectory(directory)) return false
        val written = workspace.fs.writeText(targetPath, "")
        if (written) workspace.onFileCreated(targetPath)
        return written
    }

}
