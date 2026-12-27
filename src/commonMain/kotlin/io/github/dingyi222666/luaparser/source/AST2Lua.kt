package io.github.dingyi222666.luaparser.source

import io.github.dingyi222666.luaparser.parser.ast.node.*
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.parser.compactCallArguments
import io.github.dingyi222666.luaparser.parser.compactCallBase
import io.github.dingyi222666.luaparser.parser.isCompactShortCall

/**
 * @author: dingyi
 * @date: 2023/2/10
 * @description:
 **/
class AST2Lua : ASTVisitor<StringBuilder> {

    private var currentDepth = -1

    var indentSize = 4

    private fun indent(sb: StringBuilder): StringBuilder {
        val depth = currentDepth
        if (depth <= 0) return sb
        val totalSpaces = depth * indentSize
        if (totalSpaces <= 0) return sb
        if (totalSpaces <= SPACES.length) {
            return sb.append(SPACES, 0, totalSpaces)
        }
        var remaining = totalSpaces
        while (remaining > SPACES.length) {
            sb.append(SPACES)
            remaining -= SPACES.length
        }
        if (remaining > 0) {
            sb.append(SPACES, 0, remaining)
        }
        return sb
    }

    private fun appendLineAndIndent(value: StringBuilder): StringBuilder = indent(value.append('\n'))

    private fun appendCompactCallSuffix(value: StringBuilder, arguments: List<ExpressionNode>) {
        if (arguments.isNotEmpty() && arguments[0].canStartCompactCallSuffix()) {
            value.append(' ')
            appendExpressionList(value, arguments)
            return
        }

        appendParenthesizedCallArguments(value, arguments)
    }

    /** Comma-joined expression list routed directly through [appendExpression]. */
    private fun appendExpressionList(value: StringBuilder, nodes: List<ExpressionNode>) {
        val size = nodes.size
        for (index in 0 until size) {
            if (index != 0) {
                value.append(", ")
            }
            appendExpression(value, nodes[index])
        }
    }

    /** Comma-joined identifier list avoiding the 15-way [visitExpressionNode] chain. */
    private fun appendIdentifierList(value: StringBuilder, nodes: List<Identifier>) {
        val size = nodes.size
        for (index in 0 until size) {
            if (index != 0) {
                value.append(", ")
            }
            val id = nodes[index]
            if (id is AttributeIdentifier) {
                visitAttributeIdentifier(id, value)
            } else {
                value.append(id.name)
            }
        }
    }

    /** Frequency-ordered direct statement dispatch avoiding ASTVisitor$DefaultImpls overhead. */
    private fun dispatchStatement(node: StatementNode, value: StringBuilder) {
        when (node) {
            is LocalStatement -> visitLocalStatement(node, value)
            is CallStatement -> visitCallStatement(node, value)
            is AssignmentStatement -> visitAssignmentStatement(node, value)
            is CommentStatement -> visitCommentStatement(node, value)
            is IfStatement -> visitIfStatement(node, value)
            is FunctionDeclaration -> visitFunctionDeclaration(node, value)
            is ReturnStatement -> visitReturnStatement(node, value)
            is ForNumericStatement -> visitForNumericStatement(node, value)
            is ForGenericStatement -> visitForGenericStatement(node, value)
            is WhileStatement -> visitWhileStatement(node, value)
            is DoStatement -> visitDoStatement(node, value)
            is RepeatStatement -> visitRepeatStatement(node, value)
            is BreakStatement -> visitBreakStatement(node, value)
            is ContinueStatement -> visitContinueStatement(node, value)
            is SwitchStatement -> visitSwitchStatement(node, value)
            is WhenStatement -> visitWhenStatement(node, value)
            is GotoStatement -> visitGotoStatement(node, value)
            is LabelStatement -> visitLabelStatement(node, value)
            is CaseCause -> visitCaseCause(node, value)
            is DefaultCause -> visitDefaultCause(node, value)
            else -> super.visitStatementNode(node, value)
        }
    }

