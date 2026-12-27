package io.github.dingyi222666.luaparser.lexer

import kotlin.jvm.JvmOverloads


class LuaLexer @JvmOverloads constructor(
    source: CharSequence,
    private val supportAndroLuaKeywords: Boolean = true,
    private val maxUnicodeEscapeCodePoint: Long = 0x10FFFFL,
    private val allowFirstLineHashComment: Boolean = false
) {

    /**
     * Source buffer with a single leading UTF-8 BOM (`U+FEFF`) stripped when present.
     * Stored as a concrete [String] so hot character loops use direct indexed access
     * instead of interface dispatch through [CharSequence.get].
     */
    private val source: String = run {
        val raw = if (source is String) source else source.toString()
        if (raw.isNotEmpty() && raw[0] == BOM_CHAR) {
            raw.substring(1)
        } else {
            raw
        }
    }

    private val bufferLen = this.source.length

    private var offset = 0
    // Tracks whether the most recently scanned token span could contain `\r` or `\n`.
    // Single-line tokens (keywords, identifiers, numbers, punctuation, spaces) advance
    // `tokenColumn += tokenLength` in O(1) instead of re-scanning every character.
    private var lastTokenMayContainNewline = false

    // Note: no cached last-token-type field — the type is returned per call and
    // the wrapper (WrapperLuaLexer) is the single source of truth.

    var tokenLine = 1
        private set
    var tokenColumn = 0
        private set
    var index = 0
        private set

    var tokenLength = 0
        private set

    val tokenText: CharSequence
        get() = source.substring(index, index + tokenLength)

    internal fun tokenTextSlice(start: Int, length: Int): String =
        source.substring(start, start + length)

    /**
     * Computes the end line and 1-based end column of the token starting at
     * ([startOffset], [startLine], 0-based [startColumn]) spanning [length] chars,
     * packed into a [Long] (`high 32 = line`, `low 32 = 1-based column`).
     */
    internal fun computeMultilineTokenEnd(
        startOffset: Int,
        length: Int,
        startLine: Int,
        startColumn: Int
    ): Long {
        val src = source
        val end = (startOffset + length).coerceAtMost(bufferLen)
        var line = startLine
        var col = startColumn
        var prevCr = false
        for (i in startOffset until end) {
            when (src[i]) {
                '\r' -> {
                    prevCr = true
                    line++
                    col = 0
                }
                '\n' -> {
                    if (prevCr) {
                        prevCr = false
                    } else {
                        line++
                        col = 0
                    }
                }
                else -> {
                    prevCr = false
                    col++
                }
            }
        }
        val oneBasedCol = if (col + 1 >= 1) col + 1 else 1
        return (line.toLong() shl 32) or (oneBasedCol.toLong() and 0xFFFFFFFFL)
    }

    /**
     * Same as [computeMultilineTokenEnd] but excludes trailing `\r` / `\n` line terminators
     * (used for `SHORT_COMMENT`, `BLOCK_COMMENT`, and `DOC_COMMENT` so LF vs CRLF produces
     * identical end positions for both comment nodes and enclosing blocks/chunks).
     */
    internal fun computeTrimmedMultilineTokenEnd(
        startOffset: Int,
        length: Int,
        startLine: Int,
        startColumn: Int
    ): Long {
        val src = source
        var end = (startOffset + length).coerceAtMost(bufferLen)
        while (end > startOffset && (src[end - 1] == '\r' || src[end - 1] == '\n')) {
            end--
        }
        return computeMultilineTokenEnd(startOffset, end - startOffset, startLine, startColumn)
    }

    fun hasLineBreakBeforeNextSignificantToken(fromIndex: Int): Boolean {
        val src = source
        val len = bufferLen
        var cursor = fromIndex
        while (cursor < len) {
            when (src[cursor]) {
                ' ', '\t', '\u000C' -> cursor++
                '\r', '\n' -> return true
                else -> return false
            }
        }
        return false
    }

    /**
     * Fast path for [WrapperLuaLexer] when no replay tokens are queued: skips all
     * spaces, tabs, form-feeds, and line terminators in a tight local loop so
     * [nextToken] is called only once per significant token (and stays compact
     * enough for HotSpot JIT inlining).
     */
    internal fun nextSignificantToken(): LuaTokenTypes {
        val src = source
        val len = bufferLen
        val prevLen = tokenLength
        var off = offset
        var line = tokenLine
        var col = tokenColumn

        if (prevLen > 0) {
            if (lastTokenMayContainNewline) {
                var r = false
                val end = off + prevLen
                for (i in off..<end) {
                    when (src[i]) {
                        '\r' -> { r = true; line++; col = 0 }
                        '\n' -> if (r) r = false else { line++; col = 0 }
                        else -> { r = false; col++ }
                    }
                }
            } else {
                col += prevLen
            }
            off += prevLen
        }

        while (off < len) {
            when (src[off]) {
                ' ', '\t', '\u000C' -> { off++; col++ }
                '\n' -> { off++; line++; col = 0 }
                '\r' -> {
                    off++
                    if (off < len && src[off] == '\n') off++
                    line++
                    col = 0
                }
                else -> break
            }
        }

        offset = off
        index = off
        tokenLine = line
        tokenColumn = col
        tokenLength = 0
        lastTokenMayContainNewline = false

        if (off >= len) {
            return LuaTokenTypes.EOF
        }
        return nextToken()
    }

    fun nextToken(): LuaTokenTypes {
        val src = source
        val len = bufferLen
        val prevLen = tokenLength
        if (prevLen > 0) {
            if (lastTokenMayContainNewline) {
                var r = false
                val end = offset + prevLen
                var line = tokenLine
                var col = tokenColumn
                for (i in offset..<end) {
                    when (src[i]) {
                        '\r' -> { r = true; line++; col = 0 }
                        // CRLF pairs count as one logical newline.
                        '\n' -> if (r) r = false else { line++; col = 0 }
                        else -> { r = false; col++ }
                    }
                }
                tokenLine = line
                tokenColumn = col
            } else {
                tokenColumn += prevLen
            }
            index += prevLen
            offset += prevLen
        }

        val off = offset
        if (off >= len) {
            tokenLength = 0
            lastTokenMayContainNewline = false
            return LuaTokenTypes.EOF
        }

        val ch = src[off]
        tokenLength = 1
        lastTokenMayContainNewline = false

        return when (ch) {
            // Non-newline whitespace only. `\r`/`\n` must not enter this branch or CRLF
            // becomes two tokens and the per-token line pass double-counts lines.
            ' ', '\t', '\u000C' -> {
                var cursor = off + 1
                while (cursor < len) {
                    val next = src[cursor]
                    if (next == ' ' || next == '\t' || next == '\u000C') {
                        cursor++
                    } else {
                        break
                    }
                }
                tokenLength = cursor - off
                LuaTokenTypes.WHITE_SPACE
            }

            // Dedicated NEW_LINE path: LF alone, CR alone, or CRLF as one logical newline.
            '\n' -> {
                lastTokenMayContainNewline = true
                LuaTokenTypes.NEW_LINE
            }
            '\r' -> {
                if (off + 1 < len && src[off + 1] == '\n') {
                    tokenLength = 2
                }
                lastTokenMayContainNewline = true
                LuaTokenTypes.NEW_LINE
            }

            in 'a'..'z', in 'A'..'Z', '_', '$' -> scanIdentifier()
            in '0'..'9' -> scanNumber(ch)

            ';' -> LuaTokenTypes.SEMI
            '(' -> LuaTokenTypes.LPAREN
            ')' -> LuaTokenTypes.RPAREN
            '[' -> {
                val next = if (off + 1 < len) src[off + 1].code else -1
                if (next == '='.code || next == '['.code) {
                    lastTokenMayContainNewline = true
                    scanLongBracket(off, LuaTokenTypes.LONG_STRING, LuaTokenTypes.LBRACK)
                } else {
                    LuaTokenTypes.LBRACK
                }
            }

            ']' -> LuaTokenTypes.RBRACK
            '{' -> LuaTokenTypes.LCURLY
            '}' -> LuaTokenTypes.RCURLY
            ',' -> LuaTokenTypes.COMMA
            // AndroLua / Android-Lua accept C-style `!=` as inequality (main2.lua).
            // Bare `!` remains unary NOT (shebang mid-file splits, C-style not).
            '!' -> scanTwoOperator(LuaTokenTypes.NOT, LuaTokenTypes.NE, '=')
            '+' -> scanTwoOperator(LuaTokenTypes.PLUS, LuaTokenTypes.ADD_ASSIGN, '=')
            '*' -> scanTwoOperator(LuaTokenTypes.MULT, LuaTokenTypes.MUL_ASSIGN, '=')
            '/' -> scanDIV()
            '=' -> scanTwoOperator(LuaTokenTypes.ASSIGN, LuaTokenTypes.EQ, '=')
            '^' -> scanTwoOperator(LuaTokenTypes.EXP, LuaTokenTypes.EXP_ASSIGN, '=')
            '%' -> scanTwoOperator(LuaTokenTypes.MOD, LuaTokenTypes.MOD_ASSIGN, '=')
            '~' -> scanTwoOperator(LuaTokenTypes.BIT_TILDE, LuaTokenTypes.NE, '=')
            // AndroLua / Android-Lua accept C-style `&&` as logical and (file.lua)
            // and `&=` as compound bitwise AND assignment. Bare `&` remains bitwise AND.
            '&' -> when (peekChar()) {
                '&'.code -> {
                    tokenLength = 2
                    LuaTokenTypes.AND
                }

                '='.code -> {
                    tokenLength = 2
                    LuaTokenTypes.BIT_AND_ASSIGN
                }

                else -> LuaTokenTypes.BIT_AND
            }
            // AndroLua / Android-Lua accept C-style `||` as logical or
            // and `|=` as compound bitwise OR assignment. Bare `|` remains bitwise OR.
            '|' -> when (peekChar()) {
                '|'.code -> {
                    tokenLength = 2
                    LuaTokenTypes.OR
                }

                '='.code -> {
                    tokenLength = 2
                    LuaTokenTypes.BIT_OR_ASSIGN
                }

                else -> LuaTokenTypes.BIT_OR
            }
            '>' -> scanAngleOperator(
                LuaTokenTypes.GT,
                LuaTokenTypes.GE,
                LuaTokenTypes.BIT_RTRT,
                LuaTokenTypes.SHR_ASSIGN,
                '>'
            )
            '<' -> scanAngleOperator(
                LuaTokenTypes.LT,
                LuaTokenTypes.LE,
                LuaTokenTypes.BIT_LTLT,
                LuaTokenTypes.SHL_ASSIGN,
                '<'
            )

            '.' -> {
                val next = if (off + 1 < len) src[off + 1].code else -1
                when {
                    next == '.'.code -> when (if (off + 2 < len) src[off + 2].code else -1) {
                        '.'.code -> {
                            tokenLength = 3
                            LuaTokenTypes.ELLIPSIS
                        }

                        '='.code -> {
                            tokenLength = 3
                            LuaTokenTypes.CONCAT_ASSIGN
                        }

                        else -> {
                            tokenLength = 2
                            LuaTokenTypes.CONCAT
                        }
                    }

                    next in '0'.code..'9'.code -> {
                        scanDecimalDigits()
                        if (scanDecimalExponentIfPresent()) LuaTokenTypes.NUMBER else LuaTokenTypes.BAD_CHARACTER
                    }

                    else -> LuaTokenTypes.DOT
                }
            }

            '"', '\'' -> {
                lastTokenMayContainNewline = true
                scanString(ch)
            }
            '#' -> {
                if (off == 0 && (peekChar() == '!'.code || allowFirstLineHashComment)) {
                    var cursor = off + 1
                    while (cursor < len) {
                        val shebangChar = src[cursor]
                        if (shebangChar == '\n' || shebangChar == '\r') {
                            break
                        }
                        cursor++
                    }
                    tokenLength = cursor - off
                    LuaTokenTypes.SHEBANG_CONTENT
                } else {
                    LuaTokenTypes.GETN
                }
            }
            ':' -> scanTwoOperator(LuaTokenTypes.COLON, LuaTokenTypes.DOUBLE_COLON, ':')

            '-' -> when (if (off + 1 < len) src[off + 1].code else -1) {
                '-'.code -> {
                    tokenLength = 2
                    lastTokenMayContainNewline = true
                    scanComment()
                }

                '='.code -> {
                    tokenLength = 2
                    LuaTokenTypes.SUB_ASSIGN
                }

                else -> LuaTokenTypes.MINUS
            }

            else -> if (ch >= '\u0080') scanIdentifier() else LuaTokenTypes.BAD_CHARACTER
        }

    }

    private fun scanIdentifier(): LuaTokenTypes {
        val src = source
        val len = bufferLen
        val flags = ASCII_FLAGS
        var cursor = offset + 1
        while (cursor < len) {
            val c = src[cursor].code
            if (c < 128) {
                if ((flags[c].toInt() and FLAG_ID_PART) == 0) break
            }
            cursor++
        }
        val idLen = cursor - offset
        tokenLength = idLen
        return matchKeyword(offset, idLen)
    }

    /**
     * Zero-allocation keyword dispatch by token length and leading character.
     * Replaces the former [TrieTree] per-char hash-map walk; preserves every Lua 5.3/5.4
     * and [supportAndroLuaKeywords]-gated keyword identically.
     */
    private fun matchKeyword(start: Int, length: Int): LuaTokenTypes {
        val src = source
        return when (length) {
            2 -> when (src[start]) {
                'o' -> if (src[start + 1] == 'r') LuaTokenTypes.OR else LuaTokenTypes.NAME
                'i' -> when (src[start + 1]) {
                    'f' -> LuaTokenTypes.IF
                    'n' -> LuaTokenTypes.IN
                    else -> LuaTokenTypes.NAME
                }
                'd' -> if (src[start + 1] == 'o') LuaTokenTypes.DO else LuaTokenTypes.NAME
                else -> LuaTokenTypes.NAME
            }
            3 -> when (src[start]) {
                'a' -> if (src[start + 1] == 'n' && src[start + 2] == 'd') LuaTokenTypes.AND else LuaTokenTypes.NAME
                'f' -> if (src[start + 1] == 'o' && src[start + 2] == 'r') LuaTokenTypes.FOR else LuaTokenTypes.NAME
                'n' -> when {
                    src[start + 1] == 'i' && src[start + 2] == 'l' -> LuaTokenTypes.NIL
                    src[start + 1] == 'o' && src[start + 2] == 't' -> LuaTokenTypes.NOT
                    else -> LuaTokenTypes.NAME
                }
                'e' -> if (src[start + 1] == 'n' && src[start + 2] == 'd') LuaTokenTypes.END else LuaTokenTypes.NAME
                else -> LuaTokenTypes.NAME
            }
            4 -> when (src[start]) {
                'e' -> if (matchesRest(start, "else")) LuaTokenTypes.ELSE else LuaTokenTypes.NAME
                't' -> when {
                    matchesRest(start, "true") -> LuaTokenTypes.TRUE
                    matchesRest(start, "then") -> LuaTokenTypes.THEN
                    else -> LuaTokenTypes.NAME
                }
                'g' -> if (matchesRest(start, "goto")) LuaTokenTypes.GOTO else LuaTokenTypes.NAME
                'c' -> if (supportAndroLuaKeywords && matchesRest(start, "case")) LuaTokenTypes.CASE else LuaTokenTypes.NAME
                'w' -> if (supportAndroLuaKeywords && matchesRest(start, "when")) LuaTokenTypes.WHEN else LuaTokenTypes.NAME
                else -> LuaTokenTypes.NAME
            }
            5 -> when (src[start]) {
                'b' -> if (matchesRest(start, "break")) LuaTokenTypes.BREAK else LuaTokenTypes.NAME
                'w' -> if (matchesRest(start, "while")) LuaTokenTypes.WHILE else LuaTokenTypes.NAME
                'l' -> if (matchesRest(start, "local")) LuaTokenTypes.LOCAL else LuaTokenTypes.NAME
                'f' -> if (matchesRest(start, "false")) LuaTokenTypes.FALSE else LuaTokenTypes.NAME
                'u' -> if (matchesRest(start, "until")) LuaTokenTypes.UNTIL else LuaTokenTypes.NAME
                else -> LuaTokenTypes.NAME
            }
            6 -> when (src[start]) {
                'r' -> when {
                    matchesRest(start, "return") -> LuaTokenTypes.RETURN
                    matchesRest(start, "repeat") -> LuaTokenTypes.REPEAT
                    else -> LuaTokenTypes.NAME
                }
                'e' -> if (matchesRest(start, "elseif")) LuaTokenTypes.ELSEIF else LuaTokenTypes.NAME
                's' -> if (supportAndroLuaKeywords && matchesRest(start, "switch")) LuaTokenTypes.SWITCH else LuaTokenTypes.NAME
                'l' -> if (supportAndroLuaKeywords && matchesRest(start, "lambda")) LuaTokenTypes.LAMBDA else LuaTokenTypes.NAME
                else -> LuaTokenTypes.NAME
            }
            7 -> if (supportAndroLuaKeywords && src[start] == 'd' && matchesRest(start, "default")) {
                LuaTokenTypes.DEFAULT
            } else {
                LuaTokenTypes.NAME
            }
            8 -> when (src[start]) {
                'f' -> if (matchesRest(start, "function")) LuaTokenTypes.FUNCTION else LuaTokenTypes.NAME
                'c' -> if (supportAndroLuaKeywords && matchesRest(start, "continue")) LuaTokenTypes.CONTINUE else LuaTokenTypes.NAME
                else -> LuaTokenTypes.NAME
            }
            else -> LuaTokenTypes.NAME
        }
    }

    private fun matchesRest(start: Int, expected: String): Boolean {
        val src = source
        for (i in 1 until expected.length) {
            if (src[start + i] != expected[i]) return false
        }
        return true
    }


    private fun scanString(start: Char): LuaTokenTypes {
        val src = source
        val len = bufferLen
        val off = offset
        var cursor = off + 1
        while (cursor < len) {
            val ch = src[cursor]
            if (ch == start) {
                tokenLength = cursor + 1 - off
                return LuaTokenTypes.STRING
            }
            if (ch == '\\') {
                tokenLength = cursor - off
                if (!scanStringEscape()) {
                    return LuaTokenTypes.BAD_CHARACTER
                }
                cursor = off + tokenLength
                continue
            }
            if (ch == '\n' || ch == '\r') {
                tokenLength = cursor - off
                return LuaTokenTypes.BAD_CHARACTER
            }
            cursor++
        }

        tokenLength = len - off
        return LuaTokenTypes.BAD_CHARACTER
    }

    private fun scanStringEscape(): Boolean {
        val src = source
        val len = bufferLen
        val escapeOffset = offset + tokenLength
        val nextOffset = escapeOffset + 1
        if (nextOffset >= len) {
            tokenLength++
            return false
        }

        return when (val next = src[nextOffset]) {
            'a', 'b', 'f', 'n', 'r', 't', 'v', '\'', '"', '\\' -> {
                tokenLength += 2
                true
            }

            '\n', '\r' -> {
                // `\` followed by a line terminator: CRLF pairs are one logical escape.
                val paired = if (next == '\n') '\r' else '\n'
                tokenLength += if (nextOffset + 1 < len && src[nextOffset + 1] == paired) 3 else 2
                true
            }

            'z' -> {
                var cursor = nextOffset + 1
                while (cursor < len && isWhitespace(src[cursor])) {
                    cursor++
                }
                tokenLength = cursor - offset
                true
            }

            'x' -> {
                if (nextOffset + 2 >= len ||
                    !isHexDigit(src[nextOffset + 1]) ||
                    !isHexDigit(src[nextOffset + 2])
                ) {
                    tokenLength = (nextOffset + 1 - offset).coerceAtMost(len - offset)
                    false
                } else {
                    tokenLength += 4
                    true
                }
            }

            'u' -> scanUnicodeEscape(nextOffset)

            in '0'..'9' -> {
                var value = next - '0'
                var cursor = nextOffset + 1
                var digits = 1
                while (digits < 3 && cursor < len) {
                    val d = src[cursor]
                    if (d !in '0'..'9') break
                    value = value * 10 + (d - '0')
                    cursor++
                    digits++
                }
                tokenLength = cursor - offset
                value <= 0xFF
            }

            else -> {
                tokenLength += 2
                false
            }
        }
    }

    private fun scanUnicodeEscape(uOffset: Int): Boolean {
        val src = source
        val len = bufferLen
        var cursor = uOffset + 1
        if (cursor >= len || src[cursor] != '{') {
            tokenLength = (cursor - offset).coerceAtMost(len - offset)
            return false
        }

        cursor++
        val firstDigit = cursor
        while (cursor < len && isHexDigit(src[cursor])) {
            cursor++
        }

        if (cursor == firstDigit || cursor >= len || src[cursor] != '}') {
            tokenLength = (cursor - offset).coerceAtLeast(1).coerceAtMost(len - offset)
            return false
        }

        tokenLength = cursor + 1 - offset
        var value = 0L
        for (i in firstDigit until cursor) {
            val ch = src[i]
            val digit = when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'f' -> ch - 'a' + 10
                else -> ch - 'A' + 10
            }
            value = (value shl 4) or digit.toLong()
            if (value > maxUnicodeEscapeCodePoint) {
                return false
            }
        }
        return true
    }


    private fun scanComment(): LuaTokenTypes {
        val src = source
        val len = bufferLen
        if (tokenLength + offset == len) {
            return LuaTokenTypes.SHORT_COMMENT
        }

        return when (src[offset + tokenLength]) {
            '[' -> {
                val longBracketStart = offset + tokenLength
                if (longBracketEqualsCount(longBracketStart) >= 0) {
                    scanLongBracket(longBracketStart, LuaTokenTypes.BLOCK_COMMENT, LuaTokenTypes.BAD_CHARACTER)
                } else {
                    scanShortComment()
                }
            }
            '-' -> {
                // This is the third dash, so it's a doc comment
                tokenLength++

                // Scan first line content until newline
                tokenLength = lineRestEnd(offset + tokenLength) - offset

                // Look for continuation lines
                while (offset + tokenLength < len) {
                    var pos = offset + tokenLength

                    // Skip whitespace at start of line (`isNotNewLineWhiteSpace` already
                    // excludes the line terminators).
                    while (pos < len && isNotNewLineWhiteSpace(src[pos])) {
                        pos++
                    }

                    // Check for doc comment continuation (---)
                    if (pos + 2 < len &&
                        src[pos] == '-' &&
                        src[pos + 1] == '-' &&
                        src[pos + 2] == '-') {

                        // Include this line in token (through its line terminator)
                        tokenLength = lineRestEnd(pos + 3) - offset
                    } else {
                        break
                    }
                }

                LuaTokenTypes.DOC_COMMENT
            }
            else -> scanShortComment()
        }
    }

    private fun scanLongBracket(longBracketStart: Int, tokenType: LuaTokenTypes, notLongBracket: LuaTokenTypes): LuaTokenTypes {
        val equalsCount = longBracketEqualsCount(longBracketStart)
        if (equalsCount < 0) {
            // [longBracketStart] is `[` but not followed by `=`*[` — a plain LBRACK from
            // the token dispatch, or the comment opener falling back to a short comment.
            return notLongBracket
        }

        val src = source
        val len = bufferLen
        var cursor = longBracketStart + equalsCount + 2
        // Scan until the exact same-level close is found (real Lua block comments do NOT nest).
        while (cursor < len) {
            if (src[cursor] == ']') {
                val closeLength = longBracketCloseLength(cursor, equalsCount)
                if (closeLength > 0) {
                    tokenLength = cursor + closeLength - offset
                    return tokenType
                }
            }
            cursor++
        }

        tokenLength = len - offset
        return LuaTokenTypes.BAD_CHARACTER
    }

    private fun longBracketEqualsCount(start: Int): Int {
        val src = source
        val len = bufferLen
        if (start >= len || src[start] != '[') {
            return -1
        }

        var cursor = start + 1
        var equalsCount = 0
        while (cursor < len && src[cursor] == '=') {
            cursor++
            equalsCount++
        }

        return if (cursor < len && src[cursor] == '[') equalsCount else -1
    }

    private fun longBracketCloseLength(start: Int, equalsCount: Int): Int {
        val src = source
        val len = bufferLen
        if (start >= len || src[start] != ']') {
            return -1
        }

        var cursor = start + 1
        var remaining = equalsCount
        while (remaining > 0) {
            if (cursor >= len || src[cursor] != '=') {
                return -1
            }
            cursor++
            remaining--
        }

        return if (cursor < len && src[cursor] == ']') equalsCount + 2 else -1
    }

    private fun scanShortComment(): LuaTokenTypes {
        tokenLength = lineRestEnd(offset + tokenLength) - offset
        return LuaTokenTypes.SHORT_COMMENT
    }

    /**
     * Index just past the end of the source line whose first character is at [start]:
     * consumes a trailing CRLF pair as one terminator, LF or CR alone as one, and
     * returns [bufferLen] when the line runs to EOF (no terminator).
     */
    private fun lineRestEnd(start: Int): Int {
        val src = source
        val len = bufferLen
        var pos = start
        while (pos < len) {
            when (src[pos]) {
                '\r' -> return if (pos + 1 < len && src[pos + 1] == '\n') pos + 2 else pos + 1
                '\n' -> return pos + 1
                else -> pos++
            }
        }
        return pos
    }

    private fun scanDIV(): LuaTokenTypes = when (peekChar()) {
        '='.code -> {
            tokenLength++
            LuaTokenTypes.DIV_ASSIGN
        }

        '/'.code -> {
            tokenLength++
            scanTwoOperator(LuaTokenTypes.DOUBLE_DIV, LuaTokenTypes.DOUBLE_DIV_ASSIGN, '=')
        }

        else -> LuaTokenTypes.DIV
    }

    private fun scanTwoOperator(
        first: LuaTokenTypes, second: LuaTokenTypes, operator: Char
    ): LuaTokenTypes {
        val i = offset + tokenLength
        if (i < bufferLen && source[i] == operator) {
            tokenLength++
            return second
        }
        return first
    }

    private fun scanAngleOperator(
        single: LuaTokenTypes,
        assign: LuaTokenTypes,
        repeated: LuaTokenTypes,
        repeatedAssign: LuaTokenTypes,
        operator: Char
    ): LuaTokenTypes = when (peekChar()) {
        '='.code -> {
            tokenLength++
            assign
        }

        operator.code -> {
            tokenLength++
            scanTwoOperator(repeated, repeatedAssign, '=')
        }

        else -> single
    }

    @Suppress("SameReturnValue")
    private fun scanNumber(char: Char): LuaTokenTypes {
        val src = source
        val len = bufferLen
        if (char == '0' && offset + tokenLength < len) {
            val next = src[offset + tokenLength]
            if (next == 'x' || next == 'X') {
                tokenLength++
                val leadingDigits = scanHexDigits()
                var trailingDigits = 0

                if (offset + tokenLength < len && src[offset + tokenLength] == '.') {
                    tokenLength++
                    trailingDigits = scanHexDigits()
                }

                return if (leadingDigits + trailingDigits != 0 && scanHexExponentIfPresent()) LuaTokenTypes.NUMBER
                else LuaTokenTypes.BAD_CHARACTER
            }
        }

        scanDecimalDigits()

        if (offset + tokenLength < len &&
            src[offset + tokenLength] == '.' &&
            peekChar(offset + tokenLength + 1) != '.'.code
        ) {
            tokenLength++
            scanDecimalDigits()
        }

        return if (scanDecimalExponentIfPresent()) LuaTokenTypes.NUMBER else LuaTokenTypes.BAD_CHARACTER
    }

    /** Consume the maximal run of decimal digits at the cursor; returns the count. */
    private fun scanDecimalDigits(): Int {
        val src = source
        val len = bufferLen
        var cursor = offset + tokenLength
        val start = cursor
        while (cursor < len && src[cursor] in '0'..'9') {
            cursor++
        }
        val count = cursor - start
        tokenLength += count
        return count
    }

    /** Consume the maximal run of hex digits at the cursor; returns the count. */
    private fun scanHexDigits(): Int {
        val src = source
        val len = bufferLen
        var cursor = offset + tokenLength
        val start = cursor
        while (cursor < len && isHexDigit(src[cursor])) {
            cursor++
        }
        val count = cursor - start
        tokenLength += count
        return count
    }

    /**
     * Shared exponent scan for decimal (`e`/`E`) and hex (`p`/`P`) number lexemes.
     * An absent exponent marker still yields a valid number; a present marker must
     * be followed by at least one digit (after an optional sign) or the lexeme is
     * malformed.
     */
    private fun scanExponentIfPresent(firstMarker: Char, secondMarker: Char): Boolean {
        val pos = offset + tokenLength
        if (pos >= bufferLen) {
            return true
        }

        val ch = source[pos]
        if (ch != firstMarker && ch != secondMarker) {
            return true
        }

        tokenLength++
        scanExponentSign()
        return scanDecimalDigits() > 0
    }

    private fun scanDecimalExponentIfPresent(): Boolean = scanExponentIfPresent('e', 'E')

    private fun scanHexExponentIfPresent(): Boolean = scanExponentIfPresent('p', 'P')

    private fun scanExponentSign() {
        val pos = offset + tokenLength
        if (pos < bufferLen) {
            val ch = source[pos]
            if (ch == '+' || ch == '-') {
                tokenLength++
            }
        }
    }

    fun pushBack(length: Int) {
        require(length <= tokenLength) { "pushBack length too large" }
        tokenLength -= length
    }

    /**
     * Restore the lexer to a captured token-start state: the exact cursor tuple
     * visible right after [nextToken] returned the token starting at [index].
     */
    fun restoreTo(index: Int, tokenLength: Int, line: Int, column: Int) {
        // Conservative: restored span's token kind is unknown, so re-enable newline counting.
        restoreTo(index, tokenLength, line, column, mayContainNewline = true)
    }

    internal fun captureMayContainNewline(): Boolean = lastTokenMayContainNewline

    internal fun restoreTo(
        index: Int,
        tokenLength: Int,
        line: Int,
        column: Int,
        mayContainNewline: Boolean
    ) {
        this.index = index
        offset = index
        this.tokenLength = tokenLength
        tokenLine = line
        tokenColumn = column
        lastTokenMayContainNewline = mayContainNewline
    }

    private fun peekChar(): Int {
        val i = offset + tokenLength
        return if (i < bufferLen) source[i].code else -1
    }

    private fun peekChar(i: Int): Int {
        return if (i < bufferLen) source[i].code else -1
    }

    companion object {
        /** UTF-8 BOM character (`U+FEFF`). Leading occurrence is stripped from the source buffer. */
        private const val BOM_CHAR: Char = '\uFEFF'

        private const val FLAG_ID_PART = 1
        private const val FLAG_HEX = 2

        private val ASCII_FLAGS = ByteArray(128).apply {
            for (c in '0'.code..'9'.code) {
                this[c] = (FLAG_ID_PART or FLAG_HEX).toByte()
            }
            for (c in 'a'.code..'z'.code) {
                val hex = if (c <= 'f'.code) FLAG_HEX else 0
                this[c] = (FLAG_ID_PART or hex).toByte()
            }
            for (c in 'A'.code..'Z'.code) {
                val hex = if (c <= 'F'.code) FLAG_HEX else 0
                this[c] = (FLAG_ID_PART or hex).toByte()
            }
            this['_'.code] = FLAG_ID_PART.toByte()
            this['$'.code] = FLAG_ID_PART.toByte()
        }

        private fun isHexDigit(c: Char): Boolean {
            val code = c.code
            return code < 128 && (ASCII_FLAGS[code].toInt() and FLAG_HEX) != 0
        }

        private fun isWhitespace(c: Char): Boolean {
            return (c == '\n' || c == '\r' || c == '\t' || c == ' ' || c == '\u000c')
        }

        private fun isNotNewLineWhiteSpace(c: Char): Boolean {
            return (c == '\t' || c == ' ' || c == '\u000c')
        }

        internal fun isAndroLuaKeyword(tokenType: LuaTokenTypes): Boolean {
            return when (tokenType) {
                LuaTokenTypes.CASE,
                LuaTokenTypes.CONTINUE,
                LuaTokenTypes.DEFAULT,
                LuaTokenTypes.LAMBDA,
                LuaTokenTypes.SWITCH,
                LuaTokenTypes.WHEN -> true

                else -> false
            }
        }

    }

}


