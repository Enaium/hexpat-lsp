package cn.enaium.hexpat.lsp.eclipse;

import org.eclipse.lsp4e.server.ProcessStreamConnectionProvider;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;

public final class HexpatStreamConnectionProvider extends ProcessStreamConnectionProvider {
    private static final String VERSION = "1.0.0";

    public HexpatStreamConnectionProvider() throws IOException {
        setCommands(List.of(resolveServerBinary().toAbsolutePath().toString()));
    }

    private static Path resolveServerBinary() throws IOException {
        String configured = System.getenv("HEXPAT_LSP_PATH");
        if (configured == null || configured.isBlank()) {
            configured = System.getProperty("hexpat.lsp.path");
        }
        if (configured != null && !configured.isBlank()) {
            Path path = Path.of(configured);
            if (!Files.isRegularFile(path)) {
                throw new IOException("Configured hexpat-lsp executable does not exist: " + path);
            }
            return path;
        }

        String artifact = artifactName();
        Path directory = Path.of(System.getProperty("user.home"), ".hexpat-lsp", "eclipse", VERSION);
        Files.createDirectories(directory);
        Path target = directory.resolve(artifact.endsWith(".exe") ? "hexpat-lsp.exe" : "hexpat-lsp");

        synchronized (HexpatStreamConnectionProvider.class) {
            copyIfChanged(artifact, target);
        }
        if (!target.toFile().setExecutable(true) && !target.toFile().canExecute() && !isWindows()) {
            throw new IOException("Could not mark hexpat-lsp executable: " + target);
        }
        return target;
    }

    private static void copyIfChanged(String artifact, Path target) throws IOException {
        String resource = "server/" + artifact;
        try (InputStream input = HexpatStreamConnectionProvider.class.getClassLoader()
                .getResourceAsStream(resource)) {
            if (input == null) {
                throw new IOException(
                        "Bundled language server binary is missing: " + resource + ". Rebuild the plugin.");
            }
            Path temp = Files.createTempFile(target.getParent(), "hexpat-lsp-", ".tmp");
            try {
                Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
                if (!Files.exists(target) || Files.mismatch(temp, target) != 0L) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static String artifactName() throws IOException {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean arm64 = arch.equals("aarch64") || arch.equals("arm64");
        boolean x64 = arch.equals("x86_64") || arch.equals("amd64");

        if (os.contains("win") && x64) {
            return "hexpat-lsp-windows-x64.exe";
        }
        if (os.contains("mac") && arm64) {
            return "hexpat-lsp-macos-arm64";
        }
        if (os.contains("linux") && arm64) {
            return "hexpat-lsp-linux-arm64";
        }
        if (os.contains("linux") && x64) {
            return "hexpat-lsp-linux-x64";
        }
        throw new IOException(
                "Unsupported platform for hexpat-lsp: " + os + "/" + arch
                        + ". Set HEXPAT_LSP_PATH to a compatible server binary.");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
