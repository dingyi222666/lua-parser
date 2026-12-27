package io.github.dingyi222666.luaparser.semantic.workspace

import io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlaySnapshot

object WorkspaceModuleGraphBuilder {
    fun build(
        files: Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>,
        builtinOverlay: BuiltinOverlaySnapshot = BuiltinOverlaySnapshot.EMPTY,
        extraProviders: Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> = emptyMap()
    ): WorkspaceModuleGraph {
        val providerClaims = linkedMapOf<String, MutableList<WorkspaceModuleGraph.ModuleProvider>>()
        val graphFiles = linkedMapOf<VirtualPath, WorkspaceSnapshot.FileSnapshot>()

        files.forEach { (path, snapshot) ->
            graphFiles[path] = snapshot
            // providersFor already merges the path-derived `.aly` aliases into its claims on
            // every branch (null facts, empty fact claims, and the fact+aly merge).
            providersFor(path, snapshot.documentFacts).forEach { provider ->
                providerClaims.getOrPut(provider.moduleName) { mutableListOf() } += provider
            }
        }

        builtinOverlay.providerModules.forEach { (path, overlayModule) ->
            graphFiles[path] = overlayModule.file
            providerClaims.getOrPut(overlayModule.moduleName) { mutableListOf() } += WorkspaceModuleGraph.ModuleProvider(overlayModule.moduleName, path, WorkspaceModuleGraph.ProviderSource.STANDARD_LIBRARY_OVERLAY)
        }

        extraProviders.forEach { (path, snapshot) ->
            graphFiles[path] = snapshot
            snapshot.moduleExportSurface?.moduleType?.moduleName?.let { moduleName ->
                providerClaims.getOrPut(moduleName) { mutableListOf() } += WorkspaceModuleGraph.ModuleProvider(moduleName, path, WorkspaceModuleGraph.ProviderSource.EXTRA_WORKSPACE_PROVIDER)
            }
        }

        val providersByModuleName = providerClaims.mapValues { (_, providers) ->
            providers.distinctBy { it.path to it.moduleName }
                .sortedWith(providerComparator)
        }
        val activeProviders = providersByModuleName.mapValues { (_, providers) -> providers.first() }
        val providerConflicts = providersByModuleName
            .filterValues { it.size > 1 }

        val resolvedDependencies = linkedMapOf<VirtualPath, List<WorkspaceModuleGraph.ResolvedDependency>>()
        val unresolvedStaticRequires = linkedMapOf<VirtualPath, List<WorkspaceModuleGraph.UnresolvedRequire>>()
        val dynamicRequireSites = linkedMapOf<VirtualPath, List<WorkspaceModuleGraph.DynamicRequireSite>>()
        val reverseDependencies = linkedMapOf<VirtualPath, MutableSet<VirtualPath>>()

        // Builtin overlays have no require/import edges; skip reading their documentFacts so
        // precompiled lazy builtin FileSnapshots are never materialized during graph builds.
        val dependencySources = linkedMapOf<VirtualPath, WorkspaceSnapshot.FileSnapshot>()
        dependencySources.putAll(files)
        extraProviders.forEach { (path, snapshot) ->
            if (path !in dependencySources && path !in builtinOverlay.providerModules) {
                dependencySources[path] = snapshot
            }
        }

        dependencySources.forEach { (path, snapshot) ->
            val facts = snapshot.documentFacts
            if (facts == null) { return@forEach }

            val resolved = mutableListOf<WorkspaceModuleGraph.ResolvedDependency>()
            val unresolved = mutableListOf<WorkspaceModuleGraph.UnresolvedRequire>()
            // Shared edge registration: resolved dependencies always feed the reverse index.
            fun addResolved(
                moduleName: String,
                provider: WorkspaceModuleGraph.ModuleProvider,
                range: io.github.dingyi222666.luaparser.parser.ast.node.Range
            ) {
                resolved += WorkspaceModuleGraph.ResolvedDependency(path, moduleName, provider, range)
                reverseDependencies.getOrPut(provider.path) { linkedSetOf() } += path
            }
            facts.requires.forEach { requireFact ->
                // Prefer activeProviders (includes path-derived `.aly` claims). Fall back to a
                // workspace `.aly` path match so layout requires still form graph edges even if
                // a claim was lost to an overlay/extra conflict.
                val provider = activeProviders[requireFact.moduleName]
                    ?: findOverlayProvider(requireFact.moduleName, builtinOverlay)
                    ?: findAlyLayoutProviderIn(requireFact.moduleName, files.keys)
                if (provider == null) {
                    unresolved += WorkspaceModuleGraph.UnresolvedRequire(consumerPath = path, moduleName = requireFact.moduleName, range = requireFact.range)
                } else {
                    addResolved(requireFact.moduleName, provider, requireFact.range)
                }
            }

            facts.sourceImports.forEach { importFact ->
                activeProviders[importFact.target]
                    ?.takeIf { it.path in files }
                    ?.let { addResolved(importFact.target, it, importFact.range) }
            }

            if (resolved.isNotEmpty()) { resolvedDependencies[path] = resolved }
            if (unresolved.isNotEmpty()) { unresolvedStaticRequires[path] = unresolved }

            if (facts.dynamicRequires.isNotEmpty()) {
                dynamicRequireSites[path] = facts.dynamicRequires.map {
                    WorkspaceModuleGraph.DynamicRequireSite(consumerPath = path, fact = it)
                }
            }
        }

        // Edge-less overlay and extra-provider nodes can never participate in a multi-file SCC.
        // Run Tarjan only over workspace files and any extra providers that actually have outgoing edges.
        val sccPaths = linkedSetOf<VirtualPath>().apply {
            addAll(files.keys)
            addAll(resolvedDependencies.keys)
        }
        val components = computeStronglyConnectedComponents(paths = sccPaths, resolvedDependencies = resolvedDependencies)
        val componentByFile = linkedMapOf<VirtualPath, Set<VirtualPath>>()
        components.forEach { component -> component.forEach { path -> componentByFile[path] = component } }

        return WorkspaceModuleGraph(
            activeProviders = activeProviders,
            providersByModuleName = providersByModuleName,
            providerConflicts = providerConflicts,
            resolvedDependencies = resolvedDependencies,
            unresolvedStaticRequires = unresolvedStaticRequires,
            dynamicRequireSites = dynamicRequireSites,
            reverseDependencies = reverseDependencies.mapValues { it.value.toSet() },
            stronglyConnectedComponents = components,
            stronglyConnectedComponentByFile = componentByFile
        )
    }

