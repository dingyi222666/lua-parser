package io.github.dingyi222666.luaparser.semantic.workspace

object WorkspaceDirtySetPlanner {
    data class Result(
        val changedFiles: Set<VirtualPath>,
        val publicSurfaceChangedFiles: Set<VirtualPath>,
        val activeProviderChangedModuleNames: Set<String>,
        val filesWithRequireResolutionChanged: Set<VirtualPath>,
        val reverseDependencyDirtyClosure: Set<VirtualPath>,
        val sccExpandedDirtyClosure: Set<VirtualPath>,
        val affectedDocuments: Set<VirtualPath>,
        val affectedModuleNames: Set<String>
    )

    fun plan(
        previous: WorkspaceSnapshot,
        current: WorkspaceSnapshot
    ): Result {
        // When extraProviders is unchanged by reference (common single-file edit case),
        // only diff user `files`. When extraProviders changed, diff files + extraProviders
        // in a single pass without copying both maps into merged snapshots.
        val (changedFiles, publicSurfaceChangedFiles) = if (previous.extraProviders === current.extraProviders) {
            changedFileSets(previous.files, emptyMap(), current.files, emptyMap())
        } else {
            changedFileSets(previous.files, previous.extraProviders, current.files, current.extraProviders)
        }
        val activeProviderChangedModuleNames = if (previous.graph === current.graph) {
            emptySet()
        } else {
            activeProviderChangedModuleNames(previous.graph, current.graph)
        }
        val filesWithRequireResolutionChanged = if (previous.graph === current.graph) {
            emptySet()
        } else {
            filesWithRequireResolutionChanged(previous.graph, current.graph)
        }
        val seeAllFallbackDocuments = seeAllFallbackDocumentsWithBuiltinGlobalsChanged(previous, current)

        val reverseDirty = reverseDependencyDirtyClosure(
            previous = previous, current = current,
            publicSurfaceChangedFiles = publicSurfaceChangedFiles,
            activeProviderChangedModuleNames = activeProviderChangedModuleNames,
            filesWithRequireResolutionChanged = filesWithRequireResolutionChanged,
            seeAllFallbackDocuments = seeAllFallbackDocuments
        )
        // Each dirty file inherits its previous AND current SCC members as dirty (cycles must
        // re-analyze together in both graph revisions).
        val sccExpanded = reverseDirty.flatMapTo(linkedSetOf()) { path ->
            previous.graph.stronglyConnectedComponentByFile[path].orEmpty() +
                current.graph.stronglyConnectedComponentByFile[path].orEmpty()
        }
        val affectedDocuments = (changedFiles.filterTo(linkedSetOf()) { it in current.files } +
            sccExpanded + seeAllFallbackDocuments).toSet()
        val affectedModuleNames = affectedModuleNames(
            previous = previous,
            current = current,
            publicSurfaceChangedFiles = publicSurfaceChangedFiles,
            activeProviderChangedModuleNames = activeProviderChangedModuleNames
        )

        return Result(
            changedFiles = changedFiles,
            publicSurfaceChangedFiles = publicSurfaceChangedFiles,
            activeProviderChangedModuleNames = activeProviderChangedModuleNames,
            filesWithRequireResolutionChanged = filesWithRequireResolutionChanged,
            reverseDependencyDirtyClosure = reverseDirty,
            sccExpandedDirtyClosure = sccExpanded,
            affectedDocuments = affectedDocuments,
            affectedModuleNames = affectedModuleNames
        )
    }

