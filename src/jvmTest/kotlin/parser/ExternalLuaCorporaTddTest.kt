package parser

import com.google.gson.JsonParser
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.*
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.source.AST2Lua
import org.junit.Test
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * External upstream Lua / full-moon / StyLua / EmmyLua / LuaLS / AndroLua+ corpus regression suite.
 *
 * All currently-passing upstream files are locked in for:
 *  1. Strict parsing (`errorRecovery = false`)
 *  2. Recovery parsing crash-freedom (`errorRecovery = true`)
 *  3. `AST2Lua` round-trip re-parsing + comment-stripped structural AST equivalence
 *  4. `SemanticPipeline().analyze(chunk)` crash-freedom
 *  5. Truncation / mid-edit recovery fuzzing (200+ offsets per file, zero exceptions / hangs)
 *
 * Discovered Wave 1 gaps are tracked in explicit `KNOWN_*_GAPS` sets (and `@Ignore`d minimal
 * Wave 2 TDD repro tests below) with root-cause analysis in `wave1_external_corpus_gaps.md`.
 * As Wave 2 fixes each gap, delete entries from the known-gap sets and remove `@Ignore`.
 */
class ExternalLuaCorporaTddTest {

    // -------------------------------------------------------------------------
    // Corpus manifests (loaded via classpath resources so JAR & dir runs match)
    // -------------------------------------------------------------------------

    private val lua53Files = listOf(
        "all.lua", "api.lua", "attrib.lua", "big.lua", "bitwise.lua", "calls.lua",
        "closure.lua", "code.lua", "constructs.lua", "coroutine.lua", "db.lua",
        "errors.lua", "events.lua", "files.lua", "gc.lua", "goto.lua", "literals.lua",
        "locals.lua", "main.lua", "math.lua", "nextvar.lua", "pm.lua", "sort.lua",
        "strings.lua", "tpack.lua", "utf8.lua", "vararg.lua", "verybig.lua",
    )

    private val lua54Files = listOf(
        "all.lua", "api.lua", "attrib.lua", "big.lua", "bitwise.lua", "bwcoercion.lua",
        "calls.lua", "closure.lua", "code.lua", "constructs.lua", "coroutine.lua",
        "cstack.lua", "db.lua", "errors.lua", "events.lua", "files.lua", "gc.lua",
        "gengc.lua", "goto.lua", "heavy.lua", "literals.lua", "locals.lua", "main.lua",
        "math.lua", "nextvar.lua", "pm.lua", "sort.lua", "strings.lua", "tpack.lua",
        "tracegc.lua", "utf8.lua", "vararg.lua", "verybig.lua",
    )

    private val emmyLuaStdFiles = listOf(
        "builtin.lua", "coroutine.lua", "debug.lua", "global.lua", "io.lua",
        "math.lua", "os.lua", "package.lua", "string.lua", "table.lua", "utf8.lua",
    )

    private val lualsMetaFiles = listOf(
        "basic.lua", "builtin.lua", "debug.lua", "io.lua",
        "math.lua", "string.lua", "table.lua", "utf8.lua",
    )

    private val lualsEdgeFiles = listOf(
        "luals.lua", "parser-cats.lua", "parser-grammar.lua",
        "tools-inspect.lua", "tools-json.lua", "tools-uri.lua",
    )

    private val androLuaFiles = listOf(
        "autotheme.lua", "base64.lua", "bin.lua", "check.lua", "console.lua", "ftp.lua",
        "hex.lua", "http.lua", "import.lua", "json.lua", "layouthelper-loadlayout2.lua",
        "layouthelper-main.lua", "layouthelper-xml2table.lua", "loadbitmap.lua",
        "loadlayout.lua", "loadmenu.lua", "logcat.lua", "options.lua", "permission.lua",
        "smtp.lua", "socket-url.lua", "su.lua", "test.lua", "xml.lua",
    )

