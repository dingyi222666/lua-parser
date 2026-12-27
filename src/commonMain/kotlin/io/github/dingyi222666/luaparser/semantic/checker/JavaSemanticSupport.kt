package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol
import io.github.dingyi222666.luaparser.semantic.types.model.AppliedType
import io.github.dingyi222666.luaparser.semantic.types.model.ArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.CallableType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.CustomType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.IntersectionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaConstructorType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceMemberType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaMemberKind
import io.github.dingyi222666.luaparser.semantic.types.model.JavaMemberType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaOverloadType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaPrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaSignatureMetadata
import io.github.dingyi222666.luaparser.semantic.types.model.JavaTypeName
import io.github.dingyi222666.luaparser.semantic.types.model.javaVarargElementType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.OverloadedFunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.TableType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.TypeParameterType
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import io.github.dingyi222666.luaparser.semantic.types.model.VarargType
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeRelations
import io.github.dingyi222666.luaparser.semantic.types.resolve.isAssignableFrom
import io.github.dingyi222666.luaparser.semantic.types.resolve.unionTypeOf

internal typealias JavaImportResolver = ((String) -> WorkspaceImportedSymbol?)?

internal fun ModuleType.javaInstanceSurface(): Type? {
    return when (val classSurface = fields["__class"]) {
        is JavaClassType -> JavaInstanceType(classSurface)
        is Type -> classSurface
        else -> null
    }
}

internal fun ModuleType.javaClassSurface(): JavaClassType? {
    return when (val classSurface = fields["__class"]) {
        is JavaClassType -> classSurface
        is JavaInstanceType -> classSurface.classType
        else -> null
    }
}

internal fun ModuleType.isJavaBackedModule(): Boolean = fields.containsKey("__class")

internal fun ClassType.isJavaProviderClassReference(): Boolean {
    return javaClassName != null || name.contains('.') || name.contains('$')
}

/**
 * Conservative readable JavaBean property surface derived from unambiguous getter methods.
 *
 * [setterName] is informational only for now: member/completion export remains read-alias-only
 * (TASK-151/TASK-177). Assignable setter/write-through semantics are intentionally deferred.
 */
internal data class JavaBeanPropertySurface(
    val name: String,
    val valueType: Type,
    val getterName: String,
    val setterName: String? = null
)

internal fun Type.isJavaListenerAssignableFrom(source: Type): Boolean {
    val methods = javaListenerMethods() ?: return false
    return when (source) {
        is CallableType -> methods.values.any { listenerCallbackAssignable(it, source) }
        is TableType -> listenerTableAssignable(methods, source.fields + source.methods)
        is ModuleType -> listenerTableAssignable(methods, source.fields + source.methods)
        else -> false
    }
}

private fun listenerTableAssignable(methods: Map<String, CallableType>, callbacks: Map<String, Type>): Boolean =
    callbacks.all { (name, callback) ->
        val method = methods[name] ?: return@all false
        val callable = callback as? CallableType ?: return@all false
        listenerCallbackAssignable(method, callable)
    }

/** Lua functions may ignore trailing callback arguments; declared arguments remain checked. */
private fun listenerCallbackAssignable(method: CallableType, callback: CallableType): Boolean =
    callback.callSignatures.all { signature ->
        method.callSignatures.any { expected ->
            signature.parameters.size <= expected.parameters.size &&
                signature.parameters.zip(expected.parameters).all { (accepted, provided) ->
                    accepted.type.isAssignableFrom(provided.type)
                } && (expected.returnType == PrimitiveType.VOID || expected.returnType.isAssignableFrom(signature.returnType))
        }
    }

/**
 * Conservatively accepts Lua table / array argument shapes for Java array, List, and Map
 * parameters when element / key / value types are statically known. Named-key / mixed tables
 * and raw/wildcard element types (List, Object) remain non-assignable so call checking and
 * Java chain recovery degrade to diagnostics / unknown rather than inventing precise
 * method returns (TASK-658).
 */
internal fun Type.isJavaContainerAssignableFrom(source: Type): Boolean {
    return TypeRelations.isJavaContainerAssignable(this, source) ||
        isLuaJavaInteropParameterAssignableFrom(source)
}

/**
 * In LuaJava, Lua `nil` is Java `null` and is valid for any Java reference / array / String
 * parameter, while remaining invalid for Java primitive parameters (`int`, `boolean`, `float`,
 * etc.) and for plain Lua `string` parameters outside Java calls.
 */
internal fun Type.isJavaNullAssignableSlot(isJavaCall: Boolean): Boolean = when (this) {
    is JavaPrimitiveType -> false
    is JavaInstanceType, is JavaArrayType, is JavaClassType -> true
    is UnionType -> types.any { it.isJavaNullAssignableSlot(isJavaCall) }
    PrimitiveType.STRING -> isJavaCall
    is ArrayType, is ClassType, is CustomType -> isJavaCall
    else -> false
}

/**
 * Returns the single non-Object abstract/interface method of a Java SAM interface (e.g.
 * `View.OnClickListener`, `View.OnTouchListener`, `CompoundButton.OnCheckedChangeListener`,
 * `LuaBroadcastReceiver.OnReceiveListener`, `Runnable`), hydrated for contextual callback
 * parameter inference.
 */
internal fun JavaInstanceType.javaSamMethod(resolveImportTarget: JavaImportResolver = null): CallableType? {
    if (classType.constructors.isNotEmpty || classType.superClass != null) {
        return null
    }
    val methods = classType.allInstanceMembers().values.filter { member ->
        member.memberKind == JavaMemberKind.METHOD &&
            member.owner.binaryName != "java.lang.Object" &&
            member.memberName !in objectMethodNames
    }
    val single = methods.singleOrNull() ?: return null
    return single.valueType.withJavaCallableSurface(
        resolveImportTarget = resolveImportTarget,
        signatureMetadata = single.signatureMetadata
    ) as? CallableType
}

