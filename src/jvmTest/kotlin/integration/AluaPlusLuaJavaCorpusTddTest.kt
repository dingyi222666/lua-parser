package integration

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.AttributeIdentifier
import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.BlockNode
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.StatementNode
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
import io.github.dingyi222666.luaparser.source.AST2Lua
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentSymbolCapabilities
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.eclipse.lsp4j.Position as LspPosition

/**
 * Comprehensive end-to-end TDD suite for the authentic multi-file ALua+ (AndroLua+)
 * and LuaJava corpus under `src/jvmTest/resources/integration/alua-plus-corpus/`.
 *
 * Exercises:
 * 1. LuaParser (LuaVersion.ANDROLUA_5_3, strict + error recovery) and AST2Lua round-trip
 * 2. Extended ALua+ syntax probes (`probes/extended_syntax_probes.lua`)
 * 3. JvmWorkspaceEngine + LuaWorkspaceQueryFacade + LuaLanguageService configured with
 *    android.dex / android.jar + sample classes.dex + JDK reflection
 * 4. Hover audit (valid symbols AND non-symbol positions return null)
 * 5. Completion audit (activity.*, luajava.*, Java/Android classes, JavaBean properties,
 *    layout IDs, .aly property keys, cross-file require exports, DEX class members)
 * 6. Diagnostics audit across the entire workspace
 * 7. Navigation & refactoring (definition, references, signature help, document/workspace
 *    symbols, semantic tokens, formatting, prepareRename/rename)
 */
class AluaPlusLuaJavaCorpusTddTest {

    // -------------------------------------------------------------------------
    // 1. Parser (strict + recovery) & AST2Lua round-trip
    // -------------------------------------------------------------------------

