package io.github.dingyi222666.luaparser.parser

import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.parser.ast.node.*
import io.github.dingyi222666.luaparser.util.equalsMore

/**
 * Pratt expression parser, prefix/call/member/index chains, table & array constructors,
 * lambda expressions, and expression-list helpers for [LuaParser].
 */

//region Operator Precedence & Classification Helpers

internal fun binaryPrecedence(tokenTypes: LuaTokenTypes): Int {
    return when (tokenTypes) {
        LuaTokenTypes.OR -> 1
        LuaTokenTypes.AND -> 2
        LuaTokenTypes.LT, LuaTokenTypes.GT, LuaTokenTypes.LE, LuaTokenTypes.GE, LuaTokenTypes.EQ, LuaTokenTypes.NE -> 3
        LuaTokenTypes.BIT_OR -> 4
        LuaTokenTypes.BIT_TILDE -> 5
        LuaTokenTypes.BIT_AND -> 6
        LuaTokenTypes.BIT_LTLT, LuaTokenTypes.BIT_RTRT -> 7
        LuaTokenTypes.CONCAT -> 8
        LuaTokenTypes.PLUS, LuaTokenTypes.MINUS -> 9
        LuaTokenTypes.DOUBLE_DIV, LuaTokenTypes.DIV, LuaTokenTypes.MOD, LuaTokenTypes.MULT -> 10
        LuaTokenTypes.EXP -> 12
        else -> 0
    }
}

private fun isRightAssociative(tokenTypes: LuaTokenTypes): Boolean =
    tokenTypes == LuaTokenTypes.CONCAT || tokenTypes == LuaTokenTypes.EXP

internal fun LuaParser.binaryOperatorForToken(tokenTypes: LuaTokenTypes): ExpressionOperator = when (tokenTypes) {
    LuaTokenTypes.OR -> ExpressionOperator.OR
    LuaTokenTypes.AND -> ExpressionOperator.AND
    LuaTokenTypes.LT -> ExpressionOperator.LT
    LuaTokenTypes.GT -> ExpressionOperator.GT
    LuaTokenTypes.LE -> ExpressionOperator.LE
    LuaTokenTypes.GE -> ExpressionOperator.GE
    LuaTokenTypes.EQ -> ExpressionOperator.EQ
    LuaTokenTypes.NE -> ExpressionOperator.NE
    LuaTokenTypes.BIT_OR -> ExpressionOperator.BIT_OR
    LuaTokenTypes.BIT_TILDE -> ExpressionOperator.BIT_TILDE
    LuaTokenTypes.BIT_AND -> ExpressionOperator.BIT_AND
    LuaTokenTypes.BIT_LTLT -> ExpressionOperator.BIT_LT
    LuaTokenTypes.BIT_RTRT -> ExpressionOperator.BIT_GT
    LuaTokenTypes.CONCAT -> ExpressionOperator.CONCAT
    LuaTokenTypes.PLUS -> ExpressionOperator.ADD
    LuaTokenTypes.MINUS -> ExpressionOperator.MINUS
    LuaTokenTypes.DOUBLE_DIV -> ExpressionOperator.DOUBLE_DIV
    LuaTokenTypes.DIV -> ExpressionOperator.DIV
    LuaTokenTypes.MOD -> ExpressionOperator.MOD
    LuaTokenTypes.MULT -> ExpressionOperator.MULT
    LuaTokenTypes.EXP -> ExpressionOperator.BIT_EXP
    else -> error("unexpected binary operator near ${lexerText()}")
}

internal fun LuaParser.unaryOperatorForToken(tokenTypes: LuaTokenTypes): ExpressionOperator = when (tokenTypes) {
    LuaTokenTypes.MINUS -> ExpressionOperator.MINUS
    LuaTokenTypes.NOT -> ExpressionOperator.NOT
    LuaTokenTypes.GETN -> ExpressionOperator.GETLEN
    LuaTokenTypes.BIT_TILDE -> ExpressionOperator.BIT_TILDE
    else -> error("unexpected unary operator near ${lexerText()}")
}

/**
 * AndroLua C-style compound assignment tokens (`+=` `-=` `*=` `/=` `//=` `%=`
 * `..=` `&=` `|=` `^=` `<<=` `>>=`) mapped to the plain binary operator used
 * by the desugared RHS.
 */
