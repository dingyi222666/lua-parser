package io.github.dingyi222666.luaparser.interop.jvm

import io.github.dingyi222666.luaparser.interop.dex.DexClass
import io.github.dingyi222666.luaparser.semantic.api.SymbolKind
import io.github.dingyi222666.luaparser.semantic.types.model.CallableType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceMemberType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaMemberKind
import io.github.dingyi222666.luaparser.semantic.types.model.JavaTypeName
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import io.github.dingyi222666.luaparser.semantic.workspace.ModuleExportSurface
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspacePublicFingerprint
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
import io.github.dingyi222666.luaparser.semantic.workspace.workspaceFingerprintHash
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Builds and caches [WorkspaceSnapshot.FileSnapshot] providers for reflected JVM classes,
 * JVM packages, DEX classes, and DEX libraries.
 *
 * All caches are thread-safe (`ConcurrentHashMap` / lock-free-read [ConcurrentBoundedCache]).
 * Export sorting runs in a single pass without `joinToString("/")` comparator allocations.
 */
internal class JvmProviderSnapshotBuilder(
    private val classpathEnumerator: JvmClasspathEnumerator,
    private val reflectionTypeAdapter: JvmReflectionTypeAdapter,
    private val analysisCheckpoint: () -> Unit
) {
    private val fullJvmClassProviderCache =
        ConcurrentHashMap<Class<*>, Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>>()
    private val shallowJvmClassProviderCache =
        ConcurrentHashMap<Class<*>, Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>>()
    private val fullClassProviderCache =
        ConcurrentHashMap<String, Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>>()
    private val shallowClassProviderCache =
        ConcurrentHashMap<String, Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>>()
    private val packageProviderCache =
        ConcurrentHashMap<String, Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>>()
    private val packageMemberProvidersCache =
        ConcurrentHashMap<String, Map<VirtualPath, WorkspaceSnapshot.FileSnapshot>>()

    fun providerForClass(
        clazz: Class<*>,
        deferMembers: Boolean
    ): Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>? {
        if (!deferMembers) analysisCheckpoint()
        fullJvmClassProviderCache[clazz]?.let { return it }
        if (deferMembers) shallowJvmClassProviderCache[clazz]?.let { return it }
        val moduleType = if (deferMembers) {
            reflectionTypeAdapter.reflectMetadataOrNull(clazz) { reflectionTypeAdapter.shallowModuleTypeFor(clazz) }
        } else {
            reflectionTypeAdapter.moduleTypeFor(clazz)
        } ?: return null
        val provider = moduleProviderSnapshot(
            providerPath = VirtualPath.of("__jvm__/classes/${clazz.name.replace('.', '/')}.lua"),
            providerKind = "class",
            claimName = clazz.name,
            providedModuleNames = reflectionTypeAdapter.reflectedClassProviderModuleNames(clazz),
            moduleType = moduleType
        )
        if (!deferMembers) fullJvmClassProviderCache[clazz] = provider
        shallowJvmClassProviderCache[clazz] = provider
        return provider
    }

    fun providerForDexClass(
        library: DexLibraryMounter.DexLibrary,
        cls: DexClass,
        deferMembers: Boolean = false
    ): Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val processKey = "dex#${library.cacheIdentity}#${cls.binaryName}#$deferMembers"
        dexProviderSnapshotCache[processKey]?.let { return it }
        val cacheKey = "dex#${library.cacheIdentity}#${cls.binaryName}"
        fullClassProviderCache[cacheKey]?.let { return it }
        if (deferMembers) shallowClassProviderCache[cacheKey]?.let { return it }
        val moduleType = if (deferMembers) DexClassModelAdapter.shellModuleType(cls) else library.moduleTypeFor(cls)
        val provider = moduleProviderSnapshot(
            providerPath = VirtualPath.of("__jvm__/classes/${cls.binaryName}.lua"),
            providerKind = "dex class",
            claimName = cls.binaryName.replace('/', '.'),
            providedModuleNames = linkedSetOf(moduleType.moduleName),
            moduleType = moduleType
        )
        dexProviderSnapshotCache[processKey] = provider
        if (!deferMembers) fullClassProviderCache[cacheKey] = provider
        shallowClassProviderCache[cacheKey] = provider
        return provider
    }

    /**
     * Deferred shell provider for a dex class built purely from its slash [binaryName],
     * avoiding decoding its `class_data_item` (fields/methods) when mounting catalogs.
     */
    fun deferredProviderForDexBinaryName(
        library: DexLibraryMounter.DexLibrary,
        binaryName: String
    ): Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val processKey = "dex#${library.cacheIdentity}#$binaryName#true"
        dexProviderSnapshotCache[processKey]?.let { return it }
        val cacheKey = "dex#${library.cacheIdentity}#$binaryName"
        fullClassProviderCache[cacheKey]?.let { return it }
        shallowClassProviderCache[cacheKey]?.let { return it }
        val moduleType = DexClassModelAdapter.shellModuleTypeForBinaryName(binaryName)
        val provider = moduleProviderSnapshot(
            providerPath = VirtualPath.of("__jvm__/classes/$binaryName.lua"),
            providerKind = "dex class",
            claimName = binaryName.replace('/', '.'),
            providedModuleNames = linkedSetOf(moduleType.moduleName),
            moduleType = moduleType
        )
        dexProviderSnapshotCache[processKey] = provider
        shallowClassProviderCache[cacheKey] = provider
        return provider
    }

    fun providerForDexLibrary(
        library: DexLibraryMounter.DexLibrary,
        target: String,
        deferMembers: Boolean
    ): Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val cacheKey = "dexlib#${library.cacheIdentity}#$target#$deferMembers"
        dexProviderSnapshotCache[cacheKey]?.let { return it }
        packageProviderCache[cacheKey]?.let { return it }
        val moduleAlias = File(target).nameWithoutExtension.ifBlank { target }
        val members = linkedMapOf<String, Type>()
        if (deferMembers) {
            // Build deferred catalog from class binary names alone without decoding fields/methods.
            library.classBinaryNames().sorted().forEach { binaryName ->
                val simpleName = binaryName.substringAfterLast('/')
                if (simpleName.isEmpty() || simpleName in members) return@forEach
                members[simpleName] = DexClassModelAdapter.shellModuleTypeForBinaryName(binaryName)
            }
        } else {
            library.classes.sortedBy(DexClass::binaryName).forEach { cls ->
                val simpleName = cls.binaryName.substringAfterLast('/')
                if (simpleName.isEmpty() || simpleName in members) return@forEach
                members[simpleName] = library.moduleTypeFor(cls)
            }
        }
        val moduleType = ModuleType(
            moduleName = moduleAlias,
            fields = members.toSortedMap(),
            indexSignature = ModuleType.IndexSignature(PrimitiveType.STRING, UnknownType)
        )
        val provider = moduleProviderSnapshot(
            providerPath = VirtualPath.of("__jvm__/dex/$target.lua"),
            providerKind = "dex library",
            claimName = target,
            providedModuleNames = linkedSetOf(moduleAlias),
            moduleType = moduleType
        )
        packageProviderCache[cacheKey] = provider
        dexProviderSnapshotCache[cacheKey] = provider
        return provider
    }

    fun packageProviderFor(
        packageName: String,
        configuration: JvmWorkspaceConfiguration,
        classLoader: ClassLoader
    ): Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>? {
        val cacheKey = buildString {
            append(packageName)
            append('#')
            append(System.identityHashCode(classLoader))
            append('#')
            classpathEnumerator.appendClasspathIdentity(this, configuration)
        }
        packageProviderCache[cacheKey]?.let { return it }
        val moduleType = if (reflectionTypeAdapter.deferPackageMemberReflection) {
            val classNames = classpathEnumerator.resolveWildcardImports(packageName, classLoader, configuration)
            if (classNames.isEmpty()) {
                return null
            }
            deferredPackageModuleTypeFor(packageName, classNames)
        } else {
            val classes = classpathEnumerator.resolvedPackageClasses(packageName, classLoader, configuration)
            if (classes.isEmpty()) {
                return null
            }
            reflectionTypeAdapter.packageModuleTypeFor(packageName, classes)
        }
        val provider = moduleProviderSnapshot(
            providerPath = VirtualPath.of("__jvm__/packages/${packageName.replace('.', '/')}.lua"),
            providerKind = "package",
            claimName = packageName,
            providedModuleNames = linkedSetOf(moduleType.moduleName),
            moduleType = moduleType
        )
        return packageProviderCache.putIfAbsent(cacheKey, provider) ?: provider
    }

    fun packageMemberProvidersFor(
        packageName: String,
        configuration: JvmWorkspaceConfiguration,
        classLoader: ClassLoader
    ): Map<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val cacheKey = buildString {
            append(packageName)
            append('#')
            append(System.identityHashCode(classLoader))
            append('#')
            classpathEnumerator.appendClasspathIdentity(this, configuration)
        }
        packageMemberProvidersCache[cacheKey]?.let { return it }
        val built = if (reflectionTypeAdapter.deferPackageMemberReflection) {
            val classNames = classpathEnumerator.resolveWildcardImports(packageName, classLoader, configuration)
            if (classNames.isEmpty()) {
                return packageMemberProvidersCache.putIfAbsent(cacheKey, emptyMap()) ?: emptyMap()
            }
            val map = LinkedHashMap<VirtualPath, WorkspaceSnapshot.FileSnapshot>(classNames.size * 2)
            classNames.forEachIndexed { index, binaryName ->
                if (index and 63 == 0) analysisCheckpoint()
                val (path, snapshot) = deferredProviderForBinaryName(packageName, binaryName)
                map.putIfAbsent(path, snapshot)
            }
            map
        } else {
            val classes = classpathEnumerator.resolvedPackageClasses(packageName, classLoader, configuration)
            if (classes.isEmpty()) {
                return packageMemberProvidersCache.putIfAbsent(cacheKey, emptyMap()) ?: emptyMap()
            }
            val map = LinkedHashMap<VirtualPath, WorkspaceSnapshot.FileSnapshot>(classes.size * 2)
            for (clazz in classes) {
                analysisCheckpoint()
                providerForClass(clazz, deferMembers = true)?.let { (path, snapshot) ->
                    map.putIfAbsent(path, snapshot)
                }
            }
            map
        }
        return packageMemberProvidersCache.putIfAbsent(cacheKey, built) ?: built
    }

    /**
     * Builds a deferred wildcard package [ModuleType] purely from enumerated binary names,
     * avoiding `Class.forName` loading hundreds of unused framework classes into JVM Metaspace.
     * Any class actually referenced by user code hydrates on demand via `resolveImportTarget`.
     */
    private fun deferredPackageModuleTypeFor(
        packageName: String,
        binaryNames: List<String>
    ): ModuleType {
        val members = LinkedHashMap<String, Type>(binaryNames.size * 2)
        binaryNames.forEachIndexed { index, binaryName ->
            if (index and 63 == 0) analysisCheckpoint()
            val simpleName = binaryName.substringAfterLast('.')
            if (simpleName.isEmpty() || simpleName in members) return@forEachIndexed
            members[simpleName] = deferredShellModuleTypeForBinaryName(packageName, simpleName, binaryName)
        }
        return ModuleType(
            moduleName = packageName,
            fields = members.toSortedMap(),
            indexSignature = ModuleType.IndexSignature(PrimitiveType.STRING, UnknownType)
        )
    }

    private fun deferredShellModuleTypeForBinaryName(
        packageName: String,
        simpleName: String,
        binaryName: String
    ): ModuleType {
        deferredShellModuleCache[binaryName]?.let { return it }
        val javaName = JavaTypeName(
            packageName = packageName,
            simpleNames = listOf(simpleName),
            binaryName = binaryName,
            canonicalName = binaryName
        )
        val built = ModuleType(
            moduleName = simpleName,
            fields = mapOf("__class" to JavaInstanceType(JavaClassType(javaName = javaName)))
        )
        return deferredShellModuleCache.putIfAbsent(binaryName, built) ?: built
    }

    private fun deferredProviderForBinaryName(
        packageName: String,
        binaryName: String
    ): Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        deferredBinaryProviderCache[binaryName]?.let { return it }
        val simpleName = binaryName.substringAfterLast('.')
        val moduleType = deferredShellModuleTypeForBinaryName(packageName, simpleName, binaryName)
        val instanceType = moduleType.fields.getValue("__class")
        val member = memberExport("__class", instanceType, SymbolKind.FIELD, DEFAULT_CLASS_EXPORT_PREFIX)
        val surface = ModuleExportSurface(
            moduleType = moduleType,
            sourceForm = ModuleExportSurface.SourceForm.RETURN_TABLE_LITERAL,
            members = listOf(member)
        )
        val source = "-- reflected JVM class provider for $binaryName\n"
        val fingerprintPayload = StringBuilder(binaryName.length * 2 + 48).apply {
            append(binaryName)
            append('\n')
            append(moduleType.displayName)
            append('\n')
            append(member.kind)
            append(':')
            append(member.name)
            append(':')
            append(instanceType.displayName)
            append('|')
        }
        val provider = VirtualPath.of("__jvm__/classes/${binaryName.replace('.', '/')}.lua") to
            WorkspaceSnapshot.FileSnapshot(
                cacheKey = workspaceFingerprintHash(source),
                moduleExportSurface = surface,
                publicFingerprint = WorkspacePublicFingerprint(
                    providedModuleNames = setOf(simpleName),
                    value = workspaceFingerprintHash(fingerprintPayload)
                )
            )
        return deferredBinaryProviderCache.putIfAbsent(binaryName, provider) ?: provider
    }

    fun moduleProviderSnapshot(
        providerPath: VirtualPath,
        providerKind: String,
        claimName: String,
        providedModuleNames: Set<String>,
        moduleType: ModuleType
    ): Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot> {
        val source = "-- reflected JVM $providerKind provider for $claimName\n"
        val surface = ModuleExportSurface(
            moduleType = moduleType,
            sourceForm = ModuleExportSurface.SourceForm.RETURN_TABLE_LITERAL,
            members = moduleMembers(moduleType)
        )
        analysisCheckpoint()
        val fingerprintPayload = StringBuilder(64 + surface.members.size * 24).apply {
            append(claimName)
            append('\n')
            append(moduleType.displayName)
            append('\n')
            surface.members.forEachIndexed { index, member ->
                if (index % 64 == 0) analysisCheckpoint()
                append(member.kind)
                append(':')
                append(member.name)
                append(':')
                append(member.type.displayName)
                append('|')
            }
        }
        return providerPath to WorkspaceSnapshot.FileSnapshot(
            cacheKey = workspaceFingerprintHash(source),
            moduleExportSurface = surface,
            publicFingerprint = WorkspacePublicFingerprint(
                providedModuleNames = providedModuleNames,
                value = workspaceFingerprintHash(fingerprintPayload)
            )
        )
    }

    fun classMembers(
        type: Type,
        exportPathPrefix: List<String> = DEFAULT_CLASS_EXPORT_PREFIX
    ): List<ModuleExportSurface.MemberExport> {
        val output = mutableListOf<ModuleExportSurface.MemberExport>()
        appendClassMembersRaw(type, exportPathPrefix, output)
        if (output.size > 1) {
            output.sortWith(MEMBER_EXPORT_COMPARATOR)
        }
        return output
    }

    private fun moduleMembers(moduleType: ModuleType): List<ModuleExportSurface.MemberExport> {
        val output = ArrayList<ModuleExportSurface.MemberExport>(moduleType.fields.size + moduleType.methods.size)
        moduleType.fields.forEach { (name, type) ->
            output.add(memberExport(name, type, SymbolKind.FIELD))
            if (name == "__class") {
                appendClassMembersRaw(type, DEFAULT_CLASS_EXPORT_PREFIX, output)
            }
        }
        moduleType.methods.forEach { (name, type) ->
            output.add(memberExport(name, type, SymbolKind.METHOD))
        }
        // Single deterministic sort across all module + __class members (eliminates double-sorting).
        if (output.size > 1) {
            output.sortWith(MEMBER_EXPORT_COMPARATOR)
        }
        return output
    }

    private fun appendClassMembersRaw(
        type: Type,
        exportPathPrefix: List<String>,
        output: MutableList<ModuleExportSurface.MemberExport>
    ) {
        when (type) {
            is JavaInstanceType -> {
                val cls = type.classType
                if (cls.staticMembers.isEmpty() && cls.instanceMembers.isEmpty() &&
                    cls.innerClasses.isEmpty() && cls.superClass == null && cls.interfaces.isEmpty()
                ) {
                    return
                }
                val exportedNames = HashSet<String>()
                appendClassExports(cls, type.allInstanceMembers()) { name, kind, memberType ->
                    if (exportedNames.add(name)) {
                        output.add(memberExport(name, memberType, kind, exportPathPrefix + name))
                    }
                }
            }
            is JavaClassType -> {
                if (type.staticMembers.isEmpty() && type.instanceMembers.isEmpty() &&
                    type.innerClasses.isEmpty() && type.superClass == null && type.interfaces.isEmpty()
                ) {
                    return
                }
                val exportedNames = HashSet<String>()
                appendClassExports(type, type.allInstanceMembers()) { name, kind, memberType ->
                    if (exportedNames.add(name)) {
                        output.add(memberExport(name, memberType, kind, exportPathPrefix + name))
                    }
                }
            }
            else -> {
                val classType = type as? ClassType ?: return
                val exportedNames = HashSet<String>()
                classType.getAllFields().forEach { (name, memberType) ->
                    if (exportedNames.add(name)) {
                        output.add(memberExport(name, memberType, SymbolKind.FIELD, exportPathPrefix + name))
                    }
                }
                classType.getAllMethods().forEach { (name, memberType) ->
                    if (exportedNames.add(name)) {
                        output.add(memberExport(name, memberType, SymbolKind.METHOD, exportPathPrefix + name))
                    }
                }
            }
        }
    }

    private fun appendClassExports(
        classType: JavaClassType,
        instanceMembers: Map<String, JavaInstanceMemberType>,
        addExport: (String, SymbolKind, Type) -> Unit
    ) {
        classType.allStaticMembers().forEach { (name, member) ->
            addExport(name, symbolKindForJavaMember(member.memberKind, member.valueType), member.valueType)
        }
        classType.allInnerClasses().forEach { (name, innerClass) ->
            addExport(name, SymbolKind.CLASS, innerClass)
        }
        instanceMembers.forEach { (name, member) ->
            addExport(name, symbolKindForJavaMember(member.memberKind, member.valueType), member.valueType)
        }
    }

    private fun symbolKindForJavaMember(memberKind: JavaMemberKind, valueType: Type): SymbolKind =
        if (memberKind == JavaMemberKind.METHOD || valueType is CallableType) SymbolKind.METHOD else SymbolKind.FIELD

    private fun memberExport(
        name: String,
        type: Type,
        kind: SymbolKind,
        exportPath: List<String> = listOf(name)
    ) = ModuleExportSurface.MemberExport(
        name = name,
        exportPath = exportPath,
        kind = kind,
        type = type,
        range = null
    )

    companion object {
        private val DEFAULT_CLASS_EXPORT_PREFIX: List<String> = listOf("__class")

        /**
         * Zero-allocation comparator matching `(exportPath.size, name, exportPath.joinToString("/"))`
         * without building intermediate strings during sort comparisons.
         */
        private val MEMBER_EXPORT_COMPARATOR = Comparator<ModuleExportSurface.MemberExport> { a, b ->
            val sizeDiff = a.exportPath.size.compareTo(b.exportPath.size)
            if (sizeDiff != 0) return@Comparator sizeDiff
            val nameDiff = a.name.compareTo(b.name)
            if (nameDiff != 0) return@Comparator nameDiff
            val pathA = a.exportPath
            val pathB = b.exportPath
            for (i in 0 until pathA.size) {
                val segDiff = pathA[i].compareTo(pathB[i])
                if (segDiff != 0) return@Comparator segDiff
            }
            0
        }

        /**
         * Lock-free-read process-wide dex provider snapshot cache (512 entries).
         * Keyed by `(library.cacheIdentity, binaryName/target, deferMembers)`.
         */
        private const val MAX_DEX_PROVIDER_SNAPSHOTS = 512
        private val dexProviderSnapshotCache =
            ConcurrentBoundedCache<String, Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>>(MAX_DEX_PROVIDER_SNAPSHOTS)

        private const val MAX_DEFERRED_BINARY_SHELLS = 4096
        private val deferredShellModuleCache =
            ConcurrentBoundedCache<String, ModuleType>(MAX_DEFERRED_BINARY_SHELLS)
        private val deferredBinaryProviderCache =
            ConcurrentBoundedCache<String, Pair<VirtualPath, WorkspaceSnapshot.FileSnapshot>>(MAX_DEFERRED_BINARY_SHELLS)
    }
}
