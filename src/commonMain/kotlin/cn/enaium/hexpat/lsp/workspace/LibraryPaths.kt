package cn.enaium.hexpat.lsp.workspace

import cn.enaium.hexpat.lsp.fs.FileSystem
import cn.enaium.hexpat.lsp.platform.PlatformEnv
import cn.enaium.hexpat.lsp.protocol.IS_WINDOWS
import cn.enaium.hexpat.lsp.protocol.joinPath
import cn.enaium.hexpat.lsp.protocol.normalizePath
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Discovers the `includes` directories shipped with an ImHex installation,
 * complementing configured include paths and `HEXPAT_INCLUDE_PATH`.
 *
 * Mirrors the plugin's library discovery: bundled `hex`, `std`, and `type`
 * libraries are found next to the executable, in ImHex's per-user data
 * directory, and via the additional folders stored in ImHex's `settings.json`.
 */
class LibraryPaths(
    private val fs: FileSystem,
    private val env: PlatformEnv,
    private val configuredPaths: () -> List<String>,
) {
    private var cached: List<String>? = null

    /** Test hook (matching the IntelliJ plugin): overrides discovery when non-null. */
    var overrideDirectories: List<String>? = null

    fun includeDirectories(): List<String> {
        overrideDirectories?.let { override ->
            return override.map { absolute(it) }.filter { fs.isDirectory(it) }
        }
        cached?.let { return it }
        val discovered = discoverIncludeDirectories() + configuredIncludeDirectories()
        val unique = discovered.distinct()
        cached = unique
        return unique
    }

    fun resetCache() {
        cached = null
    }

    private fun absolute(path: String): String =
        if (cn.enaium.hexpat.lsp.protocol.isAbsolutePath(path)) {
            normalizePath(path)
        } else {
            normalizePath(path, cn.enaium.hexpat.lsp.platform.platformCwd())
        }

    private fun configuredIncludeDirectories(): List<String> {
        val roots = LinkedHashSet<String>()
        roots.addAll(configuredPaths())
        env.get("HEXPAT_INCLUDE_PATH")
            ?.split(env.pathSeparator)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.let(roots::addAll)
        return roots.map { absolute(it) }.filter { fs.isDirectory(it) }
    }

    private fun discoverIncludeDirectories(): List<String> {
        val osName = env.osName
        val userHome = env.userHome
        val envMap = HashMap<String, String>()
        for (key in ENV_KEYS) {
            val value = env.get(key)
            if (value != null) envMap[key] = value
        }
        val additionalFolders = readAdditionalFolders()
        val candidates = candidateIncludeDirectories(
            osName = osName,
            env = envMap,
            userHome = userHome,
            executablePaths = findExecutablesInPath(osName, envMap),
            additionalFolders = additionalFolders,
        )
        return candidates.map(::absolute).filter { fs.isDirectory(it) }
    }

    private fun findExecutablesInPath(osName: String, env: Map<String, String>): List<String> {
        val names = if ("win" in osName.lowercase()) listOf("imhex.exe") else listOf("imhex")
        val separator = if ("win" in osName.lowercase()) ";" else ":"
        val pathEntries = env["PATH"].orEmpty()
            .split(separator)
            .filter { it.isNotBlank() }
        val result = LinkedHashSet<String>()
        for (directory in pathEntries) {
            for (name in names) {
                val candidate = joinPath(absolute(directory.trim()), name)
                if (fs.isFile(candidate)) result.add(normalizePath(candidate))
            }
        }
        return result.toList()
    }

    private fun readAdditionalFolders(): List<String> {
        val os = env.osName.lowercase()
        val userHome = env.userHome
        val configRoots = when {
            "mac" in os || "darwin" in os ->
                listOf("$userHome/Library/Application Support/imhex")
            "win" in os -> {
                val localAppData = env.get("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                    ?: "$userHome/AppData/Local"
                listOf("$localAppData/imhex")
            }
            else -> {
                val configHome = env.get("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
                    ?: "$userHome/.config"
                listOf("$configHome/imhex")
            }
        }
        return configRoots
            .mapNotNull { root ->
                val text = fs.readText(joinPath(absolute(root), "config/settings.json"))
                if (text == null) emptyList() else parseAdditionalFolders(text)
            }
            .flatten()
            .distinct()
    }

    companion object {
        private val ENV_KEYS = listOf(
            "PATH", "LOCALAPPDATA", "ProgramFiles", "ProgramFiles(x86)",
            "XDG_DATA_HOME", "XDG_DATA_DIRS", "FLATPAK_ID", "XDG_CONFIG_HOME",
        )

        /**
         * Pure candidate computation for ImHex `includes` directories. Paths are
         * not filtered by existence; callers do that against the filesystem.
         */
        fun candidateIncludeDirectories(
            osName: String,
            env: Map<String, String>,
            userHome: String,
            executablePaths: List<String> = emptyList(),
            additionalFolders: List<String> = emptyList(),
        ): List<String> {
            val roots = LinkedHashSet<String>()
            val os = osName.lowercase()
            when {
                "mac" in os || "darwin" in os -> {
                    roots.add("$userHome/Library/Application Support/imhex")
                    roots.add("/Applications/ImHex.app/Contents/MacOS")
                    roots.add("/Applications/ImHex.app/Contents/Resources")
                    roots.add("$userHome/Applications/ImHex.app/Contents/MacOS")
                    roots.add("$userHome/Applications/ImHex.app/Contents/Resources")
                }
                "win" in os -> {
                    val localAppData = env["LOCALAPPDATA"]?.takeIf { it.isNotBlank() }
                        ?: "$userHome/AppData/Local"
                    roots.add("$localAppData/imhex")
                    roots.add("$localAppData/Programs/ImHex")
                    env["ProgramFiles"]?.takeIf { it.isNotBlank() }?.let { roots.add("$it/ImHex") }
                    env["ProgramFiles(x86)"]?.takeIf { it.isNotBlank() }?.let { roots.add("$it/ImHex") }
                }
                else -> {
                    val dataHome = env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() }
                        ?: "$userHome/.local/share"
                    roots.add("$dataHome/imhex")
                    val dataDirs = (env["XDG_DATA_DIRS"] ?: "/usr/local/share:/usr/share")
                        .split(':')
                        .filter { it.isNotBlank() }
                    dataDirs.forEach { roots.add("$it/imhex") }
                    roots.add("/opt/imhex")
                    roots.add("/app/share/imhex")
                    env["FLATPAK_ID"]?.takeIf { it.isNotBlank() }?.let {
                        roots.add("$userHome/.var/app/$it/data/imhex")
                    }
                }
            }

            val executableRoots = LinkedHashSet<String>()
            for (executable in executablePaths) {
                val path = executable.replace('\\', '/').trimEnd('/')
                if (path.isEmpty()) continue
                val executableDir = path.substringBeforeLast('/', "")
                if (executableDir.isNotEmpty()) {
                    executableRoots.add(executableDir)
                    val prefix = executableDir.substringBeforeLast('/', "")
                    if (prefix.isNotEmpty()) executableRoots.add("$prefix/share/imhex")
                }
            }

            val includeDirectories = LinkedHashSet<String>()
            for (root in roots) includeDirectories.add(normalize("$root/includes"))
            for (root in executableRoots) includeDirectories.add(normalize("$root/includes"))
            for (folder in additionalFolders) {
                val normalized = normalize(folder)
                if (normalized.isEmpty()) continue
                includeDirectories.add("$normalized/includes")
                if (normalized.endsWith("/includes", ignoreCase = true)) {
                    includeDirectories.add(normalized)
                }
            }
            return includeDirectories.toList()
        }

        /** Parses additional folders from an ImHex `settings.json` document. */
        fun parseAdditionalFolders(text: String): List<String> {
            return try {
                val root = Json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
                val section = root["hex.builtin.setting.folders"] as? JsonObject ?: return emptyList()
                val folders = section["hex.builtin.setting.folders"] as? JsonArray ?: return emptyList()
                folders.mapNotNull { element ->
                    (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun normalize(path: String): String {
            var normalized = path.replace('\\', '/')
            val unc = normalized.startsWith("//")
            if (unc) normalized = normalized.substring(2)
            while (normalized.contains("//")) normalized = normalized.replace("//", "/")
            normalized = normalized.trimEnd('/')
            return if (unc) "//$normalized" else normalized
        }
    }
}
