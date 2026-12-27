package io.github.dingyi222666.luaparser.lexer

import io.github.dingyi222666.luaparser.parser.ast.node.Position

/**
 * Buffered lookahead wrapper over [LuaLexer] backed by reusable primitive circular arrays
 * and a zero-overhead 1-token inline peek slot (`peekPending`) so forward parsing allocates
 * zero per-token wrapper objects and zero per-file ring-buffer arrays when reused.
 *
 * @author: dingyi
 * @date: 2023/2/3
 */
class WrapperLuaLexer(
    private var currentLexer: LuaLexer,
    private var supportAndroLuaKeywords: Boolean = true
) {
    // Current token state stored inline as primitives (no per-token LexerState allocation).
    private var curIndex: Int = currentLexer.index
    private var curLine: Int = currentLexer.tokenLine
    private var curColumn: Int = currentLexer.tokenColumn
    private var curLength: Int = currentLexer.tokenLength
    private var curType: LuaTokenTypes = LuaTokenTypes.WHITE_SPACE
    private var curText: String? = null

    /**
     * When true, `cur*` holds the next unconsumed token logically ahead of the replay queue
     * (without having written it into `rep*` or `hist*`). Repeated `peekSignificant()` calls
     * return `curType` in a single branch and `advanceSignificant()` commits it by clearing
     * this flag.
     */
    private var peekPending: Boolean = false

    // Fixed-capacity power-of-2 ring deque for bounded rewind history (lastStates).
    private val histIndex = IntArray(MAX_LAST_STATES)
    private val histLine = IntArray(MAX_LAST_STATES)
    private val histColumn = IntArray(MAX_LAST_STATES)
    private val histLength = IntArray(MAX_LAST_STATES)
    private val histType = arrayOfNulls<LuaTokenTypes>(MAX_LAST_STATES)
    private var histHead = 0
    private var histSize = 0

    // Growable power-of-2 ring deque for pushed-back / rewound replay tokens (currentStates).
    private var repIndex = IntArray(INITIAL_REPLAY_CAPACITY)
    private var repLine = IntArray(INITIAL_REPLAY_CAPACITY)
    private var repColumn = IntArray(INITIAL_REPLAY_CAPACITY)
    private var repLength = IntArray(INITIAL_REPLAY_CAPACITY)
    private var repType = arrayOfNulls<LuaTokenTypes>(INITIAL_REPLAY_CAPACITY)
    private var repHead = 0
    private var repSize = 0
    private var repMask = INITIAL_REPLAY_CAPACITY - 1

    /**
     * Rebind this wrapper to a new [LuaLexer] reusing the existing history/replay arrays
     * so repeated `LuaParser.parse(...)` calls allocate zero ring-buffer arrays.
     */
    internal fun reset(lexer: LuaLexer, supportAndroLuaKeywords: Boolean) {
        this.currentLexer = lexer
        this.supportAndroLuaKeywords = supportAndroLuaKeywords
        this.curIndex = lexer.index
        this.curLine = lexer.tokenLine
        this.curColumn = lexer.tokenColumn
        this.curLength = lexer.tokenLength
        this.curType = LuaTokenTypes.WHITE_SPACE
        this.curText = null
        this.peekPending = false
        this.histHead = 0
        this.histSize = 0
        this.repHead = 0
        this.repSize = 0
        this.lastBackTruncated = false
    }

    fun text(): CharSequence = curText ?: currentLexer.tokenTextSlice(curIndex, curLength).also { curText = it }

    internal fun textString(): String = curText ?: currentLexer.tokenTextSlice(curIndex, curLength).also { curText = it }

    fun length(): Int = curLength

    fun line(): Int = curLine

    fun column(): Int = curColumn + 1

    internal fun startLine(): Int = curLine

    internal fun startColumn(): Int {
        val c = curColumn + 1
        return if (c >= 1) c else 1
    }

    internal fun endLine(): Int = curLine

    internal fun endColumn(): Int {
        val c = curColumn + 1 + curLength
        return if (c >= 1) c else 1
    }

    internal fun computeMultilineEndPacked(): Long =
        currentLexer.computeMultilineTokenEnd(curIndex, curLength, curLine, curColumn)

    internal fun computeTrimmedMultilineEndPacked(): Long =
        currentLexer.computeTrimmedMultilineTokenEnd(curIndex, curLength, curLine, curColumn)

    fun startPosition(): Position = Position(curLine, startColumn())

    fun endPosition(): Position = Position(curLine, endColumn())

    fun hasLineBreakBeforeNextSignificantToken(): Boolean {
        val fromIndex = when {
            peekPending -> curIndex
            repSize > 0 -> repIndex[repHead]
            else -> curIndex + curLength
        }
        return currentLexer.hasLineBreakBeforeNextSignificantToken(fromIndex)
    }

    fun advance(): LuaTokenTypes {
        if (peekPending) {
            peekPending = false
            histAddFirst(curIndex, curLine, curColumn, curLength, curType)
            return curType
        }
        if (repSize > 0) {
            val slot = repHead
            curIndex = repIndex[slot]
            curLine = repLine[slot]
            curColumn = repColumn[slot]
            curLength = repLength[slot]
            val type = repType[slot]!!
            curType = type
            curText = null
            repHead = (slot + 1) and repMask
            repSize--
            histAddFirst(curIndex, curLine, curColumn, curLength, type)
        } else {
            doAdvance()
            histAddFirst(curIndex, curLine, curColumn, curLength, curType)
        }
        return curType
    }

    /**
     * Peek the next non-whitespace, non-newline token without touching history or replay
     * ring buffers in the common forward-parsing case.
     */
    internal fun peekSignificant(): LuaTokenTypes {
        if (peekPending) {
            return curType
        }
        if (repSize == 0) {
            val rawType = currentLexer.nextSignificantToken()
            val type = if (supportAndroLuaKeywords) rawType else versionAwareTokenType(rawType)
            curType = type
            curIndex = currentLexer.index
            curColumn = currentLexer.tokenColumn
            curLength = currentLexer.tokenLength
            curLine = currentLexer.tokenLine
            curText = null
            peekPending = true
            return type
        }
        return peekSignificantFromReplay()
    }

    private fun peekSignificantFromReplay(): LuaTokenTypes {
        while (repSize > 0) {
            val slot = repHead
            val idx = repIndex[slot]
            val ln = repLine[slot]
            val col = repColumn[slot]
            val len = repLength[slot]
            val type = repType[slot]!!
            repHead = (slot + 1) and repMask
            repSize--
            curIndex = idx
            curLine = ln
            curColumn = col
            curLength = len
            curType = type
            curText = null
            if (type == LuaTokenTypes.WHITE_SPACE || type == LuaTokenTypes.NEW_LINE) {
                continue
            }
            peekPending = true
            return type
        }
        val rawType = currentLexer.nextSignificantToken()
        val type = if (supportAndroLuaKeywords) rawType else versionAwareTokenType(rawType)
        curType = type
        curIndex = currentLexer.index
        curColumn = currentLexer.tokenColumn
        curLength = currentLexer.tokenLength
        curLine = currentLexer.tokenLine
        curText = null
        peekPending = true
        return type
    }

    /**
     * Advance to and commit the next non-whitespace, non-newline token.
     */
    internal fun advanceSignificant(): LuaTokenTypes {
        if (peekPending) {
            peekPending = false
            return curType
        }
        if (repSize == 0) {
            val rawType = currentLexer.nextSignificantToken()
            val type = if (supportAndroLuaKeywords) rawType else versionAwareTokenType(rawType)
            curType = type
            curIndex = currentLexer.index
            curColumn = currentLexer.tokenColumn
            curLength = currentLexer.tokenLength
            curLine = currentLexer.tokenLine
            curText = null
            return type
        }
        return advanceSignificantFromReplay()
    }

    private fun advanceSignificantFromReplay(): LuaTokenTypes {
        while (repSize > 0) {
            val slot = repHead
            val idx = repIndex[slot]
            val ln = repLine[slot]
            val col = repColumn[slot]
            val len = repLength[slot]
            val type = repType[slot]!!
            repHead = (slot + 1) and repMask
            repSize--
            curIndex = idx
            curLine = ln
            curColumn = col
            curLength = len
            curType = type
            curText = null
            if (type != LuaTokenTypes.WHITE_SPACE && type != LuaTokenTypes.NEW_LINE) {
                return type
            }
        }
        val rawType = currentLexer.nextSignificantToken()
        val type = if (supportAndroLuaKeywords) rawType else versionAwareTokenType(rawType)
        curType = type
        curIndex = currentLexer.index
        curColumn = currentLexer.tokenColumn
        curLength = currentLexer.tokenLength
        curLine = currentLexer.tokenLine
        curText = null
        return type
    }

    private fun flushPeekPendingToReplay() {
        if (peekPending) {
            repAddFirst(curIndex, curLine, curColumn, curLength, curType)
            peekPending = false
        }
    }

    fun pushback(size: Int) {
        flushPeekPendingToReplay()
        dropHistoryHeadMatchingCurrent()
        if (size == curLength || repSize > 0) {
            repAddFirst(curIndex, curLine, curColumn, curLength, curType)
            return
        }
        currentLexer.pushBack(size)
        doAdvance()
        repAddFirst(curIndex, curLine, curColumn, curLength, curType)
    }

    private fun dropHistoryHeadMatchingCurrent() {
        if (histSize == 0) {
            return
        }
        val slot = histHead
        if (histIndex[slot] == curIndex &&
            histLength[slot] == curLength &&
            histType[slot] == curType
        ) {
            histHead = (slot + 1) and HISTORY_MASK
            histSize--
        }
    }

    /**
     * True when the most recent [back] could not rewind the full requested [back]-count
     * because the bounded history ([MAX_LAST_STATES]) had already trimmed older entries.
     */
    var lastBackTruncated: Boolean = false
        private set

    /**
     * Rewind the last [tokenSize] advanced tokens into the replay buffer.
     */
    fun back(tokenSize: Int) {
        flushPeekPendingToReplay()
        lastBackTruncated = false
        var remaining = tokenSize
        while (remaining > 0 && histSize > 0) {
            val slot = histHead
            repAddFirst(
                histIndex[slot],
                histLine[slot],
                histColumn[slot],
                histLength[slot],
                histType[slot]!!
            )
            histHead = (slot + 1) and HISTORY_MASK
            histSize--
            remaining--
        }
        if (remaining > 0) {
            while (remaining > 0 && repSize > 0) {
                val tail = (repHead + repSize - 1) and repMask
                histAddLast(
                    repIndex[tail],
                    repLine[tail],
                    repColumn[tail],
                    repLength[tail],
                    repType[tail]!!
                )
                repSize--
                remaining--
            }
        }
        if (remaining > 0) {
            lastBackTruncated = true
        }
    }

    private fun doAdvance() {
        val rawType = currentLexer.nextToken()
        curType = if (supportAndroLuaKeywords) rawType else versionAwareTokenType(rawType)
        curIndex = currentLexer.index
        curColumn = currentLexer.tokenColumn
        curLength = currentLexer.tokenLength
        curLine = currentLexer.tokenLine
        curText = null
    }

    fun close() {
        histHead = 0
        histSize = 0
        repHead = 0
        repSize = 0
        peekPending = false
        curText = null
    }

    /**
     * Non-destructive arbitrary-depth token lookahead that does NOT touch history,
     * replay queue, or current token state. Restores the underlying [LuaLexer] via
     * [LuaLexer.restoreTo] in a `finally` block.
     */
    internal inline fun scanAhead(visitor: (LuaTokenTypes) -> Boolean) {
        if (peekPending) {
            if (!visitor(curType)) {
                return
            }
        }
        val queued = repSize
        var i = 0
        while (i < queued) {
            if (!visitor(repType[(repHead + i) and repMask]!!)) {
                return
            }
            i++
        }
        val savedIndex = currentLexer.index
        val savedLength = currentLexer.tokenLength
        val savedLine = currentLexer.tokenLine
        val savedColumn = currentLexer.tokenColumn
        val savedMayContainNewline = currentLexer.captureMayContainNewline()
        try {
            while (true) {
                val rawType = currentLexer.nextToken()
                val type = if (supportAndroLuaKeywords) rawType else versionAwareTokenType(rawType)
                if (!visitor(type) || type == LuaTokenTypes.EOF) {
                    return
                }
            }
        } finally {
            currentLexer.restoreTo(savedIndex, savedLength, savedLine, savedColumn, savedMayContainNewline)
        }
    }

    private fun histAddFirst(index: Int, line: Int, column: Int, length: Int, type: LuaTokenTypes) {
        val slot = (histHead - 1) and HISTORY_MASK
        histHead = slot
        histIndex[slot] = index
        histLine[slot] = line
        histColumn[slot] = column
        histLength[slot] = length
        histType[slot] = type
        if (histSize < MAX_LAST_STATES) {
            histSize++
        }
    }

    private fun histAddLast(index: Int, line: Int, column: Int, length: Int, type: LuaTokenTypes) {
        val slot = (histHead + histSize) and HISTORY_MASK
        histIndex[slot] = index
        histLine[slot] = line
        histColumn[slot] = column
        histLength[slot] = length
        histType[slot] = type
        if (histSize < MAX_LAST_STATES) {
            histSize++
        } else {
            histHead = (histHead + 1) and HISTORY_MASK
        }
    }

    private fun repAddFirst(index: Int, line: Int, column: Int, length: Int, type: LuaTokenTypes) {
        if (repSize == repIndex.size) {
            growReplay()
        }
        val slot = (repHead - 1) and repMask
        repHead = slot
        repIndex[slot] = index
        repLine[slot] = line
        repColumn[slot] = column
        repLength[slot] = length
        repType[slot] = type
        repSize++
    }

    private fun growReplay() {
        val oldCap = repIndex.size
        val newCap = oldCap shl 1
        val newIndex = IntArray(newCap)
        val newLine = IntArray(newCap)
        val newColumn = IntArray(newCap)
        val newLength = IntArray(newCap)
        val newType = arrayOfNulls<LuaTokenTypes>(newCap)
        val mask = repMask
        val head = repHead
        val count = repSize
        for (i in 0 until count) {
            val src = (head + i) and mask
            newIndex[i] = repIndex[src]
            newLine[i] = repLine[src]
            newColumn[i] = repColumn[src]
            newLength[i] = repLength[src]
            newType[i] = repType[src]
        }
        repIndex = newIndex
        repLine = newLine
        repColumn = newColumn
        repLength = newLength
        repType = newType
        repHead = 0
        repMask = newCap - 1
    }

    private fun versionAwareTokenType(type: LuaTokenTypes): LuaTokenTypes {
        return if (supportAndroLuaKeywords || !LuaLexer.isAndroLuaKeyword(type)) type else LuaTokenTypes.NAME
    }

    companion object {
        /** Max tokens retained for [back]. Power of 2 so index wrapping is a single bitmask. */
        private const val MAX_LAST_STATES = 512
        private const val HISTORY_MASK = MAX_LAST_STATES - 1
        private const val INITIAL_REPLAY_CAPACITY = 16
    }
}