/** Checks whether this [JavaInstanceType] is [targetBinaryName] or inherits/implements it. */
internal fun JavaInstanceType.isSubtypeOfJavaBinaryName(targetBinaryName: String): Boolean {
    fun visit(current: JavaClassType?, visited: MutableSet<String>): Boolean {
        current ?: return false
        val binary = current.javaName.binaryName
        if (!visited.add(binary)) return false
        if (binary == targetBinaryName || current.javaName.canonicalName == targetBinaryName) return true
        if (visit(current.superClass, visited)) return true
        return current.interfaces.any { visit(it, visited) }
    }
    return visit(classType, linkedSetOf())
}

/**
 * Models AndroLua+ / LuaJava runtime conversions for constructors and methods accepting
 * `com.luajava.LuaObject`, `com.luajava.LuaTable`, `com.luajava.LuaFunction`, and
 * `com.androlua.LuaContext` (e.g. `LuaAdapter`, `LuaArrayAdapter`, `LuaTimer`, `LuaThread`,
 * `LuaRunnable`, `LuaDrawable`).
 */
private fun Type.isLuaJavaInteropParameterAssignableFrom(source: Type): Boolean {
    val targetBinaryName = when (this) {
        is JavaInstanceType -> javaName.binaryName
        is JavaClassType -> javaName.binaryName
        is ClassType -> javaClassName ?: name
        is CustomType -> name
        else -> return false
    }
    if (source is UnionType) {
        return source.types.isNotEmpty() && source.types.all { branch ->
            branch == PrimitiveType.NIL || isLuaJavaInteropParameterAssignableFrom(branch)
        }
    }
    return when (targetBinaryName) {
        "com.luajava.LuaObject" -> true
        "com.luajava.LuaTable" -> when (source) {
            is TableType, is ArrayType, is ClassType, is ModuleType -> true
            PrimitiveType.TABLE -> true
            is CustomType -> source.name in LUA_TABLE_CUSTOM_TYPE_NAMES
            is JavaInstanceType -> source.javaName.binaryName == "com.luajava.LuaTable"
            else -> false
        }
        "com.luajava.LuaFunction" -> when (source) {
            is CallableType -> true
            PrimitiveType.FUNCTION -> true
            is JavaInstanceType -> source.javaName.binaryName == "com.luajava.LuaFunction"
            else -> false
        }
        "com.androlua.LuaContext" -> when (source) {
            is JavaInstanceType -> source.javaName.binaryName in ANDROLUA_CONTEXT_JAVA_NAMES
            is ClassType -> source.name in ANDROLUA_CONTEXT_CLASS_NAMES ||
                source.javaClassName in ANDROLUA_CONTEXT_JAVA_NAMES
            is CustomType -> source.name in ANDROLUA_CONTEXT_CLASS_NAMES ||
                source.name in ANDROLUA_CONTEXT_JAVA_NAMES
            else -> false
        }
        else -> false
    }
}

private val LUA_TABLE_CUSTOM_TYPE_NAMES: Set<String> = setOf("LuaLayoutSpec", "LuaLayoutIds")

private val ANDROLUA_CONTEXT_JAVA_NAMES: Set<String> = setOf(
    "com.androlua.LuaContext",
    "com.androlua.LuaActivity",
    "com.androlua.LuaService",
    "com.androlua.LuaActivityX"
)

private val ANDROLUA_CONTEXT_CLASS_NAMES: Set<String> = setOf(
    "LuaContext",
    "LuaActivity",
    "LuaService",
    "AndroidLuaContext"
)

internal fun JavaClassType.resolveStaticJavaBeanProperty(propertyName: String): JavaBeanPropertySurface? {
    return resolveJavaBeanProperty(propertyName, allStaticMembers())
}

internal fun JavaInstanceType.resolveInstanceJavaBeanProperty(propertyName: String): JavaBeanPropertySurface? {
    val members = allInstanceMembers()
    return resolveJavaBeanProperty(propertyName, members)
        ?: resolveAluaEventListenerProperty(propertyName, members)
        ?: resolveWriteOnlyJavaBeanProperty(propertyName, members)
}

/**
 * Enumerates AndroLua+ write-only JavaBean property aliases (`setFoo(T)` -> `foo`) and
 * event listener property sugar (`setOn<Event>Listener(L)` -> `on<Event>`) for instance
 * member surfaces. Kept separate from [allReadableInstanceJavaBeanProperties] so strict
 * readable-bean queries keep their getter-only contract.
 */
internal fun JavaInstanceType.allAluaWritableAndEventProperties(): List<JavaBeanPropertySurface> {
    val members = allInstanceMembers()
    val result = linkedMapOf<String, JavaBeanPropertySurface>()
    members.values.forEach { member ->
        if (member.memberKind != JavaMemberKind.METHOD) return@forEach
        val methodName = member.memberName
        val paramType = javaBeanWriteOnlySetterParameterType(member) ?: return@forEach
        aluaEventListenerPropertyName(methodName)?.let { eventName ->
            if (eventName !in members && eventName !in result) {
                result[eventName] = JavaBeanPropertySurface(
                    name = eventName,
                    valueType = paramType,
                    getterName = "",
                    setterName = methodName
                )
            }
        }
        javaBeanSetterPropertyName(methodName)?.let { propName ->
            if (propName !in members && propName !in result) {
                result[propName] = JavaBeanPropertySurface(
                    name = propName,
                    valueType = paramType,
                    getterName = "",
                    setterName = methodName
                )
            }
        }
    }
    return result.values.toList()
}