internal fun compoundAssignmentOperator(tokenTypes: LuaTokenTypes): ExpressionOperator? {
    return when (tokenTypes) {
        LuaTokenTypes.ADD_ASSIGN -> ExpressionOperator.ADD
        LuaTokenTypes.SUB_ASSIGN -> ExpressionOperator.MINUS
        LuaTokenTypes.MUL_ASSIGN -> ExpressionOperator.MULT
        LuaTokenTypes.DIV_ASSIGN -> ExpressionOperator.DIV
        LuaTokenTypes.DOUBLE_DIV_ASSIGN -> ExpressionOperator.DOUBLE_DIV
        LuaTokenTypes.MOD_ASSIGN -> ExpressionOperator.MOD
        LuaTokenTypes.CONCAT_ASSIGN -> ExpressionOperator.CONCAT
        LuaTokenTypes.BIT_AND_ASSIGN -> ExpressionOperator.BIT_AND
        LuaTokenTypes.BIT_OR_ASSIGN -> ExpressionOperator.BIT_OR
        LuaTokenTypes.EXP_ASSIGN -> ExpressionOperator.BIT_EXP
        LuaTokenTypes.SHL_ASSIGN -> ExpressionOperator.BIT_LT
        LuaTokenTypes.SHR_ASSIGN -> ExpressionOperator.BIT_GT
        else -> null
    }
}

/** funcargs starters: `(` call, `{` table call, string / long-string call. */
internal fun startsFuncargs(tokenTypes: LuaTokenTypes): Boolean =
    tokenTypes == LuaTokenTypes.LPAREN ||
        tokenTypes == LuaTokenTypes.LCURLY ||
        tokenTypes == LuaTokenTypes.STRING ||
        tokenTypes == LuaTokenTypes.LONG_STRING

private fun canStartTableArrayField(tokenTypes: LuaTokenTypes): Boolean {
    return binaryPrecedence(tokenTypes) > 0 ||
        startsFuncargs(tokenTypes) ||
        tokenTypes == LuaTokenTypes.DOT ||
        tokenTypes == LuaTokenTypes.COLON ||
        tokenTypes == LuaTokenTypes.LBRACK
}

private fun binaryLeftOperand(node: ExpressionNode): ExpressionNode =
    if (node is CallExpression && node.arguments.isEmpty() && node.isCompactShortCall()) node.base else node

// target ::= Name | prefixexp '.' Name | prefixexp '[' exp ']'
internal fun LuaParser.isAssignmentTarget(
    expression: ExpressionNode,
    allowParenthesized: Boolean = false
): Boolean =
    (allowParenthesized || expression !in parenthesizedExpressions) &&
        (expression is Identifier || expression is MemberExpression || expression is IndexExpression)

//endregion

//region Placeholder & Recovery Expression Helpers

internal fun emptyExpression(parent: BaseASTNode, bad: Boolean = false): ExpressionNode =
    ExpressionNode.Companion.ExpressionNodeSupport().also { it.parent = parent; it.bad = bad }

internal fun missingExpression(parent: BaseASTNode): ExpressionNode =
    emptyExpression(parent, bad = true)

internal fun LuaParser.malformedLiteral(parent: BaseASTNode): ExpressionNode {
    val text = lexerText(true)
    warning(malformedTokenNear(text))
    return ConstantNode(ConstantNode.TYPE.UNKNOWN, malformedTokenHead(text)).also { it.parent = parent; it.bad = true }
}

/**
 * Recovery shape shared by parseExpStatement / parseWhenCause failure paths: wrap a non-call
 * expression in a bad CallExpression/CallStatement so the statement survives with a diagnostic.
 */
internal fun badCallStatement(parent: BaseASTNode, base: ExpressionNode): CallStatement {
    return CallStatement().apply stmt@{
        this.parent = parent
        expression = CallExpression().apply {
            this.parent = this@stmt
            this.base = base
            base.parent = this
            bad = true
        }
    }
}

private inline fun LuaParser.parseExpressionTermOrMissing(
    parent: BaseASTNode,
    recoverStatementStartAfterLineBreak: Boolean,
    crossinline strictErrorMessage: () -> String,
    recoversStatementStart: (LuaTokenTypes) -> Boolean,
    parseTarget: (BaseASTNode) -> ExpressionNode
): ExpressionNode {
    // Capture linebreak BEFORE any peek/pushback so WrapperLuaLexer is not already
    // sitting on the next NAME. Skip completely in strict mode where it is unused.
    val hasLineBreakBefore = errorRecovery && recoverStatementStartAfterLineBreak &&
        hasLineBreakBeforeNextSignificantToken()
    var token = peek()
    val skippedComments = isCommentToken(token)
    if (skippedComments) {
        skipCommentTokens()
        token = peek()
    }
    return if (errorRecovery && !skippedComments && hasLineBreakBefore && recoversStatementStart(token)) {
        missingExpression(parent)
    } else if (isExpressionStart(token)) {
        parseTarget(parent)
    } else if (errorRecovery) {
        missingExpression(parent)
    } else {
        error(strictErrorMessage())
    }
}

