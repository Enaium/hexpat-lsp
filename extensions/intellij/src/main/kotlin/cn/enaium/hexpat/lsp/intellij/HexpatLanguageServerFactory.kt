package cn.enaium.hexpat.lsp.intellij

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.redhat.devtools.lsp4ij.LanguageServerFactory
import com.redhat.devtools.lsp4ij.server.OSProcessStreamConnectionProvider
import com.redhat.devtools.lsp4ij.server.StreamConnectionProvider
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class HexpatLanguageServerFactory : LanguageServerFactory {
    override fun createConnectionProvider(project: Project): StreamConnectionProvider {
        val binary = ServerBinary.resolve()
        return OSProcessStreamConnectionProvider(
            GeneralCommandLine(listOf(binary.toAbsolutePath().toString()))
        )
    }
}

private object ServerBinary {
    @Volatile
    private var cached: Path? = null

    fun resolve(): Path {
        val configured = System.getenv("HEXPAT_LSP_PATH")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("hexpat.lsp.path")?.takeIf { it.isNotBlank() }
        if (configured != null) {
            return Path.of(configured)
        }

        cached?.let { return it }
        return synchronized(this) {
            cached ?: extractIfNeeded().also { cached = it }
        }
    }

    private fun extractIfNeeded(): Path {
        val artifact = artifactName()
        val target = Path.of(System.getProperty("user.home"), ".hexpat-lsp", HexpatLSP.VERSION)
            .resolve(if (artifact.endsWith(".exe")) "hexpat-lsp.exe" else "hexpat-lsp")
        Files.createDirectories(target.parent)

        val resource = "/server/$artifact"
        val input = HexpatLSP::class.java.getResourceAsStream(resource)
            ?: throw IllegalStateException(
                "Bundled language server binary is missing: $resource. Rebuild the plugin."
            )
        val temp = Files.createTempFile(target.parent, "hexpat-lsp-", ".tmp")
        try {
            input.use { stream ->
                Files.copy(stream, temp, StandardCopyOption.REPLACE_EXISTING)
            }
            if (!Files.exists(target) || Files.mismatch(temp, target) != 0L) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        target.toFile().setExecutable(true)
        return target
    }

    private fun artifactName(): String {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val arm64 = arch == "aarch64" || arch == "arm64"
        return when {
            os.contains("win") -> "hexpat-lsp-windows-x64.exe"
            os.contains("mac") && arm64 -> "hexpat-lsp-macos-arm64"
            os.contains("linux") && arm64 -> "hexpat-lsp-linux-arm64"
            os.contains("linux") -> "hexpat-lsp-linux-x64"
            else -> throw IllegalStateException(
                "Unsupported platform for hexpat-lsp: $os/$arch. " +
                    "Set HEXPAT_LSP_PATH to a compatible server binary."
            )
        }
    }
}
