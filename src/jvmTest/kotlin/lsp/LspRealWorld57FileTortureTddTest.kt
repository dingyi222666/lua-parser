package lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.lsp.LuaWorkspaceService
import io.github.dingyi222666.luaparser.parser.LuaParser
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentHighlightParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.FoldingRange
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.LinkedEditingRangeParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.SelectionRange
import org.eclipse.lsp4j.SelectionRangeParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-LSP torture test across all 82 real-world open-source Lua & ALY files checked into
 * `src/jvmTest/resources/parser/upstream/{androlua,realworld,emmylua}`:
 * - 32 AndroLua+ `.lua` / `.aly` files
 * - 25 real-world ecosystem/Penlight/Luacheck files
 * - 25 EmmyLua / LuaLS meta & edge files
 *
 * Exercises every major LSP endpoint on a real [LuaLanguageService] (with host `android.jar`
 * configured when present) and enforces strict protocol invariants, zero hover leaks on
 * blank/whitespace/comment positions, and per-request timing guards.
 */
class LspRealWorld57FileTortureTddTest {

    private data class CorpusFile(
        val group: String,
        val relPath: String,
        val file: File
    )

    private data class SamplePos(
        val line: Int,
        val character: Int,
        val kind: String,
        val snippet: String
    )

    private data class TimingRecord(
        val file: String,
        val endpoint: String,
        val durationMs: Long
    )

    private companion object {
        private const val MAX_SINGLE_REQUEST_MS = 1_000L
        private const val SEMANTIC_TOKEN_TYPE_COUNT = 7 // Keyword..Comment in SEMANTIC_TOKENS_LEGEND

        private val PUNCTUATION_TOKENS = setOf(
            LuaTokenTypes.LPAREN,
            LuaTokenTypes.RPAREN,
            LuaTokenTypes.LCURLY,
            LuaTokenTypes.RCURLY,
            LuaTokenTypes.LBRACK,
            LuaTokenTypes.RBRACK,
            LuaTokenTypes.COMMA,
            LuaTokenTypes.SEMI,
            LuaTokenTypes.ASSIGN,
            LuaTokenTypes.PLUS,
            LuaTokenTypes.MINUS,
            LuaTokenTypes.MULT,
            LuaTokenTypes.DIV,
            LuaTokenTypes.DOT,
            LuaTokenTypes.COLON
        )

        private val FORMAT_REPRESENTATIVE_SUFFIXES = setOf(
            "androlua/lua/base64.lua",
            "androlua/lua/hex.lua",
            "androlua/lua/check.lua",
            "androlua/lua/permission.lua",
            "androlua/aly/plugin-item.aly",
            "androlua/aly/project-item.aly",
            "realworld/ecosystem/classic.lua",
            "realworld/ecosystem/middleclass.lua",
            "realworld/ecosystem/inspect.lua",
            "realworld/luacheck/compound_operators.lua",
            "realworld/penlight/class.lua",
            "realworld/penlight/template.lua",
            "emmylua/luals-edge/tools-uri.lua",
            "emmylua/std/math.lua"
        )
    }

