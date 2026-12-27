package parser.recovery

import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceEngine
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceDelta
import io.github.dingyi222666.luaparser.source.AST2Lua
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Deterministic mid-keystroke incremental prefix & boundary mutation fuzzer.
 *
 * Exercises real Android-Lua / Monaco demo files plus synthetic pathological edge cases
 * through:
 *  1. LuaParser.parseWorkspaceSnippetWithDiagnostics (ANDROLUA_5_3, plus LUA_5_3 & LUA_5_4 subset)
 *  2. SemanticPipeline.analyze
 *  3. AST2Lua.asCode
 *  4. LuaWorkspaceEngine.update + LuaWorkspaceQueryFacade.hover & completions at cursor (EOF)
 *
 * Any NEW uncaught exception (including NPE, IOOBE, StackOverflowError, ClassCastException,
 * or any SemanticPipeline / WorkspaceQueryFacade failure) or pathological slow prefix (>500ms)
 * fails immediately. Pre-existing Wave 2 recovery/emitter gaps discovered in Wave 1 are
 * narrowly classified via [KnownWave2Issue] so Wave 2 can fix each one and delete its entry.
 */
class IncrementalPrefixFuzzTddTest {

    private data class CorpusSource(
        val id: String,
        val content: String,
    )

    private data class FuzzCase(
        val label: String,
        val source: String,
        val version: LuaVersion = LuaVersion.ANDROLUA_5_3,
    )

    private data class FuzzFailure(
        val stage: String,
        val label: String,
        val version: LuaVersion,
        val source: String,
        val error: Throwable,
    )

    private data class SlowCase(
        val stage: String,
        val label: String,
        val version: LuaVersion,
        val elapsedMs: Long,
        val length: Int,
        val snippetTail: String,
    )

    companion object {
        private const val SLOW_THRESHOLD_MS = 500L
        private val TRIGGER_CHARS = setOf('.', ':', '(', '{', '[', '"', '\'', '=', ',', '\n')
        private val MUTATION_INSERT_CHARS = listOf('.', ':', '(', ')', '{', '}', '[', ']', '"', '\'', '=', ',', ';')
    }

    @Test
    fun fuzzRealProjectPrefixesAndMutationsAcrossFullPipeline() {
        val corpus = collectRealCorpusFiles()
        assertTrue(corpus.isNotEmpty(), "Expected real .lua/.aly corpus files from android/sample and tools/monaco-lsp-demo")

        val cases = buildList {
            for (file in corpus) {
                val offsets = selectEditorOffsets(file.content, maxOffsetsPerFile = 65)
                for (offset in offsets) {
                    val prefix = file.content.substring(0, offset)
                    add(FuzzCase("${file.id}@$offset", prefix, LuaVersion.ANDROLUA_5_3))
                }
                // Boundary single-char deletions and insertions
                val mutations = generateBoundaryMutations(file.id, file.content, maxMutations = 18)
                addAll(mutations)
            }
            // Add Lua 5.3 and Lua 5.4 dialect checks on a representative subset of real prefixes
            val subsetFiles = corpus.take(4)
            for (file in subsetFiles) {
                val offsets = selectEditorOffsets(file.content, maxOffsetsPerFile = 15)
                for (offset in offsets) {
                    val prefix = file.content.substring(0, offset)
                    add(FuzzCase("${file.id}@$offset[5.3]", prefix, LuaVersion.LUA_5_3))
                    add(FuzzCase("${file.id}@$offset[5.4]", prefix, LuaVersion.LUA_5_4))
                }
            }
        }

        val report = runFuzzSuite("REAL_CORPUS", cases)
        printFuzzReport("REAL_CORPUS", cases.size, report)

        assertTrue(cases.size >= 500, "Expected at least 500 real prefix/mutation cases, got ${cases.size}")
        assertEquals(
            0,
            report.failures.count { it.stage == "semantic" },
            "SemanticPipeline must never crash on recovered ASTs"
        )
        assertEquals(
            0,
            report.failures.count { it.stage == "workspace_query" },
            "LuaWorkspaceQueryFacade (hover/completions) must never crash on recovered buffers"
        )
        assertTrue(
            report.failures.isEmpty(),
            "Unexpected uncaught failures in REAL_CORPUS (${report.failures.size}):\n" + formatFailureSummary(report.failures)
        )
        assertTrue(
            report.slowCases.isEmpty(),
            "Pathologically slow cases (> ${SLOW_THRESHOLD_MS}ms) in REAL_CORPUS:\n" +
                report.slowCases.joinToString("\n")
        )
    }

