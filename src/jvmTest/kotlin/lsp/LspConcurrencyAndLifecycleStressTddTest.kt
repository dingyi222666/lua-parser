package lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmClassModuleProvider
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.lsp.LuaLanguageServer
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.lsp.LuaTextDocumentService
import io.github.dingyi222666.luaparser.lsp.LuaWorkspaceService
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.LinkedEditingRangeParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.SemanticTokensDeltaParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.eclipse.lsp4j.WorkspaceSymbolParams
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Multi-threaded LSP concurrency, cache-eviction, and lifecycle teardown stress suite.
 *
 * Exercises [LuaLanguageService], [LuaTextDocumentService], [LuaWorkspaceService], and
 * [LuaLanguageServer] against the real ALua+ corpus + Android SDK `android.jar` +
 * `classes.dex` under intense concurrent load.
 */
class LspConcurrencyAndLifecycleStressTddTest {

    @Test
    fun eight_thread_request_storm_during_rapid_did_change_edits_has_zero_errors_and_valid_responses() {
        val workspaceRoot = copyAluaCorpusToTempWorkspace("lsp-storm-")
        val mainPath = workspaceRoot.resolve("main.lua")
        val interopPath = workspaceRoot.resolve("mods/luajava_interop.lua")
        val layoutPath = workspaceRoot.resolve("layout/main_home.aly")

        val mainOriginal = mainPath.readText()
        val interopOriginal = interopPath.readText()
        val layoutOriginal = layoutPath.readText()

        val mainUri = mainPath.toUri().toString()
        val interopUri = interopPath.toUri().toString()
        val layoutUri = layoutPath.toUri().toString()

        val published = ConcurrentLinkedQueue<PublishDiagnosticsParams>()
        val service = LuaLanguageService(initialWorkspaceMetadata = realWorkspaceMetadata())
        try {
            service.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(workspaceRoot.toUri().toString(), "alua-corpus"))
                }
            )
            assertTrue(service.flushBackgroundRebuild(30_000), "workspace build must settle before storm")

            val textDocuments = LuaTextDocumentService(service, publishDiagnostics = published::add)
            val workspace = LuaWorkspaceService(service, onConfigurationChanged = textDocuments::republishDiagnostics)

            textDocuments.didOpen(openParams(mainUri, mainOriginal, version = 1))
            textDocuments.didOpen(openParams(interopUri, interopOriginal, version = 1))
            textDocuments.didOpen(openParams(layoutUri, layoutOriginal, version = 1))

            val writerDone = AtomicBoolean(false)
            val completedRequests = AtomicInteger(0)
            val errors = ConcurrentLinkedQueue<Throwable>()
            val lastResultIds = ConcurrentHashMap<String, String>()

            val targets = listOf(
                StormTarget(mainUri, Position(46, 8), Position(57, 18), Position(62, 16)),
                StormTarget(interopUri, Position(33, 6), Position(31, 14), Position(92, 10)),
                StormTarget(layoutUri, Position(16, 10), Position(26, 10), Position(76, 14))
            )

            val threadCount = 8
            val barrier = CyclicBarrier(threadCount)
            val pool = Executors.newFixedThreadPool(threadCount)
            try {
                val futures = mutableListOf<java.util.concurrent.Future<*>>()

                // Thread 0: Writer blasting 40 rapid didChange edits across main.lua, luajava_interop.lua, main_home.aly
                futures += pool.submit {
                    try {
                        barrier.await(10, TimeUnit.SECONDS)
                        var mainVersion = 2
                        var interopVersion = 2
                        var layoutVersion = 2
                        for (edit in 1..40) {
                            when (edit % 3) {
                                1 -> {
                                    val edited = mainOriginal +
                                        "\nlocal stormCount_$edit = $edit\n" +
                                        "titleTv.text = \"Edit $edit \" .. tostring(stormCount_$edit)\n" +
                                        if (edit % 9 == 0) "local incomplete = titleTv.\n" else ""
                                    textDocuments.didChange(changeParams(mainUri, mainVersion++, edited))
                                }

                                2 -> {
                                    val edited = interopOriginal.replace(
                                        "return M",
                                        "function M.stormHelper_$edit(arg)\n  return tostring(arg) .. \"_$edit\"\nend\n\nreturn M"
                                    )
                                    textDocuments.didChange(changeParams(interopUri, interopVersion++, edited))
                                }

                                else -> {
                                    val edited = layoutOriginal.replace(
                                        "text = \"Ready\"",
                                        "text = \"Ready_$edit\""
                                    )
                                    textDocuments.didChange(changeParams(layoutUri, layoutVersion++, edited))
                                }
                            }
                        }
                        // Restore clean final versions
                        textDocuments.didChange(
                            changeParams(mainUri, mainVersion, mainOriginal + "\nlocal stormFinalMarker = 42\n")
                        )
                        textDocuments.didChange(changeParams(interopUri, interopVersion, interopOriginal))
                        textDocuments.didChange(changeParams(layoutUri, layoutVersion, layoutOriginal))
                    } catch (t: Throwable) {
                        errors.add(RuntimeException("Writer failed", t))
                    } finally {
                        writerDone.set(true)
                    }
                }

                // Threads 1..7: 7 concurrent readers firing all 13 LSP request kinds
                for (readerIdx in 0 until 7) {
                    futures += pool.submit {
                        try {
                            barrier.await(10, TimeUnit.SECONDS)
                            var iter = 0
                            while (!writerDone.get() || iter < 15) {
                                val target = targets[(readerIdx + iter) % targets.size]
                                val op = (readerIdx + iter) % 13
                                executeAndValidateReaderOp(
                                    op = op,
                                    target = target,
                                    textDocuments = textDocuments,
                                    workspace = workspace,
                                    lastResultIds = lastResultIds
                                )
                                completedRequests.incrementAndGet()
                                iter++
                            }
                        } catch (t: Throwable) {
                            errors.add(RuntimeException("Reader-$readerIdx failed", t))
                        }
                    }
                }

                val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                for (future in futures) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                    assertTrue(remainingMs > 0, "8-thread storm timed out (>30s) — possible deadlock!")
                    future.get(remainingMs, TimeUnit.MILLISECONDS)
                }
            } finally {
                pool.shutdownNow()
                pool.awaitTermination(5, TimeUnit.SECONDS)
            }

            if (errors.isNotEmpty()) {
                val summary = errors.take(5).joinToString("\n---\n") { it.stackTraceToString() }
                fail("Expected ZERO uncaught exceptions during 8-thread storm, got ${errors.size}:\n$summary")
            }

            assertTrue(
                completedRequests.get() >= 105,
                "Expected >=105 concurrent reader operations, ran ${completedRequests.get()}"
            )

            // Final post-storm consistency check
            val finalSymbols = service.hierarchicalDocumentSymbols(mainUri)
            assertTrue(
                finalSymbols.any { it.name == "stormFinalMarker" },
                "Final edited symbol should be visible after storm settles; got ${finalSymbols.map { it.name }}"
            )
            assertTrue(published.isNotEmpty(), "Diagnostics should have been published during edits")
        } finally {
            service.close()
            workspaceRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun hundred_cycle_open_change_query_close_evicts_all_transient_caches_without_leaks() {
        val workspaceRoot = copyAluaCorpusToTempWorkspace("lsp-eviction-")
        val published = ConcurrentLinkedQueue<PublishDiagnosticsParams>()
        val service = LuaLanguageService(initialWorkspaceMetadata = realWorkspaceMetadata())
        try {
            service.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(workspaceRoot.toUri().toString(), "alua-corpus"))
                }
            )
            assertTrue(service.flushBackgroundRebuild(30_000), "workspace build must settle")

            val textDocuments = LuaTextDocumentService(service, publishDiagnostics = published::add)

            val baselineSnapshotFileCount = readSnapshotFiles(service).size
            val baselineSyncedFileCount = readPrivateMap(service, "lastSyncedFiles").size
            val baselineRevisionCount = readEngineRevisions(service).size
            assertTrue(baselineSnapshotFileCount > 0, "ALua+ corpus should be indexed")

            val transientUrisAndIds = mutableListOf<Pair<String, String>>()

            for (i in 0 until 100) {
                val uri = workspaceRoot.resolve("transient/ephemeral_%03d.lua".format(i)).toUri().toString()
                val initialSource = """
                    local function compute_$i(alpha, beta)
                        return alpha + beta
                    end
                    local result_$i = compute_$i(10, 20)
                    return result_$i
                """.trimIndent()
                val editedSource = """
                    local function compute_$i(alpha, beta)
                        return alpha * beta + $i
                    end
                    local result_$i = compute_$i(3, 7)
                    return result_$i
                """.trimIndent()

                textDocuments.didOpen(openParams(uri, initialSource, version = 1))
                textDocuments.didChange(changeParams(uri, 2, editedSource))

                val tokens = textDocuments.semanticTokensFull(SemanticTokensParams(TextDocumentIdentifier(uri)))
                    .get(5, TimeUnit.SECONDS)
                assertTrue(tokens.data.isNotEmpty() && tokens.data.size % 5 == 0)
                val resultId = assertNotNull(tokens.resultId, "open transient doc should yield cached resultId")
                transientUrisAndIds += uri to resultId

                val delta = textDocuments.semanticTokensFullDelta(
                    SemanticTokensDeltaParams(TextDocumentIdentifier(uri), resultId)
                ).get(5, TimeUnit.SECONDS)
                assertTrue(delta.isRight, "same resultId while open should yield delta")

                val hints = textDocuments.inlayHint(
                    InlayHintParams(TextDocumentIdentifier(uri), Range(Position(0, 0), Position(5, 0)))
                ).get(5, TimeUnit.SECONDS)
                assertNotNull(hints)

                val hover = textDocuments.hover(HoverParams(TextDocumentIdentifier(uri), Position(3, 20)))
                    .get(5, TimeUnit.SECONDS)
                // Hover may be present or null depending on column, must not throw
                if (hover != null) assertTrue(hoverMarkup(hover).isNotBlank())

                val completion = textDocuments.completion(
                    CompletionParams(TextDocumentIdentifier(uri), Position(4, 7))
                ).get(5, TimeUnit.SECONDS)
                assertNotNull(completion.right)

                val symbols = textDocuments.documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(uri)))
                    .get(5, TimeUnit.SECONDS)
                assertTrue(symbols.isNotEmpty(), "transient doc should report document symbols")

                textDocuments.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri)))
            }

            // Verify internal caches evicted ALL 100 closed transient URIs
            val openDocuments = readPrivateMap(service, "openDocuments")
            val documentUris = readPrivateMap(service, "documentUris")
            val semanticTokensCache = readPrivateMap(service, "semanticTokensCache")
            val inlayHintsCache = readPrivateMap(service, "inlayHintsCache")
            val lastSyncedFiles = readPrivateMap(service, "lastSyncedFiles")
            val checkedLiveDiagnostics = readPrivateMap(service, "checkedLiveDiagnostics")
            val snapshotFiles = readSnapshotFiles(service)
            val engineRevisions = readEngineRevisions(service)
            val textDocOpenMap = readPrivateMap(textDocuments, "openDocuments")

            assertEquals(0, openDocuments.size, "openDocuments must be empty after closing all 100 transient URIs")
            assertEquals(0, documentUris.size, "documentUris must be empty after closing all 100 transient URIs")
            assertEquals(0, textDocOpenMap.size, "LuaTextDocumentService.openDocuments must be empty")
            assertEquals(0, semanticTokensCache.size, "semanticTokensCache must evict all 100 closed transient URIs")
            assertEquals(0, inlayHintsCache.size, "inlayHintsCache must evict all 100 closed transient URIs")
            assertEquals(
                baselineSyncedFileCount,
                lastSyncedFiles.size,
                "lastSyncedFiles must return to baseline count ($baselineSyncedFileCount), got ${lastSyncedFiles.size}"
            )
            assertEquals(
                baselineSnapshotFileCount,
                snapshotFiles.size,
                "snapshot.files must return to baseline count ($baselineSnapshotFileCount), got ${snapshotFiles.size}"
            )
            assertEquals(
                baselineRevisionCount,
                engineRevisions.size,
                "engine.documentRevisions must evict closed transient URIs (expected $baselineRevisionCount, got ${engineRevisions.size})"
            )
            assertTrue(
                checkedLiveDiagnostics.size <= 32,
                "checkedLiveDiagnostics must stay bounded <= 32, got ${checkedLiveDiagnostics.size}"
            )

            val completionCacheObj = readPrivateField(service, "completionCache")
            if (completionCacheObj != null) {
                val entries = readPrivateMap(completionCacheObj, "entries")
                assertTrue(entries.size <= 16, "completionCache must stay bounded <= 16, got ${entries.size}")
            }

            // Observable eviction verification on first and last closed transient URIs
            for ((closedUri, staleId) in listOf(transientUrisAndIds.first(), transientUrisAndIds.last())) {
                val deltaAfterClose = service.semanticTokensFullDelta(
                    SemanticTokensDeltaParams(TextDocumentIdentifier(closedUri), staleId)
                )
                assertTrue(deltaAfterClose.isLeft, "closed transient URI must not hit stale semanticTokensCache")
                assertTrue(deltaAfterClose.left.data.isEmpty(), "closed transient URI must have empty tokens")
                assertNull(deltaAfterClose.left.resultId, "closed transient URI must not keep a resultId")
            }
        } finally {
            service.close()
            workspaceRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun rapid_configuration_watched_files_and_shutdown_exit_race_tears_down_cleanly() {
        for (deferMode in listOf(false, true)) {
            for (round in 1..3) {
                runShutdownRaceRound(deferDocumentAnalysis = deferMode, round = round)
            }
        }
    }

    private fun runShutdownRaceRound(deferDocumentAnalysis: Boolean, round: Int) {
        val workspaceRoot = copyAluaCorpusToTempWorkspace("lsp-shutdown-r${round}-")
        val extraRoot = Files.createTempDirectory("lsp-shutdown-extra-")
        extraRoot.resolve("extra_mod.lua").writeText("local M = {}\nM.extraValue = $round\nreturn M\n")

        val mainPath = workspaceRoot.resolve("main.lua")
        val interopPath = workspaceRoot.resolve("mods/luajava_interop.lua")
        val mainSource = mainPath.readText()
        val interopSource = interopPath.readText()
        val mainUri = mainPath.toUri().toString()
        val interopUri = interopPath.toUri().toString()

        val exitCodes = ConcurrentLinkedQueue<Int>()
        val languageService = LuaLanguageService(
            initialWorkspaceMetadata = realWorkspaceMetadata(),
            deferDocumentAnalysis = deferDocumentAnalysis
        )
        val server = LuaLanguageServer(
            languageService = languageService,
            processExit = exitCodes::add
        )

        try {
            server.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(workspaceRoot.toUri().toString(), "alua-corpus"))
                }
            ).get(10, TimeUnit.SECONDS)

            server.textDocumentService.didOpen(openParams(mainUri, mainSource, version = 1))
            server.textDocumentService.didOpen(openParams(interopUri, interopSource, version = 1))

            val errors = ConcurrentLinkedQueue<Throwable>()
            val barrier = CyclicBarrier(6)
            val pool = Executors.newFixedThreadPool(6)
            try {
                val tasks = listOf<() -> Unit>(
                    // Thread 1: Rapid didChangeConfiguration
                    {
                        for (i in 1..10) {
                            val settings = mutableMapOf<String, Any>(
                                "jvm" to buildMap<String, Any> {
                                    put("classes", listOf("java.lang.String", "java.lang.StringBuilder", "java.util.Locale"))
                                    discoverAndroidJar()?.let { put("androidJar", it.absolutePath) }
                                    discoverClassesDex()?.let { put("androidDex", it.absolutePath) }
                                },
                                "androlua" to mapOf(
                                    "imports" to if (i % 2 == 0) listOf("java.util.ArrayList") else listOf("java.util.HashMap")
                                )
                            )
                            server.workspaceService.didChangeConfiguration(DidChangeConfigurationParams(settings))
                        }
                    },
                    // Thread 2: Rapid didChangeWatchedFiles (create/change/delete)
                    {
                        for (i in 1..10) {
                            val scratch = workspaceRoot.resolve("mods/watched_$i.lua")
                            scratch.writeText("local M = {}\nM.v = $i\nreturn M\n")
                            val uri = scratch.toUri().toString()
                            server.workspaceService.didChangeWatchedFiles(
                                DidChangeWatchedFilesParams(listOf(FileEvent(uri, FileChangeType.Created)))
                            )
                            scratch.writeText("local M = {}\nM.v = ${i + 100}\nreturn M\n")
                            server.workspaceService.didChangeWatchedFiles(
                                DidChangeWatchedFilesParams(listOf(FileEvent(uri, FileChangeType.Changed)))
                            )
                            Files.deleteIfExists(scratch)
                            server.workspaceService.didChangeWatchedFiles(
                                DidChangeWatchedFilesParams(listOf(FileEvent(uri, FileChangeType.Deleted)))
                            )
                        }
                    },
                    // Thread 3: Rapid didChange edits
                    {
                        for (v in 2..15) {
                            server.textDocumentService.didChange(
                                changeParams(mainUri, v, mainSource + "\nlocal raceVar_$v = $v\n")
                            )
                        }
                    },
                    // Thread 4: Concurrent textDocument queries
                    {
                        for (i in 1..15) {
                            awaitOrAllowLifecycleClose(
                                server.textDocumentService.hover(HoverParams(TextDocumentIdentifier(mainUri), Position(46, 8)))
                            )
                            awaitOrAllowLifecycleClose(
                                server.textDocumentService.completion(
                                    CompletionParams(TextDocumentIdentifier(interopUri), Position(33, 6))
                                )
                            )
                            awaitOrAllowLifecycleClose(
                                server.textDocumentService.semanticTokensFull(
                                    SemanticTokensParams(TextDocumentIdentifier(mainUri))
                                )
                            )
                            awaitOrAllowLifecycleClose(
                                server.textDocumentService.inlayHint(
                                    InlayHintParams(TextDocumentIdentifier(mainUri), Range(Position(0, 0), Position(40, 0)))
                                )
                            )
                        }
                    },
                    // Thread 5: Concurrent workspaceSymbol + didChangeWorkspaceFolders
                    {
                        val extraFolder = WorkspaceFolder(extraRoot.toUri().toString(), "extra")
                        for (i in 1..8) {
                            awaitOrAllowLifecycleClose(
                                server.workspaceService.symbol(WorkspaceSymbolParams("renderTasks"))
                            )
                            server.workspaceService.didChangeWorkspaceFolders(
                                DidChangeWorkspaceFoldersParams(
                                    if (i % 2 == 1) WorkspaceFoldersChangeEvent(listOf(extraFolder), emptyList())
                                    else WorkspaceFoldersChangeEvent(emptyList(), listOf(extraFolder))
                                )
                            )
                        }
                    },
                    // Thread 6: Shutdown + exit race
                    {
                        Thread.sleep((round * 4L).coerceAtMost(15L))
                        val shutdownResult = server.shutdown().get(15, TimeUnit.SECONDS)
                        assertEquals(0, shutdownResult, "shutdown must return 0")
                        server.exit()
                    }
                )

                val futures = tasks.mapIndexed { idx, task ->
                    pool.submit {
                        try {
                            barrier.await(10, TimeUnit.SECONDS)
                            task()
                        } catch (t: Throwable) {
                            errors.add(RuntimeException("Race thread $idx (defer=$deferDocumentAnalysis, round=$round) failed", t))
                        }
                    }
                }

                val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                for (future in futures) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                    assertTrue(
                        remainingMs > 0,
                        "Shutdown race (defer=$deferDocumentAnalysis, round=$round) timed out (>30s)"
                    )
                    future.get(remainingMs, TimeUnit.MILLISECONDS)
                }
            } finally {
                pool.shutdownNow()
                pool.awaitTermination(5, TimeUnit.SECONDS)
            }

            if (errors.isNotEmpty()) {
                val summary = errors.take(5).joinToString("\n---\n") { it.stackTraceToString() }
                fail("Shutdown race (defer=$deferDocumentAnalysis, round=$round) had ${errors.size} errors:\n$summary")
            }

            assertEquals(listOf(0), exitCodes.toList(), "exit handler must fire once with code 0")

            // Verify post-exit rejection contract
            val postHover = server.textDocumentService.hover(
                HoverParams(TextDocumentIdentifier(mainUri), Position(46, 8))
            )
            val postSymbols = server.workspaceService.symbol(WorkspaceSymbolParams("renderTasks"))
            assertTrue(postHover.isCompletedExceptionally, "hover after exit must reject")
            assertTrue(postSymbols.isCompletedExceptionally, "workspace/symbol after exit must reject")

            // Verify executors are shut down and all service-owned background threads terminate cleanly
            val completionExecutor = readPrivateField(languageService, "completionExecutor") as ExecutorService
            val graceScheduler = readPrivateField(languageService, "publicationGraceScheduler") as ScheduledExecutorService
            assertTrue(completionExecutor.isShutdown, "completionExecutor must be shut down")
            assertTrue(graceScheduler.isShutdown, "publicationGraceScheduler must be shut down")
            assertTrue(
                completionExecutor.awaitTermination(5, TimeUnit.SECONDS),
                "completionExecutor must terminate with zero lingering workers"
            )
            assertTrue(
                graceScheduler.awaitTermination(5, TimeUnit.SECONDS),
                "publicationGraceScheduler must terminate with zero lingering workers"
            )

            // Wait briefly for daemon background threads owned by this service to wind down
            val activeBgThreads = readPrivateField(languageService, "activeBackgroundThreads")
            if (activeBgThreads is Collection<*>) {
                val waitDeadline = System.currentTimeMillis() + 5_000
                while (activeBgThreads.isNotEmpty() && System.currentTimeMillis() < waitDeadline) {
                    Thread.sleep(25)
                }
                assertTrue(
                    activeBgThreads.isEmpty(),
                    "Expected zero lingering background threads after exit (defer=$deferDocumentAnalysis, round=$round), " +
                        "remaining=${activeBgThreads.map { (it as? Thread)?.name }}"
                )
            } else {
                val bgThread = readPrivateField(languageService, "backgroundRebuildThread") as? Thread
                bgThread?.join(5_000)
                assertFalse(
                    bgThread?.isAlive == true,
                    "backgroundRebuildThread must not linger after exit"
                )
            }
        } finally {
            server.exit()
            workspaceRoot.toFile().deleteRecursively()
            extraRoot.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private data class StormTarget(
        val uri: String,
        val hoverPos: Position,
        val defPos: Position,
        val completionPos: Position
    )

    private fun executeAndValidateReaderOp(
        op: Int,
        target: StormTarget,
        textDocuments: LuaTextDocumentService,
        workspace: LuaWorkspaceService,
        lastResultIds: ConcurrentHashMap<String, String>
    ) {
        val docId = TextDocumentIdentifier(target.uri)
        when (op) {
            0 -> {
                val either = textDocuments.completion(CompletionParams(docId, target.completionPos))
                    .get(10, TimeUnit.SECONDS)
                assertNotNull(either)
                val items = if (either.isRight) either.right.items else either.left
                assertNotNull(items)
                items.forEach { item -> assertNotNull(item.label) }
            }

            1 -> {
                val hover = textDocuments.hover(HoverParams(docId, target.hoverPos))
                    .get(10, TimeUnit.SECONDS)
                if (hover != null) {
                    assertNotNull(hover.contents)
                }
            }

            2 -> {
                val tokens = textDocuments.semanticTokensFull(SemanticTokensParams(docId))
                    .get(10, TimeUnit.SECONDS)
                assertValidSemanticTokens(tokens.data)
                tokens.resultId?.let { lastResultIds[target.uri] = it }
            }

            3 -> {
                val prevId = lastResultIds[target.uri] ?: "st-0"
                val delta = textDocuments.semanticTokensFullDelta(SemanticTokensDeltaParams(docId, prevId))
                    .get(10, TimeUnit.SECONDS)
                if (delta.isLeft) {
                    assertValidSemanticTokens(delta.left.data)
                    delta.left.resultId?.let { lastResultIds[target.uri] = it }
                } else {
                    assertNotNull(delta.right.edits)
                    delta.right.resultId?.let { lastResultIds[target.uri] = it }
                }
            }

            4 -> {
                val hints = textDocuments.inlayHint(
                    InlayHintParams(docId, Range(Position(0, 0), Position(120, 0)))
                ).get(10, TimeUnit.SECONDS)
                assertNotNull(hints)
                hints.forEach { hint ->
                    assertNotNull(hint.position)
                    assertTrue(hint.position.line >= 0 && hint.position.character >= 0)
                }
            }

            5 -> {
                val actions = textDocuments.codeAction(
                    CodeActionParams(docId, Range(Position(0, 0), Position(30, 0)), CodeActionContext(emptyList()))
                ).get(10, TimeUnit.SECONDS)
                assertNotNull(actions)
            }

            6 -> {
                val defs = textDocuments.definition(DefinitionParams(docId, target.defPos))
                    .get(10, TimeUnit.SECONDS)
                assertNotNull(defs)
                if (defs.isLeft) {
                    defs.left.forEach { loc ->
                        assertTrue(loc.uri.isNotBlank())
                        assertValidRange(loc.range)
                    }
                } else {
                    defs.right.forEach { link ->
                        assertTrue(link.targetUri.isNotBlank())
                        assertValidRange(link.targetRange)
                    }
                }
            }

            7 -> {
                val refs = textDocuments.references(
                    ReferenceParams(docId, target.defPos, ReferenceContext(true))
                ).get(10, TimeUnit.SECONDS)
                assertNotNull(refs)
                refs.forEach { loc ->
                    assertTrue(loc.uri.isNotBlank())
                    assertValidRange(loc.range)
                }
            }

            8 -> {
                val folds = textDocuments.foldingRange(FoldingRangeRequestParams(docId))
                    .get(10, TimeUnit.SECONDS)
                assertNotNull(folds)
                folds.forEach { fold ->
                    assertTrue(fold.startLine >= 0 && fold.endLine > fold.startLine, "invalid fold: $fold")
                }
            }

            9 -> {
                val symbols = textDocuments.documentSymbol(DocumentSymbolParams(docId))
                    .get(10, TimeUnit.SECONDS)
                assertNotNull(symbols)
                symbols.forEach { sym ->
                    val name = if (sym.isLeft) legacySymbolName(sym.left) else sym.right.name
                    assertTrue(name.isNotBlank())
                }
            }

            10 -> {
                val symbols = workspace.symbol(WorkspaceSymbolParams("renderTasks"))
                    .get(10, TimeUnit.SECONDS)
                assertNotNull(symbols)
                if (symbols.isLeft) {
                    symbols.left.forEach { assertTrue(legacySymbolName(it).isNotBlank()) }
                } else {
                    symbols.right.forEach { assertTrue(it.name.isNotBlank()) }
                }
            }

            11 -> {
                val linked = textDocuments.linkedEditingRange(LinkedEditingRangeParams(docId, target.defPos))
                    .get(10, TimeUnit.SECONDS)
                if (linked != null) {
                    linked.ranges.forEach { r ->
                        assertValidRange(r)
                        assertEquals(r.start.line, r.end.line, "linked editing range must be single-line: $r")
                    }
                }
            }

            12 -> {
                val edits = textDocuments.formatting(
                    DocumentFormattingParams(docId, FormattingOptions(2, true))
                ).get(10, TimeUnit.SECONDS)
                assertNotNull(edits)
                edits.forEach { edit ->
                    assertValidRange(edit.range)
                    assertNotNull(edit.newText)
                }
            }
        }
    }

    private fun assertValidSemanticTokens(data: List<Int>) {
        assertEquals(0, data.size % 5, "semantic token payload length must be multiple of 5, got ${data.size}")
        var i = 0
        while (i < data.size) {
            val deltaLine = data[i]
            val deltaStart = data[i + 1]
            val length = data[i + 2]
            assertTrue(deltaLine >= 0, "negative deltaLine at $i: $deltaLine")
            assertTrue(deltaStart >= 0, "negative deltaStart at $i: $deltaStart")
            assertTrue(length > 0, "non-positive token length at $i: $length")
            i += 5
        }
    }

    private fun assertValidRange(range: Range) {
        assertTrue(range.start.line >= 0 && range.start.character >= 0, "negative range start: $range")
        assertTrue(range.end.line >= range.start.line, "inverted range lines: $range")
        if (range.end.line == range.start.line) {
            assertTrue(range.end.character >= range.start.character, "inverted range chars: $range")
        }
    }

    private fun awaitOrAllowLifecycleClose(future: CompletableFuture<*>) {
        try {
            future.get(10, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            val cause = unwrap(t)
            if (cause !is IllegalStateException && cause !is CancellationException) {
                throw t
            }
        }
    }

    private fun realWorkspaceMetadata(): Map<String, String> = buildMap {
        put(
            JvmClassModuleProvider.CLASSES_METADATA_KEY,
            listOf(
                "java.lang.String",
                "java.lang.StringBuilder",
                "java.util.ArrayList",
                "java.util.HashMap",
                "java.util.Locale"
            ).joinToString("\n")
        )
        discoverAndroidJar()?.let { put("jvm.androidJar", it.absolutePath) }
        discoverClassesDex()?.let { put("jvm.androidDex", it.absolutePath) }
    }

    private fun discoverAndroidJar(): File? {
        val discovered = JvmWorkspaceConfiguration.discoverReflectiveAndroidJarPath()?.let(::File)
        if (discovered?.isFile == true) return discovered
        val envRoots = listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"))
        for (root in envRoots) {
            val platforms = File(root, "platforms")
            val candidate = platforms.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("android-") }
                ?.sortedByDescending { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
                ?.map { File(it, "android.jar") }
                ?.firstOrNull { it.isFile }
            if (candidate != null) return candidate
        }
        return null
    }

    private fun discoverClassesDex(): File? {
        val candidates = listOf(
            File("tools/monaco-lsp-demo/workspace/libs/classes.dex"),
            File("android/sample/src/androidTest/assets/runtime-greeter.dex")
        )
        return candidates.firstOrNull { it.isFile }?.absoluteFile
    }

    private fun copyAluaCorpusToTempWorkspace(prefix: String): Path {
        val sourceRoot = File("src/jvmTest/resources/integration/alua-plus-corpus").toPath().toAbsolutePath().normalize()
        check(Files.isDirectory(sourceRoot)) { "Missing ALua+ corpus directory: $sourceRoot" }
        val targetRoot = Files.createTempDirectory(prefix)
        Files.walk(sourceRoot).use { stream ->
            stream.forEach { src ->
                val rel = sourceRoot.relativize(src)
                val dest = targetRoot.resolve(rel)
                if (Files.isDirectory(src)) {
                    dest.createDirectories()
                } else {
                    dest.parent?.createDirectories()
                    Files.copy(src, dest)
                }
            }
        }
        return targetRoot
    }

    private fun openParams(uri: String, text: String, version: Int): DidOpenTextDocumentParams =
        DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", version, text))

    private fun changeParams(uri: String, version: Int, text: String): DidChangeTextDocumentParams =
        DidChangeTextDocumentParams(
            VersionedTextDocumentIdentifier(uri, version),
            listOf(TextDocumentContentChangeEvent(text))
        )

    @Suppress("DEPRECATION")
    private fun legacySymbolName(symbol: org.eclipse.lsp4j.SymbolInformation): String = symbol.name

    private fun readPrivateField(instance: Any, fieldName: String): Any? {
        var clazz: Class<*>? = instance.javaClass
        while (clazz != null) {
            try {
                val field = clazz.getDeclaredField(fieldName)
                field.isAccessible = true
                return field.get(instance)
            } catch (_: NoSuchFieldException) {
                clazz = clazz.superclass
            }
        }
        return null
    }

    private fun readPrivateMap(instance: Any, fieldName: String): Map<*, *> {
        val value = readPrivateField(instance, fieldName)
        return assertNotNull(value as? Map<*, *>, "Expected Map field '$fieldName' on ${instance.javaClass.simpleName}")
    }

    private fun readSnapshotFiles(service: LuaLanguageService): Map<*, *> {
        val snapshot = assertNotNull(readPrivateField(service, "snapshot"))
        return readPrivateMap(snapshot, "files")
    }

    private fun readEngineRevisions(service: LuaLanguageService): Map<*, *> {
        val engine = assertNotNull(readPrivateField(service, "engine"))
        val store = assertNotNull(readPrivateField(engine, "documentRevisions"))
        return readPrivateMap(store, "revisions")
    }
}