    override fun visitBlockNode(node: BlockNode, value: StringBuilder) {
        currentDepth++
        var prevNonCommentStmt: StatementNode? = null
        var prevStmt: StatementNode? = null
        val statements = node.statements
        val count = statements.size
        for (i in 0 until count) {
            val statement = statements[i]
            val isLeadingShebang =
                value.isEmpty() && statement is CommentStatement && statement.comment.startsWith('#')
            if (!isLeadingShebang) {
                // Keep consecutive doc comments separated by a blank line so re-lexing
                // does not merge two distinct doc blocks into one DOC_COMMENT token.
                if (prevStmt is CommentStatement && prevStmt.isDocComment &&
                    statement is CommentStatement && statement.isDocComment
                ) {
                    value.append('\n')
                }
                appendLineAndIndent(value)
            }
            val stmtStartPos = value.length
            dispatchStatement(statement, value)
            if (prevNonCommentStmt != null &&
                canAbsorbFollowingParen(prevNonCommentStmt) &&
                stmtStartPos < value.length &&
                value[stmtStartPos] == '('
            ) {
                value.insert(stmtStartPos, ';')
            }
            if (statement !is CommentStatement) {
                prevNonCommentStmt = statement
            }
            prevStmt = statement
        }
        node.returnStatement?.let { ret ->
            appendLineAndIndent(value)
            visitReturnStatement(ret, value)
        }
        currentDepth--
        appendLineAndIndent(value)
    }

    override fun visitStatementNode(node: StatementNode, value: StringBuilder) {
        val isLeadingShebang = value.isEmpty() && node is CommentStatement && node.comment.startsWith('#')
        if (!isLeadingShebang) {
            appendLineAndIndent(value)
        }
        dispatchStatement(node, value)
    }

    private fun canAbsorbFollowingParen(statement: StatementNode): Boolean {
        return when (statement) {
            is LocalStatement -> statement.variables.isNotEmpty()
            is AssignmentStatement,
            is CallStatement,
            is RepeatStatement,
            is WhenStatement -> true
            else -> false
        }
    }

    fun asCode(node: ChunkNode): String {
        val estimated = (node.body.statements.size * 64).coerceAtLeast(1024)
        val builder = StringBuilder(estimated)
        visitChunkNode(node, builder)
        return builder.toString()
    }

    override fun visitAssignmentStatement(node: AssignmentStatement, value: StringBuilder) {
        appendExpressionList(value, node.init)
        value.append(" = ")
        appendExpressionList(value, node.variables)
    }

    override fun visitConstantNode(node: ConstantNode, value: StringBuilder) {
        if (node.constantType == ConstantNode.TYPE.STRING) {
            appendNormalizedCrlf(value, node.rawValue.toString())
        } else {
            value.append(node.rawValue)
        }
    }

    override fun visitBinaryExpression(node: BinaryExpression, value: StringBuilder) = appendExpression(value, node)

    override fun visitUnaryExpression(node: UnaryExpression, value: StringBuilder) = appendExpression(value, node)

    override fun visitCallExpression(node: CallExpression, value: StringBuilder) = appendExpression(value, node)

    override fun visitFunctionDeclaration(node: FunctionDeclaration, value: StringBuilder) {
        if (node.isLocal) {
            value.append("local ")
        }
        value.append("function")
        node.identifier?.let {
            value.append(' ')
            appendExpression(value, it)
        }
        value.append('(')
        appendIdentifierList(value, node.params)
        value.append(')')

        node.body?.let { visitBlockNode(it, value) }

        value.append("end")
    }

    override fun visitArrayConstructorExpression(node: ArrayConstructorExpression, value: StringBuilder) {
        value.append('[')
        appendExpressionList(value, node.values)
        value.append(']')
    }

    override fun visitBreakStatement(node: BreakStatement, value: StringBuilder) {
        indent(value)
        value.append("break\n")
    }

    override fun visitCaseCause(node: CaseCause, value: StringBuilder) {
        appendLineAndIndent(value)
        value.append("case ")
        appendExpressionList(value, node.conditions)
        if (node.hasThen) value.append(" then")
        visitBlockNode(node.body, value)
    }

