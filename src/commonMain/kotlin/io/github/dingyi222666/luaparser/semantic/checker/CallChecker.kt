package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.ScopeId
import io.github.dingyi222666.luaparser.semantic.comments.MethodTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.OverloadTagSyntax
import io.github.dingyi222666.luaparser.semantic.types.model.CallableType
import io.github.dingyi222666.luaparser.semantic.types.model.AppliedType
import io.github.dingyi222666.luaparser.semantic.types.model.ArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.CustomType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.IntersectionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaConstructorType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaOverloadType
import io.github.dingyi222666.luaparser.semantic.types.model.LiteralType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.MultiReturnType
import io.github.dingyi222666.luaparser.semantic.types.model.NeverType
import io.github.dingyi222666.luaparser.semantic.types.model.OverloadedFunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.TableType
import io.github.dingyi222666.luaparser.semantic.types.model.TupleType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.TypeParameterType
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import io.github.dingyi222666.luaparser.semantic.types.model.VarargType
import io.github.dingyi222666.luaparser.semantic.types.resolve.DocFunctionTypeSyntaxParser
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeExpansion
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeResolutionContext
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeSubstitutor
import io.github.dingyi222666.luaparser.semantic.types.resolve.intersectionTypeOf
import io.github.dingyi222666.luaparser.semantic.types.resolve.isAssignableFrom
import io.github.dingyi222666.luaparser.semantic.types.resolve.unionTypeOf
import io.github.dingyi222666.luaparser.semantic.types.syntax.ArrayTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.FunctionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.GenericTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IdentifierObjectFieldNameSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IndexTableTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IntersectionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.LiteralTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.MultiReturnTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.NamedTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.NullableTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.ObjectTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.QuotedObjectFieldNameSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TupleTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.UnionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.VarargTypeSyntax

