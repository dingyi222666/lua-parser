package parser

import com.google.gson.JsonParser
import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.ConstantNode
import io.github.dingyi222666.luaparser.parser.ast.node.IfStatement
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.source.AST2Lua
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 8 comprehensive suite covering:
 *  1. Strict `AST2Lua` format idempotency (`pass2 == pass1`) across all 150 real-world
 *     strict-valid Lua / EmmyLua / AndroLua+ / ALua+ corpus files.
 *  2. Large-file linear scaling (5,000-line ~180 KB & 15,000-line ~540 KB realistic files)
 *     across `LuaLexer`, `LuaParser` (strict + recovery), and `AST2Lua`.
 *  3. Deep pathological constructs (250-branch if/elseif/else chain, 500-entry table,
 *     150-element chained method calls, 50-level nested parens/tables, 50 KB long string,
 *     and multi-line UTF-8 CJK/emoji comments & strings with exact `Position` verification).
 */
class LargeFileScalingAndIdempotencyTddTest {

    // =========================================================================
    // 1. AST2Lua Strict Format Idempotency across ALL 150 Real-World Corpus Files
    // =========================================================================

    @Test
    fun ast2LuaIsStrictlyIdempotentAcrossAll150RealWorldCorpusFiles() {
        val corpus = buildAllStrictCorpusEntries()
        assertTrue(corpus.size >= 149, "Expected >= 149 corpus files, got ${corpus.size}")

        val failures = mutableListOf<String>()
        var passed = 0

        for (entry in corpus) {
            val source = loadResource(entry.resourcePath)
            val result = runCatching {
                val chunk1 = LuaParser(entry.version, errorRecovery = false).parse(source)
                val pass1 = AST2Lua().asCode(chunk1)
                val chunk2 = LuaParser(entry.version, errorRecovery = false).parse(pass1)
                val pass2 = AST2Lua().asCode(chunk2)
                if (pass2 != pass1) {
                    val diff = describeFirstDiff(pass1, pass2)
                    failures += "${entry.label} (${entry.version}): $diff"
                } else {
                    passed++
                }
            }
            result.exceptionOrNull()?.let { err ->
                failures += "${entry.label} (${entry.version}): threw ${err::class.simpleName}: ${err.message}"
            }
        }

        println("[IDEMPOTENCY-AUDIT] passed=$passed/${corpus.size} failures=${failures.size}")
        if (failures.isNotEmpty()) {
            failures.forEach { println("[IDEMPOTENCY-FAIL] $it") }
        }
        assertEquals(
            emptyList(),
            failures,
            "AST2Lua strict idempotency (pass2 == pass1) failed on ${failures.size}/${corpus.size} corpus files:\n" +
                failures.take(25).joinToString("\n")
        )
    }

    @Test
    fun ast2LuaIsStrictlyIdempotentAcrossFullMoonAndStyluaCorpora() {
        val fullMoonDialectExpectedReject = setOf(
            "cases/pass/goto-as-identifier",
            "cases/pass/return-break",
        )
        val styluaExpectedStrictReject = setOf(
            "inputs/string-escapes-2.lua",
        )

        val failures = mutableListOf<String>()
        var checked = 0

        val fullMoonCases = JsonParser.parseString(loadResource("/parser/upstream/full-moon/cases.json")).asJsonArray
        for (el in fullMoonCases) {
            val obj = el.asJsonObject
            val id = obj.get("id").asString
            val version = LuaVersion.valueOf(obj.get("version").asString)
            val expectAccept = obj.get("expectAccept").asBoolean
            val source = obj.get("source").asString
            if (!expectAccept || id in fullMoonDialectExpectedReject) continue

            runCatching {
                val chunk1 = LuaParser(version, errorRecovery = false, extendedIdentifiers = false).parse(source)
                val pass1 = AST2Lua().asCode(chunk1)
                val chunk2 = LuaParser(version, errorRecovery = false, extendedIdentifiers = false).parse(pass1)
                val pass2 = AST2Lua().asCode(chunk2)
                if (pass2 != pass1) {
                    failures += "full-moon/$id ($version): ${describeFirstDiff(pass1, pass2)}"
                } else {
                    checked++
                }
            }.exceptionOrNull()?.let { err ->
                failures += "full-moon/$id ($version): threw ${err::class.simpleName}: ${err.message}"
            }
        }

        val styluaCases = JsonParser.parseString(loadResource("/parser/upstream/stylua/cases.json")).asJsonArray
        for (el in styluaCases) {
            val obj = el.asJsonObject
            val id = obj.get("id").asString
            val version = LuaVersion.valueOf(obj.get("version").asString)
            val source = obj.get("source").asString
            if (id in styluaExpectedStrictReject) continue

            runCatching {
                val chunk1 = LuaParser(version, errorRecovery = false).parse(source)
                val pass1 = AST2Lua().asCode(chunk1)
                val chunk2 = LuaParser(version, errorRecovery = false).parse(pass1)
                val pass2 = AST2Lua().asCode(chunk2)
                if (pass2 != pass1) {
                    failures += "stylua/$id ($version): ${describeFirstDiff(pass1, pass2)}"
                } else {
                    checked++
                }
            }.exceptionOrNull()?.let { err ->
                failures += "stylua/$id ($version): threw ${err::class.simpleName}: ${err.message}"
            }
        }

        println("[IDEMPOTENCY-UPSTREAM] passed=$checked failures=${failures.size}")
        if (failures.isNotEmpty()) {
            failures.forEach { println("[IDEMPOTENCY-UPSTREAM-FAIL] $it") }
        }
        assertTrue(checked >= 230, "Expected >= 230 passing full-moon + stylua cases, got $checked")
        assertEquals(
            emptyList(),
            failures,
            "AST2Lua strict idempotency failed on ${failures.size} upstream full-moon/stylua cases:\n" +
                failures.take(25).joinToString("\n")
        )
    }