/**
 * Enumerates conservative readable JavaBean property aliases for static member surfaces.
 * Direct getter/setter method names are never renamed or removed by this export.
 */
internal fun JavaClassType.allReadableStaticJavaBeanProperties(): List<JavaBeanPropertySurface> {
    return allReadableJavaBeanProperties(allStaticMembers().values)
}

/**
 * Enumerates conservative readable JavaBean property aliases for instance member surfaces.
 * Direct getter/setter method names are never renamed or removed by this export.
 */
internal fun JavaInstanceType.allReadableInstanceJavaBeanProperties(): List<JavaBeanPropertySurface> {
    return allReadableJavaBeanProperties(allInstanceMembers().values)
}

internal fun Type.hydrateJavaProviderType(resolveImportTarget: JavaImportResolver): Type {
    if (resolveImportTarget == null && this !is JavaOverloadType) {
        return this
    }
    return when (this) {
        is PrimitiveType, UnknownType, is TypeParameterType -> this
        is ModuleType -> {
            if (resolveImportTarget == null) return this
            val classType = javaClassSurface()
            if (classType != null && fields.size == 1 && methods.isEmpty()) {
                val canonical = classType.javaName.canonicalName
                val imported = resolveImportTarget(canonical)
                    ?: classType.javaName.binaryName.takeIf { it != canonical }?.let(resolveImportTarget)
                imported?.moduleType ?: this
            } else {
                this
            }
        }
        is AppliedType -> hydrateAppliedJavaProviderType(resolveImportTarget)
        is ClassType -> if (resolveImportTarget == null) this else hydrateJavaClassType(resolveImportTarget)
        is CustomType -> if (resolveImportTarget == null) this else hydrateCustomJavaProviderType(resolveImportTarget)
        is JavaClassType -> if (resolveImportTarget == null) this else hydrateJavaClassReference(resolveImportTarget)
        is JavaInstanceType -> {
            val hydratedClass = if (resolveImportTarget == null) classType else classType.hydrateJavaClassReference(resolveImportTarget)
            val hydratedArgs = hydrateTypeList(typeArguments, resolveImportTarget)
            if (hydratedClass === classType && hydratedArgs === typeArguments) {
                this
            } else {
                copy(classType = hydratedClass, typeArguments = hydratedArgs)
            }
        }
        is FunctionType -> withHydratedJavaSignature(resolveImportTarget)
        is OverloadedFunctionType -> {
            var changed = false
            val hydrated = callSignatures.map { sig ->
                val next = sig.withHydratedJavaSignature(resolveImportTarget)
                if (next !== sig) changed = true
                next
            }
            if (!changed) this else OverloadedFunctionType(callSignatures = hydrated)
        }
        is JavaConstructorType -> {
            val hydratedSig = signature.withHydratedJavaSignature(resolveImportTarget)
            if (hydratedSig === signature) this else copy(signature = hydratedSig)
        }
        is JavaOverloadType -> {
            var changed = false
            val hydrated = callSignatures.mapIndexed { index, signature ->
                val next = signature.withHydratedJavaSignature(resolveImportTarget, signatureMetadata.getOrNull(index))
                if (next !== signature) changed = true
                next
            }
            if (!changed) {
                this
            } else {
                JavaOverloadType(
                    javaName = javaName,
                    overloadName = overloadName,
                    callSignatures = hydrated,
                    signatureMetadata = signatureMetadata
                )
            }
        }
        is ArrayType -> {
            val hydratedElement = elementType.hydrateJavaProviderType(resolveImportTarget)
            if (hydratedElement === elementType) this else ArrayType(hydratedElement)
        }
        is JavaArrayType -> {
            val hydratedElement = elementType.hydrateJavaProviderType(resolveImportTarget)
            if (hydratedElement === elementType) this else JavaArrayType(elementType = hydratedElement, dimensions = dimensions)
        }
        is VarargType -> {
            val hydratedElement = elementType.hydrateJavaProviderType(resolveImportTarget)
            if (hydratedElement === elementType) this else VarargType(hydratedElement)
        }
        is UnionType -> {
            var changed = false
            val hydrated = types.mapTo(linkedSetOf()) { member ->
                val next = member.hydrateJavaProviderType(resolveImportTarget)
                if (next !== member) changed = true
                next
            }
            if (!changed) this else UnionType(hydrated)
        }
        is IntersectionType -> {
            var changed = false
            val hydrated = types.mapTo(linkedSetOf()) { member ->
                val next = member.hydrateJavaProviderType(resolveImportTarget)
                if (next !== member) changed = true
                next
            }
            if (!changed) this else IntersectionType(hydrated)
        }
        else -> this
    }
}

private fun hydrateTypeList(types: List<Type>, resolveImportTarget: JavaImportResolver): List<Type> {
    if (types.isEmpty()) return types
    var changed = false
    val result = ArrayList<Type>(types.size)
    for (type in types) {
        val next = type.hydrateJavaProviderType(resolveImportTarget)
        if (next !== type) changed = true
        result.add(next)
    }
    return if (changed) result else types
}

private fun AppliedType.hydrateAppliedJavaProviderType(resolveImportTarget: JavaImportResolver): Type {
    val hydratedArguments = hydrateTypeList(typeArguments, resolveImportTarget)
    val imported = resolveImportTarget?.invoke(baseName)
    val instance = imported?.moduleType?.javaInstanceSurface()
        ?.hydrateJavaProviderType(resolveImportTarget)
    return if (instance is JavaInstanceType) {
        instance.copy(typeArguments = hydratedArguments)
    } else if (hydratedArguments === typeArguments) {
        this
    } else {
        copy(typeArguments = hydratedArguments)
    }
}

