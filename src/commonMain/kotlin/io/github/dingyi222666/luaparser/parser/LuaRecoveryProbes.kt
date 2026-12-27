package io.github.dingyi222666.luaparser.parser

import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.util.equalsMore

/**
 * Lookahead `scanAhead` heuristics and recovery boundary predicates for [LuaParser].
 */

internal const val PROBE_FIRST_IS_NAME = 1
internal const val PROBE_RECOVER_ACROSS_LINE_BREAK = 2

//region Token Boundary Predicates

internal fun LuaParser.isBlockTerminator(tokenTypes: LuaTokenTypes): Boolean {
    return when (tokenTypes) {
        LuaTokenTypes.EOF,
        LuaTokenTypes.END,
        LuaTokenTypes.UNTIL,
        LuaTokenTypes.ELSE,
        LuaTokenTypes.ELSEIF -> true

        LuaTokenTypes.CASE,
        LuaTokenTypes.DEFAULT -> isAndroLua()

        else -> false
    }
}

internal fun LuaParser.isExpressionTerminator(tokenTypes: LuaTokenTypes): Boolean {
    return when (tokenTypes) {
        LuaTokenTypes.EOF,
        LuaTokenTypes.END,
        LuaTokenTypes.UNTIL,
        LuaTokenTypes.ELSE,
        LuaTokenTypes.ELSEIF,
        LuaTokenTypes.THEN,
        LuaTokenTypes.DO,
        LuaTokenTypes.RPAREN,
        LuaTokenTypes.RBRACK,
        LuaTokenTypes.RCURLY,
        LuaTokenTypes.COMMA,
        LuaTokenTypes.ASSIGN,
        LuaTokenTypes.SEMI -> true

        LuaTokenTypes.CASE,
        LuaTokenTypes.DEFAULT -> isAndroLua()

        else -> false
    }
}

/** Statement-start tokens that cannot begin an expression after explist comma. */
internal fun isKeywordStatementStart(tokenTypes: LuaTokenTypes): Boolean {
    return when (tokenTypes) {
        LuaTokenTypes.LOCAL,
        LuaTokenTypes.WHILE,
        LuaTokenTypes.REPEAT,
        LuaTokenTypes.BREAK,
        LuaTokenTypes.FOR,
        LuaTokenTypes.FUNCTION,
        LuaTokenTypes.CONTINUE,
        LuaTokenTypes.WHEN,
        LuaTokenTypes.IF,
        LuaTokenTypes.SWITCH,
        LuaTokenTypes.GOTO,
        LuaTokenTypes.DOUBLE_COLON,
        LuaTokenTypes.DO,
        LuaTokenTypes.RETURN -> true

        else -> false
    }
}

/**
 * Keyword/control statement starts plus NAME and LPAREN — the latter two cover
 * parenthesized call statements: `(f)()`, `(function() end)()`, and compact
 * Android-Lua bodies like `function(a)(root[v] or _G[v])(a) end`.
 */
internal fun isStatementStart(tokenTypes: LuaTokenTypes): Boolean {
    return isKeywordStatementStart(tokenTypes) ||
        tokenTypes == LuaTokenTypes.NAME ||
        tokenTypes == LuaTokenTypes.LPAREN
}

internal fun isExpressionStart(tokenTypes: LuaTokenTypes): Boolean {
    return when (tokenTypes) {
        LuaTokenTypes.NAME,
        LuaTokenTypes.LPAREN,
        LuaTokenTypes.NIL,
        LuaTokenTypes.FALSE,
        LuaTokenTypes.TRUE,
        LuaTokenTypes.NUMBER,
        LuaTokenTypes.STRING,
        LuaTokenTypes.LONG_STRING,
        LuaTokenTypes.ELLIPSIS,
        LuaTokenTypes.FUNCTION,
        LuaTokenTypes.LCURLY,
        LuaTokenTypes.MINUS,
        LuaTokenTypes.BAD_CHARACTER,
        LuaTokenTypes.GETN,
        LuaTokenTypes.BIT_TILDE,
        LuaTokenTypes.NOT,
        LuaTokenTypes.LAMBDA,
        LuaTokenTypes.LBRACK -> true

        else -> false
    }
}

/**
 * Statement-start keyword check that excludes anonymous function expressions
 * (`function(...) ... end`), which can never start a statement in Lua.
 */
