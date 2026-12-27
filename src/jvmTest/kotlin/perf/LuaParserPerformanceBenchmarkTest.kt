package perf

import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.lsp.LspDocumentContext
import io.github.dingyi222666.luaparser.lsp.LspInlayHintProvider
import io.github.dingyi222666.luaparser.lsp.LspSemanticTokensProvider
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.StringCallExpression
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.semantic.api.SymbolKind as SemanticSymbolKind
import io.github.dingyi222666.luaparser.semantic.model.DefaultSemanticModel
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceEngine
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceDelta
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import io.github.dingyi222666.luaparser.source.AST2Lua
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position as LspPosition
import org.eclipse.lsp4j.Range as LspRange
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.SemanticTokensDeltaParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reproducible JVM microbenchmark suite for lexer, parser, AST2Lua, semantic pipeline,
 * workspace engine (cold & incremental), and LuaLanguageService hot LSP operations.
 *
 * Emits structured `BENCH:` lines to stdout and enforces generous regression guard ceilings
 * while staying fast (<10s total) during `:jvmTest`.
 */
class LuaParserPerformanceBenchmarkTest {

    private data class ProjectFile(
        val relPath: String,
        val content: String,
        val bytes: Int,
    )

    private fun loadWorkspaceFiles(): List<ProjectFile> {
        val ws = File("tools/monaco-lsp-demo/workspace")
        assertTrue(ws.isDirectory, "Expected workspace directory at ${ws.path}")
        val files = ws.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".lua") || it.name.endsWith(".aly")) }
            .filterNot { it.invariantSeparatorsPath.contains("/libs/") || it.invariantSeparatorsPath.contains("/image/") }
            .sortedBy { it.invariantSeparatorsPath }
            .map { file ->
                val content = file.readText()
                ProjectFile(
                    relPath = file.relativeTo(ws).invariantSeparatorsPath,
                    content = content,
                    bytes = content.toByteArray(Charsets.UTF_8).size,
                )
            }
            .toList()
        assertTrue(files.size == 12, "Expected 12 workspace .lua/.aly files, found ${files.size}")
        return files
    }

    private fun emitBench(
        name: String,
        totalMs: Double,
        ops: Int,
        totalBytes: Long? = null,
        extra: String = "",
    ) {
        val avgMs = if (ops > 0) totalMs / ops else totalMs
        val throughputPart = if (totalBytes != null && totalMs > 0.0) {
            val mbPerSec = (totalBytes.toDouble() / (1024.0 * 1024.0)) / (totalMs / 1000.0)
            String.format(Locale.US, " throughput_mb_s=%.2f", mbPerSec)
        } else {
            ""
        }
        val extraPart = if (extra.isNotBlank()) " $extra" else ""
        println(
            String.format(
                Locale.US,
                "BENCH: %-36s total_ms=%8.2f avg_ms=%7.3f ops=%5d%s%s",
                name,
                totalMs,
                avgMs,
                ops,
                throughputPart,
                extraPart,
            )
        )
    }

    @Test
    fun benchmarkUpstreamAndroluaCorpusCheckerRegressionGuard() {
        val parser = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true)
        val pipeline = SemanticPipeline()
        val upstreamDir = File("src/jvmTest/resources/parser/upstream/androlua")
        assertTrue(upstreamDir.isDirectory, "Expected upstream AndroLua corpus at ${upstreamDir.path}")
        val upstreamFiles = upstreamDir.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".lua") || it.name.endsWith(".aly")) }
            .sortedBy { it.invariantSeparatorsPath }
            .map { file ->
                val rel = file.relativeTo(upstreamDir).invariantSeparatorsPath
                val content = file.readText()
                Triple(rel, content, parser.parseWorkspaceSnippetWithDiagnostics(content).chunk)
            }
            .toList()
        assertTrue(upstreamFiles.size >= 24, "Expected >=24 upstream AndroLua files, found ${upstreamFiles.size}")

        // Warmup once across corpus
        for ((_, _, chunk) in upstreamFiles) {
            pipeline.analyze(chunk)
        }

        var totalMs = 0.0
        var worstFile = ""
        var worstMs = 0.0
        var httpMs = 0.0
        var httpDiags = -1
        var ftpDiags = -1
        val totalBytes = upstreamFiles.sumOf { it.second.toByteArray(Charsets.UTF_8).size.toLong() }

        for ((rel, _, chunk) in upstreamFiles) {
            val t0 = System.nanoTime()
            val diags = pipeline.analyze(chunk).model.getDiagnostics().size
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            totalMs += elapsedMs
            if (elapsedMs > worstMs) {
                worstMs = elapsedMs
                worstFile = rel
            }
            if (rel == "lua/http.lua") {
                httpMs = elapsedMs
                httpDiags = diags
            } else if (rel == "lua/ftp.lua") {
                ftpDiags = diags
            }
        }

        emitBench(
            name = "upstream_androlua_corpus",
            totalMs = totalMs,
            ops = upstreamFiles.size,
            totalBytes = totalBytes,
            extra = String.format(Locale.US, "worst=%s(%.2fms) http=%.2fms", worstFile, worstMs, httpMs)
        )
        assertEquals(5, httpDiags, "Expected stable diagnostic count on upstream lua/http.lua")
        assertEquals(13, ftpDiags, "Expected stable diagnostic count on upstream lua/ftp.lua")
        // Formerly 4,878ms on lua/http.lua due to exponential cycle re-evaluation; guard tightly enough to catch regressions.
        assertTrue(httpMs < 500.0, "lua/http.lua checker regression guard exceeded: ${httpMs}ms")
        assertTrue(worstMs < 500.0, "Worst upstream AndroLua file ($worstFile) exceeded 500ms: ${worstMs}ms")
        assertTrue(totalMs < 5_000.0, "Upstream AndroLua corpus total exceeded 5000ms: ${totalMs}ms")
    }

    @Test
    fun benchmarkLexerParserAst2LuaAndSemanticPipeline() {
        val files = loadWorkspaceFiles()
        val corpusBytes = files.sumOf { it.bytes.toLong() }

        // 1. LuaLexer throughput (500x real project files)
        repeat(20) {
            for (f in files) {
                val lexer = LuaLexer(f.content)
                while (lexer.nextToken() != LuaTokenTypes.EOF) {
                    // warmup
                }
            }
        }
        val lexerRounds = 500
        var tokenCount = 0L
        val lexStart = System.nanoTime()
        repeat(lexerRounds) {
            for (f in files) {
                val lexer = LuaLexer(f.content)
                while (lexer.nextToken() != LuaTokenTypes.EOF) {
                    tokenCount++
                }
            }
        }
        val lexMs = (System.nanoTime() - lexStart) / 1_000_000.0
        emitBench(
            name = "lexer_500x_workspace",
            totalMs = lexMs,
            ops = lexerRounds * files.size,
            totalBytes = corpusBytes * lexerRounds,
            extra = "tokens=$tokenCount",
        )
        assertTrue(lexMs < 15_000.0, "Lexer 500x regression guard exceeded: ${lexMs}ms")

        // 2. LuaParser strict & recovery throughput
        val luaOnlyFiles = files.filter { it.relPath.endsWith(".lua") }
        val luaOnlyBytes = luaOnlyFiles.sumOf { it.bytes.toLong() }
        val strictParser = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false)
        val recoveryParser = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true)

        // Warmup
        repeat(10) {
            for (f in luaOnlyFiles) strictParser.parse(f.content)
            for (f in files) recoveryParser.parseWorkspaceSnippetWithDiagnostics(f.content)
        }

        val parseRounds = 80
        var strictNodes = 0
        val strictStart = System.nanoTime()
        repeat(parseRounds) {
            for (f in luaOnlyFiles) {
                strictNodes += strictParser.parse(f.content).body.statements.size
            }
        }
        val strictMs = (System.nanoTime() - strictStart) / 1_000_000.0
        emitBench(
            name = "parser_strict_80x_lua",
            totalMs = strictMs,
            ops = parseRounds * luaOnlyFiles.size,
            totalBytes = luaOnlyBytes * parseRounds,
            extra = "topStmts=$strictNodes",
        )
        assertTrue(strictMs < 15_000.0, "Strict parser regression guard exceeded: ${strictMs}ms")

        var recoveryNodes = 0
        val recoveryStart = System.nanoTime()
        repeat(parseRounds) {
            for (f in files) {
                recoveryNodes += recoveryParser.parseWorkspaceSnippetWithDiagnostics(f.content).chunk.body.statements.size
            }
        }
        val recoveryMs = (System.nanoTime() - recoveryStart) / 1_000_000.0
        emitBench(
            name = "parser_recovery_80x_workspace",
            totalMs = recoveryMs,
            ops = parseRounds * files.size,
            totalBytes = corpusBytes * parseRounds,
            extra = "topStmts=$recoveryNodes",
        )
        assertTrue(recoveryMs < 15_000.0, "Recovery parser regression guard exceeded: ${recoveryMs}ms")

        // 3. AST2Lua round-trip throughput
        val parsedChunks = luaOnlyFiles.map { f -> f to strictParser.parse(f.content) }
        repeat(5) {
            for ((_, chunk) in parsedChunks) AST2Lua().asCode(chunk)
        }
        val ast2LuaRounds = 60
        var emittedChars = 0L
        val ast2LuaStart = System.nanoTime()
        repeat(ast2LuaRounds) {
            for ((_, chunk) in parsedChunks) {
                emittedChars += AST2Lua().asCode(chunk).length
            }
        }
        val ast2LuaMs = (System.nanoTime() - ast2LuaStart) / 1_000_000.0
        emitBench(
            name = "ast2lua_60x_lua",
            totalMs = ast2LuaMs,
            ops = ast2LuaRounds * parsedChunks.size,
            totalBytes = luaOnlyBytes * ast2LuaRounds,
            extra = "chars=$emittedChars",
        )
        assertTrue(ast2LuaMs < 15_000.0, "AST2Lua regression guard exceeded: ${ast2LuaMs}ms")

        // 4. SemanticPipeline single-file analysis throughput
        val pipeline = SemanticPipeline()
        val allChunks = files.map { f -> f to recoveryParser.parseWorkspaceSnippetWithDiagnostics(f.content).chunk }
        repeat(3) {
            for ((_, chunk) in allChunks) pipeline.analyze(chunk)
        }
        val semRounds = 15
        var diagCount = 0
        val semStart = System.nanoTime()
        repeat(semRounds) {
            for ((_, chunk) in allChunks) {
                diagCount += pipeline.analyze(chunk).model.getDiagnostics().size
            }
        }
        val semMs = (System.nanoTime() - semStart) / 1_000_000.0
        emitBench(
            name = "semantic_pipeline_15x_workspace",
            totalMs = semMs,
            ops = semRounds * allChunks.size,
            totalBytes = corpusBytes * semRounds,
            extra = "diags=$diagCount",
        )
        assertTrue(semMs < 20_000.0, "SemanticPipeline regression guard exceeded: ${semMs}ms")

        // 4b. SemanticPipeline sub-phase breakdown (15x across 12 workspace files)
        val commentPass = io.github.dingyi222666.luaparser.semantic.comments.CommentAttachPass()
        val binderPass = io.github.dingyi222666.luaparser.semantic.binder.BinderPass()
        val typeResolver = io.github.dingyi222666.luaparser.semantic.types.resolve.TypeResolver()
        val checkerPass = io.github.dingyi222666.luaparser.semantic.checker.CheckerPass()
        val modelBuilder = io.github.dingyi222666.luaparser.semantic.model.SemanticModelBuilder()
        var commentNs = 0L
        var binderNs = 0L
        var resolveNs = 0L
        var checkerNs = 0L
        var modelNs = 0L
        repeat(semRounds) {
            for ((_, chunk) in allChunks) {
                val t0 = System.nanoTime()
                val comments = commentPass.attach(chunk)
                val t1 = System.nanoTime()
                val bound = binderPass.bind(chunk, comments)
                val t2 = System.nanoTime()
                val resolved = typeResolver.resolve(bound)
                val t3 = System.nanoTime()
                val checked = checkerPass.check(chunk, resolved)
                val t4 = System.nanoTime()
                modelBuilder.build(chunk, checked.binder, checked.diagnostics)
                val t5 = System.nanoTime()
                commentNs += (t1 - t0)
                binderNs += (t2 - t1)
                resolveNs += (t3 - t2)
                checkerNs += (t4 - t3)
                modelNs += (t5 - t4)
            }
        }
        val phaseTotalMs = (commentNs + binderNs + resolveNs + checkerNs + modelNs) / 1_000_000.0
        emitBench(
            name = "semantic_subphases_15x",
            totalMs = phaseTotalMs,
            ops = semRounds * allChunks.size,
            extra = String.format(
                Locale.US,
                "comment=%.1fms binder=%.1fms resolve=%.1fms checker=%.1fms model=%.1fms",
                commentNs / 1_000_000.0,
                binderNs / 1_000_000.0,
                resolveNs / 1_000_000.0,
                checkerNs / 1_000_000.0,
                modelNs / 1_000_000.0,
            ),
        )
    }

    @Test
    fun benchmarkWorkspaceEngineColdAndIncrementalUpdates() {
        val files = loadWorkspaceFiles()
        val fileMap = files.associate { VirtualPath.of(it.relPath) to it.content }

        // Profiling subclass recording per-stage timings
        val stageTotalsNs = linkedMapOf<String, Long>()
        fun createProfiledEngine() = object : LuaWorkspaceEngine() {
            override val includeAndroidFramework: Boolean = false
            override fun <T> analysisStage(stage: String, path: VirtualPath?, action: () -> T): T {
                val t0 = System.nanoTime()
                return try {
                    action()
                } finally {
                    val elapsed = System.nanoTime() - t0
                    stageTotalsNs[stage] = (stageTotalsNs[stage] ?: 0L) + elapsed
                }
            }
        }

        // Cold build
        val coldEngine = createProfiledEngine()
        val coldStart = System.nanoTime()
        val coldBuild = coldEngine.build(
            LuaWorkspaceInput(
                files = fileMap,
                standardLibraryOverlayVersion = LuaVersion.ANDROLUA_5_3,
            )
        )
        val coldMs = (System.nanoTime() - coldStart) / 1_000_000.0
        val coldStages = stageTotalsNs.entries.joinToString(",") { (k, v) ->
            String.format(Locale.US, "%s=%.1fms", k, v / 1_000_000.0)
        }
        emitBench(
            name = "workspace_cold_build_12files",
            totalMs = coldMs,
            ops = 1,
            extra = "stages=[$coldStages]",
        )
        assertTrue(coldMs < 20_000.0, "Workspace cold build regression guard exceeded: ${coldMs}ms")

        // Incremental body-only edit (comment / local inside function body in main.lua)
        val mainPath = VirtualPath.of("main.lua")
        val mainOriginal = fileMap.getValue(mainPath)
        var snapshot = coldBuild.snapshot
        val bodyEditRounds = 10
        stageTotalsNs.clear()
        val bodyStart = System.nanoTime()
        var bodyAffectedTotal = 0
        repeat(bodyEditRounds) { i ->
            val edited = mainOriginal.replace(
                "--清空缓存",
                "--清空缓存_iter_$i"
            )
            val res = coldEngine.update(
                previous = snapshot,
                delta = WorkspaceDelta(upserts = mapOf(mainPath to edited)),
            )
            snapshot = res.snapshot
            bodyAffectedTotal += res.affectedDocuments.size
        }
        val bodyMs = (System.nanoTime() - bodyStart) / 1_000_000.0
        val bodyStages = stageTotalsNs.entries.joinToString(",") { (k, v) ->
            String.format(Locale.US, "%s=%.1fms", k, v / 1_000_000.0)
        }
        emitBench(
            name = "workspace_incr_body_edit",
            totalMs = bodyMs,
            ops = bodyEditRounds,
            extra = "avgAffected=${bodyAffectedTotal / bodyEditRounds} stages=[$bodyStages]",
        )
        assertTrue(bodyMs / bodyEditRounds < 2_000.0, "Incremental body edit regression guard exceeded: ${bodyMs / bodyEditRounds}ms/op")

        // Incremental export-surface edit (mods/util.lua adds/changes exported helper)
        val utilPath = VirtualPath.of("mods/util.lua")
        val utilOriginal = fileMap.getValue(utilPath)
        val exportEditRounds = 5
        stageTotalsNs.clear()
        val exportStart = System.nanoTime()
        var exportAffectedTotal = 0
        repeat(exportEditRounds) { i ->
            val edited = utilOriginal + "\nfunction _benchExport_$i() return $i end\n"
            val res = coldEngine.update(
                previous = snapshot,
                delta = WorkspaceDelta(upserts = mapOf(utilPath to edited)),
            )
            snapshot = res.snapshot
            exportAffectedTotal += res.affectedDocuments.size
        }
        val exportMs = (System.nanoTime() - exportStart) / 1_000_000.0
        val exportStages = stageTotalsNs.entries.joinToString(",") { (k, v) ->
            String.format(Locale.US, "%s=%.1fms", k, v / 1_000_000.0)
        }
        emitBench(
            name = "workspace_incr_export_edit",
            totalMs = exportMs,
            ops = exportEditRounds,
            extra = "avgAffected=${exportAffectedTotal / exportEditRounds} stages=[$exportStages]",
        )
        assertTrue(exportMs / exportEditRounds < 4_000.0, "Incremental export edit regression guard exceeded: ${exportMs / exportEditRounds}ms/op")
    }

    @Test
    fun benchmarkLanguageServiceHotLspOperations() {
        val files = loadWorkspaceFiles()
        val service = LuaLanguageService()
        try {
            service.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder("file:///workspace", "workspace"))
                }
            )
            val openStart = System.nanoTime()
            for (f in files) {
                service.didOpen(
                    DidOpenTextDocumentParams(
                        TextDocumentItem("file:///workspace/${f.relPath}", "lua", 1, f.content)
                    )
                )
            }
            val openMs = (System.nanoTime() - openStart) / 1_000_000.0
            emitBench("lsp_didOpen_12files", openMs, files.size)

            val mainUri = "file:///workspace/main.lua"
            val mainContent = files.first { it.relPath == "main.lua" }.content
            val mainLines = mainContent.lines()

            // Find concrete positions in main.lua
            val activityLine = mainLines.indexOfFirst { it.startsWith("activity.") }
            assertTrue(activityLine >= 0, "Expected 'activity.' line in main.lua")
            val activityDotChar = "activity.".length

            val adaptersLine = mainLines.indexOfFirst { it.contains("adapters[type]") }
            assertTrue(adaptersLine >= 0, "Expected 'adapters[type]' line in main.lua")
            val adaptersChar = mainLines[adaptersLine].indexOf("adapters") + 2

            val commentLine = mainLines.indexOfFirst { it.trimStart().startsWith("--") }
            assertTrue(commentLine >= 0, "Expected comment line in main.lua")

            // 1. completion (cold)
            val compColdStart = System.nanoTime()
            val compCold = service.completion(mainUri, activityLine, activityDotChar)
            val compColdMs = (System.nanoTime() - compColdStart) / 1_000_000.0
            emitBench("lsp_completion_cold", compColdMs, 1, extra = "items=${compCold.items.size}")
            assertTrue(compColdMs < 5_000.0, "LSP cold completion regression guard exceeded: ${compColdMs}ms")

            // 2. completion (warm)
            val compWarmRounds = 20
            var warmItems = 0
            val compWarmStart = System.nanoTime()
            repeat(compWarmRounds) {
                warmItems = service.completion(mainUri, activityLine, activityDotChar).items.size
            }
            val compWarmMs = (System.nanoTime() - compWarmStart) / 1_000_000.0
            emitBench("lsp_completion_warm", compWarmMs, compWarmRounds, extra = "items=$warmItems")
            assertTrue(compWarmMs / compWarmRounds < 1_000.0, "LSP warm completion regression guard exceeded")

            // 3. hover (symbol)
            val hoverRounds = 30
            var symbolHoverNonNull = 0
            val hoverSymStart = System.nanoTime()
            repeat(hoverRounds) {
                if (service.hover(HoverParams(TextDocumentIdentifier(mainUri), LspPosition(adaptersLine, adaptersChar))) != null) {
                    symbolHoverNonNull++
                }
            }
            val hoverSymMs = (System.nanoTime() - hoverSymStart) / 1_000_000.0
            emitBench("lsp_hover_symbol", hoverSymMs, hoverRounds, extra = "hits=$symbolHoverNonNull")
            assertTrue(hoverSymMs / hoverRounds < 500.0, "LSP symbol hover regression guard exceeded")

            // 4. hover (non-symbol)
            val hoverNonSymStart = System.nanoTime()
            repeat(hoverRounds) {
                service.hover(HoverParams(TextDocumentIdentifier(mainUri), LspPosition(commentLine, 1)))
            }
            val hoverNonSymMs = (System.nanoTime() - hoverNonSymStart) / 1_000_000.0
            emitBench("lsp_hover_non_symbol", hoverNonSymMs, hoverRounds)
            assertTrue(hoverNonSymMs / hoverRounds < 500.0, "LSP non-symbol hover regression guard exceeded")

            // 5. semanticTokens/full (first call + warm cache)
            val semTokRounds = 10
            var tokenInts = 0
            val semTokStart = System.nanoTime()
            repeat(semTokRounds) {
                tokenInts = service.semanticTokensFull(SemanticTokensParams(TextDocumentIdentifier(mainUri))).data.size
            }
            val semTokMs = (System.nanoTime() - semTokStart) / 1_000_000.0
            emitBench("lsp_semanticTokens_full", semTokMs, semTokRounds, extra = "dataInts=$tokenInts")
            assertTrue(semTokMs / semTokRounds < 500.0, "LSP semanticTokens/full regression guard exceeded")

            // 5b. semanticTokens/full (warm-only) & semanticTokens/full/delta (warm-only)
            val semTokWarmRounds = 20
            val semTokWarmStart = System.nanoTime()
            var lastResultId: String? = null
            repeat(semTokWarmRounds) {
                val res = service.semanticTokensFull(SemanticTokensParams(TextDocumentIdentifier(mainUri)))
                tokenInts = res.data.size
                lastResultId = res.resultId
            }
            val semTokWarmMs = (System.nanoTime() - semTokWarmStart) / 1_000_000.0
            emitBench("lsp_semanticTokens_full_warm", semTokWarmMs, semTokWarmRounds, extra = "dataInts=$tokenInts")

            val semDeltaStart = System.nanoTime()
            repeat(semTokWarmRounds) {
                val delta = service.semanticTokensFullDelta(
                    SemanticTokensDeltaParams(TextDocumentIdentifier(mainUri), lastResultId!!)
                )
                assertTrue(delta.isRight && delta.right.edits.isEmpty())
            }
            val semDeltaMs = (System.nanoTime() - semDeltaStart) / 1_000_000.0
            emitBench("lsp_semanticTokens_delta_warm", semDeltaMs, semTokWarmRounds)

            // 6. references
            val refRounds = 15
            var refCount = 0
            val refStart = System.nanoTime()
            repeat(refRounds) {
                refCount = service.references(
                    ReferenceParams(
                        TextDocumentIdentifier(mainUri),
                        LspPosition(adaptersLine, adaptersChar),
                        ReferenceContext(true),
                    )
                ).size
            }
            val refMs = (System.nanoTime() - refStart) / 1_000_000.0
            emitBench("lsp_references", refMs, refRounds, extra = "refs=$refCount")
            assertTrue(refMs / refRounds < 1_000.0, "LSP references regression guard exceeded")

            // 7. documentSymbol
            val docSymRounds = 30
            var docSymCount = 0
            val docSymStart = System.nanoTime()
            repeat(docSymRounds) {
                docSymCount = service.documentSymbols(mainUri).size
            }
            val docSymMs = (System.nanoTime() - docSymStart) / 1_000_000.0
            emitBench("lsp_documentSymbol", docSymMs, docSymRounds, extra = "symbols=$docSymCount")
            assertTrue(docSymMs / docSymRounds < 500.0, "LSP documentSymbol regression guard exceeded")

            // 8. inlayHint
            val inlayRounds = 15
            var hintCount = 0
            val fullRange = LspRange(LspPosition(0, 0), LspPosition(mainLines.size, 0))
            val inlayStart = System.nanoTime()
            repeat(inlayRounds) {
                hintCount = service.inlayHints(
                    InlayHintParams(TextDocumentIdentifier(mainUri), fullRange)
                ).size
            }
            val inlayMs = (System.nanoTime() - inlayStart) / 1_000_000.0
            emitBench("lsp_inlayHint", inlayMs, inlayRounds, extra = "hints=$hintCount")
            assertTrue(inlayMs / inlayRounds < 1_000.0, "LSP inlayHint regression guard exceeded")

            // 8b. inlayHint (warm-only)
            val inlayWarmRounds = 20
            val inlayWarmStart = System.nanoTime()
            repeat(inlayWarmRounds) {
                hintCount = service.inlayHints(
                    InlayHintParams(TextDocumentIdentifier(mainUri), fullRange)
                ).size
            }
            val inlayWarmMs = (System.nanoTime() - inlayWarmStart) / 1_000_000.0
            emitBench("lsp_inlayHint_warm", inlayWarmMs, inlayWarmRounds, extra = "hints=$hintCount")

            // 9. formatting
            val fmtRounds = 15
            var editCount = 0
            val fmtStart = System.nanoTime()
            repeat(fmtRounds) {
                editCount = service.formatting(
                    DocumentFormattingParams(TextDocumentIdentifier(mainUri), FormattingOptions(2, true))
                ).size
            }
            val fmtMs = (System.nanoTime() - fmtStart) / 1_000_000.0
            emitBench("lsp_formatting", fmtMs, fmtRounds, extra = "edits=$editCount")
            assertTrue(fmtMs / fmtRounds < 1_000.0, "LSP formatting regression guard exceeded")

            // 10. Cold (uncached) provider microbenchmarks & 100% differential parity across all 12 files
            val snapshotField = LuaLanguageService::class.java.getDeclaredField("snapshot").apply { isAccessible = true }
            val snapshot = snapshotField.get(service) as io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
            val facade = LuaWorkspaceQueryFacade(snapshot)
            val mainPath = snapshot.files.keys.first { it.value.endsWith("main.lua") }
            val mainSemanticFile = snapshot.files.getValue(mainPath).semanticFile!!

            // Warmup JIT for cold provider passes
            repeat(3) {
                LspSemanticTokensProvider.encodeSemanticTokens(mainContent, mainSemanticFile)
                LspInlayHintProvider.collectParameterInlayHints(
                    context = LspDocumentContext(mainPath, mainContent, mainSemanticFile, mainSemanticFile.chunk),
                    requestRange = fullRange,
                    signatureHelp = { p, pos -> facade.signatureHelp(p, pos) }
                )
            }

            val semColdRounds = 15
            var semColdInts = 0
            val semColdStart = System.nanoTime()
            repeat(semColdRounds) {
                semColdInts = LspSemanticTokensProvider.encodeSemanticTokens(mainContent, mainSemanticFile).size
            }
            val semColdMs = (System.nanoTime() - semColdStart) / 1_000_000.0
            emitBench("lsp_semanticTokens_full_cold", semColdMs, semColdRounds, extra = "dataInts=$semColdInts")

            val inlayColdRounds = 15
            var inlayColdHints = 0
            val inlayColdStart = System.nanoTime()
            repeat(inlayColdRounds) {
                inlayColdHints = LspInlayHintProvider.collectParameterInlayHints(
                    context = LspDocumentContext(mainPath, mainContent, mainSemanticFile, mainSemanticFile.chunk),
                    requestRange = fullRange,
                    signatureHelp = { p, pos -> facade.signatureHelp(p, pos) }
                ).size
            }
            val inlayColdMs = (System.nanoTime() - inlayColdStart) / 1_000_000.0
            emitBench("lsp_inlayHint_cold", inlayColdMs, inlayColdRounds, extra = "hints=$inlayColdHints")

            // Strict 100% bit-for-bit parity verification across all 12 real workspace files
            var verifiedFiles = 0
            for (f in files) {
                val vPath = snapshot.files.keys.firstOrNull {
                    it.value == f.relPath || it.value.endsWith("/${f.relPath}")
                } ?: continue
                val semFile = snapshot.files[vPath]?.semanticFile ?: continue
                verifiedFiles++
                val fastTokens = LspSemanticTokensProvider.encodeSemanticTokens(f.content, semFile)
                val refTokens = referenceEncodeSemanticTokens(f.content, semFile)
                assertEquals(
                    refTokens,
                    fastTokens,
                    "Semantic tokens mismatch on ${f.relPath}"
                )

                val docLines = f.content.lines().size
                val docRange = LspRange(LspPosition(0, 0), LspPosition(docLines, 0))
                val fastHints = LspInlayHintProvider.collectParameterInlayHints(
                    context = LspDocumentContext(vPath, f.content, semFile, semFile.chunk),
                    requestRange = docRange,
                    signatureHelp = { p, pos -> facade.signatureHelp(p, pos) }
                )
                val refHints = referenceCollectInlayHints(vPath, semFile, docRange, facade)
                assertEquals(
                    refHints.map { Triple(it.position, it.label.left, it.kind) },
                    fastHints.map { Triple(it.position, it.label.left, it.kind) },
                    "Inlay hints mismatch on ${f.relPath}"
                )
            }
            assertEquals(12, verifiedFiles, "Expected differential parity verification across all 12 workspace files")
        } finally {
            // Shutdown background threads cleanly
            val closeMethod = LuaLanguageService::class.java.declaredMethods.firstOrNull { it.name.startsWith("close") }
            closeMethod?.apply { isAccessible = true }?.invoke(service)
        }
    }

    /** Reference unoptimized semantic-tokens encoder (calls full `getSymbolForNode` per identifier). */
    private fun referenceEncodeSemanticTokens(source: String, semanticFile: WorkspaceSemanticFile): List<Int> {
        if (source.isEmpty()) return emptyList()
        data class Key(val line: Int, val col: Int, val name: String)
        data class Tok(val line: Int, val col: Int, val len: Int, val type: Int)
        val params = hashSetOf<Key>()
        val funcs = hashSetOf<Key>()
        val model = semanticFile.model as DefaultSemanticModel
        semanticFile.identifiers.forEach { id ->
            val key = Key(id.range.start.line, id.range.start.column, id.name)
            when (model.getSymbolForNode(id)?.kind) {
                SemanticSymbolKind.PARAMETER -> params += key
                SemanticSymbolKind.FUNCTION, SemanticSymbolKind.METHOD -> funcs += key
                else -> Unit
            }
        }
        val abs = mutableListOf<Tok>()
        val lexer = LuaLexer(source)
        var prevFn = false
        var pendingCall = false
        val lineBreaks = charArrayOf('\n', '\r')
        while (true) {
            val type = lexer.nextToken()
            if (type == LuaTokenTypes.EOF) break
            if (type == LuaTokenTypes.WHITE_SPACE || type == LuaTokenTypes.NEW_LINE) continue
            if (type == LuaTokenTypes.BAD_CHARACTER) { prevFn = false; pendingCall = false; continue }
            val mapped = when (type) {
                LuaTokenTypes.NAME -> {
                    val key = Key(lexer.tokenLine, lexer.tokenColumn + 1, lexer.tokenText.toString())
                    when {
                        key in params -> 3
                        key in funcs || prevFn -> 1
                        else -> 2
                    }
                }
                LuaTokenTypes.SHORT_COMMENT, LuaTokenTypes.BLOCK_COMMENT,
                LuaTokenTypes.DOC_COMMENT, LuaTokenTypes.SHEBANG_CONTENT -> 6
                LuaTokenTypes.STRING, LuaTokenTypes.LONG_STRING -> 4
                LuaTokenTypes.NUMBER -> 5
                LuaTokenTypes.AND, LuaTokenTypes.BREAK, LuaTokenTypes.CASE, LuaTokenTypes.CONTINUE,
                LuaTokenTypes.DEFAULT, LuaTokenTypes.DO, LuaTokenTypes.ELSE, LuaTokenTypes.ELSEIF,
                LuaTokenTypes.END, LuaTokenTypes.FALSE, LuaTokenTypes.FOR, LuaTokenTypes.FUNCTION,
                LuaTokenTypes.GOTO, LuaTokenTypes.IF, LuaTokenTypes.IN, LuaTokenTypes.LAMBDA,
                LuaTokenTypes.LOCAL, LuaTokenTypes.NIL, LuaTokenTypes.NOT, LuaTokenTypes.OR,
                LuaTokenTypes.REPEAT, LuaTokenTypes.RETURN, LuaTokenTypes.SWITCH, LuaTokenTypes.THEN,
                LuaTokenTypes.TRUE, LuaTokenTypes.UNTIL, LuaTokenTypes.WHEN, LuaTokenTypes.WHILE -> 0
                else -> null
            }
            if (type == LuaTokenTypes.FUNCTION || type == LuaTokenTypes.LAMBDA) {
                prevFn = true; pendingCall = false
            } else if (type == LuaTokenTypes.NAME) {
                prevFn = false; pendingCall = true
            } else if (type == LuaTokenTypes.LPAREN) {
                if (pendingCall) {
                    abs.lastOrNull()?.takeIf { it.type == 2 }?.let { abs[abs.lastIndex] = it.copy(type = 1) }
                }
                prevFn = false; pendingCall = false
            } else if (type != LuaTokenTypes.DOT && type != LuaTokenTypes.COLON) {
                prevFn = false; pendingCall = false
            }
            if (mapped == null) continue
            val text = lexer.tokenText
            var line = (lexer.tokenLine - 1).coerceAtLeast(0)
            var col = lexer.tokenColumn.coerceAtLeast(0)
            var idx = 0
            while (idx < text.length) {
                val end = text.indexOfAny(lineBreaks, idx).takeIf { it >= 0 } ?: text.length
                if (end > idx) abs += Tok(line, col, end - idx, mapped)
                if (end >= text.length) break
                idx = if (text[end] == '\r' && end + 1 < text.length && text[end + 1] == '\n') end + 2 else end + 1
                line++; col = 0
            }
        }
        val ordered = abs.sortedWith(compareBy<Tok> { it.line }.thenBy { it.col })
        val data = ArrayList<Int>(ordered.size * 5)
        var pl = 0; var pc = 0
        for (t in ordered) {
            val dl = t.line - pl
            val ds = if (dl == 0) t.col - pc else t.col
            data += dl; data += ds; data += t.len; data += t.type; data += 0
            pl = t.line; pc = t.col
        }
        return data
    }

    /** Reference unoptimized inlay-hint collector (calls full `signatureHelp` per call expression). */
    private fun referenceCollectInlayHints(
        path: VirtualPath,
        semFile: WorkspaceSemanticFile,
        range: LspRange,
        facade: LuaWorkspaceQueryFacade
    ): List<org.eclipse.lsp4j.InlayHint> {
        val bareIdent = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val calls = mutableListOf<CallExpression>()
        val visitor = object : ASTVisitor<Unit> {
            override fun visitAttributeIdentifier(
                identifier: io.github.dingyi222666.luaparser.parser.ast.node.AttributeIdentifier,
                value: Unit
            ) = Unit
            override fun visitCallExpression(node: CallExpression, value: Unit) {
                calls += node
                super.visitCallExpression(node, value)
            }
        }
        visitor.visitChunkNode(semFile.chunk, Unit)
        return calls.flatMap { call ->
            val args = (call.base as? StringCallExpression)?.arguments.orEmpty() + call.arguments
            if (args.isEmpty()) return@flatMap emptyList()
            val help = facade.signatureHelp(path, args.first().range.start) ?: return@flatMap emptyList()
            val sig = help.signatures.getOrNull(help.activeSignature.coerceAtLeast(0))
                ?: help.signatures.firstOrNull() ?: return@flatMap emptyList()
            val names = sig.parameters.mapNotNull { p ->
                val t = p.label.trim()
                val c = t.indexOf(':')
                if (c > 0) t.substring(0, c).trim().trimEnd('?').takeIf { it.isNotEmpty() && it != "..." }
                else t.takeIf { bareIdent.matches(it) }
            }
            if (names.isEmpty()) return@flatMap emptyList()
            val offset = if ((call.base as? MemberExpression)?.indexer == ":" && names.firstOrNull() == "self") 1 else 0
            args.mapIndexedNotNull { i, arg ->
                val name = names.getOrNull(offset + i) ?: return@mapIndexedNotNull null
                if (name.isBlank() || name == "...") return@mapIndexedNotNull null
                val pos = LspPosition(arg.range.start.line - 1, arg.range.start.column - 1)
                if (pos.line < 0 || pos.character < 0 || pos.line > range.end.line) return@mapIndexedNotNull null
                org.eclipse.lsp4j.InlayHint(pos, org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft("$name:")).apply {
                    kind = org.eclipse.lsp4j.InlayHintKind.Parameter
                    paddingRight = true
                }
            }
        }
    }
}
