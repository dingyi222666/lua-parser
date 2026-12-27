package parser

import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.*
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.source.AST2Lua
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 9 TDD & regression suite covering:
 *  1. Cross-line-ending equivalence across LF (`\n`), CRLF (`\r\n`), and UTF-8 BOM + CRLF
 *     (`\uFEFF` + `\r\n`) over 29 diverse real-world & upstream corpus files plus synthetic edge cases:
 *       - Exact node-by-node `Position` (start/end line & column) parity
 *       - Zero spurious recovery diagnostics
 *       - Byte-for-byte identical `AST2Lua` formatted output + clean round-trip
 *       - Identical `SemanticPipeline` declaration names & diagnostic counts
 *  2. Contextual ALua+ keywords (`lambda`, `default`, `when`, `case`, `switch`, `continue`) in
 *     unambiguous non-keyword positions (member names after `.`/`:`, function names, table literal keys)
 *     under `ANDROLUA_5_3`, including upstream `lume.lua:546` (`function lume.lambda(str)`), while
 *     keeping `local default = {` (`ftp.lua:217`) reserved in `ANDROLUA_5_3`.
 *  3. Edge-case Lua 5.3/5.4 grammar & lexer audit:
 *       - Hexadecimal floats (`0x0p0`, `0x1.fp+3`, `0x.8p-1`, `0X1.0P0`, `0x1p-1074`, `0x0p+1024`)
 *       - Nested long brackets (`[=[ a [==[ b ]==] c ]=]`, `--[=[ comment ]=]`)
 *       - Lua 5.4 `goto` / `::label::` trailing block rules, empty statements `;;;`, and
 *         `<const>` / `<close>` with inline comments (`local x --[[c]] <const> = 1`)
 *       - UTF-8 BOM + `#!` shebang on line 1 (`\uFEFF#!/usr/bin/env lua\n...` and `\r\n`)
 */
class CrossLineEndingAndEdgeSyntaxTddTest {

    private data class CorpusTarget(
        val label: String,
        val resourcePath: String,
        val version: LuaVersion,
    )