    private val androLuaAlyFiles = listOf(
        "javaapi-clayout.aly", "javaapi-layout.aly", "javaapi-mlayout.aly",
        "plugin-item.aly", "plugin-layout.aly", "project-item.aly",
        "project-layout.aly", "projectinfo-layout.aly",
    )

    // -------------------------------------------------------------------------
    // Known Wave 1 gaps — ALL drained to empty in Wave 2!
    // -------------------------------------------------------------------------

    private val knownLua53StrictGaps = emptySet<String>()
    private val knownLua54StrictGaps = emptySet<String>()
    private val knownLua53RecoveryCrashGaps = emptySet<String>()
    private val knownLua54RecoveryCrashGaps = emptySet<String>()
    private val knownLua53Ast2LuaGaps = emptySet<String>()
    private val knownLua54Ast2LuaGaps = emptySet<String>()
    private val knownLua53SemanticCrashGaps = emptySet<String>()
    private val knownLua54SemanticCrashGaps = emptySet<String>()

    // Intentional dialect differences in full-moon Lua 5.1 pass cases (NOT parser bugs)
    private val fullMoonDialectExpectedReject = setOf(
        "cases/pass/goto-as-identifier", // `goto` is reserved in Lua 5.3+
        "cases/pass/return-break",       // `break` outside loop rejected in strict Lua 5.3+
    )

    private val knownFullMoonStrictGaps = emptySet<String>()
    private val knownFullMoonAst2LuaGaps = emptySet<String>()
    private val knownFullMoonFailRecoveryCrashGaps = emptySet<String>()

    // StyLua intentional invalid escape input (NOT a parser bug)
    private val styluaExpectedStrictReject = setOf(
        "inputs/string-escapes-2.lua", // contains `-- wrong: local f = "\q \p \e"`
    )

    private val knownStyluaStrictGaps = emptySet<String>()
    private val knownStyluaRecoveryCrashGaps = emptySet<String>()
    private val knownStyluaAst2LuaGaps = emptySet<String>()

    private val knownLualsEdgeStrictGaps = emptySet<String>()
    private val knownLualsEdgeAst2LuaGaps = emptySet<String>()
    private val knownLualsEdgeSemanticCrashGaps = emptySet<String>()

    // Real AndroLua+ C lexer reserves `default` (jni/lua/llex.c), so ftp.lua strict rejection is expected
    private val androLuaExpectedStrictReject = setOf("ftp.lua")
    private val knownAndroLuaRecoveryCrashGaps = emptySet<String>()
    private val knownAndroLuaAst2LuaGaps = emptySet<String>()
    private val knownAndroLuaRawAlyTrailingSemicolonGaps = emptySet<String>()

    // -------------------------------------------------------------------------
    // Active regression tests (100% GREEN today)
    // -------------------------------------------------------------------------

    @Test
    fun officialLua53CorpusStrictRecoveryRoundTripAndSemantic() {
        verifyFileCorpus(
            resourceDir = "/parser/upstream/lua53",
            files = lua53Files,
            version = LuaVersion.LUA_5_3,
            knownStrictGaps = knownLua53StrictGaps,
            knownRecoveryCrashGaps = knownLua53RecoveryCrashGaps,
            knownAst2LuaGaps = knownLua53Ast2LuaGaps,
            knownSemanticCrashGaps = knownLua53SemanticCrashGaps,
        )
    }

    @Test
    fun officialLua54CorpusStrictRecoveryRoundTripAndSemantic() {
        verifyFileCorpus(
            resourceDir = "/parser/upstream/lua54",
            files = lua54Files,
            version = LuaVersion.LUA_5_4,
            knownStrictGaps = knownLua54StrictGaps,
            knownRecoveryCrashGaps = knownLua54RecoveryCrashGaps,
            knownAst2LuaGaps = knownLua54Ast2LuaGaps,
            knownSemanticCrashGaps = knownLua54SemanticCrashGaps,
        )
    }

