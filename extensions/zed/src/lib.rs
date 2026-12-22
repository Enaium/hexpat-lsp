use zed_extension_api as zed;

struct HexpatLspExtension;

impl HexpatLspExtension {
    fn artifact_name() -> zed::Result<&'static str> {
        let (os, arch) = zed::current_platform();
        match (os, arch) {
            (zed::Os::Mac, zed::Architecture::Aarch64) => Ok("hexpat-lsp-macos-arm64"),
            (zed::Os::Linux, zed::Architecture::X8664) => Ok("hexpat-lsp-linux-x64"),
            (zed::Os::Linux, zed::Architecture::Aarch64) => Ok("hexpat-lsp-linux-arm64"),
            (zed::Os::Windows, zed::Architecture::X8664) => Ok("hexpat-lsp-windows-x64.exe"),
            (os, arch) => Err(format!("hexpat-lsp has no binary for {os:?} on {arch:?}")),
        }
    }
}

impl zed::Extension for HexpatLspExtension {
    fn new() -> Self {
        Self
    }

    fn language_server_command(
        &mut self,
        _language_server_id: &zed::LanguageServerId,
        worktree: &zed::Worktree,
    ) -> zed::Result<zed::Command> {
        let env = worktree.shell_env();
        if let Some((_, configured)) = env
            .iter()
            .find(|(key, value)| key == "HEXPAT_LSP_PATH" && !value.trim().is_empty())
        {
            return Ok(zed::Command {
                command: configured.clone(),
                args: vec![],
                env,
            });
        }

        let artifact = Self::artifact_name()?;
        let command = worktree
            .which("hexpat-lsp")
            .or_else(|| worktree.which(artifact))
            .ok_or_else(|| {
                "hexpat-lsp was not found in PATH. Install the server as 'hexpat-lsp' or set HEXPAT_LSP_PATH.".to_string()
            })?;

        Ok(zed::Command {
            command,
            args: vec![],
            env,
        })
    }
}

zed::register_extension!(HexpatLspExtension);
