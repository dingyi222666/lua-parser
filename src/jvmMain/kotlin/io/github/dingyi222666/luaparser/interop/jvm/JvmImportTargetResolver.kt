package io.github.dingyi222666.luaparser.interop.jvm

import io.github.dingyi222666.luaparser.interop.dex.DexClass
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Target parser and class/dex/package load resolver for [JvmClassModuleProvider].
 *
 * Handles `path:Class` prefixes, nested `$` / `_` / canonical dot rewrites, short-name
 * prefix expansion, and thread-safe dex library visibility tracking.
 */
internal class JvmImportTargetResolver(
    private val classpathEnumerator: JvmClasspathEnumerator,
    private val analysisCheckpoint: () -> Unit
) {
    data class ImportTarget(
        val original: String,
        val pathPrefix: String?,
        val className: String
    )

    data class ResolvedClassLoad(
        val className: String,
        val classLoader: ClassLoader,
        val dexLibrary: DexLibraryMounter.DexLibrary? = null
    )

    private val mountedDexLibraries = ConcurrentHashMap<String, DexLibraryMounter.DexLibrary>()
    private val dexLibrariesCache = ConcurrentHashMap<String, List<DexLibraryMounter.DexLibrary>>()

    fun parseImportTarget(importText: String): ImportTarget? {
        val normalized = importText.removePrefix("import ").trim()
        if (normalized.isEmpty()) {
            return null
        }
        val separator = normalized.lastIndexOf(':')
        if (separator <= 0 || separator == normalized.lastIndex) {
            return ImportTarget(original = normalized, pathPrefix = null, className = normalized)
        }
        return ImportTarget(
            original = normalized,
            pathPrefix = normalized.substring(0, separator).trim(),
            className = normalized.substring(separator + 1).trim()
        )
    }

    fun wildcardPackageName(importText: String): String? {
        val target = parseImportTarget(importText)?.className ?: return null
        if (!target.endsWith(".*")) {
            return null
        }
        return target.removeSuffix(".*").takeIf(String::isNotBlank)
    }

    fun bareDexLibrary(target: String): File? {
        val trimmed = target.trim()
        if (trimmed.isEmpty() || ':' in trimmed) {
            return null
        }
        val file = File(trimmed)
        return file.takeIf(DexLibraryMounter::isMountableDexLibrary)
    }

    fun bareDexLibraryTargets(normalized: JvmWorkspaceConfiguration): List<String> {
        return (normalized.classes.asSequence() + normalized.androluaImports.asSequence())
            .filter { bareDexLibrary(it) != null }
            .map(String::trim)
            .distinct()
            .toList()
    }

    fun registerDexLibrary(library: DexLibraryMounter.DexLibrary) {
        mountedDexLibraries.putIfAbsent(library.cacheIdentity, library)
    }

    fun dexLibrariesFor(configuration: JvmWorkspaceConfiguration): List<DexLibraryMounter.DexLibrary> {
        if (mountedDexLibraries.isEmpty() &&
            configuration.androidDex == null &&
            configuration.classpathEntries.isEmpty() &&
            !hasPotentialDexTarget(configuration.classes) &&
            !hasPotentialDexTarget(configuration.androluaImports)
        ) {
            return emptyList()
        }
        val cacheKey = buildString {
            configuration.androidDex?.let { append(it).append(';') }
            configuration.classpathEntries.forEach { append(it).append(';') }
            append('#')
            configuration.classes.forEach { append(it).append(';') }
            append('#')
            configuration.androluaImports.forEach { append(it).append(';') }
        }
        val configured = dexLibrariesCache[cacheKey] ?: configuredDexLibraries(configuration).also {
            dexLibrariesCache.putIfAbsent(cacheKey, it)
        }
        if (mountedDexLibraries.isEmpty()) return configured
        return (configured + mountedDexLibraries.values).distinctBy(DexLibraryMounter.DexLibrary::cacheIdentity)
    }

    private fun hasPotentialDexTarget(targets: Collection<String>): Boolean {
        for (target in targets) {
            if (target.endsWith(".dex", ignoreCase = true) || target.endsWith(".apk", ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    fun requestedClassLoads(
        configuration: JvmWorkspaceConfiguration,
        classLoader: ClassLoader
    ): List<ResolvedClassLoad> {
        return (configuration.classes.asSequence() + configuration.androluaImports.asSequence())
            .flatMap { resolveClassLoads(it, configuration.importPrefixes, classLoader, configuration) }
            .distinctBy { it.className }
            .toList()
    }

    fun resolveClassLoads(
        importText: String,
        importPrefixes: List<String>,
        classLoader: ClassLoader,
        configuration: JvmWorkspaceConfiguration,
        allowPackageEnumeration: Boolean = false
    ): List<ResolvedClassLoad> {
        val parsed = parseImportTarget(importText) ?: return emptyList()
        val targetClassLoader = classLoaderForImportTarget(parsed, configuration, classLoader) ?: return emptyList()
        val target = parsed.className
        if (target.isEmpty()) {
            return emptyList()
        }
        if (target.endsWith(".*")) {
            return classpathEnumerator.resolveWildcardImports(target.removeSuffix(".*"), targetClassLoader, configuration)
                .map { ResolvedClassLoad(it, targetClassLoader) }
        }
        if ('.' in target) {
            val metadataDexFirst = parsed.pathPrefix != null || !configuration.androidDex.isNullOrBlank()
            if (metadataDexFirst) {
                resolveDexClassLoad(parsed, target, configuration)?.let { return listOf(it) }
            }
            loadedCandidateOrNull(candidateClassNames(target), targetClassLoader)?.let { return it }
            if (!metadataDexFirst) {
                resolveDexClassLoad(parsed, target, configuration)?.let { return listOf(it) }
            }
            if (allowPackageEnumeration) {
                return classpathEnumerator.resolveWildcardImports(target, targetClassLoader, configuration)
                    .map { ResolvedClassLoad(it, targetClassLoader) }
            }
            return emptyList()
        }
        return importPrefixes.firstNotNullOfOrNull { prefix ->
            val trimmedPrefix = prefix.trim().takeIf(String::isNotEmpty) ?: return@firstNotNullOfOrNull null
            val shortNameCandidates = shortNameClassCandidates(trimmedPrefix, target)
            if (!configuration.androidDex.isNullOrBlank()) {
                shortNameCandidates.firstNotNullOfOrNull { candidate ->
                    analysisCheckpoint()
                    resolveDexClassLoad(parsed, candidate, configuration)
                }?.let { return@firstNotNullOfOrNull listOf(it) }
            }
            loadedCandidateOrNull(shortNameCandidates, targetClassLoader)
        }.orEmpty().ifEmpty {
            listOfNotNull(resolveDexSimpleNameLoad(target, configuration))
        }
    }

    fun packageNameFromImport(
        importText: String,
        configuration: JvmWorkspaceConfiguration,
        classLoader: ClassLoader
    ): String? {
        wildcardPackageName(importText)?.let { return it }
        val parsed = parseImportTarget(importText) ?: return null
        val target = parsed.className
        if (target.isBlank() || target.endsWith(".*") || '.' !in target) {
            return null
        }
        val targetClassLoader = classLoaderForImportTarget(parsed, configuration, classLoader) ?: classLoader
        val isLoadableClass = candidateClassNames(target).any { candidate ->
            classpathEnumerator.loadClassOrNull(candidate, targetClassLoader) != null
        }
        if (isLoadableClass) {
            return null
        }
        val classNames = classpathEnumerator.resolveWildcardImports(target, targetClassLoader, configuration)
        return target.takeIf { classNames.isNotEmpty() }
    }

    private fun configuredDexLibraries(configuration: JvmWorkspaceConfiguration): List<DexLibraryMounter.DexLibrary> =
        buildList {
            configuration.androidDex?.let { path ->
                DexLibraryMounter.libraryFor(File(path.trim()))?.let(::add)
            }
            configuration.classpathEntries.forEach { entry ->
                DexLibraryMounter.libraryFor(File(entry.trim()))?.let(::add)
            }
            (configuration.classes + configuration.androluaImports).forEach { target ->
                bareDexLibrary(target)?.let { path -> DexLibraryMounter.libraryFor(path)?.let(::add) }
            }
        }.distinctBy(DexLibraryMounter.DexLibrary::cacheIdentity)

    private fun loadedCandidateOrNull(
        candidates: Sequence<String>,
        classLoader: ClassLoader
    ): List<ResolvedClassLoad>? = candidates.firstNotNullOfOrNull { candidate ->
        analysisCheckpoint()
        classpathEnumerator.loadClassOrNull(candidate, classLoader)?.name?.let {
            listOf(ResolvedClassLoad(it, classLoader))
        }
    }

    private fun resolveDexClassLoad(
        parsed: ImportTarget,
        target: String,
        configuration: JvmWorkspaceConfiguration
    ): ResolvedClassLoad? {
        parsed.pathPrefix?.trim()?.takeIf(String::isNotEmpty)?.let { prefix ->
            DexLibraryMounter.libraryFor(File(prefix))?.let { scoped ->
                scoped.classForTarget(target)?.let { cls ->
                    return dexResolvedClassLoad(cls, scoped)
                }
            }
        }
        return dexLibrariesFor(configuration).firstNotNullOfOrNull { library ->
            library.classForTarget(target)?.let { cls -> dexResolvedClassLoad(cls, library) }
        }
    }

    private fun resolveDexSimpleNameLoad(
        target: String,
        configuration: JvmWorkspaceConfiguration
    ): ResolvedClassLoad? {
        if (target.isBlank() || '.' in target || '/' in target) {
            return null
        }
        return dexLibrariesFor(configuration).firstNotNullOfOrNull { library ->
            library.classForSimpleAlias(target)?.let { cls -> dexResolvedClassLoad(cls, library) }
        }
    }

    private fun dexResolvedClassLoad(
        cls: DexClass,
        library: DexLibraryMounter.DexLibrary
    ): ResolvedClassLoad {
        return ResolvedClassLoad(
            className = cls.binaryName.replace('/', '.'),
            classLoader = classpathEnumerator.baseClassLoader,
            dexLibrary = library
        )
    }

    private fun classLoaderForImportTarget(
        importTarget: ImportTarget,
        configuration: JvmWorkspaceConfiguration,
        fallback: ClassLoader
    ): ClassLoader? {
        val pathPrefix = importTarget.pathPrefix ?: return fallback
        val entry = configuration.prefixedImportClasspathEntry(pathPrefix) ?: return fallback
        if (DexLibraryMounter.isMountableDexLibrary(entry)) {
            return fallback
        }
        return classpathEnumerator.cachedImportTargetClassLoader(entry, fallback) ?: fallback
    }

    private fun isAllLowercasePackagePrefix(prefix: String): Boolean {
        if (prefix.isEmpty()) return false
        var start = 0
        val len = prefix.length
        while (start < len) {
            val dot = prefix.indexOf('.', start)
            val end = if (dot < 0) len else dot
            if (end <= start) return false
            if (!prefix[start].isLowerCase()) return false
            if (dot < 0) break
            start = dot + 1
        }
        return true
    }

    private fun shortNameClassCandidates(prefix: String, target: String): Sequence<String> = sequence {
        if (target.isEmpty()) {
            return@sequence
        }
        val exactName = "$prefix.$target"
        // Standard Java package prefix (all dot-segments start lowercase, e.g. `android.widget`):
        // cannot be an enclosing class (`android.widget$Foo` / `android$widget$Foo`), so probe
        // only direct package members (and `_` -> `$`/`.` nested aliases when present).
        if (isAllLowercasePackagePrefix(prefix)) {
            yield(exactName)
            if ('_' in target) {
                yield("$prefix.${target.replace('_', '$')}")
                yield("$prefix.${target.replace('_', '.')}")
            }
            return@sequence
        }
        if (prefix.substringAfterLast('.').firstOrNull()?.isUpperCase() != true) {
            yield(exactName)
        }
        if (target.first().isUpperCase()) {
            yield("$prefix\$$target")
            yield("${prefix}_$target")
            if ('_' in target) {
                val nestedBinary = target.replace('_', '$')
                yield("$prefix.$nestedBinary")
                yield("$prefix\$$nestedBinary")
                yield("$prefix.${target.replace('_', '.')}")
            }
        }
        yieldAll(candidateClassNames(exactName))
    }.distinct()

    private fun candidateClassNames(className: String): Sequence<String> = sequence {
        val trimmed = className.trim()
        if (trimmed.isEmpty()) {
            return@sequence
        }
        yield(trimmed)
        val seen = mutableSetOf(trimmed)
        val aliases = buildList {
            add(trimmed)
            if ('_' in trimmed) {
                add(trimmed.replace('_', '$'))
                val lastDot = trimmed.lastIndexOf('.')
                if (lastDot >= 0) {
                    add(trimmed.substring(0, lastDot + 1) + trimmed.substring(lastDot + 1).replace('_', '$'))
                }
            }
        }
        for (alias in aliases) {
            if (seen.add(alias)) yield(alias)
            var nested = alias
            var separator = nested.lastIndexOf('.')
            while (separator >= 0) {
                nested = nested.substring(0, separator) + '$' + nested.substring(separator + 1)
                if (seen.add(nested)) yield(nested)
                separator = nested.lastIndexOf('.', separator - 1)
            }
        }
    }
}