enum class LuaTokenTypes {
    SHEBANG_CONTENT, NEW_LINE, WHITE_SPACE, BAD_CHARACTER,

    ADD_ASSIGN, SUB_ASSIGN, MUL_ASSIGN, DIV_ASSIGN, DOUBLE_DIV_ASSIGN,
    MOD_ASSIGN, CONCAT_ASSIGN, BIT_AND_ASSIGN, BIT_OR_ASSIGN, EXP_ASSIGN, SHL_ASSIGN, SHR_ASSIGN,

    NAME, NUMBER, PLUS, DOT, MINUS, LBRACK, ASSIGN, RBRACK, GETN, NOT, GT, LT, BIT_TILDE, MULT, MOD, DIV, LPAREN, RPAREN, LCURLY, RCURLY, COMMA, SEMI, COLON, EXP, BIT_AND, BIT_OR, STRING, LONG_STRING, CONCAT, IN, IF, OR, DO, EQ, NE, GE, BIT_RTRT, LE, BIT_LTLT, DOUBLE_DIV, DOUBLE_COLON, AND, SHORT_COMMENT, ELLIPSIS, END, NIL, FOR, DOC_COMMENT, ELSE, GOTO, CASE, TRUE, THEN, BLOCK_COMMENT, BREAK, LOCAL, FALSE, UNTIL, WHILE, RETURN, REPEAT, ELSEIF, CONTINUE, SWITCH, DEFAULT, FUNCTION, WHEN, LAMBDA, EOF
}