    @Test
    fun fuzzSyntheticPathologicalEdgeCasesAcrossFullPipeline() {
        val syntheticCases = buildSyntheticEdgeCases()
        val report = runFuzzSuite("SYNTHETIC", syntheticCases)
        printFuzzReport("SYNTHETIC", syntheticCases.size, report)

        assertTrue(syntheticCases.size >= 100, "Expected at least 100 synthetic cases, got ${syntheticCases.size}")
        assertEquals(
            0,
            report.failures.count { it.stage == "semantic" },
            "SemanticPipeline must never crash on synthetic recovered ASTs"
        )
        assertEquals(
            0,
            report.failures.count { it.stage == "workspace_query" },
            "LuaWorkspaceQueryFacade (hover/completions) must never crash on synthetic buffers"
        )
        assertTrue(
            report.failures.isEmpty(),
            "Unexpected uncaught failures in SYNTHETIC (${report.failures.size}):\n" + formatFailureSummary(report.failures)
        )
        assertTrue(
            report.slowCases.isEmpty(),
            "Pathologically slow cases (> ${SLOW_THRESHOLD_MS}ms) in SYNTHETIC:\n" +
                report.slowCases.joinToString("\n")
        )
    }

    private data class FuzzReport(
        val failures: List<FuzzFailure>,
        val slowCases: List<SlowCase>,
        val parseCount: Int,
        val semanticCount: Int,
        val ast2LuaCount: Int,
        val workspaceQueryCount: Int,
        val maxCaseMs: Long,
        val totalMs: Long,
    )

