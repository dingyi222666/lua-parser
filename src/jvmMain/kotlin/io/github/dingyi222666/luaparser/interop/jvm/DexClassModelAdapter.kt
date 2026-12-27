package io.github.dingyi222666.luaparser.interop.jvm

import io.github.dingyi222666.luaparser.interop.dex.DexClass
import io.github.dingyi222666.luaparser.interop.dex.DexMethod
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaConstructorType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceMemberType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaMemberKind
import io.github.dingyi222666.luaparser.semantic.types.model.JavaOverloadSet
import io.github.dingyi222666.luaparser.semantic.types.model.JavaOverloadType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaSignatureMetadata
import io.github.dingyi222666.luaparser.semantic.types.model.JavaStaticMemberType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaTypeName
import io.github.dingyi222666.luaparser.semantic.types.model.JavaVisibility
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free-read concurrent bounded cache backed by [ConcurrentHashMap] + FIFO eviction queue.
 *
 * Reads never acquire a global monitor (unlike `Collections.synchronizedMap(LinkedHashMap(accessOrder = true))`).
 * [getOrCompute] serializes same-key builders on a 16-way stripe without holding any map lock,
 * allowing unrelated keys to assemble concurrently and avoiding `ConcurrentHashMap.computeIfAbsent`
 * recursive-update deadlocks/exceptions.
 */
internal class ConcurrentBoundedCache<K : Any, V : Any>(
    private val maxSize: Int
) {
    private val map = ConcurrentHashMap<K, V>()
    private val insertionOrder = ConcurrentLinkedQueue<K>()
    private val approxSize = AtomicInteger(0)
    private val stripes = Array(16) { Any() }

    operator fun get(key: K): V? = map[key]

    operator fun set(key: K, value: V) {
        put(key, value)
    }

    fun put(key: K, value: V): V? {
        val previous = map.put(key, value)
        if (previous == null) {
            insertionOrder.offer(key)
            if (approxSize.incrementAndGet() > maxSize) {
                evictExcess()
            }
        }
        return previous
    }

    fun putIfAbsent(key: K, value: V): V? {
        val existing = map.putIfAbsent(key, value)
        if (existing == null) {
            insertionOrder.offer(key)
            if (approxSize.incrementAndGet() > maxSize) {
                evictExcess()
            }
        }
        return existing
    }

    fun getOrCompute(key: K, build: () -> V): V {
        map[key]?.let { return it }
        val stripe = stripes[stripeIndex(key)]
        synchronized(stripe) {
            map[key]?.let { return it }
            val built = build()
            put(key, built)
            return built
        }
    }

    private fun evictExcess() {
        while (approxSize.get() > maxSize) {
            val oldest = insertionOrder.poll() ?: break
            if (map.remove(oldest) != null) {
                approxSize.decrementAndGet()
            }
        }
    }

    private fun stripeIndex(key: Any): Int {
        var h = key.hashCode()
        h = h xor (h ushr 16)
        return h and (stripes.size - 1)
    }
}

/**
 * Class & nested-child resolution surface + unified revision caches for [DexClassModelAdapter].
 *
 * Implemented both by [DexLibraryMounter.DexLibrary] (lazy random-access `DexFile` lookups)
 * and by the collection adapter used when callers pass an explicit `Collection<DexClass>`.
 */
internal interface DexClassResolver {
    fun findClass(binaryName: String): DexClass?
    fun directChildBinaryNames(parentSlashBinaryName: String): List<String>
    fun cacheKeyFor(cls: DexClass): Any
    val eagerMemberReferences: Boolean get() = true
    val referenceTypes: ConcurrentHashMap<String, JavaClassType>
    val classTypes: ConcurrentBoundedCache<Any, JavaClassType>
    val moduleTypes: ConcurrentBoundedCache<Any, ModuleType>
}

/**
 * Adapter from raw dex class metadata ([DexClass], model in
 * `commonMain/.../interop/dex/`) into the same JVM-shape model that
 * [JvmClassModuleProvider] produces for reflected android.jar classes
 * ([JavaClassType] / [ModuleType]), so dex classes flow through the identical
 * module-provider machinery (module tables with `__class`/`__call`, static vs
 * instance member surfaces, constructor overload sets, nested-type fields).
 */