    private val corpusTargets = listOf(
        // ALua+ project corpus & .aly layouts
        CorpusTarget("alua-corpus/main.lua", "/integration/alua-plus-corpus/main.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-corpus/alua_syntax_showcase.lua", "/integration/alua-plus-corpus/mods/alua_syntax_showcase.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-corpus/main_home.aly", "/integration/alua-plus-corpus/layout/main_home.aly", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-corpus/luajava_interop.lua", "/integration/alua-plus-corpus/mods/luajava_interop.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-corpus/async_and_http.lua", "/integration/alua-plus-corpus/mods/async_and_http.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-corpus/models.lua", "/integration/alua-plus-corpus/mods/models.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-advanced/main.lua", "/integration/alua-plus-advanced/main.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-advanced/player_overlay.aly", "/integration/alua-plus-advanced/layout/player_overlay.aly", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("alua-advanced/binary_and_bitops.lua", "/integration/alua-plus-advanced/mods/binary_and_bitops.lua", LuaVersion.ANDROLUA_5_3),
        // Official Lua 5.3 suite
        CorpusTarget("lua53/strings.lua", "/parser/upstream/lua53/strings.lua", LuaVersion.LUA_5_3),
        CorpusTarget("lua53/literals.lua", "/parser/upstream/lua53/literals.lua", LuaVersion.LUA_5_3),
        CorpusTarget("lua53/goto.lua", "/parser/upstream/lua53/goto.lua", LuaVersion.LUA_5_3),
        CorpusTarget("lua53/constructs.lua", "/parser/upstream/lua53/constructs.lua", LuaVersion.LUA_5_3),
        // Official Lua 5.4 suite
        CorpusTarget("lua54/attrib.lua", "/parser/upstream/lua54/attrib.lua", LuaVersion.LUA_5_4),
        CorpusTarget("lua54/strings.lua", "/parser/upstream/lua54/strings.lua", LuaVersion.LUA_5_4),
        CorpusTarget("lua54/goto.lua", "/parser/upstream/lua54/goto.lua", LuaVersion.LUA_5_4),
        CorpusTarget("lua54/literals.lua", "/parser/upstream/lua54/literals.lua", LuaVersion.LUA_5_4),
        // Real-world libraries (Penlight, Ecosystem, Luacheck)
        CorpusTarget("penlight/stringx.lua", "/parser/upstream/realworld/penlight/stringx.lua", LuaVersion.LUA_5_3),
        CorpusTarget("penlight/lexer.lua", "/parser/upstream/realworld/penlight/lexer.lua", LuaVersion.LUA_5_3),
        CorpusTarget("penlight/xml.lua", "/parser/upstream/realworld/penlight/xml.lua", LuaVersion.LUA_5_3),
        CorpusTarget("ecosystem/lume.lua (LUA_5_3)", "/parser/upstream/realworld/ecosystem/lume.lua", LuaVersion.LUA_5_3),
        CorpusTarget("ecosystem/dkjson.lua", "/parser/upstream/realworld/ecosystem/dkjson.lua", LuaVersion.LUA_5_3),
        CorpusTarget("luacheck/compound_operators.lua", "/parser/upstream/realworld/luacheck/compound_operators.lua", LuaVersion.ANDROLUA_5_3),
        // EmmyLua std & LuaLS meta stubs (dense doc comments)
        CorpusTarget("emmylua/std/string.lua", "/parser/upstream/emmylua/std/string.lua", LuaVersion.LUA_5_4),
        CorpusTarget("emmylua/std/builtin.lua", "/parser/upstream/emmylua/std/builtin.lua", LuaVersion.LUA_5_4),
        CorpusTarget("luals-meta/string.lua", "/parser/upstream/emmylua/luals-meta/string.lua", LuaVersion.LUA_5_4),
        // Upstream AndroLua+ real scripts & .aly layout
        CorpusTarget("androlua/import.lua", "/parser/upstream/androlua/lua/import.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("androlua/loadlayout.lua", "/parser/upstream/androlua/lua/loadlayout.lua", LuaVersion.ANDROLUA_5_3),
        CorpusTarget("androlua/project-layout.aly", "/parser/upstream/androlua/aly/project-layout.aly", LuaVersion.ANDROLUA_5_3),
    )

    // =========================================================================
    // 1. Cross-Line-Ending (LF vs CRLF vs UTF-8 BOM + CRLF) Equivalence
    // =========================================================================

    @Test
    fun corpusFilesAreEquivalentAcrossLfCrlfAndBomCrlf() {
        assertTrue(corpusTargets.size >= 25, "Expected at least 25 diverse corpus targets, got ${corpusTargets.size}")
        for (target in corpusTargets) {
            val raw = loadResource(target.resourcePath)
            assertTripleEncodingEquivalence(target.label, raw, target.version)
        }
    }

    @Test
    fun syntheticMultilineLongStringsShebangAndDocCommentsAreEquivalentAcrossLfCrlfAndBomCrlf() {
        val syntheticCases = listOf(
            Triple(
                "shebang + EmmyLua doc comment + long strings + escaped newline + trailing comment",
                """
                #!/usr/bin/env lua
                --- Multi-line EmmyLua doc comment
                ---@param name string
                ---@return string
                local function greet(name)
                    local banner = [[
                Hello from line 1
                Hello from line 2
                ]]
                    local nested = [=[
                outer [==[
                inner
                ]==] tail
                ]=]
                    local escaped = "line1\
                line2\z
                    continued"
                    --[=[
                    multi-line block comment
                    spanning two lines
                    ]=]
                    return banner .. nested .. escaped .. name
                end
                -- trailing EOF comment
                """.trimIndent(),
                LuaVersion.LUA_5_4,
            ),
            Triple(
                "file ending with return and trailing comment",
                "local x = 1\nreturn x -- trailing return comment\n",
                LuaVersion.LUA_5_3,
            ),
            Triple(
                "file ending with multi-line doc comment",
                "local x = 1\n---@class Tail\n---@field id integer\n",
                LuaVersion.LUA_5_4,
            ),
            Triple(
                "file ending with multi-line block comment",
                "local x = 1\n--[[line 1\nline 2]]",
                LuaVersion.LUA_5_3,
            ),
            Triple(
                "shebang only file",
                "#!/usr/bin/env lua\n",
                LuaVersion.LUA_5_3,
            ),
            Triple(
                "first-line hash comment without bang",
                "# first line hash comment\nlocal v = 42\nreturn v\n",
                LuaVersion.LUA_5_4,
            ),
            Triple(
                "ALua+ switch/when/lambda/compound with doc comments",
                """
                #!/usr/bin/env luajit
                ---@param mode integer
                ---@return integer
                local function dispatch(mode)
                    local acc = 0
                    switch mode do
                        case 1, 2 then
                            acc += 10
                        default
                            acc += 1
                    end
                    when acc > 5 acc *= 2 else acc += 3
                    local fn = lambda(v) => v + acc
                    return fn(mode)
                end
                return dispatch(1)
                """.trimIndent(),
                LuaVersion.ANDROLUA_5_3,
            ),
        )

        for ((label, source, version) in syntheticCases) {
            assertTripleEncodingEquivalence(label, source, version)
        }
    }

    // =========================================================================
    // 2. Contextual ALua+ Keywords in Unambiguous Member / Table-Key Positions
    // =========================================================================

    @Test
    fun androLuaAcceptsContextualKeywordsInMemberFunctionNameAndTableKeyPositions() {
        val source = """
            local lume = {}
            function lume.lambda(str)
                return str
            end
            function lume:when(cond)
                return self, cond
            end
            function lume.default()
                return 0
            end
            function lume.case(x)
                return x
            end
            function lume.switch(x)
                return x
            end
            function lume.continue(x)
                return x
            end

            local cfg = {
                default = 1,
                case = 2,
                lambda = lume.lambda,
                when = true,
                switch = false,
                continue = 3,
            }

            local a = cfg.default + cfg.case + cfg.continue
            local b = lume.lambda("x -> x + 1")
            local c, d = lume:when(cfg.when)
            local e = lume.switch(cfg.switch)
            cfg.default = a
            return a, b, c, d, e
        """.trimIndent()

        // Strict parse in ANDROLUA_5_3
        val strict = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)

        // Recovery parse produces 0 diagnostics
        val recovered = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parseWithDiagnostics(source)
        assertEquals(
            emptyList(),
            recovered.recoveryDiagnostics,
            "Expected 0 recovery diagnostics for contextual ALua+ member/key usage"
        )

        // Verify member names & table keys are preserved in AST
        val fnNames = strict.body.statements.filterIsInstance<FunctionDeclaration>()
            .map { (assertIs<MemberExpression>(it.identifier)).identifier.name }
        assertEquals(listOf("lambda", "when", "default", "case", "switch", "continue"), fnNames)

        val cfgLocal = strict.body.statements.filterIsInstance<LocalStatement>()
            .first { it.init.firstOrNull()?.name == "cfg" }
        val cfgTable = assertIs<TableConstructorExpression>(cfgLocal.variables.single())
        val keyNames = cfgTable.fields.map { (assertIs<TableKeyString>(it).key as Identifier).name }
        assertEquals(listOf("default", "case", "lambda", "when", "switch", "continue"), keyNames)

        // AST2Lua round-trip & semantic analysis & LF/CRLF/BOM+CRLF equivalence
        assertTripleEncodingEquivalence("contextual-alua-keywords", source, LuaVersion.ANDROLUA_5_3)
    }

    @Test
    fun tableLiteralStillParsesLambdaExpressionsAlongsideContextualLambdaKey() {
        val source = """
            local t = {
                lambda = function(x) return x end,
                lambda x -> x + 1,
                lambda(a, b) => a + b,
                lambda => 42,
                lambda: 99,
            }
            return t
        """.trimIndent()

        val chunk = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)
        val localStmt = chunk.firstStatement<LocalStatement>()
        val table = assertIs<TableConstructorExpression>(localStmt.variables.single())
        assertEquals(5, table.fields.size)

        val firstField = assertIs<TableKeyString>(table.fields[0])
        assertEquals("lambda", assertIs<Identifier>(firstField.key).name)
        assertIs<FunctionDeclaration>(firstField.value)

        for (idx in 1..4) {
            assertIs<LambdaDeclaration>(
                table.fields[idx].value,
                "Field #$idx in table literal should remain a LambdaDeclaration"
            )
        }
    }