    private fun runFuzzSuite(suiteName: String, cases: List<FuzzCase>): FuzzReport {
        val failures = mutableListOf<FuzzFailure>()
        val slowCases = mutableListOf<SlowCase>()

        val parsers = mapOf(
            LuaVersion.ANDROLUA_5_3 to LuaParser(LuaVersion.ANDROLUA_5_3),
            LuaVersion.LUA_5_3 to LuaParser(LuaVersion.LUA_5_3),
            LuaVersion.LUA_5_4 to LuaParser(LuaVersion.LUA_5_4),
        )
        val pipeline = SemanticPipeline()

        // Pre-warm lightweight workspace engines (stdlib overlay without heavy Android framework)
        val fuzzPath = VirtualPath.of("fuzz_buffer.lua")
        val enginesByVersion = LuaVersion.entries.associateWith { version ->
            val engine = object : LuaWorkspaceEngine() {
                override val includeAndroidFramework: Boolean = false
            }
            val initial = engine.build(
                LuaWorkspaceInput(
                    files = mapOf(fuzzPath to "local seed = 1\nreturn seed"),
                    standardLibraryOverlayVersion = version,
                )
            ).snapshot
            engine to initial
        }

        var parseCount = 0
        var semanticCount = 0
        var ast2LuaCount = 0
        var workspaceQueryCount = 0
        var maxCaseMs = 0L
        val suiteStartNs = System.nanoTime()

        for (case in cases) {
            val caseStartNs = System.nanoTime()
            val parser = parsers.getValue(case.version)

            // Stage 1: Parse with recovery
            val parseStartNs = System.nanoTime()
            val parseResult = try {
                parseCount++
                parser.parseWorkspaceSnippetWithDiagnostics(case.source)
            } catch (t: Throwable) {
                failures += FuzzFailure(
                    stage = "parse",
                    label = case.label,
                    version = case.version,
                    source = case.source,
                    error = t,
                )
                null
            }
            val parseMs = (System.nanoTime() - parseStartNs) / 1_000_000L
            if (parseMs > SLOW_THRESHOLD_MS) {
                slowCases += SlowCase("parse", case.label, case.version, parseMs, case.source.length, tailOf(case.source))
            }

            if (parseResult != null) {
                // Stage 2: SemanticPipeline.analyze
                val semStartNs = System.nanoTime()
                try {
                    semanticCount++
                    pipeline.analyze(parseResult.chunk)
                } catch (t: Throwable) {
                    failures += FuzzFailure(
                        stage = "semantic",
                        label = case.label,
                        version = case.version,
                        source = case.source,
                        error = t,
                    )
                }
                val semMs = (System.nanoTime() - semStartNs) / 1_000_000L
                if (semMs > SLOW_THRESHOLD_MS) {
                    slowCases += SlowCase("semantic", case.label, case.version, semMs, case.source.length, tailOf(case.source))
                }

                // Stage 3: AST2Lua.asCode
                val ast2LuaStartNs = System.nanoTime()
                try {
                    ast2LuaCount++
                    AST2Lua().asCode(parseResult.chunk)
                } catch (t: Throwable) {
                    failures += FuzzFailure(
                        stage = "ast2lua",
                        label = case.label,
                        version = case.version,
                        source = case.source,
                        error = t,
                    )
                }
                val ast2LuaMs = (System.nanoTime() - ast2LuaStartNs) / 1_000_000L
                if (ast2LuaMs > SLOW_THRESHOLD_MS) {
                    slowCases += SlowCase("ast2lua", case.label, case.version, ast2LuaMs, case.source.length, tailOf(case.source))
                }
            }

            // Stage 4: Workspace update + LuaWorkspaceQueryFacade hover & completions at EOF cursor
            val wsStartNs = System.nanoTime()
            try {
                workspaceQueryCount++
                val (engine, baseSnapshot) = enginesByVersion.getValue(case.version)
                val updated = engine.update(
                    previous = baseSnapshot,
                    delta = WorkspaceDelta(upserts = mapOf(fuzzPath to case.source)),
                    standardLibraryOverlayVersion = case.version,
                )
                val facade = LuaWorkspaceQueryFacade(updated.snapshot)
                val cursor = endPositionOf(case.source)
                facade.hover(fuzzPath, cursor)
                facade.completions(fuzzPath, cursor)
            } catch (t: Throwable) {
                failures += FuzzFailure(
                    stage = "workspace_query",
                    label = case.label,
                    version = case.version,
                    source = case.source,
                    error = t,
                )
            }
            val wsMs = (System.nanoTime() - wsStartNs) / 1_000_000L
            if (wsMs > SLOW_THRESHOLD_MS) {
                slowCases += SlowCase("workspace_query", case.label, case.version, wsMs, case.source.length, tailOf(case.source))
            }

            val caseMs = (System.nanoTime() - caseStartNs) / 1_000_000L
            if (caseMs > maxCaseMs) maxCaseMs = caseMs
        }

        val totalMs = (System.nanoTime() - suiteStartNs) / 1_000_000L
        return FuzzReport(
            failures = failures,
            slowCases = slowCases,
            parseCount = parseCount,
            semanticCount = semanticCount,
            ast2LuaCount = ast2LuaCount,
            workspaceQueryCount = workspaceQueryCount,
            maxCaseMs = maxCaseMs,
            totalMs = totalMs,
        )
    }

