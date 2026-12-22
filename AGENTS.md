# AGENTS.md

## Project

Kotlin/Native implementation of a Language Server Protocol server for the ImHex Pattern Language (`.hexpat`, `.pat`, `.hexinc`), mirroring the feature set of the IntelliJ plugin `intellij-hexpat`.

- Gradle `9.9.4`, Kotlin `2.5.0`, Kotlin/Native
- `cn.enaium:lsp-kmp:1.0.1` — LSP models, JSON-RPC framing and launcher
- `io.github.tree-sitter:ktreesitter:0.27.0` — Tree-sitter bindings
- `cn.enaium.treesitter:treesitter-languages-hexpat-kmp:1.0.0-fixed.0.1.0` — hexpat grammar
- `io.github.vinceglb:filekit-core:0.17.1` — FileKit file-system access

The server is a native executable speaking LSP over stdin/stdout (`Content-Length` framed JSON-RPC); it takes no command-line arguments.

## Targets and artifacts

| Target | Distribution artifact | Kotlin target |
| --- | --- | --- |
| Linux x64 | `hexpat-lsp-linux-x64` | `linuxX64` |
| Linux arm64 | `hexpat-lsp-linux-arm64` | `linuxArm64` |
| Windows x64 (MinGW64) | `hexpat-lsp-windows-x64.exe` | `mingwX64` |
| macOS arm64 (host development) | `hexpat-lsp-macos-arm64` | `macosArm64` |

`dist` writes release binaries to `build/distributions/hexpat-lsp-<version>/`.

## Build and test

```bash
./gradlew macosArm64Test          # host tests on macOS arm64
./gradlew linuxX64Test            # host tests on Linux / or cross compile checks
./gradlew mingwX64Test            # host tests on Windows
./gradlew compileTestKotlinLinuxX64 compileTestKotlinLinuxArm64 compileTestKotlinMingwX64
./gradlew dist                    # release executables for all targets
./gradlew linkReleaseExecutableLinuxX64
./gradlew linkReleaseExecutableLinuxArm64
./gradlew linkReleaseExecutableMingwX64
./gradlew linkReleaseExecutableMacosArm64
```

Cross-compilation from macOS arm64 to Linux x64/arm64 and Windows x64 is supported by Kotlin/Native. macOS arm64 is included as a host development target.

Test coverage lives in `src/commonTest/kotlin/cn/enaium/hexpat/lsp/` (`RegressionTest.kt` and `ServerTest.kt` cover resolver/corpus regressions and LSP protocol behavior). Keep new tests deterministic and in-memory via `TestSupport.kt`.

## Source layout

- `src/commonMain/kotlin/cn/enaium/hexpat/lsp/Main.kt` — stdio launcher
- `transport/` — `Content-Length` framing over stdio
- `server/` — lifecycle, capabilities, `ServerContext`, text-document and workspace services
- `workspace/` — `Workspace` (open/disk documents, dependency and import caches, bounded workspace scanning), `ServerConfig`, `LibraryPaths`
- `analysis/` — parsing helpers, declarations, resolver/type inference, diagnostics, completion (`CompletionEngine`, `QualifiedCompletion`, `PathCompletion`), docs, formatting, symbols/folding/selection, semantic tokens, signature help, navigation/rename, code actions, workspace symbols
- `syntax/` — Tree-sitter wrapper (`SyntaxParser`), immutable `SyntaxNode`, `SourceText` UTF-8/UTF-16 mapping, `LexicalScanner`
- `protocol/` — `FileUris` and path normalization helpers
- `platform/`, `fs/` — Kotlin/Native actuals, stdio, FileKit filesystem

## Implementation notes

- LSP positions default to UTF-16 code units; keep byte/char conversions centralized in `SourceText`.
- Advertised capabilities: full-text sync with `save.includeText`, completion resolve, signature help, hover, definition/declaration/typeDefinition/references/highlight, rename with prepare, document/workspace symbols, code actions, document links, folding, selection ranges, semantic tokens full/range, formatting, workspace folders, and `didCreateFiles`/`didRenameFiles`/`didDeleteFiles` file operations. `documentSymbol` returns hierarchical `DocumentSymbol` only when the client advertises `hierarchicalDocumentSymbolSupport == true`, otherwise flat `SymbolInformation`.
- Open/change/save operations must clear dependency/import caches and validate `workspaceFilesCache`; publish all open documents (touched document last). Watched-file, workspace-folder, and configuration changes also invalidate caches and republish.
- Resolution keeps type, function, and value namespaces separate; supports `using` scopes, `match_case` scopes, conditional struct fields, struct inheritance, forward `using`, template parameters (including member access and `typeDefinition`), `builtin::` externals, dynamic merged builtin fields, and absolute include/import extension fallback. Self-includes are skipped so an include can resolve to the parent include directory.
- Include/import lookup order: file ancestors, workspace roots and conventional include folders, then configured/discovered ImHex library `includes`. `LibraryPaths` preserves UNC prefixes.
- Keep user-facing documentation in `README.md`; put build, architecture, and agent-only notes here.

## Validation notes

- Full corpus testing has been done against `https://github.com/WerWolv/ImHex-Patterns` (359 pattern/library sources after excluding binary fixtures in `tests/patterns/test_data`). Use the release binary with workspace root at the clone root and `initializationOptions.hexpat.includePaths = [<repo>/includes, <repo>/patterns]`.
- Remaining diagnostics on that corpus are upstream pattern issues (typos, missing imports/definitions) or documented limits (weak type inference), not server crashes.
- For runtime checks, exercise `initialize`, open/change/save diagnostics, formatting idempotency and non-whitespace preservation, completions (including member/namespace/path completion), navigation/rename, code actions, semantic tokens, and workspace symbols.
