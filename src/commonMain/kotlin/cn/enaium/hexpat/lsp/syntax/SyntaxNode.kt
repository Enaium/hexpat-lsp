package cn.enaium.hexpat.lsp.syntax

/**
 * A lightweight immutable snapshot of a tree-sitter node. Includes both named
 * and anonymous nodes; [namedChildren] gives the grammar structure.
 *
 * Byte offsets index into the UTF-8 encoding of the source document.
 */
class SyntaxNode internal constructor(
    val type: String,
    val startByte: Int,
    val endByte: Int,
    val isNamed: Boolean,
    val isError: Boolean,
    val isMissing: Boolean,
    val fieldName: String?,
    children: List<SyntaxNode>,
) {
    /** Parent node, set by the parser while building the tree. */
    var parent: SyntaxNode? = null
        internal set

    val children: List<SyntaxNode> = children
    val namedChildren: List<SyntaxNode> = children.filter { it.isNamed }

    val isLeaf: Boolean get() = children.isEmpty()

    fun childByFieldName(name: String): SyntaxNode? = children.firstOrNull { it.fieldName == name }

    fun childrenByFieldName(name: String): List<SyntaxNode> = children.filter { it.fieldName == name }

    /** Pre-order traversal including this node when [includeSelf] is true. */
    fun descendants(includeSelf: Boolean = true): Sequence<SyntaxNode> = sequence {
        val stack = ArrayDeque<SyntaxNode>()
        if (includeSelf) {
            stack.addLast(this@SyntaxNode)
        } else {
            for (i in children.indices.reversed()) stack.addLast(children[i])
        }
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            yield(node)
            for (i in node.children.indices.reversed()) stack.addLast(node.children[i])
        }
    }

    fun namedDescendants(includeSelf: Boolean = true): Sequence<SyntaxNode> =
        descendants(includeSelf).filter { it.isNamed }

    /** All leaf tokens (named and anonymous) in source order. */
    fun leaves(): Sequence<SyntaxNode> = descendants(true).filter { it.children.isEmpty() }

    fun firstLeaf(): SyntaxNode {
        var current = this
        while (current.children.isNotEmpty()) current = current.children.first()
        return current
    }

    fun lastLeaf(): SyntaxNode {
        var current = this
        while (current.children.isNotEmpty()) current = current.children.last()
        return current
    }

    /** Deepest node whose byte range contains [offset] (zero-length nodes are ignored). */
    fun deepestNodeAt(offset: Int): SyntaxNode {
        var current = this
        while (true) {
            val child = current.children.firstOrNull { offset >= it.startByte && offset < it.endByte } ?: break
            current = child
        }
        return current
    }

    /** True when any node in this subtree is a syntax error or missing token. */
    fun hasSyntaxError(): Boolean = descendants(true).any { it.isError || it.isMissing }

    /** Returns the ancestor chain from this node up to (and including) the root. */
    fun ancestors(includeSelf: Boolean = false): Sequence<SyntaxNode> = sequence {
        var current: SyntaxNode? = if (includeSelf) this@SyntaxNode else parent
        while (current != null) {
            yield(current)
            current = current.parent
        }
    }

    /** Deepest common ancestor of this node and [other] (identity based). */
    fun commonAncestor(other: SyntaxNode): SyntaxNode? {
        val selfChain = ancestors(includeSelf = true).toList()
        val otherChain = other.ancestors(includeSelf = true).toSet()
        return selfChain.firstOrNull { it in otherChain }
    }
}