internal fun LuaParser.parseExpressionOrMissing(
    parent: BaseASTNode,
    recoverStatementStartAfterLineBreak: Boolean = true
): ExpressionNode =
    parseExpressionTermOrMissing(
        parent,
        recoverStatementStartAfterLineBreak,
        { expressionExpectedNearNextToken() },
        { shouldRecoverStatementStartAsMissingExpression(it) },
        { parseExp(it) }
    )

internal fun LuaParser.parseAssignmentTargetOrMissing(parent: BaseASTNode): ExpressionNode =
    parseExpressionTermOrMissing(
        parent,
        true,
        { nameExpectedNearNextToken() },
        { isStatementStart(it) },
        { parsePrefixExp(it) }
    )

//endregion

//region Pratt Expression Parser

internal fun LuaParser.parseExp(parent: BaseASTNode): ExpressionNode = parseSubExp(parent, 0)

// functiondef ::= function funcbody
internal fun LuaParser.parseFunctionExp(parent: BaseASTNode): FunctionDeclaration {
    val result = FunctionDeclaration()
    result.parent = parent
    return parseFunctionBody(result, lexer.line())
}

internal fun LuaParser.parseSubExp(parent: BaseASTNode, minPrecedence: Int): ExpressionNode {
    var next = peek()
    if (isCommentToken(next)) {
        skipCommentTokens()
        next = peek()
    }
    markLocation()
    var node: ExpressionNode = when (next) {
        LuaTokenTypes.MINUS,
        LuaTokenTypes.GETN,
        LuaTokenTypes.BIT_TILDE,
        LuaTokenTypes.NOT -> parseUnaryExpression(parent)

        LuaTokenTypes.ELLIPSIS -> {
            if (!errorRecovery && varargFunctionStack.lastOrNull() == false) {
                error("vararg expression is only valid inside a vararg function")
            }
            advance()
            VarargLiteral()
        }

        LuaTokenTypes.NIL -> {
            advance()
            ConstantNode.precomputed(ConstantNode.TYPE.NIL, "nil", "nil")
        }

        LuaTokenTypes.FALSE -> {
            advance()
            ConstantNode.precomputed(ConstantNode.TYPE.BOOLEAN, "false", "false")
        }

        LuaTokenTypes.TRUE -> {
            advance()
            ConstantNode.precomputed(ConstantNode.TYPE.BOOLEAN, "true", "true")
        }

        LuaTokenTypes.LONG_STRING, LuaTokenTypes.STRING -> {
            advance()
            val text = lexerTextString()
            ConstantNode.precomputed(ConstantNode.TYPE.STRING, text, text)
        }

        LuaTokenTypes.NUMBER -> {
            advance()
            ConstantNode.fromNumberLexeme(lexerTextString())
        }

        LuaTokenTypes.LAMBDA ->
            androLuaOnly("lambda expression", useNextTokenRange = true) { parseLambdaExp(parent) }

        LuaTokenTypes.FUNCTION -> {
            advance()
            parseFunctionExp(parent)
        }

        LuaTokenTypes.LBRACK -> {
            if (!isAndroLua() && errorRecovery &&
                (recoverIncompleteWorkspaceSnippet || isExpressionTerminator(peekNPastComments(2)))
            ) {
                advance()
                warning("array constructor is only supported in androlua 5.3")
                missingExpression(parent)
            } else {
                androLuaOnly("array constructor", useNextTokenRange = true) { parseArrayConstructorExpression(parent) }
            }
        }

        LuaTokenTypes.LCURLY -> parseTableConstructorExpression(parent)

        LuaTokenTypes.BAD_CHARACTER -> {
            if (errorRecovery) malformedLiteral(parent) else parsePrefixExp(parent)
        }

        else -> {
            if (errorRecovery && isExpressionTerminator(next)) {
                missingExpression(parent)
            } else {
                parsePrefixExp(parent)
            }
        }
    }

    node = finishNode(node)
    return parseSubExpTail(parent, node, minPrecedence)
}

