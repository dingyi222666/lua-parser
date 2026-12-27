package io.github.dingyi222666.luaparser.parser

import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.lexer.WrapperLuaLexer
import io.github.dingyi222666.luaparser.parser.ast.node.*
import io.github.dingyi222666.luaparser.util.equalsMore
import io.github.dingyi222666.luaparser.util.requireNotNull
import kotlin.math.max

data class LuaParseResult(
    val chunk: ChunkNode,
    val recoveryDiagnostics: List<LuaParserRecoveryDiagnostic>,
)

data class LuaParserRecoveryDiagnostic(
    val message: String,
    val range: Range,
)

/**
 * Compact short-call syntax keeps the first string/table argument in the specialized
 * call node and any comma continuation on the outer call:
 *
 * `target "first", second` -> `CallExpression(StringCallExpression(target, "first"), second)`.
 *
 * Use these helpers when consumers need the semantic callee or full argument list.
 */
fun CallExpression.isCompactShortCall(): Boolean {
    return base is StringCallExpression || base is TableCallExpression
}

fun CallExpression.compactCallBase(): ExpressionNode {
    return when (val compactBase = base) {
        // String/table compact calls both wrap the real callee in a nested call node.
        is StringCallExpression, is TableCallExpression -> compactBase.base
        else -> compactBase
    }
}

fun CallExpression.compactCallArguments(): List<ExpressionNode> {
    return when (val compactBase = base) {
        is StringCallExpression, is TableCallExpression -> compactBase.arguments + arguments
        else -> arguments
    }
}

/**
 * Core Lua / AndroLua+ recursive-descent parser driver, token/location primitives,
 * and block/statement parsing.
 *
 * Expression parsing lives in [LuaExpressionParser.kt] and recovery lookahead probes
 * live in [LuaRecoveryProbes.kt] as internal package-level extensions.
 *
 * @author: dingyi
 * @date: 2023/2/2
 */