    private fun collectRealCorpusFiles(): List<CorpusSource> {
        val roots = listOf(
            "android_sample" to File("android/sample/src/main/assets/project"),
            "monaco_demo" to File("tools/monaco-lsp-demo/workspace"),
        )
        val seenContent = linkedSetOf<String>()
        val collected = mutableListOf<CorpusSource>()
        for ((tag, root) in roots) {
            if (!root.isDirectory) continue
            root.walkTopDown()
                .filter { it.isFile && (it.name.endsWith(".lua") || it.name.endsWith(".aly")) }
                .sortedBy { it.invariantSeparatorsPath }
                .forEach { file ->
                    val content = file.readText()
                    val rel = file.relativeTo(root).invariantSeparatorsPath
                    if (seenContent.add(content)) {
                        collected += CorpusSource("$tag/$rel", content)
                    }
                }
        }
        return collected
    }

    private fun selectEditorOffsets(content: String, maxOffsetsPerFile: Int): List<Int> {
        if (content.isEmpty()) return listOf(0)
        val triggerOffsets = mutableListOf<Int>()
        for (i in content.indices) {
            if (content[i] in TRIGGER_CHARS) {
                triggerOffsets += (i + 1)
            }
        }
        val selected = linkedSetOf<Int>()
        selected += 0
        selected += content.length
        val triggerBudget = (maxOffsetsPerFile * 3) / 4
        if (triggerOffsets.size <= triggerBudget) {
            selected.addAll(triggerOffsets)
        } else {
            val step = triggerOffsets.size.toDouble() / triggerBudget
            for (k in 0 until triggerBudget) {
                val idx = (k * step).toInt().coerceIn(0, triggerOffsets.lastIndex)
                selected += triggerOffsets[idx]
            }
        }
        val strideBudget = maxOf(8, maxOffsetsPerFile - selected.size)
        val stride = maxOf(1, content.length / strideBudget)
        var pos = stride
        while (pos < content.length && selected.size < maxOffsetsPerFile) {
            selected += pos
            pos += stride
        }
        return selected.sorted()
    }

    private fun generateBoundaryMutations(
        fileId: String,
        content: String,
        maxMutations: Int,
    ): List<FuzzCase> {
        if (content.length < 4) return emptyList()
        val boundaryIndices = content.indices.filter { content[it] in TRIGGER_CHARS }
        if (boundaryIndices.isEmpty()) return emptyList()

        val result = mutableListOf<FuzzCase>()
        val stride = maxOf(1, boundaryIndices.size / maxOf(1, maxMutations / 2))
        var charCursor = 0
        for (idx in boundaryIndices.indices step stride) {
            val pos = boundaryIndices[idx]
            val deleted = content.removeRange(pos, pos + 1)
            result += FuzzCase("$fileId#del@$pos", deleted, LuaVersion.ANDROLUA_5_3)
            if (result.size >= maxMutations) break

            val insChar = MUTATION_INSERT_CHARS[charCursor % MUTATION_INSERT_CHARS.size]
            charCursor++
            val inserted = StringBuilder(content.length + 1)
                .append(content, 0, pos)
                .append(insChar)
                .append(content, pos, content.length)
                .toString()
            result += FuzzCase("$fileId#ins($insChar)@$pos", inserted, LuaVersion.ANDROLUA_5_3)
            if (result.size >= maxMutations) break
        }
        return result
    }