internal fun LuaParser.parseSubExpTail(
    parent: BaseASTNode,
    initial: ExpressionNode,
    minPrecedence: Int
): ExpressionNode {
    var node = initial
    while (true) {
        val operatorToken = peekPastComments()
        val precedence = binaryPrecedence(operatorToken)
        if (precedence <= 0 || precedence < minPrecedence) {
            node.parent = parent
            return node
        }

        skipCommentTokens()
        advance()
        val leftOperand = binaryLeftOperand(node)
        val spanStart = leftOperand.range.start
        val binary = BinaryExpression().apply {
            this.parent = parent
            left = leftOperand
            leftOperand.parent = this
            operator = binaryOperatorForToken(operatorToken)
        }

        val nextMinPrecedence = if (isRightAssociative(operatorToken)) precedence else precedence + 1
        binary.right = parseOperandOrMissing(binary, nextMinPrecedence)
        finishNodeSpanning(binary, spanStart)
        node = binary
    }
}

/**
 * Shared binary-right-operand / unary-operand parse with recovery.
 * Note: [hasClosingParenAhead] is evaluated lazily only when `errorRecovery && hasLineBreakBeforeOperand`,
 * preventing O(N^2) lookahead scans on same-line parenthesized expressions and strict mode parses.
 */
private fun LuaParser.parseOperandOrMissing(parent: BaseASTNode, minPrecedence: Int): ExpressionNode {
    if (!errorRecovery) {
        skipCommentTokens()
        return parseSubExp(parent, minPrecedence)
    }
    val hasLineBreakBeforeOperand = hasLineBreakBeforeNextSignificantToken()
    var operandToken = peek()
    val skippedComments = isCommentToken(operandToken)
    if (skippedComments) {
        skipCommentTokens()
        operandToken = peek()
    }
    val recoversByBoundary = isExpressionTerminator(operandToken) ||
        (!skippedComments && hasLineBreakBeforeOperand &&
            !((callParenDepth > 0 || exprParenDepth > 0) && hasClosingParenAhead()) &&
            shouldRecoverStatementStartAsMissingExpression(operandToken))
    if (recoversByBoundary || !isExpressionStart(operandToken)) {
        if (!recoversByBoundary) {
            val near = peek { lexerText() }
            warning("<expression> expected near $near")
        }
        return missingExpression(parent)
    }
    return parseSubExp(parent, minPrecedence)
}

// unop ::= '-' | not | '#' | '~'
private fun LuaParser.parseUnaryExpression(parent: BaseASTNode): UnaryExpression {
    val operatorToken = advance()
    val result = UnaryExpression()
    result.parent = parent
    result.operator = unaryOperatorForToken(operatorToken)
    result.arg = parseOperandOrMissing(result, 11)
    return result
}

//endregion

//region Constructors & Lambdas

// arrayconstructor ::= '[' [explist] ']'
private fun LuaParser.parseArrayConstructorExpression(parent: BaseASTNode): ArrayConstructorExpression {
    expectToken(LuaTokenTypes.LBRACK) { "'[' expected near ${lexerText()}" }
    val result = ArrayConstructorExpression()
    result.parent = parent

    skipCommentTokens()
    if (consumeToken(LuaTokenTypes.RBRACK)) {
        return result
    }

    if (isExpressionStart(peek())) {
        parseExpListInto(result, result.values)
    }
    recoverTokenPastComments(LuaTokenTypes.RBRACK) { rbrackExpectedNearToken() }

    return result
}

// lambdadef ::= lambda ( [parlist] | ['(' [parlist] ')'] ) (':'|'=>'|'->') exp
private fun LuaParser.parseLambdaExp(parent: BaseASTNode): LambdaDeclaration {
    expectToken(LuaTokenTypes.LAMBDA) { "<lambda> expected near ${lexerText()}" }
    val result = LambdaDeclaration()
    result.parent = parent

    skipCommentTokens()
    if (consumeToken(LuaTokenTypes.LPAREN)) {
        skipCommentTokens()
        if (!consumeToken(LuaTokenTypes.RPAREN)) {
            if (peekToken(LuaTokenTypes.NAME)) {
                parseNameListInto(result, result.params)
            }
            recoverTokenPastComments(LuaTokenTypes.RPAREN) { rparenExpectedNearToken() }
        }
    }

    skipCommentTokens()
    if (peekToken(LuaTokenTypes.NAME)) {
        parseNameListInto(result, result.params)
    }

    skipCommentTokens()
    run {
        if (consumeToken(LuaTokenTypes.COLON)) return@run
        if (consumeToken(LuaTokenTypes.MINUS)) {
            recoverTokenPastComments(LuaTokenTypes.GT) { "'->' expected near ${lexerText()}" }
            return@run
        }
        if (consumeToken(LuaTokenTypes.ASSIGN)) {
            recoverTokenPastComments(LuaTokenTypes.GT) { "'=>' expected near ${lexerText()}" }
            return@run
        }
        warning(colonExpectedNearToken())
    }

    skipCommentTokens()
    result.expression = if (errorRecovery && isExpressionTerminator(peek())) {
        missingExpression(result)
    } else {
        parseExp(result)
    }
    return result
}

