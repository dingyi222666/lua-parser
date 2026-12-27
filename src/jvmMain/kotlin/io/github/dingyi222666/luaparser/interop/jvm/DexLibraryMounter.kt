package io.github.dingyi222666.luaparser.interop.jvm

import io.github.dingyi222666.luaparser.interop.dex.DexClass
import io.github.dingyi222666.luaparser.interop.dex.DexFile
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

/**
 * Process-wide mounter for dex library files (`.dex`, and `.apk` via its bundled
 * `classes*.dex` zip entries) behind the workspace JVM provider.
 *
 * Mounts libraries lazily via [DexFile.open] (O(T + C) integer validation & indexing
 * with zero upfront string decoding) and caches mounted [DexLibrary] instances per
 * `(absolutePath, lastModified, length)` in a lock-free-read bounded cache.
 */
object DexLibraryMounter {

    /** File extensions carrying a dex payload this mounter can load. */
    val MOUNTABLE_EXTENSIONS: Set<String> = setOf("dex", "apk")

    /** Optimized dex artifacts that remain unsupported (diagnostic path only). */
    val ODEX_LIKE_EXTENSIONS: Set<String> = setOf("odex", "vdex")

    /**
     * Lua std module names a dex class simple-name ALIAS must never resolve bare
     * (`bindClass("string")` must not land on a dex class named `string`); shared
     * verbatim by [JvmClassModuleProvider] and [DexClassModelAdapter.moduleSimpleNameForBinaryName].
     */
    internal val LUA_STD_MODULE_NAMES: Set<String> = setOf(
        "bit32", "coroutine", "debug", "io", "math", "os", "package", "string", "table", "utf8"
    )

    private const val MAX_CACHED_LIBRARIES = 8
    private val APK_DEX_ENTRY_REGEX = Regex("classes\\d*\\.dex")

    private val libraryCache = ConcurrentBoundedCache<String, DexLibrary>(MAX_CACHED_LIBRARIES)
    private val mounting = ConcurrentHashMap<String, CompletableFuture<DexLibrary?>>()

    /** Monotonic count of newly-mounted libraries; part of target-memo cache keys. */
    val mountEpoch = AtomicLong()

    /** True when [file] is an existing, readable dex/apk library this mounter can load. */
    fun isMountableDexLibrary(file: File): Boolean {
        return file.isFile && file.extension.lowercase() in MOUNTABLE_EXTENSIONS
    }

    /**
     * Lazily mounted, cached view of [file], or null when the file is missing, is not a
     * mountable dex/apk library, or declares zero classes.
     */
    fun libraryFor(file: File): DexLibrary? {
        if (!isMountableDexLibrary(file)) {
            return null
        }
        val identity = cacheIdentity(file)
        libraryCache[identity]?.let { return it }
        val pending = CompletableFuture<DexLibrary?>()
        mounting.putIfAbsent(identity, pending)?.let { return it.join() }
        try {
            libraryCache[identity]?.let { pending.complete(it); return it }
            val dexFiles = readDexFiles(file)
            val library = if (dexFiles.isEmpty()) null else DexLibrary.fromDexFiles(file, identity, dexFiles)
            if (library != null) {
                libraryCache[identity] = library
                mountEpoch.incrementAndGet()
            }
            pending.complete(library)
            return library
        } catch (failure: Throwable) {
            pending.completeExceptionally(failure)
            throw failure
        } finally {
            mounting.remove(identity, pending)
        }
    }

    private fun cacheIdentity(file: File): String {
        return "${file.absolutePath}#${file.lastModified()}#${file.length()}"
    }