    @Test
    fun fullMoonLuaCorpusStrictRecoveryRoundTripAndSemantic() {
        val json = loadResource("/parser/upstream/full-moon/cases.json")
        val cases = JsonParser.parseString(json).asJsonArray
        assertEquals(189, cases.size(), "Expected all 189 full-moon Lua cases")

        var passChecked = 0
        var failChecked = 0
        for (el in cases) {
            val obj = el.asJsonObject
            val id = obj.get("id").asString
            val version = LuaVersion.valueOf(obj.get("version").asString)
            val expectAccept = obj.get("expectAccept").asBoolean
            val source = obj.get("source").asString

            if (expectAccept && id !in fullMoonDialectExpectedReject) {
                if (id !in knownFullMoonStrictGaps) {
                    val chunk = LuaParser(version, errorRecovery = false, extendedIdentifiers = false).parse(source)
                    passChecked++
                    if (id !in knownFullMoonAst2LuaGaps) {
                        assertAst2LuaRoundTrip(version, id, chunk, extendedIdentifiers = false)
                    }
                    SemanticPipeline().analyze(chunk)
                }
                // Recovery must not crash on any valid full-moon case
                val recovered = LuaParser(version, errorRecovery = true, extendedIdentifiers = false).parse(source)
                SemanticPipeline().analyze(recovered)
            } else {
                // Invalid syntax (or Lua 5.1-only dialect case): strict parse MUST reject with IllegalStateException
                assertFailsWith<IllegalStateException>("full-moon $id should reject in strict $version") {
                    LuaParser(version, errorRecovery = false, extendedIdentifiers = false).parse(source)
                }
                failChecked++
                if (id !in knownFullMoonFailRecoveryCrashGaps) {
                    val recovered = LuaParser(version, errorRecovery = true, extendedIdentifiers = false).parse(source)
                    SemanticPipeline().analyze(recovered)
                }
            }
        }
        assertTrue(passChecked >= 91, "Expected >=91 passing full-moon cases, got $passChecked")
        assertTrue(failChecked >= 97, "Expected >=97 rejecting full-moon cases, got $failChecked")
    }

    @Test
    fun styluaCorpusStrictRecoveryRoundTripAndSemantic() {
        val json = loadResource("/parser/upstream/stylua/cases.json")
        val cases = JsonParser.parseString(json).asJsonArray
        assertEquals(150, cases.size(), "Expected all 150 StyLua Lua inputs")

        var strictChecked = 0
        var roundTripChecked = 0
        for (el in cases) {
            val obj = el.asJsonObject
            val id = obj.get("id").asString
            val version = LuaVersion.valueOf(obj.get("version").asString)
            val source = obj.get("source").asString

            if (id in styluaExpectedStrictReject) {
                assertFailsWith<IllegalStateException>("StyLua $id should reject invalid escape") {
                    LuaParser(version, errorRecovery = false).parse(source)
                }
                continue
            }

            if (id !in knownStyluaStrictGaps) {
                val chunk = LuaParser(version, errorRecovery = false).parse(source)
                strictChecked++
                if (id !in knownStyluaAst2LuaGaps) {
                    assertAst2LuaRoundTrip(version, id, chunk)
                    roundTripChecked++
                }
                SemanticPipeline().analyze(chunk)
            }
            if (id !in knownStyluaRecoveryCrashGaps) {
                val recovered = LuaParser(version, errorRecovery = true).parse(source)
                SemanticPipeline().analyze(recovered)
            }
        }
        assertTrue(strictChecked >= 104, "Expected >=104 strict-passing StyLua inputs, got $strictChecked")
        assertTrue(roundTripChecked >= 95, "Expected >=95 AST2Lua round-tripping StyLua inputs, got $roundTripChecked")
    }