class LuaParser(
    internal val luaVersion: LuaVersion = LuaVersion.ANDROLUA_5_3,
    internal val errorRecovery: Boolean = true,
    internal val extendedIdentifiers: Boolean = true,
) {
    internal lateinit var lexer: WrapperLuaLexer
    private var reusableLexer: WrapperLuaLexer? = null

    internal var currentToken = LuaTokenTypes.WHITE_SPACE

    // Primitive location stack replacing ArrayDeque<Position>: markLocation() allocates zero
    // Position objects; Position instances are materialized only when finishing AST nodes.
    private var locLines = IntArray(64)
    private var locColumns = IntArray(64)
    private var locTop = 0

    // 1-slot start Position cache so nested nodes starting at the same token share one Position.
    private var lastStartLine: Int = 1
    private var lastStartColumn: Int = 1
    private var lastStartPosCache: Position = Position.EMPTY

    /**
     * End of the last *consumed* significant token stored as primitives + lazy [Position]
     * cache so repeated advances allocate zero [Position] objects and nested nodes ending
     * on the same token share a single immutable [Position].
     */
    private var lastCommittedEndLine: Int = 1
    private var lastCommittedEndColumn: Int = 1
    private var lastCommittedEndPosCache: Position? = Position.EMPTY

    internal var recoverIncompleteWorkspaceSnippet = false
    private val mutableRecoveryDiagnostics = mutableListOf<LuaParserRecoveryDiagnostic>()
    internal val parenthesizedExpressions = mutableSetOf<ExpressionNode>()
    private var loopDepth = 0
    internal var tableConstructorDepth = 0
    internal var callParenDepth = 0
    internal var exprParenDepth = 0
    internal val varargFunctionStack = mutableListOf<Boolean>()

    val recoveryDiagnostics: List<LuaParserRecoveryDiagnostic>
        get() = mutableRecoveryDiagnostics.toList()

    companion object {
        /**
         * TASK-553 recoverFirstStatementLineBreak call-site policy for explists.
         *
         * Assignment may recover the first RHS as a sibling when the next significant
         * token after `=` is a statement start after a line break (e.g. incomplete
         * `a =\nprint(a)`). Local and return keep first-RHS recovery off so multi-line
         * multi-RHS initializers/values match strict shapes. Later comma terms always
         * share keyword-only recovery (see parseExpList) and are not poisoned by
         * first-RHS assignment recovery (TASK-546 mechanics).
         */
        const val RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_ASSIGNMENT: Boolean = true
        const val RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_LOCAL: Boolean = false
        const val RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_RETURN: Boolean = false
        /** Default for non-assignment/local/return explists (for-in iterators, case, arrays). */
        const val RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_DEFAULT: Boolean = true

        /** Test-pinned lambda-gate message; parsePrimaryExp errors with it, parseSubExp rebuilds it via androLuaOnly. */
        internal const val LAMBDA_EXPRESSION_ONLY_ANDROLUA = "lambda expression is only supported in androlua 5.3"
    }

    private fun createLexer(source: String): LuaLexer = LuaLexer(
        source = source,
        supportAndroLuaKeywords = isAndroLua(),
        maxUnicodeEscapeCodePoint = if (luaVersion == LuaVersion.LUA_5_4) 0x7FFFFFFFL else 0x10FFFFL,
        allowFirstLineHashComment = true
    )

    fun parse(source: String): ChunkNode {
        return parse(createLexer(source))
    }

    fun parseWithDiagnostics(source: String): LuaParseResult {
        val chunk = parse(createLexer(source))
        return LuaParseResult(
            chunk = chunk,
            recoveryDiagnostics = recoveryDiagnostics
        )
    }

    fun parseWorkspaceSnippet(source: String): ChunkNode =
        parseWorkspaceSnippetWithDiagnostics(source).chunk

    /**
     * Lenient parse for workspace/editor buffers, *keeping* the recovery diagnostics.
     */
    fun parseWorkspaceSnippetWithDiagnostics(source: String): LuaParseResult {
        val snippetParser = snippetParser ?: LuaParser(
            luaVersion,
            errorRecovery = true,
            extendedIdentifiers = extendedIdentifiers
        ).also {
            it.recoverIncompleteWorkspaceSnippet = true
            snippetParser = it
        }
        // parse() calls reset(), so one instance is safely reusable across snippets.
        val chunk = snippetParser.parse(source)
        return LuaParseResult(chunk = chunk, recoveryDiagnostics = snippetParser.recoveryDiagnostics)
    }

    /** Lazily created companion instance for [parseWorkspaceSnippetWithDiagnostics]. */
    private var snippetParser: LuaParser? = null

    fun parse(lexer: LuaLexer): ChunkNode {
        reset()
        val wrapper = reusableLexer
        if (wrapper != null) {
            wrapper.reset(lexer, supportAndroLuaKeywords = isAndroLua())
            this.lexer = wrapper
        } else {
            val created = WrapperLuaLexer(lexer, supportAndroLuaKeywords = isAndroLua())
            reusableLexer = created
            this.lexer = created
        }
        val chunk = parseChunk()
        if (!errorRecovery && !isAndroLua()) {
            StrictJumpValidator(disallowEnclosingShadowing = luaVersion == LuaVersion.LUA_5_4).validate(chunk)
        }
        // parseChunk always consumes EOF (strict or recovery drain); close after.
        this.lexer.close()
        return chunk
    }

    private fun reset() {
        currentToken = LuaTokenTypes.WHITE_SPACE
        locTop = 0
        lastCommittedEndLine = 1
        lastCommittedEndColumn = 1
        lastCommittedEndPosCache = Position.EMPTY
        lastStartLine = 1
        lastStartColumn = 1
        lastStartPosCache = Position.EMPTY
        if (mutableRecoveryDiagnostics.isNotEmpty()) mutableRecoveryDiagnostics.clear()
        if (parenthesizedExpressions.isNotEmpty()) parenthesizedExpressions.clear()
        loopDepth = 0
        tableConstructorDepth = 0
        callParenDepth = 0
        exprParenDepth = 0
        if (varargFunctionStack.isNotEmpty()) varargFunctionStack.clear()
    }

    //region Token, Lookahead & Location Primitives

    internal fun peek(): LuaTokenTypes {
        val token = lexer.peekSignificant()
        currentToken = token
        return token
    }

    internal inline fun <T> peek(func: (LuaTokenTypes) -> T): T {
        val token = lexer.peekSignificant()
        currentToken = token
        return func(token)
    }

    internal fun peekToken(tokenTypes: LuaTokenTypes): Boolean = peek() == tokenTypes

    internal fun ignoreToken(advanceToken: LuaTokenTypes): Boolean =
        advanceToken == LuaTokenTypes.WHITE_SPACE || advanceToken == LuaTokenTypes.NEW_LINE

    /**
     * Line/block/doc comments are statement-level AST nodes when they appear where a
     * statement is legal. Inside expressions/tables (and after `return`) they are trivia
     * and must not surface as `<expression>` / `<end>` failures for Android-Lua layout
     * tables and trailing end-of-line notes (TASK-610).
     */
    internal fun isCommentToken(tokenTypes: LuaTokenTypes): Boolean =
        tokenTypes == LuaTokenTypes.SHORT_COMMENT ||
                tokenTypes == LuaTokenTypes.BLOCK_COMMENT ||
                tokenTypes == LuaTokenTypes.DOC_COMMENT

    internal fun skipCommentTokens() {
        while (isCommentToken(peek())) {
            advance()
        }
    }

    /**
     * Peek the first non-whitespace, non-comment token without consuming any comments.
     * Fast path returns immediately when the next token is not a comment (~98% of calls).
     */
    internal fun peekPastComments(): LuaTokenTypes {
        val first = peek()
        if (!isCommentToken(first)) {
            return first
        }
        return peekPastCommentsSlow()
    }

    private fun peekPastCommentsSlow(): LuaTokenTypes {
        var backSize = 0
        while (true) {
            val token = lexer.advance()
            backSize++
            if (token == LuaTokenTypes.EOF) {
                lexer.back(backSize)
                return LuaTokenTypes.EOF
            }
            if (ignoreToken(token) || isCommentToken(token)) {
                continue
            }
            lexer.back(backSize)
            return token
        }
    }

    internal fun consumeTokenPastComments(target: LuaTokenTypes): Boolean {
        val first = peek()
        if (!isCommentToken(first)) {
            if (first != target) return false
            advance()
            return true
        }
        if (peekPastCommentsSlow() != target) {
            return false
        }
        skipCommentTokens()
        advance()
        return true
    }

    internal fun peekNPastComments(size: Int): LuaTokenTypes {
        var result = currentToken
        var currentSize = 0
        var backSize = 0
        while (currentSize < size) {
            result = lexer.advance().requireNotNull()
            backSize++
            if (ignoreToken(result) || isCommentToken(result)) {
                continue
            }
            currentSize++
        }
        lexer.back(backSize)
        return result
    }

    internal inline fun expectTokenPastComments(target: LuaTokenTypes, crossinline messageBuilder: () -> String): Boolean {
        skipCommentTokens()
        return expectToken(target, messageBuilder)
    }

    internal inline fun recoverTokenPastComments(target: LuaTokenTypes, crossinline messageBuilder: () -> String): Boolean {
        skipCommentTokens()
        return recoverToken(target, messageBuilder)
    }

    internal fun advance(): LuaTokenTypes {
        val token = lexer.advanceSignificant()
        currentToken = token
        when (token) {
            LuaTokenTypes.LONG_STRING, LuaTokenTypes.STRING -> {
                val packed = lexer.computeMultilineEndPacked()
                lastCommittedEndLine = (packed ushr 32).toInt()
                lastCommittedEndColumn = packed.toInt()
            }
            LuaTokenTypes.SHORT_COMMENT, LuaTokenTypes.BLOCK_COMMENT, LuaTokenTypes.DOC_COMMENT -> {
                val packed = lexer.computeTrimmedMultilineEndPacked()
                lastCommittedEndLine = (packed ushr 32).toInt()
                lastCommittedEndColumn = packed.toInt()
            }
            else -> {
                lastCommittedEndLine = lexer.endLine()
                lastCommittedEndColumn = lexer.endColumn()
            }
        }
        lastCommittedEndPosCache = null
        return token
    }

    internal fun lexerText(nextToken: Boolean = false): CharSequence {
        if (nextToken) {
            advance()
        }
        return lexer.text()
    }

    internal fun lexerTextString(nextToken: Boolean = false): String {
        if (nextToken) {
            advance()
        }
        return lexer.textString()
    }

    internal fun peekN(size: Int): LuaTokenTypes {
        var result = currentToken
        var currentSize = 0
        var backSize = 0
        while (currentSize < size) {
            result = lexer.advance().requireNotNull()
            backSize++
            if (ignoreToken(result)) {
                continue
            }
            currentSize++
        }

        lexer.back(backSize)
        return result
    }

    internal fun consumeToken(target: LuaTokenTypes): Boolean {
        if (peek() != target) return false
        advance()
        return true
    }

    internal inline fun expectToken(target: LuaTokenTypes, crossinline messageBuilder: () -> String): Boolean {
        advance()
        if (currentToken != target) {
            error(messageBuilder())
        }
        return true
    }

    internal inline fun recoverToken(target: LuaTokenTypes, crossinline messageBuilder: () -> String): Boolean {
        if (consumeToken(target)) {
            return true
        }
        val message = messageBuilder()
        if (!errorRecovery) {
            error(message)
        }
        warning(message)
        return false
    }

    internal fun hasLineBreakBeforeNextSignificantToken(): Boolean = lexer.hasLineBreakBeforeNextSignificantToken()

    private fun growLocations() {
        val newCap = locLines.size shl 1
        locLines = locLines.copyOf(newCap)
        locColumns = locColumns.copyOf(newCap)
    }

    internal fun markLocation() {
        val top = locTop
        if (top == locLines.size) {
            growLocations()
        }
        locLines[top] = lexer.startLine()
        locColumns[top] = lexer.startColumn()
        locTop = top + 1
    }

    private fun startPositionFor(line: Int, col: Int): Position {
        if (line == lastStartLine && col == lastStartColumn) {
            return lastStartPosCache
        }
        val pos = Position(line, col)
        lastStartLine = line
        lastStartColumn = col
        lastStartPosCache = pos
        return pos
    }

    internal fun peekMarkedPosition(): Position {
        val top = locTop - 1
        return startPositionFor(locLines[top], locColumns[top])
    }

    private fun committedEndPosition(): Position {
        return lastCommittedEndPosCache ?: Position(lastCommittedEndLine, lastCommittedEndColumn).also {
            lastCommittedEndPosCache = it
        }
    }

    /**
     * Shared statement prolog for the [parseBlockNode] keyword dispatch: after a
     * keyword arm matched, the keyword is still the current token, so mark its
     * start before delegating.
     */
    private inline fun parseMarkedStatement(create: () -> StatementNode): StatementNode {
        markLocation()
        return create()
    }

    internal fun <T : BaseASTNode> finishNode(node: T): T {
        val top = --locTop
        val startLine = locLines[top]
        val startCol = locColumns[top]
        val end = committedEndPosition()
        val start = if (startLine == end.line && startCol == end.column) end else startPositionFor(startLine, startCol)
        node.range = Range(start, end)
        return node
    }

    /**
     * Finish a composite node whose source span begins at a child (left/base)
     * rather than at the operator / suffix token that triggered the node.
     * Does not touch the locations stack.
     */
    internal fun <T : BaseASTNode> finishNodeSpanning(node: T, start: Position): T {
        node.range = Range(start, committedEndPosition())
        return node
    }

    //endregion

    //region Diagnostics, Version Gates & Shared Text Helpers

    internal fun missingDoExpectedNearToken() = "The <do> expected near ${lexerText()}"
    internal fun unexpectedNearStatement() = "unexpected ${lexerText()} near '<statement>'"
    internal fun missingThenExpectedNearToken() = "The <then> expected near ${lexerText()}"
    internal fun nameExpectedNearToken() = "<name> expected near ${lexerText()}"
    internal fun rbrackExpectedNearToken() = "']' expected near ${lexerText()}"
    internal fun rparenExpectedNearToken() = "')' expected near ${lexerText()}"
    internal fun unexpectedNearEof() = "unexpected ${lexerText()} near '<eof>"
    internal fun unexpectedNearNextTokenEof() = "unexpected ${lexerText(true)} near '<eof>"
    internal fun nameExpectedNearNextToken() = "<name> expected near ${lexerText(true)}"
    internal fun expressionExpectedNearNextToken() = "<expression> expected near ${lexerText(true)}"
    internal fun assignExpectedNearQuotedToken() = "'=' expected near '${lexerText()}'"
    internal fun assignExpectedNearToken() = "'=' expected near ${lexerText()}"
    internal fun colonExpectedNearToken() = "':' expected near ${lexerText()}"

    internal fun malformedTokenNear(text: CharSequence): String = "malformed token near $text"

    internal fun error(message: String): Nothing = kotlin.error("(${lexer.line()},${lexer.column()}): " + message)

    internal fun warning(message: String) = warning(message, currentRecoveryRange())

    internal fun warning(message: String, range: Range) {
        if (errorRecovery) {
            mutableRecoveryDiagnostics += LuaParserRecoveryDiagnostic(
                message = message,
                range = range
            )
        } else error(message)
    }

    internal fun currentRecoveryRange(): Range {
        val start = Position(lexer.line(), max(lexer.column(), 1))
        val tokenLength = max(lexer.length(), 1)
        return Range(
            start = start,
            end = Position(start.line, max(start.column + tokenLength, start.column + 1))
        )
    }

    internal fun recoveryRangeAfterCurrentToken(): Range {
        val start = Position(lexer.line(), max(lexer.column() + lexer.length(), 1))
        return Range(start, Position(start.line, start.column + 1))
    }

    internal inline fun assertVersion(
        version: LuaVersion,
        useNextTokenRange: Boolean = false,
        crossinline messageBuilder: () -> String
    ) {
        if (luaVersion != version) {
            if (errorRecovery) {
                val range = if (useNextTokenRange) peek { currentRecoveryRange() } else currentRecoveryRange()
                warning(messageBuilder(), range)
            } else {
                error(messageBuilder())
            }
        }
    }

    /**
     * AndroLua-only construct gate shared by the statement/expression dispatch arms:
     * hard-errors outside AndroLua 5.3 in strict mode with the historical per-construct
     * message (`$what is only supported in androlua 5.3`), or records a recovery diagnostic
     * and marks the parsed node `bad = true` when [errorRecovery] is enabled.
     */
    internal inline fun <T : BaseASTNode> androLuaOnly(
        what: String,
        useNextTokenRange: Boolean = false,
        create: () -> T
    ): T {
        val unsupported = !isAndroLua()
        assertVersion(LuaVersion.ANDROLUA_5_3, useNextTokenRange) { "$what is only supported in androlua 5.3" }
        return create().also { if (unsupported) it.bad = true }
    }

    internal fun isAndroLua(): Boolean = luaVersion == LuaVersion.ANDROLUA_5_3

    /**
     * In `ANDROLUA_5_3`, ALua+ extension keywords (`lambda`, `default`, `when`, `case`,
     * `switch`, `continue`) are accepted as contextual identifiers in unambiguous
     * member-name (`.name`, `:name`) and table-literal key (`{ name = value }`) positions.
     */
    internal fun isContextualMemberOrKeyNameToken(token: LuaTokenTypes): Boolean =
        token == LuaTokenTypes.NAME || (isAndroLua() && LuaLexer.isAndroLuaKeyword(token))

    internal fun hasNonAscii(text: String): Boolean {
        for (i in 0 until text.length) {
            if (text[i].code >= 128) return true
        }
        return false
    }

    internal fun malformedTokenHead(text: CharSequence): CharSequence {
        var lineBreakIndex = -1
        for (i in 0 until text.length) {
            val c = text[i]
            if (c == '\r' || c == '\n') {
                lineBreakIndex = i
                break
            }
        }
        if (lineBreakIndex <= 0) {
            return text
        }
        lexer.pushback(text.length - lineBreakIndex)
        return text.subSequence(0, lineBreakIndex)
    }

    /**
     * Recovery placeholder for an absent name: `<name> expected` diagnostic plus a
     * bad empty [Identifier]. Shared by parseNameOrMissing and the goto-target
     * line-break recovery (identical historical message shape).
     */
    internal fun missingName(parent: BaseASTNode): Identifier {
        warning(nameExpectedNearToken())
        return Identifier("").also { it.parent = parent; it.bad = true }
    }

    internal fun parseNameOrMissing(parent: BaseASTNode, supportDollarSymbol: Boolean = false): Identifier {
        return if (peekToken(LuaTokenTypes.NAME)) {
            parseName(parent, supportDollarSymbol)
        } else if (errorRecovery) {
            missingName(parent)
        } else {
            error(nameExpectedNearNextToken())
        }
    }

    //endregion

    //region Chunk, Block & Statement Parsing

    // chunk ::= block
    private fun parseChunk(): ChunkNode {
        markLocation()
        var chunkNode = ChunkNode()
        chunkNode.body = parseBlockNode(chunkNode)
        chunkNode = finishNode(chunkNode)
        // Strict: hard-error on residual tokens. Recovery: record diagnostics and drain
        // so incomplete blocks never throw from parseWithDiagnostics / parseRecovering paths.
        if (!consumeToken(LuaTokenTypes.EOF)) {
            if (!errorRecovery) {
                // Keep historical message shape (closing quote omitted after <eof>).
                error(unexpectedNearEof())
            }
            while (peek() != LuaTokenTypes.EOF) {
                warning(unexpectedNearEof())
                advance()
            }
            consumeToken(LuaTokenTypes.EOF)
        }
        return chunkNode
    }

    // block ::= {stat} [retstat]
    private fun parseBlockNode(parent: BaseASTNode? = null): BlockNode {
        markLocation()
        val blockNode = BlockNode()

        while (true) {
            val nextToken = peek()
            if (isBlockTerminator(nextToken)) {
                val isAtChunkStart = blockNode.statements.isEmpty() && blockNode.returnStatement == null
                if (shouldRecoverTopLevelBlockTerminator(parent, nextToken, isAtChunkStart)) {
                    advance()
                    warning(unexpectedNearStatement())
                    continue
                }
                // TASK-645: unmatched leading chunk-scope block terminators (end/else/case)
                // remain out-of-scope recovery boundaries for normal parse/parseWithDiagnostics.
                if (isOutOfScopeTopLevelBlockTerminator(parent, nextToken)) {
                    error(unexpectedNearNextTokenEof())
                }
                break
            }

            // Dispatch directly on the already-peeked `nextToken` so statement parsing does
            // not execute failed advance()/pushback() round-trips per statement.
            val stat: StatementNode = when (nextToken) {
                LuaTokenTypes.LOCAL -> {
                    advance()
                    // Mark at `local` so both `local x = ...` and `local function f()`
                    // span from the keyword (AstShape / LSP ranges).
                    markLocation()
                    if (consumeTokenPastComments(LuaTokenTypes.FUNCTION)) parseLocalFunctionDeclaration(blockNode)
                    else parseLocalVarList(blockNode)
                }

                LuaTokenTypes.WHILE -> {
                    advance()
                    parseMarkedStatement { parseWhileStatement(blockNode) }
                }

                LuaTokenTypes.REPEAT -> {
                    advance()
                    parseMarkedStatement { parseRepeatStatement(blockNode) }
                }

                LuaTokenTypes.BREAK -> {
                    advance()
                    if (!errorRecovery && !isAndroLua() && loopDepth == 0) {
                        error("break is only valid inside a loop")
                    }
                    markLocation()
                    BreakStatement()
                }

                LuaTokenTypes.FOR -> {
                    advance()
                    parseMarkedStatement { parseForStatement(blockNode) }
                }

                LuaTokenTypes.FUNCTION -> {
                    advance()
                    parseMarkedStatement { parseGlobalFunctionDeclaration(blockNode) }
                }

                LuaTokenTypes.CONTINUE -> {
                    advance()
                    androLuaOnly("continue statement") { markLocation(); ContinueStatement() }
                }

                LuaTokenTypes.SHORT_COMMENT,
                LuaTokenTypes.BLOCK_COMMENT,
                LuaTokenTypes.DOC_COMMENT,
                LuaTokenTypes.SHEBANG_CONTENT -> {
                    advance()
                    markLocation()
                    CommentStatement().apply {
                        comment = lexerTextString()
                        isDocComment = currentToken == LuaTokenTypes.DOC_COMMENT
                    }
                }

                LuaTokenTypes.WHEN ->
                    androLuaOnly("when statement", useNextTokenRange = true) { parseWhenStatement(blockNode) }

                LuaTokenTypes.IF -> parseIfStatement(blockNode)

                LuaTokenTypes.SWITCH ->
                    androLuaOnly("switch statement", useNextTokenRange = true) { parseSwitchStatement(blockNode) }

                LuaTokenTypes.GOTO -> {
                    advance()
                    parseMarkedStatement { parseGotoStatement(blockNode) }
                }

                LuaTokenTypes.DOUBLE_COLON -> {
                    advance()
                    parseMarkedStatement { parseLabelStatement(blockNode) }
                }

                LuaTokenTypes.SEMI -> {
                    advance()
                    continue
                }

                LuaTokenTypes.DO -> {
                    advance()
                    parseMarkedStatement { parseDoStatement(blockNode) }
                }

                LuaTokenTypes.BAD_CHARACTER -> {
                    advance()
                    val text = lexerText()
                    warning(malformedTokenNear(text))
                    malformedTokenHead(text)
                    continue
                }

                // function call, varlist = explist, $(localvarlist), contextual ALua+ defer
                LuaTokenTypes.NAME -> {
                    val name = lexerTextString()
                    if (name.isNotEmpty() && name[0] == '$') {
                        val unsupportedDollar = !isAndroLua()
                        assertVersion(LuaVersion.ANDROLUA_5_3, useNextTokenRange = true) {
                            "local variables with prefix $ are not supported in this version"
                        }
                        peek { markLocation() }
                        parseLocalVarList(blockNode).also { if (unsupportedDollar) it.bad = true }
                    } else if (name == "defer" && isDeferStatementStart()) {
                        parseDeferStatement(blockNode)
                    } else {
                        parseExpStatement(blockNode)
                    }
                }

                // Parenthesized prefix expressions used as call statements
                // (standard Lua + AndroLua loadlayout-style `function(a)(...)(a)end`).
                LuaTokenTypes.LPAREN -> parseExpStatement(blockNode)

                LuaTokenTypes.RETURN -> {
                    advance()
                    parseMarkedStatement { parseReturnStatement(blockNode) }
                }

                // AndroLua `.aly` layout files are bare table constructors loaded as
                // `return <table>`. Accept a top-level `{ ... }` as that return form so
                // external layout rows strict-parse without rewriting sources (TASK-610).
                LuaTokenTypes.LCURLY -> if (parent is ChunkNode) {
                    markLocation()
                    ReturnStatement().apply stmt@{
                        this.parent = blockNode
                        arguments.add(parseExp(this@stmt))
                        consumeTokenPastComments(LuaTokenTypes.SEMI)
                    }
                } else {
                    if (!errorRecovery) {
                        break
                    }
                    advance()
                    warning(unexpectedNearStatement())
                    continue
                }

                else -> {
                    if (!errorRecovery) {
                        break
                    }
                    advance()
                    warning(unexpectedNearStatement())
                    continue
                }
            }

            finishNode(stat)

            stat.parent = blockNode
            if (stat is ReturnStatement) {
                blockNode.returnStatement = stat
            } else {
                blockNode.addStatement(stat)
            }

            if (stat !is ReturnStatement) consumeToken(LuaTokenTypes.SEMI)

            if (stat is ReturnStatement) {
                skipCommentTokens()
                if (!errorRecovery) {
                    break
                }
                val afterReturn = peek()
                if (isBlockTerminator(afterReturn)) {
                    if (shouldRecoverTopLevelBlockTerminator(parent, afterReturn, isAtChunkStart = false)) {
                        continue
                    }
                    if (isOutOfScopeTopLevelBlockTerminator(parent, afterReturn)) {
                        error(unexpectedNearNextTokenEof())
                    }
                    break
                }
            }
        }

        if (parent != null) {
            blockNode.parent = parent
        }

        return finishNode(blockNode)
    }

    /**
     * Shared `<end> expected (to close '<keyword>' at line N)` recovery for block-opening
     * constructs (while/do/for/if/switch/function). Callers capture `lexer.line()` right
     * after consuming the opening token so the diagnostic names the opener's line.
     */
    private fun recoverBlockEnd(constructorName: String, constructorLine: Int): Boolean {
        return recoverToken(LuaTokenTypes.END) {
            "<end> expected (to close '$constructorName' at line $constructorLine) near ${lexerText()}"
        }
    }

    // switch exp do {case explist [then] block} [default block] end
    private fun parseSwitchStatement(parent: BaseASTNode): SwitchStatement {
        expectToken(LuaTokenTypes.SWITCH) { "<switch> expected near ${lexerText(true)}" }
        markLocation()
        val result = SwitchStatement()
        val currentLine = lexer.line()
        result.parent = parent

        skipCommentTokens()
        result.condition = parseExp(result)

        val findDoToken = consumeTokenPastComments(LuaTokenTypes.DO)
        if (!findDoToken) {
            val nextAfterCondition = peekPastComments()
            val optionalDoOk = isAndroLua() && equalsMore(
                nextAfterCondition,
                LuaTokenTypes.CASE,
                LuaTokenTypes.DEFAULT,
                LuaTokenTypes.END
            )
            if (!optionalDoOk || errorRecovery) {
                warning(missingDoExpectedNearToken())
            }
        }

        skipCommentTokens()
        while (peekToken(LuaTokenTypes.CASE)) {
            result.causes.add(finishNode(parseSwitchCaseStatement(result)))
        }

        if (peekToken(LuaTokenTypes.DEFAULT)) {
            result.causes.add(finishNode(parseSwitchDefaultCaseStatement(result)))
        }

        recoverBlockEnd("switch", currentLine)

        return result
    }

    // [default block]
    private fun parseSwitchDefaultCaseStatement(parent: BaseASTNode): DefaultCause {
        expectToken(LuaTokenTypes.DEFAULT) { "<default> expected near ${lexerText(true)}" }
        markLocation()
        val result = DefaultCause()
        result.parent = parent
        result.body = parseBlockNode(result)
        return result
    }

    // case explist [then] block
    private fun parseSwitchCaseStatement(parent: BaseASTNode): CaseCause {
        expectToken(LuaTokenTypes.CASE) { "<case> expected near ${lexerText(true)}" }
        markLocation()
        val result = CaseCause()

        result.parent = parent
        skipCommentTokens()
        parseExpListInto(result, result.conditions)

        result.hasThen = consumeTokenPastComments(LuaTokenTypes.THEN)
        result.body = parseBlockNode(result)

        return result
    }

    // retstat ::= return [explist] [';']
    private fun parseReturnStatement(parent: BaseASTNode): ReturnStatement {
        val result = ReturnStatement()
        result.parent = parent

        skipCommentTokens()
        val next = peek()
        if (isBlockTerminator(next) || next == LuaTokenTypes.SEMI) {
            consumeToken(LuaTokenTypes.SEMI)
            return result
        }

        parseExpListInto(
            result,
            result.arguments,
            recoverFirstStatementLineBreak = RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_RETURN
        )

        consumeTokenPastComments(LuaTokenTypes.SEMI)

        return result
    }

    // when exp (varlist '=' explist | functioncall) [else (varlist '=' explist | functioncall)]
    private fun parseWhenStatement(parent: BaseASTNode): WhenStatement {
        expectToken(LuaTokenTypes.WHEN) { "<when> expected near '${lexerText()}'" }
        markLocation()
        val result = WhenStatement()
        result.parent = parent

        skipCommentTokens()
        result.condition = parseExp(result)

        result.ifCause = parseWhenCause(result)

        if (consumeTokenPastComments(LuaTokenTypes.ELSE)) {
            result.elseCause = parseWhenCause(result)
        }

        return result
    }

    private fun parseWhenCause(parent: BaseASTNode): StatementNode {
        skipCommentTokens()
        val next = peek()
        if (errorRecovery && !equalsMore(next, LuaTokenTypes.NAME, LuaTokenTypes.LPAREN)) {
            val near = peek { lexerText() }
            warning("<expression> expected near $near")
            return badCallStatement(parent, missingExpression(parent))
        }
        return finishNode(parseExpStatement(parent))
    }

    // if exp then block {elseif exp then block} [else block] end
    private fun parseIfStatement(parent: BaseASTNode): IfStatement {
        markLocation()
        val result = IfStatement()
        val currentLine = lexer.line()
        result.parent = parent

        result.causes.add(finishNode(parseIfClause(result, elseif = false)))

        var sawElse = false
        while (true) {
            val clauseToken = peek()
            if (clauseToken != LuaTokenTypes.ELSEIF && clauseToken != LuaTokenTypes.ELSE) {
                break
            }
            if (sawElse) {
                if (!errorRecovery) {
                    break
                }
                absorbDuplicateIfClause(result)
                sawElse = false
                result.bad = true
                continue
            }
            if (clauseToken == LuaTokenTypes.ELSE) {
                result.causes.add(finishNode(parseElseClause(result)))
                sawElse = true
            } else {
                result.causes.add(finishNode(parseIfClause(result, elseif = true)))
            }
        }

        if (!recoverBlockEnd("if", currentLine) || (errorRecovery && result.causes.any { it.bad })) {
            result.bad = true
        }

        return result
    }

    private fun absorbDuplicateIfClause(parent: BaseASTNode) {
        val token = peek()
        warning(unexpectedNearStatement())
        advance()
        if (token == LuaTokenTypes.ELSEIF) {
            if (!isBlockTerminator(peek()) && peek() != LuaTokenTypes.THEN) {
                parseExp(parent)
            }
            consumeToken(LuaTokenTypes.THEN)
        }
        parseBlockNode(parent)
    }

    private fun parseElseClause(parent: BaseASTNode): IfClause {
        val result = ElseClause()
        result.parent = parent

        expectToken(LuaTokenTypes.ELSE) { "<else> expected near '${lexerText()}'" }
        markLocation()
        result.condition = emptyExpression(result)
        result.body = parseBlockNode(result)

        return result
    }

    private fun parseIfClause(parent: BaseASTNode, elseif: Boolean): IfClause {
        val result = if (elseif) ElseIfClause() else IfClause()
        result.parent = parent

        expectToken(if (elseif) LuaTokenTypes.ELSEIF else LuaTokenTypes.IF) {
            "<${if (elseif) "elseif" else "if"}> expected near '${lexerText()}'"
        }
        markLocation()
        skipCommentTokens()
        result.condition = parseExp(result)

        result.consumeThenAndParseBody()

        return result
    }

    private fun IfClause.consumeThenAndParseBody() {
        skipCommentTokens()
        if (!consumeToken(LuaTokenTypes.THEN)) {
            if (isAndroLua()) {
                val silentThenOmission = peek() == LuaTokenTypes.ELSE ||
                    peek() == LuaTokenTypes.ELSEIF ||
                    peek() == LuaTokenTypes.END
                if (errorRecovery && !silentThenOmission) {
                    warning(missingThenExpectedNearToken())
                }
            } else if (!errorRecovery) {
                error(missingThenExpectedNearToken())
            } else {
                warning(missingThenExpectedNearToken())
                bad = true
            }
        }

        body = parseBlockNode(this)
    }

    // for Name '=' exp ',' exp [',' exp] do block end | for namelist in explist do block end
    private fun parseForStatement(parent: BaseASTNode): StatementNode {
        skipCommentTokens()
        val name = parseNameOrMissing(parent)

        return if (peekPastComments() == LuaTokenTypes.ASSIGN) {
            parseForNumericStatement(name, parent)
        } else parseForGenericStatement(name, parent)
    }

    private fun parseForGenericStatement(variable: Identifier, parent: BaseASTNode): ForGenericStatement {
        val result = ForGenericStatement()
        val currentLine = lexer.line()
        result.parent = parent
        variable.parent = result
        result.variables.add(variable)

        while (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
            skipCommentTokens()
            parseNameListInto(result, result.variables)
        }

        recoverTokenPastComments(LuaTokenTypes.IN) { "The <in> expected near '${lexerText()}'" }

        skipCommentTokens()
        parseExpListInto(result, result.iterators)

        result.body = parseForBody(result)

        recoverBlockEnd("for", currentLine)

        return result
    }

    private fun parseForNumericStatement(variable: Identifier, parent: BaseASTNode): ForNumericStatement {
        val result = ForNumericStatement()
        val currentLine = lexer.line()
        result.variable = variable
        variable.parent = result
        result.parent = parent

        expectTokenPastComments(LuaTokenTypes.ASSIGN) { assignExpectedNearQuotedToken() }

        skipCommentTokens()
        result.start = parseExpressionOrMissing(result)

        recoverTokenPastComments(LuaTokenTypes.COMMA) { "',' expected near '${lexerText()}'" }

        skipCommentTokens()
        result.end = parseExpressionOrMissing(result)

        if (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
            skipCommentTokens()
            result.step = parseExpressionOrMissing(result)
        }

        result.body = parseForBody(result)

        recoverBlockEnd("for", currentLine)

        return result
    }

    /** loopDepth guard around a loop-body block parse (for / while / repeat). */
    private fun parseLoopBody(parent: BaseASTNode): BlockNode {
        loopDepth++
        return try { parseBlockNode(parent) } finally { loopDepth-- }
    }

    private fun parseForBody(parent: BaseASTNode): BlockNode {
        recoverTokenPastComments(LuaTokenTypes.DO) { missingDoExpectedNearToken() }
        return parseLoopBody(parent)
    }

    // goto Name
    private fun parseGotoStatement(parent: BaseASTNode): GotoStatement {
        val result = GotoStatement()
        result.parent = parent
        result.identifier = parseGotoTargetOrMissing(result)

        if (errorRecovery &&
            result.identifier.name.isNotEmpty() &&
            !result.identifier.bad
        ) {
            drainSameLineLeftoverFuncargsAfterGotoTarget()
        }

        return result
    }

    private fun parseGotoTargetOrMissing(parent: BaseASTNode): Identifier {
        val hasLineBreakBeforeTarget = errorRecovery && hasLineBreakBeforeNextSignificantToken()
        skipCommentTokens()
        val targetToken = peek()
        if (errorRecovery &&
            hasLineBreakBeforeTarget &&
            shouldRecoverStatementStartAsMissingExpression(targetToken, sameLineOnly = true)
        ) {
            return missingName(parent)
        }
        return parseNameOrMissing(parent)
    }

    private fun drainSameLineLeftoverFuncargsAfterGotoTarget() {
        while (!hasLineBreakBeforeNextSignificantToken()) {
            if (!startsFuncargs(peek())) {
                return
            }
            val dummy = Identifier()
            val discarded = parseCallExpression(dummy, dummy)
            finishNodeSpanning(discarded, dummy.range.start)
        }
    }

    // label ::= '::' Name '::'
    private fun parseLabelStatement(parent: BaseASTNode): LabelStatement {
        val result = LabelStatement()
        result.parent = parent
        skipCommentTokens()
        result.identifier = parseNameOrMissing(result)

        recoverTokenPastComments(LuaTokenTypes.DOUBLE_COLON) { "'::' expected near '${lexerText()}'" }
        return result
    }

    // function funcname funcbody
    private fun parseGlobalFunctionDeclaration(parent: BaseASTNode): FunctionDeclaration {
        val result = FunctionDeclaration()
        result.parent = parent
        skipCommentTokens()
        var nameExp: ExpressionNode = parseNameOrMissing(result)

        // funcname ::= Name {'.' Name} [':' Name]
        while (true) {
            val next = peekPastComments()
            nameExp = when (next) {
                LuaTokenTypes.DOT, LuaTokenTypes.COLON -> {
                    skipCommentTokens()
                    val spanStart = nameExp.range.start
                    val field = parseFieldSet(result, nameExp)
                    finishNodeSpanning(field, spanStart)
                }

                else -> break
            }

            if (next === LuaTokenTypes.COLON) {
                break
            }
        }

        result.identifier = nameExp

        return parseFunctionBody(result, lexer.line())
    }

    // repeat block until exp
    private fun parseRepeatStatement(parent: BaseASTNode): RepeatStatement {
        val result = RepeatStatement()
        result.parent = parent

        result.body = parseLoopBody(result)

        if (!recoverTokenPastComments(LuaTokenTypes.UNTIL) { "'until' expected near '${lexerText()}'" }) {
            result.condition = missingExpression(result)
            return result
        }

        skipCommentTokens()
        result.condition = parseExp(result)

        return result
    }

    // while exp do block end
    private fun parseWhileStatement(parent: BaseASTNode): WhileStatement {
        val result = WhileStatement()
        val currentLine = lexer.line()
        result.parent = parent
        skipCommentTokens()
        result.condition = parseExp(result)

        recoverTokenPastComments(LuaTokenTypes.DO) { missingDoExpectedNearToken() }

        result.body = parseLoopBody(result)

        recoverBlockEnd("do", currentLine)

        return result
    }

    private fun parseCompoundAssignmentStatement(
        parent: BaseASTNode,
        target: ExpressionNode,
        operator: ExpressionOperator
    ): AssignmentStatement {
        val result = AssignmentStatement()
        result.parent = parent

        target.parent = result
        result.init.add(target)

        advance()
        skipCommentTokens()

        if (errorRecovery && !isExpressionStart(peek())) {
            warning("<expression> expected near '${lexerText()}'")
        }

        val rhs = parseExpressionOrMissing(result)
        val binary = BinaryExpression().apply {
            this.parent = result
            left = target.clone().also { clonedTarget ->
                clonedTarget.parent = this
            }
            this.operator = operator
            right = rhs
            rhs.parent = this
        }
        finishNodeSpanning(binary, target.range.start)

        result.variables.add(binary)
        return result
    }

    // stat -> func | assignment
    private fun parseExpStatement(parent: BaseASTNode): StatementNode {
        peek { markLocation() }
        val suffix = parsePrefixExp(parent, recoverStatementStartAfterLineBreak = true)

        val peekToken = peekPastComments()

        val compoundOperator = compoundAssignmentOperator(peekToken)
        if (compoundOperator != null && isAssignmentTarget(suffix, allowParenthesized = true)) {
            skipCommentTokens()
            return androLuaOnly("compound assignment statement", useNextTokenRange = true) {
                parseCompoundAssignmentStatement(parent, suffix, compoundOperator)
            }
        }

        return if (suffix is Identifier || equalsMore(peekToken, LuaTokenTypes.ASSIGN, LuaTokenTypes.COMMA)) {
            if (suffix is Identifier && !equalsMore(peekToken, LuaTokenTypes.ASSIGN, LuaTokenTypes.COMMA)) {
                if (!errorRecovery) {
                    parseAssignmentStatement(parent, suffix)
                }

                val recoveredExpression = if (binaryPrecedence(peekToken) > 0) {
                    parseSubExpTail(parent, suffix, 0)
                } else {
                    suffix
                }

                return badCallStatement(parent, recoveredExpression)
            } else {
                skipCommentTokens()
                parseAssignmentStatement(parent, suffix)
            }
        } else if (suffix is CallExpression) {
            if (!errorRecovery && suffix in parenthesizedExpressions) {
                error("parenthesized call is not a statement near '${lexerText()}'")
            }
            CallStatement().apply {
                this.parent = parent
                suffix.parent = this
                expression = suffix
            }
        } else {
            if (!errorRecovery) {
                error("The assignment statement is incorrect near ${lexerText()}")
            }
            badCallStatement(parent, suffix)
        }
    }

    // varlist '=' explist
    private fun parseAssignmentStatement(parent: BaseASTNode, base: ExpressionNode): AssignmentStatement {
        val result = AssignmentStatement()
        result.parent = parent
        base.parent = result
        val initList = result.init
        initList.add(base)

        while (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
            skipCommentTokens()
            if (errorRecovery && peek() == LuaTokenTypes.ASSIGN) {
                initList.add(missingExpression(result))
                break
            }
            if (shouldRecoverResidualBareNameAfterAssignmentComma()) {
                initList.add(missingExpression(result))
                break
            }
            initList.add(parseAssignmentTargetOrMissing(result))
        }

        if (!errorRecovery && initList.any { !isAssignmentTarget(it) }) {
            error("invalid assignment target near '${lexerText()}'")
        }

        val hasAssign = recoverTokenPastComments(LuaTokenTypes.ASSIGN) { assignExpectedNearQuotedToken() }

        if (!hasAssign && errorRecovery) {
            result.bad = true
            return result
        }
        parseExpListInto(
            result,
            result.variables,
            recoverFirstStatementLineBreak = RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_ASSIGNMENT
        )
        return result
    }

    /**
     * Parses contextual ALua+ `defer <stat>` or `defer function() ... end` into a
     * scoped [DoStatement] wrapping the deferred action.
     */
    private fun parseDeferStatement(parent: BaseASTNode): DoStatement {
        advance()
        markLocation()
        val result = DoStatement().apply { this.parent = parent }
        val body = BlockNode().apply { this.parent = result }
        skipCommentTokens()

        val inner: StatementNode = when (peek()) {
            LuaTokenTypes.IF -> finishNode(parseIfStatement(body))
            LuaTokenTypes.DO -> {
                advance()
                finishNode(parseMarkedStatement { parseDoStatement(body) })
            }
            LuaTokenTypes.WHILE -> {
                advance()
                finishNode(parseMarkedStatement { parseWhileStatement(body) })
            }
            LuaTokenTypes.REPEAT -> {
                advance()
                finishNode(parseMarkedStatement { parseRepeatStatement(body) })
            }
            LuaTokenTypes.FOR -> {
                advance()
                finishNode(parseMarkedStatement { parseForStatement(body) })
            }
            LuaTokenTypes.SWITCH -> finishNode(parseSwitchStatement(body))
            LuaTokenTypes.WHEN -> finishNode(parseWhenStatement(body))
            LuaTokenTypes.FUNCTION -> {
                if (peekNPastComments(2) == LuaTokenTypes.LPAREN) {
                    advance()
                    markLocation()
                    val callStmt = CallStatement().apply { this.parent = body }
                    val callExpr = CallExpression().apply { this.parent = callStmt }
                    val fn = finishNode(parseFunctionExp(callExpr))
                    fn.parent = callExpr
                    callExpr.base = fn
                    callExpr.range = fn.range
                    callStmt.expression = callExpr
                    callStmt.range = fn.range
                    callStmt
                } else {
                    advance()
                    finishNode(parseMarkedStatement { parseGlobalFunctionDeclaration(body) })
                }
            }
            else -> finishNode(parseExpStatement(body))
        }
        inner.parent = body
        body.addStatement(inner)
        body.range = inner.range
        result.body = body
        return result
    }

    // do block end
    private fun parseDoStatement(parent: BaseASTNode): DoStatement {
        val result = DoStatement()
        val currentLine = lexer.line()

        result.body = parseBlockNode(result)
        result.parent = parent

        recoverBlockEnd("do", currentLine)

        return result
    }

    // funcbody ::= '(' [parlist] ')' block end
    internal fun parseFunctionBody(
        node: FunctionDeclaration,
        currentLine: Int
    ): FunctionDeclaration {

        recoverTokenPastComments(LuaTokenTypes.LPAREN) { "( expected near '${lexerText()}'" }

        val hasLineBreakBeforeFirstParameterToken = hasLineBreakBeforeNextSignificantToken()
        skipCommentTokens()
        val firstParameterToken = peek()

        if (firstParameterToken != LuaTokenTypes.RPAREN &&
            !isBlockTerminator(firstParameterToken) &&
            !(firstParameterToken == LuaTokenTypes.RETURN && hasLineBreakBeforeFirstParameterToken)
        ) {
            parseFunctionParameterListInto(node, node.params)
        }

        recoverTokenPastComments(LuaTokenTypes.RPAREN) { ") expected near '${lexerText()}'" }

        val enclosingLoopDepth = loopDepth
        val enclosingTableDepth = tableConstructorDepth
        val enclosingCallParenDepth = callParenDepth
        val enclosingExprParenDepth = exprParenDepth
        loopDepth = 0
        tableConstructorDepth = 0
        callParenDepth = 0
        exprParenDepth = 0
        varargFunctionStack += node.params.any { it.name == "..." }
        node.body = try { parseBlockNode(node) } finally {
            varargFunctionStack.removeAt(varargFunctionStack.lastIndex)
            loopDepth = enclosingLoopDepth
            tableConstructorDepth = enclosingTableDepth
            callParenDepth = enclosingCallParenDepth
            exprParenDepth = enclosingExprParenDepth
        }

        recoverBlockEnd("function", currentLine)

        return node
    }

    private fun parseFunctionParameterListInto(parent: BaseASTNode, target: MutableList<Identifier>) {
        fun parseParameter(): Identifier {
            skipCommentTokens()
            if (consumeToken(LuaTokenTypes.ELLIPSIS)) {
                return Identifier("...").also { it.parent = parent }
            }
            return parseNameOrMissing(parent)
        }

        val first = parseParameter()
        target.add(first)

        if (!errorRecovery && first.name == "..." && peekPastComments() == LuaTokenTypes.COMMA) {
            error("vararg parameter must be last near '${lexerText()}'")
        }

        while (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
            val parameter = parseParameter()
            target.add(parameter)
            if (parameter.name == "...") {
                break
            }
        }
    }

    // local function Name funcbody
    private fun parseLocalFunctionDeclaration(parent: BaseASTNode): FunctionDeclaration {
        val result = FunctionDeclaration()
        val currentLine = lexer.line()
        result.parent = parent
        result.isLocal = true

        skipCommentTokens()
        val name = parseNameOrMissing(result)

        result.identifier = name

        return parseFunctionBody(result, currentLine)
    }

    internal fun parseName(
        parent: BaseASTNode,
        supportDollarSymbol: Boolean = false,
        allowContextualAndroLuaKeyword: Boolean = false
    ): Identifier {
        if (allowContextualAndroLuaKeyword) {
            advance()
            if (!isContextualMemberOrKeyNameToken(currentToken)) {
                error(nameExpectedNearToken())
            }
        } else {
            expectToken(LuaTokenTypes.NAME) { nameExpectedNearToken() }
        }
        markLocation()
        var name = lexerTextString()
        var isBad = false
        if (!extendedIdentifiers && hasNonAscii(name)) {
            if (!errorRecovery) {
                error("non-ASCII identifier requires extendedIdentifiers")
            }
            warning("non-ASCII identifier requires extendedIdentifiers")
            isBad = true
        }
        if (name.isNotEmpty() && name[0] == '$') {
            if (!supportDollarSymbol) {
                if (!errorRecovery) {
                    error("'$' is not allowed in name $name")
                }
                warning("'$' is not allowed in name $name")
                isBad = true
            }
            name = name.substring(1)
        }
        val identifier = Identifier(name)
        identifier.parent = parent
        identifier.bad = isBad
        return finishNode(identifier)
    }

    // attrib ::= ['<' Name '>']
    // Name attrib
    private fun parseAttribute(parent: BaseASTNode): AttributeIdentifier {
        val result = AttributeIdentifier()
        result.parent = parent

        val name = parseNameOrMissing(result)

        result.name = name.name
        result.bad = name.bad
        result.range = name.range

        if (!consumeTokenPastComments(LuaTokenTypes.LT)) {
            return result
        }

        skipCommentTokens()
        val attributeName = parseNameOrMissing(result)

        result.attributeName = attributeName.name
        result.bad = result.bad || attributeName.bad

        recoverTokenPastComments(LuaTokenTypes.GT) { "'>' expected near ${lexerText()}" }

        return result
    }

    // namelist ::= Name {',' Name}
    internal fun parseNameListInto(
        parent: BaseASTNode,
        target: MutableList<Identifier>,
        supportDollarSymbol: Boolean = false
    ) {
        target.add(parseNameOrMissing(parent, supportDollarSymbol = supportDollarSymbol))
        while (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
            skipCommentTokens()
            target.add(parseNameOrMissing(parent, supportDollarSymbol = supportDollarSymbol))
        }
    }

    // local namelist ['=' explist] (lua 5.3)
    // local attnamelist ['=' explist] (lua 5.4)
    private fun parseLocalVarList(parent: BaseASTNode): LocalStatement {
        val localStatement = LocalStatement()
        localStatement.parent = parent

        skipCommentTokens()
        val initList = localStatement.init
        if (luaVersion === LuaVersion.LUA_5_4) {
            initList.add(parseAttribute(localStatement))
            while (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
                skipCommentTokens()
                initList.add(parseAttribute(localStatement))
            }
        } else {
            val allowDollar = luaVersion === LuaVersion.ANDROLUA_5_3
            initList.add(parseNameOrMissing(localStatement, supportDollarSymbol = allowDollar))
            while (consumeTokenPastComments(LuaTokenTypes.COMMA)) {
                skipCommentTokens()
                initList.add(parseNameOrMissing(localStatement, supportDollarSymbol = allowDollar))
            }
        }
        for (i in 0 until initList.size) {
            val id = initList[i]
            if (errorRecovery && id.bad) {
                localStatement.bad = true
            }
            id.isLocal = true
        }

        if (!consumeTokenPastComments(LuaTokenTypes.ASSIGN)) {
            return localStatement
        }

        val missingInitializerRange = if (errorRecovery) recoveryRangeAfterCurrentToken() else null
        skipCommentTokens()
        val firstRhsToken = peek()
        val missingFirstRhs = !isExpressionStart(firstRhsToken)
        if (errorRecovery && missingFirstRhs && missingInitializerRange != null) {
            warning("<expression> expected near =", missingInitializerRange)
            localStatement.bad = true
        }

        parseExpListInto(
            localStatement,
            localStatement.variables,
            recoverFirstStatementLineBreak = RECOVER_FIRST_RHS_STATEMENT_LINE_BREAK_LOCAL
        )

        return localStatement
    }

    //endregion
}