    @Test
    fun ast2LuaIdempotencyEdgeCasesCoverCommentsShebangControlFlowAndAluaSyntax() {
        val cases = listOf(
            // EOF comment without trailing newline
            LuaVersion.LUA_5_3 to "local x = 1\n-- trailing comment without newline",
            LuaVersion.LUA_5_3 to "-- only a comment",
            LuaVersion.LUA_5_4 to "---@class Foo\n---@field bar integer",
            // Consecutive doc comments separated by blank line
            LuaVersion.LUA_5_4 to "---@class A\n\n---@param x integer\nlocal function f(x)\n    return x\nend",
            // Indented comments & doc comments inside blocks
            LuaVersion.LUA_5_4 to """
                local function demo(a)
                  --- doc line 1
                  --- doc line 2
                  local b = a + 1
                  -- mid comment
                  if b > 0 then
                    -- inside if
                    return b
                  elseif b == 0 then
                    -- inside elseif
                    return 0
                  else
                    -- inside else
                    return -b
                  end
                end
            """.trimIndent(),
            // Leading shebang + comments
            LuaVersion.LUA_5_3 to "#!/usr/bin/env lua\n-- header\nlocal x = 1\nprint(x)",
            // Ambiguous parenthesized call statement following statement
            LuaVersion.LUA_5_3 to "local a = f(1)\n(g or h)(a)",
            // Long bracket index & double unary minus
            LuaVersion.LUA_5_3 to "local t = { [ [[key]] ] = -(-x) }\nreturn t[ [[key]] ]",
            // Loops, break, goto, label, empty return
            LuaVersion.LUA_5_3 to """
                for i = 1, 10, 2 do
                  while i > 5 do
                    break
                  end
                end
                repeat
                  ::again::
                  if ok then goto again end
                until done
                return
            """.trimIndent(),
            // ALua+ switch, when, compound assignments, defer, lambda, array constructor
            LuaVersion.ANDROLUA_5_3 to """
                local M = {}
                function M.run(v)
                  local total = 0
                  defer cleanup()
                  switch v do
                    case 1, 2 then
                      total += 10
                    case 3
                      total *= 2
                    default
                      total -= 1
                  end
                  when total > 0 total += 1 else total = 0
                  local fn = lambda (x) : x + 1
                  local arr = [1, 2, fn(total)]
                  return arr
                end
                return M
            """.trimIndent(),
        )

        for ((version, source) in cases) {
            val chunk1 = LuaParser(version, errorRecovery = false).parse(source)
            val pass1 = AST2Lua().asCode(chunk1)
            val chunk2 = LuaParser(version, errorRecovery = false).parse(pass1)
            val pass2 = AST2Lua().asCode(chunk2)
            assertEquals(
                pass1,
                pass2,
                "Edge-case idempotency drift ($version): ${describeFirstDiff(pass1, pass2)}\nsource:\n$source"
            )
        }
    }

    // =========================================================================
    // 2. Large-File Linear Scaling (5,000-line ~180 KB & 15,000-line ~540 KB)
    // =========================================================================

