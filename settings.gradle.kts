plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "hexpat-lsp"

include(
    ":extensions:intellij",
    ":extensions:vscode",
    ":extensions:zed",
    ":extensions:eclipse",
)
