package cn.enaium.hexpat.lsp

import cn.enaium.lsp.LanguageServerLauncher
import cn.enaium.hexpat.lsp.server.HexpatLanguageServer
import cn.enaium.hexpat.lsp.transport.StdioMessageTransport
import kotlin.system.exitProcess

fun main() {
    val server = HexpatLanguageServer()
    val launcher = LanguageServerLauncher(StdioMessageTransport(), server)
    server.attachClient(launcher.client)
    launcher.listen()
    // EOF without an `exit` notification is an abnormal termination per the LSP spec.
    exitProcess(if (server.context.shutdownRequested) 0 else 1)
}
