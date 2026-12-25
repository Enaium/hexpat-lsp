# ImHex Patterns — Language Server

A Language Server Protocol implementation for the [ImHex Pattern Language](https://github.com/WerWolv/ImHex-Patterns) (`.hexpat`, `.pat`, `.hexinc`), bringing the IntelliJ plugin's language support to any LSP-compatible editor.

## Features

- **Diagnostics** — syntax errors, unresolved references, missing includes/imports, malformed directives, and duplicate declarations.
- **Completion** — keywords, built-in types, declarations, macros, members after `.`/`::`, and include/import path completion. Includes ImHex's bundled `hex`, `std`, and `type` libraries.
- **Hover documentation** — `/** … */` and `/*! … */` comments rendered as Markdown with tags such as `@param`, `@tparam`, `@return`, `@warning`, `@note`, and `@deprecated`. Macro definitions, include/import targets, and `this`/`parent` types are also shown.
- **Navigation** — go to definition, declaration, and type definition; find references; document highlights; document links for includes/imports.
- **Rename** — rename and prepare rename across the current file, transitively included/imported files, other open documents, and workspace pattern files, including macros.
- **Symbols and structure** — document symbols, workspace symbols, folding ranges, selection ranges, semantic tokens, and signature help.
- **Formatting** — whole-document formatting for spacing, indentation, blocks, and continuation lines.
- **Quick fixes** — create missing include/import files and remove duplicate declarations.
- **Workspace integration** — automatically discovers ImHex libraries and refreshes diagnostics after edits, saves, configuration changes, watched-file changes, and file operations.

## Configuration

Include search paths can be supplied through:

1. `initializationOptions`:
   ```json
   { "hexpat": { "includePaths": ["/opt/patterns/includes"] } }
   ```
   or `{ "includePaths": [...] }`.
2. `workspace/didChangeConfiguration` with the same shape under `settings`.
3. Environment variable `HEXPAT_INCLUDE_PATH` (`:`-separated on Unix, `;` on Windows).
4. Automatic ImHex discovery: bundled `includes` next to the ImHex executable, per-user data folders, and additional folders from ImHex's `config/settings.json` (`hex.builtin.setting.folders`).

Project files take precedence over internal libraries.

## Client usage

Run the platform executable for your system. It communicates over stdin/stdout using LSP JSON-RPC and takes no arguments.

Register `.hexpat`, `.pat`, and `.hexinc` with language id `hexpat`. Example for Neovim:

```lua
vim.lsp.start({
  name = "hexpat-lsp",
  cmd = { "/path/to/hexpat-lsp" },
  root_dir = vim.fs.dirname(vim.fs.find({ ".git", "imhex-patterns" }, { upward = true })[1]),
  filetypes = { "hexpat" },
})
```

## Editor extensions

Ready-to-use integrations live in [`extensions/`](extensions/):

- **IntelliJ IDEA** — LSP4IJ plugin for `.hexpat`, `.pat`, and `.hexinc` with bundled native server binaries.
- **VS Code** — available on the [VS Code Marketplace](https://marketplace.visualstudio.com/items?itemName=enaium.hexpat-lsp) and [Open VSX](https://open-vsx.org/extension/enaium/hexpat-lsp). Language client extension with bundled native server binaries and `hexpat.serverPath` / `hexpat.includePaths` settings.
- **Zed** — language extension that launches `hexpat-lsp` from `PATH` or `HEXPAT_LSP_PATH`.
- **Neovim** — Lua plugin registering the `hexpat` filetype and `hexpat_lsp` LSP config (Neovim 0.11+).
- **Eclipse** — LSP4E plugin for `.hexpat`, `.pat`, and `.hexinc` with bundled server binaries. Requires Eclipse IDE with LSP4E installed; `HEXPAT_LSP_PATH` overrides the bundled server.

## Limitations

- Editor-only interactions such as brace matching, comment toggling, auto-closing pairs, Enter indentation, and Smart Enter are client responsibilities.
- `#define` macros are resolved, completed, and renamed, but conditional directives (`#ifdef`, `#ifndef`, …) are not evaluated.
- Member resolution uses declared-type inference with a field-name fallback; there is no full expression type checker.
- ImHex's `builtin::` intrinsic namespace has no declaration metadata, so references under it do not navigate or hover, but are not reported as unresolved.
- Workspace scanning is bounded (1000 pattern files, 2 MB per file, directory/entry limits) to keep the server responsive.
- Only push diagnostics are provided (`textDocument/publishDiagnostics`); pull diagnostics (`textDocument/diagnostic`) and range formatting are not implemented.

## License

MIT
