package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.protocol.isAbsolutePath
import cn.enaium.hexpat.lsp.protocol.joinPath
import cn.enaium.hexpat.lsp.protocol.normalizePath
import cn.enaium.hexpat.lsp.protocol.normalizeSlashes
import cn.enaium.hexpat.lsp.protocol.parentPath
import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.protocol.pathFileName
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.workspace.Workspace

/**
 * Resolves `#include` and `import` paths against the importing file's
 * ancestors, workspace include directories and ImHex's bundled libraries.
 */
object HexpatFileResolver {
    val KNOWN_EXTENSIONS: List<String> = listOf(".hexpat", ".pat", ".hexinc")
    private val INCLUDE_DIR_NAMES: List<String> = listOf("includes", "include", "patterns", "pattern")
    private val WINDOWS_ABSOLUTE = Regex("^[A-Za-z]:/.*")

    fun isPatternFileName(name: String): Boolean =
        KNOWN_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }

    fun stripPatternExtension(fileName: String): String {
        val extension = KNOWN_EXTENSIONS.firstOrNull { fileName.endsWith(it, ignoreCase = true) }
            ?: return fileName
        return fileName.dropLast(extension.length)
    }

    fun normalizeImportPath(rawPath: String, dotted: Boolean): String =
        (if (dotted) rawPath.replace('.', '/') else rawPath)
            .trim()
            .trim('"')
            .replace('\\', '/')

    /**
     * Resolves [rawPath] relative to [contextFile]. Returns the normalised
     * absolute path of the target file, or `null` when no file exists.
     */
    fun resolveFile(
        workspace: Workspace,
        contextFile: HexpatFile,
        rawPath: String,
        dotted: Boolean,
        relativeFirst: Boolean,
    ): String? {
        val normalized = normalizeImportPath(rawPath, dotted)
        if (normalized.isEmpty()) return null
        return findFile(workspace, contextFile, normalized, relativeFirst)
    }

    private fun findFile(
        workspace: Workspace,
        contextFile: HexpatFile,
        normalized: String,
        relativeFirst: Boolean,
    ): String? {
        val fs = workspace.fs
        val contextAbsolute = contextFile.source.path.takeIf { isAbsolutePath(it) }
        if (isAbsolutePath(normalized)) {
            for (candidate in candidatePaths(normalized)) {
                val absolute = normalizePath(candidate)
                if (!fs.exists(absolute) || fs.isDirectory(absolute)) continue
                if (contextAbsolute != null && samePath(absolute, contextAbsolute)) continue
                return absolute
            }
            return null
        }

        val candidates = candidatePaths(normalized)
        if (candidates.isEmpty()) return null

        val contextPath = contextFile.source.path
        val relativeDirs = if (isAbsolutePath(contextPath)) {
            ancestorDirectories(parentPath(contextPath))
        } else {
            emptyList()
        }
        val includeDirs = searchDirectories(workspace)

        val ordered = LinkedHashSet<String>()
        if (relativeFirst) {
            ordered.addAll(relativeDirs)
            ordered.addAll(includeDirs)
        } else {
            ordered.addAll(includeDirs)
            ordered.addAll(relativeDirs)
        }

        for (directory in ordered) {
            for (candidate in candidates) {
                val target = joinPath(directory, candidate)
                if (workspace.fs.exists(target) && !workspace.fs.isDirectory(target)) {
                    // A file such as patterns/BroEngine/dds.hexpat may include
                    // "dds.hexpat", which resolves to itself first. Keep looking so
                    // the parent include directory's file is found instead.
                    if (isAbsolutePath(contextPath) && samePath(target, contextPath)) continue
                    return target
                }
            }
        }

        return workspace.findWorkspaceFileBySuffix(candidates, excludePath = contextPath)
    }

    fun candidatePaths(normalized: String): List<String> {
        val path = normalized.removePrefix("./")
        if (path.isEmpty()) return emptyList()
        val result = LinkedHashSet<String>()
        result.add(path)
        if (KNOWN_EXTENSIONS.none { path.endsWith(it, ignoreCase = true) }) {
            for (extension in KNOWN_EXTENSIONS) result.add(path + extension)
        }
        return result.toList()
    }

    /** Parent directories of [startDir] up to the filesystem root, capped at 16 entries. */
    fun ancestorDirectories(startDir: String?): List<String> {
        if (startDir == null) return emptyList()
        val result = LinkedHashSet<String>()
        var current: String? = normalizeSlashes(startDir)
        var depth = 0
        while (current != null && depth < 16) {
            result.add(current)
            current = parentPath(current)
            depth++
        }
        return result.toList()
    }

    /**
     * Directories searched for `#include`/`import` targets: workspace roots,
     * conventional include folders inside them, and ImHex library include dirs.
     */
    fun searchDirectories(workspace: Workspace): List<String> {
        val result = LinkedHashSet<String>()
        for (root in workspace.roots) {
            val normalizedRoot = normalizePath(root)
            result.add(normalizedRoot)
            for (name in INCLUDE_DIR_NAMES) {
                val child = joinPath(normalizedRoot, name)
                if (workspace.fs.isDirectory(child)) result.add(child)
            }
        }
        result.addAll(workspace.libraryPaths.includeDirectories())
        return result.toList()
    }

    /**
     * Resolves [relative] under [root], interpreting `.` and `..` segments.
     * Returns the directory only when it exists.
     */
    fun resolveRelativeDirectory(workspace: Workspace, root: String, relative: String): String? {
        if (!workspace.fs.isDirectory(root)) return null
        var current = root
        if (relative.isNotEmpty()) {
            for (part in relative.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> current = parentPath(current) ?: return null
                    else -> {
                        val next = joinPath(current, part)
                        if (!workspace.fs.exists(next)) return null
                        current = next
                    }
                }
            }
        }
        return current.takeIf { workspace.fs.isDirectory(it) }
    }

    /** Directory containing [filePath]; `null` for non-file or root paths. */
    fun containingDirectory(filePath: String): String? {
        if (!isAbsolutePath(filePath)) return null
        return parentPath(normalizePath(filePath))
    }

    fun fileNameOf(path: String): String = pathFileName(path)

    fun samePath(a: String, b: String): Boolean = pathKey(a) == pathKey(b)
}
