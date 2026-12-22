package cn.enaium.hexpat.lsp.protocol

/**
 * Conversion between `file:` URIs and filesystem paths.
 *
 * Handles URI percent-encoding (UTF-8), Windows drive letters and UNC paths.
 */
object FileUris {
    private const val HEX = "0123456789ABCDEF"

    /***
     * Converts a `file:` URI to a normalised filesystem path, or returns null
     * when [uri] is not a file URI.
     */
    fun uriToPath(uri: String): String? {
        if (!uri.startsWith("file:", ignoreCase = true)) return null
        var rest = uri.substring(5)
        // Strip query and fragment, if any.
        val cut = rest.indexOfFirst { it == '?' || it == '#' }
        if (cut >= 0) rest = rest.substring(0, cut)

        var authority = ""
        var rawPath: String
        if (rest.startsWith("//")) {
            rest = rest.substring(2)
            val slash = rest.indexOf('/')
            if (slash < 0) return null
            authority = decode(rest.substring(0, slash))
            rawPath = decode(rest.substring(slash))
        } else {
            rawPath = decode(rest)
        }

        if (authority.isNotEmpty() && !authority.equals("localhost", ignoreCase = true)) {
            rawPath = "//$authority$rawPath"
        }
        // file:///C:/... -> C:/...
        if (rawPath.length >= 3 && rawPath[0] == '/' && rawPath[1].isLetter() && rawPath[2] == ':') {
            rawPath = rawPath.substring(1)
        }
        if (rawPath.isEmpty()) return null
        return normalizePath(rawPath, cwd = "/")
    }

    /** Converts a filesystem path into a canonical `file:` URI. */
    fun pathToUri(path: String): String {
        val normalized = normalizeSlashes(path)
        val withLeadingSlash = when {
            normalized.startsWith("//") -> normalized
            normalized.startsWith("/") -> normalized
            else -> "/$normalized"
        }
        val encoded = encode(withLeadingSlash)
        return if (normalized.startsWith("//")) "file:$encoded" else "file://$encoded"
    }

    private fun decode(value: String): String {
        if ('%' !in value) return value
        val bytes = ArrayList<Byte>(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hi = hexDigit(value[i + 1])
                val lo = hexDigit(value[i + 2])
                if (hi >= 0 && lo >= 0) {
                    bytes.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            val chunk = value[i].toString().encodeToByteArray()
            for (b in chunk) bytes.add(b)
            i++
        }
        val array = ByteArray(bytes.size)
        for (index in bytes.indices) array[index] = bytes[index]
        return array.decodeToString()
    }

    private fun encode(value: String): String {
        val bytes = value.encodeToByteArray()
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (c.isLetterOrDigit() && v < 128 || c == '/' || c == ':' || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append(c)
            } else {
                sb.append('%')
                sb.append(HEX[v shr 4])
                sb.append(HEX[v and 0x0F])
            }
        }
        return sb.toString()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