    private fun providersFor(
        path: VirtualPath,
        facts: DocumentFacts?
    ): List<WorkspaceModuleGraph.ModuleProvider> {
        // Always claim Android-Lua `.aly` layout modules by path, even when document facts are
        // sparse/null, so require("…layout") without a `.lua` suffix can resolve the workspace file.
        if (facts == null) return alyPathProviders(path)

        val explicit = facts.legacyModuleCalls
            .asSequence()
            .filter { it.isTopLevel }
            .map { it.moduleName }
            .distinct()
            .map {
                WorkspaceModuleGraph.ModuleProvider(it, path, WorkspaceModuleGraph.ProviderSource.LEGACY_TOP_LEVEL)
            }
        val derived = facts.moduleNameCandidates
            .asSequence()
            .filter { it.source == DocumentFacts.ModuleNameCandidateSource.VIRTUAL_PATH }
            .map { it.moduleName }
            .distinct()
            // Both the dotted and slash alias spellings of the virtual path claim the file.
            .flatMap { moduleName ->
                sequenceOf(moduleName, moduleName.replace('.', '/')).map { alias ->
                    WorkspaceModuleGraph.ModuleProvider(alias, path, WorkspaceModuleGraph.ProviderSource.VIRTUAL_PATH)
                }
            }

        // Keep fact-derived claims and also merge any path-only `.aly` aliases so layout
        // modules remain require()-able under their full virtual-path module name; when facts
        // omitted VIRTUAL_PATH candidates the merged list is exactly the path-derived `.aly`
        // claim.
        return (explicit + derived + alyPathProviders(path)).distinctBy { it.moduleName to it.path }.toList()
    }

