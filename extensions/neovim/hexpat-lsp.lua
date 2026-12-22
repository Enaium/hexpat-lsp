-- hexpat-lsp for Neovim (0.11+).
-- Copy this file to ~/.config/nvim/plugin/hexpat-lsp.lua, or require it from your config.
-- Install `hexpat-lsp` in PATH, or set HEXPAT_LSP_PATH to the server executable.

local function server_command()
  local configured = vim.env.HEXPAT_LSP_PATH
  if configured ~= nil and configured ~= "" then
    return configured
  end
  local executable = vim.fn.exepath("hexpat-lsp")
  if executable ~= "" then
    return executable
  end
  return "hexpat-lsp"
end

vim.filetype.add({
  pattern = {
    [".*%.hexpat"] = "hexpat",
    [".*%.pat"] = "hexpat",
    [".*%.hexinc"] = "hexpat",
  },
})

local defaults = {
  cmd = { server_command() },
  filetypes = { "hexpat" },
  root_markers = { ".git", "includes", "patterns", "imhex-patterns" },
}

local config = {}
for key, value in pairs(vim.lsp.config.hexpat_lsp or {}) do
  config[key] = value
end
for key, value in pairs(defaults) do
  if config[key] == nil then
    config[key] = value
  end
end

vim.lsp.config("hexpat_lsp", config)
vim.lsp.enable("hexpat_lsp")

return config
