package io.github.dingyi222666.luaparser.interop.jvm

import io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.workspace.ModuleExportSurface
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
import java.io.File

/**
 * Facade providing JVM reflective and DEX-backed [WorkspaceSnapshot.FileSnapshot] module
 * providers and [WorkspaceImportedSymbol] resolution.
 *
 * Delegates to focused thread-safe collaborators:
 * - [JvmClasspathEnumerator]: classpath files, unified URLClassLoader, package enumeration
 * - [JvmImportTargetResolver]: target parsing, nested/short-name rewrites, dex resolution
 * - [JvmReflectionTypeAdapter]: single-pass reflection -> parser type model
 * - [JvmProviderSnapshotBuilder]: export snapshots, fingerprints, concurrent caches
 */
class JvmClassModuleProvider(
    private val baseClassLoader: ClassLoader = JvmClassModuleProvider::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
    private val defaultImportPrefixes: List<String> = DEFAULT_IMPORT_PREFIXES,
    private val deferPackageMemberReflection: Boolean = false,
    private val analysisCheckpoint: () -> Unit = {}
) {
    data class ImportDiagnostic(
        val importText: String,
        val pathPrefix: String,
        val className: String,
        val message: String,
        val code: String
    )

    private val classpathEnumerator = JvmClasspathEnumerator(baseClassLoader, analysisCheckpoint)
    private val importTargetResolver = JvmImportTargetResolver(classpathEnumerator, analysisCheckpoint)
    private val reflectionTypeAdapter = JvmReflectionTypeAdapter(deferPackageMemberReflection, analysisCheckpoint)
    private val snapshotBuilder = JvmProviderSnapshotBuilder(
        classpathEnumerator = classpathEnumerator,
        reflectionTypeAdapter = reflectionTypeAdapter,
        analysisCheckpoint = analysisCheckpoint
    )

    fun providersFor(metadata: Map<String, String>): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> =
        providersFor(JvmWorkspaceConfiguration.fromMetadata(metadata))

    fun providersFor(configuration: JvmWorkspaceConfiguration): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> =
        providersFor(configuration, deferMembers = false)

    internal fun providersFor(
        configuration: JvmWorkspaceConfiguration,
        deferMembers: Boolean
    ): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val normalized = configuration.normalized(defaultImportPrefixes)
        val classLoader = normalized.classLoader ?: classpathEnumerator.classLoaderFor(normalized)
        val requested = importTargetResolver.requestedClassLoads(normalized, classLoader)
        val bareDexTargets = importTargetResolver.bareDexLibraryTargets(normalized)
        if (requested.isEmpty() && bareDexTargets.isEmpty()) return emptyMap()

        val providers = linkedMapOf<VirtualPath, WorkspaceSnapshot.FileSnapshot>()
        requested.forEach { request ->
            analysisCheckpoint()
            val provider = request.dexLibrary
                ?.let { dex ->
                    dex.classForBinaryName(request.className.replace('.', '/'))
                        ?.let { cls -> snapshotBuilder.providerForDexClass(dex, cls, deferMembers) }
                }
                ?: classpathEnumerator.loadClassOrNull(request.className, request.classLoader)
                    ?.let { snapshotBuilder.providerForClass(it, deferMembers) }
            provider?.let { (path, snapshot) -> providers[path] = snapshot }
        }
        bareDexTargets.forEach { target -> mountDexLibraryProviders(target, providers, deferMembers) }
        return providers
    }

    internal fun dexLibraryProvidersFor(
        importTargets: Collection<String>,
        configuration: JvmWorkspaceConfiguration,
        deferMembers: Boolean = false
    ): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val providers = linkedMapOf<VirtualPath, WorkspaceSnapshot.FileSnapshot>()
        importTargets.forEach { importText ->
            val parsed = importTargetResolver.parseImportTarget(importText) ?: return@forEach
            if (parsed.pathPrefix != null) {
                return@forEach
            }
            mountDexLibraryProviders(parsed.className, providers, deferMembers)
        }
        return providers
    }

    private fun mountDexLibraryProviders(
        target: String,
        providers: MutableMap<VirtualPath, WorkspaceSnapshot.FileSnapshot>,
        deferMembers: Boolean
    ) {
        val library = importTargetResolver.bareDexLibrary(target)?.let { DexLibraryMounter.libraryFor(it) } ?: return
        importTargetResolver.registerDexLibrary(library)
        val (libraryPath, librarySnapshot) = snapshotBuilder.providerForDexLibrary(library, target.trim(), deferMembers)
        providers.putIfAbsent(libraryPath, librarySnapshot)
        if (deferMembers) {
            library.classBinaryNames().forEach { binaryName ->
                val (classPath, classSnapshot) = snapshotBuilder.deferredProviderForDexBinaryName(library, binaryName)
                providers.putIfAbsent(classPath, classSnapshot)
            }
        } else {
            library.classes.forEach { cls ->
                val (classPath, classSnapshot) = snapshotBuilder.providerForDexClass(library, cls, deferMembers = false)
                providers.putIfAbsent(classPath, classSnapshot)
            }
        }
    }

    internal fun packageProvidersFor(
        importTargets: Collection<String>,
        configuration: JvmWorkspaceConfiguration
    ): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> =
        packageSurfaceProviders(importTargets, configuration, membersOnly = false)

    internal fun packageMemberClassProvidersFor(
        importTargets: Collection<String>,
        configuration: JvmWorkspaceConfiguration
    ): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> =
        packageSurfaceProviders(importTargets, configuration, membersOnly = true)

    private fun packageSurfaceProviders(
        importTargets: Collection<String>,
        configuration: JvmWorkspaceConfiguration,
        membersOnly: Boolean
    ): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val normalized = configuration.normalized(defaultImportPrefixes)
        val classLoader = classpathEnumerator.classLoaderFor(normalized)
        val providers = linkedMapOf<VirtualPath, WorkspaceSnapshot.FileSnapshot>()
        val visitedPackages = linkedSetOf<String>()
        importTargets.forEach { importText ->
            val packageName = importTargetResolver.wildcardPackageName(importText)
                ?: (if (membersOnly) importTargetResolver.packageNameFromImport(importText, normalized, classLoader) else null)
                ?: return@forEach
            if (!visitedPackages.add(packageName)) {
                return@forEach
            }
            if (!membersOnly) {
                val packageProvider = snapshotBuilder.packageProviderFor(packageName, normalized, classLoader) ?: return@forEach
                providers[packageProvider.first] = packageProvider.second
            } else {
                snapshotBuilder.packageMemberProvidersFor(packageName, normalized, classLoader)
                    .forEach { (path, snapshot) ->
                        providers.putIfAbsent(path, snapshot)
                    }
            }
        }
        return providers
    }

    internal fun requestedClasses(configuration: JvmWorkspaceConfiguration): Set<String> {
        val normalized = configuration.normalized(defaultImportPrefixes)
        val classLoader = normalized.classLoader ?: classpathEnumerator.classLoaderFor(normalized)
        return importTargetResolver.requestedClassLoads(normalized, classLoader)
            .mapTo(linkedSetOf()) { it.className }
    }

    private fun importedClassLoadNames(importText: String, configuration: JvmWorkspaceConfiguration): List<String> {
        val normalized = configuration.normalized(defaultImportPrefixes)
        val classLoader = normalized.classLoader ?: classpathEnumerator.classLoaderFor(normalized)
        return importTargetResolver.resolveClassLoads(importText, normalized.importPrefixes, classLoader, normalized)
            .map(JvmImportTargetResolver.ResolvedClassLoad::className)
    }

    internal fun importedClassName(importText: String, configuration: JvmWorkspaceConfiguration): String? =
        importedClassLoadNames(importText, configuration).firstOrNull()

    internal fun importedClassNames(importText: String, configuration: JvmWorkspaceConfiguration): List<String> {
        if (importTargetResolver.parseImportTarget(importText)?.className?.endsWith(".*") != false) return emptyList()
        return importedClassLoadNames(importText, configuration)
    }

    internal fun importDiagnostics(configuration: JvmWorkspaceConfiguration): List<ImportDiagnostic> {
        val normalized = configuration.normalized(defaultImportPrefixes)
        return distinctImportDiagnostics(normalized.classes + normalized.androluaImports, normalized)
    }

    internal fun importDiagnostics(
        importTargets: Collection<String>,
        configuration: JvmWorkspaceConfiguration
    ): List<ImportDiagnostic> {
        return distinctImportDiagnostics(importTargets, configuration.normalized(defaultImportPrefixes))
    }

    private fun distinctImportDiagnostics(
        importTargets: Collection<String>,
        normalized: JvmWorkspaceConfiguration
    ): List<ImportDiagnostic> {
        return importTargets
            .mapNotNull { importDiagnostic(it, normalized) }
            .distinctBy { diagnostic ->
                listOf(diagnostic.importText, diagnostic.pathPrefix, diagnostic.className, diagnostic.code)
            }
    }

    private fun importDiagnostic(
        importText: String,
        configuration: JvmWorkspaceConfiguration
    ): ImportDiagnostic? {
        val parsed = importTargetResolver.parseImportTarget(importText) ?: return null
        val reason = parsed.pathPrefix?.let(configuration::prefixedImportUnsupportedReason)
        if (reason == null) {
            val loader = configuration.classLoader ?: classpathEnumerator.classLoaderFor(configuration)
            val failure = importTargetResolver.resolveClassLoads(
                importText, configuration.importPrefixes, loader, configuration,
                allowPackageEnumeration = false
            ).firstNotNullOfOrNull { request ->
                classpathEnumerator.loadClassOrNull(request.className, request.classLoader)?.let { clazz ->
                    reflectionTypeAdapter.reflectionFailureFor(clazz)
                }
            } ?: return null
            return ImportDiagnostic(
                parsed.original, parsed.pathPrefix.orEmpty(), parsed.className,
                failure, "jvm.metadata-unavailable"
            )
        }
        val pathPrefix = parsed.pathPrefix!!
        return ImportDiagnostic(
            importText = parsed.original,
            pathPrefix = pathPrefix,
            className = parsed.className,
            message = "Unsupported prefixed JVM import '${parsed.original}': ${reason.diagnosticDetail} " +
                "Preserved prefix '$pathPrefix' and class target '${parsed.className}' for diagnostics.",
            code = UNSUPPORTED_PREFIXED_IMPORT_CODE
        )
    }

    internal fun importedSymbolForTarget(
        importText: String,
        configuration: JvmWorkspaceConfiguration,
        deferMembers: Boolean = false
    ): WorkspaceImportedSymbol? {
        val normalized = configuration.normalized(defaultImportPrefixes)
        val classLoader = classpathEnumerator.classLoaderFor(normalized)
        importedDexLibrarySymbol(importText, deferMembers)?.let { return it }
        return when {
            importTargetResolver.wildcardPackageName(importText) != null ->
                importedPackageSymbol(importText, normalized, classLoader)
            else -> importedClassSymbol(importText, normalized, classLoader, deferMembers)
                ?: importedPackageSymbol(importText, normalized, classLoader)
        }
    }

    internal fun importedSymbol(
        importText: String,
        configuration: JvmWorkspaceConfiguration,
        deferMembers: Boolean = false
    ): WorkspaceImportedSymbol? {
        val normalized = configuration.normalized(defaultImportPrefixes)
        val classLoader = normalized.classLoader ?: classpathEnumerator.classLoaderFor(normalized)
        return importedClassSymbol(importText, normalized, classLoader, deferMembers)
    }

    internal fun implicitClassSymbol(importText: String, configuration: JvmWorkspaceConfiguration): WorkspaceImportedSymbol? =
        importedSymbol(importText, configuration, deferMembers = deferPackageMemberReflection)

    private fun importedSymbolOf(
        alias: String,
        providerPath: VirtualPath,
        moduleType: ModuleType
    ): WorkspaceImportedSymbol = WorkspaceImportedSymbol(
        alias = alias,
        moduleName = moduleType.moduleName,
        providerPath = providerPath,
        moduleType = moduleType
    )

    private fun importedClassSymbol(
        importText: String,
        configuration: JvmWorkspaceConfiguration,
        classLoader: ClassLoader,
        deferMembers: Boolean = false
    ): WorkspaceImportedSymbol? {
        val simpleTarget = importText.trim()
        if (simpleTarget.isNotEmpty() && !simpleTarget.contains('.') && !simpleTarget.endsWith(".*")) {
            val dexSymbol = importTargetResolver.dexLibrariesFor(configuration).firstNotNullOfOrNull { dex ->
                dex.classForSimpleAlias(simpleTarget)?.let { cls ->
                    importTargetResolver.registerDexLibrary(dex)
                    val (providerPath, snapshot) = snapshotBuilder.providerForDexClass(dex, cls, deferMembers)
                    val moduleType = snapshot.moduleExportSurface?.moduleType ?: return@firstNotNullOfOrNull null
                    importedSymbolOf(moduleType.moduleName, providerPath, moduleType)
                }
            }
            dexSymbol?.let { return it }
        }
        val loads = importTargetResolver.resolveClassLoads(
            importText = importText,
            importPrefixes = configuration.importPrefixes,
            classLoader = classLoader,
            configuration = configuration,
            allowPackageEnumeration = false
        )
        val request = loads.firstOrNull() ?: return null
        request.dexLibrary?.let { dex ->
            val cls = dex.classForBinaryName(request.className.replace('.', '/')) ?: return null
            importTargetResolver.registerDexLibrary(dex)
            val (providerPath, snapshot) = snapshotBuilder.providerForDexClass(dex, cls, deferMembers)
            val moduleType = snapshot.moduleExportSurface!!.moduleType
            return importedSymbolOf(moduleType.moduleName, providerPath, moduleType)
        }
        val clazz = classpathEnumerator.loadClassOrNull(request.className, request.classLoader) ?: return null
        val (providerPath, snapshot) = snapshotBuilder.providerForClass(clazz, deferMembers) ?: return null
        return importedSymbolOf(clazz.simpleName, providerPath, snapshot.moduleExportSurface!!.moduleType)
    }

    private fun importedDexLibrarySymbol(
        importText: String,
        deferMembers: Boolean
    ): WorkspaceImportedSymbol? {
        val parsed = importTargetResolver.parseImportTarget(importText) ?: return null
        if (parsed.pathPrefix != null) return null
        val library = importTargetResolver.bareDexLibrary(parsed.className)?.let { DexLibraryMounter.libraryFor(it) }
            ?: return null
        importTargetResolver.registerDexLibrary(library)
        val (providerPath, snapshot) = snapshotBuilder.providerForDexLibrary(library, parsed.className.trim(), deferMembers)
        val moduleType = snapshot.moduleExportSurface?.moduleType ?: return null
        return importedSymbolOf(moduleType.moduleName, providerPath, moduleType)
    }

    private fun importedPackageSymbol(
        importText: String,
        configuration: JvmWorkspaceConfiguration,
        classLoader: ClassLoader
    ): WorkspaceImportedSymbol? {
        val packageName = importTargetResolver.packageNameFromImport(importText, configuration, classLoader) ?: return null
        val (providerPath, provider) = snapshotBuilder.packageProviderFor(packageName, configuration, classLoader) ?: return null
        val moduleType = provider.moduleExportSurface?.moduleType ?: return null
        return importedSymbolOf(packageName, providerPath, moduleType)
    }

    internal fun cachedImportTargetClassLoader(entry: File, parent: ClassLoader): ClassLoader? =
        classpathEnumerator.cachedImportTargetClassLoader(entry, parent)

    internal fun bundledRuntimeJarForDiagnostics(): File? =
        classpathEnumerator.bundledRuntimeJar()

    internal fun deferredModuleTypeFor(clazz: Class<*>): ModuleType =
        reflectionTypeAdapter.deferredModuleTypeFor(clazz)

    internal fun classMembers(
        type: Type,
        exportPathPrefix: List<String> = listOf("__class")
    ): List<ModuleExportSurface.MemberExport> =
        snapshotBuilder.classMembers(type, exportPathPrefix)

    companion object {
        const val UNSUPPORTED_PREFIXED_IMPORT_CODE = "jvm.import.prefixed.unsupported"
        const val CLASSES_METADATA_KEY = "jvm.classes"
        const val IMPORTS_METADATA_KEY = "androlua.imports"

        val DEFAULT_IMPORT_PREFIXES: List<String> = listOf(
            "java.lang", "java.util", "java.io",
            "android.app", "android.content", "android.view", "android.widget",
            "com.androlua"
        )
    }
}
