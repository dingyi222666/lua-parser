package io.github.dingyi222666.luaparser.interop.jvm

import java.io.File
import java.lang.reflect.Modifier
import java.net.JarURLConnection
import java.net.URI
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Classpath discovery, unified [URLClassLoader] lifecycle, negative [Class.forName]
 * caching, and package class enumeration (directory / JAR / JRT) for [JvmClassModuleProvider].
 *
 * All instance and process-wide caches are thread-safe (`ConcurrentHashMap` /
 * [ConcurrentBoundedCache]) with lock-free reads.
 */
internal class JvmClasspathEnumerator(
    val baseClassLoader: ClassLoader,
    private val analysisCheckpoint: () -> Unit
) {
    private val reflectiveClasspathFilesCache = ConcurrentHashMap<String, List<File>>()
    private val classLoaderCache = ConcurrentHashMap<String, ClassLoader>()
    // Per-ClassLoader-identity cache of both loaded Class<*> hits and MISSING_CLASS_SENTINEL misses.
    // Avoids allocating `className + '#' + identityHashCode` strings on every lookup.
    private val loadedClassesByLoader = ConcurrentHashMap<Int, ConcurrentHashMap<String, Any>>()
    private val wildcardClassNameCache = ConcurrentHashMap<String, List<String>>()
    private val resolvedPackageClassesCache = ConcurrentHashMap<String, List<Class<*>>>()

    fun bundledRuntimeJar(): File? = companionRuntimeJarRef

    fun loadClassOrNull(className: String, classLoader: ClassLoader): Class<*>? {
        analysisCheckpoint()
        val loaderMap = loadedClassesByLoader.computeIfAbsent(System.identityHashCode(classLoader)) {
            ConcurrentHashMap(128)
        }
        val cached = loaderMap[className]
        if (cached != null) {
            return if (cached === MISSING_CLASS_SENTINEL) null else cached as Class<*>
        }
        val loaded = runCatching { Class.forName(className, false, classLoader) }.getOrNull()
        loaderMap[className] = loaded ?: MISSING_CLASS_SENTINEL
        return loaded
    }

    /**
     * Existing reflective classpath files for ClassLoader + package enumeration, memoized per
     * provider instance. Key depends strictly on `(classpathEntries, androidJar, androidDex)` —
     * process environment and per-document class/import lists do not affect classpath files.
     */
    fun reflectiveClasspathFiles(configuration: JvmWorkspaceConfiguration): List<File> {
        val cacheKey = reflectiveClasspathCacheKey(configuration)
        reflectiveClasspathFilesCache[cacheKey]?.let { return it }
        val resolved = resolveReflectiveClasspathFiles(configuration)
        return reflectiveClasspathFilesCache.putIfAbsent(cacheKey, resolved) ?: resolved
    }

    fun appendClasspathIdentity(builder: StringBuilder, configuration: JvmWorkspaceConfiguration) {
        reflectiveClasspathFiles(configuration).forEach { entry ->
            builder.append(entry.absolutePath)
            builder.append(';')
        }
    }

    /**
     * Unified [URLClassLoader] mounting reflective classpath entries with
     * `parent = configuration.classLoader ?: baseClassLoader`. Shared by both class
     * resolution and package wildcard enumeration so the same classpath never spawns
     * duplicate loaders.
     */
    fun classLoaderFor(configuration: JvmWorkspaceConfiguration): ClassLoader {
        val parent = configuration.classLoader ?: baseClassLoader
        val entries = reflectiveClasspathFiles(configuration)
        if (entries.isEmpty()) return parent
        val cacheKey = classLoaderCacheKey("classpath", parent, entries)
        classLoaderCache[cacheKey]?.let { return it }
        val urls = entries.map { it.toURI().toURL() }.toTypedArray()
        val loader = URLClassLoader(urls, parent)
        return classLoaderCache.putIfAbsent(cacheKey, loader) ?: loader
    }

    /**
     * Cached loader for prefixed import targets (`/path/to.jar:com.example.Foo`),
     * keyed by `(parent identity, entry path)`.
     */
    fun cachedImportTargetClassLoader(entry: File, parent: ClassLoader): ClassLoader? {
        val cacheKey = classLoaderCacheKey("importTarget", parent, listOf(entry))
        classLoaderCache[cacheKey]?.let { return it }
        val loader = runCatching { URLClassLoader(arrayOf(entry.toURI().toURL()), parent) }.getOrNull()
            ?: return null
        return classLoaderCache.putIfAbsent(cacheKey, loader) ?: loader
    }

    /**
     * Enumerate top-level class binary names under [packageName] from classloader resources,
     * JRT modules, and reflective classpath entries.
     */
    fun resolveWildcardImports(
        packageName: String,
        classLoader: ClassLoader,
        configuration: JvmWorkspaceConfiguration
    ): List<String> {
        if (packageName.isBlank()) {
            return emptyList()
        }
        val cacheKey = buildString {
            append(packageName)
            append('#')
            appendClasspathIdentity(this, configuration)
        }
        wildcardClassNameCache[cacheKey]?.let { return it }
        val path = packageName.replace('.', '/')
        val classNames = linkedSetOf<String>()
        val seenJarPaths = hashSetOf<String>()
        val resources = runCatching { classLoader.getResources(path) }.getOrNull()
        if (resources != null) {
            while (resources.hasMoreElements()) {
                analysisCheckpoint()
                val url = resources.nextElement()
                when (url.protocol) {
                    "file" -> collectClassesFromDirectory(url.path, packageName, classNames)
                    "jar" -> collectClassesFromJar(url, path, classNames, seenJarPaths)
                    "jrt" -> collectClassesFromJrt(path, classNames)
                }
            }
        }
        collectClassesFromJrt(path, classNames)
        reflectiveClasspathFiles(configuration).forEach { entry ->
            collectClassesFromClasspathEntry(entry, path, packageName, classNames, seenJarPaths)
        }
        val resolved = classNames
            .asSequence()
            .filter { binaryName -> isTopLevelPackageBinaryName(binaryName, packageName) }
            .sorted()
            .toList()
        return wildcardClassNameCache.putIfAbsent(cacheKey, resolved) ?: resolved
    }

    /**
     * Load public top-level classes belonging directly to [packageName].
     */
    fun resolvedPackageClasses(
        packageName: String,
        classLoader: ClassLoader,
        configuration: JvmWorkspaceConfiguration
    ): List<Class<*>> {
        if (packageName.isBlank()) {
            return emptyList()
        }
        val cacheKey = buildString {
            append(packageName)
            append('#')
            append(System.identityHashCode(classLoader))
            append('#')
            appendClasspathIdentity(this, configuration)
        }
        resolvedPackageClassesCache[cacheKey]?.let { return it }
        val reflectiveLoader = classLoaderFor(configuration)
        val resolved = resolveWildcardImports(packageName, classLoader, configuration)
            .mapNotNull { className ->
                loadClassOrNull(className, classLoader)
                    ?: if (reflectiveLoader !== classLoader) loadClassOrNull(className, reflectiveLoader) else null
            }
            .filter(::isTopLevelPackageMemberClass)
            .filter { clazz ->
                val ownerPackage = clazz.name.substringBeforeLast('.', missingDelimiterValue = "")
                ownerPackage == packageName
            }
            .distinctBy { it.name }
            .sortedBy { it.simpleName }
        return resolvedPackageClassesCache.putIfAbsent(cacheKey, resolved) ?: resolved
    }

    private fun isTopLevelPackageMemberClass(clazz: Class<*>): Boolean =
        Modifier.isPublic(clazz.modifiers) && !clazz.isArray && !clazz.isAnonymousClass &&
            !clazz.isLocalClass && !clazz.isSynthetic && clazz.enclosingClass == null &&
            clazz.declaringClass == null && '$' !in clazz.name && clazz.simpleName.isNotEmpty()

    private fun isTopLevelPackageBinaryName(binaryName: String, packageName: String): Boolean {
        if (binaryName.isBlank() || '$' in binaryName) {
            return false
        }
        val lastDot = binaryName.lastIndexOf('.')
        if (lastDot <= 0 || lastDot == binaryName.lastIndex) {
            return false
        }
        val simpleName = binaryName.substring(lastDot + 1)
        return binaryName.substring(0, lastDot) == packageName &&
            simpleName != "package-info" && simpleName != "module-info"
    }

    private fun collectClassesFromDirectory(directoryPath: String, packageName: String, output: MutableSet<String>) {
        val root = runCatching { Paths.get(URI.create("file:$directoryPath")) }
            .recoverCatching { Paths.get(directoryPath) }
            .getOrNull()
            ?.takeIf { Files.isDirectory(it) }
            ?: return
        collectTopLevelClassFiles(root, packageName, output)
    }

    private fun collectTopLevelClassFiles(
        directory: Path,
        dottedPackage: String,
        output: MutableSet<String>
    ) {
        runCatching {
            Files.list(directory).use { entries ->
                entries
                    .filter { entry -> Files.isRegularFile(entry) && entry.fileName.toString().endsWith(".class") }
                    .forEach { entry ->
                        val fileName = entry.fileName.toString().removeSuffix(".class")
                        if ('$' !in fileName && fileName.isNotEmpty()) {
                            output += "$dottedPackage.$fileName"
                        }
                    }
            }
        }
    }

    private fun collectClassesFromClasspathEntry(
        entry: File,
        packagePath: String,
        packageName: String,
        output: MutableSet<String>,
        seenJarPaths: MutableSet<String>
    ) {
        when {
            entry.isDirectory -> collectClassesFromDirectory(
                entry.toPath().resolve(packagePath).toString(),
                packageName,
                output
            )
            entry.isFile && entry.extension.equals("jar", ignoreCase = true) -> {
                if (seenJarPaths.add(entry.absolutePath)) {
                    collectClassesFromJarFile(entry, packagePath, output)
                }
            }
        }
    }

    private fun collectClassesFromJar(
        url: URL,
        packagePath: String,
        output: MutableSet<String>,
        seenJarPaths: MutableSet<String>
    ) {
        val jarPath = jarFilePathFromUrl(url)
        if (jarPath != null) {
            val file = File(jarPath)
            if (seenJarPaths.add(file.absolutePath)) {
                collectClassesFromJarFile(file, packagePath, output)
            }
            return
        }
        val connection = runCatching { url.openConnection() as JarURLConnection }.getOrNull() ?: return
        val jarFile = runCatching { connection.jarFile }.getOrNull() ?: return
        output += indexJarPackageClasses(jarFile)[packagePath].orEmpty()
    }

    private fun jarFilePathFromUrl(url: URL): String? {
        return runCatching {
            val rawFile = url.file
            val bangIdx = rawFile.indexOf('!')
            if (bangIdx > 0) {
                val jarPart = rawFile.substring(0, bangIdx)
                val fileUri = if (jarPart.startsWith("file:")) jarPart else "file:$jarPart"
                val fastPath = Paths.get(URI.create(fileUri)).toFile().path
                if (fastPath.isNotBlank() && File(fastPath).isFile) {
                    return fastPath
                }
            }
            val fileUrl = (url.openConnection() as? JarURLConnection)?.jarFileURL
            if (fileUrl != null && fileUrl.protocol == "file") {
                Paths.get(fileUrl.toURI()).toFile().path
            } else {
                null
            }
        }.getOrNull()?.takeIf { path -> path.isNotBlank() && File(path).isFile }
    }

    private fun collectClassesFromJarFile(file: File, packagePath: String, output: MutableSet<String>) {
        if (!file.isFile) {
            return
        }
        runCatching {
            val key = "${file.absolutePath}#${file.lastModified()}#${file.length()}"
            val cached = jarPackageClassNamesCache[key]
            val packages = cached ?: ZipFile(file).use { zip ->
                indexJarPackageClasses(zip).also { jarPackageClassNamesCache.putIfAbsent(key, it) }
            }
            output += packages[packagePath].orEmpty()
        }.onFailure {
            if (it is CancellationException) throw it
        }
    }

    private fun indexJarPackageClasses(jar: ZipFile): Map<String, List<String>> {
        val packages = HashMap<String, MutableList<String>>(512)
        val entries = jar.entries()
        var visited = 0
        while (entries.hasMoreElements()) {
            if (visited++ and 63 == 0) analysisCheckpoint()
            val entryName = entries.nextElement().name
            val len = entryName.length
            if (len <= 6 || !entryName.endsWith(".class")) continue
            val lastSlash = entryName.lastIndexOf('/', len - 7)
            if (entryName.indexOf('$', lastSlash + 1) >= 0) continue
            val baseName = entryName.substring(0, len - 6)
            val packagePath = if (lastSlash >= 0) baseName.substring(0, lastSlash) else ""
            packages.getOrPut(packagePath) { ArrayList() }.add(baseName.replace('/', '.'))
        }
        return packages
    }

    private fun collectClassesFromJrt(packagePath: String, output: MutableSet<String>) {
        if (!jrtModulesFileSystemAvailable) {
            return
        }
        jrtPackageClassesCache[packagePath]?.let { cached ->
            output += cached
            return
        }
        // Fast O(1) package-to-boot-module lookup avoids scanning all ~70 JRT modules for
        // non-JDK packages such as `android.*`, `com.*`, or Lua workspace module names.
        val indexedModules = jrtModulesByPackagePath
        if (indexedModules != null) {
            val moduleNames = indexedModules[packagePath]
            if (moduleNames.isNullOrEmpty()) {
                jrtPackageClassesCache.putIfAbsent(packagePath, emptyList())
                return
            }
            val root = runCatching { Paths.get(URI.create("jrt:/modules")) }.getOrNull() ?: return
            val found = linkedSetOf<String>()
            val dottedPackage = packagePath.replace('/', '.')
            for (moduleName in moduleNames) {
                val packageDir = root.resolve(moduleName).resolve(packagePath)
                if (Files.isDirectory(packageDir)) {
                    collectTopLevelClassFiles(packageDir, dottedPackage, found)
                }
            }
            val resolved = found.toList()
            jrtPackageClassesCache.putIfAbsent(packagePath, resolved)
            output += resolved
            return
        }
        val root = runCatching { Paths.get(URI.create("jrt:/modules")) }.getOrNull() ?: return
        if (!Files.isDirectory(root)) {
            return
        }
        val found = linkedSetOf<String>()
        val walk = runCatching {
            Files.list(root).use { modules ->
                modules.forEach { module ->
                    val packageDir = module.resolve(packagePath)
                    if (!Files.isDirectory(packageDir)) {
                        return@forEach
                    }
                    collectTopLevelClassFiles(packageDir, packagePath.replace('/', '.'), found)
                }
            }
        }
        val resolved = found.toList()
        if (walk.isSuccess) {
            jrtPackageClassesCache.putIfAbsent(packagePath, resolved)
        }
        output += resolved
    }

    private fun reflectiveClasspathCacheKey(configuration: JvmWorkspaceConfiguration): String {
        return buildString {
            configuration.classpathEntries.forEach { append(it).append(';') }
            append('#')
            append(configuration.androidJar.orEmpty())
            append('#')
            append(configuration.androidDex.orEmpty())
        }
    }

    private fun resolveReflectiveClasspathFiles(configuration: JvmWorkspaceConfiguration): List<File> =
        buildList {
            companionRuntimeJarRef?.let(::add)
            configuration.reflectionClasspathEntriesFast().map(::File).filterTo(this) { entry ->
                entry.isDirectory || entry.isFile && entry.extension.equals("jar", ignoreCase = true)
            }
        }.distinctBy(File::getAbsolutePath)

    private fun classLoaderCacheKey(kind: String, parent: ClassLoader, entries: List<File>): String {
        return buildString {
            append(kind)
            append('#')
            append(System.identityHashCode(parent))
            append('#')
            entries.forEach { entry ->
                append(entry.absolutePath)
                append(';')
            }
        }
    }

    companion object {
        private val MISSING_CLASS_SENTINEL = Any()

        /**
         * Process-wide JAR package index cache keyed by `(absolutePath, lastModified, length)`.
         * Shared across provider instances so `android.jar` zip central directory is indexed once.
         */
        private val jarPackageClassNamesCache = ConcurrentHashMap<String, Map<String, List<String>>>()

        private val jrtModulesFileSystemAvailable: Boolean by lazy {
            runCatching {
                FileSystems.getFileSystem(URI.create("jrt:/modules")).isOpen
            }.getOrDefault(false)
        }

        /**
         * Process-wide O(1) package-path -> JDK boot module names index built once from
         * `java.lang.ModuleLayer.boot()` via reflection so this file stays compatible with
         * Android `android.jar` (which does not declare JPMS `ModuleLayer` / `Module`).
         * Returns null if the runtime lacks JPMS boot modules.
         */
        private val jrtModulesByPackagePath: Map<String, List<String>>? by lazy {
            runCatching {
                val moduleLayerClass = Class.forName("java.lang.ModuleLayer")
                val bootLayer = moduleLayerClass.getMethod("boot").invoke(null) ?: return@runCatching null
                val modules = moduleLayerClass.getMethod("modules").invoke(bootLayer) as? Iterable<*>
                    ?: return@runCatching null
                val moduleClass = Class.forName("java.lang.Module")
                val getName = moduleClass.getMethod("getName")
                val getPackages = moduleClass.getMethod("getPackages")
                val map = HashMap<String, MutableList<String>>(2048)
                for (module in modules) {
                    if (module == null) continue
                    val moduleName = getName.invoke(module) as? String ?: continue
                    val packages = getPackages.invoke(module) as? Iterable<*> ?: continue
                    for (pkg in packages) {
                        val pkgName = pkg as? String ?: continue
                        map.getOrPut(pkgName.replace('.', '/')) { mutableListOf() }.add(moduleName)
                    }
                }
                map.takeIf { it.isNotEmpty() }
            }.getOrNull()
        }

        private const val MAX_JRT_PACKAGE_ENTRIES = 256
        private val jrtPackageClassesCache = ConcurrentBoundedCache<String, List<String>>(MAX_JRT_PACKAGE_ENTRIES)

        /**
         * Process-wide single extraction of the bundled Android-Lua runtime jar.
         */
        val companionRuntimeJarRef: File? by lazy {
            runCatching {
                val resource = JvmClassModuleProvider::class.java
                    .getResourceAsStream("/io/github/dingyi222666/luaparser/interop/jvm/androlua-runtime.jar")
                    ?: return@lazy null
                val target = Files.createTempFile("androlua-runtime", ".jar")
                resource.use { input ->
                    Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
                }
                val file = target.toFile().takeIf { it.isFile && it.length() > 0 }
                file?.deleteOnExit()
                file
            }.getOrNull()
        }
    }
}