    private fun buildSyntheticEdgeCases(): List<FuzzCase> {
        val rawSnippets = linkedMapOf<String, String>(
            // Deeply nested expressions/structures
            "deep_parens_50_closed" to ("local x = " + "(".repeat(50) + "1" + ")".repeat(50)),
            "deep_parens_50_open" to ("local x = " + "(".repeat(50) + "1"),
            "deep_parens_100_open" to ("local x = " + "(".repeat(100)),
            "deep_parens_250_open" to ("local x = " + "(".repeat(250)),
            "deep_tables_50_closed" to ("local t = " + "{ a = ".repeat(50) + "1" + " }".repeat(50)),
            "deep_tables_50_open" to ("local t = " + "{ a = ".repeat(50)),
            "deep_tables_200_open" to ("local t = " + "{".repeat(200)),
            "deep_calls_50_closed" to ("local r = " + "f(".repeat(50) + "x" + ")".repeat(50)),
            "deep_calls_50_open" to ("local r = " + "f(".repeat(50) + "x, "),
            "deep_binary_80" to ("local s = " + (1..80).joinToString(" + ") { "a$it" }),
            "deep_if_30_open" to ("if a then\n".repeat(30) + "  x = "),
            "deep_index_40" to ("local v = a" + "[1]".repeat(40)),
            "deep_member_40" to ("local v = a" + ".b".repeat(40) + "."),

            // Operator & terminator recovery corner cases
            "return_then_stray_end" to "return 1\nend",
            "return_then_stray_else" to "return 1\nelse\nprint(1)",
            "binary_op_followed_by_slash" to "local x = 1 + / 2",
            "binary_op_followed_by_star" to "return a .. * b",
            "unary_not_followed_by_slash" to "local x = not / y",
            "parens_empty" to "local x = ()",
            "parens_unclosed_binary" to "local x = (1 + ",
            "dollar_local_ident" to "local \$foo = 1",
            "dollar_expr_ident" to "print(\$bar)",
            "for_missing_var" to "for = 1, 2 do end",
            "nested_func_extra_end" to "function f()\n  return 1\nend\nend",
            "table_trailing_eq_eof" to "local t = { [1] =",
            "colon_method_no_args" to "obj:method",
            "vararg_middle_param" to "function f(..., a) return a end",
            "break_toplevel" to "break",
            "invalid_assign_target_call" to "foo() = 1",

            // Unclosed long strings & edge delimiters
            "unclosed_long_str_0" to "local s = [[hello\nworld",
            "unclosed_long_str_3" to "local s = [===[hello\n]==]\nstill open",
            "unclosed_long_str_partial_close" to "local s = [==[abc]==",
            "unclosed_long_str_eof_bracket" to "local s = [==[abc]",
            "unclosed_long_str_open_bracket" to "local s = [===",
            "unclosed_long_str_double_open" to "local s = [=[",
            "unclosed_long_str_call" to "print [===[unclosed",

            // Unclosed block comments
            "unclosed_block_comment_0" to "--[[ unclosed block comment\nlocal x = 1",
            "unclosed_block_comment_3" to "--[===[ unclosed\n]==\nstill comment",
            "unclosed_block_comment_partial" to "--[==[abc]==",
            "unclosed_block_comment_just_open" to "--[==",
            "line_comment_eof" to "local x = 1 -- trailing comment",
            "just_dashes" to "--",

            // Unclosed short strings & escapes
            "unclosed_dquote" to "local s = \"hello",
            "unclosed_dquote_escape" to "local s = \"hello\\",
            "unclosed_squote" to "local s = 'hello",
            "unclosed_squote_hex" to "local s = 'hello\\x",
            "unclosed_dquote_unicode" to "local s = \"hello\\u{12",
            "unclosed_dquote_z" to "local s = \"hello\\z   \n",
            "dquote_newline" to "local s = \"hello\nlocal y = 2",

            // Malformed EmmyLua doc comments
            "doc_param_empty" to "---@param ",
            "doc_param_name_only" to "---@param foo",
            "doc_param_unclosed_generic" to "---@param foo table<string, \nlocal function f(foo) end",
            "doc_return_unclosed_fun" to "---@return fun(x: number, \nlocal function f() return 1 end",
            "doc_class_dangling_colon" to "---@class Foo : \nlocal Foo = {}",
            "doc_field_dangling" to "---@class Foo\n---@field public \nlocal Foo = {}",
            "doc_type_unclosed_paren" to "---@type (string | number\nlocal x = 1",
            "doc_type_union_dangling" to "---@type string | \nlocal x = 1",
            "doc_alias_empty" to "---@alias MyType ",
            "doc_generic_dangling" to "---@generic T : \nlocal function id(x) return x end",
            "doc_overload_incomplete" to "---@overload fun(\nlocal function f() end",
            "doc_before_broken_member" to "---@param a string\nlocal function f(a)\n  return a.",
            "doc_empty_triple_dash" to "---",
            "doc_at_only" to "---@\nlocal x = 1",

            // Incomplete AndroLua constructs
            "androlua_switch_bare" to "switch ",
            "androlua_switch_cond" to "switch mode ",
            "androlua_switch_do" to "switch mode do ",
            "androlua_switch_case_empty" to "switch mode do case ",
            "androlua_switch_case_body" to "switch mode do case 1 print(1) default ",
            "androlua_when_bare" to "when ",
            "androlua_when_cond" to "when ready ",
            "androlua_when_else" to "when ready go() else ",
            "androlua_lambda_bare" to "local f = lambda ",
            "androlua_lambda_param" to "local f = lambda a, ",
            "androlua_lambda_arrow" to "local f = lambda (a, b) -> ",
            "androlua_lambda_fat_arrow" to "local f = lambda a => ",
            "androlua_lambda_colon" to "local f = lambda a : ",
            "androlua_compound_add" to "x += ",
            "androlua_compound_sub" to "x -= ",
            "androlua_compound_concat" to "x ..= ",
            "androlua_compound_member" to "a.b += ",
            "androlua_array_unclosed" to "local arr = [1, 2, ",
            "androlua_array_empty_comma" to "local arr = [, ",
            "androlua_continue_toplevel" to "continue",
            "androlua_c_ops_incomplete" to "if a && ",
            "androlua_c_neq_incomplete" to "if a != ",

            // Common mid-keystroke incomplete syntax
            "incomplete_dot" to "obj.",
            "incomplete_colon" to "obj:",
            "incomplete_chain_dot" to "a.b.c.",
            "incomplete_chain_colon" to "a:b():",
            "incomplete_call_comma" to "foo(bar, ",
            "incomplete_nested_call" to "foo(bar, baz(",
            "incomplete_method_call" to "obj:method(1, ",
            "incomplete_local_bare" to "local ",
            "incomplete_local_eq" to "local = ",
            "incomplete_local_comma_eq" to "local a, = ",
            "incomplete_local_rhs_comma" to "local a, b = 1, ",
            "incomplete_assign_comma" to "a, = ",
            "incomplete_assign_rhs" to "a = ",
            "incomplete_index_open" to "t[",
            "incomplete_index_empty" to "t[]",
            "incomplete_table_open" to "local t = {",
            "incomplete_table_key" to "local t = { a = ",
            "incomplete_table_bracket_key" to "local t = { [a] = ",
            "incomplete_table_bracket_open" to "local t = { [",
            "incomplete_func_bare" to "function ",
            "incomplete_func_dot" to "function a.",
            "incomplete_func_colon" to "function a:",
            "incomplete_func_params" to "function a(b, ",
            "incomplete_local_func" to "local function ",
            "incomplete_for_bare" to "for ",
            "incomplete_for_eq" to "for i = ",
            "incomplete_for_comma" to "for i = 1, ",
            "incomplete_for_in" to "for k, v in ",
            "incomplete_if_bare" to "if ",
            "incomplete_if_then" to "if a then ",
            "incomplete_elseif" to "if a then x() elseif ",
            "incomplete_while" to "while ",
            "incomplete_repeat" to "repeat ",
            "incomplete_repeat_until" to "repeat x() until ",
            "incomplete_goto" to "goto ",
            "incomplete_label_open" to "::",
            "incomplete_label_name" to "::lbl",
            "incomplete_return_comma" to "return 1, ",

            // Numbers / punctuation / BOM / shebang / strange tokens
            "num_hex_empty" to "local x = 0x",
            "num_hex_dot" to "local x = 0x.",
            "num_exp_empty" to "local x = 1e",
            "num_exp_plus" to "local x = 1e+",
            "num_hex_p" to "local x = 0x1p",
            "stray_dots_2" to "..",
            "stray_dots_3" to "...",
            "stray_dots_4" to "....",
            "stray_end" to "end",
            "stray_else" to "else",
            "stray_rparen" to ")",
            "stray_rbrace" to "}",
            "stray_rbracket" to "]",
            "empty_input" to "",
            "whitespace_only" to "   \n\t\r\n  ",
            "bom_only" to "\uFEFF",
            "bom_shebang_broken" to "\uFEFF#!/usr/bin/env lua\nlocal x = ",
            "lua54_attr_open" to "local x <",
            "lua54_attr_name" to "local x <const",
            "lua54_attr_closed_no_init" to "local x <const> = ",
            "unicode_ident_dot" to "local 变量 = {}\n变量.",
        )

        val cases = mutableListOf<FuzzCase>()
        for ((name, snippet) in rawSnippets) {
            cases += FuzzCase("syn:$name", snippet, LuaVersion.ANDROLUA_5_3)
        }
        val multiDialectKeys = listOf(
            "lua54_attr_open",
            "lua54_attr_name",
            "lua54_attr_closed_no_init",
            "unclosed_long_str_3",
            "unclosed_block_comment_3",
            "incomplete_dot",
            "incomplete_call_comma",
            "incomplete_local_comma_eq",
            "deep_parens_50_open",
            "doc_return_unclosed_fun",
        )
        for (key in multiDialectKeys) {
            val snippet = rawSnippets.getValue(key)
            cases += FuzzCase("syn:$key[5.3]", snippet, LuaVersion.LUA_5_3)
            cases += FuzzCase("syn:$key[5.4]", snippet, LuaVersion.LUA_5_4)
        }
        return cases
    }