internal fun LuaParser.isStatementKeywordStart(token: LuaTokenTypes): Boolean {
    if (token == LuaTokenTypes.FUNCTION && peekNPastComments(2) == LuaTokenTypes.LPAREN) {
        return false
    }
    return isKeywordStatementStart(token)
}

internal fun LuaParser.shouldRecoverStatementStartAsMissingExpression(
    token: LuaTokenTypes,
    sameLineOnly: Boolean = false
): Boolean {
    return isStatementKeywordStart(token) ||
        (token == LuaTokenTypes.NAME && isCallShapedNameStatementStart(sameLineOnly))
}

internal fun LuaParser.shouldRecoverTopLevelBlockTerminator(
    parent: BaseASTNode?,
    token: LuaTokenTypes,
    isAtChunkStart: Boolean
): Boolean {
    if (!errorRecovery || parent !is ChunkNode || token == LuaTokenTypes.EOF) {
        return false
    }
    if (recoverIncompleteWorkspaceSnippet) {
        return true
    }
    return !(isAtChunkStart && equalsMore(token, LuaTokenTypes.END, LuaTokenTypes.ELSE, LuaTokenTypes.CASE))
}

internal fun LuaParser.isOutOfScopeTopLevelBlockTerminator(parent: BaseASTNode?, token: LuaTokenTypes): Boolean =
    parent is ChunkNode && token != LuaTokenTypes.EOF && isBlockTerminator(token)

//endregion

//region Bounded Lookahead Probes

/**
 * True when the currently-open `(` call has a matching closing `)` ahead before
 * reaching EOF, an enclosing block/delimiter close, or a non-expression statement
 * keyword at the call's own nesting level. Uses [WrapperLuaLexer.scanAhead] so
 * arbitrarily large multi-line calls never truncate bounded back-history.
 */
internal fun LuaParser.hasClosingParenAhead(): Boolean {
    var parenDepth = 1
    var endDepth = 0
    var repeatDepth = 0
    var expectingLoopDo = 0
    var braceDepth = 0
    var bracketDepth = 0
    var scanned = 0
    var matched = false
    var hitCap = false

    lexer.scanAhead { token ->
        if (ignoreToken(token) || isCommentToken(token)) {
            return@scanAhead true
        }
        if (++scanned > 8192) {
            hitCap = true
            return@scanAhead false
        }
        when (token) {
            LuaTokenTypes.EOF -> false
            LuaTokenTypes.LPAREN -> {
                parenDepth++
                true
            }
            LuaTokenTypes.RPAREN -> {
                parenDepth--
                if (parenDepth == 0) {
                    matched = true
                    false
                } else {
                    true
                }
            }
            LuaTokenTypes.LCURLY -> {
                braceDepth++
                true
            }
            LuaTokenTypes.RCURLY -> {
                if (braceDepth > 0) {
                    braceDepth--
                    true
                } else {
                    false
                }
            }
            LuaTokenTypes.LBRACK -> {
                bracketDepth++
                true
            }
            LuaTokenTypes.RBRACK -> {
                if (bracketDepth > 0) {
                    bracketDepth--
                    true
                } else {
                    false
                }
            }
            LuaTokenTypes.FUNCTION -> {
                endDepth++
                true
            }
            LuaTokenTypes.IF -> {
                if (endDepth == 0 && repeatDepth == 0) {
                    false
                } else {
                    endDepth++
                    true
                }
            }
            LuaTokenTypes.FOR, LuaTokenTypes.WHILE, LuaTokenTypes.SWITCH -> {
                if (endDepth == 0 && repeatDepth == 0) {
                    false
                } else {
                    endDepth++
                    expectingLoopDo++
                    true
                }
            }
            LuaTokenTypes.DO -> {
                if (endDepth == 0 && repeatDepth == 0) {
                    false
                } else if (expectingLoopDo > 0) {
                    expectingLoopDo--
                    true
                } else {
                    endDepth++
                    true
                }
            }
            LuaTokenTypes.REPEAT -> {
                if (endDepth == 0 && repeatDepth == 0) {
                    false
                } else {
                    repeatDepth++
                    true
                }
            }
            LuaTokenTypes.END -> {
                if (endDepth > 0) {
                    endDepth--
                    if (expectingLoopDo > endDepth) expectingLoopDo = endDepth
                    true
                } else {
                    false
                }
            }
            LuaTokenTypes.UNTIL -> {
                if (repeatDepth > 0) {
                    repeatDepth--
                    true
                } else {
                    false
                }
            }
            LuaTokenTypes.CASE, LuaTokenTypes.DEFAULT -> {
                if (endDepth == 0 && repeatDepth == 0) {
                    false
                } else {
                    if (expectingLoopDo > 0) expectingLoopDo--
                    true
                }
            }
            LuaTokenTypes.ELSE, LuaTokenTypes.ELSEIF,
            LuaTokenTypes.LOCAL,
            LuaTokenTypes.RETURN,
            LuaTokenTypes.BREAK,
            LuaTokenTypes.CONTINUE,
            LuaTokenTypes.GOTO,
            LuaTokenTypes.DOUBLE_COLON,
            LuaTokenTypes.WHEN ->
                endDepth > 0 || repeatDepth > 0
            else -> true
        }
    }
    return matched || hitCap
}