    /** Changed-path and public-surface-changed-path sets share a single pass without merging maps. */
    private fun changedFileSets(
        previousFiles: Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>,
        previousExtra: Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>,
        currentFiles: Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>,
        currentExtra: Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>
    ): Pair<Set<VirtualPath>, Set<VirtualPath>> {
        val changedFiles = linkedSetOf<VirtualPath>()
        val publicSurfaceChangedFiles = linkedSetOf<VirtualPath>()
        val hasExtra = previousExtra.isNotEmpty() || currentExtra.isNotEmpty()
        val visited = HashSet<VirtualPath>(
            (previousFiles.size + currentFiles.size + previousExtra.size + currentExtra.size).coerceAtLeast(16)
        )

        fun inspect(path: VirtualPath) {
            if (!visited.add(path)) return
            val previous = if (hasExtra) (previousExtra[path] ?: previousFiles[path]) else previousFiles[path]
            val current = if (hasExtra) (currentExtra[path] ?: currentFiles[path]) else currentFiles[path]
            if (previous === current) return
            val isChanged = previous == null || current == null ||
                // Whole-FileSnapshot structural equals deep-walks the semantic model
                // (ModuleType -> JavaClassType -> hundreds of members) for every provider
                // path on every update — device-measured seconds of pure equals/hashCode
                // per update. What distinguishes a changed document for dirty planning is
                // exactly its source, its public fingerprint and its recovery diagnostics;
                // identical triples mean an unchanged public surface.
                previous.semanticFile?.source != current.semanticFile?.source ||
                previous.cacheKey != current.cacheKey ||
                previous.factsSignature != current.factsSignature ||
                previous.publicFingerprint != current.publicFingerprint ||
                previous.semanticFile?.recoveryDiagnostics != current.semanticFile?.recoveryDiagnostics ||
                previous.semanticFile?.model?.getDiagnostics() != current.semanticFile?.model?.getDiagnostics()
            if (isChanged) {
                changedFiles.add(path)
            }
            val previousFingerprint = previous?.publicFingerprint
            val currentFingerprint = current?.publicFingerprint
            // The global-symbols fingerprint changes when a provider's non-exported globals
            // change — invisible to the export-surface `value` — and must flag the provider
            // so its consumers are re-analyzed and re-bind those globals through the module
            // resolver. Empty on both sides means "never analyzed" (extra providers) and compares equal.
            if (previousFingerprint?.value != currentFingerprint?.value ||
                previousFingerprint?.globalSymbolsFingerprint != currentFingerprint?.globalSymbolsFingerprint
            ) {
                publicSurfaceChangedFiles.add(path)
            }
        }

        previousFiles.keys.forEach(::inspect)
        if (hasExtra) previousExtra.keys.forEach(::inspect)
        currentFiles.keys.forEach(::inspect)
        if (hasExtra) currentExtra.keys.forEach(::inspect)
        return changedFiles to publicSurfaceChangedFiles
    }

    private fun activeProviderChangedModuleNames(
        previous: WorkspaceModuleGraph,
        current: WorkspaceModuleGraph
    ): Set<String> {
        val allModules = previous.activeProviders.keys + current.activeProviders.keys
        return allModules.filterTo(linkedSetOf()) { moduleName ->
            previous.activeProviders[moduleName]?.path != current.activeProviders[moduleName]?.path
        }
    }

    private fun filesWithRequireResolutionChanged(
        previous: WorkspaceModuleGraph,
        current: WorkspaceModuleGraph
    ): Set<VirtualPath> {
        val allFiles = previous.resolvedDependencies.keys + current.resolvedDependencies.keys +
            previous.unresolvedStaticRequires.keys + current.unresolvedStaticRequires.keys
        return allFiles.filterTo(linkedSetOf()) { path ->
            requireResolutionStates(previous, path) != requireResolutionStates(current, path)
        }
    }

    private fun requireResolutionStates(graph: WorkspaceModuleGraph, path: VirtualPath): Set<Pair<String, Boolean>> {
        val resolved = graph.resolvedDependencies[path].orEmpty().map { it.moduleName to true }
        val unresolved = graph.unresolvedStaticRequires[path].orEmpty().map { it.moduleName to false }
        return (resolved + unresolved).toSet()
    }

