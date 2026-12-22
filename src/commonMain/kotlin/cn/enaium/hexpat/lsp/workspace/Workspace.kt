package cn.enaium.hexpat.lsp.workspace

import cn.enaium.hexpat.lsp.analysis.Decl
import cn.enaium.hexpat.lsp.analysis.FileDependencies
import cn.enaium.hexpat.lsp.analysis.HexpatFileResolver
import cn.enaium.hexpat.lsp.analysis.ImportBinding
import cn.enaium.hexpat.lsp.analysis.ImportInfo
import cn.enaium.hexpat.lsp.analysis.IncludeInfo
import cn.enaium.hexpat.lsp.analysis.MacroInfo
import cn.enaium.hexpat.lsp.analysis.Resolver
import cn.enaium.hexpat.lsp.fs.FileKitFileSystem
import cn.enaium.hexpat.lsp.fs.FileSystem
import cn.enaium.hexpat.lsp.platform.PlatformEnv
import cn.enaium.hexpat.lsp.protocol.FileUris
import cn.enaium.hexpat.lsp.protocol.isAbsolutePath
import cn.enaium.hexpat.lsp.protocol.normalizePath
import cn.enaium.hexpat.lsp.protocol.normalizeSlashes
import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SourceText
import cn.enaium.hexpat.lsp.syntax.SyntaxParser

/** An open text document as last sent by the client. */
class OpenDocument(
    val uri: String,
    val path: String,
    val key: String,
    val isFile: Boolean,
    var text: String,
    var version: Int?,
    var parsed: HexpatFile,
)

private class CachedDependencies(
    val file: HexpatFile,
    val dependencies: FileDependencies,
)

private class CachedImportClosure(
    val file: HexpatFile,
    val files: List<HexpatFile>,
)

/**
 * Owns open documents, parsed-file caches, the include/import dependency graph
 * and the workspace root list. Everything is used from the server's single
 * request-processing thread.
 */