/**
 * Non-destructive lookahead starting before a NAME. True when that NAME starts a
 * call-shaped statement (direct call or `.`/`:` member chain ending in a call) and
 * is not immediately continued by a binary operator.
 */
internal fun LuaParser.isCallShapedNameStatementStart(sameLineOnly: Boolean = false): Boolean {
    var state = 0 // 0=head, 1=afterName, 2=expectMember, 3=skipDelim, 4=afterPostfix
    var sawCall = false
    var endsInCall = false
    var openDelim = LuaTokenTypes.LPAREN
    var closeDelim = LuaTokenTypes.RPAREN
    var delimDepth = 0
    var steps = 0
    var result = false

    lexer.scanAhead { tok ->
        if (++steps > 2048) {
            result = sawCall && endsInCall
            return@scanAhead false
        }
        when (state) {
            0 -> when {
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                tok == LuaTokenTypes.NEW_LINE -> !sameLineOnly
                tok == LuaTokenTypes.NAME -> {
                    state = 1
                    true
                }
                else -> false
            }

            1 -> when {
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                tok == LuaTokenTypes.NEW_LINE -> !sameLineOnly
                tok == LuaTokenTypes.DOT || tok == LuaTokenTypes.COLON -> {
                    state = 2
                    true
                }
                tok == LuaTokenTypes.LPAREN -> {
                    sawCall = true
                    endsInCall = true
                    openDelim = LuaTokenTypes.LPAREN
                    closeDelim = LuaTokenTypes.RPAREN
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.LCURLY -> {
                    sawCall = true
                    endsInCall = true
                    openDelim = LuaTokenTypes.LCURLY
                    closeDelim = LuaTokenTypes.RCURLY
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.STRING || tok == LuaTokenTypes.LONG_STRING -> {
                    sawCall = true
                    endsInCall = true
                    state = 4
                    true
                }
                else -> false
            }

            2 -> when {
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                tok == LuaTokenTypes.NEW_LINE -> !sameLineOnly
                isContextualMemberOrKeyNameToken(tok) -> {
                    state = if (sawCall) 4 else 1
                    true
                }
                else -> false
            }

            3 -> when (tok) {
                LuaTokenTypes.EOF -> {
                    result = sawCall && endsInCall
                    false
                }
                openDelim -> {
                    delimDepth++
                    true
                }
                closeDelim -> {
                    delimDepth--
                    if (delimDepth == 0) {
                        state = 4
                    }
                    true
                }
                else -> true
            }

            else -> when {
                tok == LuaTokenTypes.WHITE_SPACE || tok == LuaTokenTypes.NEW_LINE || isCommentToken(tok) -> true
                tok == LuaTokenTypes.DOT || tok == LuaTokenTypes.COLON -> {
                    endsInCall = false
                    state = 2
                    true
                }
                tok == LuaTokenTypes.LBRACK -> {
                    endsInCall = false
                    openDelim = LuaTokenTypes.LBRACK
                    closeDelim = LuaTokenTypes.RBRACK
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.LPAREN -> {
                    endsInCall = true
                    openDelim = LuaTokenTypes.LPAREN
                    closeDelim = LuaTokenTypes.RPAREN
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.LCURLY -> {
                    endsInCall = true
                    openDelim = LuaTokenTypes.LCURLY
                    closeDelim = LuaTokenTypes.RCURLY
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.STRING || tok == LuaTokenTypes.LONG_STRING -> {
                    endsInCall = true
                    true
                }
                else -> {
                    result = when {
                        binaryPrecedence(tok) > 0 -> false
                        !endsInCall -> tok == LuaTokenTypes.ASSIGN ||
                            tok == LuaTokenTypes.COMMA ||
                            compoundAssignmentOperator(tok) != null
                        else -> true
                    }
                    false
                }
            }
        }
    }
    return result
}

/**
 * After `var,` under recovery, detect a bare NAME that cannot continue the
 * assignment varlist (not followed by `=` / `,` / member or index suffix).
 */
internal fun LuaParser.shouldRecoverResidualBareNameAfterAssignmentComma(): Boolean {
    if (!errorRecovery) {
        return false
    }
    if (peek() != LuaTokenTypes.NAME) {
        return false
    }
    val second = peekNPastComments(2)
    if (equalsMore(
            second,
            LuaTokenTypes.ASSIGN,
            LuaTokenTypes.COMMA,
            LuaTokenTypes.DOT,
            LuaTokenTypes.COLON,
            LuaTokenTypes.LBRACK
        )
    ) {
        return false
    }
    if (startsFuncargs(second)) {
        return !isCallPrefixedAssignmentTarget()
    }
    return true
}

private fun LuaParser.isCallPrefixedAssignmentTarget(): Boolean {
    var state = 0 // 0=head NAME, 1=postfix, 2=expectMember, 3=skipDelim
    var endsInVarTarget = false
    var openDelim = LuaTokenTypes.LPAREN
    var closeDelim = LuaTokenTypes.RPAREN
    var delimDepth = 0
    var steps = 0
    var result = false

    lexer.scanAhead { tok ->
        if (++steps > 2048) return@scanAhead false
        when (state) {
            0 -> when {
                ignoreToken(tok) || isCommentToken(tok) -> true
                tok == LuaTokenTypes.NAME -> {
                    state = 1
                    true
                }
                else -> false
            }

            1 -> when {
                ignoreToken(tok) || isCommentToken(tok) -> true
                tok == LuaTokenTypes.DOT || tok == LuaTokenTypes.COLON -> {
                    endsInVarTarget = false
                    state = 2
                    true
                }
                tok == LuaTokenTypes.LBRACK -> {
                    endsInVarTarget = true
                    openDelim = LuaTokenTypes.LBRACK
                    closeDelim = LuaTokenTypes.RBRACK
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.LPAREN -> {
                    endsInVarTarget = false
                    openDelim = LuaTokenTypes.LPAREN
                    closeDelim = LuaTokenTypes.RPAREN
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.LCURLY -> {
                    endsInVarTarget = false
                    openDelim = LuaTokenTypes.LCURLY
                    closeDelim = LuaTokenTypes.RCURLY
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.STRING || tok == LuaTokenTypes.LONG_STRING -> {
                    endsInVarTarget = false
                    true
                }
                else -> {
                    result = endsInVarTarget &&
                        (tok == LuaTokenTypes.COMMA || tok == LuaTokenTypes.ASSIGN)
                    false
                }
            }

            2 -> when {
                ignoreToken(tok) || isCommentToken(tok) -> true
                isContextualMemberOrKeyNameToken(tok) -> {
                    endsInVarTarget = true
                    state = 1
                    true
                }
                else -> false
            }

            else -> when (tok) {
                LuaTokenTypes.EOF -> false
                openDelim -> {
                    delimDepth++
                    true
                }
                closeDelim -> {
                    delimDepth--
                    if (delimDepth == 0) {
                        state = 1
                    }
                    true
                }
                else -> true
            }
        }
    }
    return result
}

/**
 * Contextual ALua+ `defer <statement>` / `defer function() ... end` check.
 */
internal fun LuaParser.isDeferStatementStart(): Boolean {
    if (!isAndroLua()) {
        return false
    }
    var sawHead = false
    var crossedNewLine = false
    var nextToken: LuaTokenTypes? = null
    lexer.scanAhead { tok ->
        if (!sawHead) {
            if (ignoreToken(tok) || isCommentToken(tok)) {
                true
            } else if (tok == LuaTokenTypes.NAME) {
                sawHead = true
                true
            } else {
                false
            }
        } else {
            when {
                tok == LuaTokenTypes.NEW_LINE -> {
                    crossedNewLine = true
                    false
                }
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                else -> {
                    nextToken = tok
                    false
                }
            }
        }
    }
    if (crossedNewLine || nextToken == null) {
        return false
    }
    return when (nextToken) {
        LuaTokenTypes.IF,
        LuaTokenTypes.DO,
        LuaTokenTypes.WHILE,
        LuaTokenTypes.REPEAT,
        LuaTokenTypes.FOR,
        LuaTokenTypes.SWITCH,
        LuaTokenTypes.WHEN,
        LuaTokenTypes.FUNCTION,
        LuaTokenTypes.NAME -> true
        else -> false
    }
}

/**
 * True when tokens after a plain-Lua identifier `lambda` match AndroLua lambdadef tails:
 * `lambda: exp`, `lambda name (:|->|=>) exp`, or `lambda (...) (->|=>) exp`.
 */
internal fun LuaParser.isAndroLuaLambdaShapeAhead(): Boolean {
    return when (peek()) {
        LuaTokenTypes.COLON -> true
        LuaTokenTypes.NAME -> {
            val afterParam = peekN(2)
            afterParam == LuaTokenTypes.COLON ||
                afterParam == LuaTokenTypes.MINUS ||
                afterParam == LuaTokenTypes.ASSIGN
        }
        LuaTokenTypes.LPAREN -> {
            val afterParams = tokenAfterMatchingParen()
            afterParams == LuaTokenTypes.MINUS || afterParams == LuaTokenTypes.ASSIGN
        }
        else -> false
    }
}

/**
 * Significant token immediately after a balanced `(...)` starting at the current peek.
 */
private fun LuaParser.tokenAfterMatchingParen(): LuaTokenTypes {
    if (peek() != LuaTokenTypes.LPAREN) {
        return LuaTokenTypes.EOF
    }
    var depth = 0
    var seen = 0
    var readyForNext = false
    var result = LuaTokenTypes.EOF
    lexer.scanAhead { token ->
        if (ignoreToken(token)) {
            return@scanAhead true
        }
        if (token == LuaTokenTypes.EOF) {
            return@scanAhead false
        }
        if (readyForNext) {
            result = token
            return@scanAhead false
        }
        if (++seen > 65) {
            return@scanAhead false
        }
        when (token) {
            LuaTokenTypes.LPAREN -> depth++
            LuaTokenTypes.RPAREN -> if (--depth == 0) {
                readyForNext = true
            }
            else -> Unit
        }
        true
    }
    return result
}

/**
 * After `(`, under assignment/local RHS recovery (TASK-643), detect a bare NAME followed
 * by a line break and a statement start so the NAME stays unconsumed for the outer block.
 */
internal fun LuaParser.shouldLeaveBareNameAsSiblingInsteadOfCallArg(): Boolean {
    var backSize = 0
    fun nextSignificant(): LuaTokenTypes {
        while (true) {
            val token = lexer.advance()
            backSize++
            if (token == LuaTokenTypes.EOF || !ignoreToken(token)) {
                return token
            }
        }
    }

    val first = nextSignificant()
    if (first != LuaTokenTypes.NAME) {
        lexer.back(backSize)
        return false
    }
    if (!lexer.hasLineBreakBeforeNextSignificantToken()) {
        lexer.back(backSize)
        return false
    }

    val second = nextSignificant()
    val afterNameIsStatementStart = when {
        isKeywordStatementStart(second) -> true
        second == LuaTokenTypes.NAME -> startsFuncargs(nextSignificant())
        else -> false
    }

    lexer.back(backSize)
    return afterNameIsStatementStart
}

/**
 * Recovery lookahead after `.` / `:` when a newline or comment intervenes before the member name.
 * Returns bitmask of [PROBE_FIRST_IS_NAME] and [PROBE_RECOVER_ACROSS_LINE_BREAK].
 */
internal fun LuaParser.probeMemberAccessAfterIndexer(allowCallStatementRecovery: Boolean): Int {
    var firstTokenIsName = false
    var recoverAcrossLineBreak = false
    var sawNewLine = false
    var state = 0 // 0=beforeName, 1=afterNameOrGroup, 2=afterDotOrColon, 3=inDelim, 5=afterComma
    var sawCall = false
    var endsInCall = false
    var sawComma = false
    var openDelim = LuaTokenTypes.LPAREN
    var closeDelim = LuaTokenTypes.RPAREN
    var delimDepth = 0
    var steps = 0

    lexer.scanAhead { tok ->
        if (++steps > 2048) {
            recoverAcrossLineBreak = allowCallStatementRecovery && sawCall && endsInCall && !sawComma
            return@scanAhead false
        }
        when (state) {
            0 -> when {
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                tok == LuaTokenTypes.NEW_LINE -> {
                    sawNewLine = true
                    true
                }
                tok == LuaTokenTypes.NAME || (!sawNewLine && isContextualMemberOrKeyNameToken(tok)) -> {
                    firstTokenIsName = true
                    if (!errorRecovery || !sawNewLine) {
                        false
                    } else {
                        state = 1
                        true
                    }
                }
                else -> {
                    firstTokenIsName = false
                    false
                }
            }

            1 -> when {
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                tok == LuaTokenTypes.NEW_LINE || tok == LuaTokenTypes.EOF -> {
                    recoverAcrossLineBreak = allowCallStatementRecovery && sawCall && endsInCall && !sawComma
                    false
                }
                tok == LuaTokenTypes.ASSIGN -> {
                    recoverAcrossLineBreak = !sawCall || !endsInCall
                    false
                }
                isAndroLua() && compoundAssignmentOperator(tok) != null -> {
                    recoverAcrossLineBreak = !sawComma && (!sawCall || !endsInCall)
                    false
                }
                tok == LuaTokenTypes.COMMA -> {
                    if (!sawCall || !endsInCall) {
                        sawComma = true
                        state = 5
                        true
                    } else {
                        false
                    }
                }
                tok == LuaTokenTypes.DOT || tok == LuaTokenTypes.COLON -> {
                    endsInCall = false
                    state = 2
                    true
                }
                tok == LuaTokenTypes.LBRACK -> {
                    endsInCall = false
                    openDelim = LuaTokenTypes.LBRACK
                    closeDelim = LuaTokenTypes.RBRACK
                    delimDepth = 1
                    state = 3
                    true
                }
                tok == LuaTokenTypes.LPAREN -> {
                    if (sawComma) {
                        false
                    } else {
                        sawCall = true
                        endsInCall = true
                        openDelim = LuaTokenTypes.LPAREN
                        closeDelim = LuaTokenTypes.RPAREN
                        delimDepth = 1
                        state = 3
                        true
                    }
                }
                tok == LuaTokenTypes.LCURLY -> {
                    if (sawComma) {
                        false
                    } else {
                        sawCall = true
                        endsInCall = true
                        openDelim = LuaTokenTypes.LCURLY
                        closeDelim = LuaTokenTypes.RCURLY
                        delimDepth = 1
                        state = 3
                        true
                    }
                }
                tok == LuaTokenTypes.STRING || tok == LuaTokenTypes.LONG_STRING -> {
                    if (sawComma) {
                        false
                    } else {
                        sawCall = true
                        endsInCall = true
                        true
                    }
                }
                else -> {
                    recoverAcrossLineBreak = if (binaryPrecedence(tok) > 0) {
                        false
                    } else {
                        allowCallStatementRecovery &&
                            sawCall &&
                            endsInCall &&
                            !sawComma &&
                            tok != LuaTokenTypes.RPAREN &&
                            tok != LuaTokenTypes.RCURLY &&
                            tok != LuaTokenTypes.RBRACK
                    }
                    false
                }
            }

            2 -> when {
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                isContextualMemberOrKeyNameToken(tok) -> {
                    state = 1
                    true
                }
                else -> false
            }

            3 -> when (tok) {
                LuaTokenTypes.EOF -> {
                    recoverAcrossLineBreak = allowCallStatementRecovery &&
                        sawCall &&
                        endsInCall &&
                        !sawComma &&
                        openDelim != LuaTokenTypes.LBRACK
                    false
                }
                openDelim -> {
                    delimDepth++
                    true
                }
                closeDelim -> {
                    delimDepth--
                    if (delimDepth == 0) {
                        state = 1
                    }
                    true
                }
                else -> true
            }

            else -> when {
                tok == LuaTokenTypes.WHITE_SPACE || isCommentToken(tok) -> true
                tok == LuaTokenTypes.NAME -> {
                    sawCall = false
                    endsInCall = false
                    state = 1
                    true
                }
                else -> false
            }
        }
    }

    var bits = 0
    if (firstTokenIsName) bits = bits or PROBE_FIRST_IS_NAME
    if (recoverAcrossLineBreak) bits = bits or PROBE_RECOVER_ACROSS_LINE_BREAK
    return bits
}

//endregion