    private fun reverseDependencyDirtyClosure(
        previous: WorkspaceSnapshot,
        current: WorkspaceSnapshot,
        publicSurfaceChangedFiles: Set<VirtualPath>,
        activeProviderChangedModuleNames: Set<String>,
        filesWithRequireResolutionChanged: Set<VirtualPath>,
        seeAllFallbackDocuments: Set<VirtualPath>
    ): Set<VirtualPath> {
        if (publicSurfaceChangedFiles.isEmpty() &&
            activeProviderChangedModuleNames.isEmpty() &&
            filesWithRequireResolutionChanged.isEmpty() &&
            seeAllFallbackDocuments.isEmpty()
        ) {
            return emptySet()
        }
        val seedFiles = filesWithRequireResolutionChanged.filterTo(linkedSetOf()) { it in current.files }
        seedFiles += seeAllFallbackDocuments
        val globalReaders = HashMap<String, MutableSet<VirtualPath>>()
        current.files.forEach { (path, file) ->
            // Prefer exact free (non-locally-bound) read roots when collected, falling back
            // to documentFacts.referencedNames for synthetic/legacy snapshots.
            val readNames = file.publicFingerprint?.freeReferencedNames
                ?: file.documentFacts?.referencedNames.orEmpty()
            readNames.forEach { name ->
                globalReaders.getOrPut(name) { linkedSetOf() } += path
            }
        }
        fun sharedGlobalDependents(path: VirtualPath): Set<VirtualPath> {
            // Shared globals without a require/import edge only propagate introduced AST globals
            // (never builtin/global extensions like `table.map = ...` or `activity.actionBar.elevation = 1`,
            // which only flow over explicit graph.reverseDependencies edges). Fall back to
            // globalWriteNames for synthetic/legacy snapshots without introducedGlobalNames.
            val prevFp = previous.files[path]?.publicFingerprint
            val currFp = current.files[path]?.publicFingerprint
            val prevNames = prevFp?.introducedGlobalNames ?: prevFp?.globalWriteNames
            val currNames = currFp?.introducedGlobalNames ?: currFp?.globalWriteNames
            if (prevNames.isNullOrEmpty() && currNames.isNullOrEmpty()) return emptySet()
            val result = linkedSetOf<VirtualPath>()
            prevNames?.forEach { name -> globalReaders[name]?.let(result::addAll) }
            currNames?.forEach { name -> globalReaders[name]?.let(result::addAll) }
            result.remove(path)
            return result
        }

        publicSurfaceChangedFiles.forEach { path ->
            previous.graph.reverseDependencies[path]?.let(seedFiles::addAll)
            current.graph.reverseDependencies[path]?.let(seedFiles::addAll)
            seedFiles += currentExtraProviderConsumers(path, current)
            val before = previous.files[path]?.publicFingerprint
            val after = current.files[path]?.publicFingerprint
            if (before?.globalSymbolsFingerprint != after?.globalSymbolsFingerprint || before?.value != after?.value) {
                seedFiles += sharedGlobalDependents(path)
            }
        }

        activeProviderChangedModuleNames.forEach { moduleName ->
            seedFiles += consumersOfModule(moduleName, previous.graph) + consumersOfModule(moduleName, current.graph)
        }

        // Expand reverse edges lazily only for visited nodes instead of materializing
        // reverseEdges for every provider/extra-provider path in the workspace graph.
        val queue = ArrayDeque(seedFiles)
        val visited = linkedSetOf<VirtualPath>()
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            if (!visited.add(path)) { continue }
            val prevRev = previous.graph.reverseDependencies[path]
            val currRev = current.graph.reverseDependencies[path]
            val shared = sharedGlobalDependents(path)
            if (prevRev.isNullOrEmpty() && currRev.isNullOrEmpty() && shared.isEmpty()) continue
            val neighbors = linkedSetOf<VirtualPath>()
            prevRev?.let(neighbors::addAll)
            currRev?.let(neighbors::addAll)
            neighbors.addAll(shared)
            if (neighbors.size == 1) {
                queue.addLast(neighbors.first())
            } else {
                neighbors.sortedBy { it.value }.forEach(queue::addLast)
            }
        }
        return visited.filterTo(linkedSetOf()) { it in current.files }
    }

    private fun seeAllFallbackDocumentsWithBuiltinGlobalsChanged(
        previous: WorkspaceSnapshot,
        current: WorkspaceSnapshot
    ): Set<VirtualPath> {
        if (previous.builtinOverlay.globals.metadataFingerprint == current.builtinOverlay.globals.metadataFingerprint) {
            return emptySet()
        }

        return current.files.filterTo(linkedMapOf()) { (_, snapshot) ->
            snapshot.legacyModuleEnvironment?.segments.orEmpty().any { it.hasSeeAllFallback }
        }.keys
    }

    private fun consumersOfModule(moduleName: String, graph: WorkspaceModuleGraph): Set<VirtualPath> {
        return graph.resolvedDependencies.values
            .flatten()
            .filter { it.moduleName == moduleName }
            .mapTo(linkedSetOf()) { it.consumerPath }
    }

    private fun currentExtraProviderConsumers(path: VirtualPath, current: WorkspaceSnapshot): Set<VirtualPath> {
        if (path !in current.extraProviders) {
            return emptySet()
        }
        return current.graph.reverseDependencies[path]
            .orEmpty()
            .filterTo(linkedSetOf()) { it in current.files }
    }

    private fun affectedModuleNames(
        previous: WorkspaceSnapshot,
        current: WorkspaceSnapshot,
        publicSurfaceChangedFiles: Set<VirtualPath>,
        activeProviderChangedModuleNames: Set<String>
    ): Set<String> {
        return buildSet {
            addAll(activeProviderChangedModuleNames)
            publicSurfaceChangedFiles.forEach { path ->
                sequenceOf(previous.files, previous.extraProviders, current.files, current.extraProviders)
                    .forEach { addAll(it[path]?.publicFingerprint?.providedModuleNames.orEmpty()) }
            }
        }
    }
}
