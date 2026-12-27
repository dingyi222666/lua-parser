package io.github.dingyi222666.luaparser.interop.jvm

import io.github.dingyi222666.luaparser.semantic.types.model.ArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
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
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.TypeParameterType
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import java.util.concurrent.ConcurrentHashMap
import java.lang.reflect.Type as ReflectType

/**
 * JVM reflection -> parser type model adapter ([JavaClassType] / [ModuleType]).
 *
 * Uses single-pass partitioning over `clazz.fields` and `clazz.methods`, caches public
 * inner classes once per [Class], and stores all caches in [ConcurrentHashMap]s so
 * concurrent document checks never race on unsynchronized maps.
 */
internal class JvmReflectionTypeAdapter(
    internal val deferPackageMemberReflection: Boolean,
    private val analysisCheckpoint: () -> Unit
) {
    private class ReflectedMemberMaps(
        val staticFields: Map<String, JavaStaticMemberType>,
        val staticMethods: Map<String, JavaStaticMemberType>,
        val instanceFields: Map<String, JavaInstanceMemberType>,
        val instanceMethods: Map<String, JavaInstanceMemberType>,
        val publicInnerClasses: List<Class<*>>
    )

    private data class HierarchyKey(val clazz: Class<*>, val depth: Int)

    private val moduleTypeCache = ConcurrentHashMap<Class<*>, ModuleType>()
    private val shallowModuleTypeCache = ConcurrentHashMap<Class<*>, ModuleType>()
    private val reflectionFailures = ConcurrentHashMap<Class<*>, String>()
    private val reflectedMemberMapsCache = ConcurrentHashMap<Class<*>, ReflectedMemberMaps>()
    private val classReferenceCache = ConcurrentHashMap<Class<*>, JavaClassType>()
    private val javaTypeNameCache = ConcurrentHashMap<Class<*>, JavaTypeName>()
    private val executableSignatureCache = ConcurrentHashMap<Executable, FunctionType>()
    private val signatureMetadataCache = ConcurrentHashMap<Executable, JavaSignatureMetadata>()
    private val hierarchyCache = ConcurrentHashMap<HierarchyKey, JavaClassType>()

    fun reflectionFailureFor(clazz: Class<*>): String? =
        reflectionFailures[clazz]

    fun <T> reflectMetadataOrNull(clazz: Class<*>, load: () -> T): T? {
        if (reflectionFailures.containsKey(clazz)) return null
        return try {
            load()
        } catch (failure: Throwable) {
            if (failure !is LinkageError && failure !is TypeNotPresentException && failure !is SecurityException) {
                throw failure
            }
            recordReflectionFailure(clazz, failure)
            null
        }
    }

    private fun recordReflectionFailure(clazz: Class<*>, failure: Throwable) {
        val detail = "Cannot read Java metadata for '${clazz.name}': ${failure.javaClass.simpleName}: ${failure.message}"
        reflectionFailures[clazz] = detail
    }

    fun moduleTypeFor(clazz: Class<*>): ModuleType? {
        moduleTypeCache[clazz]?.let { return it }
        val built = reflectMetadataOrNull(clazz) { moduleTypeFor(clazz, emptySet(), 0) } ?: return null
        return moduleTypeCache.putIfAbsent(clazz, built) ?: built
    }

    fun deferredModuleTypeFor(clazz: Class<*>): ModuleType = ModuleType(
        moduleName = classModuleSimpleName(clazz),
        fields = linkedMapOf("__class" to JavaInstanceType(typeReferenceForJavaClass(clazz)))
    )

    fun shallowModuleTypeFor(clazz: Class<*>): ModuleType {
        shallowModuleTypeCache[clazz]?.let { return it }
        if (deferPackageMemberReflection) {
            val deferred = deferredModuleTypeFor(clazz)
            return shallowModuleTypeCache.putIfAbsent(clazz, deferred) ?: deferred
        }
        val members = reflectedMemberMapsFor(clazz)
        val classType = reflectedJavaClassType(
            clazz = clazz,
            members = members,
            superClass = { clazz.superclass?.let(::typeReferenceForJavaClass) },
            interfaces = { clazz.interfaces.map(::typeReferenceForJavaClass) }
        )
        val module = classModuleTypeFor(clazz, classType, members) { innerClass ->
            typeReferenceForJavaClass(innerClass)
        }
        return shallowModuleTypeCache.putIfAbsent(clazz, module) ?: module
    }

    fun packageModuleTypeFor(
        packageName: String,
        classes: List<Class<*>>
    ): ModuleType {
        val members = linkedMapOf<String, Type>()
        classes.forEach { clazz ->
            analysisCheckpoint()
            val simpleName = clazz.simpleName
            if (simpleName in members) {
                return@forEach
            }
            val memberType = runCatching { shallowModuleTypeFor(clazz) }.getOrNull()
                ?: runCatching { JavaInstanceType(typeReferenceForJavaClass(clazz)) }.getOrNull()
                ?: return@forEach
            members[simpleName] = memberType
        }
        return ModuleType(
            moduleName = packageName,
            fields = members.toSortedMap(),
            indexSignature = ModuleType.IndexSignature(PrimitiveType.STRING, UnknownType)
        )
    }

    fun classModuleSimpleName(clazz: Class<*>): String {
        val simple = clazz.simpleName
        val enclosing = clazz.enclosingClass ?: return simple
        return if (simple in DexLibraryMounter.LUA_STD_MODULE_NAMES) "${enclosing.simpleName}.$simple" else simple
    }

    fun reflectedClassProviderModuleNames(clazz: Class<*>): Set<String> {
        val simple = clazz.simpleName.ifBlank { clazz.name.substringAfterLast('$').substringAfterLast('.') }
        return setOfNotNull(simple.takeIf(String::isNotBlank))
    }

    private fun moduleTypeFor(
        clazz: Class<*>,
        reflectedClassStack: Set<String>,
        innerClassDepth: Int
    ): ModuleType {
        val nextReflectedClassStack = reflectedClassStack + clazz.name
        val classType = javaClassTypeFor(clazz, 0)
        val members = reflectedMemberMapsFor(clazz)
        return classModuleTypeFor(clazz, classType, members) { innerClass ->
            if (deferPackageMemberReflection) {
                deferredModuleTypeFor(innerClass)
            } else {
                reflectedInnerClassTypeFor(
                    innerClass = innerClass,
                    reflectedClassStack = nextReflectedClassStack,
                    innerClassDepth = innerClassDepth
                )
            }
        }
    }

    private fun classModuleTypeFor(
        clazz: Class<*>,
        classType: JavaClassType,
        members: ReflectedMemberMaps,
        nestedClassType: (Class<*>) -> Type
    ): ModuleType {
        val instanceType = JavaInstanceType(classType)
        val fields = linkedMapOf<String, Type>("__class" to instanceType)
        val methods = linkedMapOf<String, Type>()

        if (classType.constructors.isNotEmpty) {
            fields["__call"] = classType
        }

        members.staticFields.forEach { (name, field) ->
            fields[name] = field.valueType
        }

        members.publicInnerClasses.forEach { innerClass ->
            fields[innerClass.simpleName] = nestedClassType(innerClass)
        }

        members.staticMethods.forEach { (name, method) ->
            methods[name] = method.valueType
        }

        return ModuleType(
            moduleName = classModuleSimpleName(clazz),
            fields = fields,
            methods = methods
        )
    }

    private fun reflectedInnerClassTypeFor(
        innerClass: Class<*>,
        reflectedClassStack: Set<String>,
        innerClassDepth: Int
    ): Type {
        if (innerClass.name in reflectedClassStack || innerClassDepth >= MAX_REFLECTED_INNER_CLASS_DEPTH) {
            return javaClassTypeFor(innerClass, 0)
        }
        return moduleTypeFor(innerClass, reflectedClassStack, innerClassDepth + 1)
    }

    private fun javaClassTypeFor(
        clazz: Class<*>,
        hierarchyDepth: Int
    ): JavaClassType {
        analysisCheckpoint()
        if (hierarchyDepth >= MAX_HIERARCHY_SKELETON_DEPTH) {
            return typeReferenceForJavaClass(clazz)
        }
        val key = HierarchyKey(clazz, hierarchyDepth)
        hierarchyCache[key]?.let { return it }
        val superClass = { clazz.superclass?.let { javaClassTypeFor(it, hierarchyDepth + 1) } }
        val interfaces = { clazz.interfaces.map { javaClassTypeFor(it, hierarchyDepth + 1) } }
        val memberDepth = if (deferPackageMemberReflection) 1 else MAX_DEEP_HIERARCHY_EXPAND_DEPTH
        val type = if (hierarchyDepth < memberDepth) {
            reflectedJavaClassType(clazz, reflectedMemberMapsFor(clazz), superClass, interfaces)
        } else {
            JavaClassType(
                javaName = javaTypeNameFor(clazz),
                typeParameters = clazz.typeParameters.map(::javaTypeParameterFor),
                superClass = superClass(),
                interfaces = interfaces()
            )
        }
        return hierarchyCache.putIfAbsent(key, type) ?: type
    }

    private fun reflectedJavaClassType(
        clazz: Class<*>,
        members: ReflectedMemberMaps,
        superClass: () -> JavaClassType?,
        interfaces: () -> List<JavaClassType>
    ): JavaClassType {
        val javaName = javaTypeNameFor(clazz)
        val innerClasses = if (members.publicInnerClasses.isEmpty()) {
            emptyMap()
        } else {
            members.publicInnerClasses
                .associate { it.simpleName to typeReferenceForJavaClass(it) }
                .toSortedMap()
        }
        return JavaClassType(
            javaName = javaName,
            constructors = constructorTypesFor(clazz, javaName),
            staticMembers = (members.staticFields + members.staticMethods).toSortedMap(),
            instanceMembers = (members.instanceFields + members.instanceMethods).toSortedMap(),
            innerClasses = innerClasses,
            superClass = superClass(),
            interfaces = interfaces(),
            typeParameters = clazz.typeParameters.map(::javaTypeParameterFor)
        )
    }

    /**
     * Single-pass reflection of `clazz.fields`, `clazz.methods`, and `clazz.classes`
     * so each defensive JVM reflection array clone happens only once per class.
     */
    private fun reflectedMemberMapsFor(clazz: Class<*>): ReflectedMemberMaps {
        analysisCheckpoint()
        reflectedMemberMapsCache[clazz]?.let { return it }

        // Single-pass fields partition
        val staticFieldList = mutableListOf<Field>()
        val instanceFieldList = mutableListOf<Field>()
        for (field in clazz.fields) {
            val mods = field.modifiers
            if (!Modifier.isPublic(mods) || field.isSynthetic) continue
            if (Modifier.isStatic(mods)) {
                staticFieldList.add(field)
            } else {
                instanceFieldList.add(field)
            }
        }

        // Single-pass methods partition (+ bridge-hidden recovery in deferred mode)
        val rawPublicMethods = clazz.methods
        val staticMethodList = mutableListOf<Method>()
        val staticMethodKeys = HashSet<String>()
        val instanceMethodList = mutableListOf<Method>()
        var visibleInstanceNames: HashSet<String>? = null
        var hiddenBridgeNames: HashSet<String>? = null

        for (method in rawPublicMethods) {
            val mods = method.modifiers
            if (!Modifier.isPublic(mods)) continue
            val isStatic = Modifier.isStatic(mods)
            if (isReflectableMethod(method)) {
                if (isStatic) {
                    if (staticMethodKeys.add(methodSignatureKey(method))) {
                        staticMethodList.add(method)
                    }
                } else {
                    instanceMethodList.add(method)
                    if (deferPackageMemberReflection) {
                        (visibleInstanceNames ?: HashSet<String>().also { visibleInstanceNames = it }).add(method.name)
                    }
                }
            } else if (!isStatic && deferPackageMemberReflection) {
                (hiddenBridgeNames ?: HashSet<String>().also { hiddenBridgeNames = it }).add(method.name)
            }
        }

        // Declared public static methods for interfaces/enums (JDKs may omit interface statics from getMethods)
        if (clazz.isInterface || clazz.isEnum) {
            for (method in clazz.declaredMethods) {
                val mods = method.modifiers
                if (Modifier.isPublic(mods) && Modifier.isStatic(mods) && isReflectableMethod(method)) {
                    if (staticMethodKeys.add(methodSignatureKey(method))) {
                        staticMethodList.add(method)
                    }
                }
            }
        }

        // Recover inherited instance methods hidden by synthetic access bridges
        if (deferPackageMemberReflection && hiddenBridgeNames != null) {
            visibleInstanceNames?.let { hiddenBridgeNames.removeAll(it) }
            var ancestor: Class<*>? = clazz.superclass
            while (ancestor != null && hiddenBridgeNames.isNotEmpty()) {
                var recoveredAny: MutableSet<String>? = null
                for (method in ancestor.methods) {
                    if (method.name in hiddenBridgeNames && isPublicMemberMethod(method, static = false)) {
                        instanceMethodList.add(method)
                        (recoveredAny ?: HashSet<String>().also { recoveredAny = it }).add(method.name)
                    }
                }
                recoveredAny?.let { hiddenBridgeNames.removeAll(it) }
                ancestor = ancestor.superclass
            }
        }

        val publicInnerClasses = clazz.classes.filter { Modifier.isPublic(it.modifiers) }

        val built = ReflectedMemberMaps(
            staticFields = reflectedFieldMembers(staticFieldList) { owner, name, valueType ->
                JavaStaticMemberType(owner, name, valueType)
            },
            staticMethods = reflectedMethodMembers(staticMethodList) { owner, name, valueType, metadata ->
                JavaStaticMemberType(owner, name, valueType, JavaMemberKind.METHOD, signatureMetadata = metadata)
            },
            instanceFields = reflectedFieldMembers(instanceFieldList) { owner, name, valueType ->
                JavaInstanceMemberType(owner, name, valueType)
            },
            instanceMethods = reflectedMethodMembers(instanceMethodList) { owner, name, valueType, metadata ->
                JavaInstanceMemberType(owner, name, valueType, JavaMemberKind.METHOD, signatureMetadata = metadata)
            },
            publicInnerClasses = publicInnerClasses
        )
        return reflectedMemberMapsCache.putIfAbsent(clazz, built) ?: built
    }

    private fun methodSignatureKey(method: Method): String = buildString {
        append(method.name)
        append('#')
        for (param in method.parameterTypes) {
            append(param.name)
            append(';')
        }
    }

    private fun <T> reflectedFieldMembers(
        fields: List<Field>,
        memberType: (owner: JavaTypeName, name: String, valueType: Type) -> T
    ): Map<String, T> {
        if (fields.isEmpty()) return emptyMap()
        return fields.associate { field ->
            field.name to memberType(javaTypeNameFor(field.declaringClass), field.name, javaTypeToType(field.genericType))
        }
    }

    private fun <T> reflectedMethodMembers(
        methods: List<Method>,
        memberType: (owner: JavaTypeName, name: String, valueType: Type, metadata: List<JavaSignatureMetadata>) -> T
    ): Map<String, T> {
        if (methods.isEmpty()) return emptyMap()
        return methods.groupBy(Method::getName).mapValues { (name, overloads) ->
            analysisCheckpoint()
            val metadataList = overloads.map(::javaSignatureMetadata)
            memberType(
                javaTypeNameFor(overloads.first().declaringClass),
                name,
                javaMethodType(overloads, metadataList),
                metadataList
            )
        }
    }

    private fun isPublicMemberMethod(method: Method, static: Boolean): Boolean =
        Modifier.isPublic(method.modifiers) && Modifier.isStatic(method.modifiers) == static &&
            isReflectableMethod(method)

    private fun isReflectableMethod(method: Method): Boolean =
        !method.isSynthetic && !method.isBridge

    private fun constructorTypesFor(clazz: Class<*>, owner: JavaTypeName): JavaOverloadSet<JavaConstructorType> {
        return JavaOverloadSet(
            clazz.constructors
                .filter { constructor -> Modifier.isPublic(constructor.modifiers) && !constructor.isSynthetic }
                .map { constructor ->
                    JavaConstructorType(
                        owner = owner,
                        signature = constructorSignature(constructor),
                        signatureMetadata = javaSignatureMetadata(constructor)
                    )
                }
        )
    }

    private fun constructorSignature(constructor: Constructor<*>): FunctionType {
        executableSignatureCache[constructor]?.let { return it }
        val rawTypeParams = constructor.typeParameters
        val built = FunctionType(
            parameters = executableParameters(constructor),
            returnType = JavaInstanceType(typeReferenceForJavaClass(constructor.declaringClass)),
            typeParameters = if (rawTypeParams.isEmpty()) emptyList() else rawTypeParams.map(::javaTypeParameterFor)
        )
        return executableSignatureCache.putIfAbsent(constructor, built) ?: built
    }

    private fun javaMethodType(methods: List<Method>, metadataList: List<JavaSignatureMetadata>): Type {
        return when (methods.size) {
            0 -> FunctionType(returnType = UnknownType)
            1 -> methodSignature(methods[0])
            else -> JavaOverloadType(
                javaName = javaTypeNameFor(methods[0].declaringClass),
                overloadName = methods[0].name,
                callSignatures = methods.map(::methodSignature),
                signatureMetadata = metadataList
            )
        }
    }

    private fun methodSignature(method: Method): FunctionType {
        executableSignatureCache[method]?.let { return it }
        val rawTypeParams = method.typeParameters
        val built = FunctionType(
            parameters = executableParameters(method),
            returnType = javaTypeToType(method.genericReturnType),
            typeParameters = if (rawTypeParams.isEmpty()) emptyList() else rawTypeParams.map(::javaTypeParameterFor)
        )
        return executableSignatureCache.putIfAbsent(method, built) ?: built
    }

    private fun executableParameters(executable: Executable): List<FunctionParameter> {
        val paramCount = executable.parameterCount
        if (paramCount == 0) return emptyList()
        val parameterTypes = executable.parameterTypes
        val genericParameterTypes = executable.genericParameterTypes
        val isVarArgs = executable.isVarArgs
        val lastIdx = paramCount - 1
        return List(paramCount) { index ->
            val argName = if (index < ARG_NAMES.size) ARG_NAMES[index] else "arg${index + 1}"
            FunctionParameter(
                name = argName,
                type = javaTypeToType(genericParameterTypes.getOrNull(index) ?: parameterTypes[index]),
                vararg = isVarArgs && index == lastIdx
            )
        }
    }

    private fun javaSignatureMetadata(executable: Executable): JavaSignatureMetadata {
        signatureMetadataCache[executable]?.let { return it }
        val rawTypeParams = executable.typeParameters
        val paramCount = executable.parameterCount
        val genericParamNames = if (paramCount == 0) {
            emptyList()
        } else {
            executable.genericParameterTypes.map { it.typeName }
        }
        val built = JavaSignatureMetadata(
            isVarArgs = executable.isVarArgs,
            typeParameters = if (rawTypeParams.isEmpty()) emptyList() else rawTypeParams.map(::javaTypeParameterFor),
            genericParameterTypeNames = genericParamNames,
            genericReturnTypeName = (executable as? Method)?.genericReturnType?.typeName
        )
        return signatureMetadataCache.putIfAbsent(executable, built) ?: built
    }

    private fun javaTypeToType(
        type: ReflectType,
        resolvingTypeParameters: Set<String> = emptySet()
    ): Type {
        return when (type) {
            is Class<*> -> javaClassToType(type, resolvingTypeParameters)
            is ParameterizedType -> javaParameterizedTypeToType(type, resolvingTypeParameters)
            is TypeVariable<*> -> TypeParameterType(
                name = type.name,
                constraint = if (type.name in resolvingTypeParameters) {
                    null
                } else {
                    type.bounds.firstKnownBoundType(resolvingTypeParameters + type.name)
                }
            )
            is GenericArrayType -> ArrayType(javaTypeToType(type.genericComponentType, resolvingTypeParameters))
            is WildcardType -> type.upperBounds.firstKnownBoundType(resolvingTypeParameters) ?: UnknownType
            else -> UnknownType
        }
    }

    private fun javaClassToType(type: Class<*>, resolvingTypeParameters: Set<String>): Type {
        return when {
            type == Void.TYPE -> PrimitiveType.VOID
            type == java.lang.Boolean.TYPE || type == java.lang.Boolean::class.java -> PrimitiveType.BOOLEAN
            type == java.lang.Byte.TYPE || type == java.lang.Short.TYPE || type == java.lang.Integer.TYPE ||
                type == java.lang.Long.TYPE || type == java.lang.Float.TYPE || type == java.lang.Double.TYPE ||
                Number::class.java.isAssignableFrom(type) -> PrimitiveType.NUMBER
            type == java.lang.Character.TYPE || type == Char::class.java || type == String::class.java ||
                CharSequence::class.java.isAssignableFrom(type) -> PrimitiveType.STRING
            type.isArray -> ArrayType(
                type.componentType?.let { javaTypeToType(it, resolvingTypeParameters) } ?: PrimitiveType.ANY
            )
            type.isPrimitive -> PrimitiveType.ANY
            else -> JavaInstanceType(typeReferenceForJavaClass(type))
        }
    }

    private fun javaParameterizedTypeToType(type: ParameterizedType, resolvingTypeParameters: Set<String>): Type {
        val rawClass = type.rawType as? Class<*> ?: return UnknownType
        val rawType = javaClassToType(rawClass, resolvingTypeParameters)
        val typeArguments = type.actualTypeArguments.map { javaTypeToType(it, resolvingTypeParameters) }
        return when (rawType) {
            is JavaInstanceType -> rawType.copy(typeArguments = typeArguments)
            else -> rawType
        }
    }

    private fun Array<ReflectType>.firstKnownBoundType(resolvingTypeParameters: Set<String>): Type? {
        return firstOrNull { it != Any::class.java }?.let { javaTypeToType(it, resolvingTypeParameters) }
    }

    private fun javaTypeParameterFor(parameter: TypeVariable<*>): TypeParameterType {
        return TypeParameterType(
            name = parameter.name,
            constraint = parameter.bounds.firstKnownBoundType(setOf(parameter.name))
        )
    }

    private fun typeReferenceForJavaClass(type: Class<*>): JavaClassType =
        classReferenceCache.computeIfAbsent(type) { clazz ->
            JavaClassType(
                javaName = javaTypeNameFor(clazz),
                typeParameters = clazz.typeParameters.map { TypeParameterType(name = it.name) }
            )
        }

    private fun javaTypeNameFor(type: Class<*>): JavaTypeName =
        javaTypeNameCache.computeIfAbsent(type, ::buildJavaTypeName)

    private fun buildJavaTypeName(type: Class<*>): JavaTypeName {
        val packageName = type.`package`?.name.orEmpty()
        val binaryClassName = type.name.removePrefix(packageName.takeIf(String::isNotEmpty)?.let { "$it." } ?: "")
        val simpleNames = binaryClassName
            .split('$')
            .filter(String::isNotBlank)
            .ifEmpty { listOf(type.simpleName.takeIf(String::isNotBlank) ?: type.name) }
        return JavaTypeName(
            packageName = packageName,
            simpleNames = simpleNames,
            binaryName = type.name,
            canonicalName = type.canonicalName ?: type.name.replace('$', '.')
        )
    }

    companion object {
        private const val MAX_REFLECTED_INNER_CLASS_DEPTH = 1
        private const val MAX_DEEP_HIERARCHY_EXPAND_DEPTH = 2
        private const val MAX_HIERARCHY_SKELETON_DEPTH = 16
        private val ARG_NAMES = Array(16) { "arg${it + 1}" }
    }
}