// tableconstructor ::= '{' [fieldlist] '}'
internal fun LuaParser.parseTableConstructorExpression(parent: BaseASTNode): TableConstructorExpression {
    val result = TableConstructorExpression()
    val currentLine = lexer.line()
    result.parent = parent
    expectToken(LuaTokenTypes.LCURLY) { "'{' expected near ${lexerText()}" }
    skipCommentTokens()
    if (consumeToken(LuaTokenTypes.RCURLY)) {
        return result
    }
    tableConstructorDepth++
    try {
        parseFieldListInto(result, result.fields)
    } finally {
        tableConstructorDepth--
    }
    recoverTokenPastComments(LuaTokenTypes.RCURLY) {
        "'}' expected (to close '{' at line $currentLine) near ${lexerText()}"
    }

    return result
}

// fieldlist ::= field {fieldsep field} [fieldsep]
private fun LuaParser.parseFieldListInto(parent: BaseASTNode, fields: MutableList<TableKey>) {
    var index = 1
    while (true) {
        if (fields.isNotEmpty()) {
            skipCommentTokens()
            val sep = peek()
            if (sep != LuaTokenTypes.COMMA && sep != LuaTokenTypes.SEMI) {
                break
            }
            advance()
        }
        skipCommentTokens()
        val first = peek()
        val field: TableKey = when (first) {
            LuaTokenTypes.NAME -> {
                val afterName = peekNPastComments(2)
                val isStringKey = afterName == LuaTokenTypes.ASSIGN ||
                    (errorRecovery && afterName != LuaTokenTypes.COMMA &&
                        afterName != LuaTokenTypes.SEMI &&
                        afterName != LuaTokenTypes.RCURLY &&
                        !canStartTableArrayField(afterName))
                if (isStringKey) {
                    parseTableStringKey(parent)
                } else {
                    val key = parseImplicitArrayField(parent, index)
                    index++
                    key
                }
            }

            LuaTokenTypes.LBRACK -> parseTableKey(parent)
            LuaTokenTypes.EOF, LuaTokenTypes.RCURLY, LuaTokenTypes.RPAREN -> break
            else -> {
                val isContextualKey = isAndroLua() &&
                    io.github.dingyi222666.luaparser.lexer.LuaLexer.isAndroLuaKeyword(first) &&
                    peekNPastComments(2) == LuaTokenTypes.ASSIGN &&
                    peekNPastComments(3) != LuaTokenTypes.GT
                if (isContextualKey) {
                    parseTableStringKey(parent)
                } else {
                    val key = parseImplicitArrayField(parent, index)
                    index++
                    key
                }
            }
        }
        fields.add(finishNode(field))
    }

    skipCommentTokens()
    val trailingSep = peek()
    if (trailingSep == LuaTokenTypes.COMMA || trailingSep == LuaTokenTypes.SEMI) {
        advance()
    }
    skipCommentTokens()
}

private fun LuaParser.parseImplicitArrayField(parent: BaseASTNode, index: Int): TableKey {
    markLocation()
    val result = TableKey()
    result.parent = parent
    val pos = peekMarkedPosition()
    result.key = ConstantNode.precomputed(ConstantNode.TYPE.INTERGER, index, index).apply {
        range = Range(pos, pos)
        this.parent = result
    }
    result.value = parseExpressionOrMissing(result)
    return result
}

// '[' exp ']' '=' exp
private fun LuaParser.parseTableKey(parent: BaseASTNode): TableKey {
    val result = TableKey()
    result.parent = parent
    expectToken(LuaTokenTypes.LBRACK) { "'[' expected near ${lexerText(true)}" }
    markLocation()
    skipCommentTokens()
    result.key = parseExpressionOrMissing(result)

    val hasRightBracket = recoverTokenPastComments(LuaTokenTypes.RBRACK) { rbrackExpectedNearToken() }
    var hasAssign = true
    if (!hasRightBracket && errorRecovery && peekPastComments() == LuaTokenTypes.ASSIGN) {
        skipCommentTokens()
        advance()
    } else {
        hasAssign = recoverTokenPastComments(LuaTokenTypes.ASSIGN) { assignExpectedNearToken() }
    }
    result.bad = !hasRightBracket || !hasAssign

    skipCommentTokens()
    result.value = parseExpressionOrMissing(result)

    return result
}