    /**
     * Opens raw dex files for [file]: `.dex` opens bytes directly via [DexFile.open];
     * `.apk` opens the zip and loads every `classes<N>.dex` entry in name order.
     */
    private fun readDexFiles(file: File): List<DexFile> = runCatching {
        when (file.extension.lowercase()) {
            "apk" -> ZipFile(file).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory && APK_DEX_ENTRY_REGEX.matches(it.name.substringAfterLast('/')) }
                    .sortedBy { it.name }
                    .mapNotNull { entry -> DexFile.open(zip.getInputStream(entry).readBytes()) }
                    .filter { it.classCount > 0 }
                    .toList()
            }
            else -> listOfNotNull(DexFile.open(file.readBytes())?.takeIf { it.classCount > 0 })
        }
    }.getOrDefault(emptyList())

    /**
     * A mounted dex library backed either by lazy [DexFile] instances (normal mount path)
     * or by an explicit [List] of [DexClass] (test constructor).
     *
     * Name lookups, nested-child queries, and per-class [ModuleType] / [JavaClassType]
     * caches are lock-free on the read path and decode classes strictly on demand.
     */
    class DexLibrary private constructor(
        val source: File,
        val cacheIdentity: String,
        internal val dexFiles: List<DexFile>,
        private val eagerClasses: List<DexClass>?
    ) {
        internal constructor(
            source: File,
            cacheIdentity: String,
            classes: List<DexClass>
        ) : this(source, cacheIdentity, emptyList(), classes)

        internal companion object {
            fun fromDexFiles(
                source: File,
                cacheIdentity: String,
                dexFiles: List<DexFile>
            ): DexLibrary = DexLibrary(source, cacheIdentity, dexFiles, null)
        }

        /**
         * All decoded classes in this library. Computed lazily when backed by [DexFile]
         * so targeted class lookups never decode the entire dex catalog.
         */
        val classes: List<DexClass> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            eagerClasses ?: dexFiles
                .asSequence()
                .flatMap { it.decodeAllClasses().asSequence() }
                .distinctBy(DexClass::binaryName)
                .toList()
        }

        private val lazyClassBinaryNames: List<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (eagerClasses != null) {
                eagerClasses.map(DexClass::binaryName)
            } else if (dexFiles.size == 1) {
                dexFiles[0].classBinaryNames()
            } else {
                dexFiles.asSequence().flatMap { it.classBinaryNames().asSequence() }.distinct().toList()
            }
        }

        // Eager-mode indexes (only allocated when constructed with explicit List<DexClass>).
        private val eagerBySlashBinaryName: Map<String, DexClass> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            eagerClasses?.associateBy(DexClass::binaryName).orEmpty()
        }
        private val eagerByCanonicalName: Map<String, List<DexClass>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            eagerClasses?.groupBy { it.binaryName.replace('/', '.').replace('$', '.') }.orEmpty()
        }
        private val eagerBySimpleAlias: Map<String, List<DexClass>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            eagerClasses?.groupBy { it.binaryName.substringAfterLast('/').substringAfterLast('$') }.orEmpty()
        }
        private val eagerDirectChildren: Map<String, List<String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val list = eagerClasses ?: return@lazy emptyMap()
            val grouped = HashMap<String, MutableList<String>>()
            for (cls in list) {
                val dollar = cls.binaryName.lastIndexOf('$')
                if (dollar > 0) {
                    grouped.getOrPut(cls.binaryName.substring(0, dollar)) { mutableListOf() }.add(cls.binaryName)
                }
            }
            grouped
        }

        /**
         * Unified [DexClassResolver] owned by this library revision: [DexClassModelAdapter]
         * reads/writes directly into [moduleTypes], [classTypes], and [referenceTypes]
         * without a duplicate `DexLibrary.moduleTypeCache`.
         */
        internal val classResolver: DexClassResolver = object : DexClassResolver {
            // Large mounted DEX catalogs (android.dex, classes.dex) match JvmReflectionTypeAdapter's
            // on-demand hydration model: superClass/interfaces still resolve eagerly while member
            // field/return references stay lightweight shells hydrated via resolveImportTarget.
            override val eagerMemberReferences: Boolean =
                eagerClasses != null || dexFiles.sumOf(DexFile::classCount) <= 128
            override val referenceTypes = ConcurrentHashMap<String, JavaClassType>()
            override val classTypes = ConcurrentBoundedCache<Any, JavaClassType>(512)
            override val moduleTypes = ConcurrentBoundedCache<Any, ModuleType>(512)

            override fun findClass(binaryName: String): DexClass? = classForBinaryName(binaryName)

            override fun directChildBinaryNames(parentSlashBinaryName: String): List<String> =
                this@DexLibrary.directChildBinaryNames(parentSlashBinaryName)

            override fun cacheKeyFor(cls: DexClass): Any = cls.binaryName
        }

        /**
         * Returns all declared class binary names (slash form) without decoding fields/methods.
         */
        fun classBinaryNames(): List<String> = lazyClassBinaryNames

        /**
         * Returns direct `$` child binary names for [parentSlashBinaryName] in O(log T + k).
         */
        internal fun directChildBinaryNames(parentSlashBinaryName: String): List<String> {
            if (eagerClasses != null) {
                return eagerDirectChildren[parentSlashBinaryName].orEmpty()
            }
            if (dexFiles.size == 1) {
                return dexFiles[0].directChildBinaryNames(parentSlashBinaryName)
            }
            val result = linkedSetOf<String>()
            for (dexFile in dexFiles) {
                result.addAll(dexFile.directChildBinaryNames(parentSlashBinaryName))
            }
            return if (result.isEmpty()) emptyList() else result.toList()
        }

        /**
         * Resolve a target against this library:
         * - slash binary name (`com/foo/Bar`)
         * - dotted binary name (`com.foo.Bar`)
         * - binary `$` names (`com.foo.Outer$Inner`)
         * - AndroLua underscore aliases (`com.foo.Outer_Inner`)
         * - canonical dotted nested names (`com.foo.Outer.Inner` -> `com/foo/Outer$Inner`)
         */
        fun classForTarget(target: String): DexClass? {
            val trimmed = target.trim()
            if (trimmed.isEmpty()) {
                return null
            }
            if (eagerClasses != null) {
                eagerBySlashBinaryName[trimmed]?.let { return it }
                eagerBySlashBinaryName[trimmed.replace('.', '/')]?.let { return it }
                if ('_' in trimmed) {
                    eagerBySlashBinaryName[trimmed.replace('_', '$').replace('.', '/')]?.let { return it }
                }
                return eagerByCanonicalName[trimmed.replace('/', '.')]?.singleOrNull()
            }
            // Lazy DexFile path: O(log T) zero-allocation probes
            classForBinaryName(trimmed)?.let { return it }
            val slashed = if ('.' in trimmed) trimmed.replace('.', '/') else trimmed
            if (slashed != trimmed) {
                classForBinaryName(slashed)?.let { return it }
            }
            if ('_' in trimmed) {
                classForBinaryName(trimmed.replace('_', '$').replace('.', '/'))?.let { return it }
            }
            return resolveCanonicalNestedLazy(slashed)
        }

        /**
         * Resolves canonical nested names (`a/b/Outer/Inner` -> `a/b/Outer$Inner`) lazily by
         * probing each suffix `/` -> `$` boundary. Preserves `singleOrNull()` ambiguity semantics.
         */
        private fun resolveCanonicalNestedLazy(slashed: String): DexClass? {
            var sep = slashed.lastIndexOf('/')
            if (sep <= 0) return null
            var candidate = slashed
            var matchFile: DexFile? = null
            var matchClassDefIdx = DexFile.NOT_FOUND
            var matchBinaryName: String? = null
            while (sep > 0) {
                candidate = candidate.substring(0, sep) + '$' + candidate.substring(sep + 1)
                for (dexFile in dexFiles) {
                    val classDefIdx = dexFile.findClassDefIndex(candidate)
                    if (classDefIdx >= 0) {
                        if (matchBinaryName == null) {
                            matchFile = dexFile
                            matchClassDefIdx = classDefIdx
                            matchBinaryName = candidate
                        } else if (matchBinaryName != candidate) {
                            // Two distinct classes share the same canonical name -> ambiguous.
                            return null
                        }
                        break
                    }
                }
                sep = candidate.lastIndexOf('/', sep - 1)
            }
            return if (matchFile != null && matchClassDefIdx >= 0) {
                matchFile.decodeClass(matchClassDefIdx)
            } else {
                null
            }
        }

        /**
         * Simple-name alias resolution (bare `Greeter` after `import "libs/classes.dex"`).
         * Ambiguous aliases and Lua std module names never resolve bare.
         */
        fun classForSimpleAlias(simple: String): DexClass? {
            val trimmed = simple.trim()
            if (trimmed.isEmpty() || trimmed in LUA_STD_MODULE_NAMES) {
                return null
            }
            if ('.' in trimmed || '/' in trimmed || '$' in trimmed) {
                return null
            }
            if (eagerClasses != null) {
                return eagerBySimpleAlias[trimmed]?.singleOrNull()
            }
            if (dexFiles.size == 1) {
                return dexFiles[0].classForSimpleAlias(trimmed)
            }
            var winnerFile: DexFile? = null
            var winnerIdx = DexFile.NOT_FOUND
            var winnerBinaryName: String? = null
            for (dexFile in dexFiles) {
                val idx = dexFile.findClassDefBySimpleAlias(trimmed)
                if (idx == DexFile.AMBIGUOUS_CLASS_DEF) {
                    return null
                }
                if (idx >= 0) {
                    val binaryName = dexFile.classBinaryNameAt(idx) ?: continue
                    if (winnerBinaryName == null) {
                        winnerFile = dexFile
                        winnerIdx = idx
                        winnerBinaryName = binaryName
                    } else if (winnerBinaryName != binaryName) {
                        return null
                    }
                }
            }
            return if (winnerFile != null && winnerIdx >= 0) winnerFile.decodeClass(winnerIdx) else null
        }

        /** Exactly one class for [binaryName] (slash form), or null. */
        fun classForBinaryName(binaryName: String): DexClass? {
            if (eagerClasses != null) {
                return eagerBySlashBinaryName[binaryName]
            }
            for (dexFile in dexFiles) {
                dexFile.findClassBySlashBinaryName(binaryName)?.let { return it }
            }
            return null
        }

        /**
         * Adapter-built module table for [cls], cached per library instance inside
         * the unified [classResolver].
         */
        fun moduleTypeFor(cls: DexClass): ModuleType {
            return DexClassModelAdapter.toModuleType(cls, classResolver)
        }
    }
}