    override fun visitCommentStatement(commentStatement: CommentStatement, value: StringBuilder) {
        val comment = commentStatement.comment
        var end = comment.length
        while (end > 0 && (comment[end - 1] == '\n' || comment[end - 1] == '\r')) {
            end--
        }
        appendNormalizedCrlf(value, comment, 0, end)
    }

    override fun visitCallStatement(node: CallStatement, value: StringBuilder) {
        appendExpression(value, node.expression)
    }

    override fun visitContinueStatement(node: ContinueStatement, value: StringBuilder) {
        value.append("continue\n")
    }

    private fun appendClauseBody(
        value: StringBuilder,
        keyword: String,
        condition: ExpressionNode?,
        body: BlockNode,
        blankLineAfterThen: Boolean = false
    ) {
        appendLineAndIndent(value)
        value.append(keyword)
        condition?.let {
            appendExpression(value, it)
            value.append(" then")
        }
        if (blankLineAfterThen) {
            appendLineAndIndent(value)
        }
        visitBlockNode(body, value)
    }

    override fun visitDefaultCause(node: DefaultCause, value: StringBuilder) =
        appendClauseBody(value, "default", null, node.body)

    override fun visitSwitchStatement(node: SwitchStatement, value: StringBuilder) {
        value.append("switch ")
        appendExpression(value, node.condition)
        value.append(" do")
        val causes = node.causes
        for (i in 0 until causes.size) {
            when (val cause = causes[i]) {
                is CaseCause -> visitCaseCause(cause, value)
                is DefaultCause -> visitDefaultCause(cause, value)
                else -> cause.accept(this, value)
            }
        }
        appendLineAndIndent(value)
        value.append("end")
    }

    override fun visitDoStatement(node: DoStatement, value: StringBuilder) {
        value.append("do")
        visitBlockNode(node.body, value)
        value.append("end")
    }

    override fun visitElseClause(node: ElseClause, value: StringBuilder) =
        appendClauseBody(value, "else", null, node.body)

    override fun visitElseIfClause(node: ElseIfClause, value: StringBuilder) =
        appendClauseBody(value, "elseif ", node.condition, node.body, blankLineAfterThen = true)

    override fun visitForGenericStatement(node: ForGenericStatement, value: StringBuilder) {
        value.append("for ")
        appendIdentifierList(value, node.variables)
        value.append(" in ")
        appendExpressionList(value, node.iterators)
        value.append(" do")
        visitBlockNode(node.body, value)
        value.append("end")
    }

    override fun visitIdentifier(node: Identifier, value: StringBuilder) {
        value.append(node.name)
    }

    override fun visitGotoStatement(node: GotoStatement, value: StringBuilder) {
        value.append("goto ")
        value.append(node.identifier.name)
        value.append('\n')
    }

    override fun visitIfStatement(node: IfStatement, value: StringBuilder) {
        val causes = node.causes
        if (causes.isEmpty()) {
            return
        }
        for (i in 0 until causes.size) {
            when (val clause = causes[i]) {
                is ElseClause -> visitElseClause(clause, value)
                is ElseIfClause -> visitElseIfClause(clause, value)
                else -> visitIfClause(clause, value)
            }
        }
        value.append("end")
    }

    override fun visitIfClause(node: IfClause, value: StringBuilder) =
        appendClauseBody(value, "if ", node.condition, node.body)

    override fun visitMemberExpression(node: MemberExpression, value: StringBuilder) = appendExpression(value, node)

    override fun visitReturnStatement(node: ReturnStatement, value: StringBuilder) {
        value.append("return ")
        appendExpressionList(value, node.arguments)
    }

    override fun visitIndexExpression(node: IndexExpression, value: StringBuilder) = appendExpression(value, node)