    @Test
    fun corpus_lua_files_parse_strictly_and_recover_cleanly_under_androlua53() {
        val luaFiles = CORPUS_WORKSPACE_FILES.filter { it.endsWith(".lua") }
        assertTrue(luaFiles.size >= 8, "Expected at least 8 Lua files in corpus")

        for (relPath in luaFiles) {
            val source = readCorpusResource(relPath)
            val strictChunk = LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)
            val strictBad = collectBadNodes(strictChunk)
            assertTrue(strictBad.isEmpty(), "Strict parse of $relPath produced bad AST nodes: $strictBad")

            val recoveryResult = LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                .parseWithDiagnostics(source)
            assertEquals(
                emptyList(),
                recoveryResult.recoveryDiagnostics.map { "${it.range.start.line}:${it.range.start.column} ${it.message}" },
                "Recovery parse of $relPath must have zero recovery diagnostics"
            )
            val recoveryBad = collectBadNodes(recoveryResult.chunk)
            assertTrue(recoveryBad.isEmpty(), "Recovery parse of $relPath produced bad AST nodes: $recoveryBad")
        }
    }

    @Test
    fun corpus_aly_layout_files_parse_cleanly_as_return_tables() {
        val alyFiles = CORPUS_WORKSPACE_FILES.filter { it.endsWith(".aly") }
        assertEquals(listOf("layout/main_home.aly", "layout/item_card.aly"), alyFiles)

        for (relPath in alyFiles) {
            val source = readCorpusResource(relPath)
            val wrapped = "return $source"
            val strictChunk = LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(wrapped)
            assertTrue(collectBadNodes(strictChunk).isEmpty(), "Strict parse of $relPath failed")

            val recoveryResult = LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                .parseWithDiagnostics(wrapped)
            assertEquals(
                emptyList(),
                recoveryResult.recoveryDiagnostics.map { it.message },
                "Recovery parse of $relPath produced diagnostics"
            )
        }
    }

    @Test
    fun corpus_lua_files_survive_ast2lua_round_trip_reparse() {
        val printer = AST2Lua()
        val roundTripFailures = mutableListOf<String>()

        for (relPath in CORPUS_WORKSPACE_FILES.filter { it.endsWith(".lua") }) {
            val source = readCorpusResource(relPath)
            val chunk = LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)
            val printed = runCatching { printer.asCode(chunk) }.getOrElse { err ->
                roundTripFailures += "$relPath: AST2Lua threw ${err::class.simpleName}: ${err.message}"
                continue
            }
            val reparsed = LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                .parseWithDiagnostics(printed)
            if (reparsed.recoveryDiagnostics.isNotEmpty()) {
                val msgs = reparsed.recoveryDiagnostics.joinToString("; ") {
                    "L${it.range.start.line}:${it.range.start.column} ${it.message}"
                }
                roundTripFailures += "$relPath: reparse diagnostics: $msgs"
                println("[ALUA-AUDIT][AST2LUA-FAIL] $relPath => $msgs")
                println("--- PRINTED ($relPath) ---\n$printed\n--- END ---")
            } else {
                println("[ALUA-AUDIT][AST2LUA-OK] $relPath (${printed.lines().size} lines)")
            }
        }
        println("[ALUA-AUDIT][AST2LUA-SUMMARY] failures=${roundTripFailures.size}: $roundTripFailures")
        assertTrue(roundTripFailures.isEmpty(), "AST2Lua round-trip failures:\n${roundTripFailures.joinToString("\n")}")
    }

    @Test
    fun extended_alua_syntax_probes_audit() {
        val raw = readCorpusResource("probes/extended_syntax_probes.lua")
        val probes = parseProbeSections(raw)
        assertTrue(probes.size >= 12, "Expected at least 12 extended syntax probes")

        val supportedProbes = setOf(
            "MOD_ASSIGN",
            "CONCAT_ASSIGN",
            "BIT_AND_ASSIGN",
            "BIT_OR_ASSIGN",
            "BIT_XOR_ASSIGN",
            "SHL_ASSIGN",
            "SHR_ASSIGN",
            "DEFER_STATEMENT",
        )
        val printer = AST2Lua()

        for ((name, snippet) in probes) {
            val strictResult = runCatching {
                LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(snippet)
            }
            val strictErr = strictResult.exceptionOrNull()
            val recoveryResult = runCatching {
                LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                    .parseWithDiagnostics(snippet)
            }
            val recoverySummary = recoveryResult.fold(
                onSuccess = { res ->
                    val diagText = res.recoveryDiagnostics.joinToString(" | ") {
                        "L${it.range.start.line}:${it.range.start.column} ${it.message}"
                    }
                    "diags=${res.recoveryDiagnostics.size} [$diagText]"
                },
                onFailure = { err ->
                    "CRASH(${err::class.simpleName}: ${err.message})"
                }
            )
            println(
                "[ALUA-AUDIT][SYNTAX-PROBE] $name | strict=${if (strictErr == null) "PASS" else "FAIL(${strictErr.message})"} | " +
                    "recovery=$recoverySummary"
            )

            if (name in supportedProbes) {
                val chunk = strictResult.getOrElse { err ->
                    throw AssertionError("ALua+ probe $name must pass strict ANDROLUA_5_3 parse", err)
                }
                assertTrue(collectBadNodes(chunk).isEmpty(), "Strict parse of probe $name produced bad nodes")
                val rec = recoveryResult.getOrThrow()
                assertEquals(
                    emptyList(),
                    rec.recoveryDiagnostics.map { it.message },
                    "Recovery parse of probe $name must have 0 diagnostics"
                )
                val printed = printer.asCode(chunk)
                val reparsed = LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                    .parseWithDiagnostics(printed)
                assertEquals(
                    emptyList(),
                    reparsed.recoveryDiagnostics.map { it.message },
                    "AST2Lua round-trip of probe $name must reparse with 0 diagnostics:\n$printed"
                )
                for (stdVersion in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4)) {
                    val stdFailed = runCatching {
                        LuaParser(luaVersion = stdVersion, errorRecovery = false).parse(snippet)
                    }.isFailure
                    assertTrue(stdFailed, "Standard $stdVersion strict mode must reject ALua+ probe $name")
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Full Workspace Audit: Hover (valid + non-symbol positions)
    // -------------------------------------------------------------------------

    @Test
    fun hover_valid_symbols_and_rejects_non_symbol_positions_across_corpus() {
        withCorpusService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readCorpusResource("main.lua")
            val interopUri = uriOf("mods/luajava_interop.lua")
            val interopSrc = readCorpusResource("mods/luajava_interop.lua")
            val syntaxUri = uriOf("mods/alua_syntax_showcase.lua")
            val syntaxSrc = readCorpusResource("mods/alua_syntax_showcase.lua")
            val modelsUri = uriOf("mods/models.lua")
            val modelsSrc = readCorpusResource("mods/models.lua")

            // Valid symbol hovers (testing BOTH receivers and member identifiers!)
            val validProbes = listOf(
                Triple(mainUri, mainSrc, "models") to "models local in main.lua",
                Triple(mainUri, mainSrc, "createTask") to "models.createTask member in main.lua",
                Triple(mainUri, mainSrc, "getLuaDir") to "activity.getLuaDir member in main.lua",
                Triple(mainUri, mainSrc, "titleTv") to "titleTv injected layout global",
                Triple(mainUri, mainSrc, "GradientDrawable") to "GradientDrawable imported class",
                Triple(mainUri, mainSrc, "renderTasks") to "renderTasks local function",
                Triple(mainUri, mainSrc, "applySearch") to "applySearch local function",
                Triple(interopUri, interopSrc, "bindClass") to "luajava.bindClass member",
                Triple(interopUri, interopSrc, "toString") to "sb.toString member",
                Triple(interopUri, interopSrc, "exists") to "rootDir.exists member",
                Triple(interopUri, interopSrc, "LENGTH_SHORT") to "Toast.LENGTH_SHORT static field",
                Triple(syntaxUri, syntaxSrc, "priorityLabel") to "M.priorityLabel in alua_syntax_showcase.lua",
                Triple(syntaxUri, syntaxSrc, "computeMetrics") to "M.computeMetrics in alua_syntax_showcase.lua",
                Triple(modelsUri, modelsSrc, "formatTaskSummary") to "M.formatTaskSummary in models.lua",
            )
            val nullValidHovers = mutableListOf<String>()
            for ((probe, desc) in validProbes) {
                val (uri, src, needle) = probe
                val pos = lspPositionOf(src, needle)
                val hover = hoverText(service, uri, pos.line, pos.character)
                println("[ALUA-AUDIT][HOVER-VALID] $desc ($needle) => ${hover?.replace("\n", " | ")?.take(140)}")
                if (hover == null) nullValidHovers += "$desc ($needle)"
            }
            println("[ALUA-AUDIT][HOVER-VALID-SUMMARY] nulls=${nullValidHovers.size}: $nullValidHovers")

            // Non-symbol positions MUST return null (whitespace, blank lines, keywords, punctuation)
            val nonSymbolChecks = listOf(
                Triple(mainUri, lspLineOf(mainSrc, "local function renderTasks") - 1, 0) to "blank line before renderTasks",
                Triple(mainUri, lspLineOf(mainSrc, "local function renderTasks"), 0) to "'local' keyword in renderTasks",
                Triple(mainUri, lspLineOf(mainSrc, "local function renderTasks"), 6) to "'function' keyword in renderTasks",
                Triple(mainUri, lspLineOf(mainSrc, "local function renderTasks"), mainSrc.lineText(lspLineOf(mainSrc, "local function renderTasks")).indexOf('(')) to "'(' of renderTasks",
                Triple(mainUri, lspLineOf(mainSrc, "statusTv.text = string.format"), 0) to "indentation inside renderTasks",
                Triple(mainUri, lspLineOf(mainSrc, "submitBtn.onClick = function(v)"), mainSrc.lineText(lspLineOf(mainSrc, "submitBtn.onClick = function(v)")).indexOf('=')) to "'=' before callback",
                Triple(mainUri, lspLineOf(mainSrc, "submitBtn.onClick = function(v)"), mainSrc.lineText(lspLineOf(mainSrc, "submitBtn.onClick = function(v)")).indexOf("function")) to "'function' keyword of callback",
                Triple(mainUri, lspLineOf(mainSrc, "if code == 200 and items ~= nil then"), 6) to "'if' keyword inside nested callback",
                Triple(mainUri, lspLineOf(mainSrc, "  .setCornerRadius(16)"), 0) to "indentation in fluent GradientDrawable chain",
                Triple(mainUri, lspLineOf(mainSrc, "  .setCornerRadius(16)"), 2) to "'.' in fluent GradientDrawable chain",
                Triple(mainUri, lspLineOf(mainSrc, "-- JavaBean property sugar"), 0) to "comment line in main.lua",
                Triple(modelsUri, lspLineOf(modelsSrc, "local function") .takeIf { it >= 0 } ?: lspLineOf(modelsSrc, "function M.createTask"), 0) to "'function' keyword in models.lua",
                Triple(modelsUri, lspLineOf(modelsSrc, "    id = id,"), 0) to "indentation inside returned table",
                Triple(modelsUri, lspLineOf(modelsSrc, "    id = id,"), 7) to "'=' inside returned table",
                Triple(modelsUri, lspLineOf(modelsSrc, "function M.createFilter") - 1, 0) to "blank line before createFilter",
                Triple(syntaxUri, lspLineOf(syntaxSrc, "  switch level do"), 2) to "'switch' keyword",
                Triple(syntaxUri, lspLineOf(syntaxSrc, "    case 1 then"), 4) to "'case' keyword",
                Triple(syntaxUri, lspLineOf(syntaxSrc, "      continue"), 6) to "'continue' keyword",
            )

            val leakedHovers = mutableListOf<String>()
            for ((loc, desc) in nonSymbolChecks) {
                val (uri, line, col) = loc
                if (line < 0 || col < 0) continue
                val got = hoverText(service, uri, line, col)
                if (got != null) {
                    val entry = "$desc (L${line + 1}:C${col + 1}) leaked => ${got.replace("\n", " | ").take(100)}"
                    leakedHovers += entry
                    println("[ALUA-AUDIT][HOVER-LEAK] $entry")
                }
            }
            println("[ALUA-AUDIT][HOVER-NONSYMBOL-SUMMARY] leaks=${leakedHovers.size}")
            assertTrue(nullValidHovers.isEmpty(), "Missing hovers on valid symbols:\n${nullValidHovers.joinToString("\n")}")
            assertTrue(leakedHovers.isEmpty(), "Non-symbol hover leaks:\n${leakedHovers.joinToString("\n")}")
        }
    }

    // -------------------------------------------------------------------------
    // 3. Completion Audit across all ALua+ & LuaJava surfaces
    // -------------------------------------------------------------------------

    @Test
    fun completions_audit_all_alua_luajava_layout_require_and_dex_surfaces() {
        val (snapshot, queries) = buildWorkspaceSnapshot()
        val hasAndroidFramework = findAndroidDexFile() != null || File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH).isFile
        val hasClassesDex = findSampleClassesDexFile() != null
        println("[ALUA-AUDIT][ENV] hasAndroidFramework=$hasAndroidFramework hasClassesDex=$hasClassesDex androidDex=${findAndroidDexFile()?.path} androidJar=${JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH}")

        fun completeAfter(relPath: String, needle: String, occurrence: Int = 1): List<String> {
            val source = readCorpusResource(relPath)
            val pos = positionAfter(source, needle, occurrence)
            return queries.completions(VirtualPath.of(relPath), pos).map { it.label }
        }

        fun completeAt(relPath: String, needle: String, occurrence: Int = 1): List<String> {
            val source = readCorpusResource(relPath)
            val pos = positionOf(source, needle, occurrence)
            return queries.completions(VirtualPath.of(relPath), pos).map { it.label }
        }

        val probes = linkedMapOf<String, Pair<List<String>, List<String>>>(
            "activity.*" to (
                completeAfter("main.lua", "activity.") to
                    listOf("getLuaDir", "setContentView", "setTitle", "setTheme", "getSharedData", "setSharedData", "runOnUiThread", "newActivity", "actionBar")
                ),
            "luajava.*" to (
                completeAfter("mods/luajava_interop.lua", "luajava.") to
                    listOf("bindClass", "newInstance", "new", "createProxy", "override", "astable", "newArray", "createArray", "loadLib", "instanceof", "getContext", "coding", "clear", "package")
                ),
            "StringBuilder instance" to (
                completeAfter("mods/luajava_interop.lua", "sb.") to
                    listOf("append", "toString", "length")
                ),
            "ArrayList instance" to (
                completeAfter("mods/luajava_interop.lua", "list.") to
                    listOf("add", "get", "size", "clear")
                ),
            "File instance" to (
                completeAfter("mods/luajava_interop.lua", "rootDir.") to
                    listOf("exists", "mkdirs", "getAbsolutePath")
                ),
            "GradientDrawable fluent" to (
                completeAfter("main.lua", "GradientDrawable()\n  .") to
                    listOf("setShape", "setCornerRadius", "setColor", "setStroke")
                ),
            "Http.*" to (
                completeAfter("mods/async_and_http.lua", "Http.") to
                    listOf("get", "post", "download", "delete", "setHeader")
                ),
            "LuaAdapter instance" to (
                completeAfter("mods/adapter_and_dialog.lua", "adapter.") to
                    listOf("add", "clear", "notifyDataSetChanged", "getCount")
                ),
            "LuaDialog instance" to (
                completeAfter("mods/adapter_and_dialog.lua", "dialog.") to
                    listOf("setTitle", "setMessage", "setView", "show")
                ),
            "LuaTimer instance" to (
                completeAfter("mods/async_and_http.lua", "luaTimer.") to
                    listOf("start", "stop", "setPeriod", "setEnabled")
                ),
            "LuaThread instance" to (
                completeAfter("mods/async_and_http.lua", "luaThread.") to
                    listOf("start", "quit", "call", "set", "get")
                ),
            "LuaRunnable instance" to (
                completeAfter("mods/async_and_http.lua", "luaRunnable.") to
                    listOf("start", "run", "quit")
                ),
            "Ticker instance" to (
                completeAfter("mods/async_and_http.lua", "nativeTicker.") to
                    listOf("setPeriod", "start", "stop", "isRun")
                ),
            "cjson module" to (
                completeAfter("mods/async_and_http.lua", "cjson.") to
                    listOf("decode", "encode")
                ),
            "json module" to (
                completeAfter("mods/async_and_http.lua", "return json.") to
                    listOf("decode", "encode")
                ),
            "Pattern matcher" to (
                completeAfter("mods/luajava_interop.lua", "matcher.") to
                    listOf("matches", "find", "group")
                ),
            "AlertDialog.Builder" to (
                completeAfter("mods/luajava_interop.lua", "builder\n    .") to
                    listOf("setTitle", "setMessage", "setCancelable", "show")
                ),
            "luajava.override(Handler) result (mainHandler)" to (
                completeAt("mods/luajava_interop.lua", "return mainHandler") to
                    listOf("mainHandler")
                ),
            "Handler(Looper.getMainLooper()) (directHandler)" to (
                completeAfter("mods/luajava_interop.lua", "directHandler.") to
                    listOf("post", "sendMessage", "obtainMessage")
                ),
            "titleTv (layout global TextView)" to (
                completeAfter("main.lua", "titleTv.") to
                    listOf("setText", "getText", "text", "textColor", "setTextColor", "setVisibility")
                ),
            "submitBtn (layout global Button)" to (
                completeAfter("main.lua", "submitBtn.") to
                    listOf("setText", "setOnClickListener", "onClick")
                ),
            "holder.itemTitle (loadlayout ids)" to (
                completeAfter("mods/adapter_and_dialog.lua", "holder.") to
                    listOf("itemTitle", "itemMeta", "itemCard", "itemDone")
                ),
            "rootTable.inlineCaption (inline loadlayout)" to (
                completeAfter("mods/adapter_and_dialog.lua", "rootTable.") to
                    listOf("inlineRoot", "inlineCaption")
                ),
            "require mods.async_and_http" to (
                completeAfter("main.lua", "asyncHttp.") to
                    listOf("fetchTasksAsync", "postTaskPayload", "downloadAttachment", "runBackgroundTask", "spawnWorkerThread")
                ),
            "require mods.models" to (
                completeAfter("main.lua", "models.") to
                    listOf("createTask", "createFilter", "filterItems", "formatTaskSummary", "applyFilter")
                ),
            "DEX StaggeredGridLayoutManager instance" to (
                completeAfter("mods/dex_plugin_usage.lua", "grid:") to
                    listOf("getSpanCount", "getOrientation", "setSpanCount")
                ),
            "DEX LuaRecyclerAdapter instance" to (
                completeAfter("mods/dex_plugin_usage.lua", "state.adapter:") to
                    listOf("notifyDataSetChanged", "notifyItemChanged", "getItemCount")
                ),
            "ALY TextView property keys" to (
                completeAt("layout/main_home.aly", "textSize") to
                    listOf("text", "textSize", "textColor", "id", "layout_width")
                ),
            "Global layout IDs in main.lua" to (
                completeAt("main.lua", "titleTv") to
                    listOf("titleTv", "subtitleTv", "submitBtn", "searchEd", "taskListView")
                ),
        )

        for ((label, pair) in probes) {
            val (actual, expected) = pair
            val present = expected.filter { it in actual }
            val missing = expected.filter { it !in actual }
            println("[ALUA-AUDIT][COMPLETION] $label | total=${actual.size} | hit=$present | missing=$missing")
        }

        // Core hard assertions (Wave-2 strict lock for G-03 through G-09)
        assertTrue("bindClass" in probes.getValue("luajava.*").first)
        assertTrue("newInstance" in probes.getValue("luajava.*").first)
        assertTrue("new" in probes.getValue("luajava.*").first)
        assertTrue("createProxy" in probes.getValue("luajava.*").first)
        assertTrue("override" in probes.getValue("luajava.*").first)
        assertTrue("astable" in probes.getValue("luajava.*").first)
        // G-08: luajava.coding / clear / package
        assertTrue("coding" in probes.getValue("luajava.*").first, "G-08: missing luajava.coding")
        assertTrue("clear" in probes.getValue("luajava.*").first, "G-08: missing luajava.clear")
        assertTrue("package" in probes.getValue("luajava.*").first, "G-08: missing luajava.package")
        assertTrue("append" in probes.getValue("StringBuilder instance").first)
        assertTrue("toString" in probes.getValue("StringBuilder instance").first)
        // G-06: luajava.new(ArrayList)
        assertTrue(
            listOf("add", "get", "size", "clear").all { it in probes.getValue("ArrayList instance").first },
            "G-06: expected ArrayList methods on luajava.new(ArrayList), got ${probes.getValue("ArrayList instance").first}"
        )
        assertTrue("exists" in probes.getValue("File instance").first)
        assertTrue("fetchTasksAsync" in probes.getValue("require mods.async_and_http").first)
        assertTrue("createTask" in probes.getValue("require mods.models").first)
        assertTrue("getLuaDir" in probes.getValue("activity.*").first)
        assertTrue("setContentView" in probes.getValue("activity.*").first)
        assertTrue("get" in probes.getValue("Http.*").first)
        assertTrue("post" in probes.getValue("Http.*").first)
        assertTrue("download" in probes.getValue("Http.*").first)
        assertTrue("show" in probes.getValue("LuaDialog instance").first)
        assertTrue("setPeriod" in probes.getValue("Ticker instance").first)
        // G-05: LuaAdapter / LuaTimer / LuaThread / LuaRunnable constructors
        assertTrue(
            listOf("add", "clear", "notifyDataSetChanged", "getCount").all { it in probes.getValue("LuaAdapter instance").first },
            "G-05: expected LuaAdapter methods, got ${probes.getValue("LuaAdapter instance").first}"
        )
        assertTrue(
            listOf("start", "stop", "setPeriod", "setEnabled").all { it in probes.getValue("LuaTimer instance").first },
            "G-05: expected LuaTimer methods, got ${probes.getValue("LuaTimer instance").first}"
        )
        assertTrue(
            listOf("start", "quit", "call", "set", "get").all { it in probes.getValue("LuaThread instance").first },
            "G-05: expected LuaThread methods, got ${probes.getValue("LuaThread instance").first}"
        )
        assertTrue(
            listOf("start", "run", "quit").all { it in probes.getValue("LuaRunnable instance").first },
            "G-05: expected LuaRunnable methods, got ${probes.getValue("LuaRunnable instance").first}"
        )
        // G-07: json and cjson stdlib modules
        assertTrue(
            listOf("decode", "encode").all { it in probes.getValue("cjson module").first },
            "G-07: expected cjson decode/encode, got ${probes.getValue("cjson module").first}"
        )
        assertTrue(
            listOf("decode", "encode").all { it in probes.getValue("json module").first },
            "G-07: expected json decode/encode, got ${probes.getValue("json module").first}"
        )
        if (hasAndroidFramework) {
            assertTrue("setShape" in probes.getValue("GradientDrawable fluent").first)
            assertTrue("setText" in probes.getValue("titleTv (layout global TextView)").first)
            // G-03: write-only JavaBean setter & ALua+ onClick listener property sugar
            assertTrue(
                "textColor" in probes.getValue("titleTv (layout global TextView)").first,
                "G-03: expected write-only JavaBean property 'textColor' on titleTv"
            )
            assertTrue(
                "onClick" in probes.getValue("submitBtn (layout global Button)").first,
                "G-03: expected ALua+ event listener property 'onClick' on submitBtn"
            )
            assertTrue("titleTv" in probes.getValue("Global layout IDs in main.lua").first)
            assertTrue("itemTitle" in probes.getValue("holder.itemTitle (loadlayout ids)").first)
            assertTrue("inlineCaption" in probes.getValue("rootTable.inlineCaption (inline loadlayout)").first)
            assertTrue("textColor" in probes.getValue("ALY TextView property keys").first)
        }
        if (hasClassesDex) {
            assertTrue("getSpanCount" in probes.getValue("DEX StaggeredGridLayoutManager instance").first)
            assertTrue("getItemCount" in probes.getValue("DEX LuaRecyclerAdapter instance").first)
            // G-04: DEX subclass inheritance (LuaRecyclerAdapter -> RecyclerView$Adapter)
            assertTrue(
                "notifyDataSetChanged" in probes.getValue("DEX LuaRecyclerAdapter instance").first,
                "G-04: expected inherited notifyDataSetChanged on DEX LuaRecyclerAdapter"
            )
            assertTrue(
                "notifyItemChanged" in probes.getValue("DEX LuaRecyclerAdapter instance").first,
                "G-04: expected inherited notifyItemChanged on DEX LuaRecyclerAdapter"
            )
        }
        // Probe luajava.override(Handler, {...}) member completion & json/cjson require hover
        val overrideHover = queries.hover(
            VirtualPath.of("mods/luajava_interop.lua"),
            positionOf(readCorpusResource("mods/luajava_interop.lua"), "mainHandler")
        )
        println("[ALUA-AUDIT][TYPE-PROBE] mainHandler (luajava.override) => ${overrideHover?.typeInfo?.displayName}")
        if (hasAndroidFramework) {
            assertTrue(
                overrideHover?.typeInfo?.displayName?.contains("Handler") == true,
                "G-06: expected android.os.Handler for luajava.override(Handler, ...), got ${overrideHover?.typeInfo?.displayName}"
            )
        }
        val jsonHover = queries.hover(
            VirtualPath.of("mods/async_and_http.lua"),
            positionOf(readCorpusResource("mods/async_and_http.lua"), "return json.decode") + 7
        )
        println("[ALUA-AUDIT][TYPE-PROBE] json (require 'json') => ${jsonHover?.typeInfo?.displayName}")
        assertTrue(
            jsonHover?.typeInfo?.displayName?.contains("json") == true,
            "G-07: expected json module hover, got ${jsonHover?.typeInfo?.displayName}"
        )
        val cjsonHover = queries.hover(
            VirtualPath.of("mods/async_and_http.lua"),
            positionOf(readCorpusResource("mods/async_and_http.lua"), "cjson.decode")
        )
        println("[ALUA-AUDIT][TYPE-PROBE] cjson (require 'cjson') => ${cjsonHover?.typeInfo?.displayName}")
        assertTrue(
            cjsonHover?.typeInfo?.displayName?.contains("cjson") == true,
            "G-07: expected cjson module hover, got ${cjsonHover?.typeInfo?.displayName}"
        )
        val luaAdapterHover = queries.hover(
            VirtualPath.of("mods/adapter_and_dialog.lua"),
            positionOf(readCorpusResource("mods/adapter_and_dialog.lua"), "local adapter = LuaAdapter") + 6
        )
        println("[ALUA-AUDIT][TYPE-PROBE] LuaAdapter(...) local => ${luaAdapterHover?.typeInfo?.displayName}")
        assertTrue(
            luaAdapterHover?.typeInfo?.displayName?.contains("LuaAdapter") == true,
            "G-05: expected com.androlua.LuaAdapter, got ${luaAdapterHover?.typeInfo?.displayName}"
        )
        val arrayListHover = queries.hover(
            VirtualPath.of("mods/luajava_interop.lua"),
            positionOf(readCorpusResource("mods/luajava_interop.lua"), "list.add")
        )
        println("[ALUA-AUDIT][TYPE-PROBE] luajava.new(ArrayList) local => ${arrayListHover?.typeInfo?.displayName}")
        assertTrue(
            arrayListHover?.typeInfo?.displayName?.contains("ArrayList") == true,
            "G-06: expected java.util.ArrayList for luajava.new(ArrayList), got ${arrayListHover?.typeInfo?.displayName}"
        )
        val luaDrawableHover = queries.hover(
            VirtualPath.of("mods/adapter_and_dialog.lua"),
            positionOf(readCorpusResource("mods/adapter_and_dialog.lua"), "return drawable") + 7
        )
        println("[ALUA-AUDIT][TYPE-PROBE] LuaDrawable(fn) local => ${luaDrawableHover?.typeInfo?.displayName}")
        assertTrue(
            luaDrawableHover?.typeInfo?.displayName?.contains("LuaDrawable") == true,
            "G-05: expected com.androlua.LuaDrawable, got ${luaDrawableHover?.typeInfo?.displayName}"
        )
        assertNotNull(snapshot)
    }

    // -------------------------------------------------------------------------
    // 4. Diagnostics Audit (check for false positives on valid ALua+ & LuaJava)
    // -------------------------------------------------------------------------

    @Test
    fun diagnostics_audit_across_entire_alua_workspace() {
        withCorpusService { service, uriOf ->
            var totalDiagnostics = 0
            val allFileDiagnostics = mutableListOf<String>()
            val errorDiagnostics = mutableListOf<String>()
            for (relPath in CORPUS_WORKSPACE_FILES) {
                val uri = uriOf(relPath)
                val diags = service.diagnosticsForUri(uri).diagnostics
                totalDiagnostics += diags.size
                println("[ALUA-AUDIT][DIAG-FILE] $relPath => count=${diags.size}")
                for (d in diags) {
                    val code = if (d.code?.isLeft == true) d.code.left else d.code?.right?.toString()
                    val formatted = "$relPath:L${d.range.start.line + 1}:C${d.range.start.character + 1} " +
                        "[${d.severity}][$code] ${d.message}"
                    println("[ALUA-AUDIT][DIAG] $formatted")
                    if (d.severity == org.eclipse.lsp4j.DiagnosticSeverity.Error) {
                        errorDiagnostics += formatted
                    }
                    allFileDiagnostics += formatted
                }
            }
            println("[ALUA-AUDIT][DIAG-TOTAL] total=$totalDiagnostics")
            assertTrue(
                errorDiagnostics.isEmpty(),
                "Expected 0 Error diagnostics across ALua+ corpus (G-03/G-04); got:\n${errorDiagnostics.joinToString("\n")}"
            )
            assertTrue(
                allFileDiagnostics.isEmpty(),
                "Expected 0 diagnostics across ALL ALua+ corpus files (including mods/alua_syntax_showcase.lua); got:\n${allFileDiagnostics.joinToString("\n")}"
            )
        }
    }

    // -------------------------------------------------------------------------
    // 5. Navigation & Refactoring Audit (definition, references, signature help,
    //    document/workspace symbols, semantic tokens, formatting, rename)
    // -------------------------------------------------------------------------

    @Test
    fun navigation_and_refactoring_audit_across_corpus() {
        withCorpusService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readCorpusResource("main.lua")
            val modelsUri = uriOf("mods/models.lua")
            val modelsSrc = readCorpusResource("mods/models.lua")
            val syntaxUri = uriOf("mods/alua_syntax_showcase.lua")
            val syntaxSrc = readCorpusResource("mods/alua_syntax_showcase.lua")
            val interopUri = uriOf("mods/luajava_interop.lua")
            val interopSrc = readCorpusResource("mods/luajava_interop.lua")

            // 1) Cross-file goto-definition: main.lua -> mods/models.lua#createTask
            val createTaskUsePos = lspPositionOf(mainSrc, "createTask")
            val defs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), createTaskUsePos))
            println("[ALUA-AUDIT][DEF] main.lua createTask => ${defs.map { "${it.uri}:L${it.range.start.line + 1}" }}")

            // 1b) Also check definition on `require("mods.models")` string literal
            val reqModPos = lspPositionOf(mainSrc, "mods.models")
            val reqDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), reqModPos))
            println("[ALUA-AUDIT][DEF] main.lua require(mods.models) => ${reqDefs.map { "${it.uri}:L${it.range.start.line + 1}" }}")

            // 2) Local goto-definition: main.lua renderTasks call -> local function renderTasks
            val renderUsePos = lspPositionOf(mainSrc, "renderTasks", occurrence = 2)
            val localDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), renderUsePos))
            println("[ALUA-AUDIT][DEF] main.lua renderTasks => ${localDefs.map { "${it.uri}:L${it.range.start.line + 1}" }}")

            // 3) JVM goto-definition: luajava_interop.lua toString
            val sbPos = lspPositionOf(interopSrc, "toString")
            val jvmDefs = service.definition(DefinitionParams(TextDocumentIdentifier(interopUri), sbPos))
            println("[ALUA-AUDIT][DEF] luajava_interop.lua toString => ${jvmDefs.map { "${it.uri}:L${it.range.start.line + 1}" }}")

            // 4) References: renderTasks in main.lua + createTask across workspace
            val renderDefPos = lspPositionOf(mainSrc, "renderTasks", occurrence = 1)
            val renderRefs = service.references(
                ReferenceParams(TextDocumentIdentifier(mainUri), renderDefPos, ReferenceContext(true))
            )
            println("[ALUA-AUDIT][REFS] renderTasks => count=${renderRefs.size}")

            val createTaskDefPos = lspPositionOf(modelsSrc, "createTask")
            val crossRefs = service.references(
                ReferenceParams(TextDocumentIdentifier(modelsUri), createTaskDefPos, ReferenceContext(true))
            )
            println("[ALUA-AUDIT][REFS] models.createTask => count=${crossRefs.size} files=${crossRefs.map { it.uri }.distinct()}")

            // 5) Signature help (on CALL sites!)
            val sigPos1 = lspPositionAfter(mainSrc, "models.createTask(1, ")
            val sig1 = service.signatureHelp(SignatureHelpParams(TextDocumentIdentifier(mainUri), sigPos1))
            println("[ALUA-AUDIT][SIG] models.createTask => label=${sig1?.signatures?.firstOrNull()?.label} activeParam=${sig1?.activeParameter}")

            val sigPos2 = lspPositionAfter(mainSrc, "loadlayout(")
            val sig2 = service.signatureHelp(SignatureHelpParams(TextDocumentIdentifier(mainUri), sigPos2))
            println("[ALUA-AUDIT][SIG] loadlayout => label=${sig2?.signatures?.firstOrNull()?.label} activeParam=${sig2?.activeParameter}")

            val sigPos3 = lspPositionAfter(mainSrc, "renderTasks(filtered")
            val sig3 = service.signatureHelp(SignatureHelpParams(TextDocumentIdentifier(mainUri), sigPos3))
            println("[ALUA-AUDIT][SIG] renderTasks call => label=${sig3?.signatures?.firstOrNull()?.label} activeParam=${sig3?.activeParameter}")

            // 6) Document symbols (flat + hierarchical)
            val flatSymbols = service.documentSymbols(mainUri)
            val hierSymbols = service.hierarchicalDocumentSymbols(mainUri)
            println("[ALUA-AUDIT][DOC-SYM] main.lua flat=${flatSymbols.size} hier=${hierSymbols.size} names=${flatSymbols.map { it.name }.take(15)}")

            // 7) Workspace symbols
            val wsPriority = service.workspaceSymbols("priorityLabel")
            val wsFetch = service.workspaceSymbols("fetchTasksAsync")
            println("[ALUA-AUDIT][WS-SYM] priorityLabel=${wsPriority.map { it.name }} fetchTasksAsync=${wsFetch.map { it.name }}")

            // 8) Semantic tokens
            val mainTokens = service.semanticTokensFull(SemanticTokensParams(TextDocumentIdentifier(mainUri)))
            val syntaxTokens = service.semanticTokensFull(SemanticTokensParams(TextDocumentIdentifier(syntaxUri)))
            println("[ALUA-AUDIT][SEM-TOK] main=${mainTokens.data.size / 5} tokens, alua_syntax_showcase=${syntaxTokens.data.size / 5} tokens")

            // 9) Formatting
            val formatFailures = mutableListOf<String>()
            for (rel in listOf("main.lua", "mods/models.lua", "mods/alua_syntax_showcase.lua", "mods/luajava_interop.lua")) {
                val uri = uriOf(rel)
                val edits = service.formatting(
                    DocumentFormattingParams(TextDocumentIdentifier(uri), FormattingOptions(2, true))
                )
                val formatted = edits.firstOrNull()?.newText
                val reparseDiags = if (formatted != null) {
                    LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                        .parseWithDiagnostics(formatted).recoveryDiagnostics
                } else emptyList()
                println("[ALUA-AUDIT][FORMAT] $rel edits=${edits.size} reparseDiags=${reparseDiags.size} ${reparseDiags.map { "L${it.range.start.line}:${it.message}" }}")
                if (reparseDiags.isNotEmpty()) formatFailures += "$rel: ${reparseDiags.map { it.message }}"
            }

            // 10) PrepareRename + Rename on local function `renderTasks`
            val prepare = service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(mainUri), renderDefPos))
            val renameEdit = service.rename(RenameParams(TextDocumentIdentifier(mainUri), renderDefPos, "updateTaskList"))
            val editCount = renameEdit.changes?.values?.sumOf { it.size } ?: 0
            println("[ALUA-AUDIT][RENAME] renderTasks => prepare=${prepare != null} totalEdits=$editCount")

            assertTrue(defs.any { it.uri.endsWith("mods/models.lua") }, "Expected cross-file definition in mods/models.lua; got $defs")
            assertTrue(reqDefs.any { it.uri.endsWith("mods/models.lua") }, "Expected require('mods.models') definition in mods/models.lua; got $reqDefs")
            assertTrue(localDefs.any { it.uri == mainUri }, "Expected local definition in main.lua; got $localDefs")
            assertTrue(jvmDefs.any { it.uri.contains("StringBuilder") }, "Expected JVM definition for toString; got $jvmDefs")
            assertTrue(renderRefs.size >= 4, "Expected >= 4 references for renderTasks; got ${renderRefs.size}")
            assertNotNull(sig1, "Expected signatureHelp for models.createTask")
            assertEquals(1, sig1.activeParameter)
            assertNotNull(sig2, "Expected signatureHelp for loadlayout")
            assertNotNull(sig3, "Expected signatureHelp for renderTasks")
            assertTrue(flatSymbols.any { it.name == "renderTasks" }, "Missing renderTasks in documentSymbols")
            assertTrue(flatSymbols.any { it.name == "onCreateOptionsMenu" }, "Missing onCreateOptionsMenu in documentSymbols")
            assertTrue(wsPriority.any { it.name.contains("priorityLabel") }, "Missing priorityLabel in workspaceSymbols")
            assertTrue(wsFetch.any { it.name.contains("fetchTasksAsync") }, "Missing fetchTasksAsync in workspaceSymbols")
            // G-10: workspaceSymbols must not emit duplicates for `function M.foo()`
            assertEquals(1, wsPriority.size, "G-10: expected 1 workspaceSymbol for priorityLabel; got ${wsPriority.map { "${it.name}:${it.kind}@${it.location.uri}:${it.location.range.start.line}" }}")
            assertEquals(1, wsFetch.size, "G-10: expected 1 workspaceSymbol for fetchTasksAsync; got ${wsFetch.map { "${it.name}:${it.kind}@${it.location.uri}:${it.location.range.start.line}" }}")
            assertTrue(mainTokens.data.isNotEmpty() && mainTokens.data.size % 5 == 0)
            assertTrue(syntaxTokens.data.isNotEmpty() && syntaxTokens.data.size % 5 == 0)
            assertNotNull(prepare, "prepareRename on renderTasks must succeed")
            assertTrue(editCount >= 4, "Expected >= 4 rename edits for renderTasks; got $editCount")
            assertTrue(formatFailures.isEmpty(), "Formatting failures: $formatFailures")
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun withCorpusService(block: (LuaLanguageService, (String) -> String) -> Unit) {
        val tempRoot: Path = Files.createTempDirectory("alua-plus-corpus-ws-")
        val uris = linkedMapOf<String, String>()
        val metadata = buildCorpusMetadata()
        val service = LuaLanguageService(initialWorkspaceMetadata = metadata)
        try {
            for (relPath in CORPUS_WORKSPACE_FILES) {
                val target = tempRoot.resolve(relPath)
                target.parent?.createDirectories()
                target.writeText(readCorpusResource(relPath))
                uris[relPath] = target.toUri().toString()
            }
            service.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(tempRoot.toUri().toString(), "alua-plus-corpus"))
                    capabilities = ClientCapabilities().apply {
                        textDocument = TextDocumentClientCapabilities().apply {
                            documentSymbol = DocumentSymbolCapabilities().apply {
                                hierarchicalDocumentSymbolSupport = true
                            }
                        }
                    }
                }
            )
            check(service.awaitWorkspaceReady()) { "Background workspace build did not finish" }
            // Open .aly layout files first, then .lua files
            val ordered = CORPUS_WORKSPACE_FILES.sortedBy { if (it.endsWith(".aly")) 0 else 1 }
            for (relPath in ordered) {
                val uri = uris.getValue(relPath)
                val content = readCorpusResource(relPath)
                service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, content)))
            }
            block(service) { relPath -> uris.getValue(relPath) }
        } finally {
            service.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    private fun buildWorkspaceSnapshot(): Pair<WorkspaceSnapshot, LuaWorkspaceQueryFacade> {
        val files = linkedMapOf<VirtualPath, String>()
        for (relPath in CORPUS_WORKSPACE_FILES) {
            files[VirtualPath.of(relPath)] = readCorpusResource(relPath)
        }
        val engine = JvmWorkspaceEngine()
        val result = engine.build(
            LuaWorkspaceInput(
                files = files,
                metadata = buildCorpusMetadata()
            )
        )
        return result.snapshot to LuaWorkspaceQueryFacade(result.snapshot)
    }

    private fun buildCorpusMetadata(): Map<String, String> = buildMap {
        findAndroidDexFile()?.let { put(JvmWorkspaceConfiguration.ANDROID_DEX_METADATA_KEY, it.path) }
            ?: File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH)
                .takeIf(File::isFile)
                ?.let { put(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY, it.path) }
        findSampleClassesDexFile()?.let { put(JvmWorkspaceConfiguration.CLASSPATH_METADATA_KEY, it.path) }
    }

    private fun readCorpusResource(relPath: String): String {
        val resourcePath = "/integration/alua-plus-corpus/$relPath"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test resource: $resourcePath")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private operator fun Position.plus(colDelta: Int): Position = Position(line, column + colDelta)

    private fun hoverText(service: LuaLanguageService, uri: String, line: Int, character: Int): String? {
        val hover: Hover = service.hover(HoverParams(TextDocumentIdentifier(uri), LspPosition(line, character)))
            ?: return null
        val contents = hover.contents ?: return null
        return if (contents.isRight) {
            contents.right?.value
        } else {
            contents.left?.joinToString("\n") { it.toString() }
        }
    }

    private fun lspLineOf(source: String, needle: String): Int {
        return source.lines().indexOfFirst { it.contains(needle) }
    }

    private fun String.lineText(zeroBasedLine: Int): String = lines().getOrElse(zeroBasedLine) { "" }

    private fun positionOf(source: String, needle: String, occurrence: Int = 1): Position {
        val index = indexOfOccurrence(source, needle, occurrence)
        return offsetToOneBasedPosition(source, index)
    }

    private fun positionAfter(source: String, needle: String, occurrence: Int = 1): Position {
        val index = indexOfOccurrence(source, needle, occurrence) + needle.length
        return offsetToOneBasedPosition(source, index)
    }

    private fun lspPositionOf(source: String, needle: String, occurrence: Int = 1): LspPosition {
        val p = positionOf(source, needle, occurrence)
        return LspPosition(p.line - 1, p.column - 1)
    }

    private fun lspPositionAfter(source: String, needle: String, occurrence: Int = 1): LspPosition {
        val p = positionAfter(source, needle, occurrence)
        return LspPosition(p.line - 1, p.column - 1)
    }

    private fun indexOfOccurrence(source: String, needle: String, occurrence: Int): Int {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            check(idx >= 0) { "Needle '$needle' (occurrence #$occurrence) not found" }
            from = idx + needle.length
        }
        return idx
    }

    private fun offsetToOneBasedPosition(source: String, offset: Int): Position {
        var line = 1
        var col = 1
        for (i in 0 until offset.coerceAtMost(source.length)) {
            if (source[i] == '\n') {
                line++
                col = 1
            } else {
                col++
            }
        }
        return Position(line, col)
    }

    private fun parseProbeSections(raw: String): List<Pair<String, String>> {
        val sections = mutableListOf<Pair<String, StringBuilder>>()
        for (line in raw.lines()) {
            if (line.startsWith("-- PROBE:")) {
                sections += line.removePrefix("-- PROBE:").trim() to StringBuilder()
            } else if (sections.isNotEmpty()) {
                sections.last().second.appendLine(line)
            }
        }
        return sections.map { (name, sb) -> name to sb.toString().trim() }
    }

    private fun collectBadNodes(chunk: ChunkNode): List<String> {
        val bad = mutableListOf<String>()
        val visitor = object : ASTVisitor<Unit> {
            private fun record(node: BaseASTNode) {
                if (node.bad) bad += "${node::class.simpleName}@L${node.range.start.line}:${node.range.start.column}"
            }

            override fun visitChunkNode(node: ChunkNode, value: Unit) {
                record(node)
                super<ASTVisitor>.visitChunkNode(node, value)
            }

            override fun visitBlockNode(node: BlockNode, value: Unit) {
                record(node)
                super<ASTVisitor>.visitBlockNode(node, value)
            }

            override fun visitStatementNode(node: StatementNode, value: Unit) {
                record(node)
                super<ASTVisitor>.visitStatementNode(node, value)
            }

            override fun visitExpressionNode(node: ExpressionNode, value: Unit) {
                record(node)
                super<ASTVisitor>.visitExpressionNode(node, value)
            }

            override fun visitAttributeIdentifier(identifier: AttributeIdentifier, value: Unit) {
                record(identifier)
            }
        }
        visitor.visitChunkNode(chunk, Unit)
        return bad
    }

    private companion object {
        val CORPUS_WORKSPACE_FILES = listOf(
            "init.lua",
            "layout/main_home.aly",
            "layout/item_card.aly",
            "mods/models.lua",
            "mods/alua_syntax_showcase.lua",
            "mods/luajava_interop.lua",
            "mods/async_and_http.lua",
            "mods/adapter_and_dialog.lua",
            "mods/dex_plugin_usage.lua",
            "main.lua",
        )

        fun locateRepoFile(vararg relativePaths: String): File? {
            var dir: File? = File(System.getProperty("user.dir")).absoluteFile
            var depth = 0
            while (dir != null && depth < 6) {
                for (rel in relativePaths) {
                    val candidate = File(dir, rel)
                    if (candidate.isFile) return candidate
                }
                dir = dir.parentFile
                depth++
            }
            return null
        }

        fun findAndroidDexFile(): File? {
            val env = System.getenv("LUA_ANDROID_DEX")?.let(::File)?.takeIf(File::isFile)
            return env ?: locateRepoFile(
                "android/sample/build/generated/assets/androidFrameworkDex/android.dex",
                "android/sample/src/main/assets/android.dex"
            )
        }

        fun findSampleClassesDexFile(): File? {
            return locateRepoFile(
                "android/sample/src/main/assets/project/libs/classes.dex",
                "tools/monaco-lsp-demo/workspace/libs/classes.dex"
            )
        }
    }
}
