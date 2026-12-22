package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode
import cn.enaium.hexpat.lsp.workspace.Workspace

/** A function signature shown by signature help. */
data class HexpatSignature(
    val functionName: String,
    val parameters: List<String>,
    val declaration: Decl? = null,
) {
    fun display(): String = "$functionName(${parameters.joinToString(", ")})"
}

/** Signature help helpers ported from the IntelliJ plugin's parameter info handler. */
class SignatureInfo(private val workspace: Workspace) {
    private val resolver get() = workspace.resolver

    /** Finds the enclosing call expression at [offsetChar], if the caret is inside its argument list. */
    fun findCall(file: HexpatFile, offsetChar: Int): SyntaxNode? {
        val text = file.source.text
        val start = (offsetChar - 1).coerceIn(0, text.length.coerceAtLeast(0))
        var current: SyntaxNode? = file.nodeAtChar(start)
        var depth = 0
        while (current != null && depth < 20) {
            if (current.type == "argument_list") {
                val parent = current.parent
                if (parent?.type == "call_expression") return parent
            }
            if (current.type == "call_expression") return current
            if (current === file.root) break
            current = current.parent
            depth++
        }
        return null
    }

    fun signatureFor(file: HexpatFile, call: SyntaxNode): HexpatSignature? {
        if (call.type != "call_expression") return null
        val argumentList = call.childByFieldName("arguments")
            ?: call.children.firstOrNull { it.type == "argument_list" }
        val callee = call.childByFieldName("function")
            ?: call.children.firstOrNull { it !== argumentList && it.type != "(" }
            ?: return null
        val identifier = if (callee.type == "identifier") {
            callee
        } else {
            callee.namedDescendants(true).lastOrNull { it.type == "identifier" } ?: return null
        }
        val declaration = (resolver.resolve(identifier, file) as? Resolved.Symbol)?.decl ?: return null
        if (declaration.type != "function_declaration") return null
        val parameterList = declaration.node.childByFieldName("parameters")
            ?: declaration.node.children.firstOrNull { it.type == "parameter_list" }
        val parameters = parameterList?.children
            ?.filter { it.type == "parameter" }
            ?.map { collapse(declaration.file.textOf(it)) }
            .orEmpty()
        return HexpatSignature(
            functionName = declaration.name.ifEmpty { file.textOf(identifier) },
            parameters = parameters,
            declaration = declaration,
        )
    }

    /** Index of the argument at [caretRelativeOffset] inside an argument list like `(a, b)`. */
    fun parameterIndex(argumentListText: String, caretRelativeOffset: Int): Int {
        var index = 0
        var depth = 0
        var inString = false
        var inChar = false
        var escaped = false
        var started = false
        val end = caretRelativeOffset.coerceIn(0, argumentListText.length)
        var i = 0
        while (i < end) {
            val c = argumentListText[i]
            if (!started) {
                if (c == '(') started = true
                i++
                continue
            }
            if (escaped) {
                escaped = false
                i++
                continue
            }
            when {
                inString -> {
                    if (c == '\\') escaped = true
                    else if (c == '"' || c == '\n') inString = false
                    i++
                }
                inChar -> {
                    if (c == '\\') escaped = true
                    else if (c == '\'' || c == '\n') inChar = false
                    i++
                }
                c == '/' && i + 1 < end && argumentListText[i + 1] == '/' -> {
                    i += 2
                    while (i < end && argumentListText[i] != '\n') i++
                }
                c == '/' && i + 1 < end && argumentListText[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < end && !(argumentListText[i] == '*' && argumentListText[i + 1] == '/')) i++
                    i = if (i + 1 < end) i + 2 else end
                }
                c == '"' -> {
                    inString = true
                    i++
                }
                cn.enaium.hexpat.lsp.syntax.LexicalScanner.isDigitSeparator(argumentListText, i) -> i++
                c == '\'' && i + 2 < end && argumentListText[i + 1] == '\'' && argumentListText[i + 2] == '\'' -> i += 3
                c == '\'' -> {
                    inChar = true
                    i++
                }
                else -> {
                    when (c) {
                        '(', '[', '{' -> depth++
                        ')', ']', '}' -> if (depth > 0) depth--
                        ',' -> if (depth == 0) index++
                    }
                    i++
                }
            }
        }
        return index
    }

    fun argumentListOf(call: SyntaxNode): SyntaxNode? =
        call.childByFieldName("arguments") ?: call.children.firstOrNull { it.type == "argument_list" }

    private fun collapse(text: String): String =
        text.replace(Regex("\\s+"), " ").trim()
}