    override fun visitForNumericStatement(node: ForNumericStatement, value: StringBuilder) {
        value.append("for ")
        value.append(node.variable.name)
        value.append(" = ")
        appendExpression(value, node.start)
        value.append(", ")
        appendExpression(value, node.end)
        node.step?.let {
            value.append(", ")
            appendExpression(value, it)
        }
        value.append(" do ")
        visitBlockNode(node.body, value)
        indent(value)
        value.append("end\n")
    }

    override fun visitLabelStatement(node: LabelStatement, value: StringBuilder) {
        value.append("::")
        value.append(node.identifier.name)
        value.append("::\n")
    }

    override fun visitLambdaDeclaration(node: LambdaDeclaration, value: StringBuilder) {
        value.append("lambda ")
        if (node.params.isNotEmpty()) {
            value.append('(')
            appendIdentifierList(value, node.params)
            value.append(')')
        }
        value.append(" : ")
        appendExpression(value, node.expression)
    }

    override fun visitRepeatStatement(node: RepeatStatement, value: StringBuilder) {
        value.append("repeat")
        visitBlockNode(node.body, value)
        indent(value)
        value.append("until ")
        appendExpression(value, node.condition)
    }

    override fun visitStringCallExpression(node: StringCallExpression, value: StringBuilder) = appendExpression(value, node)

    override fun visitTableCallExpression(node: TableCallExpression, value: StringBuilder) = appendExpression(value, node)

    override fun visitTableConstructorExpression(node: TableConstructorExpression, value: StringBuilder) {
        value.append('{')
        val fields = node.fields
        val count = fields.size
        if (count > 0) {
            value.append(' ')
            for (i in 0 until count) {
                if (i != 0) {
                    value.append(", ")
                }
                val field = fields[i]
                if (field is TableKeyString) {
                    visitTableKeyString(field, value)
                } else {
                    visitTableKey(field, value)
                }
            }
            value.append(' ')
        }
        value.append('}')
    }

    override fun visitTableKey(node: TableKey, value: StringBuilder) {
        if (isImplicitArrayField(node)) {
            appendExpression(value, node.value)
            return
        }

        appendBracketedExpression(value, node.key)
        value.append(" = ")
        appendExpression(value, node.value)
    }

    override fun visitTableKeyString(node: TableKeyString, value: StringBuilder) {
        appendExpression(value, node.key)
        value.append(" = ")
        appendExpression(value, node.value)
    }

    override fun visitWhenStatement(node: WhenStatement, value: StringBuilder) {
        value.append("when ")
        appendExpression(value, node.condition)
        value.append(' ')
        appendInlineWhenCause(node.ifCause, value)
        node.elseCause?.let {
            value.append(" else ")
            appendInlineWhenCause(it, value)
        }
    }

    override fun visitWhileStatement(node: WhileStatement, value: StringBuilder) {
        value.append("while ")
        appendExpression(value, node.condition)
        value.append(" do")
        visitBlockNode(node.body, value)
        indent(value)
        value.append("end\n")
    }

    override fun visitLocalStatement(node: LocalStatement, value: StringBuilder) {
        if (node.init.isNotEmpty()) {
            value.append("local ")
            appendIdentifierList(value, node.init)
        }
        if (node.variables.isNotEmpty()) {
            value.append(" = ")
            appendExpressionList(value, node.variables)
        }
    }

    override fun visitVarargLiteral(node: VarargLiteral, value: StringBuilder) {
        value.append("...")
    }

    override fun visitAttributeIdentifier(identifier: AttributeIdentifier, value: StringBuilder) {
        value.append(identifier.name)
        identifier.attributeName?.let {
            value.append(" <").append(it).append('>')
        }
    }

    private fun appendExpression(value: StringBuilder, expression: ExpressionNode) {
        appendExpression(value, expression, parentPrecedence = Int.MIN_VALUE, parentOperator = null, isRightChild = false)
    }