internal fun Type.withJavaCallableSurface(
    receiverType: Type? = null,
    includeReceiver: Boolean = false,
    resolveImportTarget: JavaImportResolver = null,
    signatureMetadata: List<JavaSignatureMetadata> = emptyList()
): Type {
    return when (this) {
        is FunctionType -> withJavaCallableSignature(
            receiverType,
            includeReceiver,
            resolveImportTarget,
            signatureMetadata.firstOrNull()
        )
        is OverloadedFunctionType -> OverloadedFunctionType(
            callSignatures = callSignatures.mapIndexed { index, signature ->
                signature.withJavaCallableSignature(
                    receiverType,
                    includeReceiver,
                    resolveImportTarget,
                    signatureMetadata.getOrNull(index)
                )
            }
        )
        is JavaOverloadType -> JavaOverloadType(
            javaName = javaName,
            overloadName = overloadName,
            callSignatures = callSignatures.mapIndexed { index, signature ->
                signature.withJavaCallableSignature(
                    receiverType,
                    includeReceiver,
                    resolveImportTarget,
                    signatureMetadata.getOrNull(index) ?: this.signatureMetadata.getOrNull(index)
                )
            },
            signatureMetadata = this.signatureMetadata
        )
        else -> hydrateJavaProviderType(resolveImportTarget)
    }
}

private fun allReadableJavaBeanProperties(members: Collection<JavaMemberType>): List<JavaBeanPropertySurface> {
    val getters = linkedMapOf<String, MutableList<JavaMemberType>>()
    val setters = linkedMapOf<String, MutableList<JavaMemberType>>()
    members.forEach { member ->
        if (member.memberKind == JavaMemberKind.METHOD) {
            javaBeanGetterPropertyName(member.memberName)?.let { name ->
                getters.getOrPut(name) { mutableListOf() }.add(member)
            }
            javaBeanSetterPropertyName(member.memberName)?.let { name ->
                setters.getOrPut(name) { mutableListOf() }.add(member)
            }
        }
    }
    return getters.mapNotNull { (propertyName, candidates) ->
        resolveJavaBeanCandidates(propertyName, candidates, setters[propertyName].orEmpty())
    }
}

private fun resolveJavaBeanProperty(
    propertyName: String,
    members: Map<String, JavaMemberType>
): JavaBeanPropertySurface? {
    if (propertyName.isBlank() || members.isEmpty()) {
        return null
    }
    // Direct O(1) lookup for "get$Cap" / "is$Cap" covers every exact bean property
    // AND AndroLua capital-first spellings (e.g. `view.OnItemClickListener` -> `getOnItemClickListener`)
    // without scanning the entire member table.
    val capitalized = javaBeanUppercaseFirst(propertyName)
    val directGet = members["get$capitalized"]?.takeIf { it.memberKind == JavaMemberKind.METHOD }
    val directIs = members["is$capitalized"]?.takeIf { it.memberKind == JavaMemberKind.METHOD }

    var getterCandidates: List<JavaMemberType>? = null
    if (directGet != null || directIs != null) {
        val exactGet = directGet?.takeIf { javaBeanGetterPropertyName(it.memberName) == propertyName }
        val exactIs = directIs?.takeIf { javaBeanGetterPropertyName(it.memberName) == propertyName }
        if (exactGet != null || exactIs != null) {
            getterCandidates = when {
                exactGet != null && exactIs != null -> listOf(exactGet, exactIs)
                exactGet != null -> listOf(exactGet)
                else -> listOf(exactIs!!)
            }
        } else {
            val ciGet = directGet?.takeIf { javaBeanGetterPropertyName(it.memberName).equals(propertyName, ignoreCase = true) }
            val ciIs = directIs?.takeIf { javaBeanGetterPropertyName(it.memberName).equals(propertyName, ignoreCase = true) }
            if (ciGet != null || ciIs != null) {
                getterCandidates = when {
                    ciGet != null && ciIs != null -> listOf(ciGet, ciIs)
                    ciGet != null -> listOf(ciGet)
                    else -> listOf(ciIs!!)
                }
            }
        }
    }
    if (getterCandidates == null) {
        // Fallback for arbitrary case-insensitive spellings (e.g. mixed-case acronyms)
        // that did not match "get$Cap"/"is$Cap" directly. Pre-filter on length+prefix so
        // non-matching members allocate zero temporary strings.
        val getLen = propertyName.length + 3
        val isLen = propertyName.length + 2
        val fallback = members.values.filter { member ->
            if (member.memberKind != JavaMemberKind.METHOD) return@filter false
            val m = member.memberName
            val matchesShape = (m.length == getLen && m.startsWith("get")) ||
                (m.length == isLen && m.startsWith("is"))
            matchesShape && javaBeanGetterPropertyName(m).equals(propertyName, ignoreCase = true)
        }
        if (fallback.isEmpty()) {
            return null
        }
        getterCandidates = fallback
    }
    val setterCandidate = members["set$capitalized"]?.let(::listOf).orEmpty()
    return resolveJavaBeanCandidates(propertyName, getterCandidates, setterCandidate)
}