// Name '=' exp
private fun LuaParser.parseTableStringKey(parent: BaseASTNode): TableKeyString {
    val result = TableKeyString()
    result.parent = parent

    val name = parseName(result, allowContextualAndroLuaKeyword = true)
    markLocation()
    result.key = name

    val hasAssign = recoverTokenPastComments(LuaTokenTypes.ASSIGN) { assignExpectedNearToken() }
    result.bad = !hasAssign

    skipCommentTokens()
    result.value = parseExpressionOrMissing(result)
    return result
}

//endregion

//region Primary, Prefix, Call, Index & Member Expressions

// primaryexp ::= NAME | '(' expr ')'
private fun LuaParser.parsePrimaryExp(parent: BaseASTNode): ExpressionNode {
    skipCommentTokens()
    return when (peek()) {
        LuaTokenTypes.NAME -> {
            val name = parseName(parent)
            if (!isAndroLua() && name.name == "lambda" && isAndroLuaLambdaShapeAhead()) {
                if (errorRecovery) {
                    warning(LuaParser.LAMBDA_EXPRESSION_ONLY_ANDROLUA)
                    name.bad = true
                } else {
                    error(LuaParser.LAMBDA_EXPRESSION_ONLY_ANDROLUA)
                }
            }
            name
        }

        LuaTokenTypes.LPAREN -> {
            advance()
            markLocation()
            skipCommentTokens()
            exprParenDepth++
            val exp = try { parseExp(parent) } finally { exprParenDepth-- }
            recoverTokenPastComments(LuaTokenTypes.RPAREN) { rparenExpectedNearToken() }
            finishNode(exp).also { if (!errorRecovery) parenthesizedExpressions += it }
        }

        else -> {
            if (errorRecovery) {
                val near = peek { lexerText() }
                warning("<expression> expected near $near")
                missingExpression(parent)
            } else {
                error(expressionExpectedNearNextToken())
            }
        }
    }
}

// prefixExp ::= primaryexp { '.' fieldset | '[' exp ']' | ':' NAME funcargs | funcargs }
internal fun LuaParser.parsePrefixExp(
    parent: BaseASTNode,
    recoverStatementStartAfterLineBreak: Boolean = false
): ExpressionNode {
    var result = parsePrimaryExp(parent)
    var stopAfterRecovery = false

    while (true) {
        val spanStart = result.range.start
        val nextSuffix = peekPastComments()
        result = when (nextSuffix) {
            LuaTokenTypes.DOT -> {
                skipCommentTokens()
                parseFieldSet(parent, result, recoverStatementStartAfterLineBreak).also {
                    if (errorRecovery && it.bad) {
                        stopAfterRecovery = true
                    }
                }
            }

            LuaTokenTypes.LBRACK -> {
                skipCommentTokens()
                parseIndexExpression(parent, result)
            }

            LuaTokenTypes.LPAREN, LuaTokenTypes.LCURLY, LuaTokenTypes.STRING, LuaTokenTypes.LONG_STRING -> {
                skipCommentTokens()
                parseCallExpression(parent, result)
            }

            LuaTokenTypes.COLON -> {
                skipCommentTokens()
                val fieldSet = parseFieldSet(parent, result, recoverStatementStartAfterLineBreak)

                if (errorRecovery && fieldSet.bad) {
                    stopAfterRecovery = true
                    fieldSet
                } else {
                    if (startsFuncargs(peekPastComments())) {
                        skipCommentTokens()
                        finishNodeSpanning(fieldSet, spanStart)
                        parseCallExpression(parent, fieldSet)
                    } else {
                        if (!errorRecovery && !isAndroLua()) {
                            error("function arguments expected after ':'")
                        }
                        fieldSet
                    }
                }
            }

            else -> break
        }
        finishNodeSpanning(result, spanStart)
        if (stopAfterRecovery) {
            break
        }
    }

    return result
}

