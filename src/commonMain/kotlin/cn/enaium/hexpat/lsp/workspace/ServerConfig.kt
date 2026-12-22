package cn.enaium.hexpat.lsp.workspace

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Server configuration, currently the additional include roots. */
data class ServerConfig(
    val includePaths: List<String> = emptyList(),
) {
    fun withIncludePaths(paths: List<String>): ServerConfig {
        val normalized = paths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (normalized == includePaths) return this
        return ServerConfig(normalized)
    }

    companion object {
        /**
         * Reads `includePaths` from an LSP settings/initialization options
         * payload, accepting either a top-level array or `hexpat.includePaths`.
         * Returns null when the payload does not mention include paths.
         */
        fun parseIncludePaths(element: JsonElement?): List<String>? {
            val obj = element as? JsonObject ?: return null
            (obj["includePaths"] as? JsonArray)?.let { return readStrings(it) }
            val hexpat = (obj["hexpat"] as? JsonObject) ?: (obj["hexpat-lsp"] as? JsonObject) ?: return null
            val nested = hexpat["includePaths"] as? JsonArray ?: return null
            return readStrings(nested)
        }

        private fun readStrings(array: JsonArray): List<String> = array.mapNotNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
    }
}