private fun resolveJavaBeanCandidates(
    propertyName: String,
    getterCandidates: List<JavaMemberType>,
    setterCandidates: Collection<JavaMemberType>
): JavaBeanPropertySurface? {
    val getters = getterCandidates.mapNotNull { member ->
        val returnType = javaBeanGetterReturnType(member) ?: return@mapNotNull null
        member to returnType
    }
    if (getters.size != getterCandidates.size) {
        return null
    }
    val getterTypes = getters.map { it.second }.distinct()
    if (getterTypes.size != 1) {
        return null
    }
    val getterNames = getters.map { it.first.memberName }.distinct()
    // javaBeanPropertyName never yields an empty name, but keep the guard cheap and local.
    val capitalizedName = if (propertyName.isEmpty()) propertyName else javaBeanUppercaseFirst(propertyName)
    val getterName = when {
        getterNames.size == 1 -> getterNames.single()
        getterNames.all { it == "is$capitalizedName" || it == "get$capitalizedName" } ->
            getterNames.firstOrNull { it.startsWith("is") } ?: getterNames.first()
        else -> return null
    }
    val valueType = getterTypes.single()
    val setter = javaBeanSetterFor(propertyName, valueType, setterCandidates)
    return JavaBeanPropertySurface(
        name = propertyName,
        valueType = valueType,
        getterName = getterName,
        setterName = setter?.memberName
    )
}

private fun javaBeanGetterPropertyName(methodName: String): String? {
    if (methodName == "getClass") {
        return null
    }
    val propertyPart = when {
        methodName.startsWith("get") -> methodName.removePrefix("get")
        methodName.startsWith("is") -> methodName.removePrefix("is")
        else -> return null
    }
    return javaBeanPropertyName(propertyPart)
}

private fun javaBeanSetterPropertyName(methodName: String): String? {
    if (!methodName.startsWith("set")) {
        return null
    }
    return javaBeanPropertyName(methodName.removePrefix("set"))
}

private fun javaBeanPropertyName(propertyPart: String): String? {
    if (propertyPart.isEmpty() || !propertyPart.first().isUpperCase()) {
        return null
    }
    // propertyPart[0] is already proven uppercase above; all-caps names keep their spelling.
    return if (propertyPart.length >= 2 && propertyPart[1].isUpperCase()) {
        propertyPart
    } else {
        javaBeanLowercaseFirst(propertyPart)
    }
}

private fun javaBeanLowercaseFirst(value: String): String {
    val first = value.first()
    val lowered = if (first in 'A'..'Z') {
        (first.code + ('a'.code - 'A'.code)).toChar()
    } else {
        first
    }
    return lowered + value.drop(1)
}

private fun javaBeanUppercaseFirst(value: String): String {
    val first = value.first()
    val uppered = if (first in 'a'..'z') {
        (first.code - ('a'.code - 'A'.code)).toChar()
    } else {
        first
    }
    return uppered + value.drop(1)
}

private fun javaBeanGetterReturnType(member: JavaMemberType): Type? {
    if (member.memberKind != JavaMemberKind.METHOD) {
        return null
    }
    val signatures = (member.valueType as? CallableType)?.callSignatures ?: return null
    // Conservative JavaBean getters must be an unambiguous zero-argument method surface.
    // Multi-parameter overloads under the same name (e.g. getCode() / getCode(int)) must
    // not synthesize a readable property alias — that excludes overloaded-getter cases.
    // Distinct method names such as getProperties() vs getProperty(...) remain independent.
    if (signatures.size != 1) {
        return null
    }
    val signature = signatures.single()
    if (signature.parameters.isNotEmpty()) {
        return null
    }
    if (
        signature.returnType == PrimitiveType.VOID ||
        signature.returnType == PrimitiveType.NIL ||
        signature.returnType == PrimitiveType.UNKNOWN ||
        signature.returnType == UnknownType
    ) {
        return null
    }
    if (member.memberName.startsWith("is") && signature.returnType != PrimitiveType.BOOLEAN) {
        return null
    }
    return signature.returnType
}

private fun javaBeanSetterFor(
    propertyName: String,
    valueType: Type,
    members: Collection<JavaMemberType>
): JavaMemberType? {
    val setters = members.filter { member ->
        javaBeanSetterPropertyName(member.memberName) == propertyName &&
            javaBeanSetterParameterType(member)?.let { parameterType ->
                parameterType.isAssignableFrom(valueType)
            } == true
    }
    return setters.singleOrNull()
}

private fun javaBeanSetterParameterType(member: JavaMemberType): Type? {
    if (member.memberKind != JavaMemberKind.METHOD) {
        return null
    }
    val signatures = (member.valueType as? CallableType)?.callSignatures ?: return null
    if (signatures.size != 1) {
        return null
    }
    val signature = signatures.single()
    if (signature.returnType !in setterReturnTypes || signature.parameters.size != 1) {
        return null
    }
    val parameter = signature.parameters.single()
    return parameter.type.takeUnless { parameter.vararg }
}

private fun javaBeanWriteOnlySetterParameterType(member: JavaMemberType): Type? {
    if (member.memberKind != JavaMemberKind.METHOD) {
        return null
    }
    val signatures = (member.valueType as? CallableType)?.callSignatures ?: return null
    val paramTypes = signatures.mapNotNull { signature ->
        if (signature.returnType !in setterReturnTypes || signature.parameters.size != 1) {
            return@mapNotNull null
        }
        val parameter = signature.parameters.single()
        parameter.type.takeUnless { parameter.vararg }
    }.distinct()
    return when (paramTypes.size) {
        0 -> null
        1 -> paramTypes.single()
        else -> unionTypeOf(paramTypes)
    }
}

private fun aluaEventListenerPropertyName(methodName: String): String? {
    if (!methodName.startsWith("setOn") || !methodName.endsWith("Listener")) {
        return null
    }
    val eventPart = methodName.removePrefix("setOn").removeSuffix("Listener")
    if (eventPart.isEmpty() || !eventPart.first().isUpperCase()) {
        return null
    }
    return "on$eventPart"
}