    private fun appendExpression(
        value: StringBuilder,
        expression: ExpressionNode,
        parentPrecedence: Int,
        parentOperator: ExpressionOperator?,
        isRightChild: Boolean
    ) {
        // Fast path for the two overwhelmingly most common leaf nodes (never need parens).
        when (expression) {
            is Identifier -> {
                if (expression is AttributeIdentifier) {
                    visitAttributeIdentifier(expression, value)
                } else {
                    value.append(expression.name)
                }
                return
            }
            is ConstantNode -> {
                if (expression.constantType == ConstantNode.TYPE.STRING) {
                    appendNormalizedCrlf(value, expression.rawValue.toString())
                } else {
                    value.append(expression.rawValue)
                }
                return
            }
        }

        val needsParens = needsParentheses(expression, parentPrecedence, parentOperator, isRightChild)
        if (needsParens) {
            value.append('(')
        }

        when (expression) {
            is CallExpression -> {
                if (expression is StringCallExpression || expression is TableCallExpression || expression.isCompactShortCall()) {
                    appendCompactCallExpression(value, expression)
                } else {
                    appendPrefixBase(value, expression.base)
                    appendParenthesizedCallArguments(value, expression.arguments)
                }
            }

            is MemberExpression -> {
                appendPrefixBase(value, expression.base)
                value.append(expression.indexer)
                value.append(expression.identifier.name)
            }

            is BinaryExpression -> {
                val precedence = binaryPrecedence(expression.operator)
                val operator = expression.operator
                expression.left?.let { appendExpression(value, it, precedence, operator, false) }
                value.append(' ').append(operator.value).append(' ')
                expression.right?.let { appendExpression(value, it, precedence, operator, true) }
            }

            is IndexExpression -> {
                appendPrefixBase(value, expression.base)
                appendBracketedExpression(value, expression.index)
            }

            is UnaryExpression -> {
                val operator = expression.operator
                val precedence = 11
                value.append(operator.value)
                if (operator == ExpressionOperator.NOT ||
                    (operator == ExpressionOperator.MINUS && startsWithMinus(expression.arg, precedence))
                ) {
                    value.append(' ')
                }
                appendExpression(value, expression.arg, precedence, operator, true)
            }

            is TableConstructorExpression -> visitTableConstructorExpression(expression, value)
            is FunctionDeclaration -> visitFunctionDeclaration(expression, value)
            is ArrayConstructorExpression -> visitArrayConstructorExpression(expression, value)
            is LambdaDeclaration -> visitLambdaDeclaration(expression, value)
            is VarargLiteral -> value.append("...")
            ExpressionNode.EMPTY, is ExpressionNode.Companion.ExpressionNodeSupport -> Unit
            else -> error("Unsupported expression node: ${expression::class.simpleName}")
        }

        if (needsParens) {
            value.append(')')
        }
    }

    private fun appendPrefixBase(value: StringBuilder, base: ExpressionNode) {
        if (base is Identifier) {
            if (base is AttributeIdentifier) visitAttributeIdentifier(base, value) else value.append(base.name)
            return
        }
        val isPrefixExp = base is MemberExpression ||
            base is IndexExpression ||
            base is CallExpression
        if (isPrefixExp) {
            appendExpression(value, base, parentPrecedence = 13, parentOperator = null, isRightChild = false)
        } else {
            value.append('(')
            appendExpression(value, base)
            value.append(')')
        }
    }

    private fun appendBracketedExpression(value: StringBuilder, expression: ExpressionNode) {
        value.append('[')
        val contentStart = value.length
        appendExpression(value, expression)
        val needsSpacing = contentStart < value.length &&
            (value[contentStart] == '[' || value[contentStart] == '=')
        if (needsSpacing) {
            value.insert(contentStart, ' ')
            value.append(' ')
        }
        value.append(']')
    }

    private fun startsWithMinus(expression: ExpressionNode, parentPrecedence: Int): Boolean {
        if (needsParentheses(expression, parentPrecedence, ExpressionOperator.MINUS, isRightChild = true)) {
            return false
        }
        return when (expression) {
            is UnaryExpression -> expression.operator == ExpressionOperator.MINUS
            is BinaryExpression -> expression.left?.let { startsWithMinus(it, binaryPrecedence(expression.operator)) } == true
            is ConstantNode -> {
                val raw = expression.rawValue
                if (raw is CharSequence) raw.isNotEmpty() && raw[0] == '-' else raw.toString().startsWith('-')
            }
            else -> false
        }
    }