    @Test
    fun torture_all_82_real_world_files_across_full_lsp_surface() {
        val corpus = discoverCorpusFiles()
        val byGroup = corpus.groupingBy { it.group }.eachCount()
        assertEquals(32, byGroup["androlua"], "Expected 32 androlua files, got $byGroup")
        assertEquals(25, byGroup["realworld"], "Expected 25 realworld files, got $byGroup")
        assertEquals(25, byGroup["emmylua"], "Expected 25 emmylua files, got $byGroup")
        assertEquals(82, corpus.size, "Expected 82 total real-world corpus files")

        val (service, androidJarPath) = createConfiguredService()
        try {
            // Warm up JVM / builtin overlay / reflection on a trivial snippet before per-file timing.
            warmUpService(service)

            val violations = mutableListOf<String>()
            val timings = mutableListOf<TimingRecord>()
            var totalSemanticTokens = 0
            var totalFoldingRanges = 0
            var totalHierarchicalSymbols = 0
            var totalFlatSymbols = 0
            var totalInlayHints = 0
            var totalCodeActions = 0
            var totalHoverIdentCalls = 0
            var totalHoverIdentNonNull = 0
            var totalHoverNonSymCalls = 0
            var totalCompletionCalls = 0
            var totalCompletionItems = 0
            var totalNavIdentCalls = 0
            var totalFormattedFiles = 0
            var totalFormatEdits = 0

            for (entry in corpus) {
                val source = entry.file.readText(Charsets.UTF_8)
                val lines = splitLspLines(source)
                val lineCount = lines.size
                val uri = "file:///workspace/${entry.relPath}"
                val docId = TextDocumentIdentifier(uri)

                fun <T> timed(endpoint: String, block: () -> T): T {
                    val t0 = System.nanoTime()
                    return try {
                        block()
                    } finally {
                        val ms = (System.nanoTime() - t0) / 1_000_000L
                        timings += TimingRecord(entry.relPath, endpoint, ms)
                        if (ms > MAX_SINGLE_REQUEST_MS) {
                            violations += "[TIMING] ${entry.relPath} $endpoint took ${ms}ms (> ${MAX_SINGLE_REQUEST_MS}ms)"
                        }
                    }
                }

                try {
                    // 1. didOpen
                    val openDiags = timed("didOpen") {
                        service.didOpen(
                            DidOpenTextDocumentParams(
                                TextDocumentItem(uri, "lua", 1, source)
                            )
                        )
                    }

                    // 1b. semanticTokens/full
                    val semTokens = timed("semanticTokens/full") {
                        service.semanticTokensFull(SemanticTokensParams(docId))
                    }
                    val data = semTokens.data.orEmpty()
                    totalSemanticTokens += data.size / 5
                    validateSemanticTokens(entry.relPath, data, lines, violations)

                    // 2. foldingRange
                    val folds = timed("foldingRange") {
                        service.foldingRanges(FoldingRangeRequestParams(docId))
                    }
                    totalFoldingRanges += folds.size
                    validateFoldingRanges(entry.relPath, folds, lineCount, violations)

                    // 3. documentSymbol (hierarchical & flat)
                    val hierarchical = timed("documentSymbol/hierarchical") {
                        service.hierarchicalDocumentSymbols(uri)
                    }
                    totalHierarchicalSymbols += countSymbols(hierarchical)
                    validateHierarchicalSymbols(entry.relPath, hierarchical, lineCount, violations)

                    val flat = timed("documentSymbol/flat") {
                        service.documentSymbols(uri)
                    }
                    totalFlatSymbols += flat.size
                    for (sym in flat) {
                        if (sym.name.isNullOrBlank()) {
                            violations += "[DOC_SYMBOL_FLAT] ${entry.relPath}: blank symbol name"
                        }
                        validateRange(
                            "${entry.relPath} flatSymbol(${sym.name})",
                            sym.location?.range,
                            violations
                        )
                    }

                    // 4. inlayHint
                    val fullRange = Range(Position(0, 0), Position((lineCount - 1).coerceAtLeast(0), lines.lastOrNull()?.length ?: 0))
                    val hints = timed("inlayHint") {
                        service.inlayHints(InlayHintParams(docId, fullRange))
                    }
                    totalInlayHints += hints.size
                    for (hint in hints) {
                        val pos = hint.position
                        if (pos == null || pos.line < 0 || pos.character < 0 || pos.line >= lineCount) {
                            violations += "[INLAY_HINT] ${entry.relPath}: invalid position $pos (lineCount=$lineCount)"
                        }
                        val label = hint.label
                        val labelValid = when {
                            label == null -> false
                            label.isLeft -> !label.left.isNullOrBlank()
                            label.isRight -> !label.right.isNullOrEmpty() && label.right.all { !it.value.isNullOrBlank() }
                            else -> false
                        }
                        if (!labelValid) {
                            violations += "[INLAY_HINT] ${entry.relPath}: blank label at $pos"
                        }
                    }

                    // 5. codeAction
                    val diags = openDiags.diagnostics.orEmpty()
                    val codeActionRanges = if (diags.isEmpty()) {
                        listOf(fullRange to emptyList())
                    } else {
                        diags.take(5).map { d -> (d.range ?: fullRange) to listOf(d) }
                    }
                    for ((idx, pair) in codeActionRanges.withIndex()) {
                        val (caRange, caDiags) = pair
                        val actions = timed("codeAction#$idx") {
                            service.codeActions(
                                CodeActionParams(docId, caRange, CodeActionContext(caDiags))
                            )
                        }
                        totalCodeActions += actions.size
                        for (either in actions) {
                            if (either.isRight) {
                                validateCodeAction(entry.relPath, either.right, violations)
                            }
                        }
                    }

                    // Collect sampled positions via LuaLexer
                    val samples = collectSamples(source, lines)

                    // 6. hover: 10 identifier positions + 10 whitespace/comment/punctuation positions
                    for (pos in samples.hoverIdentifiers) {
                        totalHoverIdentCalls++
                        val hover = timed("hover/ident") {
                            service.hover(HoverParams(docId, Position(pos.line, pos.character)))
                        }
                        if (hover != null) {
                            totalHoverIdentNonNull++
                            val text = extractHoverMarkdown(hover)
                            if (text.isNullOrBlank()) {
                                violations += "[HOVER_IDENT] ${entry.relPath}:${pos.line + 1}:${pos.character + 1} (${pos.snippet}): returned non-null hover with empty markdown"
                            }
                        }
                    }
                    for (pos in samples.hoverNonSymbols) {
                        totalHoverNonSymCalls++
                        val hover = timed("hover/${pos.kind}") {
                            service.hover(HoverParams(docId, Position(pos.line, pos.character)))
                        }
                        if (hover != null) {
                            val text = extractHoverMarkdown(hover)
                            if (text.isNullOrBlank()) {
                                violations += "[HOVER_NONSYM] ${entry.relPath}:${pos.line + 1}:${pos.character + 1} (${pos.kind}): non-null hover with empty markdown"
                            }
                            if (pos.kind == "blank" || pos.kind == "whitespace" || pos.kind == "comment" || pos.kind == "punct") {
                                violations += "[HOVER_LEAK] ${entry.relPath}:${pos.line + 1}:${pos.character + 1} (${pos.kind} '${pos.snippet}'): leaked hover -> ${text?.take(100)?.replace("\n", "\\n")}"
                            }
                        }
                    }

                    // 7. completion at `.` / `:` / identifier positions
                    for (pos in samples.completionPositions) {
                        totalCompletionCalls++
                        val list = timed("completion/${pos.kind}") {
                            service.completion(uri, pos.line, pos.character)
                        }
                        val items = list.items.orEmpty()
                        totalCompletionItems += items.size
                        validateCompletionItems(entry.relPath, pos, items, violations)
                    }

                    // 8. definition, references, documentHighlight, selectionRange, linkedEditingRange, prepareRename
                    for (pos in samples.navIdentifiers) {
                        totalNavIdentCalls++
                        val lspPos = Position(pos.line, pos.character)

                        val defs = timed("definition") {
                            service.definition(DefinitionParams(docId, lspPos))
                        }
                        defs.forEach { loc ->
                            validateRange("${entry.relPath} definition(${pos.snippet})", loc.range, violations)
                        }

                        val refs = timed("references") {
                            service.references(ReferenceParams(docId, lspPos, ReferenceContext(true)))
                        }
                        refs.forEach { loc ->
                            validateRange("${entry.relPath} references(${pos.snippet})", loc.range, violations)
                        }

                        val highlights = timed("documentHighlight") {
                            service.documentHighlights(DocumentHighlightParams(docId, lspPos))
                        }
                        highlights.forEach { hl ->
                            validateRange("${entry.relPath} documentHighlight(${pos.snippet})", hl.range, violations)
                        }

                        val linked = timed("linkedEditingRange") {
                            service.linkedEditingRanges(LinkedEditingRangeParams(docId, lspPos))
                        }
                        linked?.ranges?.forEach { r ->
                            validateRange("${entry.relPath} linkedEditingRange(${pos.snippet})", r, violations)
                        }

                        val prep = timed("prepareRename") {
                            service.prepareRename(PrepareRenameParams(docId, lspPos))
                        }
                        if (prep != null) {
                            validateRange("${entry.relPath} prepareRename(${pos.snippet})", prep.range, violations)
                            if (prep.placeholder.isNullOrBlank()) {
                                violations += "[PREPARE_RENAME] ${entry.relPath}:${pos.line + 1}:${pos.character + 1}: blank placeholder"
                            }
                        }
                    }

                    if (samples.navIdentifiers.isNotEmpty()) {
                        val selPositions = samples.navIdentifiers.map { Position(it.line, it.character) }
                        val selRanges = timed("selectionRange") {
                            service.selectionRanges(SelectionRangeParams(docId, selPositions))
                        }
                        for (sel in selRanges) {
                            validateSelectionRangeChain(entry.relPath, sel, violations)
                        }
                    }

                    // 9. formatting on representative subset
                    if (entry.relPath in FORMAT_REPRESENTATIVE_SUFFIXES) {
                        totalFormattedFiles++
                        val edits = timed("formatting") {
                            service.formatting(DocumentFormattingParams(docId, FormattingOptions(4, true)))
                        }
                        totalFormatEdits += edits.size
                        for (edit in edits) {
                            validateRange("${entry.relPath} formatting", edit.range, violations)
                        }
                        if (edits.isNotEmpty()) {
                            val formatted = applyTextEdits(source, edits)
                            val reparse = LuaParser().parseWithDiagnostics(formatted)
                            if (reparse.recoveryDiagnostics.isNotEmpty()) {
                                violations += "[FORMATTING] ${entry.relPath}: formatted output produced ${reparse.recoveryDiagnostics.size} recovery diagnostics: ${reparse.recoveryDiagnostics.first().message}"
                            }
                        }
                    }
                } catch (t: Throwable) {
                    violations += "[CRASH] ${entry.relPath}: ${t::class.simpleName}: ${t.message}"
                } finally {
                    runCatching {
                        service.didClose(DidCloseTextDocumentParams(docId))
                    }.onFailure { t ->
                        violations += "[CRASH_CLOSE] ${entry.relPath}: ${t::class.simpleName}: ${t.message}"
                    }
                }
            }

            // Print concise summary + slowest requests for observability
            val slowest = timings.sortedByDescending { it.durationMs }.take(20)
            val slowestByEndpoint = timings.groupBy { it.endpoint.substringBefore('#').substringBefore('/') }
                .mapValues { (_, list) ->
                    val max = list.maxBy { it.durationMs }
                    val avg = if (list.isEmpty()) 0L else list.sumOf { it.durationMs } / list.size
                    Triple(max.durationMs, avg, max.file)
                }
            println(
                buildString {
                    appendLine("=== LspRealWorld57FileTortureTddTest Summary ===")
                    appendLine("Files: ${corpus.size} (androlua=${byGroup["androlua"]}, realworld=${byGroup["realworld"]}, emmylua=${byGroup["emmylua"]})")
                    appendLine("Android JAR: ${androidJarPath ?: "not found (pure JVM mode)"}")
                    appendLine("Totals: semanticTokens=$totalSemanticTokens, folds=$totalFoldingRanges, hierSymbols=$totalHierarchicalSymbols, flatSymbols=$totalFlatSymbols, inlayHints=$totalInlayHints, codeActions=$totalCodeActions")
                    appendLine("Totals: hoverIdent=$totalHoverIdentCalls (nonNull=$totalHoverIdentNonNull), hoverNonSym=$totalHoverNonSymCalls, completions=$totalCompletionCalls (items=$totalCompletionItems), navIdent=$totalNavIdentCalls, formatted=$totalFormattedFiles (edits=$totalFormatEdits)")
                    appendLine("Slowest by endpoint (maxMs / avgMs / file):")
                    slowestByEndpoint.entries.sortedByDescending { it.value.first }.forEach { (ep, stat) ->
                        appendLine("  $ep: max=${stat.first}ms avg=${stat.second}ms (${stat.third})")
                    }
                    appendLine("Top 20 slowest individual requests:")
                    slowest.forEach { rec ->
                        appendLine("  ${rec.durationMs}ms  ${rec.endpoint}  ${rec.file}")
                    }
                    appendLine("Violations: ${violations.size}")
                    if (violations.isNotEmpty()) {
                        violations.take(100).forEach { appendLine("  VIOLATION: $it") }
                    }
                }
            )

            assertTrue(
                violations.isEmpty(),
                "Found ${violations.size} LSP invariant/timing violation(s) across ${corpus.size} real-world files:\n" +
                    violations.take(50).joinToString("\n")
            )
        } finally {
            service.close()
        }
    }

