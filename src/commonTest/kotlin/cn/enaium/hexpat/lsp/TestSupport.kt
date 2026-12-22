package cn.enaium.hexpat.lsp

import cn.enaium.hexpat.lsp.fs.FileEntry
import cn.enaium.hexpat.lsp.fs.FileSystem
import cn.enaium.hexpat.lsp.platform.PlatformEnv
import cn.enaium.hexpat.lsp.protocol.FileUris
import cn.enaium.hexpat.lsp.protocol.normalizePath
import cn.enaium.hexpat.lsp.protocol.parentPath
import cn.enaium.hexpat.lsp.protocol.pathFileName
import cn.enaium.hexpat.lsp.protocol.pathKey
import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SourceText
import cn.enaium.hexpat.lsp.syntax.SyntaxParser
import cn.enaium.hexpat.lsp.workspace.Workspace

/** In-memory [FileSystem] for deterministic tests. Paths are normalised with cwd `/`. */
class InMemoryFileSystem : FileSystem {
    private class Entry(
        val path: String,
        val directory: Boolean,
        var text: String = "",
        var version: Long = 0,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private var versionCounter = 0L

    init {
        entries["/"] = Entry("/", directory = true)
    }

    private fun normalize(path: String): String = normalizePath(path, cwd = "/")

    private fun entry(path: String): Entry? = entries[pathKey(normalize(path))]

    fun addFile(path: String, text: String) {
        val normalized = normalize(path)
        ensureParents(normalized)
        versionCounter++
        entries[pathKey(normalized)] = Entry(normalized, directory = false, text = text, version = versionCounter)
    }

    fun addDirectory(path: String) {
        val normalized = normalize(path)
        ensureParents(normalized)
        val key = pathKey(normalized)
        if (!entries.containsKey(key)) {
            entries[key] = Entry(normalized, directory = true, version = versionCounter)
        }
    }

    fun delete(path: String) {
        val key = pathKey(normalize(path))
        entries.remove(key)
    }

    private fun ensureParents(normalized: String) {
        var current = parentPath(normalized)
        val missing = ArrayList<String>()
        while (current != null) {
            if (entries.containsKey(pathKey(current))) break
            missing.add(current)
            current = parentPath(current)
        }
        for (dir in missing.asReversed()) {
            entries[pathKey(dir)] = Entry(dir, directory = true, version = versionCounter)
        }
    }

    override fun exists(path: String): Boolean = entry(path) != null

    override fun isDirectory(path: String): Boolean = entry(path)?.directory == true

    override fun isFile(path: String): Boolean = entry(path)?.directory == false

    override fun list(path: String): List<FileEntry> {
        val normalized = normalize(path)
        if (!isDirectory(normalized)) return emptyList()
        return entries.values
            .filter { !it.directory && parentPath(it.path) == normalized || it.directory && parentPath(it.path) == normalized }
            .map { FileEntry(pathFileName(it.path), it.path, it.directory, !it.directory) }
    }

    override fun readText(path: String): String? {
        val found = entry(path) ?: return null
        return if (found.directory) null else found.text
    }

    override fun writeText(path: String, text: String): Boolean {
        val normalized = normalize(path)
        val existing = entry(normalized)
        if (existing != null && existing.directory) return false
        addFile(normalized, text)
        return true
    }

    override fun createDirectories(path: String): Boolean {
        addDirectory(path)
        return true
    }

    override fun size(path: String): Long {
        val found = entry(path) ?: return -1L
        return if (found.directory) -1L else found.text.encodeToByteArray().size.toLong()
    }

    override fun lastModifiedMillis(path: String): Long = entry(path)?.version ?: 0L
}

object TestFixture {
    val parser: SyntaxParser by lazy(LazyThreadSafetyMode.NONE) { SyntaxParser() }

    fun parse(
        source: String,
        uri: String = "file:///test.hexpat",
        path: String = "/test.hexpat",
        version: Int? = 1,
    ): HexpatFile = parser.parse(SourceText(source, uri, path, version))

    fun linuxEnv(extra: Map<String, String> = emptyMap()): PlatformEnv =
        PlatformEnv("Linux", "/home/tester", extra::get)
}

/** A workspace rooted at `/root` with a map of relative file paths and sources. */
class TestWorkspace(
    files: Map<String, String>,
    roots: List<String> = listOf("/root"),
    private val includeDirectories: List<String> = emptyList(),
    env: PlatformEnv = TestFixture.linuxEnv(),
) {
    val fs = InMemoryFileSystem()
    val workspace: Workspace

    init {
        for ((path, source) in files) {
            fs.addFile(absolutePath(path), source)
        }
        workspace = Workspace(fs, env, TestFixture.parser)
        workspace.setRoots(roots)
        if (includeDirectories.isNotEmpty()) {
            workspace.libraryPaths.overrideDirectories = includeDirectories
        }
    }

    fun absolutePath(path: String): String =
        if (path.startsWith("/")) normalizePath(path) else normalizePath("/root/$path")

    fun uri(path: String): String = FileUris.pathToUri(absolutePath(path))

    fun open(path: String, source: String = fs.readText(absolutePath(path)) ?: ""): HexpatFile =
        workspace.openDocument(uri(path), source, 1).parsed
}

fun HexpatFile.declarations(name: String? = null): List<cn.enaium.hexpat.lsp.analysis.Decl> =
    analysis.declarations.filter { name == null || it.name == name }

fun HexpatFile.identifiers(name: String? = null) =
    analysis.identifiers.filter { name == null || textOf(it) == name }

fun HexpatFile.textOfIdentifier(name: String): String = textOf(identifiers(name).single())

fun withCaret(marked: String): Pair<String, Int> {
    val offset = marked.indexOf("<caret>")
    require(offset >= 0) { "missing <caret> in: $marked" }
    return marked.removeRange(offset, offset + "<caret>".length) to offset
}
