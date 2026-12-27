package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.ArrayConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.AssignmentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.CommentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.DoStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.ForGenericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ForNumericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.IfStatement
import io.github.dingyi222666.luaparser.parser.ast.node.LambdaDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.parser.ast.node.RepeatStatement
import io.github.dingyi222666.luaparser.parser.ast.node.SwitchStatement
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.WhileStatement
import io.github.dingyi222666.luaparser.semantic.api.DiagnosticSeverity
import io.github.dingyi222666.luaparser.semantic.model.NodePositionIndex
import io.github.dingyi222666.luaparser.semantic.workspace.AnalysisProgress
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.ProgressReporter
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceDelta
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceDocumentSymbol
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceLocation
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSymbolEntry
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceUpdateResult
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LuaLanguageService(
    engine: JvmWorkspaceEngine? = null,
    initialWorkspaceMetadata: Map<String, String> = emptyMap(),
    private val deferDocumentAnalysis: Boolean = false
) {
    private val stateLock = Any()
    @Volatile private var closed = false

    private companion object {
        /** Burst-edit coalescing window before a deferred live-buffer analysis starts. */
        private const val LIVE_ANALYSIS_DEBOUNCE_MS = 400L

        /**
         * How long a completion issued against a not-yet-republished buffer waits
         * for the in-flight live analysis. Warm republications land in 0.4–1.5s on
         * the device, so the grace keeps every interactive edit path fully fresh;
         * a cold analysis instead gets served from the last published facade at grace
         * expiry. Polling clients re-request and pick up the publication.
         */
        private const val COMPLETION_PUBLICATION_GRACE_MS = 2500L

        private val DEX_IMPORT_REGEX = Regex("""import\s*['"]([^'"\n]+)['"]""")

        /**
         * Per-thread active cancellation checkpoint shared with process-wide
         * [io.github.dingyi222666.luaparser.interop.jvm.DexClassModelAdapter.analysisCheckpoint]
         * without retaining any [LuaLanguageService] instance globally or poisoning other
         * threads / services after a service closes.
         */
        private val activeThreadLiveCheckpoint = ThreadLocal<(() -> Unit)?>()
    }

    private fun checkConnectionOpen() {
        if (closed) throw java.util.concurrent.CancellationException("Language server closed")
    }

    private val engine = engine ?: object : JvmWorkspaceEngine(
        classModuleProvider = io.github.dingyi222666.luaparser.interop.jvm.JvmClassModuleProvider(
            deferPackageMemberReflection = true,
            analysisCheckpoint = ::checkConnectionOpen
        ),
        analysisCheckpoint = ::checkConnectionOpen,
        deferDependencyGlobals = deferDocumentAnalysis,
        workspaceParallelism = if (deferDocumentAnalysis)
            (Runtime.getRuntime().availableProcessors() - 2).coerceIn(1, 8) else 1
    ) {
        // Interactive clients need the complete binding before checker work.
        // The diagnostic worker checks open documents against that binding.
        override val checkDiagnostics = !deferDocumentAnalysis
    }

    private var nextQueryPublication = CompletableFuture<Unit>()

    // Two workers: the LSP client supersedes requests while an earlier one is still
    // running (every poll is a new request), and a single worker made the newest
    // request queue behind the stale one's full enumeration.
    private val completionExecutor = java.util.concurrent.Executors.newFixedThreadPool(2) { task ->
        Thread(task, "lsp-completion").apply { isDaemon = true }
    }

    // Fires publication-wait grace deadlines and optional diagnostic watchdogs.
    private val publicationGraceScheduler =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "lsp-completion-grace").apply { isDaemon = true }
        }

    private fun signalQueryPublication() {
        val published = nextQueryPublication
        nextQueryPublication = CompletableFuture()
        published.complete(Unit)
    }

    private val cancellationReporter = ProgressReporter {
        checkConnectionOpen()
    }

    private val activeBackgroundThreads: MutableSet<Thread> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    private fun spawnBackgroundThread(
        name: String,
        priority: Int = Thread.NORM_PRIORITY,
        block: () -> Unit
    ): Thread? {
        if (closed) return null
        lateinit var thread: Thread
        thread = Thread({
            try {
                if (!closed) {
                    block()
                }
            } finally {
                activeBackgroundThreads.remove(thread)
            }
        }, name).apply {
            isDaemon = true
            this.priority = priority
        }
        activeBackgroundThreads.add(thread)
        if (closed) {
            activeBackgroundThreads.remove(thread)
            return null
        }
        thread.start()
        return thread
    }

    /** Ends background work when the owning protocol connection shuts down. */
    internal fun close() {
        closed = true
        onBuildProgress = null; onLiveAnalysisProgress = null
        onLiveDiagnosticsFileChecked = null; onDocumentDiagnostics = null
        overlayCompileGate.countDown()
        firstLivePublication.countDown()
        backgroundRebuildThread?.interrupt()
        activeBackgroundThreads.forEach { it.interrupt() }
        synchronized(documentRefreshLock) { documentRefreshPending = false }
        synchronized(liveDiagnosticLock) {
            pendingLiveDiagnostics = null
            pendingEditedCheck = null
            liveDiagnosticRunning = false
            editedCheckRunning = false
            inFlightLiveChecks.clear()
            checkedLiveDiagnostics.clear()
            lastDiagnosticFiles = emptyMap()
        }
        synchronized(stateLock) {
            cachedIndexChunk = null
            cachedIndex = null
            nextQueryPublication.completeExceptionally(java.util.concurrent.CancellationException("Language server closed"))
        }
        synchronized(completionCacheLock) {
            completionCache = null
        }
        completionExecutor.shutdownNow()
        publicationGraceScheduler.shutdownNow()
    }

    /**
     * Reuse [WorkspaceSemanticFile.nodeIndex] when available; otherwise remember the
     * position index for the most recent chunk under [stateLock].
     */
    private var cachedIndexChunk: ChunkNode? = null
    private var cachedIndex: NodePositionIndex? = null

    private fun positionIndexFor(
        chunk: ChunkNode,
        semanticFile: WorkspaceSemanticFile? = null
    ): NodePositionIndex {
        if (semanticFile != null && semanticFile.chunk === chunk) {
            return semanticFile.nodeIndex
        }
        cachedIndex?.takeIf { cachedIndexChunk === chunk }?.let { return it }
        return NodePositionIndex(chunk).also {
            cachedIndexChunk = chunk
            cachedIndex = it
        }
    }

    private var snapshot: WorkspaceSnapshot = WorkspaceSnapshot()
    @Volatile
    private var publishedQueries: LuaWorkspaceQueryFacade? = null
    private var queries: LuaWorkspaceQueryFacade
        get() = publishedQueries ?: synchronized(stateLock) {
            publishedQueries ?: LuaWorkspaceQueryFacade(snapshot).also { publishedQueries = it }
        }
        set(value) { publishedQueries = value }

    /**
     * Unified read guard over semantic model / query facade caches: serializes concurrent
     * mutations of internal evaluator/resolver/model caches across lock-free hover/completion
     * workers, stateLock-guarded endpoints, and snapshot transitions (unchanged files share
     * their [io.github.dingyi222666.luaparser.semantic.model.DefaultSemanticModel] across
     * snapshots). Strict lock order: `stateLock -> queryModelLock` (never reversed).
     */
    private val queryModelLock = Any()

    private inline fun <T> withQueryFacade(
        facade: LuaWorkspaceQueryFacade = queries,
        block: (LuaWorkspaceQueryFacade) -> T
    ): T = synchronized(queryModelLock) { block(facade) }

    private inline fun <T> withModelRead(block: () -> T): T = synchronized(queryModelLock) { block() }

    private val indexedWorkspaceFiles = linkedMapOf<VirtualPath, String>()
    private val indexedWorkspaceUris = linkedMapOf<VirtualPath, String>()
    @Volatile
    private var workspaceFolderUriPrefixes: Map<String, String> = emptyMap()
    private val openDocuments = linkedMapOf<VirtualPath, String>()
    private val documentUris = linkedMapOf<VirtualPath, String>()

    /** Last full semantic-tokens payload per path for delta requests (TASK-252). */
    private val semanticTokensCache = linkedMapOf<VirtualPath, CachedSemanticTokens>()
    private var semanticTokensResultSeq: Long = 0L

    private data class CachedInlayHints(
        val source: String,
        val semanticFile: WorkspaceSemanticFile?,
        val requestRange: org.eclipse.lsp4j.Range?,
        val hints: List<LspInlayHintProvider.ComputedInlayHint>
    )

    /** Per-document inlay-hint cache keyed by `(source, semanticFile, requestRange)` under [stateLock]. */
    private val inlayHintsCache = linkedMapOf<VirtualPath, CachedInlayHints>()

    private data class CompletionCacheKey(
        val path: VirtualPath,
        val line: Int,
        val character: Int
    )

    private class FacadeCompletionCache(
        val facade: LuaWorkspaceQueryFacade,
        val entries: LinkedHashMap<CompletionCacheKey, List<io.github.dingyi222666.luaparser.semantic.api.CompletionItem>> =
            LinkedHashMap(8, 0.75f, true)
    )

    /**
     * Bounded per-facade cache of unfiltered semantic completion items. Automatically
     * discarded when [queries] advances to a new snapshot facade; guarded independently of
     * [stateLock] so lock-free completion workers never contend on [stateLock].
     */
    private val completionCacheLock = Any()
    private var completionCache: FacadeCompletionCache? = null
    private var workspaceMetadata: Map<String, String> = initialWorkspaceMetadata.toMap()
    private val watchedJvmLibraries = linkedSetOf<String>()
    @Volatile
    private var workspaceFolders: List<WorkspaceFolder> = emptyList()

    /** Captured at initialize: `documentSymbol.hierarchicalDocumentSymbolSupport` → Either.right nested symbols. */
    private var hierarchicalDocumentSymbolSupport: Boolean = false

    /** Captured at initialize: `workspace.symbol.resolveSupport` present → Either.right WorkspaceSymbol lists. */
    private var modernWorkspaceSymbolSupport: Boolean = false

    /** Captured at initialize: `definition.linkSupport` → Either.right LocationLink (never invented). */
    private var definitionLinkSupport: Boolean = false

    /** Files last applied to [snapshot] via build/update (indexed + open overlays). */
    private var lastSyncedFiles: Map<VirtualPath, String> = emptyMap()
    @Volatile
    private var snapshotReady: Boolean = false

    /** Counts full engine.build invocations (initialize / metadata invalidation). Test-visible. */
    internal var fullRebuildCount: Int = 0
        private set

    /** Counts engine.update delta invocations for open/change/close/watched paths. Test-visible. */
    internal var incrementalUpdateCount: Int = 0
        private set

    fun initialize(params: InitializeParams): InitializeResult = synchronized(stateLock) {
        hierarchicalDocumentSymbolSupport =
            params.capabilities?.textDocument?.documentSymbol?.hierarchicalDocumentSymbolSupport == true
        modernWorkspaceSymbolSupport = params.capabilities?.workspace?.symbol?.resolveSupport != null
        definitionLinkSupport = params.capabilities?.textDocument?.definition?.linkSupport == true
        workspaceFolders = configuredWorkspaceFolders(params)
        refreshWorkspaceFolderUriPrefixes()
        refreshWorkspaceFolderIndex()
        InitializeResult(serverCapabilities()).also {
            warmBuiltinOverlay()
            scheduleBackgroundRebuild()
        }
    }

    private val builtinOverlayWarmed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Counts down when the builtin overlay compile finishes; dex warmup serializes behind it. */
    private val overlayCompileGate = java.util.concurrent.CountDownLatch(1)

    private fun warmBuiltinOverlay() {
        if (closed || !builtinOverlayWarmed.compareAndSet(false, true)) return
        io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlayLoader
            .parallelGlobalsAnalyze = { unit ->
            val task = java.util.concurrent.FutureTask(java.util.concurrent.Callable { unit() })
            Thread(task, "lsp-overlay-globals").apply { isDaemon = true; start() }
            val join: () -> io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot.FileSnapshot = {
                try {
                    task.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause ?: e
                }
            }
            join
        }
        io.github.dingyi222666.luaparser.interop.jvm.DexClassModelAdapter.analysisCheckpoint = {
            activeThreadLiveCheckpoint.get()?.invoke()
        }
        val started = spawnBackgroundThread("lsp-builtin-warmup") {
            try {
                if (closed) return@spawnBackgroundThread
                runCatching {
                    io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlayLoader
                        .compiledRevision(LuaVersion.ANDROLUA_5_3, includeFramework = false)
                }.onFailure { if (!closed) System.err.println("LSP: builtin overlay warmup failed: $it") }
            } finally {
                overlayCompileGate.countDown()
            }
            if (closed) return@spawnBackgroundThread
            val sources = synchronized(stateLock) { indexedWorkspaceFiles.values.toList() }
            val metadata = synchronized(stateLock) { effectiveWorkspaceMetadata().toMap() }
            if (closed) return@spawnBackgroundThread
            activeThreadLiveCheckpoint.set(::checkConnectionOpen)
            try {
                runCatching { liveBufferEngine.warmJavaSurfaces(sources, metadata) }
                    .onFailure {
                        if (!closed && it !is java.util.concurrent.CancellationException) {
                            System.err.println("LSP: java surface warmup failed: $it")
                        }
                    }
            } finally {
                activeThreadLiveCheckpoint.remove()
            }
        }
        if (started == null) {
            overlayCompileGate.countDown()
        }
    }

    /**
     * Test/device hook: blocks until the background build flips [snapshotReady].
     * Returns true when ready, false on timeout.
     */
    internal fun awaitWorkspaceReady(timeoutMs: Long = 30_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!snapshotReady && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return snapshotReady
    }

    private val rebuildLock = Any()
    private var backgroundRebuildRunning = false
    @Volatile
    private var backgroundRebuildThread: Thread? = null
    private val firstLivePublication = java.util.concurrent.CountDownLatch(1)

    private fun scheduleBackgroundRebuild() {
        synchronized(rebuildLock) {
            if (closed || backgroundRebuildRunning) {
                return
            }
            backgroundRebuildRunning = true
        }
        val thread = spawnBackgroundThread("lsp-workspace-build", priority = Thread.MIN_PRIORITY) {
            try {
                if (deferDocumentAnalysis) {
                    if (!firstLivePublication.await(8, TimeUnit.SECONDS)) {
                        val hasOpenBuffers = synchronized(stateLock) { openDocuments.isNotEmpty() }
                        if (!closed && hasOpenBuffers) firstLivePublication.await(30, TimeUnit.SECONDS)
                    }
                }
                if (closed) return@spawnBackgroundThread
                runBackgroundRebuild()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: java.util.concurrent.CancellationException) {
            } finally {
                synchronized(rebuildLock) { backgroundRebuildRunning = false }
            }
        }
        if (thread != null) {
            synchronized(rebuildLock) { backgroundRebuildThread = thread }
        } else {
            synchronized(rebuildLock) { backgroundRebuildRunning = false }
        }
    }

    /**
     * Test/device hook: runs the pending background rebuild synchronously and
     * returns once snapshotReady is true. No-op when nothing is pending.
     */
    internal fun flushBackgroundRebuild(timeoutMs: Long = 60_000): Boolean {
        val thread = synchronized(rebuildLock) { backgroundRebuildThread }
        thread?.takeIf { it.isAlive }?.join(timeoutMs)
        if (closed) return false
        if (thread?.isAlive == true) return false
        if (!snapshotReady) {
            synchronized(stateLock) { rebuildFullLocked(currentWorkspaceFiles()) }
        }
        return synchronized(stateLock) { snapshotReady }
    }

    private val engineLock = Any()
    private class ObsoleteLiveAnalysis : java.util.concurrent.CancellationException()
    internal var onLiveAnalysisProgress: ((AnalysisProgress) -> Unit)? = null

    private fun checkLiveAnalysisCurrent() {
        checkConnectionOpen()
        activeThreadLiveCheckpoint.get()?.invoke()
    }

    private val liveBufferEngine = object : JvmWorkspaceEngine(
        classModuleProvider = io.github.dingyi222666.luaparser.interop.jvm.JvmClassModuleProvider(
            deferPackageMemberReflection = true,
            analysisCheckpoint = ::checkLiveAnalysisCurrent
        ),
        analysisCheckpoint = ::checkLiveAnalysisCurrent,
        deferDependencyGlobals = true,
        deferWildcardPackageIndex = true
    ) {
        override val includeAndroidFramework = false
        override val checkDiagnostics = false

        override fun <T> analysisStage(stage: String, path: VirtualPath?, action: () -> T): T {
            if (!DEBUG_LSP_DEVICE) return action()
            val started = System.nanoTime()
            return try { action() } finally {
                lspDeviceLog {
                    "LSP-DEVICE: live-stage $stage path=${path?.value ?: "workspace"} " +
                        "ms=${(System.nanoTime() - started) / 1_000_000}"
                }
            }
        }
    }

    private var liveBufferSnapshot: WorkspaceSnapshot? = null

    private fun runBackgroundRebuild() {
        val (files, metadata) = synchronized(stateLock) {
            currentWorkspaceFiles() to effectiveWorkspaceMetadata()
        }
        var result = buildWorkspace(files, metadata)
        var builtFiles = files
        while (true) {
            var settled = false
            var diagnostics: List<PublishDiagnosticsParams> = emptyList()
            var diagnosticFiles: Map<VirtualPath, String> = emptyMap()
            val latestFiles = synchronized(stateLock) {
                if (closed || effectiveWorkspaceMetadata() != metadata) return
                val latest = currentWorkspaceFiles()
                if (latest == builtFiles) {
                    fullRebuildCount += 1
                    applyWorkspaceResult(result, builtFiles)
                    settled = true
                    if (deferDocumentAnalysis) {
                        diagnosticFiles = openDocuments.toMap()
                        diagnostics = openDocuments.keys.map { publishDiagnostics(it) }
                    }
                }
                latest
            }
            if (settled) {
                onDocumentDiagnostics?.invoke(diagnostics)
                if (deferDocumentAnalysis) scheduleLiveDiagnostics(result.snapshot, diagnosticFiles, result.affectedDocuments)
                return
            }
            result = synchronized(engineLock) {
                engine.update(result.snapshot, workspaceDelta(builtFiles, latestFiles), reporter = cancellationReporter)
            }
            builtFiles = latestFiles
        }
    }

    /** Editor-visible build progress sink (AnalysisProgress), throttled upstream. */
    internal var onBuildProgress: ((AnalysisProgress) -> Unit)? = null

    private fun workspaceBuildReporter(
        progressSink: ((AnalysisProgress) -> Unit)?,
        preReport: () -> Unit = {}
    ): ProgressReporter {
        val sink = progressSink ?: return ProgressReporter { preReport() }
        return ProgressReporter { progress ->
            preReport()
            if (progress.phase == AnalysisProgress.Phase.COMPLETE ||
                progress.completedFiles % 5 == 0
            ) {
                sink(progress)
            }
        }
    }

    private fun effectiveWorkspaceMetadata(): Map<String, String> {
        if (watchedJvmLibraries.isEmpty()) return workspaceMetadata
        val classpathKey = io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration.CLASSPATH_METADATA_KEY
        val existing = workspaceMetadata[classpathKey]
            .orEmpty()
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toMutableList()
        var added = false
        for (libraryPath in watchedJvmLibraries) {
            if (libraryPath !in existing) {
                existing.add(libraryPath)
                added = true
            }
        }
        if (!added) return workspaceMetadata
        return workspaceMetadata.toMutableMap().apply {
            put(classpathKey, existing.joinToString("\n"))
        }
    }

    private fun rebuildFullLocked(files: Map<VirtualPath, String>): Set<VirtualPath> {
        val reporter = workspaceBuildReporter(onBuildProgress)
        val result = synchronized(engineLock) {
            engine.build(
                LuaWorkspaceInput(files = files, metadata = effectiveWorkspaceMetadata()),
                reporter = reporter
            )
        }
        fullRebuildCount += 1
        applyWorkspaceResult(result, files)
        return result.affectedDocuments
    }

    private fun buildWorkspace(
        files: Map<VirtualPath, String>,
        metadata: Map<String, String>
    ): WorkspaceUpdateResult {
        val reporter = workspaceBuildReporter(onBuildProgress) {
            if (closed) throw java.util.concurrent.CancellationException("Language server closed")
        }
        return synchronized(engineLock) {
            cancellationReporter.report(AnalysisProgress(AnalysisProgress.Phase.PARSING))
            engine.build(LuaWorkspaceInput(files = files, metadata = metadata), reporter = reporter)
        }
    }

    private val dexWarmupStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun warmUpConfiguredDexLibraries(metadata: Map<String, String>) {
        if (closed || !dexWarmupStarted.compareAndSet(false, true)) return
        val dexPaths = buildList {
            metadata["jvm.androidDex"]?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
            metadata["jvm.classpath"]?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
        }
        if (dexPaths.isEmpty()) return
        spawnBackgroundThread("lsp-dex-warmup") {
            try {
                overlayCompileGate.await(60, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@spawnBackgroundThread
            }
            if (closed) return@spawnBackgroundThread
            dexPaths.forEach { path ->
                if (closed) return@spawnBackgroundThread
                runCatching {
                    io.github.dingyi222666.luaparser.interop.jvm.DexLibraryMounter.libraryFor(java.io.File(path))
                }
            }
        }
    }

    fun setWorkspaceMetadata(metadata: Map<String, String>): Unit = synchronized(stateLock) {
        if (closed) return
        workspaceMetadata = metadata.toMap()
        warmUpConfiguredDexLibraries(workspaceMetadata)
        try {
            rebuildFull()
        } catch (cancelled: java.util.concurrent.CancellationException) {
            if (!closed) throw cancelled
        }
    }

    private val warmedDexImports: MutableSet<String> =
        java.util.Collections.synchronizedSet(LinkedHashSet())

    private fun warmDexImportsIn(source: String) {
        if (closed) return
        DEX_IMPORT_REGEX.findAll(source).forEach { match ->
            if (closed) return@forEach
            val target = match.groupValues[1].trim()
            if (!target.endsWith(".dex") && !target.endsWith(".apk")) return@forEach
            val file = java.io.File(target)
            if (!file.isFile) return@forEach
            val key = "${file.absolutePath}#${file.lastModified()}#${file.length()}"
            if (!warmedDexImports.add(key)) return@forEach
            val importTarget = "import '${file.absolutePath}'"
            spawnBackgroundThread("lsp-dex-import-warmup") {
                if (closed) return@spawnBackgroundThread
                activeThreadLiveCheckpoint.set(::checkConnectionOpen)
                try {
                    runCatching {
                        io.github.dingyi222666.luaparser.interop.jvm.DexLibraryMounter.libraryFor(file)
                        if (closed) return@runCatching
                        val metadata = synchronized(stateLock) { effectiveWorkspaceMetadata().toMap() }
                        if (closed) return@runCatching
                        liveBufferEngine.warmImportTargets(listOf(importTarget), metadata)
                    }.onFailure {
                        if (!closed && it !is java.util.concurrent.CancellationException) {
                            lspDeviceLog { "LSP-DEVICE: dex import warmup failed for ${file.name}: $it" }
                        }
                    }
                } finally {
                    activeThreadLiveCheckpoint.remove()
                }
            }
        }
    }

    private fun forgetIndexedFileTokens(virtualPath: VirtualPath, uri: String) {
        indexedWorkspaceUris.putIfAbsent(virtualPath, uri)
        if (virtualPath !in openDocuments) {
            semanticTokensCache.remove(virtualPath)
            inlayHintsCache.remove(virtualPath)
        }
    }

    fun applyWatchedFileChanges(changes: List<FileEvent>): Unit = synchronized(stateLock) {
        if (closed) return
        var mutated = false
        var jvmLibraryChanged = false
        changes.forEach { event ->
            val uri = event.uri?.takeIf { it.isNotBlank() } ?: return@forEach
            if (isJvmLibraryUri(uri)) {
                val file = pathFromFileUri(uri)?.toFile()
                val absolutePath = file?.absolutePath
                when (event.type) {
                    FileChangeType.Created, FileChangeType.Changed -> {
                        if (file != null && file.isFile) {
                            if (io.github.dingyi222666.luaparser.interop.jvm.DexLibraryMounter.isMountableDexLibrary(file)) {
                                runCatching {
                                    io.github.dingyi222666.luaparser.interop.jvm.DexLibraryMounter.libraryFor(file)
                                }
                            }
                            if (absolutePath != null) {
                                watchedJvmLibraries.add(absolutePath)
                            }
                            jvmLibraryChanged = true
                        }
                    }

                    FileChangeType.Deleted -> {
                        if (absolutePath != null && watchedJvmLibraries.remove(absolutePath)) {
                            jvmLibraryChanged = true
                        } else if (absolutePath != null) {
                            jvmLibraryChanged = true
                        }
                    }

                    else -> Unit
                }
                return@forEach
            }
            if (!isLuaOrAlyUri(uri)) {
                return@forEach
            }
            val virtualPath = virtualPathForWatchedUri(uri)
            when (event.type) {
                FileChangeType.Deleted -> {
                    if (indexedWorkspaceFiles.remove(virtualPath) != null) mutated = true
                    forgetIndexedFileTokens(virtualPath, uri)
                }

                FileChangeType.Created, FileChangeType.Changed -> {
                    val source = pathFromFileUri(uri)?.let(::readWorkspaceSource)
                    if (source != null) {
                        val previous = indexedWorkspaceFiles.put(virtualPath, source)
                        indexedWorkspaceUris[virtualPath] = uri
                        if (previous != source) {
                            mutated = true
                        }
                    } else if (event.type == FileChangeType.Changed) {
                        if (indexedWorkspaceFiles.remove(virtualPath) != null) {
                            forgetIndexedFileTokens(virtualPath, uri)
                            mutated = true
                        }
                    }
                }

                else -> Unit
            }
        }
        if (jvmLibraryChanged) {
            try {
                if (deferDocumentAnalysis) {
                    scheduleDocumentRefresh()
                } else {
                    rebuildFull()
                }
            } catch (cancelled: java.util.concurrent.CancellationException) {
                if (!closed) throw cancelled
            }
        } else if (mutated) {
            try {
                refreshIncremental()
            } catch (cancelled: java.util.concurrent.CancellationException) {
                if (!closed) throw cancelled
            }
        }
    }

    fun applyWorkspaceFolderChanges(
        added: List<WorkspaceFolder>,
        removed: List<WorkspaceFolder>
    ): Unit = synchronized(stateLock) {
        if (closed || (added.isEmpty() && removed.isEmpty())) {
            return
        }

        val removedKeys = removed.mapNotNull(::folderUriKey).toSet()
        if (removedKeys.isNotEmpty()) {
            workspaceFolders = workspaceFolders.filter { folderUriKey(it) !in removedKeys }
        }

        val existingKeys = workspaceFolders.mapNotNull(::folderUriKey).toSet()
        val toAdd = added.filter { folder -> folderUriKey(folder)?.let { it !in existingKeys } == true }
        if (toAdd.isNotEmpty()) {
            workspaceFolders = workspaceFolders + toAdd
        }

        refreshWorkspaceFolderUriPrefixes()
        refreshWorkspaceFolderIndex()
        try {
            refreshIncremental()
        } catch (cancelled: java.util.concurrent.CancellationException) {
            if (!closed) throw cancelled
        }
    }

    private fun folderUriKey(folder: WorkspaceFolder): String? {
        val uri = folder.uri?.takeIf { it.isNotBlank() } ?: return null
        return pathFromFileUri(uri)?.toString()
            ?: normalizeLspFileUriPath(uri)?.normalizeWorkspacePathPrefix()
            ?: uri.trim().trimEnd('/')
    }

    /** Receives fresh diagnostics after deferred Android document analysis. */
    internal var onDocumentDiagnostics: ((List<PublishDiagnosticsParams>) -> Unit)? = null

    private val documentRefreshLock = Any()
    private var documentRefreshPending = false
    private var documentRefreshRunning = false

    private data class LiveDiagnosticWork(
        val generation: Long,
        val snapshot: WorkspaceSnapshot,
        val files: Map<VirtualPath, String>,
        val checkOrder: List<VirtualPath>
    )

    private val liveDiagnosticLock = Any()
    private var liveDiagnosticGeneration = 0L
    private var pendingLiveDiagnostics: LiveDiagnosticWork? = null
    private var liveDiagnosticRunning = false
    private var pendingEditedCheck: LiveDiagnosticWork? = null
    private var editedCheckRunning = false
    private val inFlightLiveChecks = mutableSetOf<Pair<VirtualPath, Long>>()
    private var lastDiagnosticFiles: Map<VirtualPath, String> = emptyMap()
    private val checkedLiveDiagnostics =
        LinkedHashMap<Pair<VirtualPath, String>, List<io.github.dingyi222666.luaparser.semantic.api.Diagnostic>>(16, 0.75f, true)

    private fun rememberCheckedDiagnostics(
        key: Pair<VirtualPath, String>,
        value: List<io.github.dingyi222666.luaparser.semantic.api.Diagnostic>
    ) {
        synchronized(liveDiagnosticLock) {
            if (closed) return
            checkedLiveDiagnostics[key] = value
            while (checkedLiveDiagnostics.size > 32) {
                checkedLiveDiagnostics.remove(checkedLiveDiagnostics.keys.first())
            }
        }
    }

    internal var onLiveDiagnosticsFileChecked: ((VirtualPath) -> Unit)? = null

    private fun scheduleLiveDiagnostics(
        snapshot: WorkspaceSnapshot,
        files: Map<VirtualPath, String>,
        affectedDocuments: Set<VirtualPath>
    ) {
        var spawnSlowLane = false
        var spawnEditedLane = false
        synchronized(liveDiagnosticLock) {
            if (closed) return
            checkedLiveDiagnostics.keys.retainAll { key -> key.first in files }
            affectedDocuments.forEach { path -> checkedLiveDiagnostics.keys.removeAll { it.first == path } }
            val changed = files.keys.filter { files[it] != lastDiagnosticFiles[it] }
            val unchanged = files.keys - changed.toSet()
            val generation = ++liveDiagnosticGeneration
            val sortedChanged = changed.sortedBy { files[it]?.length ?: Int.MAX_VALUE }
            pendingLiveDiagnostics = LiveDiagnosticWork(
                generation = generation,
                snapshot = snapshot,
                files = files,
                checkOrder = sortedChanged + unchanged.sortedBy { files[it]?.length ?: Int.MAX_VALUE }
            )
            lastDiagnosticFiles = files
            if (liveDiagnosticRunning) {
                if (sortedChanged.isNotEmpty()) {
                    pendingEditedCheck = LiveDiagnosticWork(
                        generation = generation,
                        snapshot = snapshot,
                        files = files,
                        checkOrder = sortedChanged
                    )
                    if (!editedCheckRunning) {
                        editedCheckRunning = true
                        spawnEditedLane = true
                    }
                }
            } else {
                pendingEditedCheck = null
                liveDiagnosticRunning = true
                spawnSlowLane = true
            }
        }
        if (spawnEditedLane) {
            spawnLiveDiagnosticsWorker(
                threadName = "lsp-live-diagnostics-edited",
                laneTag = "edited",
                takeWork = { takeEditedLaneWork() },
                supersededFor = { work -> editedLaneSupersededFor(work) },
                clearLaneRunning = { synchronized(liveDiagnosticLock) { editedCheckRunning = false } }
            )
        }
        if (spawnSlowLane) {
            spawnLiveDiagnosticsWorker(
                threadName = "lsp-live-diagnostics",
                laneTag = "all",
                takeWork = { takeSlowLaneWork() },
                supersededFor = { work -> slowLaneSupersededFor(work) },
                clearLaneRunning = { synchronized(liveDiagnosticLock) { liveDiagnosticRunning = false } }
            )
        }
    }

    private fun spawnLiveDiagnosticsWorker(
        threadName: String,
        laneTag: String,
        takeWork: () -> LiveDiagnosticWork?,
        supersededFor: (LiveDiagnosticWork) -> (VirtualPath) -> Boolean,
        clearLaneRunning: () -> Unit
    ) {
        var started = false
        try {
            started = spawnBackgroundThread(threadName) {
                runLiveDiagnosticsWorker(laneTag, takeWork, supersededFor, clearLaneRunning)
            } != null
        } finally {
            if (!started) {
                clearLaneRunning()
            }
        }
    }

    private fun runLiveDiagnosticsWorker(
        laneTag: String,
        takeWork: () -> LiveDiagnosticWork?,
        supersededFor: (LiveDiagnosticWork) -> (VirtualPath) -> Boolean,
        clearLaneRunning: () -> Unit
    ) {
        var clearedNormally = false
        try {
            val pipeline = io.github.dingyi222666.luaparser.semantic.SemanticPipeline()
            while (true) {
                val work = takeWork()
                if (work == null) {
                    clearedNormally = true
                    return
                }
                try {
                    lspDeviceLog {
                        "LSP-DEVICE: liveDiagnostics worker start lane=$laneTag files=${work.files.size} " +
                            "order=${work.checkOrder.map { it.value }}"
                    }
                    val checkedFiles = work.snapshot.files.toMutableMap()
                    val diagnosticResolver = io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceModuleResolver(
                        work.snapshot, deferDependencyGlobals = true
                    )
                    val completedPaths = mutableListOf<VirtualPath>()
                    val publishedPaths = mutableSetOf<VirtualPath>()
                    val superseded = supersededFor(work)
                    for (path in work.checkOrder) {
                        if (superseded(path)) break
                        checkLiveDiagnosticsFile(
                            work, path, checkedFiles, completedPaths, publishedPaths,
                            pipeline, diagnosticResolver, superseded
                        )
                    }
                    activeThreadLiveCheckpoint.remove()
                    finishLiveDiagnosticsWork(work, checkedFiles, completedPaths, publishedPaths, pipeline)
                } catch (_: ObsoleteLiveAnalysis) {
                } catch (_: java.util.concurrent.CancellationException) {
                } catch (failure: Throwable) {
                    if (!closed) System.err.println("LSP: live diagnostics failed: $failure")
                } finally {
                    activeThreadLiveCheckpoint.remove()
                }
            }
        } catch (t: Throwable) {
            System.err.println("LSP: live diagnostics $laneTag lane worker died: $t")
        } finally {
            activeThreadLiveCheckpoint.remove()
            if (!clearedNormally) {
                clearLaneRunning()
            }
        }
    }

    private fun takeSlowLaneWork(): LiveDiagnosticWork? = try {
        synchronized(liveDiagnosticLock) {
            val pending = if (closed) null else pendingLiveDiagnostics
            if (pending == null) {
                if (closed) pendingLiveDiagnostics = null
                liveDiagnosticRunning = false
                null
            } else {
                pendingLiveDiagnostics = null
                pending
            }
        }
    } catch (t: Throwable) {
        synchronized(liveDiagnosticLock) { liveDiagnosticRunning = false }
        System.err.println("LSP: live diagnostics worker died taking work: $t")
        null
    }

    private fun takeEditedLaneWork(): LiveDiagnosticWork? = try {
        synchronized(liveDiagnosticLock) {
            val pending = if (closed) null else pendingEditedCheck
            if (pending == null) {
                if (closed) pendingEditedCheck = null
                editedCheckRunning = false
                null
            } else {
                pendingEditedCheck = null
                pending
            }
        }
    } catch (t: Throwable) {
        synchronized(liveDiagnosticLock) { editedCheckRunning = false }
        System.err.println("LSP: live diagnostics edited lane worker died taking work: $t")
        null
    }

    private fun slowLaneSupersededFor(work: LiveDiagnosticWork): (VirtualPath) -> Boolean = { path ->
        synchronized(liveDiagnosticLock) {
            val full = pendingLiveDiagnostics
            val edited = pendingEditedCheck
            closed ||
                (full != null && full.generation > work.generation && full.files[path] != work.files[path]) ||
                (edited != null && edited.generation > work.generation && edited.files[path] != work.files[path])
        }
    }

    private fun editedLaneSupersededFor(work: LiveDiagnosticWork): (VirtualPath) -> Boolean = { path ->
        synchronized(liveDiagnosticLock) {
            val full = pendingLiveDiagnostics
            val edited = pendingEditedCheck
            closed ||
                (edited != null && edited.generation > work.generation && edited.files[path] != work.files[path]) ||
                (full != null && full.generation > work.generation && full.files[path] != work.files[path])
        }
    }

    private fun checkLiveDiagnosticsFile(
        work: LiveDiagnosticWork,
        path: VirtualPath,
        checkedFiles: MutableMap<VirtualPath, WorkspaceSnapshot.FileSnapshot>,
        completedPaths: MutableList<VirtualPath>,
        publishedPaths: MutableSet<VirtualPath>,
        pipeline: io.github.dingyi222666.luaparser.semantic.SemanticPipeline,
        diagnosticResolver: io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceModuleResolver,
        superseded: (VirtualPath) -> Boolean
    ): Boolean {
        val checkStart = System.currentTimeMillis()
        val file = checkedFiles[path] ?: return false
        val semantic = file.semanticFile ?: return false
        fun isCurrent() = !closed && openDocuments[path] == work.files[path]
        if (!synchronized(stateLock) { isCurrent() }) {
            lspDeviceLog { "LSP-DEVICE: liveDiagnostics skip ${path.value} (superseded)" }
            return false
        }
        activeThreadLiveCheckpoint.set {
            synchronized(stateLock) {
                if (!isCurrent()) throw ObsoleteLiveAnalysis()
            }
            if (superseded(path)) {
                throw ObsoleteLiveAnalysis()
            }
        }
        val flightKey = path to work.generation
        val cachedDiagnostics = synchronized(liveDiagnosticLock) {
            val cached = checkedLiveDiagnostics[path to semantic.source]
            if (cached == null && !inFlightLiveChecks.add(flightKey)) return false
            cached
        }
        val checked = if (cachedDiagnostics != null) {
            pipeline.finishDiagnostics(
                semantic.snapshot,
                io.github.dingyi222666.luaparser.semantic.checker.CheckerPassResult(
                    binder = semantic.snapshot.binder,
                    diagnostics = cachedDiagnostics
                )
            )
        } else {
            try {
                val evaluations = java.util.concurrent.atomic.AtomicLong()
                val watchdogFuture: ScheduledFuture<*>? = if (DEBUG_LSP_DEVICE && !closed) {
                    val checkerThread = Thread.currentThread()
                    val ticks = AtomicInteger(0)
                    val futureRef = AtomicReference<ScheduledFuture<*>?>()
                    runCatching {
                        publicationGraceScheduler.scheduleAtFixedRate({
                            if (closed || ticks.incrementAndGet() > 10) {
                                futureRef.get()?.cancel(false)
                                return@scheduleAtFixedRate
                            }
                            val stack = checkerThread.stackTrace
                                .filter { it.className.contains("luaparser") }
                                .take(8)
                                .joinToString(" <- ") { it.methodName }
                            lspDeviceLog {
                                "LSP-DEVICE: liveDiagnostics checking ${path.value} " +
                                    "ms=${System.currentTimeMillis() - checkStart} evals=${evaluations.get()} " +
                                    "at=[$stack]"
                            }
                        }, 2000L, 2000L, TimeUnit.MILLISECONDS).also { futureRef.set(it) }
                    }.getOrNull()
                } else {
                    null
                }
                val checkingSnapshot = semantic.snapshot.copy(
                    workspaceContext = semantic.snapshot.workspaceContext.copy(
                        workspaceResolver = diagnosticResolver,
                        resolveImportedSymbol = null,
                        resolveImportTarget = null,
                        onExpressionEvaluation = {
                            evaluations.incrementAndGet()
                            checkLiveAnalysisCurrent()
                        },
                        analysisCheckpoint = {
                            checkLiveAnalysisCurrent()
                            semantic.snapshot.workspaceContext.analysisCheckpoint()
                            checkLiveAnalysisCurrent()
                        }
                    ).withWorkspaceImportEffects()
                )
                try {
                    pipeline.finishDiagnostics(checkingSnapshot)
                } finally {
                    watchdogFuture?.cancel(false)
                }
                    .copy(workspaceContext = semantic.snapshot.workspaceContext).also {
                        checkLiveAnalysisCurrent()
                        rememberCheckedDiagnostics(path to semantic.source, it.checker.diagnostics)
                    }
            } finally {
                synchronized(liveDiagnosticLock) {
                    inFlightLiveChecks.remove(flightKey)
                }
            }
        }
        lspDeviceLog {
            "LSP-DEVICE: liveDiagnostics checked $path cached=${cachedDiagnostics != null} " +
                "in ${System.currentTimeMillis() - checkStart}ms"
        }
        val checkedFile = file.copy(semanticFile = WorkspaceSemanticFile(
            path, semantic.source, semantic.chunk, checked.model, checked, semantic.recoveryDiagnostics
        ))
        checkedFiles[path] = checkedFile
        completedPaths += path
        val diagnostic = synchronized(stateLock) {
            if (isCurrent()) {
                publishDiagnostics(path, checkedFile = checkedFile)
            } else null
        }
        diagnostic?.let {
            onDocumentDiagnostics?.invoke(listOf(it))
            publishedPaths += path
        }
        if (cachedDiagnostics == null) onLiveDiagnosticsFileChecked?.invoke(path)
        return true
    }

    private fun finishLiveDiagnosticsWork(
        work: LiveDiagnosticWork,
        checkedFiles: Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>,
        completedPaths: List<VirtualPath>,
        publishedPaths: Set<VirtualPath>,
        pipeline: io.github.dingyi222666.luaparser.semantic.SemanticPipeline
    ) {
        val diagnostics = synchronized(stateLock) {
            if (!closed) {
                val merged = this.snapshot.files.toMutableMap()
                val mergedPaths = completedPaths.filter { path ->
                    val checkedFile = checkedFiles[path] ?: return@filter false
                    val checkedSemantic = checkedFile.semanticFile ?: return@filter false
                    val currentFile = merged[path] ?: return@filter false
                    val currentSemantic = currentFile.semanticFile ?: return@filter false
                    if (openDocuments[path] != work.files[path] ||
                        currentSemantic.source != checkedSemantic.source) return@filter false
                    val checked = pipeline.finishDiagnostics(
                        currentSemantic.snapshot,
                        checkedSemantic.snapshot.checker.copy(binder = currentSemantic.snapshot.binder)
                    )
                    merged[path] = currentFile.copy(semanticFile = WorkspaceSemanticFile(
                        path, currentSemantic.source, currentSemantic.chunk,
                        checked.model, checked,
                        currentSemantic.recoveryDiagnostics
                    ))
                    true
                }
                if (mergedPaths.isNotEmpty()) {
                    this.snapshot = this.snapshot.copy(files = merged)
                    queries = queries.withDiagnosticsOnlySnapshot(this.snapshot)
                }
                mergedPaths.filterNot { it in publishedPaths }.map { publishDiagnostics(it) }
            } else emptyList()
        }
        onDocumentDiagnostics?.invoke(diagnostics)
    }

    private fun scheduleDocumentRefresh() {
        synchronized(documentRefreshLock) {
            if (closed) return
            documentRefreshPending = true
            if (documentRefreshRunning) return
            documentRefreshRunning = true
        }
        val started = spawnBackgroundThread("lsp-document-refresh") {
            try {
                while (true) {
                    synchronized(documentRefreshLock) {
                        if (closed || !documentRefreshPending) {
                            documentRefreshRunning = false
                            return@spawnBackgroundThread
                        }
                        documentRefreshPending = false
                    }
                    try {
                        Thread.sleep(LIVE_ANALYSIS_DEBOUNCE_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        synchronized(documentRefreshLock) { documentRefreshRunning = false }
                        return@spawnBackgroundThread
                    }
                    synchronized(documentRefreshLock) {
                        if (closed) {
                            documentRefreshRunning = false
                            return@spawnBackgroundThread
                        }
                    }
                    if (synchronized(documentRefreshLock) { documentRefreshPending }) {
                        continue
                    }
                    val liveFiles = synchronized(stateLock) {
                        if (snapshotReady) null else openDocuments.toMap()
                    }
                    if (liveFiles != null) {
                        val result = try {
                            analyzeLiveBuffers(liveFiles)
                        } catch (_: ObsoleteLiveAnalysis) {
                            synchronized(documentRefreshLock) { documentRefreshPending = true }
                            continue
                        } catch (_: java.util.concurrent.CancellationException) {
                            synchronized(documentRefreshLock) { documentRefreshRunning = false }
                            return@spawnBackgroundThread
                        }
                        val published = synchronized(stateLock) {
                            if (!closed && !snapshotReady && openDocuments == liveFiles) {
                                snapshot = result.snapshot
                                queries = LuaWorkspaceQueryFacade(snapshot)
                                lspDeviceLog {
                                    "LSP-DEVICE: published live files=${liveFiles.map { (p, s) -> "$p:${s.length}/${snapshot.files[p]?.semanticFile?.source?.length}" }}"
                                }
                                signalQueryPublication()
                                firstLivePublication.countDown()
                                true
                            } else {
                                synchronized(documentRefreshLock) { documentRefreshPending = true }
                                false
                            }
                        }
                        if (published) scheduleLiveDiagnostics(result.snapshot, liveFiles, result.affectedDocuments)
                        continue
                    }
                    val diagnostics = refreshDeferredWorkspace()
                    onDocumentDiagnostics?.invoke(diagnostics)
                }
            } catch (_: java.util.concurrent.CancellationException) {
                synchronized(documentRefreshLock) { documentRefreshRunning = false }
            } catch (failure: Exception) {
                synchronized(documentRefreshLock) { documentRefreshRunning = false }
                if (!closed) System.err.println("LSP: document refresh failed: ${failure.message}")
            }
        }
        if (started == null) {
            synchronized(documentRefreshLock) { documentRefreshRunning = false }
        }
    }

    private fun refreshDeferredWorkspace(): List<PublishDiagnosticsParams> {
        val (previous, syncedFiles, files) = synchronized(stateLock) {
            Triple(snapshot, lastSyncedFiles, currentWorkspaceFiles())
        }
        val delta = workspaceDelta(syncedFiles, files)
        if (delta.upserts.isEmpty() && delta.removals.isEmpty()) {
            val openFiles = synchronized(stateLock) { openDocuments.toMap() }
            scheduleLiveDiagnostics(previous, openFiles, emptySet())
            return emptyList()
        }
        val result = synchronized(engineLock) {
            engine.update(previous, delta, reporter = cancellationReporter)
        }
        var diagnosticFiles: Map<VirtualPath, String>? = null
        val diagnostics = synchronized(stateLock) {
            if (!closed && snapshot === previous && currentWorkspaceFiles() == files) {
                incrementalUpdateCount += 1
                applyWorkspaceResult(result, files)
                diagnosticFiles = openDocuments.toMap()
                openDocuments.keys.map { publishDiagnostics(it) }
            } else {
                synchronized(documentRefreshLock) { documentRefreshPending = true }
                emptyList()
            }
        }
        onDocumentDiagnostics?.invoke(diagnostics)
        diagnosticFiles?.let { scheduleLiveDiagnostics(result.snapshot, it, result.affectedDocuments) }
        return emptyList()
    }

    fun didOpen(params: DidOpenTextDocumentParams): PublishDiagnosticsParams {
        val document = params.textDocument
        if (closed) return PublishDiagnosticsParams(document.uri, emptyList())
        val path = pathOf(document.uri)
        synchronized(stateLock) {
            if (closed) return PublishDiagnosticsParams(document.uri, emptyList())
            openDocuments[path] = document.text
            documentUris[path] = document.uri
            if (!deferDocumentAnalysis) {
                try {
                    refreshIncremental()
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    if (!closed) throw cancelled
                    return PublishDiagnosticsParams(document.uri, emptyList())
                }
                return publishDiagnostics(path)
            }
        }
        warmDexImportsIn(document.text)
        scheduleDocumentRefresh()
        return PublishDiagnosticsParams(document.uri, emptyList())
    }

    fun didChange(params: DidChangeTextDocumentParams): List<PublishDiagnosticsParams> = synchronized(stateLock) {
        if (closed) return@synchronized emptyList()
        val path = pathOf(params.textDocument)
        val baseSource = sourceFor(path)
            ?: snapshot.files[path]?.semanticFile?.source
            ?: ""
        openDocuments[path] = applyContentChanges(baseSource, params.contentChanges)
        documentUris[path] = params.textDocument.uri
        if (deferDocumentAnalysis) {
            openDocuments[path]?.let(::warmDexImportsIn)
            scheduleDocumentRefresh()
            return@synchronized emptyList<PublishDiagnosticsParams>()
        }
        val affected = try {
            refreshIncremental()
        } catch (cancelled: java.util.concurrent.CancellationException) {
            if (!closed) throw cancelled
            return@synchronized emptyList()
        }
        val publishOrder = linkedSetOf(path)
        affected.filter { it in openDocuments }.sortedBy { it.value }.forEach(publishOrder::add)
        publishOrder.map(::publishDiagnostics)
    }

    fun didClose(params: DidCloseTextDocumentParams): List<PublishDiagnosticsParams> {
        val uri = params.textDocument.uri
        val path = pathOf(uri)
        val republished = synchronized(stateLock) {
            val closedChunk = snapshot.files[path]?.semanticFile?.chunk
            if (closedChunk != null && cachedIndexChunk === closedChunk) {
                cachedIndexChunk = null
                cachedIndex = null
            }
            openDocuments.remove(path)
            documentUris.remove(path)
            semanticTokensCache.remove(path)
            inlayHintsCache.remove(path)
            if (closed) {
                emptyList()
            } else if (!deferDocumentAnalysis) {
                try {
                    refreshIncremental().filter { it != path && it in openDocuments }.map(::publishDiagnostics)
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    if (!closed) throw cancelled
                    emptyList()
                }
            } else null
        }
        synchronized(liveDiagnosticLock) {
            checkedLiveDiagnostics.keys.removeAll { it.first == path }
        }
        if (republished == null && !closed) scheduleDocumentRefresh()
        return republished.orEmpty() + PublishDiagnosticsParams(uri, emptyList())
    }

    fun didSave(@Suppress("UNUSED_PARAMETER") params: DidSaveTextDocumentParams) {
    }

    fun hover(params: HoverParams): Hover? {
        // Lock-free w.r.t. stateLock: never queue behind the cold build, while guarding
        // concurrent reads of the shared facade instance's internal resolver/type caches.
        val queriesNow = queries
        val path = pathOf(params.textDocument)
        val parserPosition = params.position.toParserPosition()
        val (result, documentation) = withQueryFacade(queriesNow) { facade ->
            val hovered = facade.hover(path, parserPosition)
            val doc = hovered?.let { facade.hoverDocumentation(path, parserPosition, it) }
            hovered to doc
        }
        result ?: return null
        val preferredTypeDisplay = preferredLspHoverTypeDisplay(
            primary = result.callableDisplayName ?: result.typeInfo?.displayName,
            secondary = result.symbol?.declaredType?.displayName ?: result.symbol?.type?.displayName,
            tertiary = result.symbol?.detail
        )
        val content = buildHoverContent(
            name = result.symbol?.name,
            detail = result.symbol?.detail?.takeUnless { detail ->
                result.callableDisplayName != null ||
                    (preferredTypeDisplay != null && (detail == "unknown" || detail == "any") &&
                        preferredTypeDisplay != detail)
            },
            typeDisplayName = preferredTypeDisplay,
            documentation = documentation
        ) ?: return null
        return Hover().apply { contents = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, content)) }
    }

    fun completion(path: String, line: Int, character: Int): CompletionList {
        return completion(queries, path, line, character)
    }

    private fun completion(
        queriesNow: LuaWorkspaceQueryFacade,
        path: String,
        line: Int,
        character: Int,
        nameFilter: ((String) -> Boolean)? = null
    ): CompletionList {
        val t0 = if (DEBUG_LSP_DEVICE) System.currentTimeMillis() else 0L
        val targetPath = pathFromClientPath(path)
        val cacheKey = CompletionCacheKey(targetPath, line, character)
        val cachedUnfiltered = synchronized(completionCacheLock) {
            completionCache?.takeIf { it.facade === queriesNow }?.entries?.get(cacheKey)
        }
        val position = Position(line + 1, character + 1)
        val rawItems = if (cachedUnfiltered != null) {
            if (nameFilter == null) cachedUnfiltered
            else cachedUnfiltered.filter { nameFilter(it.label) }
        } else {
            val computed = withQueryFacade(queriesNow) { it.completionsMatching(targetPath, position, nameFilter) }
            if (nameFilter == null) {
                synchronized(completionCacheLock) {
                    val cache = completionCache?.takeIf { it.facade === queriesNow }
                        ?: FacadeCompletionCache(queriesNow).also { completionCache = it }
                    cache.entries[cacheKey] = computed
                    while (cache.entries.size > 16) {
                        cache.entries.remove(cache.entries.keys.first())
                    }
                }
            }
            computed
        }
        val deprecatedLabels = withQueryFacade(queriesNow) { it.deprecatedCompletionLabels(targetPath, position) }
        val items = ArrayList<CompletionItem>(rawItems.size)
        for (completion in rawItems) {
            if (completion.label.isBlank()) continue
            items.add(
                CompletionItem(completion.label).apply {
                    kind = completion.kind.toLspKind()
                    detail = completion.detail
                    insertText = completion.insertText
                    insertTextFormat = InsertTextFormat.PlainText
                    sortText = completion.sortText
                    if (completion.label in deprecatedLabels) {
                        tags = listOf(CompletionItemTag.Deprecated)
                    }
                }
            )
        }
        lspDeviceLog {
            "LSP-DEVICE: completion ${System.currentTimeMillis() - t0}ms items=${items.size} ready=$snapshotReady path=$path"
        }
        return CompletionList(false, items)
    }

    internal fun completionAsync(path: String, line: Int, character: Int): CompletableFuture<CompletionList> {
        if (!deferDocumentAnalysis) return CompletableFuture.completedFuture(completion(path, line, character))
        if (closed) return cancelledCompletion()
        return try {
            CompletableFuture.supplyAsync({
                val virtualPath = pathFromClientPath(path)
                val revision = synchronized(stateLock) {
                    checkConnectionOpen()
                    val source = openDocuments[virtualPath]
                    val semantic = snapshot.files[virtualPath]?.semanticFile
                    Triple(
                        queries to semantic?.snapshot?.binder,
                        source,
                        if (source == null || semantic?.source == source) null else nextQueryPublication
                    )
                }
                val waiting = revision.third
                fun staleFacadeCompletion(): CompletionList =
                    completion(
                        revision.first.first,
                        path,
                        line,
                        character,
                        revision.second?.let { completionNameFilter(it, line, character) }
                    )
                if (waiting != null) {
                    val grace = CompletableFuture<Boolean>()
                    try {
                        publicationGraceScheduler.schedule(
                            { grace.complete(false) },
                            COMPLETION_PUBLICATION_GRACE_MS,
                            TimeUnit.MILLISECONDS
                        )
                    } catch (rejected: java.util.concurrent.RejectedExecutionException) {
                        if (closed) return@supplyAsync cancelledCompletion() else throw rejected
                    }
                    waiting.thenApply { true }
                        .applyToEither(grace) { published -> published }
                        .thenCompose { published ->
                            if (published) completionAsync(path, line, character)
                            else {
                                synchronized(stateLock) { checkConnectionOpen() }
                                CompletableFuture.completedFuture(staleFacadeCompletion())
                            }
                        }
                } else {
                    val result = staleFacadeCompletion()
                    val stillCurrent = synchronized(stateLock) {
                        checkConnectionOpen()
                        openDocuments[virtualPath] == revision.second &&
                            snapshot.files[virtualPath]?.semanticFile?.snapshot?.binder === revision.first.second
                    }
                    if (stillCurrent) CompletableFuture.completedFuture(result)
                    else completionAsync(path, line, character)
                }
            }, completionExecutor).thenCompose { it }
        } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            if (closed) cancelledCompletion() else throw rejected
        }
    }

    private fun completionNameFilter(source: String, line: Int, character: Int): ((String) -> Boolean)? {
        val end = lspOffsetAt(source, org.eclipse.lsp4j.Position(line, character))
        var start = end
        while (start > 0) {
            val c = source[start - 1]
            if (c != '_' && !c.isLetterOrDigit()) break
            start--
        }
        if (start == end) return null
        val prefix = source.substring(start, end)
        return { candidate ->
            var matched = 0
            for (c in candidate) {
                if (c.equals(prefix[matched], ignoreCase = true)) matched++
                if (matched == prefix.length) break
            }
            matched == prefix.length
        }
    }

    private fun cancelledCompletion() = CompletableFuture<CompletionList>().apply {
        completeExceptionally(java.util.concurrent.CancellationException("Language server closed"))
    }

    fun resolveCompletionItem(item: CompletionItem): CompletionItem = synchronized(stateLock) {
        try { enrichResolvedCompletionItem(item) } catch (_: Exception) { item }
    }

    private fun enrichResolvedCompletionItem(item: CompletionItem): CompletionItem {
        val label = item.label
        if (label.isNullOrBlank()) {
            return item
        }

        val resolved = CompletionItem(label).apply {
            kind = item.kind; labelDetails = item.labelDetails; insertTextMode = item.insertTextMode
            detail = item.detail; documentation = item.documentation
            insertText = item.insertText; insertTextFormat = item.insertTextFormat
            sortText = item.sortText; filterText = item.filterText
            textEdit = item.textEdit; additionalTextEdits = item.additionalTextEdits
            command = item.command; data = item.data; preselect = item.preselect
            tags = item.tags; commitCharacters = item.commitCharacters
            copyLegacyDeprecatedFlag(item, this)
        }

        resolved.detail = resolved.detail?.takeIf(String::isNotBlank)
            ?: completionKindPresentation[resolved.kind]?.first?.takeIf(String::isNotBlank)

        if (resolved.documentation == null) {
            resolved.documentation = buildList {
                add("**${resolved.label}**")
                resolved.kind?.let { add("_${completionKindPresentation[it]?.second ?: it.name.lowercase()}_") }
                resolved.detail?.takeIf { it.isNotBlank() }?.let { add("`$it`") }
            }.joinToString("\n\n").toLspMarkdownDoc()
        }

        return resolved
    }

    @Suppress("DEPRECATION")
    private fun copyLegacyDeprecatedFlag(source: CompletionItem, target: CompletionItem) {
        target.deprecated = source.deprecated
    }

    private val completionKindPresentation:
        Map<org.eclipse.lsp4j.CompletionItemKind, Pair<String, String>> = mapOf(
        org.eclipse.lsp4j.CompletionItemKind.Function to ("function" to "function"),
        org.eclipse.lsp4j.CompletionItemKind.Method to ("function" to "method"),
        org.eclipse.lsp4j.CompletionItemKind.Variable to ("variable" to "variable"),
        org.eclipse.lsp4j.CompletionItemKind.Field to ("field" to "field"),
        org.eclipse.lsp4j.CompletionItemKind.Property to ("field" to "field"),
        org.eclipse.lsp4j.CompletionItemKind.Keyword to ("keyword" to "keyword"),
        org.eclipse.lsp4j.CompletionItemKind.Snippet to ("snippet" to "snippet"),
        org.eclipse.lsp4j.CompletionItemKind.Module to ("module" to "module"),
        org.eclipse.lsp4j.CompletionItemKind.Class to ("class" to "class"),
        org.eclipse.lsp4j.CompletionItemKind.TypeParameter to ("type" to "type"),
        org.eclipse.lsp4j.CompletionItemKind.Text to ("" to "text")
    )

    fun signatureHelp(params: SignatureHelpParams): SignatureHelp? = synchronized(stateLock) {
        val path = pathOf(params.textDocument)
        val help = withQueryFacade { it.signatureHelp(path, params.position.toParserPosition()) }
            ?: return@synchronized null
        SignatureHelp(
            help.signatures.map { signature ->
                SignatureInformation(signature.label).apply {
                    documentation = signature.documentation.toLspMarkdownDoc()
                    parameters = signature.parameters.map { parameter ->
                        ParameterInformation(parameter.label).apply {
                            documentation = parameter.documentation.toLspMarkdownDoc()
                        }
                    }
                }
            },
            help.activeSignature,
            help.activeParameter
        )
    }

    fun definition(params: DefinitionParams): List<Location> = synchronized(stateLock) {
        val path = pathOf(params.textDocument)
        val position = params.position.toParserPosition()
        val requireLookup = withQueryFacade { it.resolveRequire(path, position) }
        val provider = requireLookup?.provider
        if (provider != null) {
            val moduleName = requireLookup.moduleName
            val range = Range(
                start = Position(1, 1),
                end = Position(1, maxOf(moduleName.length + 1, 2))
            )
            return listOf(Location(uriFor(provider.path), range.toLspRange()))
        }
        withQueryFacade { it.gotoDefinition(path, position) }.map { it.toLspLocation() }
    }

    fun declaration(params: DeclarationParams): List<Location> = synchronized(stateLock) {
        val path = pathOf(params.textDocument)
        withQueryFacade { it.declaration(path, params.position.toParserPosition()) }.map { it.toLspLocation() }
    }

    fun typeDefinition(params: TypeDefinitionParams): List<Location> = synchronized(stateLock) {
        val path = pathOf(params.textDocument)
        withQueryFacade { it.typeDefinition(path, params.position.toParserPosition()) }.map { it.toLspLocation() }
    }

    fun documentHighlights(params: DocumentHighlightParams): List<DocumentHighlight> = synchronized(stateLock) {
        val path = pathOf(params.textDocument)
        val semanticFile = snapshot.files[path]?.semanticFile
        withQueryFacade { it.documentHighlights(path, params.position.toParserPosition()) }
            .filter { it.path == path }
            .map { location ->
                val tightened = tightenDocumentHighlightLocation(semanticFile, path, location)
                DocumentHighlight(
                    tightened.range.toLspRange(),
                    documentHighlightKindFor(semanticFile, path, tightened)
                )
            }
    }

    fun foldingRanges(params: FoldingRangeRequestParams): List<FoldingRange> = synchronized(stateLock) {
        val context = documentContextFor(params.textDocument, requireSource = false)
            ?: return@synchronized emptyList()
        collectFoldingRanges(context.chunk, context.source, documentLineCount(context.source))
    }

    fun selectionRanges(params: SelectionRangeParams): List<SelectionRange> = synchronized(stateLock) {
        val positions = params.positions.orEmpty()
        if (positions.isEmpty()) {
            return@synchronized emptyList()
        }
        val context = documentContextFor(params.textDocument, requireSource = true)
            ?: return@synchronized emptyList()
        val index = positionIndexFor(context.chunk, context.semanticFile)
        positions.mapNotNull { lspPosition ->
            selectionRangeAt(index, lspPosition.toParserPosition())
        }
    }

    fun semanticTokensFull(params: SemanticTokensParams): SemanticTokens =
        synchronized(stateLock) { computeSemanticTokensFull(pathOf(params.textDocument)) }

    fun semanticTokensFullDelta(
        params: SemanticTokensDeltaParams
    ): Either<SemanticTokens, SemanticTokensDelta> = synchronized(stateLock) {
        val path = pathOf(params.textDocument)
        return@synchronized try {
            val full = computeSemanticTokensFull(path)
            if (params.previousResultId == full.resultId) {
                Either.forRight<SemanticTokens, SemanticTokensDelta>(
                    SemanticTokensDelta(emptyList(), full.resultId)
                )
            } else {
                Either.forLeft(full)
            }
        } catch (_: Exception) {
            Either.forLeft(SemanticTokens(emptyList()))
        }
    }

    fun onTypeFormatting(params: DocumentOnTypeFormattingParams): List<TextEdit> = synchronized(stateLock) {
        try {
            val document = params.textDocument ?: return@synchronized emptyList()
            if (document.uri.isNullOrBlank()) return@synchronized emptyList()
            val path = pathOf(document)
            val source = sourceFor(path)
            val analyzed = snapshot.files[path]?.semanticFile?.takeIf { it.source == source }
            withModelRead {
                LspFormattingProvider.onTypeFormatting(params.ch, source, analyzed, params.options)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun computeSemanticTokensFull(path: VirtualPath): SemanticTokens {
        val source = sourceFor(path)
        if (source.isNullOrEmpty()) {
            semanticTokensCache.remove(path)
            return SemanticTokens(emptyList())
        }
        val semanticFile = snapshot.files[path]?.semanticFile
        val previous = semanticTokensCache[path]
        if (previous != null && previous.semanticFile === semanticFile && previous.source == source) {
            return SemanticTokens(previous.resultId, previous.data)
        }
        val data = try {
            withModelRead {
                LspSemanticTokensProvider.encodeSemanticTokens(source, semanticFile)
            }
        } catch (_: Exception) {
            emptyList()
        }
        val resultId = if (previous != null && previous.data == data) {
            previous.resultId
        } else {
            semanticTokensResultSeq += 1L
            "st-${semanticTokensResultSeq}"
        }
        semanticTokensCache[path] = CachedSemanticTokens(
            resultId = resultId,
            data = data,
            source = source,
            semanticFile = semanticFile
        )
        return SemanticTokens(resultId, data)
    }

    fun codeActions(params: CodeActionParams): List<Either<Command, CodeAction>> = synchronized(stateLock) {
        try {
            val document = params.textDocument ?: return@synchronized emptyList()
            val uri = document.uri?.takeIf { it.isNotBlank() } ?: return@synchronized emptyList()
            val path = pathOf(document)
            val source = sourceFor(path) ?: return@synchronized emptyList()
            val semanticFile = snapshot.files[path]?.semanticFile?.takeIf { it.source == source }
            withModelRead {
                LspCodeActionProvider.codeActions(
                    params = params,
                    uri = uri,
                    source = source,
                    semanticFile = semanticFile,
                    workspaceMetadata = effectiveWorkspaceMetadata()
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun inlayHints(params: InlayHintParams): List<InlayHint> = synchronized(stateLock) {
        try {
            val context = documentContextFor(params.textDocument, requireSource = false)
                ?: return@synchronized emptyList()
            val requestRange = params.range
            val cached = inlayHintsCache[context.path]
            if (cached != null &&
                cached.semanticFile === context.semanticFile &&
                cached.source == context.source
            ) {
                if (cached.requestRange == requestRange) {
                    return@synchronized cached.hints.map { it.toLsp() }
                }
                if (requestRange != null &&
                    (cached.requestRange == null || containsRangeLsp(cached.requestRange, requestRange))
                ) {
                    return@synchronized cached.hints
                        .filter { lspPositionInRange(it.position, requestRange) }
                        .map { it.toLsp() }
                }
            }
            val computed = withModelRead {
                LspInlayHintProvider.collectComputedParameterInlayHints(
                    context = context,
                    requestRange = requestRange,
                    signatureHelp = { path, pos -> withQueryFacade { it.signatureHelp(path, pos) } }
                )
            }
            inlayHintsCache[context.path] = CachedInlayHints(
                source = context.source,
                semanticFile = context.semanticFile,
                requestRange = requestRange,
                hints = computed
            )
            computed.map { it.toLsp() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun formatting(params: DocumentFormattingParams): List<TextEdit> = synchronized(stateLock) {
        try {
            val document = params.textDocument ?: return@synchronized emptyList()
            if (document.uri.isNullOrBlank()) return@synchronized emptyList()
            val path = pathOf(document)
            val source = sourceFor(path)
            val analyzed = snapshot.files[path]?.semanticFile?.takeIf { it.source == source }
            withModelRead {
                LspFormattingProvider.formatDocument(source, analyzed, params.options, range = null)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun rangeFormatting(params: DocumentRangeFormattingParams): List<TextEdit> = synchronized(stateLock) {
        try {
            val document = params.textDocument ?: return@synchronized emptyList()
            if (document.uri.isNullOrBlank()) return@synchronized emptyList()
            val path = pathOf(document)
            val source = sourceFor(path)
            val analyzed = snapshot.files[path]?.semanticFile?.takeIf { it.source == source }
            withModelRead {
                LspFormattingProvider.formatDocument(source, analyzed, params.options, range = params.range)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun prepareCallHierarchy(params: CallHierarchyPrepareParams): List<CallHierarchyItem> =
        synchronized(stateLock) {
            try {
                val document = params.textDocument ?: return@synchronized emptyList()
                val position = params.position ?: return@synchronized emptyList()
                if (position.line < 0 || position.character < 0) return@synchronized emptyList()
                val context = documentContextFor(document, requireSource = true) ?: return@synchronized emptyList()
                val uri = document.uri ?: uriFor(context.path)
                listOfNotNull(
                    withModelRead {
                        LspCallHierarchyProvider.resolveCallHierarchyItem(
                            context = context,
                            uri = uri,
                            lspPosition = position,
                            positionIndex = ::positionIndexFor,
                            gotoDefinitions = ::callHierarchyDefinitions
                        )
                    }
                )
            } catch (_: Exception) {
                emptyList()
            }
        }

    fun callHierarchyIncomingCalls(
        params: CallHierarchyIncomingCallsParams
    ): List<CallHierarchyIncomingCall> = synchronized(stateLock) {
        try {
            val item = params.item ?: return@synchronized emptyList()
            val uri = item.uri ?: return@synchronized emptyList()
            val context = documentContextFor(TextDocumentIdentifier(uri), requireSource = true)
                ?: return@synchronized emptyList()
            withModelRead {
                LspCallHierarchyProvider.collectIncomingCalls(
                    item = item,
                    context = context,
                    uri = uri,
                    positionIndex = ::positionIndexFor,
                    gotoDefinitions = ::callHierarchyDefinitions,
                    sameFileReferences = ::sameFileReferences,
                    sameFileHighlights = ::sameFileHighlights
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun callHierarchyOutgoingCalls(
        params: CallHierarchyOutgoingCallsParams
    ): List<CallHierarchyOutgoingCall> = synchronized(stateLock) {
        try {
            val item = params.item ?: return@synchronized emptyList()
            val uri = item.uri ?: return@synchronized emptyList()
            val context = documentContextFor(TextDocumentIdentifier(uri), requireSource = true)
                ?: return@synchronized emptyList()
            withModelRead {
                LspCallHierarchyProvider.collectOutgoingCalls(
                    item = item,
                    context = context,
                    uri = uri,
                    positionIndex = ::positionIndexFor,
                    gotoDefinitions = ::callHierarchyDefinitions
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun callHierarchyDefinitions(path: VirtualPath, position: Position): List<WorkspaceLocation> = try {
        withQueryFacade { facade ->
            val defs = facade.gotoDefinition(path, position)
            if (defs.isNotEmpty()) defs else facade.declaration(path, position)
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun references(params: ReferenceParams): List<Location> = synchronized(stateLock) {
        try {
            val path = pathOf(params.textDocument)
            val position = params.position.toParserPosition()
            val all = withQueryFacade { it.references(path, position) }.map { it.toLspLocation() }
            val includeDeclaration = params.context?.isIncludeDeclaration ?: true
            if (includeDeclaration || all.isEmpty()) all
            else filterOutDeclarationLocations(path, position, all)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun prepareRename(params: PrepareRenameParams): PrepareRenameResult? = synchronized(stateLock) {
        try {
            val document = params.textDocument ?: return@synchronized null
            val path = pathOf(document)
            withModelRead {
                LspRenameHandler.prepareRename(
                    path = path,
                    source = sourceFor(path),
                    semanticFile = snapshot.files[path]?.semanticFile,
                    lspPosition = params.position,
                    sameFileHighlights = ::sameFileHighlights,
                    sameFileReferences = ::sameFileReferences,
                    classifyTarget = { targetPath, pos -> withQueryFacade { it.classifyRenameTarget(targetPath, pos) } }
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun rename(params: RenameParams): WorkspaceEdit = synchronized(stateLock) {
        try {
            val document = params.textDocument ?: return@synchronized WorkspaceEdit(emptyMap())
            val requestPath = pathOf(document)
            withModelRead {
                LspRenameHandler.rename(
                    requestUri = document.uri,
                    requestPath = requestPath,
                    source = sourceFor(requestPath),
                    semanticFile = snapshot.files[requestPath]?.semanticFile,
                    lspPosition = params.position,
                    newNameRaw = params.newName,
                    uriFor = ::uriFor,
                    documentHighlights = { path, pos -> withQueryFacade { it.documentHighlights(path, pos) } },
                    references = { path, pos -> withQueryFacade { it.references(path, pos) } },
                    sameFileHighlights = ::sameFileHighlights,
                    sameFileReferences = ::sameFileReferences,
                    classifyTarget = { targetPath, pos -> withQueryFacade { it.classifyRenameTarget(targetPath, pos) } },
                    isWorkspaceFile = { targetPath -> withQueryFacade { it.isWorkspaceUserPath(targetPath) } },
                    sourceFor = ::sourceFor,
                    semanticFileFor = { targetPath -> snapshot.files[targetPath]?.semanticFile }
                )
            }
        } catch (_: Exception) {
            WorkspaceEdit(emptyMap())
        }
    }

    fun linkedEditingRanges(params: LinkedEditingRangeParams): LinkedEditingRanges? = synchronized(stateLock) {
        try {
            val document = params.textDocument ?: return@synchronized null
            val path = pathOf(document)
            withModelRead {
                LspRenameHandler.linkedEditingRanges(
                    path = path,
                    source = sourceFor(path),
                    semanticFile = snapshot.files[path]?.semanticFile,
                    lspPosition = params.position,
                    sameFileHighlights = ::sameFileHighlights,
                    sameFileReferences = ::sameFileReferences
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun filterOutDeclarationLocations(
        path: VirtualPath,
        position: Position,
        locations: List<Location>
    ): List<Location> {
        fun declarationKeysOf(
            query: LuaWorkspaceQueryFacade.(VirtualPath, Position) -> List<WorkspaceLocation>
        ): Set<Pair<String, org.eclipse.lsp4j.Range>> =
            withQueryFacade { it.query(path, position) }
                .mapTo(mutableSetOf()) { uriFor(it.path) to it.range.toLspRange() }
        val declarationKeys = declarationKeysOf(LuaWorkspaceQueryFacade::declaration).ifEmpty {
            declarationKeysOf(LuaWorkspaceQueryFacade::gotoDefinition)
        }
        if (declarationKeys.isEmpty()) {
            return locations
        }
        return locations.filterNot { location ->
            location.uri to location.range in declarationKeys
        }
    }

    fun documentSymbols(path: String): List<SymbolInformation> = synchronized(stateLock) {
        val virtualPath = pathFromClientPath(path)
        val uri = uriFor(virtualPath)
        hierarchicalDocumentSymbols(virtualPath)
            .flatMap { flattenDocumentSymbol(it, uri = uri, containerName = null) }
    }

    fun hierarchicalDocumentSymbols(path: String): List<DocumentSymbol> = synchronized(stateLock) {
        hierarchicalDocumentSymbols(pathFromClientPath(path))
    }

    fun supportsHierarchicalDocumentSymbols(): Boolean = synchronized(stateLock) { hierarchicalDocumentSymbolSupport }

    fun supportsModernWorkspaceSymbols(): Boolean = synchronized(stateLock) { modernWorkspaceSymbolSupport }

    fun supportsDefinitionLink(): Boolean = synchronized(stateLock) { definitionLinkSupport }

    fun workspaceSymbols(query: String): List<SymbolInformation> = synchronized(stateLock) {
        withQueryFacade { it.workspaceSymbolEntries(query) }.map { toSymbolInformation(it) }
    }

    fun modernWorkspaceSymbols(query: String): List<WorkspaceSymbol> = synchronized(stateLock) {
        withQueryFacade { it.workspaceSymbolEntries(query) }.map { toWorkspaceSymbol(it) }
    }

    fun diagnostics(path: String): PublishDiagnosticsParams = synchronized(stateLock) {
        publishDiagnostics(pathFromClientPath(path))
    }

    fun diagnosticsForUri(uri: String): PublishDiagnosticsParams = synchronized(stateLock) {
        publishDiagnostics(pathOf(uri), uri)
    }

    private fun publishDiagnostics(
        path: VirtualPath,
        uri: String? = null,
        checkedFile: WorkspaceSnapshot.FileSnapshot? = null
    ): PublishDiagnosticsParams {
        val buffer = sourceFor(path)
        val semanticFile = (checkedFile ?: snapshot.files[path])?.semanticFile
        val bufferAnalyzed = semanticFile != null && buffer != null && semanticFile.source == buffer
        val parse = parseDiagnostics(path)
        val semantic = (semanticFile?.model?.getDiagnostics().orEmpty())
            .takeIf { bufferAnalyzed }
            ?.map { diagnostic ->
                Diagnostic().apply {
                    message = diagnostic.message
                    severity = diagnostic.severity.toLspSeverity()
                    code = diagnostic.code?.let { Either.forLeft<String, Int>(it) }
                    range = diagnostic.range
                        ?.takeIf { range -> range.start != range.end }
                        ?.toLspRange()
                        ?: fallbackDiagnosticRange(buffer)
                    if (diagnostic.tags.isNotEmpty()) {
                        tags = diagnostic.tags.mapNotNull { tag -> tag.toLspDiagnosticTag() }
                    }
                }
            }
            .orEmpty()
        val distinct = (parse + semantic).distinctBy { diagnostic ->
            listOf(diagnostic.range, diagnostic.severity, diagnostic.message)
        }
        val truncatedCount = distinct.size - PUBLISH_DIAGNOSTICS_CAP
        val diagnostics = if (truncatedCount > 0) {
            distinct.take(PUBLISH_DIAGNOSTICS_CAP) +
                Diagnostic().apply {
                    range = fallbackDiagnosticRange(buffer)
                    severity = org.eclipse.lsp4j.DiagnosticSeverity.Hint
                    code = Either.forLeft<String, Int>("diagnostics.truncated")
                    message = "$truncatedCount more diagnostics truncated"
                }
        } else {
            distinct
        }
        return PublishDiagnosticsParams(uri ?: uriFor(path), diagnostics)
    }

    private fun fallbackDiagnosticRange(source: String?): org.eclipse.lsp4j.Range =
        source.orEmpty().lineSequence()
            .mapIndexedNotNull { lineIndex, lineText ->
                lineText.indexOfFirst { char -> !char.isWhitespace() }.takeIf { it >= 0 }?.let { column ->
                    org.eclipse.lsp4j.Range(
                        org.eclipse.lsp4j.Position(lineIndex, column),
                        org.eclipse.lsp4j.Position(lineIndex, column + 1)
                    )
                }
            }
            .firstOrNull()
            ?: org.eclipse.lsp4j.Range(org.eclipse.lsp4j.Position(0, 0), org.eclipse.lsp4j.Position(0, 1))

    private fun parseDiagnostics(path: VirtualPath): List<Diagnostic> {
        val source = sourceFor(path) ?: return emptyList()
        val semanticFile = snapshot.files[path]?.semanticFile
        if (semanticFile != null && semanticFile.source == source) {
            return semanticFile.recoveryDiagnostics.map { parseDiagnostic(it.message, it.range) }
        }
        val result = try {
            LuaParser().parseWithDiagnostics(source)
        } catch (error: IllegalStateException) {
            return listOf(parseDiagnostic(error.message, Range(Position(1, 1), Position(1, 2))))
        }
        return result.recoveryDiagnostics.map { parseDiagnostic(it.message, it.range) }
    }

    private fun parseDiagnostic(message: String?, range: Range): Diagnostic = Diagnostic().apply {
        this.message = message?.takeIf { it.isNotBlank() } ?: "Lua parse error"
        severity = org.eclipse.lsp4j.DiagnosticSeverity.Error
        code = Either.forLeft<String, Int>("lua-parse")
        this.range = range.toLspRange()
    }

    private fun currentWorkspaceFiles(): Map<VirtualPath, String> = indexedWorkspaceFiles + openDocuments

    private fun applyWorkspaceResult(result: WorkspaceUpdateResult, files: Map<VirtualPath, String>) {
        snapshot = result.snapshot
        queries = LuaWorkspaceQueryFacade(snapshot)
        signalQueryPublication()
        lastSyncedFiles = files.toMap()
        snapshotReady = true
    }

    private fun rebuildFull(): Set<VirtualPath> = synchronized(stateLock) {
        rebuildFullLocked(currentWorkspaceFiles())
    }

    private val liveBufferAnalysisLock = Any()

    private fun analyzeLiveBuffers(files: Map<VirtualPath, String>): WorkspaceUpdateResult =
        synchronized(liveBufferAnalysisLock) {
            val started = if (DEBUG_LSP_DEVICE) System.currentTimeMillis() else 0L
            lspDeviceLog { "LSP-DEVICE: live analysis start files=${files.size}" }
            val previous = liveBufferSnapshot
            activeThreadLiveCheckpoint.set {
                synchronized(stateLock) {
                    if (closed) throw java.util.concurrent.CancellationException("Language server closed")
                    if (snapshotReady || openDocuments != files) throw ObsoleteLiveAnalysis()
                }
            }
            val reporter = ProgressReporter { progress ->
                onLiveAnalysisProgress?.invoke(progress)
                checkLiveAnalysisCurrent()
            }
            val result = try {
                if (previous == null) {
                    liveBufferEngine.build(
                        LuaWorkspaceInput(
                            files = files,
                            metadata = synchronized(stateLock) { effectiveWorkspaceMetadata().toMap() }
                        ),
                        reporter = reporter
                    )
                } else {
                    liveBufferEngine.update(
                        previous,
                        WorkspaceDelta(
                            upserts = files.filter { (path, text) -> previous.files[path]?.semanticFile?.source != text },
                            removals = previous.files.keys - files.keys
                        ),
                        reporter = reporter
                    )
                }
            } finally {
                activeThreadLiveCheckpoint.remove()
            }
            liveBufferSnapshot = result.snapshot
            lspDeviceLog { "LSP-DEVICE: live analysis done ${System.currentTimeMillis() - started}ms files=${files.size}" }
            result
        }

    private fun sourceFor(path: VirtualPath): String? =
        openDocuments[path] ?: indexedWorkspaceFiles[path]

    private fun workspaceDelta(
        previous: Map<VirtualPath, String>,
        files: Map<VirtualPath, String>
    ): WorkspaceDelta = WorkspaceDelta(
        upserts = files.filter { (path, source) -> previous[path] != source },
        removals = previous.keys - files.keys
    )

    private fun refreshIncremental(): Set<VirtualPath> {
        val files = currentWorkspaceFiles()
        if (!snapshotReady) {
            if (!deferDocumentAnalysis) return rebuildFullLocked(files)
            val result = analyzeLiveBuffers(openDocuments.toMap())
            snapshot = result.snapshot
            queries = LuaWorkspaceQueryFacade(snapshot)
            return result.affectedDocuments
        }

        val delta = workspaceDelta(lastSyncedFiles, files)
        if (delta.upserts.isEmpty() && delta.removals.isEmpty()) {
            return emptySet()
        }

        val result = synchronized(engineLock) {
            engine.update(previous = snapshot, delta = delta)
        }
        incrementalUpdateCount += 1
        applyWorkspaceResult(result, files)
        return result.affectedDocuments
    }

    private fun configuredWorkspaceFolders(params: InitializeParams): List<WorkspaceFolder> {
        params.workspaceFolders.orEmpty().toList().takeIf { it.isNotEmpty() }?.let { return it }
        val rootUri = legacyRootUri(params)?.takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(WorkspaceFolder(rootUri, workspaceFolderName(rootUri)))
    }

    @Suppress("DEPRECATION")
    private fun legacyRootUri(params: InitializeParams): String? = params.rootUri

    private inline fun eachIndexedWorkspaceFolderRoot(action: (WorkspaceFolder, Path) -> Unit) =
        workspaceFolders.forEach { folder ->
            workspaceFolderRoot(folder)?.takeIf(Files::isDirectory)?.let { action(folder, it) }
        }

    private fun refreshWorkspaceFolderIndex() {
        indexedWorkspaceFiles.clear()
        indexedWorkspaceUris.clear()
        eachIndexedWorkspaceFolderRoot { _, root -> indexWorkspaceFolder(root) }
    }

    private fun refreshWorkspaceFolderUriPrefixes() {
        val updated = linkedMapOf<String, String>()
        eachIndexedWorkspaceFolderRoot { folder, _ ->
            val uri = folder.uri ?: return@eachIndexedWorkspaceFolderRoot
            normalizeLspFileUriPath(uri)?.normalizeWorkspacePathPrefix()
                ?.takeIf { it.isNotBlank() }
                ?.let { updated[it] = "" }
        }
        workspaceFolderUriPrefixes = updated.toMap()
    }

    private fun indexWorkspaceFolder(root: Path) {
        val stream = try {
            Files.walk(root)
        } catch (_: IOException) {
            return
        } catch (_: SecurityException) {
            return
        }

        try {
            stream.filter { path -> isLuaWorkspaceFile(path) }.forEach { path ->
                val source = readWorkspaceSource(path) ?: return@forEach
                val virtualPath = virtualPathForWorkspaceFile(root, path) ?: return@forEach
                indexedWorkspaceFiles[virtualPath] = source
                indexedWorkspaceUris[virtualPath] = path.toUri().toString()
            }
        } catch (_: UncheckedIOException) {
        } catch (_: SecurityException) {
        } finally {
            stream.close()
        }
    }

    private fun workspaceFolderRoot(folder: WorkspaceFolder): Path? =
        folder.uri?.let(::pathFromFileUri)

    private fun workspaceFolderName(uri: String): String =
        normalizeLspFileUriPath(uri)
            ?.normalizeWorkspacePathPrefix()
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: "workspace"

    private fun hasLuaOrAlyExtension(name: String): Boolean =
        name.lowercase().let { it.endsWith(".lua") || it.endsWith(".aly") }

    private fun hasJvmLibraryExtension(name: String): Boolean =
        name.lowercase().let { it.endsWith(".dex") || it.endsWith(".apk") || it.endsWith(".jar") }

    private fun isLuaWorkspaceFile(path: Path): Boolean =
        Files.isRegularFile(path) && hasLuaOrAlyExtension(path.fileName?.toString().orEmpty())

    private fun isLuaOrAlyUri(uri: String): Boolean =
        hasLuaOrAlyExtension(normalizeLspFileUriPath(uri) ?: uri)

    private fun isJvmLibraryUri(uri: String): Boolean =
        hasJvmLibraryExtension(normalizeLspFileUriPath(uri) ?: uri)

    private fun virtualPathForWatchedUri(uri: String): VirtualPath {
        val absolute = pathFromFileUri(uri)
        if (absolute != null) {
            for (folder in workspaceFolders) {
                val absoluteRoot = workspaceFolderRoot(folder)?.toAbsolutePath()?.normalize() ?: continue
                if (!absolute.startsWith(absoluteRoot)) continue
                virtualPathForWorkspaceFile(absoluteRoot, absolute)?.let { return it }
            }
        }
        return pathOf(uri)
    }

    private fun virtualPathForWorkspaceFile(root: Path, path: Path): VirtualPath? {
        val absoluteRoot = root.toAbsolutePath().normalize()
        val absolutePath = path.toAbsolutePath().normalize()
        val relativePath = try {
            absoluteRoot.relativize(absolutePath)
        } catch (_: IllegalArgumentException) {
            absolutePath
        }
        return relativePath.toString().toVirtualPathOrNull()
    }

    private fun readWorkspaceSource(path: Path): String? {
        return try {
            Files.newInputStream(path).use { input -> input.readBytes().toString(StandardCharsets.UTF_8) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun serverCapabilities(): ServerCapabilities {
        return ServerCapabilities().apply {
            textDocumentSync = Either.forLeft(TextDocumentSyncKind.Incremental)
            hoverProvider = Either.forRight(HoverOptions())
            declarationProvider = Either.forLeft(true)
            definitionProvider = Either.forRight(DefinitionOptions())
            typeDefinitionProvider = Either.forLeft(true)
            referencesProvider = Either.forRight(ReferenceOptions())
            documentHighlightProvider = Either.forLeft(true)
            completionProvider = CompletionOptions().apply {
                triggerCharacters = listOf(".", ":")
                resolveProvider = true
            }
            signatureHelpProvider = SignatureHelpOptions(listOf("(", ","), listOf(")"))
            documentSymbolProvider = Either.forRight(DocumentSymbolOptions())
            workspaceSymbolProvider = Either.forRight(WorkspaceSymbolOptions())
            foldingRangeProvider = Either.forLeft(true)
            selectionRangeProvider = Either.forLeft(true)
            semanticTokensProvider = SemanticTokensWithRegistrationOptions(
                SEMANTIC_TOKENS_LEGEND,
                SemanticTokensServerFull(/* delta = */ true)
            )
            inlayHintProvider = Either.forLeft(true)
            documentFormattingProvider = Either.forLeft(true)
            documentRangeFormattingProvider = Either.forLeft(true)
            callHierarchyProvider = Either.forLeft(true)
            renameProvider = Either.forRight(RenameOptions(true))
            codeActionProvider = Either.forRight(CodeActionOptions(listOf(CodeActionKind.QuickFix)))
            linkedEditingRangeProvider = Either.forLeft(true)
            workspace = WorkspaceServerCapabilities(
                WorkspaceFoldersOptions().apply {
                    supported = true
                    setChangeNotifications(true)
                }
            )
        }
    }

    private fun hierarchicalDocumentSymbols(path: VirtualPath): List<DocumentSymbol> =
        withQueryFacade { it.documentSymbols(path) }.map(::toDocumentSymbol)

    @Suppress("DEPRECATION")
    private fun createLegacySymbolInformation(
        name: String,
        kind: SymbolKind,
        location: Location,
        containerName: String?
    ): SymbolInformation = SymbolInformation(name, kind, location, containerName)

    private fun flattenDocumentSymbol(
        symbol: DocumentSymbol,
        uri: String,
        containerName: String?
    ): List<SymbolInformation> =
        listOf(createLegacySymbolInformation(symbol.name, symbol.kind, Location(uri, symbol.selectionRange ?: symbol.range), containerName)) +
            symbol.children.orEmpty().flatMap { flattenDocumentSymbol(it, uri, symbol.name) }

    private fun toDocumentSymbol(symbol: WorkspaceDocumentSymbol): DocumentSymbol {
        val rawRange = sanitizeLspRange(symbol.range.toLspRange())
        val rawSelection = sanitizeLspRange(symbol.selectionRange.toLspRange())
        val selection = if (containsRangeLsp(rawRange, rawSelection)) rawSelection else rawRange
        return DocumentSymbol(
            symbol.name,
            symbol.kind.toLspSymbolKind(),
            rawRange,
            selection,
            symbol.detail,
            symbol.children.map(::toDocumentSymbol)
        )
    }

    private fun sanitizeLspRange(range: org.eclipse.lsp4j.Range): org.eclipse.lsp4j.Range {
        val startLine = range.start.line.coerceAtLeast(0)
        val startChar = range.start.character.coerceAtLeast(0)
        val endLine = range.end.line.coerceAtLeast(startLine)
        var endChar = range.end.character.coerceAtLeast(0)
        if (endLine == startLine && endChar < startChar) {
            endChar = startChar
        }
        return org.eclipse.lsp4j.Range(
            org.eclipse.lsp4j.Position(startLine, startChar),
            org.eclipse.lsp4j.Position(endLine, endChar)
        )
    }

    private fun WorkspaceSymbolEntry.toEntryLocation(): Location =
        Location(uriFor(path), range.toLspRange())

    private fun toSymbolInformation(entry: WorkspaceSymbolEntry): SymbolInformation =
        createLegacySymbolInformation(entry.name, entry.kind.toLspSymbolKind(), entry.toEntryLocation(), entry.containerName)

    private fun toWorkspaceSymbol(entry: WorkspaceSymbolEntry): WorkspaceSymbol =
        WorkspaceSymbol(entry.name, entry.kind.toLspSymbolKind(), Either.forLeft(entry.toEntryLocation()), entry.containerName)

    private fun pathOf(document: TextDocumentIdentifier): VirtualPath = pathOf(document.uri)

    private fun pathOf(uri: String): VirtualPath = lspVirtualPathFromUri(
        uri,
        workspaceFolderUriPrefixes,
        collapseSyntheticWorkspaceRoot = shouldCollapseSyntheticWorkspaceRoot()
    )

    private fun pathFromClientPath(pathOrUri: String): VirtualPath {
        val normalizedPath = pathOrUri.normalizeWorkspacePathPrefix()
        val workspacePath = normalizedPath.workspaceRelativePath(workspaceFolderUriPrefixes)
        if (workspacePath != normalizedPath) {
            return workspacePath.toVirtualPathOrNull() ?: pathOf(pathOrUri)
        }
        if (pathOrUri.looksLikeUri()) {
            return pathOf(pathOrUri)
        }
        val clientPath = normalizedPath.syntheticWorkspaceRelativePath(shouldCollapseSyntheticWorkspaceRoot())
        return clientPath.toVirtualPathOrNull() ?: pathOf(pathOrUri)
    }

    private fun uriFor(path: VirtualPath): String = documentUris[path] ?: indexedWorkspaceUris[path] ?: lspFileUri(path)

    private fun WorkspaceLocation.toLspLocation(): Location {
        return Location(uriFor(path), range.toLspRange())
    }

    private fun sameFileQuery(
        path: VirtualPath,
        position: Position,
        query: LuaWorkspaceQueryFacade.(VirtualPath, Position) -> List<WorkspaceLocation>
    ): List<WorkspaceLocation> = try {
        withQueryFacade { it.query(path, position) }
    } catch (_: Exception) {
        emptyList()
    }.filter { it.path == path }

    private fun sameFileHighlights(path: VirtualPath, position: Position): List<WorkspaceLocation> =
        sameFileQuery(path, position) { file, at -> documentHighlights(file, at) }

    private fun sameFileReferences(path: VirtualPath, position: Position): List<WorkspaceLocation> =
        sameFileQuery(path, position) { file, at -> references(file, at) }

    private fun shouldCollapseSyntheticWorkspaceRoot(): Boolean = workspaceFolders.isEmpty()

    private fun documentHighlightKindFor(
        semanticFile: WorkspaceSemanticFile?,
        requestPath: VirtualPath,
        location: WorkspaceLocation
    ): DocumentHighlightKind {
        val identifier = semanticFile
            ?.takeIf { location.path == requestPath }
            ?.let { identifierAtHighlight(it, location.range) }
            ?: return DocumentHighlightKind.Read
        return if (isDocumentHighlightWriteSite(identifier)) DocumentHighlightKind.Write else DocumentHighlightKind.Read
    }

    private fun isDocumentHighlightWriteSite(identifier: Identifier): Boolean {
        if (isLocalBindingSite(identifier)) {
            return true
        }
        val parent = identifier.parentOrNull() ?: return false
        return when (parent) {
            is AssignmentStatement -> parent.init.any { lhs ->
                lhs === identifier || assignmentLhsContainsIdentifier(lhs, identifier)
            }
            is FunctionDeclaration -> functionDeclarationNameIs(parent.identifier, identifier)
            is MemberExpression -> parent.identifier === identifier && isAssignmentLhsExpression(parent)
            else -> false
        }
    }

    private fun assignmentLhsContainsIdentifier(lhs: ExpressionNode, identifier: Identifier): Boolean =
        functionDeclarationNameIs(lhs, identifier) ||
            lhs is MemberExpression && assignmentLhsContainsIdentifier(lhs.base, identifier)

    private fun isAssignmentLhsExpression(expression: ExpressionNode): Boolean {
        var current: BaseASTNode? = expression
        while (current != null) {
            val parent = current.parentOrNull() ?: return false
            if (parent is AssignmentStatement) {
                return parent.init.any { it === current }
            }
            if (parent is MemberExpression && parent.base === current) {
                current = parent
                continue
            }
            return false
        }
        return false
    }

    private fun parseChunkForFolding(source: String): ChunkNode? {
        return try {
            LuaParser().parseWorkspaceSnippet(source)
        } catch (_: Exception) {
            null
        }
    }

    private fun collectFoldingRanges(chunk: ChunkNode, source: String, lineCount: Int?): List<FoldingRange> {
        val seen = linkedSetOf<Pair<Int, Int>>()
        val ranges = mutableListOf<FoldingRange>()
        fun record(range: Range, kind: String? = null) {
            maybeAddFold(range, ranges, seen, lineCount, kind)
        }
        val visitor = object : UnitVisitor() {
            override fun visitFunctionDeclaration(node: FunctionDeclaration, value: Unit) {
                record(node.range); super.visitFunctionDeclaration(node, value)
            }

            override fun visitLambdaDeclaration(node: LambdaDeclaration, value: Unit) {
                record(node.range); super.visitLambdaDeclaration(node, value)
            }

            override fun visitTableConstructorExpression(node: TableConstructorExpression, value: Unit) {
                record(node.range); super.visitTableConstructorExpression(node, value)
            }

            override fun visitArrayConstructorExpression(node: ArrayConstructorExpression, value: Unit) {
                record(node.range); super.visitArrayConstructorExpression(node, value)
            }

            override fun visitSwitchStatement(node: SwitchStatement, value: Unit) {
                record(node.range); super.visitSwitchStatement(node, value)
            }

            override fun visitIfStatement(node: IfStatement, value: Unit) {
                record(node.range); super.visitIfStatement(node, value)
            }

            override fun visitForNumericStatement(node: ForNumericStatement, value: Unit) {
                record(node.range); super.visitForNumericStatement(node, value)
            }

            override fun visitForGenericStatement(node: ForGenericStatement, value: Unit) {
                record(node.range); super.visitForGenericStatement(node, value)
            }

            override fun visitWhileStatement(node: WhileStatement, value: Unit) {
                record(node.range); super.visitWhileStatement(node, value)
            }

            override fun visitRepeatStatement(node: RepeatStatement, value: Unit) {
                record(node.range); super.visitRepeatStatement(node, value)
            }

            override fun visitDoStatement(node: DoStatement, value: Unit) {
                record(node.range); super.visitDoStatement(node, value)
            }

            override fun visitCommentStatement(commentStatement: CommentStatement, value: Unit) {
                record(commentStatement.range, FoldingRangeKind.Comment)
                super.visitCommentStatement(commentStatement, value)
            }
        }
        visitor.visitChunkNode(chunk, Unit)
        collectCommentFoldingRanges(source, ranges, seen, lineCount)
        return ranges.sortedWith(compareBy<FoldingRange>({ it.startLine }, { it.endLine }))
    }

    private fun collectCommentFoldingRanges(
        source: String,
        out: MutableList<FoldingRange>,
        seen: MutableSet<Pair<Int, Int>>,
        lineCount: Int?
    ) {
        if (source.isEmpty()) return
        val lexer = io.github.dingyi222666.luaparser.lexer.LuaLexer(source)
        var runStart = -1
        var runEnd = -1
        fun flushCommentRun() {
            if (runStart >= 0 && runEnd > runStart) {
                val maxLine = if (lineCount != null) lineCount - 1 else runEnd
                val clampedEnd = runEnd.coerceAtMost(maxLine)
                if (clampedEnd > runStart && seen.add(runStart to clampedEnd)) {
                    out += FoldingRange(runStart, clampedEnd).apply { kind = FoldingRangeKind.Comment }
                }
            }
            runStart = -1
            runEnd = -1
        }
        try {
            while (true) {
                val type = lexer.nextToken()
                if (type == io.github.dingyi222666.luaparser.lexer.LuaTokenTypes.EOF) break
                if (type == io.github.dingyi222666.luaparser.lexer.LuaTokenTypes.WHITE_SPACE ||
                    type == io.github.dingyi222666.luaparser.lexer.LuaTokenTypes.NEW_LINE
                ) {
                    continue
                }
                when (type) {
                    io.github.dingyi222666.luaparser.lexer.LuaTokenTypes.BLOCK_COMMENT -> {
                        flushCommentRun()
                        val startLine = (lexer.tokenLine - 1).coerceAtLeast(0)
                        val newlines = lexer.tokenText.count { it == '\n' }
                        if (newlines > 0) {
                            val endLine = (startLine + newlines).let {
                                if (lineCount != null) it.coerceAtMost(lineCount - 1) else it
                            }
                            if (endLine > startLine && seen.add(startLine to endLine)) {
                                out += FoldingRange(startLine, endLine).apply { kind = FoldingRangeKind.Comment }
                            }
                        }
                    }
                    io.github.dingyi222666.luaparser.lexer.LuaTokenTypes.SHORT_COMMENT,
                    io.github.dingyi222666.luaparser.lexer.LuaTokenTypes.DOC_COMMENT -> {
                        val line0 = (lexer.tokenLine - 1).coerceAtLeast(0)
                        if (runStart < 0) {
                            runStart = line0
                            runEnd = line0
                        } else if (line0 == runEnd + 1) {
                            runEnd = line0
                        } else if (line0 > runEnd + 1) {
                            flushCommentRun()
                            runStart = line0
                            runEnd = line0
                        }
                    }
                    else -> flushCommentRun()
                }
            }
            flushCommentRun()
        } catch (_: Exception) {
            flushCommentRun()
        }
    }

    private fun maybeAddFold(
        range: Range,
        out: MutableList<FoldingRange>,
        seen: MutableSet<Pair<Int, Int>>,
        lineCount: Int?,
        kind: String? = null
    ) {
        if (!isOrderedAstRange(range)) return
        val startLine = (range.start.line - 1).coerceAtLeast(0)
        var endLine = (range.end.line - 1).coerceAtLeast(0)
        if (lineCount != null) {
            if (startLine >= lineCount) return
            endLine = endLine.coerceAtMost(lineCount - 1)
        }
        if (endLine <= startLine) return
        if (!seen.add(startLine to endLine)) return
        out += FoldingRange(startLine, endLine).apply {
            if (kind != null) this.kind = kind
        }
    }

    private fun selectionRangeAt(index: NodePositionIndex, position: Position): SelectionRange? {
        val leaf = index.findInnermost(position) ?: return null
        val chainRanges = mutableListOf<Range>()
        var current: BaseASTNode? = leaf
        var depth = 0
        while (current != null && depth < 256) {
            val range = current.range
            val previous = chainRanges.lastOrNull()
            if (isOrderedAstRange(range) && (previous == null ||
                    (previous != range && rangeContainsHighlight(range, previous.start) &&
                        rangeContainsHighlight(range, previous.end)))
            ) {
                chainRanges += range
            }
            current = current.parentOrNull()
            depth += 1
        }
        return chainRanges.foldRight(null as SelectionRange?) { range, parent ->
            SelectionRange(range.toLspRange(), parent)
        }
    }

    private fun documentContextFor(
        document: TextDocumentIdentifier,
        requireSource: Boolean
    ): LspDocumentContext? {
        val path = pathOf(document)
        val source = sourceFor(path)
        if (source == null || (requireSource && source.isEmpty())) {
            return null
        }
        val semanticFile = snapshot.files[path]?.semanticFile
        val chunk = semanticFile?.chunk ?: source.takeIf { it.isNotEmpty() }?.let { parseChunkForFolding(it) }
        if (chunk == null) {
            return null
        }
        return LspDocumentContext(path, source, semanticFile, chunk)
    }

    private fun buildHoverContent(
        name: String?,
        detail: String?,
        typeDisplayName: String?,
        documentation: io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceHoverDocumentation? = null
    ): String? {
        val parts = buildList {
            name?.let { add("**$it**") }
            detail?.takeIf { it.isNotBlank() && it != typeDisplayName }?.let(::add)
            typeDisplayName?.takeIf { it.isNotBlank() }?.let {
                add(
                    if ('\n' in it) "Type:\n```lua\n$it\n```"
                    else "Type: `$it`"
                )
            }
            if (documentation?.deprecated == true) {
                val reason = documentation.deprecatedMessage
                add(if (!reason.isNullOrBlank()) "*Deprecated*: $reason" else "*Deprecated*")
            }
            documentation?.description?.takeIf { it.isNotBlank() }?.let(::add)
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    private fun preferredLspHoverTypeDisplay(
        primary: String?,
        secondary: String?,
        tertiary: String?
    ): String? {
        val present = sequenceOf(primary, secondary, tertiary)
            .filterNotNull().filter { it.isNotBlank() }.toList()
        fun isQuotedLiteral(value: String) =
            value.length >= 2 && value.startsWith('"') && value.endsWith('"')
        val strong = present.filter { it != "unknown" && it != "any" }
        strong.firstOrNull { it.startsWith("module ") }?.let { return it }
        strong.firstOrNull { it.contains("fun(") || it.contains("fun<") }?.let { return it }
        strong.firstOrNull { it.startsWith("Array<") }?.let { return it }
        strong.firstOrNull { !isQuotedLiteral(it) }?.let { return it }
        return strong.firstOrNull() ?: present.firstOrNull()
    }
}

// Preserved as a file-private top-level helper so Kotlin compiles the synthetic
// LuaLanguageServiceKt.access$toLspSeverity bridge exercised by LspDiagnosticSeverityMappingTddTest.
private fun DiagnosticSeverity.toLspSeverity(): org.eclipse.lsp4j.DiagnosticSeverity =
    toLspDiagnosticSeverity()