class CallChecker(
    private val binder: BinderPassResult
) {
    private val docFunctionTypeSyntaxParser = DocFunctionTypeSyntaxParser()

    fun resolveCallable(type: Type, lexicalScopeId: ScopeId, declaration: BinderDeclaration? = null): CallableResolution {
        val normalized = ValueSequence.of(type).collapseToSingle().typeAt(0)
        val callable = asCallableType(normalized, lexicalScopeId, hashSetOf())
            ?: resolveDeclarationFallbackOverloads(declaration, lexicalScopeId)
            ?: return CallableResolution(normalizedType = normalized, failureReason = CallFailureReason.NON_CALLABLE)
        val extraOverloads = resolveOverloadSignatures(declaration)
        val baseSignatures = callable.callSignatures
        if (extraOverloads.isEmpty() && baseSignatures.size == 1) {
            val single = baseSignatures.single()
            return CallableResolution(
                callableType = single,
                normalizedType = normalized,
                signatures = baseSignatures
            )
        }
        val signatures = if (extraOverloads.isEmpty()) {
            baseSignatures.distinct()
        } else {
            buildList(baseSignatures.size + extraOverloads.size) {
                addAll(baseSignatures)
                addAll(extraOverloads)
            }.distinct()
        }
        val finalCallable: CallableType = when (signatures.size) {
            1 -> signatures.single()
            else -> OverloadedFunctionType(signatures)
        }
        return CallableResolution(
            callableType = finalCallable,
            normalizedType = normalized,
            signatures = finalCallable.callSignatures
        )
    }

    fun checkCallValues(
        callableType: Type,
        argumentValues: List<ValueSequence>,
        lexicalScopeId: ScopeId,
        declaration: BinderDeclaration? = null,
        preResolved: CallableResolution? = null,
        isJavaCall: Boolean = false
    ): CallResolution {
        val argumentTypes = mutableListOf<Type>()
        argumentValues.forEach { it.appendToCallArguments(argumentTypes) }
        return checkCall(
            callableType,
            argumentTypes,
            lexicalScopeId,
            declaration,
            preResolved = preResolved,
            isJavaCall = isJavaCall
        )
    }

    fun checkCall(
        callableType: Type,
        argumentTypes: List<Type>,
        lexicalScopeId: ScopeId,
        declaration: BinderDeclaration? = null,
        allowIncomplete: Boolean = false,
        preResolved: CallableResolution? = null,
        isJavaCall: Boolean = false
    ): CallResolution {
        val callableResolution = preResolved ?: resolveCallable(callableType, lexicalScopeId, declaration)
        if (!callableResolution.isSuccess) {
            return CallResolution(
                callableResolution = callableResolution,
                failureReason = callableResolution.failureReason
            )
        }

        val effectiveJavaCall = isJavaCall || isJavaCallableSurface(callableResolution.normalizedType)
        val signatures = callableResolution.signatures
        if (signatures.size == 1) {
            val single = signatures[0]
            if (!isArityCompatible(single.parameters, argumentTypes.size, allowIncomplete)) {
                return CallResolution(
                    callableResolution = callableResolution,
                    failureReason = CallFailureReason.NO_MATCHING_SIGNATURE
                )
            }
            val candidate = rankSignature(
                instantiateGenericSignature(single, argumentTypes),
                argumentTypes,
                0,
                allowIncomplete,
                effectiveJavaCall
            ) ?: return CallResolution(
                callableResolution = callableResolution,
                failureReason = CallFailureReason.NO_MATCHING_SIGNATURE
            )
            return CallResolution(
                returnType = candidate.signature.returnType,
                callableResolution = callableResolution,
                selectedSignature = candidate.signature,
                failureReason = null,
                ambiguous = false,
                selectedSignatureIndex = 0
            )
        }

        val compatible = signatures.mapIndexedNotNull { index, signature ->
            if (!isArityCompatible(signature.parameters, argumentTypes.size, allowIncomplete)) {
                return@mapIndexedNotNull null
            }
            rankSignature(
                instantiateGenericSignature(signature, argumentTypes),
                argumentTypes,
                index,
                allowIncomplete,
                effectiveJavaCall
            )
        }
        if (compatible.isEmpty()) {
            return CallResolution(
                callableResolution = callableResolution,
                failureReason = CallFailureReason.NO_MATCHING_SIGNATURE
            )
        }

        // TASK-585 method overload arity product ranking (also used by constructor surfaces):
        // 1) requiredPenalty — exact closed arity first, then optional-open, then vararg/spread
        // 2) assignabilityPenalty / exactMismatchCount — type shape
        // 3) fallbackPenalty — fine-grained unused optional / consumed vararg slots
        // 4) index — deterministic first-signature tie-break (AMBIGUOUS_MATCH when scores tie)
        val sorted = compatible.sortedWith(
            compareBy<Candidate>(
                { it.score.requiredPenalty },
                { it.score.assignabilityPenalty },
                { it.score.exactMismatchCount },
                { it.score.fallbackPenalty },
                { it.index }
            )
        )
        val best = sorted.first()
        val ties = sorted.takeWhile { it.score == best.score }
        val ambiguous = ties.size > 1
        return CallResolution(
            returnType = best.signature.returnType,
            callableResolution = callableResolution,
            selectedSignature = best.signature,
            failureReason = if (ambiguous) CallFailureReason.AMBIGUOUS_MATCH else null,
            ambiguous = ambiguous,
            selectedSignatureIndex = best.index
        )
    }

    private fun asCallableType(
        type: Type,
        lexicalScopeId: ScopeId,
        visited: MutableSet<Type>
    ): CallableType? {
        if (visited.size >= MAX_CALLABLE_CHAIN_DEPTH) return null
        val normalized = TypeExpansion.expandForSurface(type, lexicalScopeId, binder)
        if (!visited.add(normalized)) return null
        return try {
            when (normalized) {
                is CallableType -> normalized
                is TableType -> tableCallableType(normalized, lexicalScopeId, visited)
                is ClassType -> classCallableType(normalized, lexicalScopeId, visited)
                is ModuleType -> moduleCallableType(normalized, lexicalScopeId, visited)
                    ?: (normalized.fields["__class"] as? JavaClassType)
                        ?.let { asCallableType(it, lexicalScopeId, visited) }
                is TypeParameterType -> normalized.constraint?.let { asCallableType(it, lexicalScopeId, visited) }
                is UnionType -> {
                    val signatures = normalized.types.map { asCallableType(it, lexicalScopeId, visited) ?: return null }
                        .flatMap { it.callSignatures }
                    singleOrOverloaded(signatures)
                }

                is IntersectionType -> {
                    val signatures = normalized.types.mapNotNull { asCallableType(it, lexicalScopeId, visited)?.callSignatures }.flatten()
                    singleOrOverloaded(signatures)
                }

                else -> null
            }
        } finally {
            visited.remove(normalized)
        }
    }

    /** Empty is not callable; a single signature stays bare; 2+ wrap as one overload. */
    private fun singleOrOverloaded(signatures: List<FunctionType>): CallableType? = when (signatures.size) {
        0 -> null
        1 -> signatures.single()
        else -> OverloadedFunctionType(signatures)
    }

    private fun resolveOverloadSignatures(declaration: BinderDeclaration?): List<FunctionType> {
        if (declaration == null) {
            return emptyList()
        }
        if (declaration.kind != DeclarationKind.FUNCTION && declaration.kind != DeclarationKind.GLOBAL) {
            return emptyList()
        }
        return declaration.documentation?.resolvedOverloadTypes.orEmpty()
    }

    private fun resolveDeclarationFallbackOverloads(
        declaration: BinderDeclaration?,
        lexicalScopeId: ScopeId
    ): CallableType? {
        if (declaration == null) return null
        val resolved = declaration.documentation?.resolvedOverloadTypes.orEmpty()
        if (resolved.isNotEmpty()) {
            return singleOrOverloaded(resolved)
        }
        val tags = declaration.documentation?.docComment?.tags.orEmpty()
        if (tags.isEmpty()) return null
        val overloadTags = tags.takeWhile { it !is MethodTagSyntax }.filterIsInstance<OverloadTagSyntax>()
        if (overloadTags.isEmpty()) return null
        val context = TypeResolutionContext.forLexicalScope(lexicalScopeId, binder)
        val signatures = overloadTags.mapNotNull { resolveOverloadTag(it, context) }
        return singleOrOverloaded(signatures)
    }

    private fun tableCallableType(
        tableType: TableType,
        lexicalScopeId: ScopeId,
        visited: MutableSet<Type>
    ): CallableType? {
        val callMember = tableType.fields["__call"] ?: tableType.methods["__call"] ?: return null
        val resolved = asCallableType(callMember, lexicalScopeId, visited) ?: return null
        return stripMetamethodSelfParameter(resolved)
    }

    private fun classCallableType(
        classType: ClassType,
        lexicalScopeId: ScopeId,
        visited: MutableSet<Type>
    ): CallableType? {
        val signatures = mutableListOf<FunctionType>()
        collectClassOverloadSignatures(classType, lexicalScopeId, hashSetOf(), signatures)
        val callMember = classType.getAllFields()["__call"] ?: classType.getAllMethods()["__call"]
        if (callMember != null) {
            asCallableType(callMember, lexicalScopeId, visited)
                ?.let(::stripMetamethodSelfParameter)
                ?.callSignatures
                ?.let(signatures::addAll)
        }
        return singleOrOverloaded(signatures.distinct())
    }

    private fun collectClassOverloadSignatures(
        classType: ClassType,
        lexicalScopeId: ScopeId,
        seenClasses: MutableSet<String>,
        out: MutableList<FunctionType>
    ) {
        if (!seenClasses.add(classType.name)) return
        val classDecl = classType.declarationId
            ?.let { binder.declarationIndex.getDeclaration(DeclarationId(it)) }
            ?.takeIf { it.kind == DeclarationKind.CLASS && it.name == classType.name }
            ?: TypeResolutionContext.forLexicalScope(lexicalScopeId, binder)
                .resolveTypeReference(classType.name)
                ?.takeIf { it.kind == DeclarationKind.CLASS }
        if (classDecl != null) {
            val preResolved = classDecl.documentation?.resolvedOverloadTypes.orEmpty()
            if (preResolved.isNotEmpty()) {
                out.addAll(preResolved)
            } else {
                val overloadTags = classDecl.documentation?.docComment?.tags.orEmpty()
                    .takeWhile { it !is MethodTagSyntax }
                    .filterIsInstance<OverloadTagSyntax>()
                if (overloadTags.isNotEmpty()) {
                    val context = TypeResolutionContext.forDeclaration(classDecl.id, binder)
                    overloadTags.mapNotNullTo(out) { resolveOverloadTag(it, context) }
                }
            }
        }
        if (out.isEmpty()) {
            classType.superClass?.let { collectClassOverloadSignatures(it, lexicalScopeId, seenClasses, out) }
        }
    }

    private fun moduleCallableType(
        moduleType: ModuleType,
        lexicalScopeId: ScopeId,
        visited: MutableSet<Type>
    ): CallableType? {
        val fieldCall = moduleType.fields["__call"]
        val methodCall = if (fieldCall == null) moduleType.methods["__call"] else null
        val callMember = fieldCall ?: methodCall ?: return null
        if (moduleType.isJavaBackedModule()) {
            return callMember.withJavaCallableSurface() as? CallableType
        }
        val resolved = asCallableType(callMember, lexicalScopeId, visited) ?: return null
        if (methodCall != null) {
            return stripMetamethodSelfParameter(resolved)
        }
        val firstIsExplicitSelf = resolved.callSignatures.isNotEmpty() &&
            resolved.callSignatures.all { it.parameters.firstOrNull()?.name == "self" }
        return if (firstIsExplicitSelf) stripMetamethodSelfParameter(resolved) else resolved
    }

    /**
     * Strip the implicit Lua metamethod receiver parameter (first non-vararg parameter such
     * as `self`, `cls`, `t`, `_`) from a `__call` metamethod signature so call-site argument
     * checking matches `callee(arg1, ...)` directly.
     */
    internal fun stripMetamethodSelfParameter(callable: CallableType): CallableType {
        fun stripSignature(signature: FunctionType): FunctionType {
            val first = signature.parameters.firstOrNull() ?: return signature
            if (first.vararg) return signature
            return FunctionType(
                parameters = signature.parameters.drop(1),
                returnType = signature.returnType,
                typeParameters = signature.typeParameters
            )
        }
        return when (callable) {
            is FunctionType -> stripSignature(callable)
            is OverloadedFunctionType -> OverloadedFunctionType(callable.callSignatures.map(::stripSignature))
            else -> callable
        }
    }

    private fun resolveOverloadTag(
        overloadTag: OverloadTagSyntax,
        context: TypeResolutionContext
    ): FunctionType? {
        val syntax = docFunctionTypeSyntaxParser.parseOrNull(overloadTag.signatureText) ?: return null
        return resolveOverloadTypeSyntax(syntax, context) as? FunctionType
    }

    private fun resolveOverloadTypeSyntax(
        syntax: TypeSyntax,
        context: TypeResolutionContext
    ): Type = when (syntax) {
        is NamedTypeSyntax -> resolveOverloadNamedType(syntax.name, context)
        is LiteralTypeSyntax -> resolveOverloadLiteralType(syntax.value)
        is UnionTypeSyntax -> unionTypeOf(syntax.options.map { resolveOverloadTypeSyntax(it, context) })
        is IntersectionTypeSyntax -> intersectionTypeOf(syntax.types.map { resolveOverloadTypeSyntax(it, context) })
        is NullableTypeSyntax -> unionTypeOf(resolveOverloadTypeSyntax(syntax.innerType, context), PrimitiveType.NIL)
        is ArrayTypeSyntax -> ArrayType(resolveOverloadTypeSyntax(syntax.elementType, context))
        is TupleTypeSyntax -> TupleType(syntax.elements.map { resolveOverloadTypeSyntax(it, context) })
        is VarargTypeSyntax -> VarargType(resolveOverloadTypeSyntax(syntax.elementType, context))
        is MultiReturnTypeSyntax -> MultiReturnType(syntax.types.map { resolveOverloadTypeSyntax(it, context) })
        is IndexTableTypeSyntax -> TableType(
            indexSignature = TableType.IndexSignature(
                keyType = resolveOverloadTypeSyntax(syntax.keyType, context),
                valueType = resolveOverloadTypeSyntax(syntax.valueType, context)
            )
        )
        is GenericTypeSyntax -> {
            val baseName = (syntax.baseType as? NamedTypeSyntax)?.name
                ?: resolveOverloadTypeSyntax(syntax.baseType, context).displayName
            val args = syntax.arguments.map { resolveOverloadTypeSyntax(it, context) }
            if (baseName == "table" && args.size == 2) {
                TableType(indexSignature = TableType.IndexSignature(args[0], args[1]))
            } else {
                AppliedType(baseName, args)
            }
        }
        is ObjectTypeSyntax -> {
            val fields = linkedMapOf<String, Type>()
            syntax.fields.forEach { field ->
                val fieldName = when (val fn = field.name) {
                    is IdentifierObjectFieldNameSyntax -> fn.value
                    is QuotedObjectFieldNameSyntax -> fn.literal.removeSurrounding("\"").removeSurrounding("'")
                }
                val valueType = resolveOverloadTypeSyntax(field.type, context)
                fields[fieldName] = if (field.optional) unionTypeOf(valueType, PrimitiveType.NIL) else valueType
            }
            val firstIndexer = syntax.indexers.firstOrNull()?.let { idx ->
                TableType.IndexSignature(
                    keyType = resolveOverloadTypeSyntax(idx.keyType, context),
                    valueType = resolveOverloadTypeSyntax(idx.valueType, context)
                )
            }
            TableType(fields = fields, indexSignature = firstIndexer)
        }
        is FunctionTypeSyntax -> FunctionType(
            parameters = syntax.parameters.map { p ->
                val base = resolveOverloadTypeSyntax(p.type, context)
                FunctionParameter(
                    name = p.name ?: if (p.vararg) "..." else "_",
                    type = if (p.vararg) VarargType(base) else base,
                    optional = p.optional,
                    vararg = p.vararg
                )
            },
            returnType = resolveOverloadTypeSyntax(syntax.returnType, context)
        )
        else -> UnknownType
    }

    private fun resolveOverloadNamedType(name: String, context: TypeResolutionContext): Type = when (name) {
        "string" -> PrimitiveType.STRING
        "number", "integer", "float" -> PrimitiveType.NUMBER
        "boolean", "bool" -> PrimitiveType.BOOLEAN
        "void" -> PrimitiveType.VOID
        "nil" -> PrimitiveType.NIL
        "function" -> PrimitiveType.FUNCTION
        "table" -> PrimitiveType.TABLE
        "thread" -> PrimitiveType.THREAD
        "userdata", "lightuserdata" -> PrimitiveType.USERDATA
        "any" -> PrimitiveType.ANY
        "unknown" -> UnknownType
        "never" -> NeverType
        else -> context.resolveTypeReference(name)?.declaredType ?: CustomType(name)
    }

    private fun resolveOverloadLiteralType(value: String): Type {
        val normalized = value.trim()
        return when {
            normalized == "true" -> LiteralType(true, PrimitiveType.BOOLEAN)
            normalized == "false" -> LiteralType(false, PrimitiveType.BOOLEAN)
            normalized == "nil" -> PrimitiveType.NIL
            normalized.startsWith("\"") || normalized.startsWith("'") ->
                LiteralType(normalized.removeSurrounding("\"").removeSurrounding("'"), PrimitiveType.STRING)
            normalized.contains('.') -> LiteralType(normalized.toDoubleOrNull() ?: normalized, PrimitiveType.NUMBER)
            else -> LiteralType(normalized.toLongOrNull() ?: normalized, PrimitiveType.NUMBER)
        }
    }

    /**
     * Rank one overload candidate for [argumentTypes].
     *
     * Product contract (TASK-585 method arity pick):
     * - Closed signatures match only when `argumentTypes.size` is within
     *   `[required, parameters.size]` (required excludes optional/vararg).
     * - Exact closed arity is preferred over optional-open and vararg/spread siblings
     *   via [Score.requiredPenalty] (primary sort key; vararg/spread base penalty 100+).
     * - Candidates never invent missing closed arities; impossible arity yields null
     *   (→ [CallFailureReason.NO_MATCHING_SIGNATURE]).
     * - Unknown arguments remain soft through assignability and do not invent signatures.
     */
    private fun isArityCompatible(
        parameters: List<FunctionParameter>,
        argumentCount: Int,
        allowIncomplete: Boolean
    ): Boolean {
        var required = 0
        var hasVararg = false
        for (parameter in parameters) {
            if (parameter.vararg) {
                hasVararg = true
            } else if (!parameter.optional) {
                required++
            }
        }
        if (!allowIncomplete && argumentCount < required) {
            return false
        }
        if (!hasVararg && argumentCount > parameters.size) {
            return false
        }
        return true
    }

    /**
     * Fallback return type for overloaded Java calls whose strict argument ranking returned
     * [CallFailureReason.NO_MATCHING_SIGNATURE]: when at least one overload matches the call's
     * arity and every arity-compatible overload returns the exact same concrete non-unknown type
     * (e.g. `SQLiteDatabase.query(...)` -> `android.database.Cursor`), surface that shared type.
     */
    internal fun commonArityCompatibleReturnType(
        callableResolution: CallableResolution,
        argumentValues: List<ValueSequence>
    ): Type? {
        val signatures = callableResolution.signatures
        if (signatures.size <= 1) {
            return null
        }
        val argumentTypes = mutableListOf<Type>()
        argumentValues.forEach { it.appendToCallArguments(argumentTypes) }
        val arityCompatible = signatures.filter {
            isArityCompatible(it.parameters, argumentTypes.size, allowIncomplete = false)
        }
        if (arityCompatible.isEmpty()) {
            return null
        }
        val distinctReturns = arityCompatible.map { it.returnType }.distinct()
        val common = distinctReturns.singleOrNull() ?: return null
        return when (common) {
            UnknownType, PrimitiveType.UNKNOWN, PrimitiveType.ANY, PrimitiveType.VOID, PrimitiveType.NIL -> null
            else -> common
        }
    }

    private fun isJavaCallableSurface(type: Type?): Boolean = when (type) {
        is JavaOverloadType, is JavaConstructorType -> true
        is ModuleType -> type.isJavaBackedModule()
        else -> false
    }

    private fun rankSignature(
        signature: FunctionType,
        argumentTypes: List<Type>,
        index: Int,
        allowIncomplete: Boolean,
        isJavaCall: Boolean = false
    ): Candidate? {
        val parameters = signature.parameters
        val requiredParameters = parameters.count { !it.optional && !it.vararg }
        val hasVararg = parameters.any { it.vararg }
        if (!allowIncomplete && argumentTypes.size < requiredParameters) {
            return null
        }
        if (!hasVararg && argumentTypes.size > parameters.size) {
            return null
        }

        var assignabilityPenalty = 0
        var exactMismatchCount = 0
        var fallbackPenalty = 0

        argumentTypes.forEachIndexed { argumentIndex, argumentType ->
            val parameter = parameters.getOrNull(argumentIndex)
                ?: parameters.lastOrNull { it.vararg }
                ?: return null
            if (!isArgumentAssignable(parameter.type, argumentType)) {
                if (argumentType == PrimitiveType.NIL && parameter.type.isJavaNullAssignableSlot(isJavaCall)) {
                    // Lua `nil` maps to Java `null` for reference/array/String parameters;
                    // rank behind precise non-null overload matches via a mild penalty.
                    assignabilityPenalty += 2
                    exactMismatchCount++
                    if (parameter.vararg) {
                        fallbackPenalty += 2
                    }
                    return@forEachIndexed
                }
                if (!isLuaTableForVarargSlot(parameter, argumentType)) {
                    return null
                }
                // LuaJava converts a simple Lua table into the Java array/vararg slot at
                // runtime; keep the signature viable behind precise element matches.
                assignabilityPenalty += 1
                exactMismatchCount++
                if (parameter.vararg) {
                    fallbackPenalty += 2
                }
                return@forEachIndexed
            }
            assignabilityPenalty += when (parameter.type) {
                PrimitiveType.ANY, PrimitiveType.UNKNOWN, UnknownType -> 10
                is TypeParameterType -> 5
                is UnionType -> 1
                else -> 0
            }
            if (parameter.type !== argumentType && parameter.type != argumentType) {
                exactMismatchCount++
            }
            if (parameter.vararg) {
                // Consumed vararg / spread slot — ranks behind fixed parameters of same shape.
                fallbackPenalty += 2
            }
        }

        if (argumentTypes.size < parameters.size) {
            parameters.drop(argumentTypes.size).forEach { parameter ->
                if (parameter.optional) {
                    fallbackPenalty += 1
                } else if (parameter.vararg) {
                    fallbackPenalty += 2
                }
            }
        }

        parameters.forEachIndexed { parameterIndex, parameter ->
            if (!allowIncomplete && parameterIndex >= argumentTypes.size && !parameter.optional && !parameter.vararg) {
                assignabilityPenalty += 10
            }
        }

        return Candidate(
            signature = signature,
            index = index,
            score = Score(
                requiredPenalty = if (allowIncomplete) 0 else arityRequiredPenalty(
                    parameters = parameters,
                    argumentCount = argumentTypes.size,
                    requiredParameters = requiredParameters,
                    hasVararg = hasVararg
                ),
                assignabilityPenalty = assignabilityPenalty,
                exactMismatchCount = exactMismatchCount,
                fallbackPenalty = fallbackPenalty
            )
        )
    }

    private fun instantiateGenericSignature(signature: FunctionType, argumentTypes: List<Type>): FunctionType {
        if (signature.typeParameters.isEmpty()) {
            return signature
        }
        val typeParameterNames = signature.typeParameters.mapTo(linkedSetOf(), TypeParameterType::name)
        val inferred = linkedMapOf<String, Type>()
        argumentTypes.forEachIndexed { argumentIndex, argumentType ->
            val parameter = signature.parameters.getOrNull(argumentIndex)
                ?: signature.parameters.lastOrNull { it.vararg }
                ?: return@forEachIndexed
            inferGenericArguments(parameter.type, argumentType, typeParameterNames, inferred)
        }
        if (inferred.isEmpty()) {
            return signature
        }
        val substituted = TypeSubstitutor().substitute(signature, inferred) as FunctionType
        return FunctionType(
            parameters = substituted.parameters,
            returnType = substituted.returnType,
            typeParameters = signature.typeParameters.filterNot { it.name in inferred }
        )
    }

    private fun inferGenericArguments(
        parameterType: Type,
        argumentType: Type,
        typeParameterNames: Set<String>,
        inferred: MutableMap<String, Type>
    ) {
        when (parameterType) {
            is TypeParameterType -> {
                if (parameterType.name !in typeParameterNames) {
                    return
                }
                val constraint = parameterType.constraint
                // An unresolvable constraint name (`@generic T: comparable` with no matching
                // class/alias) resolves to a CustomType that is assignable-from nothing, so the
                // strict gate below rejected every argument and the whole call collapsed to
                // NO_MATCHING_SIGNATURE. Treat unresolved constraint names as UNVERIFIED: skip
                // the gate but still infer the parameter from the argument. Real constraint
                // types (declared classes/aliases, primitives) keep the strict check.
                if (constraint !is CustomType && constraint?.isAssignableFrom(argumentType) == false) {
                    return
                }
                val current = inferred[parameterType.name]
                inferred[parameterType.name] = current?.let { unionTypeOf(it, argumentType) } ?: argumentType
            }

            is AppliedType -> when (argumentType) {
                is AppliedType -> if (parameterType.baseName == argumentType.baseName) {
                    inferGenericArgumentLists(parameterType.typeArguments, argumentType.typeArguments, typeParameterNames, inferred)
                }
                is JavaInstanceType -> if (parameterType.baseName.matchesJavaName(argumentType)) {
                    inferGenericArgumentLists(parameterType.typeArguments, argumentType.typeArguments, typeParameterNames, inferred)
                }
                is IntersectionType -> argumentType.types.forEach {
                    inferGenericArguments(parameterType, it, typeParameterNames, inferred)
                }
                else -> Unit
            }

            is JavaInstanceType -> when (argumentType) {
                is JavaInstanceType -> if (
                    parameterType.javaName.binaryName == argumentType.javaName.binaryName ||
                    parameterType.copy(typeArguments = emptyList()).isAssignableFrom(argumentType)
                ) {
                    inferGenericArgumentLists(parameterType.typeArguments, argumentType.typeArguments, typeParameterNames, inferred)
                }
                is IntersectionType -> argumentType.types.forEach {
                    inferGenericArguments(parameterType, it, typeParameterNames, inferred)
                }
                else -> Unit
            }

            is JavaArrayType -> when (argumentType) {
                is JavaArrayType -> if (parameterType.dimensions == argumentType.dimensions) {
                    inferGenericArguments(parameterType.elementType, argumentType.elementType, typeParameterNames, inferred)
                }
                is IntersectionType -> argumentType.types.forEach {
                    inferGenericArguments(parameterType, it, typeParameterNames, inferred)
                }
                else -> Unit
            }

            is ArrayType -> when (argumentType) {
                is ArrayType -> inferGenericArguments(parameterType.elementType, argumentType.elementType, typeParameterNames, inferred)
                is JavaArrayType -> inferGenericArguments(parameterType.elementType, argumentType.elementType, typeParameterNames, inferred)
                else -> Unit
            }

            // Documented vararg slots (`---@param ... T`) are wrapped as VarargType(T) by the
            // resolver; infer the element parameter from each argument the slot absorbs
            // (e.g. `pack(1, 2)` binds T=number for a `T[]` return) instead of falling to `else`.
            is VarargType -> inferGenericArguments(
                parameterType.elementType,
                argumentType,
                typeParameterNames,
                inferred
            )

            is TableType -> if (argumentType is TableType) {
                val parameterIndex = parameterType.indexSignature
                val argumentIndex = argumentType.indexSignature
                if (parameterIndex != null && argumentIndex != null) {
                    inferGenericArguments(parameterIndex.keyType, argumentIndex.keyType, typeParameterNames, inferred)
                    inferGenericArguments(parameterIndex.valueType, argumentIndex.valueType, typeParameterNames, inferred)
                }
            }

            is UnionType -> parameterType.types.forEach {
                inferGenericArguments(it, argumentType, typeParameterNames, inferred)
            }

            is IntersectionType -> parameterType.types.forEach {
                inferGenericArguments(it, argumentType, typeParameterNames, inferred)
            }

            else -> Unit
        }
    }

    private fun inferGenericArgumentLists(
        parameterTypes: List<Type>,
        argumentTypes: List<Type>,
        typeParameterNames: Set<String>,
        inferred: MutableMap<String, Type>
    ) {
        if (parameterTypes.size != argumentTypes.size) {
            return
        }
        parameterTypes.zip(argumentTypes).forEach { (parameterType, argumentType) ->
            inferGenericArguments(parameterType, argumentType, typeParameterNames, inferred)
        }
    }

    private fun String.matchesJavaName(type: JavaInstanceType): Boolean {
        return this == type.javaName.canonicalName ||
            this == type.javaName.binaryName ||
            this == type.javaName.simpleName
    }

    /**
     * Primary arity ranking key (lower is better).
     *
     * - 0: exact closed arity (no vararg; argument count equals fixed parameter count).
     * - small positive: closed optional-open match (trailing optionals unused, or only
     *   optional parameters filled beyond the required head).
     * - 100+: any vararg/spread signature — exact closed siblings always win when both match.
     *
     * This is the product fix for "exact arity over varargs/spread" (TASK-585). Previously
     * [requiredPenalty] was hard-coded 0, so order-dependent index ties could surface when
     * fallback scores collided; the explicit base penalty makes ranking order-stable.
     */
    private fun arityRequiredPenalty(
        parameters: List<FunctionParameter>,
        argumentCount: Int,
        requiredParameters: Int,
        hasVararg: Boolean
    ): Int {
        if (hasVararg) {
            val fixedHead = parameters.count { !it.vararg }
            val absorbedExtras = (argumentCount - fixedHead).coerceAtLeast(0)
            return VARARG_SPREAD_BASE_PENALTY + absorbedExtras
        }
        val unusedTrailing = (parameters.size - argumentCount).coerceAtLeast(0)
        val usedOptionals = (argumentCount - requiredParameters).coerceAtLeast(0)
        // Fully-supplied closed signatures with no trailing unused slots score 0 only when
        // every parameter is required. Optional-filled closed signatures keep a small penalty
        // so a pure exact required sibling of the same arity still wins.
        return if (unusedTrailing == 0 && usedOptionals == 0) {
            0
        } else {
            unusedTrailing + usedOptionals
        }
    }

    private fun isArgumentAssignable(parameterType: Type, argumentType: Type): Boolean {
        // Fast identity / wildcard check before deep TypeNormalizer.normalize() walks
        // (e.g. colon-method `self` receivers bound directly to the receiver's ModuleType).
        if (parameterType === argumentType ||
            parameterType === UnknownType ||
            argumentType === UnknownType ||
            parameterType === PrimitiveType.ANY
        ) {
            return true
        }
        // TypeRelations already models Java array/List/Map container assignability for
        // isAssignableFrom; keep the explicit container helper so call ranking and soft
        // recovery share the same conservative table-conversion gate (TASK-658).
        return parameterType.isAssignableFrom(argumentType) ||
            parameterType.isJavaListenerAssignableFrom(argumentType) ||
            parameterType.isJavaContainerAssignableFrom(argumentType)
    }

    /**
     * LuaJava converts a simple Lua table argument into the Java vararg component array
     * (`float...` / `T...`), so a [TableType] argument stays viable on a vararg slot even
     * when element types cannot be statically verified. Fixed `T[]` parameters keep the
     * conservative TASK-658 container gate; precise element matches keep lower scores.
     */
    private fun isLuaTableForVarargSlot(parameter: FunctionParameter, argumentType: Type): Boolean {
        if (argumentType !is TableType) {
            return false
        }
        return parameter.vararg || parameter.type is VarargType
    }

    private data class Candidate(
        val signature: FunctionType,
        val index: Int,
        val score: Score
    )

    private data class Score(
        val requiredPenalty: Int,
        val assignabilityPenalty: Int,
        val exactMismatchCount: Int,
        val fallbackPenalty: Int
    )

    private companion object {
        /** Base penalty applied to every vararg/spread candidate (exact closed always lower). */
        const val VARARG_SPREAD_BASE_PENALTY = 100
        /** Cycle/depth cap for chained metatable `__call` resolution. */
        const val MAX_CALLABLE_CHAIN_DEPTH = 8
    }
}


/**
 * TASK-525: Shared LuaJava `newArray` invalid-dimension surface for diagnostic emission.
 *
 * Typing degrade lives in [ExpressionTypeEvaluator]; this object only owns the stable
 * diagnostic code/message so checker dual-path rewrites stay localized.
 */
internal object LuaJavaNewArrayDimensionDiagnostics {
    const val CODE = "checker.luajava.newarray.dimension.invalid"
    const val MESSAGE = "Invalid newArray dimension: expected a positive numeric size."
}

/**
 * TASK-593: Shared LuaJava `loadLib` invalid-argument surface for diagnostic emission.
 *
 * Documented surface is `luajava.loadLib(className: string, methodName: string)`.
 * Typing degrade lives in [ExpressionTypeEvaluator]; this object only owns the stable
 * diagnostic code/message so ExpressionUsageChecker dual-path rewrites stay localized.
 *
 * Not stdout — structured [io.github.dingyi222666.luaparser.semantic.api.Diagnostic] only.
 */
internal object LuaJavaLoadLibArgumentDiagnostics {
    const val CODE = "checker.luajava.loadlib.arguments.invalid"
    const val MESSAGE =
        "Invalid loadLib arguments: expected two non-empty string arguments (className, methodName)."
}
