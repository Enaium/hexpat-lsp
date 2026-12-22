package cn.enaium.hexpat.lsp.protocol

import cn.enaium.hexpat.lsp.platform.platformOsName

/** True when the language server is running on Windows. */
val IS_WINDOWS: Boolean by lazy { platformOsName().lowercase().contains("win") }

private val WINDOWS_DRIVE = Regex("^[A-Za-z]:/.*")

/** Converts backslashes to forward slashes. */
fun normalizeSlashes(path: String): String = path.replace('\\', '/')

/** True for `/...`, `C:/...` and UNC (`//server/share`) paths. */
fun isAbsolutePath(path: String): Boolean {
    val normalized = normalizeSlashes(path)
    return normalized.startsWith("/") || WINDOWS_DRIVE.matches(normalized)
}

fun isWindowsDrivePath(path: String): Boolean = Regex("^[A-Za-z]:/").containsMatchIn(path)

/** Returns the normalised file-name portion of [path]. */
fun pathFileName(path: String): String = normalizeSlashes(path).substringAfterLast('/')

/**
 * Lexically normalises [raw] into an absolute path with forward slashes,
 * resolving `.` and `..` segments. Relative paths are resolved against [cwd].
 */
fun normalizePath(raw: String, cwd: String = ""): String {
    var path = normalizeSlashes(raw).trim()
    if (path.isEmpty()) return ""
    if (!isAbsolutePath(path)) {
        val base = normalizePath(cwd)
        path = when {
            base.isEmpty() -> "/$path"
            base.endsWith("/") -> "$base$path"
            else -> "$base/$path"
        }
    }

    val root: String
    val rest: String
    when {
        isWindowsDrivePath(path) -> {
            root = path.substring(0, 2).uppercase()
            rest = path.substring(2)
        }
        path.startsWith("//") -> {
            val parts = path.substring(2).split('/').filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                root = "//${parts[0]}/${parts[1]}"
                rest = if (parts.size > 2) "/" + parts.drop(2).joinToString("/") else ""
            } else {
                root = "//" + parts.joinToString("/")
                rest = ""
            }
        }
        path.startsWith("/") -> {
            root = "/"
            rest = path.substring(1)
        }
        else -> {
            root = ""
            rest = path
        }
    }

    val stack = ArrayList<String>()
    for (part in rest.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
            else -> stack.add(part)
        }
    }
    return when {
        root == "/" -> "/" + stack.joinToString("/")
        root.startsWith("//") -> if (stack.isEmpty()) root else "$root/${stack.joinToString("/")}"
        root.endsWith(":") -> "$root/" + stack.joinToString("/")
        else -> stack.joinToString("/")
    }
}

/** Returns the parent directory of a normalised absolute path, or null at a filesystem root. */
fun parentPath(path: String): String? {
    val normalized = normalizeSlashes(path)
    if (normalized.isEmpty()) return null
    if (normalized == "/" || Regex("^[A-Za-z]:/?$").matches(normalized)) return null
    if (Regex("^//[^/]+/[^/]+/?$").matches(normalized)) return null
    val index = normalized.lastIndexOf('/')
    if (index < 0) return null
    if (index == 0) return "/"
    val parent = normalized.substring(0, index)
    if (Regex("^[A-Za-z]:$").matches(parent)) return "$parent/"
    return parent
}

/** Joins [child] onto [directory] and normalises the result. Absolute children replace the directory. */
fun joinPath(directory: String, child: String): String {
    val normalizedChild = normalizeSlashes(child)
    if (isAbsolutePath(normalizedChild)) return normalizePath(normalizedChild)
    if (directory.isEmpty()) return normalizePath(normalizedChild)
    return when {
        directory == "/" -> normalizePath("/$normalizedChild")
        directory.endsWith("/") -> normalizePath(directory + normalizedChild)
        else -> normalizePath("$directory/$normalizedChild")
    }
}

/** Returns a cache key for [path]. Windows paths are compared case-insensitively. */
fun pathKey(path: String): String {
    val normalized = normalizeSlashes(path)
    return if (IS_WINDOWS) normalized.lowercase() else normalized
}