    @Test
    fun largeFileLinearScalingForLexerParserAndAst2Lua() {
        val warmupSource = synthesizeRealisticAluaFile(targetLines = 2_000)
        val source5k = synthesizeRealisticAluaFile(targetLines = 5_000)
        val source15k = synthesizeRealisticAluaFile(targetLines = 15_000)

        val lines5k = source5k.count { it == '\n' } + 1
        val lines15k = source15k.count { it == '\n' } + 1
        assertTrue(lines5k >= 5_000, "Expected >= 5,000 lines, got $lines5k")
        assertTrue(lines15k >= 15_000, "Expected >= 15,000 lines, got $lines15k")
        assertTrue(source5k.length >= 150_000, "Expected ~180 KB for 5k lines, got ${source5k.length} B")
        assertTrue(source15k.length >= 450_000, "Expected ~540 KB for 15k lines, got ${source15k.length} B")

        // Warm up HotSpot C2 JIT thoroughly across lexer, strict parser, recovery parser, and AST2Lua
        repeat(10) {
            lexAllTokens(warmupSource)
            val c = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(warmupSource)
            LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parseWithDiagnostics(warmupSource)
            AST2Lua().asCode(c)
        }

        val lex5kMs = medianMs(5) { lexAllTokens(source5k) }
        val lex15kMs = medianMs(5) { lexAllTokens(source15k) }

        val strict5kMs = medianMs(5) { LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source5k) }
        val strict15kMs = medianMs(5) { LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source15k) }

        var recovery15kDiags = -1
        val recovery5kMs = medianMs(5) {
            val r = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parseWithDiagnostics(source5k)
            assertEquals(0, r.recoveryDiagnostics.size, "Expected 0 recovery diagnostics on valid 5k file")
        }
        val recovery15kMs = medianMs(5) {
            val r = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parseWithDiagnostics(source15k)
            recovery15kDiags = r.recoveryDiagnostics.size
        }
        assertEquals(0, recovery15kDiags, "Expected 0 recovery diagnostics on valid 15k file")

        val chunk5k = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source5k)
        val chunk15k = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source15k)

        var printed5k = ""
        val ast2Lua5kMs = medianMs(5) { printed5k = AST2Lua().asCode(chunk5k) }
        val ast2Lua15kMs = medianMs(5) { AST2Lua().asCode(chunk15k) }

        println(
            "[SCALING-AUDIT] 5k ($lines5k lines, ${source5k.length} B) vs 15k ($lines15k lines, ${source15k.length} B)\n" +
                "  LuaLexer:           5k=${fmt(lex5kMs)}ms, 15k=${fmt(lex15kMs)}ms, ratio=${fmt(ratio(lex15kMs, lex5kMs))}x\n" +
                "  LuaParser(strict):  5k=${fmt(strict5kMs)}ms, 15k=${fmt(strict15kMs)}ms, ratio=${fmt(ratio(strict15kMs, strict5kMs))}x\n" +
                "  LuaParser(recov):   5k=${fmt(recovery5kMs)}ms, 15k=${fmt(recovery15kMs)}ms, ratio=${fmt(ratio(recovery15kMs, recovery5kMs))}x\n" +
                "  AST2Lua:            5k=${fmt(ast2Lua5kMs)}ms, 15k=${fmt(ast2Lua15kMs)}ms, ratio=${fmt(ratio(ast2Lua15kMs, ast2Lua5kMs))}x"
        )

        // Hard JVM latency budget: 15k-line file parses in < 200ms!
        assertTrue(
            strict15kMs < 200.0,
            "15k-line strict parse exceeded 200ms budget: ${fmt(strict15kMs)}ms"
        )
        assertTrue(
            recovery15kMs < 200.0,
            "15k-line recovery parse exceeded 200ms budget: ${fmt(recovery15kMs)}ms"
        )

        // Linear scaling checks (3x input => ~3x time; quadratic would be ~9x).
        // Use floor of 2ms on 5k timing to avoid noisy ratios when 5k runs in sub-millisecond time.
        assertTrue(
            lex15kMs / maxOf(lex5kMs, 2.0) < 6.0,
            "LuaLexer appears super-linear: 5k=${fmt(lex5kMs)}ms, 15k=${fmt(lex15kMs)}ms"
        )
        assertTrue(
            strict15kMs / maxOf(strict5kMs, 2.0) < 6.0,
            "LuaParser(strict) appears super-linear: 5k=${fmt(strict5kMs)}ms, 15k=${fmt(strict15kMs)}ms"
        )
        assertTrue(
            recovery15kMs / maxOf(recovery5kMs, 2.0) < 6.0,
            "LuaParser(recovery) appears super-linear: 5k=${fmt(recovery5kMs)}ms, 15k=${fmt(recovery15kMs)}ms"
        )
        assertTrue(
            ast2Lua15kMs / maxOf(ast2Lua5kMs, 2.0) < 6.0,
            "AST2Lua appears super-linear: 5k=${fmt(ast2Lua5kMs)}ms, 15k=${fmt(ast2Lua15kMs)}ms"
        )

        // Verify strict AST2Lua idempotency on the 5k-line synthetic ALua+ file as well
        val reparsed5k = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(printed5k)
        val pass2 = AST2Lua().asCode(reparsed5k)
        assertEquals(printed5k, pass2, "5k-line synthetic ALua+ file failed AST2Lua idempotency: ${describeFirstDiff(printed5k, pass2)}")
    }

    // =========================================================================
    // 3. Deep Pathological Constructs & UTF-8 / Long-String Position Accuracy
    // =========================================================================

    @Test
    fun pathological250BranchIfElseifChainHasZeroStackOverflowAndIsIdempotent() {
        val source = buildString {
            appendLine("local function dispatch(n)")
            appendLine("  if n == 0 then")
            appendLine("    return 0")
            for (i in 1..249) {
                appendLine("  elseif n == $i then")
                appendLine("    return ${i * 2}")
            }
            appendLine("  else")
            appendLine("    return -1")
            appendLine("  end")
            appendLine("end")
            appendLine("return dispatch(249)")
        }

        val strictChunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
        val recoveryRes = LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(source)
        assertEquals(emptyList(), recoveryRes.recoveryDiagnostics)

        val fnBody = strictChunk.body.statements.first()
        val ifStmt = (fnBody as io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration)
            .body!!.statements.first() as IfStatement
        assertEquals(251, ifStmt.causes.size, "Expected 1 if + 249 elseif + 1 else = 251 causes")

        val pass1 = AST2Lua().asCode(strictChunk)
        val chunk2 = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(pass1)
        val pass2 = AST2Lua().asCode(chunk2)
        assertEquals(pass1, pass2, "250-branch if/elseif/else chain must be AST2Lua idempotent")
    }

    @Test
    fun pathological500EntryTable150ChainedCallsAnd50LevelNestedParensTables() {
        // 1) 500-entry table constructor (mix of record, bracket, and array fields)
        val tableSource = buildString {
            appendLine("local bigTable = {")
            for (i in 1..500) {
                when (i % 3) {
                    0 -> appendLine("  k_$i = $i,")
                    1 -> appendLine("  [\"key_$i\"] = ${i * 10},")
                    else -> appendLine("  $i,")
                }
            }
            appendLine("}")
            appendLine("return bigTable")
        }
        val tableChunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(tableSource)
        val tableRec = LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(tableSource)
        assertEquals(emptyList(), tableRec.recoveryDiagnostics)
        val tableDecl = tableChunk.body.statements.first() as LocalStatement
        val tableExpr = tableDecl.variables.first() as TableConstructorExpression
        assertEquals(500, tableExpr.fields.size, "Expected 500 table fields")
        assertIdempotent(LuaVersion.LUA_5_4, tableSource, "500-entry table")

        // 2) 150-element chained method calls: x:m1():m2():...:m150()
        val chainSource = buildString {
            append("local res = x")
            for (i in 1..150) {
                append(":m$i($i)")
            }
            append("\nreturn res\n")
        }
        val chainRec = LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(chainSource)
        assertEquals(emptyList(), chainRec.recoveryDiagnostics)
        assertIdempotent(LuaVersion.LUA_5_4, chainSource, "150-element chained calls")

        // 3) 50-level nested parentheses (both plain grouping and alternating precedence)
        val nestedPlainParens = "local p = " + "(".repeat(50) + "42" + ")".repeat(50) + "\nreturn p\n"
        val nestedExprParens = buildString {
            append("local e = ")
            append("(".repeat(50))
            append("1")
            for (i in 1..50) {
                val op = if (i % 2 == 0) " * " else " + "
                append("$op$i)")
            }
            append("\nreturn e\n")
        }
        assertEquals(emptyList(), LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(nestedPlainParens).recoveryDiagnostics)
        assertEquals(emptyList(), LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(nestedExprParens).recoveryDiagnostics)
        assertIdempotent(LuaVersion.LUA_5_4, nestedPlainParens, "50-level nested plain parens")
        assertIdempotent(LuaVersion.LUA_5_4, nestedExprParens, "50-level nested expr parens")

        // 4) 50-level nested table constructors
        val nestedTables = "local t = " + "{ a = ".repeat(50) + "1" + " }".repeat(50) + "\nreturn t\n"
        assertEquals(emptyList(), LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(nestedTables).recoveryDiagnostics)
        assertIdempotent(LuaVersion.LUA_5_4, nestedTables, "50-level nested tables")
    }

    @Test
    fun pathological50KbLongStringAndUtf8CjkEmojiMultilinePositionAccuracy() {
        // Build a 50 KB+ multi-line level-5 long string containing CJK, emoji, and false closers ]====]
        val payloadLine = "中文数据_🚀🔥_alpha_0123456789_]====]_payload_end" // 46 UTF-16 chars per line
        val longStringInnerLines = 1_100 // ~51 KB
        val longStringLiteral = buildString(longStringInnerLines * (payloadLine.length + 1) + 20) {
            append("[=====[\n")
            repeat(longStringInnerLines) {
                append(payloadLine).append('\n')
            }
            append("tail_marker]=====]")
        }
        assertTrue(longStringLiteral.toByteArray(StandardCharsets.UTF_8).size >= 50_000, "Expected >= 50 KB long string")

        // Line layout (1-based):
        // L1: -- 头部注释 🚀🔥 中文
        // L2: --- 文档注释 第一行 🌟
        // L3: --- 文档注释 第二行 中文
        // L4: --[[ 块注释 行一 🎉
        // L5: 块注释 行二 中文 ]]
        // L6: local emoji = "你好世界🌍✨"
        // L7: local big = [=====[
        // L8 .. L(7 + longStringInnerLines): payloadLine
        // L(8 + longStringInnerLines): tail_marker]=====]
        // L(9 + longStringInnerLines):     local afterBig = "结尾💡"
        // L(10 + longStringInnerLines): return big, emoji, afterBig
        val lineAfterLongString = 9 + longStringInnerLines
        val returnLine = 10 + longStringInnerLines

        val source = buildString {
            append("-- 头部注释 🚀🔥 中文\n")                       // L1
            append("--- 文档注释 第一行 🌟\n")                     // L2
            append("--- 文档注释 第二行 中文\n")                   // L3
            append("--[[ 块注释 行一 🎉\n")                        // L4
            append("块注释 行二 中文 ]]\n")                        // L5
            append("local emoji = \"你好世界🌍✨\"\n")              // L6
            append("local big = ").append(longStringLiteral).append('\n') // L7 .. L(8 + N)
            append("    local afterBig = \"结尾💡\"\n")            // L(9 + N)
            append("return big, emoji, afterBig\n")               // L(10 + N)
        }

        // Verify exact lexer line/column on key tokens after multibyte & 50 KB long string
        val lexer = LuaLexer(source, supportAndroLuaKeywords = false)
        var seenAfterBigNamePos: Position? = null
        var seenReturnPos: Position? = null
        while (true) {
            val tok = lexer.nextToken()
            if (tok == LuaTokenTypes.EOF) break
            if (seenAfterBigNamePos == null && tok == LuaTokenTypes.NAME && lexer.tokenText.toString() == "afterBig") {
                seenAfterBigNamePos = Position(lexer.tokenLine, lexer.tokenColumn + 1)
            } else if (tok == LuaTokenTypes.RETURN) {
                seenReturnPos = Position(lexer.tokenLine, lexer.tokenColumn + 1)
            }
        }
        // "    local afterBig = ..." => "    local " is 10 chars, so `afterBig` starts at column 11
        assertEquals(Position(lineAfterLongString, 11), seenAfterBigNamePos, "Exact lexer Position of afterBig after 50KB long string")
        assertEquals(Position(returnLine, 1), seenReturnPos, "Exact lexer Position of return after multibyte string")

        // Verify AST node Positions in strict & recovery mode
        val strictChunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
        val recoveryRes = LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(source)
        assertEquals(emptyList(), recoveryRes.recoveryDiagnostics)

        val locals = strictChunk.body.statements.filterIsInstance<LocalStatement>()
        assertEquals(3, locals.size)

        val emojiLocal = locals[0]
        assertEquals(Position(6, 1), emojiLocal.range.start, "emoji local start position")
        val emojiConst = emojiLocal.variables.first() as ConstantNode
        assertEquals("你好世界🌍✨", emojiConst.stringOf(), "UTF-8 CJK + emoji string decoding")
        // `local emoji = ` is 14 chars, `"你好世界🌍✨"` is 1 + 4 + 2 (🌍 surrogate pair) + 1 (✨ BMP) + 1 = 9 UTF-16 code units
        assertEquals(Position(6, 15), emojiConst.range.start, "emoji string literal start")
        assertEquals(Position(6, 24), emojiConst.range.end, "emoji string literal end")

        val bigLocal = locals[1]
        assertEquals(Position(7, 1), bigLocal.range.start, "big local start position")
        val bigConst = bigLocal.variables.first() as ConstantNode
        assertEquals(Position(7, 13), bigConst.range.start, "50 KB long string start position")
        assertEquals(Position(8 + longStringInnerLines, "tail_marker]=====]".length + 1), bigConst.range.end, "50 KB long string end position")

        val afterBigLocal = locals[2]
        assertEquals(Position(lineAfterLongString, 5), afterBigLocal.range.start, "afterBig local start position")
        assertEquals(Position(lineAfterLongString, 11), afterBigLocal.init.first().range.start, "afterBig identifier start position")

        val retStmt = strictChunk.body.returnStatement!!
        assertEquals(Position(returnLine, 1), retStmt.range.start, "return statement start position")

        // Verify AST2Lua idempotency on the 50 KB + UTF-8 CJK/emoji file
        assertIdempotent(LuaVersion.LUA_5_4, source, "50 KB long string + UTF-8 CJK/emoji")
    }

    // =========================================================================
    // Helpers & Corpus Manifests
    // =========================================================================

    private data class CorpusEntry(
        val label: String,
        val resourcePath: String,
        val version: LuaVersion,
    )

    private fun buildAllStrictCorpusEntries(): List<CorpusEntry> = buildList {
        // 1. Official Lua 5.3 (28 files)
        for (f in LUA53_FILES) {
            add(CorpusEntry("lua53/$f", "/parser/upstream/lua53/$f", LuaVersion.LUA_5_3))
        }
        // 2. Official Lua 5.4 (33 files)
        for (f in LUA54_FILES) {
            add(CorpusEntry("lua54/$f", "/parser/upstream/lua54/$f", LuaVersion.LUA_5_4))
        }
        // 3. AndroLua+ real scripts (23 strict-valid .lua files; ftp.lua intentionally uses reserved `default`)
        for (f in ANDROLUA_STRICT_FILES) {
            add(CorpusEntry("androlua/$f", "/parser/upstream/androlua/lua/$f", LuaVersion.ANDROLUA_5_3))
        }
        // 4. Real-world libraries (24 standard Lua 5.3 + 1 ALua+ compound_operators.lua = 25 files)
        for (f in REALWORLD_LUA53_FILES) {
            add(CorpusEntry("realworld/$f", "/parser/upstream/realworld/$f", LuaVersion.LUA_5_3))
        }
        add(
            CorpusEntry(
                "realworld/luacheck/compound_operators.lua",
                "/parser/upstream/realworld/luacheck/compound_operators.lua",
                LuaVersion.ANDROLUA_5_3
            )
        )
        // 5. EmmyLua std (11) + LuaLS meta (8) + LuaLS edge (6) = 25 files
        for (f in EMMYLUA_STD_FILES) {
            add(CorpusEntry("emmylua/std/$f", "/parser/upstream/emmylua/std/$f", LuaVersion.LUA_5_4))
        }
        for (f in LUALS_META_FILES) {
            add(CorpusEntry("emmylua/luals-meta/$f", "/parser/upstream/emmylua/luals-meta/$f", LuaVersion.LUA_5_4))
        }
        for (f in LUALS_EDGE_FILES) {
            add(CorpusEntry("emmylua/luals-edge/$f", "/parser/upstream/emmylua/luals-edge/$f", LuaVersion.LUA_5_4))
        }
        // 6. ALua+ corpus (8 .lua files)
        for (f in ALUA_PLUS_CORPUS_LUA_FILES) {
            add(CorpusEntry("alua-plus-corpus/$f", "/integration/alua-plus-corpus/$f", LuaVersion.ANDROLUA_5_3))
        }
        // 7. ALua+ advanced corpus (8 .lua files)
        for (f in ALUA_PLUS_ADVANCED_LUA_FILES) {
            add(CorpusEntry("alua-plus-advanced/$f", "/integration/alua-plus-advanced/$f", LuaVersion.ANDROLUA_5_3))
        }
    }

    private fun assertIdempotent(version: LuaVersion, source: String, label: String) {
        val chunk1 = LuaParser(version, errorRecovery = false).parse(source)
        val pass1 = AST2Lua().asCode(chunk1)
        val chunk2 = LuaParser(version, errorRecovery = false).parse(pass1)
        val pass2 = AST2Lua().asCode(chunk2)
        assertEquals(pass1, pass2, "AST2Lua idempotency failed for $label: ${describeFirstDiff(pass1, pass2)}")
    }

    private fun lexAllTokens(source: String): Int {
        val lexer = LuaLexer(source, supportAndroLuaKeywords = true)
        var count = 0
        while (lexer.nextToken() != LuaTokenTypes.EOF) {
            count++
        }
        return count
    }

    private inline fun medianMs(runs: Int, block: () -> Unit): Double {
        val times = DoubleArray(runs)
        for (i in 0 until runs) {
            val t0 = System.nanoTime()
            block()
            times[i] = (System.nanoTime() - t0) / 1_000_000.0
        }
        times.sort()
        return times[runs / 2]
    }

    private fun ratio(num: Double, den: Double): Double = num / maxOf(den, 0.01)

    private fun fmt(v: Double): String = "%.2f".format(v)

    private fun synthesizeRealisticAluaFile(targetLines: Int): String {
        val sb = StringBuilder(targetLines * 44)
        sb.appendLine("---@class SyntheticModule @Generated realistic ALua+ module for scaling benchmark")
        sb.appendLine("---@field version string Semantic version tag")
        sb.appendLine("local M = { version = \"1.0.0\", items = {}, metrics = { processed = 0, skipped = 0 } }")
        sb.appendLine()

        var blockIdx = 0
        var lineCount = 4
        while (lineCount < targetLines) {
            blockIdx++
            sb.appendLine("---@param input integer Primary numeric payload for batch handler #$blockIdx")
            sb.appendLine("---@param label string Descriptive identifier tag for audit logging")
            sb.appendLine("---@return table result Structured record stored in M.items")
            sb.appendLine("function M.process_record_handler_$blockIdx(input, label)")
            sb.appendLine("  local accumulator = (input + $blockIdx) * 2 - (input & 7)")
            sb.appendLine("  local config = { id = $blockIdx, name = label, tags = { \"alpha\", \"beta\", \"gamma\" }, active = true }")
            sb.appendLine("  defer release_handler_resources_$blockIdx(config, accumulator)")
            sb.appendLine("  for step_index = 1, 8, 2 do")
            sb.appendLine("    accumulator += step_index * 3 + (step_index << 1)")
            sb.appendLine("    when accumulator > 100 accumulator -= 10 else accumulator += 1")
            sb.appendLine("  end")
            sb.appendLine("  switch (accumulator & 3) do")
            sb.appendLine("    case 0 then")
            sb.appendLine("      config.category = \"bucket_zero_\" .. tostring(accumulator)")
            sb.appendLine("    case 1, 2 then")
            sb.appendLine("      config.category = \"bucket_middle_\" .. tostring(accumulator)")
            sb.appendLine("    default")
            sb.appendLine("      config.category = \"bucket_fallback_\" .. tostring(accumulator)")
            sb.appendLine("  end")
            sb.appendLine("  if accumulator > 50 then")
            sb.appendLine("    config.weighted_score = ((accumulator << 1) | 1) + $blockIdx")
            sb.appendLine("  elseif accumulator > 20 then")
            sb.appendLine("    config.weighted_score = (accumulator // 2) + (accumulator % 5)")
            sb.appendLine("  else")
            sb.appendLine("    config.weighted_score = -accumulator")
            sb.appendLine("  end")
            sb.appendLine("  -- Persist computed configuration record into module registry table")
            sb.appendLine("  M.items[$blockIdx] = config")
            sb.appendLine("  return config")
            sb.appendLine("end")
            sb.appendLine()
            lineCount += 31
        }
        sb.appendLine("return M")
        return sb.toString()
    }

    private fun describeFirstDiff(a: String, b: String): String {
        val minLen = minOf(a.length, b.length)
        var line = 1
        var col = 1
        for (i in 0 until minLen) {
            if (a[i] != b[i]) {
                val snippetA = a.substring(maxOf(0, i - 25), minOf(a.length, i + 40)).replace("\n", "\\n").replace("\r", "\\r")
                val snippetB = b.substring(maxOf(0, i - 25), minOf(b.length, i + 40)).replace("\n", "\\n").replace("\r", "\\r")
                return "first diff at offset=$i (L$line:C$col), len1=${a.length}, len2=${b.length} | pass1='$snippetA' vs pass2='$snippetB'"
            }
            if (a[i] == '\n') {
                line++
                col = 1
            } else {
                col++
            }
        }
        val tailA = a.substring(maxOf(0, minLen - 30)).replace("\n", "\\n").replace("\r", "\\r")
        val tailB = b.substring(maxOf(0, minLen - 30)).replace("\n", "\\n").replace("\r", "\\r")
        return "length diff len1=${a.length}, len2=${b.length} | tail1='$tailA' vs tail2='$tailB'"
    }

    private fun loadResource(path: String): String {
        val stream = checkNotNull(javaClass.getResourceAsStream(path)) {
            "Missing corpus resource: $path"
        }
        return stream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
    }

    private companion object {
        val LUA53_FILES = listOf(
            "all.lua", "api.lua", "attrib.lua", "big.lua", "bitwise.lua", "calls.lua",
            "closure.lua", "code.lua", "constructs.lua", "coroutine.lua", "db.lua",
            "errors.lua", "events.lua", "files.lua", "gc.lua", "goto.lua", "literals.lua",
            "locals.lua", "main.lua", "math.lua", "nextvar.lua", "pm.lua", "sort.lua",
            "strings.lua", "tpack.lua", "utf8.lua", "vararg.lua", "verybig.lua",
        )

        val LUA54_FILES = listOf(
            "all.lua", "api.lua", "attrib.lua", "big.lua", "bitwise.lua", "bwcoercion.lua",
            "calls.lua", "closure.lua", "code.lua", "constructs.lua", "coroutine.lua",
            "cstack.lua", "db.lua", "errors.lua", "events.lua", "files.lua", "gc.lua",
            "gengc.lua", "goto.lua", "heavy.lua", "literals.lua", "locals.lua", "main.lua",
            "math.lua", "nextvar.lua", "pm.lua", "sort.lua", "strings.lua", "tpack.lua",
            "tracegc.lua", "utf8.lua", "vararg.lua", "verybig.lua",
        )

        val ANDROLUA_STRICT_FILES = listOf(
            "autotheme.lua", "base64.lua", "bin.lua", "check.lua", "console.lua",
            "hex.lua", "http.lua", "import.lua", "json.lua", "layouthelper-loadlayout2.lua",
            "layouthelper-main.lua", "layouthelper-xml2table.lua", "loadbitmap.lua",
            "loadlayout.lua", "loadmenu.lua", "logcat.lua", "options.lua", "permission.lua",
            "smtp.lua", "socket-url.lua", "su.lua", "test.lua", "xml.lua",
        )

        val REALWORLD_LUA53_FILES = listOf(
            "penlight/class.lua",
            "penlight/tablex.lua",
            "penlight/stringx.lua",
            "penlight/stringx_spec.lua",
            "penlight/pretty.lua",
            "penlight/path.lua",
            "penlight/lexer.lua",
            "penlight/template.lua",
            "penlight/List.lua",
            "penlight/Date.lua",
            "penlight/xml.lua",
            "penlight/xml_spec.lua",
            "luacheck/parser.lua",
            "luacheck/lexer.lua",
            "luacheck/resolve_locals.lua",
            "luacheck/linearize.lua",
            "luacheck/filter.lua",
            "ecosystem/inspect.lua",
            "ecosystem/serpent.lua",
            "ecosystem/dkjson.lua",
            "ecosystem/lume.lua",
            "ecosystem/classic.lua",
            "ecosystem/middleclass.lua",
            "ecosystem/middleclass_metamethods_53.lua",
        )

        val EMMYLUA_STD_FILES = listOf(
            "builtin.lua", "coroutine.lua", "debug.lua", "global.lua", "io.lua",
            "math.lua", "os.lua", "package.lua", "string.lua", "table.lua", "utf8.lua",
        )

        val LUALS_META_FILES = listOf(
            "basic.lua", "builtin.lua", "debug.lua", "io.lua",
            "math.lua", "string.lua", "table.lua", "utf8.lua",
        )

        val LUALS_EDGE_FILES = listOf(
            "luals.lua", "parser-cats.lua", "parser-grammar.lua",
            "tools-inspect.lua", "tools-json.lua", "tools-uri.lua",
        )

        val ALUA_PLUS_CORPUS_LUA_FILES = listOf(
            "init.lua",
            "main.lua",
            "mods/models.lua",
            "mods/alua_syntax_showcase.lua",
            "mods/luajava_interop.lua",
            "mods/async_and_http.lua",
            "mods/adapter_and_dialog.lua",
            "mods/dex_plugin_usage.lua",
        )

        val ALUA_PLUS_ADVANCED_LUA_FILES = listOf(
            "init.lua",
            "main.lua",
            "mods/canvas_drawable.lua",
            "mods/animator_and_gestures.lua",
            "mods/storage_and_sqlite.lua",
            "mods/service_and_broadcast.lua",
            "mods/webview_and_js_bridge.lua",
            "mods/binary_and_bitops.lua",
        )
    }
}
