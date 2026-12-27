package io.github.dingyi222666.luaparser.semantic.model

import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.BlockNode
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.parser.ast.node.safeParent
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.binder.comparePositions
import io.github.dingyi222666.luaparser.semantic.binder.compareRangeSpecificity
import io.github.dingyi222666.luaparser.semantic.binder.isPositionWithin
import io.github.dingyi222666.luaparser.semantic.binder.isValidNonEmptyRange

internal class NodePositionIndex(root: BaseASTNode) {
    private data class Entry(
        val node: BaseASTNode,
        val range: Range,
        val order: Int
    )

    // Partition entries into single-line buckets indexed directly by 1-based line number
    // plus a small multiline list (Chunk, Block, Function, If, Table, etc.). Queries check
    // only the target line's bucket + multiline spans covering that line: O(k_line + k_multi)
    // instead of O(N_nodes), while preserving identical compareEntries tie-breaking.
    private val singleLineByLine: Array<List<Entry>?>
    private val multiLineEntries: List<Entry>
    val memberExpressions: List<MemberExpression>
    val identifiers: List<Identifier>

    init {
        val singleLineRaw = mutableListOf<Entry>()
        val multiLineRaw = mutableListOf<Entry>()
        val collectedMembers = mutableListOf<MemberExpression>()
        val collectedIdentifiers = mutableListOf<Identifier>()
        var maxSingleLine = 0
        val startNode = when (root) {
            is BlockNode -> root.safeParent as? ChunkNode ?: root
            else -> root
        }

        var order = 0
        fun record(node: BaseASTNode) {
            val range = node.range
            if (isValidNonEmptyRange(range)) {
                val entry = Entry(node = node, range = range, order = order++)
                val startLine = range.start.line
                if (startLine == range.end.line && startLine in 1..MAX_LINE_ARRAY_INDEX) {
                    singleLineRaw += entry
                    if (startLine > maxSingleLine) maxSingleLine = startLine
                } else {
                    multiLineRaw += entry
                }
            }
        }
        val visitor = object : ASTVisitor<Unit> {
            override fun visitChunkNode(node: ChunkNode, value: Unit) {
                record(node)
                super.visitChunkNode(node, value)
            }

            override fun visitBlockNode(node: BlockNode, value: Unit) {
                record(node)
                super.visitBlockNode(node, value)
            }

            override fun visitStatementNode(node: io.github.dingyi222666.luaparser.parser.ast.node.StatementNode, value: Unit) {
                record(node)
                super.visitStatementNode(node, value)
            }

            override fun visitExpressionNode(node: io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode, value: Unit) {
                record(node)
                if (node is MemberExpression) collectedMembers += node
                super.visitExpressionNode(node, value)
            }

            override fun visitIdentifier(node: io.github.dingyi222666.luaparser.parser.ast.node.Identifier, value: Unit) {
                record(node)
                collectedIdentifiers += node
            }

            override fun visitAttributeIdentifier(identifier: io.github.dingyi222666.luaparser.parser.ast.node.AttributeIdentifier, value: Unit) {
                record(identifier)
            }

            override fun visitCommentStatement(commentStatement: io.github.dingyi222666.luaparser.parser.ast.node.CommentStatement, value: Unit) {
                record(commentStatement)
            }
        }

        when (startNode) {
            is ChunkNode -> visitor.visitChunkNode(startNode, Unit)
            is BlockNode -> visitor.visitBlockNode(startNode, Unit)
            is io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode -> visitor.visitExpressionNode(startNode, Unit)
            is io.github.dingyi222666.luaparser.parser.ast.node.StatementNode -> visitor.visitStatementNode(startNode, Unit)
            else -> record(startNode)
        }

        val buckets = arrayOfNulls<MutableList<Entry>>(maxSingleLine + 1)
        for (i in 0 until singleLineRaw.size) {
            val entry = singleLineRaw[i]
            val line = entry.range.start.line
            var bucket = buckets[line]
            if (bucket == null) {
                bucket = ArrayList(4)
                buckets[line] = bucket
            }
            bucket.add(entry)
        }
        @Suppress("UNCHECKED_CAST")
        singleLineByLine = buckets as Array<List<Entry>?>
        multiLineEntries = multiLineRaw
        memberExpressions = collectedMembers
        identifiers = collectedIdentifiers
    }

    fun findInnermost(position: Position): BaseASTNode? {
        var best: Entry? = null
        val targetLine = position.line
        if (targetLine in 1 until singleLineByLine.size) {
            val lineEntries = singleLineByLine[targetLine]
            if (lineEntries != null) {
                for (i in 0 until lineEntries.size) {
                    val entry = lineEntries[i]
                    if (isPositionWithin(entry.range.start, entry.range.end, position) &&
                        (best == null || compareEntries(entry, best) < 0)
                    ) {
                        best = entry
                    }
                }
            }
        }
        for (i in 0 until multiLineEntries.size) {
            val entry = multiLineEntries[i]
            val range = entry.range
            if (targetLine < range.start.line || targetLine > range.end.line) {
                continue
            }
            if (isPositionWithin(range.start, range.end, position) &&
                (best == null || compareEntries(entry, best) < 0)
            ) {
                best = entry
            }
        }
        return best?.node
    }

    fun findEnclosing(position: Position): List<BaseASTNode> {
        val matches = mutableListOf<Entry>()
        val targetLine = position.line
        if (targetLine in 1 until singleLineByLine.size) {
            val lineEntries = singleLineByLine[targetLine]
            if (lineEntries != null) {
                for (i in 0 until lineEntries.size) {
                    val entry = lineEntries[i]
                    if (isPositionWithin(entry.range.start, entry.range.end, position)) {
                        matches.add(entry)
                    }
                }
            }
        }
        for (i in 0 until multiLineEntries.size) {
            val entry = multiLineEntries[i]
            val range = entry.range
            if (targetLine < range.start.line || targetLine > range.end.line) {
                continue
            }
            if (isPositionWithin(range.start, range.end, position)) {
                matches.add(entry)
            }
        }
        if (matches.size > 1) {
            matches.sortWith(::compareEntries)
        }
        return matches.map(Entry::node)
    }

    /** The model and workspace facade share one caret-to-member decision. */
    fun completionMemberAt(position: Position): MemberExpression? {
        val targetLine = position.line
        return memberExpressions.asSequence()
            .filter { targetLine >= it.range.start.line && targetLine <= it.range.end.line && it.isCompletionSite(position) }
            .maxWithOrNull(compareBy<MemberExpression> { it.base.range.end.line }
                .thenBy { it.base.range.end.column }
                .thenBy { it.range.start.line }
                .thenBy { it.range.start.column }
                .thenByDescending { it.range.end.line }
                .thenByDescending { it.range.end.column }
                .thenBy { if (it.identifier.name.isBlank()) 1 else 0 })
    }

    private fun compareEntries(a: Entry, b: Entry): Int {
        val specificity = compareRangeSpecificity(a.range, b.range)
        return if (specificity != 0) specificity else b.order.compareTo(a.order)
    }

    private companion object {
        const val MAX_LINE_ARRAY_INDEX = 65_536
    }
}

internal fun MemberExpression.isCompletionSite(position: Position): Boolean {
    // Receivers of completed accesses stay lexical. The indexer, member prefix and
    // trailing blank member are completion sites, including half-open range ends.
    if (comparePositions(position, base.range.end) < 0) return false
    if (comparePositions(position, range.start) < 0) return false
    val end = range.end
    return comparePositions(position, end) <= 0 ||
        (position.line == end.line && position.column == end.column + 1)
}
