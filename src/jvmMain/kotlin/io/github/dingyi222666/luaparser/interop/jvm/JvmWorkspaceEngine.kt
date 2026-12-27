package io.github.dingyi222666.luaparser.interop.jvm

import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.semantic.SemanticWorkspaceContext
import io.github.dingyi222666.luaparser.semantic.UnresolvedLuaJavaTarget
import io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol
import io.github.dingyi222666.luaparser.semantic.workspace.DocumentFacts
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceEngine
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceModuleResolver
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
import java.io.File
import java.util.Optional
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * JVM workspace engine for Android-Lua / LuaJava reflective modules.
 * Host android.jar discovery uses ANDROID_HOME/SDK_ROOT and well-known SDK roots; never G:/.
 */
open class JvmWorkspaceEngine(
    private val workspaceParserFactory: (LuaVersion) -> LuaParser = { version -> LuaParser(version) },
    private val classModuleProvider: JvmClassModuleProvider = JvmClassModuleProvider(),
    private val configuration: JvmWorkspaceConfiguration = JvmWorkspaceConfiguration(),
    private val analysisCheckpoint: () -> Unit = {},
    private val deferDependencyGlobals: Boolean = false,
    private val workspaceParallelism: Int = 1,
    /**
     * Interactive snapshots do not need a complete package directory. Resolve the
     * class names actually referenced by the current buffers and let the full
     * background index enumerate wildcard packages later.
     */
    private val deferWildcardPackageIndex: Boolean = false
) : LuaWorkspaceEngine(workspaceParserFactory) {
    override fun checkAnalysisCancellation() {
        analysisCheckpoint()
    }

    override fun <T> analysisStage(stage: String, path: VirtualPath?, action: () -> T): T {
        if (System.getProperty("lua.parser.perf") != "true" && System.getenv("LUA_PARSER_PERF") == null) {
            return action()
        }
        val started = System.nanoTime()
        return try { action() } finally {
            System.err.println(
                "ANALYSIS stage=$stage path=${path ?: "workspace"} " +
                    "ms=${(System.nanoTime() - started) / 1_000_000} thread=${Thread.currentThread().name}"
            )
        }
    }

    override fun <T> mapIndependentDocuments(paths: List<VirtualPath>, action: (VirtualPath) -> T): List<T> {
        val workers = workspaceParallelism.coerceIn(1, 8).coerceAtMost(paths.size)
        if (workers < 2) return super.mapIndependentDocuments(paths, action)
        val results = arrayOfNulls<Any>(paths.size)
        val nextIndex = AtomicInteger(0)
        val failure = AtomicReference<Throwable?>(null)
        val futures = List(workers) {
            sharedFrontendExecutor.submit {
                try {
                    while (failure.get() == null) {
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= paths.size) break
                        try {
                            analysisCheckpoint()
                            results[idx] = action(paths[idx])
                            analysisCheckpoint()
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                            break
                        }
                    }
                } finally {
                    Thread.interrupted()
                }
            }
        }
        try {
            for (future in futures) {
                try {
                    future.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    failure.compareAndSet(null, e.cause ?: e)
                }
            }
            failure.get()?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return List(paths.size) { idx -> results[idx] as T }
        } finally {
            futures.forEach { it.cancel(true) }
        }
    }

    private val resolverCacheLock = Any()
    private var cachedResolverSnapshot: WorkspaceSnapshot? = null
    private var cachedResolver: WorkspaceModuleResolver? = null
    private val cachedResolverPaths = mutableSetOf<VirtualPath>()

    internal override fun createWorkspaceResolver(snapshot: WorkspaceSnapshot) =
        WorkspaceModuleResolver(snapshot, deferDependencyGlobals) { candidate ->
            cachedChunkFor(snapshot.files, candidate)
        }

    internal override fun clearTransientAnalysisResolverCache() {
        super.clearTransientAnalysisResolverCache()
        synchronized(resolverCacheLock) {
            cachedResolverSnapshot = null
            cachedResolver = null
            cachedResolverPaths.clear()
        }
    }

    private fun workspaceResolverFor(
        snapshot: WorkspaceSnapshot,
        path: VirtualPath
    ): WorkspaceModuleResolver {
        synchronized(resolverCacheLock) {
            val cached = cachedResolver
            if (cached != null && cachedResolverSnapshot === snapshot && path !in cachedResolverPaths) {
                cachedResolverPaths += path
                return cached
            }
            val fresh = createWorkspaceResolver(snapshot)
            cachedResolverSnapshot = snapshot
            cachedResolver = fresh
            cachedResolverPaths.clear()
            cachedResolverPaths += path
            return fresh
        }
    }

    private data class ExtraProvidersCacheKey(
        val configuration: JvmWorkspaceConfiguration,
        val wildcardPrefixes: List<String>,
        val sourceImportTargets: Set<String>,
        val jvmClassLoadTargets: Set<String>,
        val files: List<ImportFileIdentity>,
        val dexMountEpoch: Long
    )

    private val cachedExtraProviders =
        AtomicReference<Pair<ExtraProvidersCacheKey, Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>>?>(null)

    override fun extraProviders(input: LuaWorkspaceInput): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        analysisCheckpoint()
        if (deferWildcardPackageIndex) {
            return emptyMap()
        }
        val baseConfiguration = configuration.overlay(JvmWorkspaceConfiguration.fromMetadata(input.metadata)).normalized()
        val documentFacts = input.files.mapValues { (path, source) -> documentFacts(path, source) }

        val allTargets = allImportTargets(baseConfiguration, documentFacts).toCollection(linkedSetOf())
        val trackedFiles = collectTrackedImportFiles(baseConfiguration, allTargets)
        val cacheKey = if (trackedFiles.any { it.isDirectory }) {
            null
        } else {
            val wildcardPrefixes = documentFacts.values.flatMap { facts ->
                facts.sourceImports.mapNotNull { importFact -> wildcardImportPrefix(importFact.target) }
            }.asReversed().distinct()
            val sourceImportTargets = linkedSetOf<String>()
            val jvmClassLoadTargets = linkedSetOf<String>()
            documentFacts.values.forEach { facts ->
                facts.sourceImports.forEach { sourceImportTargets.add(it.target) }
                facts.jvmClassLoads.forEach { jvmClassLoadTargets.add(it.target) }
            }
            ExtraProvidersCacheKey(
                configuration = baseConfiguration,
                wildcardPrefixes = wildcardPrefixes,
                sourceImportTargets = sourceImportTargets,
                jvmClassLoadTargets = jvmClassLoadTargets,
                files = trackedFiles.map { file ->
                    ImportFileIdentity(file.absolutePath, file.exists(), file.length(), file.lastModified())
                },
                dexMountEpoch = DexLibraryMounter.mountEpoch.get()
            )
        }

        if (cacheKey != null) {
            cachedExtraProviders.get()?.let { (prevKey, prevProviders) ->
                if (prevKey == cacheKey) {
                    return prevProviders
                }
            }
        }

        val resolvedConfiguration = configurationWithWildcardImportPrefixes(
            baseConfiguration,
            documentFacts
        )
        val sourceDiscoveredClasses = collectSourceDiscoveredClasses(
            documentFacts,
            resolvedConfiguration
        )
        val packageTargets = collectWildcardImportTargets(baseConfiguration, documentFacts)
            .mapNotNull(::normalizePackageProviderTarget)
            .toCollection(linkedSetOf())
        val packageProviders = classModuleProvider.packageProvidersFor(packageTargets, resolvedConfiguration)
        val packageMemberClassProviders = classModuleProvider.packageMemberClassProvidersFor(packageTargets, resolvedConfiguration)
        val dexLibraryProviders = classModuleProvider.dexLibraryProvidersFor(
            allTargets,
            resolvedConfiguration,
            deferMembers = deferDependencyGlobals
        )
        val providerConfiguration = if (sourceDiscoveredClasses.isEmpty()) resolvedConfiguration
        else resolvedConfiguration.copy(
            classes = (resolvedConfiguration.classes + sourceDiscoveredClasses).toCollection(linkedSetOf())
        )
        val explicitProviders = classModuleProvider.providersFor(providerConfiguration, deferMembers = deferDependencyGlobals)
        val totalSize = packageProviders.size + packageMemberClassProviders.size + dexLibraryProviders.size + explicitProviders.size
        val built = if (totalSize == 0) {
            emptyMap()
        } else {
            LinkedHashMap<VirtualPath, WorkspaceSnapshot.FileSnapshot>(totalSize * 2).apply {
                putAll(packageProviders)
                putAll(packageMemberClassProviders)
                putAll(dexLibraryProviders)
                putAll(explicitProviders)
            }
        }

        if (cacheKey != null) {
            // Re-stamp epoch in case mounting a dex library during build incremented mountEpoch.
            val finalKey = cacheKey.copy(dexMountEpoch = DexLibraryMounter.mountEpoch.get())
            cachedExtraProviders.set(finalKey to built)
        }
        return built
    }

    internal override fun workspaceContext(
        input: LuaWorkspaceInput,
        path: VirtualPath,
        snapshot: WorkspaceSnapshot
    ): SemanticWorkspaceContext {
        val baseConfiguration = configuration.overlay(JvmWorkspaceConfiguration.fromMetadata(input.metadata))
        val currentSource = input.files[path]
            ?: snapshot.files[path]?.semanticFile?.source
        val currentFacts = snapshot.files[path]?.documentFacts
            ?: currentSource?.let { documentFacts(path, it) }
        val configuredImports = if (deferWildcardPackageIndex) emptyMap()
        else analysisStage("configured-imports", path) {
            activateImports(baseConfiguration.normalized().androluaImports, emptySet(), baseConfiguration)
        }
        val resolvedConfiguration = configurationWithWildcardImportPrefixes(
            baseConfiguration, currentFacts?.let { mapOf(path to it) }.orEmpty()
        )
        val mustMountDex = currentFacts?.sourceImports.orEmpty().any { importFact ->
            val target = importFact.target.removePrefix("import ").trim()
            target.endsWith(".dex") || target.endsWith(".apk") || target.contains(':')
        }
        val sourceImports = if (deferWildcardPackageIndex && !mustMountDex) emptyMap()
        else analysisStage("source-imports", path) {
            activateImports(
                currentFacts?.sourceImports.orEmpty().map { it.target },
                currentFacts?.classLikeNames.orEmpty(),
                resolvedConfiguration
            )
        }
        val activeImports = LinkedHashMap(configuredImports).apply { putAll(sourceImports) }
        val workspaceResolver = analysisStage("resolver", path) {
            activeReusableAnalysisResolver() ?: workspaceResolverFor(snapshot, path)
        }
        val resolveTarget: (String) -> WorkspaceImportedSymbol? = { target ->
            memoizedSymbolForTarget(target, resolvedConfiguration, deferMembers = false)
        }
        return SemanticWorkspaceContext(
            currentPath = path,
            workspaceResolver = workspaceResolver,
            overlayGlobals = snapshot.builtinOverlay.globals,
            layoutPropertyExtensions = layoutPropertyExtensionsFor(snapshot.metadata),
            analysisCheckpoint = analysisCheckpoint,
            importedSymbols = activeImports,
            baseResolveImportedSymbol = { name ->
                lazyImportedSymbol(name, currentFacts, baseConfiguration, resolvedConfiguration)
            },
            baseResolveImportTarget = resolveTarget,
            resolveImportedSymbol = { name ->
                activeImports[name] ?: lazyImportedSymbol(
                    name, currentFacts, baseConfiguration, resolvedConfiguration
                )
            },
            resolveImportTarget = resolveTarget,
            unresolvedLuaJavaTargets = collectUnresolvedLuaJavaTargets(
                currentFacts,
                resolvedConfiguration,
                workspaceResolver
            ),
            lazyImportedSymbols = deferWildcardPackageIndex
        )
    }

    private fun lazyImportedSymbol(
        alias: String,
        facts: DocumentFacts?,
        baseConfiguration: JvmWorkspaceConfiguration,
        resolvedConfiguration: JvmWorkspaceConfiguration
    ): WorkspaceImportedSymbol? {
        val isClassLike = alias.firstOrNull()?.isUpperCase() == true
        val targets = facts?.sourceImports.orEmpty().map { it.target } +
            baseConfiguration.normalized().androluaImports
        return targets.firstNotNullOfOrNull { target ->
            val normalized = target.removePrefix("import ").trim()
            val simple = normalized.substringAfterLast('.').removeSuffix("*")
            if (simple == alias || normalized == alias) {
                memoizedSymbolForTarget(target, resolvedConfiguration, deferMembers = false)
                    ?.copy(alias = alias)
            } else if (isClassLike && normalized.endsWith(".*")) {
                val packageName = normalized.removeSuffix(".*").substringAfter(':')
                memoizedClassSymbolForTarget(
                    "$packageName.$alias", resolvedConfiguration,
                    deferMembers = deferDependencyGlobals
                )?.copy(alias = alias)
            } else null
        }
    }

    private fun collectUnresolvedLuaJavaTargets(
        facts: DocumentFacts?,
        configuration: JvmWorkspaceConfiguration,
        workspaceResolver: WorkspaceModuleResolver
    ): List<UnresolvedLuaJavaTarget> {
        if (facts == null) {
            return emptyList()
        }
        return (
            facts.jvmClassLoads
                .asSequence()
                .filter { it.kind in diagnosticLuaJavaClassLoadKinds }
                .filter { fact ->
                    classModuleProvider.importedClassName(fact.target, configuration) == null &&
                        (fact.kind != DocumentFacts.JvmClassLoadKind.IMPORT_CALL ||
                            workspaceResolver.importTargetSymbol(fact.target) == null)
                }
                .map { fact -> UnresolvedLuaJavaTarget(fact.target, luaJavaHelperName(fact.kind), fact.range) } +
                facts.sourceImports
                    .asSequence()
                    .filter { importFact ->
                        val target = importFact.target.removePrefix("import ").trim()
                        target.endsWith(".*") && workspaceResolver.importTargetSymbol(target) == null
                    }
                    .map { importFact ->
                        UnresolvedLuaJavaTarget(importFact.target, "import", importFact.range, fromWildcardImport = true)
                    }
            )
            .distinct()
            .toList()
    }

    private data class ImportFileIdentity(val path: String, val exists: Boolean, val size: Long, val modified: Long)
    private data class ImportActivationKey(
        val configuration: JvmWorkspaceConfiguration,
        val targets: List<String>,
        val classNames: Set<String>,
        val files: List<ImportFileIdentity>
    )

    private val importActivations =
        ConcurrentBoundedCache<ImportActivationKey, Map<String, WorkspaceImportedSymbol>>(32)
    internal var onImportActivation: (() -> Unit)? = null

    private data class TargetMemoKey(
        val target: String,
        val deferMembers: Boolean,
        val configuration: JvmWorkspaceConfiguration,
        val dexMountEpoch: Long,
        val classOnly: Boolean = false
    )

    private val targetMemos =
        ConcurrentBoundedCache<TargetMemoKey, Optional<WorkspaceImportedSymbol>>(512)

    /**
     * Pre-assembles the Java surfaces a workspace's own sources reference, off the interactive path.
     */
    internal fun warmJavaSurfaces(sources: Collection<String>, metadata: Map<String, String>) {
        if (sources.isEmpty()) return
        val configuration = JvmWorkspaceConfiguration.fromMetadata(metadata).normalized()
        val targets = linkedSetOf<String>()
        val classLikes = linkedSetOf<String>()
        sources.forEach { source ->
            IMPORT_WARM_REGEX.findAll(source).forEach { targets.add(it.groupValues[1].trim()) }
            BIND_CLASS_WARM_REGEX.findAll(source).forEach { classLikes.add(it.groupValues[1]) }
        }
        targets.forEach { target ->
            runCatching { classModuleProvider.importedSymbolForTarget(target, configuration) }
        }
        classLikes.forEach { name ->
            if (!name.contains('.')) {
                runCatching { classModuleProvider.implicitClassSymbol(name, configuration) }
            } else {
                runCatching { classModuleProvider.importedSymbolForTarget(name, configuration) }
            }
        }
    }

    internal fun warmImportTargets(targets: Collection<String>, metadata: Map<String, String>) {
        if (targets.isEmpty()) return
        val configuration = JvmWorkspaceConfiguration.fromMetadata(metadata).normalized()
        targets.forEach { target ->
            runCatching { classModuleProvider.importedSymbolForTarget(target, configuration) }
        }
    }

    private fun memoizedSymbolForTarget(
        target: String,
        configuration: JvmWorkspaceConfiguration,
        deferMembers: Boolean
    ): WorkspaceImportedSymbol? {
        val key = TargetMemoKey(
            target = target,
            deferMembers = deferMembers,
            configuration = configuration,
            dexMountEpoch = DexLibraryMounter.mountEpoch.get()
        )
        targetMemos[key]?.let { return it.orElse(null) }
        val resolved = classModuleProvider.importedSymbolForTarget(target, configuration, deferMembers)
        targetMemos[key] = Optional.ofNullable(resolved)
        return resolved
    }

    private fun memoizedClassSymbolForTarget(
        target: String,
        configuration: JvmWorkspaceConfiguration,
        deferMembers: Boolean
    ): WorkspaceImportedSymbol? {
        val key = TargetMemoKey(
            target = target,
            deferMembers = deferMembers,
            configuration = configuration,
            dexMountEpoch = DexLibraryMounter.mountEpoch.get(),
            classOnly = true
        )
        targetMemos[key]?.let { return it.orElse(null) }
        val resolved = classModuleProvider.importedSymbol(target, configuration, deferMembers)
        targetMemos[key] = Optional.ofNullable(resolved)
        return resolved
    }

    private fun collectTrackedImportFiles(
        normalized: JvmWorkspaceConfiguration,
        targets: Collection<String>
    ): List<File> {
        val entries = normalized.reflectionClasspathEntriesFast()
        val seen = LinkedHashSet<String>(entries.size + 4)
        for (entry in entries) seen.add(entry)
        normalized.androidDex?.let(seen::add)
        for (target in targets) {
            val text = target.removePrefix("import ").trim()
            if (':' in text || text.endsWith(".dex") || text.endsWith(".apk")) {
                seen.add(text.substringBefore(':'))
            }
        }
        return seen.map(::File)
    }

    private fun activateImports(
        targets: List<String>,
        classNames: Set<String>,
        configuration: JvmWorkspaceConfiguration
    ): Map<String, WorkspaceImportedSymbol> {
        if (targets.isEmpty() && classNames.isEmpty()) {
            return emptyMap()
        }
        val normalized = configuration.normalized()
        val files = collectTrackedImportFiles(normalized, targets)
        val key = if (files.any { it.isDirectory }) null else ImportActivationKey(
            configuration = normalized,
            targets = targets.toList(),
            classNames = classNames.toSet(),
            files = files.map { file ->
                ImportFileIdentity(file.absolutePath, file.exists(), file.length(), file.lastModified())
            }
        )
        key?.let { importActivations[it]?.let { cached -> return cached } }
        analysisCheckpoint()
        onImportActivation?.invoke()
        val imported = linkedMapOf<String, WorkspaceImportedSymbol>()
        targets.forEach { target ->
            if (deferWildcardPackageIndex && isWildcardOrPackageTarget(target)) return@forEach
            val symbol = memoizedSymbolForTarget(target, normalized, deferDependencyGlobals)
            symbol?.let { imported[it.alias] = it }
            if (!isWildcardOrPackageTarget(target) && symbol == null) {
                val names = classModuleProvider.importedClassNames(target, normalized)
                names.mapNotNull { importedName ->
                    analysisCheckpoint()
                    classModuleProvider.importedSymbol(importedName, normalized, deferMembers = deferDependencyGlobals)
                }.forEach { imported[it.alias] = it }
            }
        }
        classNames.filter(::isClassLikeSimpleName).forEach { name ->
            analysisCheckpoint()
            if (name !in imported) {
                val symbol = classModuleProvider.implicitClassSymbol(name, normalized)
                symbol?.let { imported[it.alias] = it }
            }
        }
        val result = imported.toMap()
        if (key != null) {
            importActivations[key] = result
        }
        return result
    }

    private fun collectSourceDiscoveredClasses(
        documentFacts: Map<VirtualPath, DocumentFacts>,
        configuration: JvmWorkspaceConfiguration
    ): Set<String> {
        val seenTargets = HashSet<String>()
        return buildSet {
            fun addExplicitClassTarget(target: String) {
                if (isWildcardOrPackageTarget(target) || !seenTargets.add(target)) {
                    return
                }
                classModuleProvider.importedClassName(target, configuration)?.let(::add)
            }
            documentFacts.values.forEach { facts ->
                facts.sourceImports.forEach { importFact ->
                    addExplicitClassTarget(importFact.target)
                }
                facts.jvmClassLoads.forEach { fact ->
                    addExplicitClassTarget(fact.target)
                }
            }
        }
    }

    private fun isClassLikeSimpleName(name: String): Boolean {
        val first = name.firstOrNull() ?: return false
        return name !in NON_CLASS_FREE_IDENTIFIERS && first.isUpperCase() && first.isLetter() &&
            name.all { ch -> ch.isLetterOrDigit() || ch == '_' }
    }

    private fun importTargetText(importText: String): String =
        importText.removePrefix("import ").trim().let { it.substringAfter(':', it).trim() }

    private fun isWildcardOrPackageTarget(importText: String): Boolean {
        return importTargetText(importText).endsWith(".*") || packageNameAliasPrefix(importText) != null
    }

    private fun allImportTargets(
        configuration: JvmWorkspaceConfiguration,
        documentFacts: Map<VirtualPath, DocumentFacts>
    ): Sequence<String> = configuration.normalized().androluaImports.asSequence() +
        documentFacts.values.asSequence().flatMap { facts ->
            facts.sourceImports.asSequence().map { importFact -> importFact.target }
        }

    private fun collectWildcardImportTargets(
        configuration: JvmWorkspaceConfiguration,
        documentFacts: Map<VirtualPath, DocumentFacts>
    ): Set<String> = allImportTargets(configuration, documentFacts)
        .filter { importText ->
            wildcardImportPrefix(importText) != null || packageNameAliasPrefix(importText) != null
        }
        .toCollection(linkedSetOf())

    private fun configurationWithWildcardImportPrefixes(
        configuration: JvmWorkspaceConfiguration,
        documentFacts: Map<VirtualPath, DocumentFacts>
    ): JvmWorkspaceConfiguration {
        val normalized = configuration.normalized()
        val documentWildcardPrefixes = documentFacts.values.flatMap { facts ->
            facts.sourceImports.mapNotNull { importFact -> wildcardImportPrefix(importFact.target) }
        }
        val configuredWildcardPrefixes = normalized.androluaImports.mapNotNull(::wildcardImportPrefix)
        if (documentWildcardPrefixes.isEmpty() && configuredWildcardPrefixes.isEmpty()) {
            return normalized
        }
        return normalized.copy(
            importPrefixes = (
                documentWildcardPrefixes.asReversed() +
                    configuredWildcardPrefixes +
                    normalized.importPrefixes
                ).distinct()
        )
    }

    private fun wildcardImportPrefix(importText: String): String? {
        val normalized = importText.removePrefix("import ").trim()
        if (!normalized.endsWith(".*")) return null
        return normalized.substringAfter(':', normalized).removeSuffix(".*").takeIf(String::isNotBlank)
    }

    private fun normalizePackageProviderTarget(importText: String): String? =
        (wildcardImportPrefix(importText) ?: packageNameAliasPrefix(importText))?.let { "$it.*" }

    private fun luaJavaHelperName(kind: DocumentFacts.JvmClassLoadKind): String = when (kind) {
        DocumentFacts.JvmClassLoadKind.BIND_CLASS_CALL -> "bindClass"
        DocumentFacts.JvmClassLoadKind.NEW_INSTANCE_CALL -> "newInstance"
        DocumentFacts.JvmClassLoadKind.CREATE_PROXY_CALL -> "createProxy"
        DocumentFacts.JvmClassLoadKind.LOAD_LIB_CALL -> "loadLib"
        DocumentFacts.JvmClassLoadKind.IMPORT_CALL, DocumentFacts.JvmClassLoadKind.CREATE_ARRAY_CALL -> kind.name
    }

    private fun packageNameAliasPrefix(importText: String): String? {
        val target = importTargetText(importText)
        if (target.isBlank() || target.endsWith(".*") || '.' !in target) return null
        return target.takeIf { t ->
            t.split('.').all { segment ->
                segment.isNotEmpty() && segment.first().isLowerCase() &&
                    segment.all { ch -> ch.isLetterOrDigit() || ch == '_' }
            }
        }
    }

    private companion object {
        private val IMPORT_WARM_REGEX = Regex("""import\s*['"]([^'"\n]+)['"]""")
        private val BIND_CLASS_WARM_REGEX = Regex("""bindClass\(\s*['"]([A-Za-z_][\w.$]*)['"]""")

        private val sharedFrontendExecutor: ThreadPoolExecutor by lazy {
            val poolSize = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            ThreadPoolExecutor(
                poolSize,
                poolSize,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue()
            ) { task ->
                Thread(task, "lua-workspace-frontend").apply {
                    isDaemon = true
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
        }

        val diagnosticLuaJavaClassLoadKinds: Set<DocumentFacts.JvmClassLoadKind> = setOf(
            DocumentFacts.JvmClassLoadKind.BIND_CLASS_CALL,
            DocumentFacts.JvmClassLoadKind.NEW_INSTANCE_CALL,
            DocumentFacts.JvmClassLoadKind.CREATE_PROXY_CALL,
            DocumentFacts.JvmClassLoadKind.LOAD_LIB_CALL
        )

        private val NON_CLASS_FREE_IDENTIFIERS: Set<String> = setOf(
            "And", "Or", "Not", "True", "False", "Nil", "Self", "This", "Super", "Global"
        )
    }
}