private fun resolveAluaEventListenerProperty(
    propertyName: String,
    members: Map<String, JavaMemberType>
): JavaBeanPropertySurface? {
    if (propertyName.length <= 2 || members.isEmpty()) {
        return null
    }
    val startsWithOn = (propertyName[0] == 'o' || propertyName[0] == 'O') && propertyName[1] == 'n'
    if (!startsWithOn || !propertyName[2].isUpperCase()) {
        return null
    }
    val eventPart = propertyName.substring(2)
    val setterName = "setOn${eventPart}Listener"
    val setter = members[setterName]?.takeIf { it.memberKind == JavaMemberKind.METHOD } ?: return null
    val valueType = javaBeanWriteOnlySetterParameterType(setter) ?: return null
    return JavaBeanPropertySurface(
        name = "on$eventPart",
        valueType = valueType,
        getterName = "",
        setterName = setter.memberName
    )
}

private fun resolveWriteOnlyJavaBeanProperty(
    propertyName: String,
    members: Map<String, JavaMemberType>
): JavaBeanPropertySurface? {
    if (propertyName.isBlank() || members.isEmpty()) {
        return null
    }
    val capitalized = javaBeanUppercaseFirst(propertyName)
    val setLen = propertyName.length + 3
    val setter = members["set$capitalized"]?.takeIf { it.memberKind == JavaMemberKind.METHOD }
        ?: members.values.firstOrNull { member ->
            if (member.memberKind != JavaMemberKind.METHOD) return@firstOrNull false
            val m = member.memberName
            m.length == setLen && m.startsWith("set") &&
                javaBeanSetterPropertyName(m).equals(propertyName, ignoreCase = true)
        }
        ?: return null
    val valueType = javaBeanWriteOnlySetterParameterType(setter) ?: return null
    val canonicalName = javaBeanSetterPropertyName(setter.memberName) ?: propertyName
    return JavaBeanPropertySurface(
        name = canonicalName,
        valueType = valueType,
        getterName = "",
        setterName = setter.memberName
    )
}

private fun Type.javaListenerMethods(): Map<String, CallableType>? {
    val instanceType = this as? JavaInstanceType ?: return null
    val classType = instanceType.classType
    if (classType.constructors.isNotEmpty || classType.superClass != null) return null
    if (!classType.javaName.simpleName.endsWith("Listener") && !classType.javaName.simpleName.endsWith("Callback")) {
        return null
    }
    val methods = classType.allInstanceMembers().values.filter { member ->
        member.memberKind == JavaMemberKind.METHOD &&
            member.owner.binaryName != "java.lang.Object" && member.memberName !in objectMethodNames
    }
    if (methods.isEmpty()) return null
    return methods.associate { member ->
        val callable = member.valueType as? CallableType ?: return null
        member.memberName to callable
    }
}

private val setterReturnTypes: Set<Type> = setOf(PrimitiveType.VOID, PrimitiveType.NIL)
private val receiverParameterNames: Set<String> = setOf("self", "this")

private val objectMethodNames = setOf(
    "equals",
    "getClass",
    "hashCode",
    "notify",
    "notifyAll",
    "toString",
    "wait"
)

private fun ClassType.hydrateJavaClassType(resolveImportTarget: JavaImportResolver): Type {
    val targetName = javaClassName ?: name.takeIf { it.contains('.') || it.contains('$') } ?: return this
    val reflected = (resolveImportTarget?.invoke(targetName)
        ?.moduleType
        ?.javaInstanceSurface()
        ?.hydrateJavaProviderType(resolveImportTarget)
        as? JavaInstanceType)
        // The AndroLua runtime jar is not loadable as dex on an Android host.
        // Keep the declared framework parent instead of dropping its members.
        ?: superType?.reflectedJavaParent(resolveImportTarget)
        ?: superClass?.reflectedJavaParent(resolveImportTarget)
        ?: return this
    val owner = reflected.classType.javaName
    val declaredMembers = buildMap {
        getAllFields().forEach { (memberName, memberType) ->
            put(
                memberName,
                JavaInstanceMemberType(
                    owner = owner,
                    memberName = memberName,
                    valueType = memberType,
                    memberKind = JavaMemberKind.FIELD
                )
            )
        }
        getAllMethods().forEach { (memberName, memberType) ->
            put(
                memberName,
                JavaInstanceMemberType(
                    owner = owner,
                    memberName = memberName,
                    valueType = memberType,
                    memberKind = JavaMemberKind.METHOD
                )
            )
        }
    }
    return reflected.copy(
        classType = reflected.classType.copy(
            instanceMembers = reflected.classType.instanceMembers + declaredMembers
        ),
        javaName = if (javaClassName != null && name != targetName) {
            JavaTypeName(simpleNames = listOf(name))
        } else {
            reflected.javaName
        }
    )
}

private fun Type.reflectedJavaParent(resolveImportTarget: JavaImportResolver): JavaInstanceType? = when (this) {
    is UnionType -> types.firstNotNullOfOrNull { it.reflectedJavaParent(resolveImportTarget) }
    is IntersectionType -> types.firstNotNullOfOrNull { it.reflectedJavaParent(resolveImportTarget) }
    else -> hydrateJavaProviderType(resolveImportTarget) as? JavaInstanceType
}

private fun CustomType.hydrateCustomJavaProviderType(resolveImportTarget: JavaImportResolver): Type {
    if (!name.contains('.') && !name.contains('$')) {
        if (name.firstOrNull()?.isUpperCase() != true) {
            return this
        }
        val hydrated = resolveImportTarget?.invoke(name)
            ?.moduleType
            ?.javaInstanceSurface()
            ?.hydrateJavaProviderType(resolveImportTarget)
            as? JavaInstanceType
        return hydrated?.takeIf { it.allInstanceMembers().isNotEmpty() } ?: this
    }
    return resolveImportTarget?.invoke(name)
        ?.moduleType
        ?.javaInstanceSurface()
        ?.hydrateJavaProviderType(resolveImportTarget)
        ?: this
}