// funcargs -> '(' [ explist ] ')' | tableconstructor | string
internal fun LuaParser.parseCallExpression(parent: BaseASTNode, base: ExpressionNode): CallExpression {
    val result = linkedCallExpression(parent, base, ::CallExpression)
    when (peek()) {
        LuaTokenTypes.STRING, LuaTokenTypes.LONG_STRING -> {
            result.base = finishNodeSpanning(parseStringCallExpression(result, base), base.range.start)
            if (tableConstructorDepth == 0 && callParenDepth == 0 && consumeToken(LuaTokenTypes.COMMA)) {
                parseCallArgumentListInto(result, result.arguments, isParenthesized = false)
            }
            return result
        }
        LuaTokenTypes.LCURLY -> {
            result.base = finishNodeSpanning(parseTableCallExpression(result, base), base.range.start)
            if (tableConstructorDepth == 0 && callParenDepth == 0 && consumeToken(LuaTokenTypes.COMMA)) {
                parseCallArgumentListInto(result, result.arguments, isParenthesized = false)
            }
            return result
        }
        else -> Unit
    }

    if (!consumeToken(LuaTokenTypes.LPAREN)) {
        result.bad = true
        return result
    }

    val hasLineBreakBeforeNext = errorRecovery && hasLineBreakBeforeNextSignificantToken()
    skipCommentTokens()
    val nextAfterLeftParen = peek()

    if (nextAfterLeftParen == LuaTokenTypes.RPAREN) {
        advance()
        return result
    }

    if (errorRecovery &&
        hasLineBreakBeforeNext &&
        isStatementStart(nextAfterLeftParen) &&
        !hasClosingParenAhead()
    ) {
        result.bad = true
        val nearText = peek { lexer.text() }
        warning("')' expected near $nearText")
        return result
    }

    if (isExpressionStart(nextAfterLeftParen)) {
        if (errorRecovery &&
            (parent is AssignmentStatement || parent is LocalStatement) &&
            nextAfterLeftParen == LuaTokenTypes.NAME &&
            shouldLeaveBareNameAsSiblingInsteadOfCallArg()
        ) {
            result.arguments.add(missingExpression(result))
            result.bad = true
        } else {
            callParenDepth++
            try {
                parseCallArgumentListInto(result, result.arguments, isParenthesized = true)
            } finally {
                callParenDepth--
            }
        }
    }

    if (!recoverTokenPastComments(LuaTokenTypes.RPAREN) { rparenExpectedNearToken() }) {
        result.bad = true
    }

    return result
}

private inline fun <T : CallExpression> linkedCallExpression(
    parentNode: BaseASTNode,
    callBase: ExpressionNode,
    create: () -> T,
    body: T.() -> Unit = {}
): T = create().apply {
    this.parent = parentNode
    this.base = callBase
    callBase.parent = this
    body()
}

private fun LuaParser.parseTableCallExpression(parent: BaseASTNode, base: ExpressionNode): TableCallExpression =
    linkedCallExpression(parent, base, ::TableCallExpression) {
        peek { markLocation() }
        arguments.add(finishNode(parseTableConstructorExpression(this)))
    }

private fun LuaParser.parseStringCallExpression(parent: BaseASTNode, base: ExpressionNode): StringCallExpression =
    linkedCallExpression(parent, base, ::StringCallExpression) {
        peek { markLocation() }
        advance()
        val text = lexerTextString()
        arguments.add(
            finishNode(ConstantNode.precomputed(ConstantNode.TYPE.STRING, text, text)).also { it.parent = this }
        )
    }

// '[' exp ']'
private fun LuaParser.parseIndexExpression(parent: BaseASTNode, base: ExpressionNode): IndexExpression {
    advance()
    val result = IndexExpression()
    result.parent = parent
    result.base = base
    base.parent = result
    skipCommentTokens()
    result.index = if (errorRecovery && peekToken(LuaTokenTypes.RBRACK)) {
        result.bad = true
        missingExpression(result)
    } else {
        parseExpressionOrMissing(result)
    }

    recoverTokenPastComments(LuaTokenTypes.RBRACK) { rbrackExpectedNearToken() }

    return result
}

