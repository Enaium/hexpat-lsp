package cn.enaium.hexpat.lsp.transport

import cn.enaium.lsp.jsonrpc.MessageTransport
import cn.enaium.hexpat.lsp.platform.stderrWrite
import cn.enaium.hexpat.lsp.platform.stdioInitBinary
import cn.enaium.hexpat.lsp.platform.stdinReadBytes
import cn.enaium.hexpat.lsp.platform.stdoutWriteBytes

/**
 * LSP base-protocol transport over stdin/stdout using `Content-Length`
 * framing. JSON payloads are UTF-8 encoded and measured in bytes.
 */
class StdioMessageTransport : MessageTransport {
    private val buffer = ByteArray(8192)
    private var bufferPos = 0
    private var bufferEnd = 0

    init {
        stdioInitBinary()
    }

    override fun send(message: String) {
        val payload = message.encodeToByteArray()
        val header = "Content-Length: ${payload.size}\r\n\r\n".encodeToByteArray()
        writeFully(header)
        writeFully(payload)
    }

    override fun receive(): String? {
        var contentLength = -1
        while (true) {
            val line = readHeaderLine() ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                contentLength = line.substring(colon + 1).trim().toIntOrNull() ?: return null
            }
        }
        if (contentLength < 0) return null
        if (contentLength == 0) return ""
        val payload = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            if (bufferPos < bufferEnd) {
                val count = minOf(bufferEnd - bufferPos, contentLength - read)
                buffer.copyInto(payload, read, bufferPos, bufferPos + count)
                bufferPos += count
                read += count
                continue
            }
            val count = stdinReadBytes(payload, read, contentLength - read)
            if (count <= 0) return null
            read += count
        }
        return payload.decodeToString()
    }

    private fun readHeaderLine(): String? {
        val line = StringBuilder()
        var sawAny = false
        while (true) {
            val byte = readByte()
            if (byte < 0) {
                return if (sawAny) line.toString() else null
            }
            sawAny = true
            if (byte == '\n'.code) {
                if (line.isNotEmpty() && line[line.length - 1] == '\r') {
                    line.setLength(line.length - 1)
                }
                return line.toString()
            }
            line.append(byte.toChar())
        }
    }

    private fun readByte(): Int {
        if (bufferPos >= bufferEnd) {
            val count = stdinReadBytes(buffer, 0, buffer.size)
            if (count <= 0) return -1
            bufferPos = 0
            bufferEnd = count
        }
        return buffer[bufferPos++].toInt() and 0xFF
    }

    private fun writeFully(bytes: ByteArray) {
        var written = 0
        while (written < bytes.size) {
            val count = stdoutWriteBytes(bytes, written, bytes.size - written)
            if (count <= 0) {
                stderrWrite("hexpat-lsp: failed to write to stdout\n")
                return
            }
            written += count
        }
    }
}