    @Test
    fun emmyLuaAndLualsStdMetaCorpusCleanZeroGapPass() {
        // 100% of EmmyLua std stubs & LuaLS meta stubs pass strict, zero-diag recovery, AST2Lua, and SemanticPipeline!
        for (file in emmyLuaStdFiles) {
            verifyCleanPass("/parser/upstream/emmylua/std/$file", LuaVersion.LUA_5_4)
        }
        for (file in lualsMetaFiles) {
            verifyCleanPass("/parser/upstream/emmylua/luals-meta/$file", LuaVersion.LUA_5_4)
        }
        // Plus real-world LuaLS edge files
        verifyFileCorpus(
            resourceDir = "/parser/upstream/emmylua/luals-edge",
            files = lualsEdgeFiles,
            version = LuaVersion.LUA_5_4,
            knownStrictGaps = knownLualsEdgeStrictGaps,
            knownRecoveryCrashGaps = emptySet(),
            knownAst2LuaGaps = knownLualsEdgeAst2LuaGaps,
            knownSemanticCrashGaps = knownLualsEdgeSemanticCrashGaps,
        )
    }

    @Test
    fun realAndroLuaPlusScriptsAndAlyLayoutsCorpus() {
        verifyFileCorpus(
            resourceDir = "/parser/upstream/androlua/lua",
            files = androLuaFiles,
            version = LuaVersion.ANDROLUA_5_3,
            knownStrictGaps = androLuaExpectedStrictReject,
            knownRecoveryCrashGaps = knownAndroLuaRecoveryCrashGaps,
            knownAst2LuaGaps = knownAndroLuaAst2LuaGaps,
            knownSemanticCrashGaps = emptySet(),
        )

        // All 8 real AndroLua+ .aly files MUST cleanly parse, round-trip, and analyze when prefixed with `return `
        for (aly in androLuaAlyFiles) {
            val raw = loadResource("/parser/upstream/androlua/aly/$aly")
            val wrapped = "return $raw"
            val chunk = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(wrapped)
            assertAst2LuaRoundTrip(LuaVersion.ANDROLUA_5_3, "aly-return/$aly", chunk)
            SemanticPipeline().analyze(chunk)

            // Raw .aly without trailing `;` also parses cleanly in ANDROLUA_5_3
            if (aly !in knownAndroLuaRawAlyTrailingSemicolonGaps) {
                val rawChunk = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(raw)
                SemanticPipeline().analyze(rawChunk)
            }
            // Recovery never crashes on raw .aly
            val recoveredRaw = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parse(raw)
            SemanticPipeline().analyze(recoveredRaw)
        }
    }

    @Test
    fun truncationMidEditRecoveryFuzzingHasZeroCrashesAndZeroHangs() {
        val fuzzTargets = listOf(
            "/parser/upstream/lua53/all.lua" to LuaVersion.LUA_5_3,
            "/parser/upstream/lua53/calls.lua" to LuaVersion.LUA_5_3,
            "/parser/upstream/lua53/constructs.lua" to LuaVersion.LUA_5_3,
            "/parser/upstream/lua53/db.lua" to LuaVersion.LUA_5_3,
            "/parser/upstream/lua53/events.lua" to LuaVersion.LUA_5_3,
            "/parser/upstream/lua53/goto.lua" to LuaVersion.LUA_5_3,
            "/parser/upstream/lua54/attrib.lua" to LuaVersion.LUA_5_4,
            "/parser/upstream/lua54/constructs.lua" to LuaVersion.LUA_5_4,
            "/parser/upstream/lua54/cstack.lua" to LuaVersion.LUA_5_4,
            "/parser/upstream/lua54/db.lua" to LuaVersion.LUA_5_4,
            "/parser/upstream/emmylua/std/builtin.lua" to LuaVersion.LUA_5_4,
            "/parser/upstream/emmylua/luals-edge/parser-grammar.lua" to LuaVersion.LUA_5_4,
            "/parser/upstream/emmylua/luals-edge/luals.lua" to LuaVersion.LUA_5_4,
            "/parser/upstream/androlua/lua/import.lua" to LuaVersion.ANDROLUA_5_3,
            "/parser/upstream/androlua/lua/loadlayout.lua" to LuaVersion.ANDROLUA_5_3,
            "/parser/upstream/androlua/lua/layouthelper-main.lua" to LuaVersion.ANDROLUA_5_3,
        )

        var totalTruncations = 0
        for ((path, version) in fuzzTargets) {
            val source = loadResource(path)
            val steps = 250
            val offsets = (1..steps).map { (it.toLong() * source.length / steps).toInt() }.distinct()
            offsets.forEachIndexed { idx, cut ->
                totalTruncations++
                val prefix = source.substring(0, cut)
                val startNs = System.nanoTime()
                val chunk = LuaParser(version, errorRecovery = true).parse(prefix)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                assertTrue(elapsedMs < 2_000, "Potential hang ($elapsedMs ms) truncating $path at $cut")
                if (idx % 20 == 0) {
                    SemanticPipeline().analyze(chunk)
                }
            }
        }
        assertTrue(totalTruncations >= 3_800, "Expected >=3800 truncation fuzz cuts (16 files x 250), ran $totalTruncations")
    }