    private fun alyPathProviders(path: VirtualPath): List<WorkspaceModuleGraph.ModuleProvider> {
        val moduleName = alyModuleNameFromPath(path) ?: return emptyList()
        return listOf(WorkspaceModuleGraph.ModuleProvider(moduleName, path, WorkspaceModuleGraph.ProviderSource.VIRTUAL_PATH))
    }

    /**
     * Recover a STANDARD_LIBRARY_OVERLAY provider for dotted module names such as socket.url
     * when activeProviders missed the claim. Uses the mounted builtin overlay snapshot only.
     */
    private fun findOverlayProvider(
        moduleName: String,
        builtinOverlay: BuiltinOverlaySnapshot
    ): WorkspaceModuleGraph.ModuleProvider? {
        if (moduleName.isBlank()) return null
        // Prefer exact dotted moduleName claim (socket.url stays dotted).
        builtinOverlay.providerModules.entries.firstOrNull { (_, provider) ->
            provider.moduleName == moduleName
        }?.let { (path, provider) ->
            return WorkspaceModuleGraph.ModuleProvider(provider.moduleName, path, WorkspaceModuleGraph.ProviderSource.STANDARD_LIBRARY_OVERLAY)
        }
        val suffix = "/$moduleName.lua"
        val bare = "$moduleName.lua"
        builtinOverlay.providerModules.entries.firstOrNull { (path, provider) ->
            val value = path.value
            (value.endsWith(suffix) || value == bare) &&
                (provider.moduleName == moduleName || provider.moduleName.replace('/', '.') == moduleName)
        }?.let { (path, _) ->
            return WorkspaceModuleGraph.ModuleProvider(moduleName, path, WorkspaceModuleGraph.ProviderSource.STANDARD_LIBRARY_OVERLAY)
        }
        return null
    }

