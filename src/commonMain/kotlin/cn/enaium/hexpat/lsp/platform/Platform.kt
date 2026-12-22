package cn.enaium.hexpat.lsp.platform

/** Returns the platform OS name (e.g. `Linux`, `Mac OS X`, `Windows`). */
expect fun platformOsName(): String

/** Returns the current user's home directory, or an empty string. */
expect fun platformUserHome(): String

/** Returns an environment variable's value, or `null`. */
expect fun platformGetEnv(name: String): String?

/** Returns the current working directory. */
expect fun platformCwd(): String

/** Returns the platform's `PATH` separator (`:` on Unix, `;` on Windows). */
expect fun platformPathSeparator(): String

/** Switches standard input/output into binary mode (a no-op on Unix). */
expect fun stdioInitBinary()

/** Reads up to [length] bytes from stdin into [buffer] at [offset]. Returns bytes read, 0 on EOF, -1 on error. */
expect fun stdinReadBytes(buffer: ByteArray, offset: Int, length: Int): Int

/** Writes up to [length] bytes from [buffer] at [offset] to stdout. Returns bytes written or -1 on error. */
expect fun stdoutWriteBytes(buffer: ByteArray, offset: Int, length: Int): Int

/** Writes a diagnostic message to stderr (never stdout, which carries the protocol). */
expect fun stderrWrite(message: String)