    // -------------------------------------------------------------------------
    // Wave 2 TDD repro tests (ALL enabled & verified green!)
    // -------------------------------------------------------------------------

    @Test
    fun gap01_inlineCommentsInsideExpressionsCallsParamsAndTables() {
        val samples = listOf(
            "f( -- comment\n 1, 2)",
            "local function x(...--[[comment here]]) end",
            "local a = f(1) ~= -- comment\n nil",
            "local x = foo(y --[[@as integer]])",
            "local t = {\n  ---@param n number\n  f = function(n) return n end\n}",
            "for i = 1, 10 -- comment\n do end",
        )
        for (s in samples) {
            LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(s)
        }
    }

    @Test
    fun gap02_recoveryModeProducesZeroDiagnosticsOnValidMultilineCallsAndExpressions() {
        val samples = listOf(
            "print(format(\"%s %s\",\n  F(m), F(max)))",
            "local b, ret = xpcall(function()\n  return 1\nend,\n  function()\n    return 2\n  end)",
            // Official Lua 5.3/5.4 api.lua / calls.lua / files.lua & AndroLua http.lua / smtp.lua
            "local A = \"a\" ..\n  string.rep(\"b\", 2) ..\n  \"c\"",
            "local function ok(h)\n  return h.loc and\n    string.gsub(h.loc, \"%s\", \"\") ~= \"\" and\n    true\nend",
            "local function seq(k)\n  return type(k) == \"number\" and\n  flr(k) == k and\n  1 <= k\nend",
            // Official Lua 5.3/5.4 attrib.lua call-prefixed assignment target after comma
            "a[1], f(a)[2], b, c = 1, 2, 3, 4",
        )
        for (s in samples) {
            val parser = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true)
            parser.parse(s)
            assertEquals(emptyList(), parser.recoveryDiagnostics, "False recovery diagnostics on valid code:\n$s")
        }
    }

    @Test
    fun gap03_recoveryModeNeverThrowsOnMalformedInputs() {
        val malformed = listOf(
            "x = end",
            "until = 3",
            "return 1 + until",
            "if local then end",
            "local x = 1 > > 2",
            "local default = 1",
            "if .",
            "f([",
            "local idx = 0\nidx++\nidx--",
            "local \$weight = 2\nreturn \$weight",
        )
        for (s in malformed) {
            LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parse(s)
            LuaParser(LuaVersion.LUA_5_3, errorRecovery = true, extendedIdentifiers = false).parse(s)
        }
        LuaParser(LuaVersion.LUA_5_3, errorRecovery = true, extendedIdentifiers = false).parse("local x = 🤔")
    }

    @Test
    fun gap04_semanticPipelineHandlesStandardLuaStringEscapes() {
        val source = """
            local a = "\1\2\127\255"
            local b = "\a\b\f\n\r\t\v"
            local c = "\x41\z
                hello"
            local d = "\u{41}"
        """.trimIndent()
        val chunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
        SemanticPipeline().analyze(chunk)
    }

    @Test
    fun gap05_ast2LuaPreservesSyntaxForPrefixBasesDoubleMinusLongIndexShebangAndAmbiguousCalls() {
        val samples = listOf(
            """local s = ("hello"):format()""",
            """local v = ({ 1, 2 })[1]""",
            """local n = (10)[3]""",
            """local r = (function(x) return x end)(1)""",
            """local x = -(-foo)""",
            """local t = { [ [[test]] ] = true }; t[ [[test]] ] = false""",
            "#!/usr/bin/env lua\nprint(1)",
            "local baz = foo(bar);\n(foo and x or y)(bar)",
        )
        for (s in samples) {
            val chunk = LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(s)
            assertAst2LuaRoundTrip(LuaVersion.LUA_5_3, s, chunk)
        }
    }

    @Test
    fun gap06_lua54ExtendedUnicodeEscapesUpTo7FFFFFFF() {
        val source = """local s = "\u{110000}\u{1FFFFF}\u{7FFFFFFF}""""
        LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
    }

    @Test
    fun gap07_firstLineHashCommentWithoutBang() {
        val source = "# testing special comment on first line\nreturn 1\n"
        LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(source)
        LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
    }

    @Test
    fun gap08_shortCallInsideTableConstructorDoesNotSwallowCommaFieldSeparator() {
        val source = """
            local t = {
                a = require 'foo',
                b = require 'bar',
                c = private {},
            }
        """.trimIndent()
        LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(source)
        LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
        LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)
    }

    @Test
    fun gap09_rawAndroLuaAlyWithTrailingSemicolon() {
        val source = """
            {
              LinearLayout;
              orientation="vertical";
            };
        """.trimIndent()
        LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)
    }

    @Test
    fun aluaG01_switchAndWhenKeepLocationStackBalancedForDocAttachmentAndScopes() {
        val source = """
            local M = {}

            function M.priorityLabel(level)
              local label = "normal"
              switch level do
                case 1 then label = "low"
                default label = "unknown"
              end
              return label
            end

            ---@param values integer[]
            ---@return integer
            function M.computeMetrics(values)
              local total = 0
              for i = 1, #values do
                local v = values[i]
                when v > 5 total += 5 else total += v
              end
              return total
            end

            return M
        """.trimIndent()
        val chunk = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)
        val computeFn = chunk.body.statements.filterIsInstance<FunctionDeclaration>()
            .first { (it.identifier as? MemberExpression)?.identifier?.name == "computeMetrics" }
        assertEquals(14, computeFn.range.start.line, "computeMetrics range.start.line must stay on its declaration line")
        val analysis = SemanticPipeline().analyze(chunk)
        val unresolved = analysis.model.getDiagnostics().filter { it.code == "checker.global.unresolved" }
        assertEquals(emptyList(), unresolved, "Expected zero false unresolved-global diagnostics after switch/when")
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun verifyCleanPass(resourcePath: String, version: LuaVersion) {
        val source = loadResource(resourcePath)
        val strict = LuaParser(version, errorRecovery = false).parse(source)
        val recoveryParser = LuaParser(version, errorRecovery = true)
        recoveryParser.parse(source)
        assertEquals(emptyList(), recoveryParser.recoveryDiagnostics, "Expected 0 recovery diags on $resourcePath")
        assertAst2LuaRoundTrip(version, resourcePath, strict)
        SemanticPipeline().analyze(strict)
    }

    private fun verifyFileCorpus(
        resourceDir: String,
        files: List<String>,
        version: LuaVersion,
        knownStrictGaps: Set<String>,
        knownRecoveryCrashGaps: Set<String>,
        knownAst2LuaGaps: Set<String>,
        knownSemanticCrashGaps: Set<String>,
    ) {
        val fileSet = files.toSet()
        assertTrue(knownStrictGaps.all { it in fileSet }, "Stale entry in knownStrictGaps")
        assertTrue(knownRecoveryCrashGaps.all { it in fileSet }, "Stale entry in knownRecoveryCrashGaps")
        assertTrue(knownAst2LuaGaps.all { it in fileSet }, "Stale entry in knownAst2LuaGaps")
        assertTrue(knownSemanticCrashGaps.all { it in fileSet }, "Stale entry in knownSemanticCrashGaps")

        for (file in files) {
            val source = loadResource("$resourceDir/$file")
            var chunk: ChunkNode? = null
            if (file !in knownStrictGaps) {
                chunk = LuaParser(version, errorRecovery = false).parse(source)
                if (file !in knownAst2LuaGaps) {
                    assertAst2LuaRoundTrip(version, "$resourceDir/$file", chunk)
                }
            }
            if (file !in knownRecoveryCrashGaps) {
                val recoveryParser = LuaParser(version, errorRecovery = true)
                val recovered = recoveryParser.parse(source)
                if (file !in knownStrictGaps) {
                    assertEquals(
                        emptyList(),
                        recoveryParser.recoveryDiagnostics.map {
                            "L${it.range.start.line}:${it.range.start.column} ${it.message}"
                        },
                        "False recovery diagnostics on strict-valid $resourceDir/$file"
                    )
                }
                if (chunk == null) chunk = recovered
            }
            if (chunk != null && file !in knownSemanticCrashGaps) {
                SemanticPipeline().analyze(chunk)
            }
        }
    }

    private fun assertAst2LuaRoundTrip(
        version: LuaVersion,
        label: String,
        original: ChunkNode,
        extendedIdentifiers: Boolean = true,
    ) {
        val printed = AST2Lua().asCode(original)
        val reparsed = LuaParser(version, errorRecovery = false, extendedIdentifiers = extendedIdentifiers).parse(printed)
        assertEquals(
            renderShapeWithoutComments(original),
            renderShapeWithoutComments(reparsed),
            "AST2Lua round-trip AST mismatch for $label",
        )
    }

    private fun loadResource(path: String): String {
        val stream = checkNotNull(ExternalLuaCorporaTddTest::class.java.getResourceAsStream(path)) {
            "Missing upstream corpus resource: $path"
        }
        return stream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
    }

    private fun renderShapeWithoutComments(node: BaseASTNode): String {
        return when (node) {
            is ChunkNode -> "Chunk(${renderShapeWithoutComments(node.body)})"
            is BlockNode -> buildString {
                val stmts = node.statements.filterNot { it is CommentStatement }
                append("Block[")
                append(stmts.joinToString(";") { renderShapeWithoutComments(it) })
                node.returnStatement?.let {
                    if (stmts.isNotEmpty()) append(';')
                    append(renderShapeWithoutComments(it))
                }
                append(']')
            }
            is ReturnStatement -> "Return(${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
            is LocalStatement -> "Local(${node.init.joinToString(",") { renderShapeWithoutComments(it) }}=${node.variables.joinToString(",") { renderShapeWithoutComments(it) }})"
            is AssignmentStatement -> "Assign(${node.init.joinToString(",") { renderShapeWithoutComments(it) }}=${node.variables.joinToString(",") { renderShapeWithoutComments(it) }})"
            is CallStatement -> "CallStmt(${renderShapeWithoutComments(node.expression)})"
            is WhileStatement -> "While(${renderShapeWithoutComments(node.condition)}:${renderShapeWithoutComments(node.body)})"
            is RepeatStatement -> "Repeat(${renderShapeWithoutComments(node.body)}:${renderShapeWithoutComments(node.condition)})"
            is DoStatement -> "Do(${renderShapeWithoutComments(node.body)})"
            is BreakStatement -> "Break"
            is ContinueStatement -> "Continue"
            is LabelStatement -> "Label(${renderShapeWithoutComments(node.identifier)})"
            is GotoStatement -> "Goto(${renderShapeWithoutComments(node.identifier)})"
            is ForNumericStatement -> "ForNumeric(${renderShapeWithoutComments(node.variable)}=${renderShapeWithoutComments(node.start)},${renderShapeWithoutComments(node.end)},${node.step?.let(::renderShapeWithoutComments) ?: "null"}:${renderShapeWithoutComments(node.body)})"
            is ForGenericStatement -> "ForGeneric(${node.variables.joinToString(",") { renderShapeWithoutComments(it) }} in ${node.iterators.joinToString(",") { renderShapeWithoutComments(it) }}:${renderShapeWithoutComments(node.body)})"
            is WhenStatement -> "When(${renderShapeWithoutComments(node.condition)}?${renderShapeWithoutComments(node.ifCause)}:${node.elseCause?.let(::renderShapeWithoutComments) ?: "null"})"
            is SwitchStatement -> "Switch(${renderShapeWithoutComments(node.condition)}:${node.causes.joinToString(",") { renderShapeWithoutComments(it) }})"
            is CaseCause -> "Case(${node.conditions.joinToString(",") { renderShapeWithoutComments(it) }}:${renderShapeWithoutComments(node.body)})"
            is DefaultCause -> "Default(${renderShapeWithoutComments(node.body)})"
            is IfStatement -> "If(${node.causes.joinToString(",") { renderShapeWithoutComments(it) }})"
            is ElseIfClause -> "ElseIf(${renderShapeWithoutComments(node.condition)}:${renderShapeWithoutComments(node.body)})"
            is ElseClause -> "Else(${renderShapeWithoutComments(node.body)})"
            is IfClause -> "Clause(${renderShapeWithoutComments(node.condition)}:${renderShapeWithoutComments(node.body)})"
            is FunctionDeclaration -> "Function(${node.identifier?.let(::renderShapeWithoutComments)},${node.params.joinToString(",") { renderShapeWithoutComments(it) }},${node.body?.let(::renderShapeWithoutComments) ?: "null"})"
            is LambdaDeclaration -> "Lambda(${node.params.joinToString(",") { renderShapeWithoutComments(it) }}:${renderShapeWithoutComments(node.expression)})"
            is BinaryExpression -> "Binary(${node.operator},${renderShapeWithoutComments(node.left!!)},${renderShapeWithoutComments(node.right!!)})"
            is UnaryExpression -> "Unary(${node.operator},${renderShapeWithoutComments(node.arg)})"
            is StringCallExpression -> "StringCall(${renderShapeWithoutComments(node.base)}:${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
            is TableCallExpression -> "TableCall(${renderShapeWithoutComments(node.base)}:${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
            is CallExpression -> "Call(${renderShapeWithoutComments(node.base)}:${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
            is MemberExpression -> "Member(${renderShapeWithoutComments(node.base)}${node.indexer}${node.identifier.name})"
            is IndexExpression -> "Index(${renderShapeWithoutComments(node.base)}[${renderShapeWithoutComments(node.index)}])"
            is TableConstructorExpression -> "Table(${node.fields.joinToString(",") { renderShapeWithoutComments(it) }})"
            is TableKeyString -> "TableKeyString(${renderShapeWithoutComments(node.key)}=${renderShapeWithoutComments(node.value)})"
            is TableKey -> "TableKey(${renderShapeWithoutComments(node.key)}=${renderShapeWithoutComments(node.value)})"
            is ArrayConstructorExpression -> "Array(${node.values.joinToString(",") { renderShapeWithoutComments(it) }})"
            is AttributeIdentifier -> "AttrId(${node.name}${node.attributeName?.let { "<$it>" } ?: ""})"
            is Identifier -> "Id(${node.name})"
            is ConstantNode -> "Const(${node.rawValue})"
            is VarargLiteral -> "Vararg"
            is CommentStatement -> ""
            is StatementNode -> node::class.simpleName ?: "Statement"
            else -> node::class.simpleName ?: "Node"
        }
    }
}