class Workspace(
    val fs: FileSystem = FileKitFileSystem,
    val env: PlatformEnv = PlatformEnv.system(),
    private val parser: SyntaxParser = SyntaxParser(),
) {
    var config: ServerConfig = ServerConfig()
        private set

    val libraryPaths: LibraryPaths = LibraryPaths(fs, env) { config.includePaths }

    val resolver: Resolver by lazy(LazyThreadSafetyMode.NONE) { Resolver(this) }

    var roots: List<String> = emptyList()
        private set

    private val openByUri = LinkedHashMap<String, OpenDocument>()
    private val openByPath = HashMap<String, OpenDocument>()
    private val diskCache = HashMap<String, HexpatFile>()
    private val dependencyCache = HashMap<String, CachedDependencies>()
    private val importedCache = HashMap<String, CachedImportClosure>()
    private var workspaceFilesCache: List<String>? = null

    // ------------------------------------------------------------------
    // Configuration and roots
    // ------------------------------------------------------------------

    fun setConfig(newConfig: ServerConfig) {
        if (newConfig == config) return
        config = newConfig
        libraryPaths.resetCache()
        dependencyCache.clear()
        importedCache.clear()
    }

    fun setRoots(paths: List<String>) {
        val normalized = paths
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { normalizePath(it) }
            .distinct()
        if (normalized == roots) return
        roots = normalized
        workspaceFilesCache = null
        dependencyCache.clear()
        importedCache.clear()
    }

    // ------------------------------------------------------------------
    // Open documents
    // ------------------------------------------------------------------

    fun openDocument(uri: String, text: String, version: Int?): OpenDocument {
        openByUri.remove(uri)?.let { previous ->
            if (previous.isFile) openByPath.remove(previous.key)
        }
        val fileUriPath = FileUris.uriToPath(uri)?.let { normalizePath(it) }
        val path = fileUriPath ?: uri
        val key = if (fileUriPath != null) pathKey(fileUriPath) else "uri:$uri"
        val source = SourceText(text, uri, path, version)
        val parsed = parser.parse(source)
        val doc = OpenDocument(
            uri = uri,
            path = path,
            key = key,
            isFile = fileUriPath != null,
            text = text,
            version = version,
            parsed = parsed,
        )
        openByUri[uri] = doc
        if (fileUriPath != null) {
            openByPath[key] = doc
            diskCache.remove(key)
        }
        val cachedFiles = workspaceFilesCache
        if (cachedFiles != null && fileUriPath != null) {
            val keyForFile = pathKey(fileUriPath)
            if (cachedFiles.none { pathKey(it) == keyForFile }) workspaceFilesCache = null
        }
        dependencyCache.clear()
        importedCache.clear()
        return doc
    }

    fun changeDocument(
        uri: String,
        version: Int?,
        changes: List<Pair<cn.enaium.lsp.model.Range?, String>>,
    ): OpenDocument? {
        val doc = openByUri[uri] ?: return null
        var current = doc.text
        for ((range, newText) in changes) {
            if (range == null) {
                current = newText
            } else {
                val map = SourceText(current, doc.uri, doc.path, null)
                val start = map.positionToOffset(range.start)
                val end = map.positionToOffset(range.end)
                current = current.substring(0, start) + newText + current.substring(end)
            }
        }
        doc.text = current
        doc.version = version
        val source = SourceText(current, uri, doc.path, version)
        doc.parsed = parser.parse(source)
        dependencyCache.clear()
        importedCache.clear()
        return doc
    }

    fun saveDocument(uri: String, text: String?): OpenDocument? {
        val doc = openByUri[uri] ?: return null
        if (text != null && text != doc.text) {
            doc.text = text
            val source = SourceText(text, uri, doc.path, doc.version)
            doc.parsed = parser.parse(source)
            dependencyCache.clear()
            importedCache.clear()
        }
        return doc
    }

    fun closeDocument(uri: String): OpenDocument? {
        val doc = openByUri.remove(uri) ?: return null
        if (doc.isFile) {
            openByPath.remove(doc.key)
            diskCache.remove(doc.key)
        }
        dependencyCache.clear()
        importedCache.clear()
        return doc
    }

    fun openDocument(uri: String): OpenDocument? = openByUri[uri]

    fun openDocuments(): List<OpenDocument> = openByUri.values.toList()

    fun parsedForUri(uri: String): HexpatFile? {
        openByUri[uri]?.let { return it.parsed }
        val path = FileUris.uriToPath(uri) ?: return null
        return parsedForPath(path)
    }

    fun parsedForPath(rawPath: String): HexpatFile? {
        val path = normalizePath(rawPath)
        val key = pathKey(path)
        openByPath[key]?.let { return it.parsed }
        diskCache[key]?.let { return it }

        if (!fs.exists(path) || fs.isDirectory(path)) {
            diskCache.remove(key)
            return null
        }
        val text = fs.readText(path) ?: return null
        val source = SourceText(text, FileUris.pathToUri(path), path, null)
        val parsed = parser.parse(source)
        diskCache[key] = parsed
        return parsed
    }

    /** Canonical URI for [path], preferring the client-supplied URI of an open document. */
    fun uriForPath(path: String): String {
        val key = pathKey(normalizePath(path))
        openByPath[key]?.let { return it.uri }
        return FileUris.pathToUri(path)
    }

    /** Identity key for a parsed file (path for file documents, URI otherwise). */
    fun fileKey(file: HexpatFile): String {
        val path = file.source.path
        return if (isAbsolutePath(path) && !file.source.uri.startsWith("untitled:", ignoreCase = true)) {
            pathKey(path)
        } else {
            "uri:${file.source.uri}"
        }
    }

    // ------------------------------------------------------------------
    // Include / import graph
    // ------------------------------------------------------------------

    fun resolveFile(
        contextFile: HexpatFile,
        rawPath: String,
        dotted: Boolean,
        relativeFirst: Boolean,
    ): String? = HexpatFileResolver.resolveFile(this, contextFile, rawPath, dotted, relativeFirst)

    fun dependencies(file: HexpatFile): FileDependencies {
        val cacheKey = fileKey(file)
        dependencyCache[cacheKey]?.takeIf { it.file === file }?.let { return it.dependencies }
        val analysis = file.analysis
        val direct = LinkedHashSet<String>()
        val bindings = ArrayList<ImportBinding>()

        class Event(val startByte: Int, val include: IncludeInfo?, val import: ImportInfo?)

        val events = ArrayList<Event>(analysis.includes.size + analysis.imports.size)
        for (include in analysis.includes) events.add(Event(include.node.startByte, include, null))
        for (import in analysis.imports) events.add(Event(import.node.startByte, null, import))
        events.sortBy { it.startByte }

        val selfKey = fileKey(file)
        for (event in events) {
            val include = event.include
            if (include != null) {
                val target = resolveFile(file, include.path, dotted = false, relativeFirst = !include.angle)
                if (target != null && pathKey(target) != selfKey) direct.add(normalizePath(target))
                continue
            }
            val import = event.import ?: continue
            val target = resolveFile(file, import.path, dotted = !import.pathIsString, relativeFirst = true)
                ?.takeIf { pathKey(it) != selfKey }
            if (target != null) direct.add(normalizePath(target))
            val keySegments = when {
                import.alias != null -> import.alias.split("::").filter { it.isNotEmpty() }
                !import.pathIsString -> import.pathSegments
                else -> emptyList()
            }
            if (keySegments.isNotEmpty()) {
                bindings.add(
                    ImportBinding(
                        keySegments = keySegments,
                        path = import.path,
                        pathIsString = import.pathIsString,
                        wildcard = import.wildcard,
                        targetPath = target,
                    )
                )
            }
        }
        val deps = FileDependencies(direct.toList(), bindings)
        dependencyCache[cacheKey] = CachedDependencies(file, deps)
        return deps
    }

    fun importBindings(file: HexpatFile): List<ImportBinding> = dependencies(file).bindings

    fun directImportedFiles(file: HexpatFile): List<HexpatFile> =
        dependencies(file).directPaths.mapNotNull { parsedForPath(it) }

    /** Transitive closure of included/imported files in BFS order, excluding [file]. */
    fun importedFiles(file: HexpatFile): List<HexpatFile> {
        val cacheKey = fileKey(file)
        importedCache[cacheKey]?.takeIf { it.file === file }?.let { return it.files }
        val rootKey = cacheKey
        val result = ArrayList<HexpatFile>()
        val seen = HashSet<String>()
        val queue = ArrayDeque<HexpatFile>()
        for (direct in directImportedFiles(file)) {
            if (fileKey(direct) != rootKey) queue.addLast(direct)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val key = fileKey(current)
            if (key == rootKey || !seen.add(key)) continue
            result.add(current)
            for (next in directImportedFiles(current)) {
                val nextKey = fileKey(next)
                if (nextKey != rootKey && nextKey != key && nextKey !in seen) queue.addLast(next)
            }
        }
        importedCache[cacheKey] = CachedImportClosure(file, result)
        return result
    }

    fun resolveMacro(file: HexpatFile, name: String): MacroInfo? {
        file.analysis.macrosByName[name]?.firstOrNull()?.let { return it }
        for (imported in importedFiles(file)) {
            imported.analysis.macrosByName[name]?.firstOrNull()?.let { return it }
        }
        return null
    }

    fun findSymbolInFile(file: HexpatFile, name: String): Decl? =
        file.analysis.exports[name]?.firstOrNull()

    // ------------------------------------------------------------------
    // Workspace files and invalidation
    // ------------------------------------------------------------------

    fun workspaceFiles(): List<String> {
        workspaceFilesCache?.let { return it }
        val result = LinkedHashSet<String>()
        val visited = HashSet<String>()
        scanDirectoriesVisited = 0
        scanEntriesVisited = 0
        for (root in roots) {
            if (result.size >= MAX_WORKSPACE_FILES) break
            if (!fs.isDirectory(root)) continue
            scanDirectory(root, 0, result, visited)
        }
        val files = result.toList()
        workspaceFilesCache = files
        return files
    }

    private var scanDirectoriesVisited = 0
    private var scanEntriesVisited = 0

    private fun scanDirectory(
        directory: String,
        depth: Int,
        result: MutableSet<String>,
        visited: MutableSet<String>,
    ) {
        if (result.size >= MAX_WORKSPACE_FILES) return
        if (depth > MAX_SCAN_DEPTH) return
        if (scanDirectoriesVisited >= MAX_SCAN_DIRECTORIES) return
        if (!visited.add(pathKey(directory))) return
        scanDirectoriesVisited++
        for (entry in fs.list(directory).sortedBy { it.name }) {
            if (result.size >= MAX_WORKSPACE_FILES) return
            if (scanEntriesVisited >= MAX_SCAN_ENTRIES) return
            scanEntriesVisited++
            if (entry.isDirectory) {
                if (entry.name.startsWith(".") || entry.name in EXCLUDED_DIRECTORIES) continue
                scanDirectory(entry.path, depth + 1, result, visited)
            } else if (entry.isFile && HexpatFileResolver.isPatternFileName(entry.name)) {
                if (fs.size(entry.path) <= MAX_WORKSPACE_FILE_BYTES) {
                    result.add(normalizePath(entry.path))
                }
            }
        }
    }

    fun findWorkspaceFileBySuffix(candidates: List<String>, excludePath: String? = null): String? {
        if (roots.isEmpty()) return null
        val files = workspaceFiles()
        val excludedKey = excludePath?.let { pathKey(normalizePath(it)) }
        for (candidate in candidates) {
            if (isAbsolutePath(candidate)) continue
            val normalized = normalizeSlashes(candidate)
            for (file in files) {
                if (excludedKey != null && pathKey(file) == excludedKey) continue
                if (file == normalized || file.endsWith("/$normalized")) return file
            }
        }
        return null
    }

    fun invalidateWorkspaceFiles() {
        workspaceFilesCache = null
    }

    fun invalidateDependencies() {
        dependencyCache.clear()
        importedCache.clear()
    }

    fun onFileCreated(rawPath: String) {
        val path = normalizePath(rawPath)
        diskCache.remove(pathKey(path))
        workspaceFilesCache = null
        dependencyCache.clear()
        importedCache.clear()
        libraryPaths.resetCache()
    }

    fun onWatchedFilesChanged(changes: List<Pair<String, Int>>) {
        var listChanged = false
        for ((uri, type) in changes) {
            val path = FileUris.uriToPath(uri) ?: continue
            diskCache.remove(pathKey(normalizePath(path)))
            if (type == 1 || type == 3) listChanged = true
        }
        if (listChanged) workspaceFilesCache = null
        dependencyCache.clear()
        importedCache.clear()
        libraryPaths.resetCache()
    }

    companion object {
        const val MAX_WORKSPACE_FILES: Int = 1000
        const val MAX_WORKSPACE_FILE_BYTES: Long = 2_000_000L
        private const val MAX_SCAN_DEPTH: Int = 12
        private const val MAX_SCAN_DIRECTORIES: Int = 256
        private const val MAX_SCAN_ENTRIES: Int = 10_000
        private val EXCLUDED_DIRECTORIES: Set<String> = setOf(
            "node_modules", "build", "out", "dist", "target",
            ".git", ".gradle", ".idea", ".vscode",
        )
    }
}
