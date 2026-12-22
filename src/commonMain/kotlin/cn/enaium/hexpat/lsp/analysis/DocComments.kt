package cn.enaium.hexpat.lsp.analysis

import cn.enaium.hexpat.lsp.syntax.HexpatFile
import cn.enaium.hexpat.lsp.syntax.SyntaxNode

data class DocTag(
    val name: String,
    val subject: String?,
    val description: String,
)

data class ParsedDoc(
    val description: List<String>,
    val tags: List<DocTag>,
)

/**
 * Extracts `/** ... */` and `/*! ... */` documentation blocks and renders them
 * as Markdown for LSP hover and completion documentation.
 */
object DocComments {
    private val TAG_PATTERN = Regex("^@([A-Za-z_][A-Za-z0-9_]*)(?:\\s+(.*))?$")
    private val SUBJECT_PATTERN = Regex("^(\\[[^\\]]*\\]|[^\\s]+)\\s*(.*)$")
    private val WHITESPACE = Regex("\\s+")

    /**
     * Finds the doc block immediately before [node], ignoring whitespace
     * between the comment and the declaration.
     */
    fun extractBefore(file: HexpatFile, node: SyntaxNode): String? {
        val text = file.source.text
        val start = file.source.charOffsetOfByte(node.startByte)
        if (start <= 0 || start > text.length) return null
        var end = start
        while (end > 0 && text[end - 1].isWhitespace()) end--
        if (end < 4 || text.substring(end - 2, end) != "*/") return null
        val open = text.lastIndexOf("/*", end - 2)
        if (open < 0) return null
        val raw = text.substring(open, end)
        if (raw == "/**/" || !raw.endsWith("*/")) return null
        if (!raw.startsWith("/**") && !raw.startsWith("/*!")) return null
        return raw
    }

    fun parse(raw: String): ParsedDoc {
        val body = raw
            .removePrefix("/**")
            .removePrefix("/*!")
            .removeSuffix("*/")
        val rawLines = body.lines()
        val nonBlank = rawLines.filter { it.isNotBlank() }
        val indent = nonBlank.minOfOrNull { line -> line.indexOfFirst { !it.isWhitespace() } } ?: 0
        val lines = rawLines.map { line ->
            val withoutIndent = if (line.length >= indent) line.substring(indent) else line.trimStart()
            val trimmedStart = withoutIndent.trimStart()
            if (trimmedStart.startsWith("*")) {
                trimmedStart.substring(1).removePrefix(" ")
            } else {
                withoutIndent.trimEnd()
            }
        }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }

        val description = ArrayList<String>()
        val tags = ArrayList<MutableTag>()
        var current: MutableTag? = null
        for (line in lines) {
            val trimmed = line.trim()
            val tagMatch = if (trimmed.startsWith("@")) TAG_PATTERN.matchEntire(trimmed) else null
            if (tagMatch != null) {
                val name = tagMatch.groupValues[1]
                val rest = tagMatch.groupValues.getOrElse(2) { "" }.trim()
                current = if (name == "param" || name == "tparam") {
                    val subjectMatch = SUBJECT_PATTERN.matchEntire(rest)
                    MutableTag(
                        name = name,
                        subject = subjectMatch?.groupValues?.get(1),
                        description = subjectMatch?.groupValues?.get(2)?.trim().orEmpty(),
                    )
                } else {
                    MutableTag(name = name, subject = null, description = rest)
                }
                tags.add(current)
                continue
            }
            if (current != null) {
                if (trimmed.isNotEmpty()) {
                    current.description = listOf(current.description, trimmed)
                        .filter { it.isNotEmpty() }
                        .joinToString(" ")
                }
            } else {
                description.add(line)
            }
        }
        return ParsedDoc(description, tags.map { DocTag(it.name, it.subject, it.description) })
    }

    /** Short single-line summary of a doc comment, or null. */
    fun summary(parsed: ParsedDoc): String? {
        val summary = parsed.description.firstOrNull { it.isNotBlank() }?.trim() ?: return null
        return if (summary.length > 160) summary.substring(0, 157) + "..." else summary
    }

    /** Renders a declaration's documentation comment as Markdown, if present. */
    fun renderDocMarkdown(raw: String?): String? {
        if (raw == null) return null
        val parsed = parse(raw)
        val sb = StringBuilder()
        val description = parsed.description.joinToString("\n").trim()
        if (description.isNotEmpty()) {
            val paragraphs = description.split(Regex("\\n\\s*\\n"))
                .map { collapse(it, Int.MAX_VALUE) }
                .filter { it.isNotEmpty() }
            for (paragraph in paragraphs) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append(paragraph)
            }
        }
        val parameters = parsed.tags.filter { it.name == "param" || it.name == "tparam" }
        if (parameters.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("**Parameters**\n\n")
            for (tag in parameters) {
                val subject = tag.subject.orEmpty()
                sb.append("- `").append(subject).append('`')
                val desc = renderInline(tag.description)
                if (desc.isNotEmpty()) sb.append(" — ").append(desc)
                sb.append('\n')
            }
            while (sb.endsWith("\n")) sb.setLength(sb.length - 1)
        }
        for (tag in parsed.tags) {
            if (tag.name == "param" || tag.name == "tparam") continue
            if (sb.isNotEmpty()) sb.append("\n\n")
            val label = when (tag.name) {
                "return" -> "Returns"
                "warning" -> "Warning"
                "note" -> "Note"
                "deprecated" -> "Deprecated"
                else -> "@${tag.name}"
            }
            val desc = renderInline(tag.description)
            if (desc.isEmpty()) {
                sb.append("**").append(label).append("**")
            } else {
                sb.append("**").append(label).append(":** ").append(desc)
            }
        }
        val rendered = sb.toString().trim()
        return rendered.ifEmpty { null }
    }

    /** Signature label for [decl], e.g. `fn get_selection(u32 index)`. */
    fun signature(file: HexpatFile, decl: Decl): String {
        val nodeType = decl.type
        val displayName = if (nodeType == "namespace_declaration") {
            decl.qualifiedName ?: decl.name
        } else {
            decl.name
        }
        val kind = when (nodeType) {
            "function_declaration" -> "fn"
            "struct_declaration" -> "struct"
            "union_declaration" -> "union"
            "enum_declaration" -> "enum"
            "enum_entry" -> "enum entry"
            "bitfield_declaration" -> "bitfield"
            "bitfield_field" -> "field"
            "using_declaration" -> "using"
            "namespace_declaration" -> "namespace"
            "variable_declarator", "pointer_declarator" -> "variable"
            "parameter" -> "parameter"
            "template_parameter" -> "type parameter"
            else -> nodeType.replace('_', ' ')
        }
        val suffix = when (nodeType) {
            "function_declaration" -> childText(file, decl.node, "parameter_list")
            "struct_declaration",
            "union_declaration",
            "bitfield_declaration",
            "using_declaration",
            -> childText(file, decl.node, "template_parameter_list")
            else -> ""
        }
        return "$kind $displayName$suffix"
    }

    /** Markdown hover documentation for a declaration (signature fence + doc comment). */
    fun markdown(file: HexpatFile, decl: Decl): String {
        val signature = signature(file, decl)
        val raw = extractBefore(file, decl.node)
        val doc = renderDocMarkdown(raw)
        return buildString {
            append("```hexpat\n").append(signature).append("\n```")
            if (doc != null) append("\n\n").append(doc)
        }
    }

    fun signatureMarkdown(signature: String): String = "```hexpat\n$signature\n```"

    fun macroSignature(macro: MacroInfo): String {
        val params = macro.parameters?.let { "(" + it.joinToString(", ") + ")" } ?: ""
        val body = if (macro.body.isEmpty()) "" else " " + collapse(macro.body, 120)
        return "#define ${macro.name}$params$body"
    }

    fun macroMarkdown(macro: MacroInfo): String {
        val raw = extractBefore(macro.file, macro.node)
        val doc = renderDocMarkdown(raw)
        return buildString {
            append(signatureMarkdown(macroSignature(macro)))
            if (doc != null) append("\n\n").append(doc)
        }
    }

    private fun childText(file: HexpatFile, node: SyntaxNode, type: String): String {
        val child = node.children.firstOrNull { it.type == type } ?: return ""
        return collapse(file.textOf(child), 120)
    }

    private fun renderInline(text: String): String = text.trim()

    fun collapse(text: String, maxLength: Int): String {
        val collapsed = text.trim().replace(WHITESPACE, " ")
        if (collapsed.length <= maxLength) return collapsed
        if (maxLength <= 3) return collapsed.substring(0, maxLength)
        return collapsed.substring(0, maxLength - 3) + "..."
    }

    private class MutableTag(
        val name: String,
        val subject: String?,
        var description: String,
    )
}