    private fun computeStronglyConnectedComponents(
        paths: Set<VirtualPath>,
        resolvedDependencies: Map<VirtualPath, List<WorkspaceModuleGraph.ResolvedDependency>>
    ): List<Set<VirtualPath>> {
        var index = 0
        val indexByNode = mutableMapOf<VirtualPath, Int>()
        val lowLinkByNode = mutableMapOf<VirtualPath, Int>()
        val stack = ArrayDeque<VirtualPath>()
        val onStack = mutableSetOf<VirtualPath>()
        val components = mutableListOf<Set<VirtualPath>>()
        // Iterative Tarjan: one call-stack frame per strongConnect() activation, holding the
        // node plus its (already filtered) dependency edges and a cursor to the next edge.
        // The frame loop below reproduces the recursive DFS edge-for-edge while keeping the
        // depth on the heap — the recursive version overflowed the call stack on deep require
        // chains (thousands of files).
        val callStack = ArrayDeque<Pair<VirtualPath, Iterator<VirtualPath>>>()

        fun edgesOf(path: VirtualPath): Iterator<VirtualPath> =
            resolvedDependencies[path]
                .orEmpty()
                .map { it.provider.path }
                .filter { it in paths }
                .iterator()

        fun pushActivation(path: VirtualPath) {
            // strongConnect(path) prologue: assign the next index and push onto the Tarjan stack.
            indexByNode[path] = index
            lowLinkByNode[path] = index
            index += 1
            stack.addLast(path)
            onStack += path
            callStack.addLast(path to edgesOf(path))
        }

        paths.sortedBy { it.value }.forEach { path ->
            if (path !in indexByNode) {
                pushActivation(path)
            }
            while (callStack.isNotEmpty()) {
                val (node, edges) = callStack.last()
                val dependency = if (edges.hasNext()) edges.next() else null
                if (dependency != null) {
                    if (dependency !in indexByNode) {
                        // Descend: run the child prologue and continue the loop on the child
                        // frame, now on top of the call stack.
                        pushActivation(dependency)
                    } else if (dependency in onStack) {
                        lowLinkByNode[node] = minOf(lowLinkByNode.getValue(node), indexByNode.getValue(dependency))
                    }
                } else {
                    // All of node's edges are processed: strongConnect(node) returns here.
                    callStack.removeLast()
                    // Lowlink merge on pop, exactly where the recursive version merged: right
                    // after strongConnect(child) returned to the parent's edge loop. Applied
                    // unconditionally on purpose — when the child was an SCC root its lowlink
                    // equals its own (strictly larger) index, so the min is a no-op and a
                    // parent never absorbs a lowlink from an already-emitted component.
                    callStack.lastOrNull()?.first?.let { parent ->
                        lowLinkByNode[parent] = minOf(lowLinkByNode.getValue(parent), lowLinkByNode.getValue(node))
                    }
                    if (lowLinkByNode.getValue(node) != indexByNode.getValue(node)) { continue }

                    val component = linkedSetOf<VirtualPath>()
                    while (true) {
                        val member = stack.removeLast()
                        onStack -= member
                        component += member
                        if (member == node) { break }
                    }
                    components += component
                }
            }
        }

        return components.sortedBy { component -> component.minOf { it.value } }
    }

    private val providerComparator = compareBy<WorkspaceModuleGraph.ModuleProvider>({ providerSourceRank(it.source) }, { it.path.value })

    private fun providerSourceRank(source: WorkspaceModuleGraph.ProviderSource): Int = when (source) {
        WorkspaceModuleGraph.ProviderSource.LEGACY_TOP_LEVEL -> 0
        WorkspaceModuleGraph.ProviderSource.VIRTUAL_PATH -> 1
        WorkspaceModuleGraph.ProviderSource.EXTRA_WORKSPACE_PROVIDER -> 2
        WorkspaceModuleGraph.ProviderSource.STANDARD_LIBRARY_OVERLAY -> 3
    }
}

/**
 * Shared Android-Lua `.aly` layout-provider recovery for the graph builder's build-time
 * claim and the workspace resolver's fallback lookup: a `.aly` workspace file whose
 * path-derived module name (or explicit dotted/flat candidate spellings) matches the
 * required module. Single owner for [alyModuleNameFromPath]; never fabricates a
 * non-`.aly` provider path.
 */
internal fun findAlyLayoutProviderIn(
    moduleName: String,
    paths: Collection<VirtualPath>
): WorkspaceModuleGraph.ModuleProvider? {
    if (moduleName.isBlank()) return null
    val dotted = moduleName.replace('\\', '/')
    val candidates = listOf("$dotted.aly", "${dotted.replace('.', '/')}.aly")
    val match = paths.firstOrNull { path ->
        val value = path.value
        if (!value.endsWith(".aly")) return@firstOrNull false
        val pathModule = alyModuleNameFromPath(path)
        pathModule == moduleName ||
            candidates.any { candidate ->
                value == candidate || value.endsWith("/$candidate")
            }
    } ?: return null
    return WorkspaceModuleGraph.ModuleProvider(moduleName, match, WorkspaceModuleGraph.ProviderSource.VIRTUAL_PATH)
}

internal fun alyModuleNameFromPath(path: VirtualPath): String? {
    val normalized = path.value.replace('\\', '/')
    if (!normalized.endsWith(".aly")) return null
    return normalized.removeSuffix(".aly").replace('/', '.').ifBlank { null }
}