    @Test
    fun hover_on_doc_comment_blocks_and_inline_comments_returns_null() {
        val (service, _) = createConfiguredService()
        try {
            val uri = "file:///workspace/doc-comment-hover-guard.lua"
            val docId = TextDocumentIdentifier(uri)
            val source = """
                ---
                --- Multi-line EmmyLua class doc prose.
                --- @class DemoBox
                --- @alias DemoId string
                ---@version 5.1, JIT
                ---@generic T
                ---@param x T
                ---@return T
                local function identity(x)
                    local value = x -- inline comment with value
                    return value
                end
                return identity
            """.trimIndent()
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, source)))

            // Standalone `---`, prose lines, `--- @class`, `--- @alias`, `---@version` must NOT leak hover
            val commentProbes = listOf(
                Position(0, 2),  // `---`
                Position(1, 10), // prose line
                Position(2, 2),  // `--- @class DemoBox` prefix
                Position(2, 12), // `DemoBox` inside doc comment
                Position(3, 2),  // `--- @alias DemoId string` prefix
                Position(4, 2),  // `---@version 5.1, JIT`
                Position(9, 25), // `-- inline comment with value`
                Position(9, 44)  // `value` inside trailing inline comment
            )
            for (pos in commentProbes) {
                val hover = service.hover(HoverParams(docId, pos))
                assertEquals(
                    null,
                    hover,
                    "Expected null hover on comment at line ${pos.line + 1}, col ${pos.character + 1}; got ${hover?.let(::extractHoverMarkdown)}"
                )
            }

            // Real code symbols on adjacent lines must still hover accurately
            val fnHover = service.hover(HoverParams(docId, Position(8, 16)))
            assertTrue(
                fnHover != null && extractHoverMarkdown(fnHover).orEmpty().contains("identity"),
                "Expected valid hover on identity; got $fnHover"
            )
            val valHover = service.hover(HoverParams(docId, Position(10, 12)))
            assertTrue(
                valHover != null && extractHoverMarkdown(valHover).orEmpty().contains("value"),
                "Expected valid hover on return value; got $valHover"
            )
        } finally {
            service.close()
        }
    }

    @Test
    fun completions_never_emit_blank_labels_under_syntax_recovery() {
        val (service, _) = createConfiguredService()
        try {
            val uri = "file:///workspace/recovery-blank-label-guard.lua"
            val source = """
                local lume = { _version = "2.3.0" }
                function lume.lambda(str)
                    return str
                end
                function lume.slice(t, i, j)
                    return t
                end
                local default = { timeout = 60 }
                local a = lume.slice(default, 1, 2)
                return a
            """.trimIndent()
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, source)))

            val dotItems = service.completion(uri, 8, 15).items.orEmpty()
            assertTrue(dotItems.isNotEmpty(), "Expected member completions on lume.")
            assertTrue(
                dotItems.none { it.label.isNullOrBlank() },
                "Member completion on lume. must never emit blank labels; got ${dotItems.map { it.label }}"
            )
            assertEquals(dotItems.size, dotItems.map { it.label }.toSet().size, "Duplicate labels in lume. completion")

            val identItems = service.completion(uri, 9, 7).items.orEmpty()
            assertTrue(identItems.isNotEmpty(), "Expected lexical completions on return a")
            assertTrue(
                identItems.none { it.label.isNullOrBlank() },
                "Lexical completion must never emit blank labels; got ${identItems.map { it.label }}"
            )
            assertEquals(identItems.size, identItems.map { it.label }.toSet().size, "Duplicate labels in lexical completion")
        } finally {
            service.close()
        }
    }

    private fun discoverCorpusFiles(): List<CorpusFile> {
        val baseDir = File("src/jvmTest/resources/parser/upstream")
        require(baseDir.isDirectory) { "Missing upstream corpus directory: ${baseDir.absolutePath}" }
        val groups = listOf("androlua", "realworld", "emmylua")
        return groups.flatMap { group ->
            val groupDir = File(baseDir, group)
            require(groupDir.isDirectory) { "Missing corpus group directory: ${groupDir.absolutePath}" }
            groupDir.walkTopDown()
                .filter { it.isFile && (it.extension == "lua" || it.extension == "aly") }
                .sortedBy { it.relativeTo(baseDir).path.replace('\\', '/') }
                .map { file ->
                    CorpusFile(
                        group = group,
                        relPath = file.relativeTo(baseDir).path.replace('\\', '/'),
                        file = file
                    )
                }
                .toList()
        }
    }

    private fun createConfiguredService(): Pair<LuaLanguageService, String?> {
        val service = LuaLanguageService()
        service.initialize(
            InitializeParams().apply {
                workspaceFolders = listOf(WorkspaceFolder("file:///workspace", "workspace"))
            }
        )
        service.flushBackgroundRebuild()
        val androidJar = resolveAndroidJar()
        if (androidJar != null && androidJar.isFile) {
            LuaWorkspaceService(service).didChangeConfiguration(
                DidChangeConfigurationParams(
                    mapOf(
                        "jvm.androidJar" to androidJar.path,
                        "jvm.importPrefixes" to listOf(
                            "java.lang",
                            "java.util",
                            "android.app",
                            "android.content",
                            "android.view",
                            "android.view.View",
                            "android.widget"
                        )
                    )
                )
            )
        }
        return service to androidJar?.takeIf { it.isFile }?.path
    }

    private fun resolveAndroidJar(): File? {
        val candidates = linkedSetOf<File>()
        JvmWorkspaceConfiguration.discoverReflectiveAndroidJarPath()?.let { candidates += File(it) }
        sequenceOf("ANDROID_HOME", "ANDROID_SDK_ROOT")
            .mapNotNull { env -> System.getenv(env)?.trim()?.takeIf(String::isNotEmpty) }
            .forEach { sdkRoot ->
                candidates += File(sdkRoot, "platforms/android-35/android.jar")
                candidates += File(sdkRoot, "platforms/android-34/android.jar")
            }
        candidates += File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH)
        return candidates.firstOrNull { it.isFile }
    }

    private fun warmUpService(service: LuaLanguageService) {
        val uri = "file:///workspace/__warmup__.lua"
        val docId = TextDocumentIdentifier(uri)
        val src = "local function warmup(x)\n  return x + 1\nend\nreturn warmup(1)\n"
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, src)))
        service.semanticTokensFull(SemanticTokensParams(docId))
        service.foldingRanges(FoldingRangeRequestParams(docId))
        service.hierarchicalDocumentSymbols(uri)
        service.inlayHints(InlayHintParams(docId, Range(Position(0, 0), Position(4, 0))))
        service.hover(HoverParams(docId, Position(0, 16)))
        service.completion(uri, 1, 10)
        service.definition(DefinitionParams(docId, Position(3, 8)))
        service.references(ReferenceParams(docId, Position(3, 8), ReferenceContext(true)))
        service.didClose(DidCloseTextDocumentParams(docId))
    }

    private data class FileSamples(
        val hoverIdentifiers: List<SamplePos>,
        val hoverNonSymbols: List<SamplePos>,
        val completionPositions: List<SamplePos>,
        val navIdentifiers: List<SamplePos>
    )

    private fun collectSamples(source: String, lines: List<String>): FileSamples {
        val identPositions = mutableListOf<SamplePos>()
        val blankPositions = mutableListOf<SamplePos>()
        val whitespacePositions = mutableListOf<SamplePos>()
        val commentPositions = mutableListOf<SamplePos>()
        val punctPositions = mutableListOf<SamplePos>()
        val dotCompPositions = mutableListOf<SamplePos>()
        val colonCompPositions = mutableListOf<SamplePos>()

        lines.forEachIndexed { lineIdx, text ->
            if (text.isEmpty()) {
                blankPositions += SamplePos(lineIdx, 0, "blank", "")
            } else if (text.isBlank()) {
                whitespacePositions += SamplePos(lineIdx, 0, "whitespace", text.take(8))
            }
        }

        val lexer = LuaLexer(source)
        try {
            while (true) {
                val token = lexer.nextToken()
                if (token == LuaTokenTypes.EOF) break
                val line0 = lexer.tokenLine - 1
                val col0 = lexer.tokenColumn
                if (line0 !in lines.indices || col0 < 0) continue
                val lineLen = lines[line0].length
                if (col0 >= lineLen && lineLen > 0) continue
                val text = lexer.tokenText.toString()

                when (token) {
                    LuaTokenTypes.NAME -> {
                        val safeCol = col0.coerceAtMost((lineLen - 1).coerceAtLeast(0))
                        identPositions += SamplePos(line0, safeCol, "ident", text)
                    }
                    LuaTokenTypes.WHITE_SPACE -> {
                        if (text.isNotEmpty() && col0 < lineLen) {
                            whitespacePositions += SamplePos(line0, col0, "whitespace", "ws(${text.length})")
                        }
                    }
                    LuaTokenTypes.SHORT_COMMENT,
                    LuaTokenTypes.BLOCK_COMMENT,
                    LuaTokenTypes.DOC_COMMENT -> {
                        val midCol = (col0 + minOf(2, text.length - 1)).coerceIn(0, (lineLen - 1).coerceAtLeast(0))
                        commentPositions += SamplePos(line0, midCol, "comment", text.lineSequence().first().take(24))
                    }
                    LuaTokenTypes.DOT -> {
                        punctPositions += SamplePos(line0, col0, "punct", ".")
                        if (col0 + 1 <= lineLen) {
                            dotCompPositions += SamplePos(line0, col0 + 1, "dot", ".")
                        }
                    }
                    LuaTokenTypes.COLON -> {
                        punctPositions += SamplePos(line0, col0, "punct", ":")
                        if (col0 + 1 <= lineLen) {
                            colonCompPositions += SamplePos(line0, col0 + 1, "colon", ":")
                        }
                    }
                    in PUNCTUATION_TOKENS -> {
                        punctPositions += SamplePos(line0, col0, "punct", text)
                    }
                    else -> Unit
                }
            }
        } catch (_: Exception) {
            // Keep collected tokens if lexer encounters malformed upstream edge syntax.
        }

        val hoverIdents = pickEvenly(identPositions, 10)

        // Build 10 whitespace/comment/punctuation positions prioritizing blank, comment, whitespace, punct
        val nonSymSelected = mutableListOf<SamplePos>()
        nonSymSelected += pickEvenly(blankPositions, 3)
        nonSymSelected += pickEvenly(commentPositions, 3)
        nonSymSelected += pickEvenly(whitespacePositions, 2)
        nonSymSelected += pickEvenly(punctPositions, 2)
        if (nonSymSelected.size < 10) {
            val remaining = (blankPositions + commentPositions + whitespacePositions + punctPositions)
                .distinctBy { it.line to it.character }
                .filterNot { candidate -> nonSymSelected.any { it.line == candidate.line && it.character == candidate.character } }
            nonSymSelected += pickEvenly(remaining, 10 - nonSymSelected.size)
        }

        val compSelected = buildList {
            addAll(pickEvenly(dotCompPositions, 3))
            addAll(pickEvenly(colonCompPositions, 3))
            addAll(pickEvenly(identPositions, 3))
        }

        val navIdents = pickEvenly(identPositions, 5)

        return FileSamples(
            hoverIdentifiers = hoverIdents,
            hoverNonSymbols = nonSymSelected.take(10),
            completionPositions = compSelected,
            navIdentifiers = navIdents
        )
    }

    private fun <T> pickEvenly(items: List<T>, count: Int): List<T> {
        if (items.size <= count || count <= 0) return items.take(count.coerceAtLeast(0))
        if (count == 1) return listOf(items[items.size / 2])
        val result = ArrayList<T>(count)
        for (i in 0 until count) {
            val idx = ((i.toLong() * (items.size - 1)) / (count - 1)).toInt()
            result += items[idx]
        }
        return result
    }

    private fun validateSemanticTokens(
        file: String,
        data: List<Int>,
        lines: List<String>,
        violations: MutableList<String>
    ) {
        if (data.size % 5 != 0) {
            violations += "[SEMANTIC_TOKENS] $file: data size ${data.size} is not a multiple of 5"
            return
        }
        var curLine = 0
        var curChar = 0
        var idx = 0
        while (idx < data.size) {
            val deltaLine = data[idx]
            val deltaStart = data[idx + 1]
            val length = data[idx + 2]
            val tokenType = data[idx + 3]
            val tokenModifiers = data[idx + 4]
            if (deltaLine < 0 || deltaStart < 0 || length <= 0) {
                violations += "[SEMANTIC_TOKENS] $file token#${idx / 5}: negative/zero span ($deltaLine,$deltaStart,$length)"
                return
            }
            if (tokenType !in 0 until SEMANTIC_TOKEN_TYPE_COUNT) {
                violations += "[SEMANTIC_TOKENS] $file token#${idx / 5}: invalid tokenType=$tokenType"
                return
            }
            if (tokenModifiers < 0) {
                violations += "[SEMANTIC_TOKENS] $file token#${idx / 5}: negative tokenModifiers=$tokenModifiers"
                return
            }
            curLine += deltaLine
            curChar = if (deltaLine == 0) curChar + deltaStart else deltaStart
            if (curLine >= lines.size) {
                violations += "[SEMANTIC_TOKENS] $file token#${idx / 5}: line $curLine >= lineCount ${lines.size}"
                return
            }
            idx += 5
        }
    }

    private fun validateFoldingRanges(
        file: String,
        folds: List<FoldingRange>,
        lineCount: Int,
        violations: MutableList<String>
    ) {
        val seen = HashSet<Pair<Int, Int>>(folds.size)
        for (fold in folds) {
            if (fold.startLine < 0 || fold.endLine <= fold.startLine || fold.endLine >= lineCount) {
                violations += "[FOLDING] $file: invalid fold [${fold.startLine}..${fold.endLine}] (lineCount=$lineCount)"
            }
            if (!seen.add(fold.startLine to fold.endLine)) {
                violations += "[FOLDING] $file: duplicate fold [${fold.startLine}..${fold.endLine}]"
            }
        }
    }

    private fun validateHierarchicalSymbols(
        file: String,
        symbols: List<DocumentSymbol>,
        lineCount: Int,
        violations: MutableList<String>
    ) {
        for (sym in symbols) {
            if (sym.name.isNullOrBlank()) {
                violations += "[DOC_SYMBOL] $file: blank symbol name"
            }
            validateRange("$file symbol(${sym.name}).range", sym.range, violations)
            validateRange("$file symbol(${sym.name}).selectionRange", sym.selectionRange, violations)
            if (sym.range != null && sym.selectionRange != null) {
                if (!rangeContains(sym.range, sym.selectionRange)) {
                    violations += "[DOC_SYMBOL] $file symbol(${sym.name}): selectionRange ${sym.selectionRange} not contained in range ${sym.range}"
                }
                if (sym.range.start.line >= lineCount) {
                    violations += "[DOC_SYMBOL] $file symbol(${sym.name}): range start line ${sym.range.start.line} >= lineCount $lineCount"
                }
            }
            validateHierarchicalSymbols(file, sym.children.orEmpty(), lineCount, violations)
        }
    }

    private fun countSymbols(symbols: List<DocumentSymbol>): Int =
        symbols.sumOf { 1 + countSymbols(it.children.orEmpty()) }

    private fun validateCodeAction(
        file: String,
        action: CodeAction,
        violations: MutableList<String>
    ) {
        if (action.title.isNullOrBlank()) {
            violations += "[CODE_ACTION] $file: blank code action title"
        }
        val edit = action.edit ?: return
        edit.changes?.forEach { (uri, textEdits) ->
            if (uri.isNullOrBlank()) {
                violations += "[CODE_ACTION] $file (${action.title}): blank workspace edit URI"
            }
            textEdits.orEmpty().forEach { te ->
                validateRange("$file codeAction(${action.title})", te.range, violations)
                if (te.newText == null) {
                    violations += "[CODE_ACTION] $file (${action.title}): null newText in TextEdit"
                }
            }
        }
    }

    private fun validateCompletionItems(
        file: String,
        pos: SamplePos,
        items: List<CompletionItem>,
        violations: MutableList<String>
    ) {
        val seen = HashSet<String>(items.size)
        for (item in items) {
            val label = item.label
            if (label.isNullOrBlank()) {
                violations += "[COMPLETION] $file:${pos.line + 1}:${pos.character + 1} (${pos.kind}): blank completion label"
                continue
            }
            if (!seen.add(label)) {
                violations += "[COMPLETION] $file:${pos.line + 1}:${pos.character + 1} (${pos.kind}): duplicate completion label '$label'"
            }
        }
    }

    private fun validateSelectionRangeChain(
        file: String,
        head: SelectionRange,
        violations: MutableList<String>
    ) {
        var cur: SelectionRange? = head
        var depth = 0
        while (cur != null) {
            validateRange("$file selectionRange(depth=$depth)", cur.range, violations)
            val parent = cur.parent
            if (parent != null && cur.range != null && parent.range != null && !rangeContains(parent.range, cur.range)) {
                violations += "[SELECTION_RANGE] $file depth=$depth: parent ${parent.range} does not contain child ${cur.range}"
                return
            }
            cur = parent
            depth++
            if (depth > 256) {
                violations += "[SELECTION_RANGE] $file: cycle or depth > 256"
                return
            }
        }
    }

    private fun validateRange(context: String, range: Range?, violations: MutableList<String>) {
        if (range == null || range.start == null || range.end == null) {
            violations += "[RANGE] $context: null range/endpoint"
            return
        }
        val s = range.start
        val e = range.end
        if (s.line < 0 || s.character < 0 || e.line < 0 || e.character < 0) {
            violations += "[RANGE] $context: negative position in $range"
            return
        }
        if (e.line < s.line || (e.line == s.line && e.character < s.character)) {
            violations += "[RANGE] $context: inverted range $range"
        }
    }

    private fun rangeContains(outer: Range, inner: Range): Boolean {
        val startOk = outer.start.line < inner.start.line ||
            (outer.start.line == inner.start.line && outer.start.character <= inner.start.character)
        val endOk = outer.end.line > inner.end.line ||
            (outer.end.line == inner.end.line && outer.end.character >= inner.end.character)
        return startOk && endOk
    }

    private fun extractHoverMarkdown(hover: Hover): String? {
        val contents = hover.contents ?: return null
        return when {
            contents.isRight -> contents.right?.value
            contents.isLeft -> contents.left?.joinToString("\n") { either ->
                if (either.isRight) either.right.value else either.left.orEmpty()
            }
            else -> null
        }
    }

    private fun splitLspLines(source: String): List<String> =
        source.replace("\r\n", "\n").replace('\r', '\n').split('\n')

    private fun applyTextEdits(source: String, edits: List<TextEdit>): String {
        fun offsetOf(text: String, pos: Position): Int {
            var line = 0
            var col = 0
            var idx = 0
            while (idx < text.length && line < pos.line) {
                if (text[idx] == '\n') {
                    line++
                }
                idx++
            }
            while (idx < text.length && text[idx] != '\n' && col < pos.character) {
                col++
                idx++
            }
            return idx
        }
        val sorted = edits.sortedWith(
            compareByDescending<TextEdit> { it.range.start.line }
                .thenByDescending { it.range.start.character }
        )
        var current = source
        for (edit in sorted) {
            val start = offsetOf(current, edit.range.start)
            val end = offsetOf(current, edit.range.end).coerceAtLeast(start)
            current = current.substring(0, start) + edit.newText + current.substring(end)
        }
        return current
    }
}