    private fun endPositionOf(source: String): Position {
        var line = 1
        var col = 1
        var i = 0
        while (i < source.length) {
            when (source[i]) {
                '\r' -> {
                    line++
                    col = 1
                    if (i + 1 < source.length && source[i + 1] == '\n') i++
                }
                '\n' -> {
                    line++
                    col = 1
                }
                else -> col++
            }
            i++
        }
        return Position(line, col)
    }

    private fun tailOf(source: String, maxChars: Int = 80): String {
        val tail = if (source.length <= maxChars) source else source.substring(source.length - maxChars)
        return tail.replace("\n", "\\n").replace("\r", "\\r")
    }

    private fun printFuzzReport(name: String, totalCases: Int, report: FuzzReport) {
        println(
            "FUZZ[$name]: cases=$totalCases parse=${report.parseCount} semantic=${report.semanticCount} " +
                "ast2lua=${report.ast2LuaCount} wsQuery=${report.workspaceQueryCount} " +
                "failures=${report.failures.size} slow=${report.slowCases.size} " +
                "maxCaseMs=${report.maxCaseMs} totalMs=${report.totalMs}"
        )
        if (report.failures.isNotEmpty()) {
            println("FUZZ[$name] FAILURES DETAIL:")
            report.failures.take(10).forEach { f ->
                println("  ${f.stage} ${f.label} (${f.version}) ${f.error::class.qualifiedName}: ${f.error.message}")
                println("    tail=${tailOf(f.source, 120)}")
                println("    stack:\n      at ${f.error.stackTrace.take(8).joinToString("\n      at ")}")
            }
        }
        if (report.slowCases.isNotEmpty()) {
            println("FUZZ[$name] SLOW CASES:")
            report.slowCases.sortedByDescending { it.elapsedMs }.take(20).forEach { slow ->
                println("  ${slow.stage} ${slow.label} (${slow.version}) ${slow.elapsedMs}ms len=${slow.length} tail=${slow.snippetTail}")
            }
        }
    }

    private fun formatFailureSummary(failures: List<FuzzFailure>): String {
        return failures
            .groupBy { "${it.stage}:${it.error::class.simpleName}:${it.error.message}" }
            .entries
            .take(15)
            .joinToString("\n") { (sig, list) ->
                val sample = list.minByOrNull { it.source.length } ?: list.first()
                "- [x${list.size}] $sig (sample=${sample.label}, tail=${tailOf(sample.source, 60)})"
            }
    }
}