    @Test
    fun upstreamLumeLuaParsesCleanlyInAndroLua53StrictRecoveryAndSemantic() {
        val raw = loadResource("/parser/upstream/realworld/ecosystem/lume.lua")
        assertTripleEncodingEquivalence("ecosystem/lume.lua (ANDROLUA_5_3)", raw, LuaVersion.ANDROLUA_5_3)
    }

    @Test
    fun defaultRemainsReservedInVariablePositionInAndroLua53AndIncompleteMemberAcrossNewlineStillRecovers() {
        // Real AndroLua+ C lexer reserves `default`, so `local default = {` rejects in strict ANDROLUA_5_3
        assertFailsWith<IllegalStateException>("local default = {} must remain rejected in strict ANDROLUA_5_3") {
            LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse("local default = { path = '/' }")
        }

        // Inside a switch, incomplete `obj.\ndefault` must NOT swallow `default` as a member name
        val switchRecoverySource = """
            switch mode do
                case 1 then
                    obj.
                default
                    fallback()
            end
        """.trimIndent()
        val recovered = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true)
            .parseWithDiagnostics(switchRecoverySource)
        val switchStmt = recovered.chunk.body.statements.filterIsInstance<SwitchStatement>().single()
        assertEquals(2, switchStmt.causes.size, "default clause must survive incomplete obj. before newline")
        assertIs<CaseCause>(switchStmt.causes[0])
        assertIs<DefaultCause>(switchStmt.causes[1])
        assertTrue(
            recovered.recoveryDiagnostics.any { it.message.contains("<name> expected") },
            "Expected <name> expected diagnostic for incomplete obj. before default"
        )
    }

    // =========================================================================
    // 3. Edge-Case Lua 5.3/5.4 Grammar & Lexer Audit
    // =========================================================================

    @Test
    fun hexadecimalFloatsLexParseEvaluateAndRoundTrip() {
        val hexFloats = listOf(
            "0x0p0" to 0.0f,
            "0x1.fp+3" to 15.5f,
            "0x.8p-1" to 0.25f,
            "0X1.0P0" to 1.0f,
            "0x1p-1074" to 0.0f,
            "0x0p+1024" to 0.0f,
            "0x1.p0" to 1.0f,
            "0x1.8" to 1.5f,
        )

        for ((lexeme, expectedFloat) in hexFloats) {
            val lexer = LuaLexer(lexeme)
            assertEquals(LuaTokenTypes.NUMBER, lexer.nextToken(), "Expected NUMBER token for $lexeme")
            assertEquals(lexeme, lexer.tokenText.toString(), "Expected full lexeme for $lexeme")
            assertEquals(LuaTokenTypes.EOF, lexer.nextToken(), "Expected EOF after $lexeme")

            for (version in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4, LuaVersion.ANDROLUA_5_3)) {
                val chunk = LuaParser(version, errorRecovery = false).parse("return $lexeme")
                val constant = assertIs<ConstantNode>(chunk.returnExpression())
                assertEquals(ConstantNode.TYPE.FLOAT, constant.constantType, "[$version] $lexeme must be FLOAT")
                assertEquals(lexeme, constant.rawValue.toString(), "[$version] rawValue for $lexeme")
                assertFalse(constant.floatOf().isNaN(), "[$version] floatOf() must not be NaN for $lexeme")
                assertEquals(expectedFloat, constant.floatOf(), "[$version] floatOf() mismatch for $lexeme")

                val printed = AST2Lua().asCode(chunk)
                val reparsed = LuaParser(version, errorRecovery = false).parse(printed)
                assertEquals(renderShape(chunk), renderShape(reparsed), "[$version] round-trip for $lexeme")
            }
        }

        // Invalid hex float forms must lex as BAD_CHARACTER and fail strict parse
        for (malformed in listOf("0x.", "0x1p", "0x1p+", "0x1p-")) {
            val lexer = LuaLexer(malformed)
            assertEquals(LuaTokenTypes.BAD_CHARACTER, lexer.nextToken(), "Expected BAD_CHARACTER for $malformed")
            assertFailsWith<IllegalStateException>("Expected strict rejection for $malformed") {
                LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse("return $malformed")
            }
        }
    }

    @Test
    fun nestedLongBracketsAndBlockCommentsLexParseAndRoundTrip() {
        val source = """
            local a = [=[ a [==[ b ]==] c ]=]
            --[=[ outer [==[ inner ]==] comment ]=]
            local b = [==[ x [=[ y ]=] ]] z ]==]
            --[= not a long comment, just a short comment
            local c = 1
            return a, b, c
        """.trimIndent()

        for (version in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4, LuaVersion.ANDROLUA_5_3)) {
            val chunk = LuaParser(version, errorRecovery = false).parse(source)
            val locals = chunk.body.statements.filterIsInstance<LocalStatement>()
            assertEquals(3, locals.size, "[$version] expected 3 local statements")
            assertEquals("[=[ a [==[ b ]==] c ]=]", assertIs<ConstantNode>(locals[0].variables.single()).rawValue)
            assertEquals("[==[ x [=[ y ]=] ]] z ]==]", assertIs<ConstantNode>(locals[1].variables.single()).rawValue)
            assertEquals("1", assertIs<ConstantNode>(locals[2].variables.single()).rawValue.toString())

            val comments = chunk.body.statements.filterIsInstance<CommentStatement>()
            assertEquals(2, comments.size, "[$version] expected 2 comments")
            assertEquals("--[=[ outer [==[ inner ]==] comment ]=]", comments[0].comment)
            assertTrue(comments[1].comment.startsWith("--[= not a long comment"))

            assertTripleEncodingEquivalence("nested-long-brackets-$version", source, version)
        }
    }

    @Test
    fun lua54GotoLabelTrailingBlockRulesEmptyStatementsAndAttributesWithComments() {
        // Valid Lua 5.4 trailing labels, empty statements, comments around attributes & labels
        val validLua54Cases = listOf(
            "empty statements only" to ";;;",
            "trailing label after local with empty statements" to """
                do
                    goto done
                    local x = 1
                    ::done:: ;;;
                end
            """.trimIndent(),
            "multiple trailing labels and comments after local" to """
                if ok then
                    goto l1
                    goto l2
                    local x = 10
                    ::l1:: ; ::l2:: ;;
                    -- trailing comment
                end
            """.trimIndent(),
            "same label in separate nested function is allowed in Lua 5.4" to """
                ::shared::
                local function inner()
                    ::shared::
                    goto shared
                end
                return inner
            """.trimIndent(),
            "inner label declared before outer label with same name is allowed in Lua 5.4" to """
                local function testG(a)
                    if a == 1 then
                        goto l1
                    elseif a == 4 then
                        goto l1
                        ::l1:: a = a + 1
                    end
                    do return a end
                    ::l1:: return "1"
                end
                return testG
            """.trimIndent(),
            "const and close attributes with inline block and line comments" to """
                local x --[[c]] <const> = 1
                local y --[[a]] < --[[b]] close --[[c]] > --[[d]] = open()
                local z -- comment before attribute
                <const> = x + 2
                local plain -- comment not followed by attribute
                local nextLocal = 3
                return x, y, z, plain, nextLocal
            """.trimIndent(),
            "goto and label with inline comments" to """
                goto --[[c1]] target
                local skipped = 1
                :: --[[c2]] target --[[c3]] :: ;;;
            """.trimIndent(),
        )

        for ((label, source) in validLua54Cases) {
            val chunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
            val recovered = LuaParser(LuaVersion.LUA_5_4, errorRecovery = true).parseWithDiagnostics(source)
            assertEquals(emptyList(), recovered.recoveryDiagnostics, "[$label] expected 0 recovery diagnostics")
            assertTripleEncodingEquivalence("lua54-$label", source, LuaVersion.LUA_5_4)
            assertNotNull(chunk)
        }

        // Verify attribute names parsed through inline comments
        val attrChunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(
            "local x --[[c]] <const> = 1\nlocal y --[[a]] < --[[b]] close --[[c]] > = open()"
        )
        val xAttr = assertIs<AttributeIdentifier>(assertIs<LocalStatement>(attrChunk.body.statements[0]).init.single())
        assertEquals("x", xAttr.name)
        assertEquals("const", xAttr.attributeName)
        val yAttr = assertIs<AttributeIdentifier>(assertIs<LocalStatement>(attrChunk.body.statements[1]).init.single())
        assertEquals("y", yAttr.name)
        assertEquals("close", yAttr.attributeName)

        // Lua 5.4 rejects redefining a label visible in an enclosing block, whereas Lua 5.3 permits shadowing
        val shadowedLabelSource = "::same:: do ::same:: goto same end"
        LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(shadowedLabelSource)
        assertFailsWith<IllegalStateException>("Lua 5.4 must reject redefining visible enclosing label") {
            LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(shadowedLabelSource)
        }

        // Jumping into a local's scope when an executable statement follows the label must reject in Lua 5.4
        assertFailsWith<IllegalStateException>("goto into local scope with following statement must reject") {
            LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(
                "do goto bad local x = 1 ::bad:: ;;; print(x) end"
            )
        }
        // Jumping over local to trailing label in repeat-until must reject (local is live in until condition)
        assertFailsWith<IllegalStateException>("goto over local to repeat-until tail must reject") {
            LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(
                "repeat goto cont local x = 1 ::cont:: ;;; until x == 1"
            )
        }
    }

    @Test
    fun utf8BomWithShebangOnLineOnePreservesExactPositionsAndAstAcrossLfAndCrlf() {
        val base = "#!/usr/bin/env lua\nlocal greeting = 'hello'\nreturn greeting\n"
        val bomLf = "\uFEFF$base"
        val bomCrlf = "\uFEFF${base.replace("\n", "\r\n")}"

        for (version in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4, LuaVersion.ANDROLUA_5_3)) {
            val lfChunk = LuaParser(version, errorRecovery = false).parse(base)
            val bomLfChunk = LuaParser(version, errorRecovery = false).parse(bomLf)
            val bomCrlfChunk = LuaParser(version, errorRecovery = false).parse(bomCrlf)

            val lfRanges = collectNodeRangeSnapshot(lfChunk)
            assertEquals(lfRanges, collectNodeRangeSnapshot(bomLfChunk), "[$version] BOM+LF range drift")
            assertEquals(lfRanges, collectNodeRangeSnapshot(bomCrlfChunk), "[$version] BOM+CRLF range drift")

            val shebang = assertIs<CommentStatement>(bomCrlfChunk.body.statements[0])
            assertEquals("#!/usr/bin/env lua", shebang.comment)
            assertEquals(Position(1, 1), shebang.range.start)
            assertEquals(Position(1, 19), shebang.range.end)

            val localStmt = assertIs<LocalStatement>(bomCrlfChunk.body.statements[1])
            assertEquals(Position(2, 1), localStmt.range.start)

            val printed = AST2Lua().asCode(lfChunk)
            assertEquals(printed, AST2Lua().asCode(bomLfChunk), "[$version] BOM+LF AST2Lua mismatch")
            assertEquals(printed, AST2Lua().asCode(bomCrlfChunk), "[$version] BOM+CRLF AST2Lua mismatch")
            assertTrue(printed.startsWith("#!/usr/bin/env lua\n"), "[$version] shebang must stay on line 1")
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun assertTripleEncodingEquivalence(label: String, rawSource: String, version: LuaVersion) {
        val lf = rawSource.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val crlf = lf.replace("\n", "\r\n")
        val bomCrlf = "\uFEFF$crlf"

        val variants = listOf("LF" to lf, "CRLF" to crlf, "BOM+CRLF" to bomCrlf)

        val strictChunks = variants.map { (enc, src) ->
            enc to LuaParser(version, errorRecovery = false).parse(src)
        }

        // 1. Zero recovery diagnostics across all 3 encodings
        for ((enc, src) in variants) {
            val recovered = LuaParser(version, errorRecovery = true).parseWithDiagnostics(src)
            assertEquals(
                emptyList(),
                recovered.recoveryDiagnostics.map { "L${it.range.start.line}:${it.range.start.column} ${it.message}" },
                "[$label][$enc] unexpected recovery diagnostics"
            )
        }

        // 2. Exact node-by-node Position (start/end line & column) parity
        val lfSnapshot = collectNodeRangeSnapshot(strictChunks[0].second)
        for (i in 1 until strictChunks.size) {
            val (enc, chunk) = strictChunks[i]
            val encSnapshot = collectNodeRangeSnapshot(chunk)
            assertEquals(
                lfSnapshot.size,
                encSnapshot.size,
                "[$label][$enc] AST node count mismatch vs LF"
            )
            for (idx in lfSnapshot.indices) {
                if (lfSnapshot[idx] != encSnapshot[idx]) {
                    assertEquals(
                        lfSnapshot[idx],
                        encSnapshot[idx],
                        "[$label][$enc] Position drift at AST node #$idx"
                    )
                }
            }
        }

        // 3. Identical AST2Lua formatted output + clean strict re-parse
        val printer = AST2Lua()
        val lfCode = printer.asCode(strictChunks[0].second)
        LuaParser(version, errorRecovery = false).parse(lfCode)
        for (i in 1 until strictChunks.size) {
            val (enc, chunk) = strictChunks[i]
            val encCode = printer.asCode(chunk)
            assertEquals(lfCode, encCode, "[$label][$enc] AST2Lua output differs from LF")
        }

        // 4. Identical SemanticPipeline declaration names & diagnostic counts/locations
        fun fmtRange(r: Range?): String =
            if (r == null) "null" else "${r.start.line}:${r.start.column}-${r.end.line}:${r.end.column}"

        val pipeline = SemanticPipeline()
        val lfSnapshotSemantic = pipeline.analyzeSnapshot(strictChunks[0].second)
        val lfDeclNames = lfSnapshotSemantic.binder.declarationIndex.declarations.map {
            "${it.kind}:${it.name}@${fmtRange(it.range)}"
        }
        val lfDiags = lfSnapshotSemantic.model.getDiagnostics().map {
            "${it.code}@${fmtRange(it.range)}"
        }
        for (i in 1 until strictChunks.size) {
            val (enc, chunk) = strictChunks[i]
            val encSnapshotSemantic = pipeline.analyzeSnapshot(chunk)
            val encDeclNames = encSnapshotSemantic.binder.declarationIndex.declarations.map {
                "${it.kind}:${it.name}@${fmtRange(it.range)}"
            }
            val encDiags = encSnapshotSemantic.model.getDiagnostics().map {
                "${it.code}@${fmtRange(it.range)}"
            }
            assertEquals(lfDeclNames, encDeclNames, "[$label][$enc] SemanticPipeline declarations differ from LF")
            assertEquals(lfDiags.size, encDiags.size, "[$label][$enc] SemanticPipeline diagnostic count differs from LF")
            assertEquals(lfDiags, encDiags, "[$label][$enc] SemanticPipeline diagnostic locations differ from LF")
        }
    }

    private fun collectNodeRangeSnapshot(chunk: ChunkNode): List<String> {
        val entries = mutableListOf<String>()
        val visitor = object : ASTVisitor<Unit> {
            private fun record(node: BaseASTNode) {
                val r = node.range
                entries += "${node::class.simpleName}@${r.start.line}:${r.start.column}-${r.end.line}:${r.end.column}"
            }

            override fun visitChunkNode(node: ChunkNode, value: Unit) {
                record(node)
                super.visitChunkNode(node, value)
            }

            override fun visitBlockNode(node: BlockNode, value: Unit) {
                record(node)
                super.visitBlockNode(node, value)
            }

            override fun visitStatementNode(node: StatementNode, value: Unit) {
                record(node)
                super.visitStatementNode(node, value)
            }

            override fun visitExpressionNode(node: ExpressionNode, value: Unit) {
                record(node)
                super.visitExpressionNode(node, value)
            }

            override fun visitAttributeIdentifier(identifier: AttributeIdentifier, value: Unit) {
                record(identifier)
            }
        }
        visitor.visitChunkNode(chunk, Unit)
        return entries
    }

    private fun loadResource(path: String): String {
        val stream = checkNotNull(CrossLineEndingAndEdgeSyntaxTddTest::class.java.getResourceAsStream(path)) {
            "Missing corpus resource: $path"
        }
        return stream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
    }
}
