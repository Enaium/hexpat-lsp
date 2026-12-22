package cn.enaium.hexpat.lsp.platform

import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.absolutePath
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.errno
import platform.posix.getenv
import platform.posix.read
import platform.posix.write

@OptIn(ExperimentalForeignApi::class)
actual fun platformOsName(): String = "Windows"

actual fun platformUserHome(): String = platformGetEnv("USERPROFILE") ?: ""

@OptIn(ExperimentalForeignApi::class)
actual fun platformGetEnv(name: String): String? = getenv(name)?.toKString()

actual fun platformCwd(): String = PlatformFile(".").absolutePath()

actual fun platformPathSeparator(): String = ";"

@OptIn(ExperimentalForeignApi::class)
actual fun stdioInitBinary() {
    platform.posix._setmode(platform.posix._fileno(platform.posix.stdin), platform.posix._O_BINARY)
    platform.posix._setmode(platform.posix._fileno(platform.posix.stdout), platform.posix._O_BINARY)
}

@OptIn(ExperimentalForeignApi::class)
actual fun stdinReadBytes(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length <= 0) return 0
    var outcome = -1
    buffer.usePinned { pinned ->
        while (true) {
            val result = read(0, pinned.addressOf(offset), length.convert())
            if (result < 0 && errno.toLong() == EINTR.toLong()) continue
            outcome = result.toInt()
            break
        }
    }
    return outcome
}

@OptIn(ExperimentalForeignApi::class)
actual fun stdoutWriteBytes(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length <= 0) return 0
    var outcome = -1
    buffer.usePinned { pinned ->
        while (true) {
            val result = write(1, pinned.addressOf(offset), length.convert())
            if (result < 0 && errno.toLong() == EINTR.toLong()) continue
            outcome = result.toInt()
            break
        }
    }
    return outcome
}

@OptIn(ExperimentalForeignApi::class)
actual fun stderrWrite(message: String) {
    val bytes = message.encodeToByteArray()
    if (bytes.isEmpty()) return
    bytes.usePinned { pinned ->
        var written = 0
        while (written < bytes.size) {
            val result = write(2, pinned.addressOf(written), (bytes.size - written).convert())
            if (result < 0) {
                if (errno.toLong() == EINTR.toLong()) continue
                break
            }
            if (result.toLong() == 0L) break
            written += result.toInt()
        }
    }
}