object DexClassModelAdapter {
    /** Identity (not structural) cache key: the wrapped value instance distinguishes entries. */
    private class IdentityKey<out T>(private val value: T) {
        override fun equals(other: Any?): Boolean = other is IdentityKey<*> && value === other.value
        override fun hashCode(): Int = System.identityHashCode(value)
    }

    private class CollectionDexResolver(classes: Collection<DexClass>) : DexClassResolver {
        private val byName: Map<String, DexClass> =
            if (classes.isEmpty()) emptyMap() else classes.associateBy(DexClass::binaryName)
        private val directChildren: Map<String, List<String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (classes.isEmpty()) {
                emptyMap()
            } else {
                val grouped = HashMap<String, MutableList<String>>()
                for (cls in classes) {
                    val dollar = cls.binaryName.lastIndexOf('$')
                    if (dollar > 0) {
                        val parent = cls.binaryName.substring(0, dollar)
                        grouped.getOrPut(parent) { mutableListOf() }.add(cls.binaryName)
                    }
                }
                grouped
            }
        }

        override val referenceTypes = ConcurrentHashMap<String, JavaClassType>()
        override val classTypes = ConcurrentBoundedCache<Any, JavaClassType>(512)
        override val moduleTypes = ConcurrentBoundedCache<Any, ModuleType>(512)

        override fun findClass(binaryName: String): DexClass? = byName[binaryName]

        override fun directChildBinaryNames(parentSlashBinaryName: String): List<String> =
            directChildren[parentSlashBinaryName].orEmpty()