private fun JavaClassType.hydrateJavaClassReference(resolveImportTarget: JavaImportResolver): JavaClassType {
    if (staticMembers.isNotEmpty() || instanceMembers.isNotEmpty() || constructors.isNotEmpty || superClass != null || interfaces.isNotEmpty()) {
        return this
    }
    val canonical = javaName.canonicalName
    val imported = resolveImportTarget?.invoke(canonical)
        ?: javaName.binaryName.takeIf { it != canonical }?.let { resolveImportTarget?.invoke(it) }
        ?: return this
    return imported.moduleType.javaClassSurface() ?: this
}

private fun FunctionType.withHydratedJavaSignature(
    resolveImportTarget: JavaImportResolver,
    signatureMetadata: JavaSignatureMetadata? = null
): FunctionType {
    var paramsChanged = false
    val hydratedParameters = if (parameters.isEmpty()) {
        parameters
    } else {
        parameters.map { parameter ->
            val hydratedType = parameter.type.hydrateJavaProviderType(resolveImportTarget)
            if (hydratedType === parameter.type) {
                parameter
            } else {
                paramsChanged = true
                parameter.copy(type = hydratedType)
            }
        }
    }
    val hydratedReturnType = javaMetadataReturnTypeIfNeeded(returnType, signatureMetadata, resolveImportTarget)
        ?: returnType.hydrateJavaProviderType(resolveImportTarget)
    var typeParamsChanged = false
    val hydratedTypeParameters = if (typeParameters.isEmpty()) {
        typeParameters
    } else {
        typeParameters.map { typeParam ->
            val next = typeParam.hydrateJavaTypeParameter(resolveImportTarget)
            if (next !== typeParam) typeParamsChanged = true
            next
        }
    }
    if (!paramsChanged && hydratedReturnType === returnType && !typeParamsChanged) {
        return this
    }
    return FunctionType(
        parameters = if (paramsChanged) hydratedParameters else parameters,
        returnType = hydratedReturnType,
        typeParameters = if (typeParamsChanged) hydratedTypeParameters else typeParameters
    )
}

private fun FunctionType.withJavaCallableSignature(
    receiverType: Type?,
    includeReceiver: Boolean,
    resolveImportTarget: JavaImportResolver,
    signatureMetadata: JavaSignatureMetadata? = null
): FunctionType {
    val javaParameters = parameters.withJavaCallableParameters(resolveImportTarget).let { resolved ->
        if (!includeReceiver || receiverType == null) {
            resolved
        } else if (hasCompatibleReceiverParameter(resolved, receiverType)) {
            resolved
        } else {
            listOf(FunctionParameter(name = "this", type = receiverType.hydrateJavaProviderType(resolveImportTarget))) + resolved
        }
    }
    val javaReturnType = javaMetadataReturnType(signatureMetadata, resolveImportTarget)
        ?: returnType.hydrateJavaProviderType(resolveImportTarget)
    val javaTypeParameters = if (typeParameters.isEmpty()) {
        typeParameters
    } else {
        typeParameters.map { it.hydrateJavaTypeParameter(resolveImportTarget) }
    }
    if (javaParameters === parameters && javaReturnType === returnType && javaTypeParameters === typeParameters) {
        return this
    }
    return FunctionType(
        parameters = javaParameters,
        returnType = javaReturnType,
        typeParameters = javaTypeParameters
    )
}

private fun TypeParameterType.hydrateJavaTypeParameter(resolveImportTarget: JavaImportResolver): TypeParameterType {
    val nextConstraint = constraint?.hydrateJavaProviderType(resolveImportTarget)
    val nextDefault = defaultType?.hydrateJavaProviderType(resolveImportTarget)
    if (nextConstraint === constraint && nextDefault === defaultType) {
        return this
    }
    return copy(constraint = nextConstraint, defaultType = nextDefault)
}

private fun List<FunctionParameter>.withJavaCallableParameters(resolveImportTarget: JavaImportResolver): List<FunctionParameter> {
    if (isEmpty()) {
        return this
    }
    var changed = false
    val result = mapIndexed { index, parameter ->
        val hydratedType = parameter.type.hydrateJavaProviderType(resolveImportTarget)
        if (!parameter.vararg || index != lastIndex) {
            if (hydratedType === parameter.type) {
                return@mapIndexed parameter
            }
            changed = true
            return@mapIndexed parameter.copy(type = hydratedType)
        }

        val targetType = when (hydratedType) {
            is VarargType -> hydratedType.elementType
            else -> hydratedType.javaVarargElementType() ?: hydratedType
        }
        if (targetType === parameter.type) {
            parameter
        } else {
            changed = true
            parameter.copy(type = targetType, vararg = true)
        }
    }
    return if (changed) result else this
}

private fun hasCompatibleReceiverParameter(parameters: List<FunctionParameter>, receiverType: Type): Boolean {
    val firstParameter = parameters.firstOrNull() ?: return false
    return firstParameter.name in receiverParameterNames &&
        (firstParameter.type === receiverType || firstParameter.type.isAssignableFrom(receiverType))
}