// ['.' | ':'] NAME
internal fun LuaParser.parseFieldSet(
    parent: BaseASTNode,
    base: ExpressionNode,
    recoverStatementStartAfterLineBreak: Boolean = false
): MemberExpression {
    val result = MemberExpression()
    advance()
    result.indexer = when (currentToken) {
        LuaTokenTypes.DOT -> "."
        LuaTokenTypes.COLON -> ":"
        else -> lexerTextString()
    }
    val indexerRange = if (errorRecovery) currentRecoveryRange() else Range.EMPTY

    result.base = base
    base.parent = result

    // Fast path: in strict mode or on same-line non-comment member access (~99.9% of `a.b` / `a:b()`),
    // skip the expensive scanAhead probe completely.
    val firstTokenIsName: Boolean
    val recoverAcrossLineBreak: Boolean
    if (!errorRecovery) {
        firstTokenIsName = isContextualMemberOrKeyNameToken(peekPastComments())
        recoverAcrossLineBreak = false
    } else if (!hasLineBreakBeforeNextSignificantToken()) {
        val next = peek()
        if (!isCommentToken(next)) {
            firstTokenIsName = isContextualMemberOrKeyNameToken(next)
            recoverAcrossLineBreak = false
        } else {
            val allowCallStatementRecovery = recoverStatementStartAfterLineBreak &&
                base !is CallExpression &&
                base !is ConstantNode
            val probeBits = probeMemberAccessAfterIndexer(allowCallStatementRecovery)
            firstTokenIsName = (probeBits and PROBE_FIRST_IS_NAME) != 0
            recoverAcrossLineBreak = (probeBits and PROBE_RECOVER_ACROSS_LINE_BREAK) != 0
        }
    } else {
        val allowCallStatementRecovery = recoverStatementStartAfterLineBreak &&
            base !is CallExpression &&
            base !is ConstantNode
        val probeBits = probeMemberAccessAfterIndexer(allowCallStatementRecovery)
        firstTokenIsName = (probeBits and PROBE_FIRST_IS_NAME) != 0
        recoverAcrossLineBreak = (probeBits and PROBE_RECOVER_ACROSS_LINE_BREAK) != 0
    }

    result.identifier = if (!firstTokenIsName || recoverAcrossLineBreak) {
        if (!errorRecovery) {
            skipCommentTokens()
            error(nameExpectedNearNextToken())
        }
        warning("<name> expected near ${result.indexer}", indexerRange)
        result.bad = true
        Identifier("").also { it.parent = result }
    } else {
        skipCommentTokens()
        advance()
        val name = lexerTextString()
        val invalidNonAscii = !extendedIdentifiers && hasNonAscii(name)
        val invalidDollar = name.isNotEmpty() && name[0] == '$'
        if (invalidNonAscii) {
            if (!errorRecovery) {
                error("non-ASCII identifier requires extendedIdentifiers")
            }
            warning("non-ASCII identifier requires extendedIdentifiers")
            result.bad = true
            Identifier("").also { it.parent = result }
        } else if (invalidDollar) {
            if (!errorRecovery) {
                error("'$' is not allowed in name $name")
            }
            warning("'$' is not allowed in name $name")
            result.bad = true
            Identifier("").also { it.parent = result }
        } else {
            markLocation()
            val identifier = Identifier(name)
            identifier.parent = result
            finishNode(identifier)
        }
    }
    result.parent = parent
    return result
}

//endregion

//region Expression Lists

private inline fun LuaParser.parseCommaSeparatedExpListInto(
    parent: BaseASTNode,
    target: MutableList<ExpressionNode>,
    recoverFirstStatementLineBreak: Boolean,
    addMissingPlaceholder: Boolean,
    shouldStopAfterComma: (hasLineBreakBefore: Boolean, token: LuaTokenTypes) -> Boolean
) {
    target.add(
        parseExpressionOrMissing(
            parent,
            recoverStatementStartAfterLineBreak = recoverFirstStatementLineBreak
        )
    )

    while (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
        if (!errorRecovery) {
            skipCommentTokens()
            target.add(parseExpressionOrMissing(parent, recoverStatementStartAfterLineBreak = false))
            continue
        }
        val hasLineBreakBeforeNextExpression = hasLineBreakBeforeNextSignificantToken()
        skipCommentTokens()
        val nextExpressionToken = peek()
        if (shouldStopAfterComma(hasLineBreakBeforeNextExpression, nextExpressionToken)) {
            if (addMissingPlaceholder) {
                target.add(missingExpression(parent))
            }
            break
        }
        target.add(parseExpressionOrMissing(parent, recoverStatementStartAfterLineBreak = false))
    }
}

internal fun LuaParser.parseExpListInto(
    parent: BaseASTNode,
    target: MutableList<ExpressionNode>,
    recoverFirstStatementLineBreak: Boolean = LuaParser.RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_DEFAULT
) {
    parseCommaSeparatedExpListInto(
        parent,
        target,
        recoverFirstStatementLineBreak,
        addMissingPlaceholder = true
    ) { hasLineBreak, token ->
        hasLineBreak && isStatementKeywordStart(token)
    }
}

internal fun LuaParser.parseExpList(
    parent: BaseASTNode,
    recoverFirstStatementLineBreak: Boolean = LuaParser.RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_DEFAULT
): List<ExpressionNode> {
    val result = mutableListOf<ExpressionNode>()
    parseExpListInto(parent, result, recoverFirstStatementLineBreak)
    return result
}

private fun LuaParser.parseCallArgumentListInto(
    parent: BaseASTNode,
    target: MutableList<ExpressionNode>,
    isParenthesized: Boolean = true
) {
    parseCommaSeparatedExpListInto(
        parent,
        target,
        recoverFirstStatementLineBreak = !isParenthesized,
        addMissingPlaceholder = false
    ) { hasLineBreak, token ->
        isExpressionTerminator(token) ||
            (hasLineBreak &&
                (!isParenthesized || !hasClosingParenAhead()) &&
                shouldRecoverStatementStartAsMissingExpression(token))
    }
}

//endregion