    private fun appendCompactCallExpression(value: StringBuilder, expression: CallExpression) {
        appendPrefixBase(value, expression.compactCallBase())
        appendCompactCallSuffix(value, expression.compactCallArguments())
    }

    private fun appendParenthesizedCallArguments(value: StringBuilder, arguments: List<ExpressionNode>) {
        value.append('(')
        appendExpressionList(value, arguments)
        value.append(')')
    }

    private fun appendInlineWhenCause(statement: StatementNode, value: StringBuilder) {
        when (statement) {
            is AssignmentStatement -> visitAssignmentStatement(statement, value)
            is CallStatement -> visitCallStatement(statement, value)
            else -> visitStatementNode(statement, value)
        }
    }

    private fun needsParentheses(
        expression: ExpressionNode,
        parentPrecedence: Int,
        parentOperator: ExpressionOperator?,
        isRightChild: Boolean
    ): Boolean {
        val precedence = expressionPrecedence(expression)
        if (precedence == Int.MAX_VALUE) {
            return false
        }
        if (precedence != parentPrecedence) {
            return precedence < parentPrecedence
        }

        return expression is BinaryExpression && parentOperator != null &&
                isRightAssociative(parentOperator) != isRightChild
    }

    private fun expressionPrecedence(expression: ExpressionNode): Int {
        return when (expression) {
            is BinaryExpression -> binaryPrecedence(expression.operator)
            is UnaryExpression -> 11
            is CallExpression, is MemberExpression, is IndexExpression -> 13
            else -> Int.MAX_VALUE
        }
    }

    private fun binaryPrecedence(operator: ExpressionOperator): Int {
        return when (operator) {
            ExpressionOperator.OR -> 1
            ExpressionOperator.AND -> 2
            ExpressionOperator.LT, ExpressionOperator.GT, ExpressionOperator.LE, ExpressionOperator.GE, ExpressionOperator.EQ, ExpressionOperator.NE -> 3
            ExpressionOperator.BIT_OR -> 4
            ExpressionOperator.BIT_TILDE -> 5
            ExpressionOperator.BIT_AND -> 6
            ExpressionOperator.BIT_LT, ExpressionOperator.BIT_GT -> 7
            ExpressionOperator.CONCAT -> 8
            ExpressionOperator.ADD, ExpressionOperator.MINUS -> 9
            ExpressionOperator.DOUBLE_DIV, ExpressionOperator.DIV, ExpressionOperator.MOD, ExpressionOperator.MULT -> 10
            ExpressionOperator.BIT_EXP -> 12
            ExpressionOperator.NOT, ExpressionOperator.GETLEN -> 11
        }
    }

    private fun isRightAssociative(operator: ExpressionOperator): Boolean {
        return operator == ExpressionOperator.CONCAT || operator == ExpressionOperator.BIT_EXP
    }

    private fun isImplicitArrayField(node: TableKey): Boolean {
        val key = node.key as? ConstantNode ?: return false
        return key.constantType == ConstantNode.TYPE.INTERGER && key.range.start == key.range.end
    }

    private fun ExpressionNode.canStartCompactCallSuffix(): Boolean {
        return this is TableConstructorExpression || this is ConstantNode && constantType == ConstantNode.TYPE.STRING
    }

    private fun appendNormalizedCrlf(
        sb: StringBuilder,
        text: CharSequence,
        start: Int = 0,
        end: Int = text.length
    ) {
        var chunkStart = start
        var i = start
        while (i < end) {
            if (text[i] == '\r' && i + 1 < end && text[i + 1] == '\n') {
                if (i > chunkStart) {
                    sb.append(text, chunkStart, i)
                }
                sb.append('\n')
                i += 2
                chunkStart = i
            } else {
                i++
            }
        }
        if (chunkStart < end) {
            sb.append(text, chunkStart, end)
        }
    }

    private companion object {
        const val SPACES = "                                                                                                                                "
    }
}