        override fun cacheKeyFor(cls: DexClass): Any = IdentityKey(cls)
    }

    private val dexResolvers = ConcurrentBoundedCache<IdentityKey<Collection<DexClass>>, CollectionDexResolver>(8)

    private fun collectionResolver(classes: Collection<DexClass>): CollectionDexResolver =
        dexResolvers.getOrCompute(IdentityKey(classes)) { CollectionDexResolver(classes) }

    // dalvik/dex access flags (cf. java.lang.reflect.Modifier values they mirror).
    private const val ACC_PUBLIC = 0x0001
    private const val ACC_PROTECTED = 0x0004
    private const val ACC_STATIC = 0x0008
    private const val ACC_BRIDGE = 0x0040
    private const val ACC_VARARGS = 0x0080
    private const val ACC_SYNTHETIC = 0x1000
    private const val ACC_CONSTRUCTOR = 0x10000
    private const val MAX_HIERARCHY_DEPTH = 8

    private val L_STRING_DOTTED_TYPES = setOf(
        "java.lang.Character", "java.lang.String", "java.lang.CharSequence",
        "java.lang.StringBuilder", "java.lang.StringBuffer"
    )
    private val L_NUMBER_DOTTED_TYPES = setOf(
        "java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long",
        "java.lang.Float", "java.lang.Double", "java.lang.Number",
        "java.math.BigInteger", "java.math.BigDecimal"
    )

    private val javaTypeNameCache = ConcurrentHashMap<String, JavaTypeName>()
    private val binaryNameShells = ConcurrentHashMap<String, JavaClassType>()
    private val binaryNameShellInstances = ConcurrentHashMap<String, JavaInstanceType>()

    /**
     * Adapt one dex class into the reflected-shape [JavaClassType].
     */
    fun toJavaClassType(cls: DexClass, dexClasses: Collection<DexClass> = emptyList()): JavaClassType =
        toJavaClassType(cls, collectionResolver(dexClasses))

    internal fun toJavaClassType(cls: DexClass, resolver: DexClassResolver): JavaClassType =
        fullClassType(cls, resolver)

    private fun fullClassType(cls: DexClass, resolver: DexClassResolver): JavaClassType =
        resolver.classTypes.getOrCompute(resolver.cacheKeyFor(cls)) {
            javaClassTypeFor(cls, resolver, resolving = emptySet(), referenceDepth = 0)
        }

    fun toModuleType(cls: DexClass, dexClasses: Collection<DexClass> = emptyList()): ModuleType =
        toModuleType(cls, collectionResolver(dexClasses))

    internal fun toModuleType(cls: DexClass, resolver: DexClassResolver): ModuleType {
        val key = resolver.cacheKeyFor(cls)
        resolver.moduleTypes[key]?.let { return it }
        val classType = fullClassType(cls, resolver)
        val fields = linkedMapOf<String, Type>("__class" to JavaInstanceType(classType))
        val methods = linkedMapOf<String, Type>()
        if (classType.constructors.isNotEmpty) fields["__call"] = classType
        classType.staticMembers.forEach { (name, member) ->
            when (member.memberKind) {
                JavaMemberKind.FIELD -> fields[name] = member.valueType
                JavaMemberKind.METHOD -> methods[name] = member.valueType
            }
        }
        // Surface direct inner classes as lightweight shell modules so mounting an outer class
        // (e.g. android.view.View with 25+ inner types) never eagerly decodes/builds every inner class.
        // Accessing members of Outer.Inner hydrates the inner module on demand via hydrateJavaProviderType.
        resolver.directChildBinaryNames(cls.binaryName).forEach { childBinaryName ->
            fields[childBinaryName.substringAfterLast('$')] = shellModuleTypeForBinaryName(childBinaryName)
        }
        val module = ModuleType(moduleName = moduleSimpleNameFor(cls), fields = fields, methods = methods)
        return resolver.moduleTypes.putIfAbsent(key, module) ?: module
    }

    /**
     * Translate a single field/method descriptor into the parser type model.
     */
    fun descriptorToType(descriptor: String): Type {
        return descriptorToType(descriptor, resolver = null, resolving = emptySet(), referenceDepth = 0)
    }

    /** Name catalog entry; member queries resolve the complete provider on demand. */
    internal fun shellModuleType(cls: DexClass): ModuleType =
        shellModuleTypeForBinaryName(cls.binaryName)

    /** Name catalog entry built from a binary name alone (zero class_data decoding). */
    internal fun shellModuleTypeForBinaryName(binaryName: String): ModuleType = ModuleType(
        moduleName = moduleSimpleNameForBinaryName(binaryName),
        fields = mapOf("__class" to typeReferenceInstanceForBinaryName(binaryName))
    )

    /**
     * Build the [JavaTypeName] for a raw dex binary name, cached by input spelling.
     */
    fun javaTypeNameFor(binaryName: String): JavaTypeName =
        javaTypeNameCache.computeIfAbsent(binaryName, ::computeJavaTypeName)

    private fun computeJavaTypeName(binaryName: String): JavaTypeName {
        val dotted = binaryName.trim().replace('/', '.')
        val lastDot = dotted.lastIndexOf('.')
        val packageName = if (lastDot > 0) dotted.substring(0, lastDot) else ""
        val classPart = if (lastDot > 0) dotted.substring(lastDot + 1) else dotted
        val simpleNames = classPart.split('$').filter(String::isNotBlank).ifEmpty { listOf(dotted) }
        return JavaTypeName(packageName = packageName, simpleNames = simpleNames)
    }

    private fun typeReferenceForBinaryName(binaryName: String): JavaClassType =
        binaryNameShells.computeIfAbsent(binaryName) { JavaClassType(javaName = javaTypeNameFor(it)) }

    private fun typeReferenceInstanceForBinaryName(binaryName: String): JavaInstanceType =
        binaryNameShellInstances.computeIfAbsent(binaryName) { JavaInstanceType(typeReferenceForBinaryName(it)) }

    private fun binaryNameKey(binaryName: String): String =
        if ('/' in binaryName) binaryName.replace('/', '.') else binaryName

    @Volatile
    var analysisCheckpoint: () -> Unit = {}
    private val surfaceAssemblyTicks = AtomicLong(0L)

    private fun surfaceAssemblyCheckpoint() {
        if (surfaceAssemblyTicks.incrementAndGet() % 16L == 0L) {
            analysisCheckpoint()
        }
    }

    private fun javaClassTypeFor(
        cls: DexClass,
        resolver: DexClassResolver,
        resolving: Set<String>,
        referenceDepth: Int,
        hierarchyDepth: Int = 0
    ): JavaClassType {
        val clsKey = binaryNameKey(cls.binaryName)
        if (clsKey in resolving) {
            return typeReferenceForBinaryName(cls.binaryName)
        }
        surfaceAssemblyCheckpoint()
        val javaName = javaTypeNameFor(cls.binaryName)
        val memberResolving = resolving + clsKey
        val memberDepth = referenceDepth + 1
        val constructors = JavaOverloadSet(constructorTypesFor(cls, javaName, resolver, memberResolving, memberDepth))
        val staticMembers = linkedMapOf<String, JavaStaticMemberType>()
        val instanceMembers = linkedMapOf<String, JavaInstanceMemberType>()

        cls.fields.forEach { field ->
            if (!isVisibleMember(field.accessFlags, isMethod = false)) {
                return@forEach
            }
            val valueType = descriptorToType(field.typeDescriptor, resolver, memberResolving, memberDepth)
            if (field.accessFlags and ACC_STATIC != 0) {
                staticMembers[field.name] = JavaStaticMemberType(javaName, field.name, valueType)
            } else {
                instanceMembers[field.name] = JavaInstanceMemberType(javaName, field.name, valueType)
            }
        }

        groupedVisibleMethods(cls).forEach { (name, overloads) ->
            surfaceAssemblyCheckpoint()
            val signatures = overloads.map { overload ->
                FunctionType(
                    parameters = parameterTypesFor(overload, resolver, memberResolving, memberDepth),
                    returnType = descriptorToType(overload.returnDescriptor, resolver, memberResolving, memberDepth)
                )
            }
            val signatureMetadata = overloads.map(::signatureMetadataFor)
            val member: Type = if (signatures.size == 1) {
                signatures.single()
            } else {
                JavaOverloadType(javaName, name, signatures, signatureMetadata)
            }
            if (overloads.first().accessFlags and ACC_STATIC != 0) {
                staticMembers[name] = JavaStaticMemberType(
                    javaName, name, member, JavaMemberKind.METHOD,
                    signatureMetadata = signatureMetadata
                )
            } else {
                instanceMembers[name] = JavaInstanceMemberType(
                    javaName, name, member, JavaMemberKind.METHOD,
                    signatureMetadata = signatureMetadata
                )
            }
        }

        val resolvedSuperClass = cls.superbinaryName?.let { superBinary ->
            resolveAncestorClassType(superBinary, resolver, memberResolving, referenceDepth, hierarchyDepth)
        }
        val resolvedInterfaces = cls.interfaceBinaryNames.map { ifaceBinary ->
            resolveAncestorClassType(ifaceBinary, resolver, memberResolving, referenceDepth, hierarchyDepth)
        }

        return JavaClassType(
            javaName = javaName,
            constructors = constructors,
            staticMembers = staticMembers.toSortedMap(),
            instanceMembers = instanceMembers.toSortedMap(),
            innerClasses = innerClassTypeReferencesFor(cls, resolver),
            superClass = resolvedSuperClass,
            interfaces = resolvedInterfaces,
            typeParameters = emptyList()
        )
    }

    private fun resolveAncestorClassType(
        binaryName: String,
        resolver: DexClassResolver,
        resolving: Set<String>,
        referenceDepth: Int,
        hierarchyDepth: Int
    ): JavaClassType {
        if (hierarchyDepth >= MAX_HIERARCHY_DEPTH) {
            return typeReferenceForBinaryName(binaryName)
        }
        val key = binaryNameKey(binaryName)
        if (key in resolving) {
            return typeReferenceForBinaryName(binaryName)
        }
        val dexClass = (resolver.findClass(binaryName)
            ?: if ('.' in binaryName) resolver.findClass(binaryName.replace('.', '/')) else null)
            ?: return typeReferenceForBinaryName(binaryName)
        resolver.classTypes[resolver.cacheKeyFor(dexClass)]?.let { return it }
        resolver.referenceTypes[key]?.let { return it }
        val built = javaClassTypeFor(
            cls = dexClass,
            resolver = resolver,
            resolving = resolving,
            referenceDepth = maxOf(referenceDepth, 1),
            hierarchyDepth = hierarchyDepth + 1
        )
        return resolver.referenceTypes.putIfAbsent(key, built) ?: built
    }

    private fun innerClassTypeReferencesFor(cls: DexClass, resolver: DexClassResolver): Map<String, JavaClassType> {
        val children = resolver.directChildBinaryNames(cls.binaryName)
        if (children.isEmpty()) return emptyMap()
        return children
            .associate { childBinaryName ->
                childBinaryName.substringAfterLast('$') to typeReferenceForBinaryName(childBinaryName)
            }
            .toSortedMap()
    }

    private fun constructorTypesFor(
        cls: DexClass,
        owner: JavaTypeName,
        resolver: DexClassResolver,
        resolving: Set<String>,
        referenceDepth: Int
    ): List<JavaConstructorType> {
        val ownerInstance = typeReferenceInstanceForBinaryName(cls.binaryName)
        return cls.methods.mapNotNull { method ->
            if (method.isClinit() || !method.isConstructorLike() ||
                !isVisibleMember(method.accessFlags, isMethod = true)
            ) {
                return@mapNotNull null
            }
            JavaConstructorType(
                owner = owner,
                signature = FunctionType(
                    parameters = parameterTypesFor(method, resolver, resolving, referenceDepth),
                    returnType = ownerInstance
                ),
                signatureMetadata = signatureMetadataFor(method),
                visibility = visibilityFor(method.accessFlags)
            )
        }
    }

    private fun moduleSimpleNameFor(cls: DexClass): String =
        moduleSimpleNameForBinaryName(cls.binaryName, cls.simpleName)

    internal fun moduleSimpleNameForBinaryName(binaryName: String, fallback: String = binaryName): String {
        val lastSlash = binaryName.lastIndexOf('/')
        val lastDot = binaryName.lastIndexOf('.')
        val sep = maxOf(lastSlash, lastDot)
        val classPart = if (sep >= 0) binaryName.substring(sep + 1) else binaryName
        val lastDollar = classPart.lastIndexOf('$')
        val simple = if (lastDollar >= 0) {
            classPart.substring(lastDollar + 1).ifBlank { fallback }
        } else {
            classPart.ifBlank { fallback }
        }
        if (simple !in DexLibraryMounter.LUA_STD_MODULE_NAMES) {
            return simple
        }
        if (lastDollar > 0) {
            val beforeDollar = classPart.substring(0, lastDollar)
            val enclosing = beforeDollar.substringAfterLast('$')
            if (enclosing.isNotBlank()) return "$enclosing.$simple"
        }
        return simple
    }

    private fun DexMethod.isClinit(): Boolean = name == "<clinit>"

    private fun DexMethod.isConstructorLike(): Boolean =
        accessFlags and ACC_CONSTRUCTOR != 0 || name == "<init>"

    private fun isVisibleMember(accessFlags: Int, isMethod: Boolean): Boolean =
        accessFlags and (ACC_PUBLIC or ACC_PROTECTED) != 0 &&
            accessFlags and ACC_SYNTHETIC == 0 &&
            (!isMethod || accessFlags and ACC_BRIDGE == 0)

    private fun groupedVisibleMethods(cls: DexClass): Map<String, List<DexMethod>> {
        val grouped = linkedMapOf<String, MutableList<DexMethod>>()
        cls.methods.forEach { method ->
            if (method.isClinit() || method.isConstructorLike() ||
                !isVisibleMember(method.accessFlags, isMethod = true)
            ) {
                return@forEach
            }
            grouped.getOrPut(method.name) { mutableListOf() }.add(method)
        }
        return grouped
    }

    private fun parameterTypesFor(
        method: DexMethod,
        resolver: DexClassResolver,
        resolving: Set<String>,
        referenceDepth: Int
    ): List<FunctionParameter> {
        val params = method.parameterDescriptors
        if (params.isEmpty()) return emptyList()
        val isVarargs = method.accessFlags and ACC_VARARGS != 0
        val lastIdx = params.lastIndex
        // Method parameter types never need eager member expansion: assignability checks
        // the argument's hierarchy, and contextual callback inference hydrates on demand.
        val paramDepth = maxOf(referenceDepth, 2)
        return params.mapIndexed { index, descriptor ->
            FunctionParameter(
                name = "arg${index + 1}",
                type = descriptorToType(descriptor, resolver, resolving, paramDepth),
                vararg = isVarargs && index == lastIdx
            )
        }
    }

    private fun signatureMetadataFor(method: DexMethod): JavaSignatureMetadata {
        return if (method.accessFlags and ACC_VARARGS != 0) VARARGS_METADATA else NON_VARARGS_METADATA
    }

    private val NON_VARARGS_METADATA = JavaSignatureMetadata(isVarArgs = false)
    private val VARARGS_METADATA = JavaSignatureMetadata(isVarArgs = true)

    private fun visibilityFor(accessFlags: Int): JavaVisibility {
        return if (accessFlags and ACC_PUBLIC != 0) JavaVisibility.PUBLIC else JavaVisibility.PROTECTED
    }

    private fun descriptorToType(
        descriptor: String,
        resolver: DexClassResolver?,
        resolving: Set<String>,
        referenceDepth: Int
    ): Type {
        if (descriptor.isEmpty()) {
            return UnknownType
        }
        return when (descriptor[0]) {
            'B', 'S', 'I', 'J', 'F', 'D' -> PrimitiveType.NUMBER
            'Z' -> PrimitiveType.BOOLEAN
            'C' -> PrimitiveType.STRING
            'V' -> PrimitiveType.VOID
            'L' -> lRawDescriptorToType(descriptor, resolver, resolving, referenceDepth)
            '[' -> JavaArrayType(descriptorToType(descriptor.substring(1), resolver, resolving, referenceDepth))
            else -> UnknownType
        }
    }

    /**
     * Fast-path L-descriptor translation: common String/Boolean/Number descriptors match
     * directly on the raw `L...;` string without substring/replace allocations.
     */
    private fun lRawDescriptorToType(
        descriptor: String,
        resolver: DexClassResolver?,
        resolving: Set<String>,
        referenceDepth: Int
    ): Type {
        when (descriptor) {
            "Ljava/lang/String;",
            "Ljava/lang/CharSequence;",
            "Ljava/lang/Character;",
            "Ljava/lang/StringBuilder;",
            "Ljava/lang/StringBuffer;" -> return PrimitiveType.STRING
            "Ljava/lang/Boolean;" -> return PrimitiveType.BOOLEAN
            "Ljava/lang/Integer;",
            "Ljava/lang/Long;",
            "Ljava/lang/Float;",
            "Ljava/lang/Double;",
            "Ljava/lang/Byte;",
            "Ljava/lang/Short;",
            "Ljava/lang/Number;",
            "Ljava/math/BigInteger;",
            "Ljava/math/BigDecimal;" -> return PrimitiveType.NUMBER
        }
        if (descriptor.length < 3 || descriptor[descriptor.length - 1] != ';') {
            return UnknownType
        }
        val binaryName = descriptor.substring(1, descriptor.length - 1)
        if (binaryName.isBlank()) {
            return UnknownType
        }
        if ('.' in binaryName) {
            when (binaryName) {
                "java.lang.Boolean" -> return PrimitiveType.BOOLEAN
                in L_STRING_DOTTED_TYPES -> return PrimitiveType.STRING
                in L_NUMBER_DOTTED_TYPES -> return PrimitiveType.NUMBER
            }
        }
        if (resolver == null || !resolver.eagerMemberReferences || referenceDepth > 1) {
            return typeReferenceInstanceForBinaryName(binaryName)
        }
        val dexClass = resolver.findClass(binaryName)
            ?: if ('.' in binaryName) resolver.findClass(binaryName.replace('.', '/')) else null
        if (dexClass == null) {
            return typeReferenceInstanceForBinaryName(binaryName)
        }
        val key = binaryNameKey(binaryName)
        if (key in resolving) {
            return typeReferenceInstanceForBinaryName(binaryName)
        }
        val referenceType = resolver.referenceTypes[key] ?: run {
            val built = javaClassTypeFor(
                cls = dexClass,
                resolver = resolver,
                resolving = resolving,
                referenceDepth = 1
            )
            resolver.referenceTypes.putIfAbsent(key, built) ?: built
        }
        return JavaInstanceType(referenceType)
    }
}
