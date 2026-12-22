import * as fs from "node:fs";
import * as path from "node:path";
import * as vscode from "vscode";
import {
  LanguageClient,
  type LanguageClientOptions,
  type ServerOptions,
  TransportKind,
} from "vscode-languageclient/node";

const serverBinaries: Record<string, string> = {
  "linux-x64": "hexpat-lsp-linux-x64",
  "linux-arm64": "hexpat-lsp-linux-arm64",
  "win32-x64": "hexpat-lsp-windows-x64.exe",
  "darwin-arm64": "hexpat-lsp-macos-arm64",
};

let client: LanguageClient | undefined;

function resolveServerPath(context: vscode.ExtensionContext): string {
  const configured = vscode.workspace
    .getConfiguration("hexpat")
    .get<string>("serverPath", "")
    .trim();
  if (configured.length > 0) {
    if (!fs.existsSync(configured)) {
      throw new Error(`Configured hexpat.serverPath does not exist: ${configured}`);
    }
    return configured;
  }

  const key = `${process.platform}-${process.arch}`;
  const artifact = serverBinaries[key];
  if (!artifact) {
    throw new Error(
      `hexpat-lsp is not bundled for ${process.platform}/${process.arch}. ` +
        'Set "hexpat.serverPath" to a compatible server executable.',
    );
  }

  const bundled = context.asAbsolutePath(path.join("server", artifact));
  if (!fs.existsSync(bundled)) {
    throw new Error(`Bundled hexpat-lsp executable not found at ${bundled}.`);
  }

  if (process.platform !== "win32") {
    try {
      fs.chmodSync(bundled, 0o755);
    } catch {
      // The packaged extension directory may be read-only; extraction usually
      // preserves the executable bit and spawn will still work.
    }
  }
  return bundled;
}

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  try {
    const serverPath = resolveServerPath(context);
    const configuredIncludePaths = vscode.workspace
      .getConfiguration("hexpat")
      .get<string[]>("includePaths", []);
    const includePaths = Array.isArray(configuredIncludePaths) ? configuredIncludePaths : [];
    const serverOptions: ServerOptions = {
      command: serverPath,
      args: [],
      transport: TransportKind.stdio,
    };
    const clientOptions: LanguageClientOptions = {
      documentSelector: [
        { scheme: "file", language: "hexpat" },
        { scheme: "untitled", language: "hexpat" },
      ],
      initializationOptions: {
        hexpat: {
          includePaths,
        },
      },
    };

    client = new LanguageClient(
      "hexpatLsp",
      "ImHex Pattern Language Server",
      serverOptions,
      clientOptions,
    );
    await client.start();
  } catch (error) {
    client = undefined;
    const message = error instanceof Error ? error.message : String(error);
    void vscode.window.showErrorMessage(`ImHex Pattern Language: ${message}`);
    return;
  }

  context.subscriptions.push(
    vscode.workspace.onDidChangeConfiguration((event) => {
      if (event.affectsConfiguration("hexpat.serverPath")) {
        void vscode.window.showInformationMessage(
          "ImHex Pattern Language: reload the window to apply the new server path.",
        );
      }
      if (event.affectsConfiguration("hexpat.includePaths") && client) {
        const configuredIncludePaths = vscode.workspace
          .getConfiguration("hexpat")
          .get<string[]>("includePaths", []);
        const includePaths = Array.isArray(configuredIncludePaths) ? configuredIncludePaths : [];
        void client.sendNotification("workspace/didChangeConfiguration", {
          settings: {
            hexpat: {
              includePaths,
            },
          },
        });
      }
    }),
  );
}

export function deactivate(): Thenable<void> | undefined {
  if (!client) {
    return undefined;
  }
  const current = client;
  client = undefined;
  return current.stop();
}
