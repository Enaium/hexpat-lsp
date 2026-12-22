package cn.enaium.hexpat.lsp.fs

import cn.enaium.hexpat.lsp.protocol.normalizePath
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.createDirectories
import io.github.vinceglb.filekit.exists
import io.github.vinceglb.filekit.isDirectory
import io.github.vinceglb.filekit.isRegularFile
import io.github.vinceglb.filekit.lastModified
import io.github.vinceglb.filekit.list
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.parent
import io.github.vinceglb.filekit.path
import io.github.vinceglb.filekit.sink
import io.github.vinceglb.filekit.size
import io.github.vinceglb.filekit.source
import kotlinx.io.buffered
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlin.time.ExperimentalTime

/** A single directory entry. */
data class FileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val isFile: Boolean,
)

/** Minimal synchronous filesystem abstraction used by the language server. */
interface FileSystem {
    fun exists(path: String): Boolean
    fun isDirectory(path: String): Boolean
    fun isFile(path: String): Boolean
    fun list(path: String): List<FileEntry>
    fun readText(path: String): String?
    fun writeText(path: String, text: String): Boolean
    fun createDirectories(path: String): Boolean
    fun size(path: String): Long
    fun lastModifiedMillis(path: String): Long
}

/** [FileSystem] backed by FileKit's [PlatformFile]. */
object FileKitFileSystem : FileSystem {
    override fun exists(path: String): Boolean =
        runCatching { PlatformFile(path).exists() }.getOrDefault(false)

    override fun isDirectory(path: String): Boolean =
        runCatching { PlatformFile(path).isDirectory() }.getOrDefault(false)

    override fun isFile(path: String): Boolean =
        runCatching { PlatformFile(path).isRegularFile() }.getOrDefault(false)

    override fun list(path: String): List<FileEntry> =
        runCatching {
            PlatformFile(path).list().map { child ->
                val directory = child.isDirectory()
                FileEntry(
                    name = child.name,
                    path = normalizePath(child.path),
                    isDirectory = directory,
                    isFile = !directory && child.isRegularFile(),
                )
            }
        }.getOrDefault(emptyList())

    override fun readText(path: String): String? =
        runCatching {
            val file = PlatformFile(path)
            if (!file.isRegularFile()) return null
            file.source().buffered().use { it.readString() }
        }.getOrNull()

    override fun writeText(path: String, text: String): Boolean =
        runCatching {
            val file = PlatformFile(path)
            file.parent()?.createDirectories()
            file.sink().buffered().use { it.writeString(text) }
            true
        }.getOrDefault(false)

    override fun createDirectories(path: String): Boolean =
        runCatching {
            PlatformFile(path).createDirectories()
            true
        }.getOrDefault(false)

    override fun size(path: String): Long =
        runCatching { PlatformFile(path).size() }.getOrDefault(-1L)

    @OptIn(ExperimentalTime::class)
    override fun lastModifiedMillis(path: String): Long =
        runCatching { PlatformFile(path).lastModified().toEpochMilliseconds() }.getOrDefault(0L)
}