private fun javaMetadataReturnTypeIfNeeded(
    existingReturnType: Type,
    signatureMetadata: JavaSignatureMetadata?,
    resolveImportTarget: JavaImportResolver
): Type? {
    val typeName = signatureMetadata?.genericReturnTypeName ?: return null
    if (existingReturnType is JavaInstanceType &&
        existingReturnType.typeArguments.isEmpty() &&
        '<' !in typeName &&
        !typeName.endsWith("[]")
    ) {
        val cls = existingReturnType.classType
        if (cls.staticMembers.isNotEmpty() || cls.instanceMembers.isNotEmpty() ||
            cls.constructors.isNotEmpty || cls.superClass != null || cls.interfaces.isNotEmpty()
        ) {
            val normalized = normalizeJavaMetadataTypeName(typeName)
            if (normalized == existingReturnType.javaName.canonicalName ||
                normalized == existingReturnType.javaName.binaryName
            ) {
                return existingReturnType
            }
        }
    }
    return javaMetadataType(typeName, resolveImportTarget)
}

private fun javaMetadataReturnType(
    signatureMetadata: JavaSignatureMetadata?,
    resolveImportTarget: JavaImportResolver
): Type? {
    val typeName = signatureMetadata?.genericReturnTypeName ?: return null
    return javaMetadataType(typeName, resolveImportTarget)
}

private fun javaMetadataType(typeName: String, resolveImportTarget: JavaImportResolver): Type? {
    val normalized = normalizeJavaMetadataTypeName(typeName)
    val arrayElementName = normalized.removeSuffix("[]").takeIf { it.length != normalized.length }
    if (arrayElementName != null) {
        return javaMetadataType(arrayElementName, resolveImportTarget)?.let { JavaArrayType(it) }
    }
    val genericStart = normalized.indexOf('<')
    if (genericStart >= 0 && normalized.endsWith('>')) {
        val baseName = normalized.substring(0, genericStart).trim()
        val arguments = splitJavaMetadataTypeArguments(
            normalized.substring(genericStart + 1, normalized.length - 1)
        ).map { javaMetadataType(it, resolveImportTarget) ?: return null }
        val baseType = javaMetadataReferenceType(baseName, resolveImportTarget) ?: return null
        return if (baseType is JavaInstanceType && arguments.isNotEmpty()) {
            baseType.copy(typeArguments = arguments)
        } else {
            baseType
        }
    }
    primitiveJavaMetadataType(normalized)?.let { return it }
    return javaMetadataReferenceType(normalized, resolveImportTarget)
}

private fun splitJavaMetadataTypeArguments(typeArguments: String): List<String> {
    val result = mutableListOf<String>()
    var depth = 0
    var start = 0
    typeArguments.forEachIndexed { index, char ->
        when (char) {
            '<' -> depth++
            '>' -> depth--
            ',' -> if (depth == 0) {
                result += typeArguments.substring(start, index).trim()
                start = index + 1
            }
        }
    }
    result += typeArguments.substring(start).trim()
    return result.filter(String::isNotEmpty)
}

private fun primitiveJavaMetadataType(typeName: String): Type? {
    return when (typeName) {
        "void" -> PrimitiveType.VOID
        "java.lang.Void" -> PrimitiveType.NIL
        "boolean", "java.lang.Boolean" -> PrimitiveType.BOOLEAN
        "byte", "short", "int", "long", "float", "double",
        "java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long",
        "java.lang.Float", "java.lang.Double", "java.lang.Number" -> PrimitiveType.NUMBER
        "char", "java.lang.Character", "java.lang.String", "java.lang.CharSequence" -> PrimitiveType.STRING
        "java.lang.Object" -> UnknownType
        else -> null
    }
}

private fun javaMetadataReferenceType(typeName: String, resolveImportTarget: JavaImportResolver): Type? {
    if (!typeName.contains('.')) {
        return null
    }
    val javaName = javaTypeNameFromMetadata(typeName) ?: return null
    val canonical = javaName.canonicalName
    val imported = resolveImportTarget?.invoke(canonical)
        ?: javaName.binaryName.takeIf { it != canonical }?.let { resolveImportTarget?.invoke(it) }
    return imported?.moduleType?.javaInstanceSurface()
        ?.hydrateJavaProviderType(resolveImportTarget)
        ?.let { type ->
            if (type is JavaInstanceType) type.copy(javaName = javaName) else type
        }
        ?: JavaInstanceType(JavaClassType(javaName = javaName))
}

private fun normalizeJavaMetadataTypeName(typeName: String): String {
    var normalized = typeName
        .removePrefix("class ")
        .removePrefix("interface ")
        .trim()
    while (normalized.startsWith("? extends ")) {
        normalized = normalized.removePrefix("? extends ").trim()
    }
    while (normalized.startsWith("? super ")) {
        normalized = normalized.removePrefix("? super ").trim()
    }
    return normalized.trim()
}

private fun javaTypeNameFromMetadata(typeName: String): JavaTypeName? {
    val rawParts = typeName
        .replace('$', '.')
        .split('.')
        .filter(String::isNotBlank)
    if (rawParts.isEmpty()) {
        return null
    }
    val classStart = rawParts.indexOfFirst { part -> part.firstOrNull()?.isUpperCase() == true }
        .takeIf { it >= 0 }
        ?: rawParts.lastIndex
    val packageName = rawParts.take(classStart).joinToString(".")
    val simpleNames = rawParts.drop(classStart)
    if (simpleNames.isEmpty()) {
        return null
    }
    val classBinaryName = simpleNames.joinToString("\$")
    val classCanonicalName = simpleNames.joinToString(".")
    val canonicalName = if ('$' in typeName) {
        typeName
    } else {
        packageName.takeIf(String::isNotEmpty)?.let { "$it.$classCanonicalName" } ?: classCanonicalName
    }
    return JavaTypeName(
        packageName = packageName,
        simpleNames = simpleNames,
        binaryName = packageName.takeIf(String::isNotEmpty)?.let { "$it.$classBinaryName" } ?: classBinaryName,
        canonicalName = canonicalName
    )
}
