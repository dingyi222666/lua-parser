package io.github.dingyi222666.luaparser.util

/**
 * @author: dingyi
 * @date: 2023/2/1
 * @description:
 **/

fun <T> T?.requireNotNull(): T {
    return requireNotNull(this)
}

fun <T> equalsMore(origin: T, a: T, b: T): Boolean =
    origin == a || origin == b

fun <T> equalsMore(origin: T, a: T, b: T, c: T): Boolean =
    origin == a || origin == b || origin == c

fun <T> equalsMore(origin: T, a: T, b: T, c: T, d: T): Boolean =
    origin == a || origin == b || origin == c || origin == d

fun <T> equalsMore(origin: T, a: T, b: T, c: T, d: T, e: T): Boolean =
    origin == a || origin == b || origin == c || origin == d || origin == e

fun <T> equalsMore(origin: T, vararg arg: T): Boolean {
    return arg.any { it == origin }
}

/**
 * Multiplatform stand-in for the JVM-only `Map.putIfAbsent`.
 *
 * Mirrors the JVM contract: stores [value] only when [key] is absent (or mapped to null) and
 * returns the previous value, or null when the entry was written.
 */
fun <K, V : Any> MutableMap<K, V>.putIfAbsentCompat(key: K, value: V): V? {
    val existing = this[key]
    if (existing != null) {
        return existing
    }
    this[key] = value
    return null
}


fun parseLuaString(text: String): String {
    var start = 0
    while (start < text.length && text[start].isWhitespace()) {
        start++
    }
    var end = text.length
    while (end > start && text[end - 1].isWhitespace()) {
        end--
    }
    if (start >= end) {
        return ""
    }

    val firstChar = text[start]

    // Long string literal: [=*[ ... ]=*]
    if (firstChar == '[') {
        var cursor = start + 1
        var equalsCount = 0
        while (cursor < end && text[cursor] == '=') {
            equalsCount++
            cursor++
        }
        if (cursor < end && text[cursor] == '[') {
            var bodyStart = cursor + 1
            // Per Lua spec, an immediate newline after opening [=*[ is not included in the value.
            if (bodyStart < end) {
                when (text[bodyStart]) {
                    '\r' -> {
                        bodyStart++
                        if (bodyStart < end && text[bodyStart] == '\n') bodyStart++
                    }
                    '\n' -> bodyStart++
                }
            }
            var bodyEnd = end
            val closeLen = equalsCount + 2
            if (end - bodyStart >= closeLen && text[end - 1] == ']' && text[end - closeLen] == ']') {
                var matchesClose = true
                for (k in 1..equalsCount) {
                    if (text[end - closeLen + k] != '=') {
                        matchesClose = false
                        break
                    }
                }
                if (matchesClose) {
                    bodyEnd = end - closeLen
                }
            }
            return text.substring(bodyStart, bodyEnd.coerceAtLeast(bodyStart))
        }
    }

    // Short string literal: '...' or "..."
    if (firstChar != '\'' && firstChar != '"') {
        return text
    }

    val buffer = StringBuilder(end - start)
    var i = start + 1
    while (i < end) {
        val ch = text[i]
        if (ch == firstChar) {
            break
        }
        if (ch != '\\') {
            buffer.append(ch)
            i++
            continue
        }

        if (i + 1 >= end) {
            break
        }

        when (val next = text[i + 1]) {
            'a' -> { buffer.append('\u0007'); i += 2 }
            'b' -> { buffer.append('\b'); i += 2 }
            'f' -> { buffer.append('\u000C'); i += 2 }
            'n' -> { buffer.append('\n'); i += 2 }
            'r' -> { buffer.append('\r'); i += 2 }
            't' -> { buffer.append('\t'); i += 2 }
            'v' -> { buffer.append('\u000B'); i += 2 }
            '\\' -> { buffer.append('\\'); i += 2 }
            '\'' -> { buffer.append('\''); i += 2 }
            '"' -> { buffer.append('"'); i += 2 }
            '[' -> { buffer.append('['); i += 2 }
            ']' -> { buffer.append(']'); i += 2 }
            '\n' -> {
                buffer.append('\n')
                i += if (i + 2 < end && text[i + 2] == '\r') 3 else 2
            }
            '\r' -> {
                buffer.append('\n')
                i += if (i + 2 < end && text[i + 2] == '\n') 3 else 2
            }
            'z' -> {
                i += 2
                while (i < end && isLuaEscapeWhitespace(text[i])) {
                    i++
                }
            }
            'x' -> {
                val hi = if (i + 2 < end) hexDigitOrNeg(text[i + 2]) else -1
                val lo = if (i + 3 < end) hexDigitOrNeg(text[i + 3]) else -1
                if (hi >= 0 && lo >= 0) {
                    buffer.append(Char((hi shl 4) or lo))
                    i += 4
                } else {
                    buffer.append('x')
                    i += 2
                }
            }
            'u' -> {
                if (i + 2 < end && text[i + 2] == '{') {
                    var cursor = i + 3
                    var codePoint = 0L
                    var hasDigits = false
                    var overflow = false
                    while (cursor < end && text[cursor] != '}') {
                        val digit = hexDigitOrNeg(text[cursor])
                        if (digit < 0) {
                            hasDigits = false
                            break
                        }
                        hasDigits = true
                        if (!overflow) {
                            codePoint = (codePoint shl 4) or digit.toLong()
                            if (codePoint > 0x7FFFFFFFL) {
                                overflow = true
                            }
                        }
                        cursor++
                    }
                    if (hasDigits && cursor < end && text[cursor] == '}') {
                        appendLuaUnicodeCodePoint(buffer, if (overflow) -1L else codePoint)
                        i = cursor + 1
                    } else {
                        buffer.append('u')
                        i += 2
                    }
                } else if (i + 5 < end) {
                    val d0 = hexDigitOrNeg(text[i + 2])
                    val d1 = hexDigitOrNeg(text[i + 3])
                    val d2 = hexDigitOrNeg(text[i + 4])
                    val d3 = hexDigitOrNeg(text[i + 5])
                    if (d0 >= 0 && d1 >= 0 && d2 >= 0 && d3 >= 0) {
                        buffer.append(Char((d0 shl 12) or (d1 shl 8) or (d2 shl 4) or d3))
                        i += 6
                    } else {
                        buffer.append('u')
                        i += 2
                    }
                } else {
                    buffer.append('u')
                    i += 2
                }
            }
            in '0'..'9' -> {
                var value = next - '0'
                var digits = 1
                while (digits < 3 && i + 1 + digits < end) {
                    val d = text[i + 1 + digits]
                    if (d !in '0'..'9') break
                    value = value * 10 + (d - '0')
                    digits++
                }
                buffer.append(Char(value and 0xFF))
                i += 1 + digits
            }
            else -> {
                // Never throw on malformed/unknown escapes (e.g. recovered AST literals).
                buffer.append(next)
                i += 2
            }
        }
    }

    return buffer.toString()
}

private fun isLuaEscapeWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

private fun hexDigitOrNeg(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

private fun appendLuaUnicodeCodePoint(buffer: StringBuilder, codePoint: Long) {
    when {
        codePoint in 0L..0xFFFFL -> buffer.append(Char(codePoint.toInt()))
        codePoint in 0x10000L..0x10FFFFL -> {
            val offset = (codePoint - 0x10000L).toInt()
            buffer.append(Char((offset ushr 10) + 0xD800))
            buffer.append(Char((offset and 0x3FF) + 0xDC00))
        }
        else -> buffer.append('\uFFFD')
    }
}