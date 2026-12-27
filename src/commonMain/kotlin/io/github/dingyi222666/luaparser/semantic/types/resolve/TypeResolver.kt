package io.github.dingyi222666.luaparser.semantic.types.resolve

import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationDocumentation
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOwner
import io.github.dingyi222666.luaparser.semantic.comments.ClassTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.FieldTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.GenericTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.MethodTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.JavaClassTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.OverloadTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.ParamTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.ReturnTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.VarargTagSyntax
import io.github.dingyi222666.luaparser.semantic.types.model.AliasType
import io.github.dingyi222666.luaparser.semantic.types.model.AppliedType
import io.github.dingyi222666.luaparser.semantic.types.model.ArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.CustomType
import io.github.dingyi222666.luaparser.semantic.types.model.ErrorType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.IntersectionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaArrayType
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
import io.github.dingyi222666.luaparser.semantic.types.model.unwrapAliases
import io.github.dingyi222666.luaparser.semantic.types.syntax.ArrayTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.FunctionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.GenericTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IdentifierObjectFieldNameSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IndexTableTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IndexedAccessTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IntersectionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.KeyOfTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.LiteralTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.MultiReturnTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.NamedTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.NullableTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.ObjectTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.QuotedObjectFieldNameSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.SubtractionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TupleTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeParameterSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntaxParser
import io.github.dingyi222666.luaparser.semantic.types.syntax.UnionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.VarargTypeSyntax
import io.github.dingyi222666.luaparser.semantic.checker.isColonMethodDeclaration
import io.github.dingyi222666.luaparser.semantic.checker.resolveOwningFunctionDeclaration

class TypeResolver(
    private val docFunctionTypeSyntaxParser: DocFunctionTypeSyntaxParser = DocFunctionTypeSyntaxParser()
) {

    private lateinit var binder: BinderPassResult
    private val resolvedDeclarations = mutableMapOf<DeclarationId, BinderDeclaration>()
    private val aliasStack = mutableSetOf<DeclarationId>()
    private val classStack = mutableSetOf<DeclarationId>()
    private val typeParameterStack = mutableSetOf<DeclarationId>()
    private val inlineTypeParameters = mutableMapOf<DeclarationId, TypeParameterType>()
    private val inlineTypeParameterStack = mutableSetOf<DeclarationId>()
    private val typeSubstitutor = TypeSubstitutor()
    private var nextSyntheticDeclarationId = -1

    fun resolve(binder: BinderPassResult): BinderPassResult {
        this.binder = binder
        resolvedDeclarations.clear()
        aliasStack.clear()
        classStack.clear()
        typeParameterStack.clear()
        inlineTypeParameters.clear()
        inlineTypeParameterStack.clear()
        nextSyntheticDeclarationId = -1

        val declarations = binder.declarationIndex.declarations.map { declaration ->
            resolveDeclaration(declaration.id)
        }
        return binder.withDeclarations(declarations)
    }

    private fun resolveDeclaration(declarationId: DeclarationId): BinderDeclaration {
        resolvedDeclarations[declarationId]?.let { return it }
        val declaration = requireNotNull(binder.declarationIndex.getDeclaration(declarationId)) {
            "Missing declaration $declarationId."
        }

        val resolved = when (declaration.kind) {
            DeclarationKind.TYPE_PARAMETER -> resolveTypeParameterDeclaration(declaration)
            DeclarationKind.TYPE_ALIAS -> resolveAliasDeclaration(declaration)
            DeclarationKind.CLASS -> resolveClassDeclaration(declaration)
            DeclarationKind.FIELD -> resolveFieldDeclaration(declaration)
            DeclarationKind.METHOD -> resolveMethodDeclaration(declaration)
            DeclarationKind.PARAMETER -> resolveParameterDeclaration(declaration)
            DeclarationKind.FUNCTION -> resolveFunctionDeclaration(declaration)
            // Non-local `function name()` is bound as GLOBAL (not FUNCTION). Route those
            // through the same ---@param/@return/@overload FunctionType materialization as
            // local FUNCTION declarations; plain GLOBAL values still use syntax-only resolution.
            DeclarationKind.GLOBAL -> resolveGlobalDeclaration(declaration)
            DeclarationKind.LOCAL, DeclarationKind.MODULE -> resolveValueDeclaration(declaration)
        }

        resolvedDeclarations[declarationId] = resolved
        return resolved
    }

    private fun resolveTypeParameterDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
        val type = resolveTypeParameterReference(declaration, context)
        return declaration.copy(declaredType = type)
    }

    private fun resolveAliasDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        if (!aliasStack.add(declaration.id)) {
            val cycleAlias = AliasType(declaration.name, ErrorType)
            return declaration.copy(
                declaredType = cycleAlias,
                documentation = declaration.documentation.withResolved(inlineType = ErrorType)
            )
        }

        try {
            val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
            val ownedTypeParameters = binder.declarationIndex.getOwnedDeclarations(DeclarationOwner.Declaration(declaration.id))
                .filter { it.kind == DeclarationKind.TYPE_PARAMETER }
                .mapNotNull { resolveDeclaration(it.id).declaredType as? TypeParameterType }
            val resolvedTargetType = declaration.declaredTypeSyntax
                ?.let { resolveSyntax(it, context) }
                ?.let { attachAliasOwnedTypeParameters(it, ownedTypeParameters) }
                ?: UnknownType
            val targetType = if (resolvedTargetType.unwrapAliases() == ErrorType) ErrorType else resolvedTargetType
            val aliasType = AliasType(declaration.name, targetType)
            return declaration.copy(
                declaredType = aliasType,
                documentation = declaration.documentation.withResolved(inlineType = targetType)
            )
        } finally {
            aliasStack.remove(declaration.id)
        }
    }

    private fun attachAliasOwnedTypeParameters(type: Type, typeParameters: List<TypeParameterType>): Type {
        if (typeParameters.isEmpty()) {
            return type
        }

        return when (type) {
            is FunctionType -> type.copy(
                typeParameters = mergeTypeParameters(typeParameters, type.typeParameters),
                name = FunctionType(
                    parameters = type.parameters,
                    returnType = type.returnType,
                    typeParameters = mergeTypeParameters(typeParameters, type.typeParameters)
                ).name
            )

            is OverloadedFunctionType -> OverloadedFunctionType(
                callSignatures = type.callSignatures.map { signature ->
                    val mergedTypeParameters = mergeTypeParameters(typeParameters, signature.typeParameters)
                    signature.copy(
                        typeParameters = mergedTypeParameters,
                        name = FunctionType(
                            parameters = signature.parameters,
                            returnType = signature.returnType,
                            typeParameters = mergedTypeParameters
                        ).name
                    )
                }
            )

            else -> type
        }
    }

    private fun mergeTypeParameters(
        ownedTypeParameters: List<TypeParameterType>,
        declaredTypeParameters: List<TypeParameterType>
    ): List<TypeParameterType> {
        return (ownedTypeParameters + declaredTypeParameters)
            .distinctBy(TypeParameterType::name)
    }

    /** The TYPE_PARAMETER children of one declaration, resolved (shared by class/method/function/alias parents). */
    private fun ownedTypeParameters(ownerDeclarationId: DeclarationId): List<TypeParameterType> =
        binder.declarationIndex.getOwnedDeclarations(DeclarationOwner.Declaration(ownerDeclarationId))
            .filter { it.kind == DeclarationKind.TYPE_PARAMETER }
            .mapNotNull { resolveDeclaration(it.id).declaredType as? TypeParameterType }

    /** Shared PARAMETER-children materialization (identical in method and function resolution). */
    private fun resolveOwnedParameters(ownedDeclarations: List<BinderDeclaration>): List<FunctionParameter> =
        ownedDeclarations
            .filter { it.kind == DeclarationKind.PARAMETER }
            .map { parameterDeclaration ->
                val resolvedParameter = resolveDeclaration(parameterDeclaration.id)
                val paramTag = resolvedParameter.findOwningFunctionParamTag()
                val isVararg = paramTag?.vararg == true || resolvedParameter.name == "..."
                val parameterType = resolvedParameter.declaredType?.let {
                    if (isVararg && it !is VarargType) VarargType(it) else it
                } ?: UnknownType
                FunctionParameter(
                    name = resolvedParameter.name,
                    type = parameterType,
                    optional = paramTag?.optional == true,
                    vararg = isVararg
                )
            }

    private fun resolveReturnTypes(declaration: BinderDeclaration, context: TypeResolutionContext): List<Type> =
        declaration.documentation?.docComment
            ?.tags
            .orEmpty()
            .filterIsInstance<ReturnTagSyntax>()
            .flatMap { it.typeTexts }
            .map(::parseTypeSyntax)
            .map { syntaxNode -> resolveSyntax(syntaxNode, context) }

    private fun singleOrMultiReturnType(returnTypes: List<Type>): Type = when (returnTypes.size) {
        0 -> UnknownType
        1 -> returnTypes.single()
        else -> MultiReturnType(returnTypes)
    }

    private fun resolveOwnedParameterTypes(ownedDeclarations: List<BinderDeclaration>): Map<String, Type> {
        val types = linkedMapOf<String, Type>()
        ownedDeclarations.filter { it.kind == DeclarationKind.PARAMETER }.forEach { parameter ->
            resolveDeclaration(parameter.id).declaredType?.let { types[parameter.name] = it }
        }
        return types
    }

    private fun resolveClassDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        if (!classStack.add(declaration.id)) {
            return declaration.copy(declaredType = ClassType(declaration.name, declarationId = declaration.id.value))
        }

        try {
            val owner = DeclarationOwner.Declaration(declaration.id)
            val ownedDeclarations = binder.declarationIndex.getOwnedDeclarations(owner)
            val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
            val typeParameters = ownedTypeParameters(declaration.id)
            val fields = linkedMapOf<String, Type>()
            ownedDeclarations.filter { it.kind == DeclarationKind.FIELD }.forEach { field ->
                fields[field.name] = resolveDeclaration(field.id).declaredType ?: UnknownType
            }
            val methods = linkedMapOf<String, Type>()
            ownedDeclarations.filter { it.kind == DeclarationKind.METHOD }.forEach { method ->
                methods[method.name] = resolveDeclaration(method.id).declaredType ?: UnknownType
            }

            val parentType = declaration.documentation.findDocTag<ClassTagSyntax>()
                ?.parentName
                ?.let(::parseTypeSyntax)
                ?.let { resolveSyntax(it, context) }
            val javaClassName = declaration.documentation.findDocTag<JavaClassTagSyntax>()?.className
            val superClass = parentType?.let { materializeParentClassSurface(it, context, mutableListOf()) }
            val classType = ClassType(
                name = declaration.name,
                fields = fields,
                methods = methods,
                superClass = superClass,
                superType = parentType,
                typeParameters = typeParameters,
                javaClassName = javaClassName,
                declarationId = declaration.id.value
            )
            return declaration.copy(
                declaredType = classType,
                documentation = declaration.documentation.withResolved(parentType = parentType)
            )
        } finally {
            classStack.remove(declaration.id)
        }
    }

    private fun resolveFieldDeclaration(declaration: BinderDeclaration): BinderDeclaration {
            val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
        val fieldTag = declaration.documentation.findDocTag<FieldTagSyntax>()
        val type = declaration.declaredTypeSyntax
            ?.let { resolveSyntax(it, context) }
            ?.let { if (fieldTag?.optional == true) makeOptionalType(it) else it }
        return declaration.copy(
            declaredType = type,
            documentation = declaration.documentation.withResolved(inlineType = type)
        )
    }

    private fun resolveMethodDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        val owner = DeclarationOwner.Declaration(declaration.id)
        val ownedDeclarations = binder.declarationIndex.getOwnedDeclarations(owner)
        val isColonMethod = isColonMethodDeclaration(binder, declaration)
        val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
        val syntax = declaration.declaredTypeSyntax
            ?: declaration.documentation.findDocTag<MethodTagSyntax>()
                ?.signatureText
                ?.let(docFunctionTypeSyntaxParser::parseOrNull)
        val primaryType = syntax?.let { resolveSyntax(it, context) as? FunctionType }
        val overloadTypes = resolveOverloadTypes(declaration, context)

        val parameters = buildList {
            if (isColonMethod) {
                val selfType = declaration.documentation?.docComment?.tags
                    .orEmpty()
                    .filterIsInstance<ParamTagSyntax>()
                    .lastOrNull { it.name == "self" }
                    ?.typeText
                    ?.let(::parseTypeSyntax)
                    ?.let { resolveSyntax(it, context) }
                    ?: UnknownType
                add(FunctionParameter(name = "self", type = selfType))
            }

            addAll(resolveOwnedParameters(ownedDeclarations))
        }

        val returnTypes = resolveReturnTypes(declaration, context)
        val returnType = singleOrMultiReturnType(returnTypes)

        // Method-owned @generic tags are bound as TYPE_PARAMETER children of the METHOD
        // declaration (same as functions); carry them onto the synthesized signature so
        // CallChecker.instantiateGenericSignature can infer method-level generics
        // (`Repo:of(value)` with `---@generic U`), mirroring resolveFunctionDeclaration.
        val typeParameters = ownedTypeParameters(declaration.id)

        val inferredPrimaryType = when {
            primaryType == null && (parameters.isNotEmpty() || returnTypes.isNotEmpty()) ->
                FunctionType(parameters = parameters, returnType = returnType, typeParameters = typeParameters)
            // A @method-tag primaryType is parsed from the signature text alone, which never
            // carries an inline <T> list (DocFunctionTypeSyntaxParser parses none), so the
            // collected method-owned typeParameters would be silently dropped. Rebuild the
            // FunctionType with them — mirroring resolveFunctionDeclaration's unconditional
            // rebuild — so `---@generic U ---@method of(value: U): Repo<U>` ships a [U]
            // signature whose Repo<U> return substitutes at call sites. Rebuild (not copy)
            // so the display name recomputes with the <U> marker. Other shapes pass through.
            primaryType != null && typeParameters.isNotEmpty() ->
                FunctionType(
                    parameters = primaryType.parameters,
                    returnType = primaryType.returnType,
                    typeParameters = mergeTypeParameters(typeParameters, primaryType.typeParameters)
                )
            else -> primaryType
        }
        val type = combineMethodCallableType(inferredPrimaryType, overloadTypes)
        // Self first (original insertion order), then the owned parameters; putAll on an
        // existing "self" key keeps its slot and applies the same overwrite as before.
        val resolvedParameterTypes = linkedMapOf<String, Type>()
        if (isColonMethod) {
            parameters.firstOrNull { it.name == "self" }?.type?.let { resolvedParameterTypes["self"] = it }
        }
        resolvedParameterTypes.putAll(resolveOwnedParameterTypes(ownedDeclarations))
        return declaration.copy(
            declaredType = type,
            documentation = declaration.documentation.withResolved(
                inlineType = type,
                parameterTypes = resolvedParameterTypes,
                returnTypes = returnTypes,
                overloadTypes = overloadTypes
            )
        )
    }

    private fun resolveParameterDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
        val paramTag = declaration.findOwningFunctionParamTag()
        val varargTag = if (paramTag == null && declaration.name == "...") {
            declaration.findOwningFunctionVarargTag()
        } else null
        val syntax = declaration.declaredTypeSyntax
            ?: paramTag?.typeText?.let(::parseTypeSyntax)
            ?: varargTag?.typeText?.let(::parseTypeSyntax)
        val resolved = syntax?.let { resolveSyntax(it, context) }
        val isVararg = paramTag?.vararg == true || varargTag != null
        val type = when {
            resolved == null -> null
            isVararg -> if (resolved is VarargType) resolved else VarargType(resolved)
            paramTag?.optional == true -> makeOptionalType(resolved)
            else -> resolved
        }
        return declaration.copy(
            declaredType = type,
            documentation = declaration.documentation.withResolved(inlineType = type)
        )
    }

    private fun resolveFunctionDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        val owner = DeclarationOwner.Declaration(declaration.id)
        val ownedDeclarations = binder.declarationIndex.getOwnedDeclarations(owner)
        val typeParameters = ownedTypeParameters(declaration.id)
        val parameters = resolveOwnedParameters(ownedDeclarations)

        val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
        val overloadTypes = resolveOverloadTypes(declaration, context)
        val returnTypes = resolveReturnTypes(declaration, context)
        val returnType = singleOrMultiReturnType(returnTypes)

        val resolvedParameterTypes = resolveOwnedParameterTypes(ownedDeclarations)

        // Bare undocumented GLOBAL function sites intentionally keep declaredType null so
        // export-only inference is not suppressed (see undocumentedGlobalFunctionHasNoSyntheticFunctionType).
        // Unannotated local FUNCTION declarations still expose FunctionType(return=UnknownType)
        // with no invented multi-return slots (see unannotatedFunctionDeclaredReturnIsUnknown).
        // ExpressionTypeEvaluator already derives local function value types from the body rather
        // than short-circuiting on this declaredType, so bare local FunctionType is safe.
        val hasDocumentedShape =
            returnTypes.isNotEmpty() ||
                typeParameters.isNotEmpty() ||
                overloadTypes.isNotEmpty() ||
                resolvedParameterTypes.isNotEmpty() ||
                parameters.any { it.type != UnknownType }
        if (!hasDocumentedShape) {
            // Preserve ambient BuiltinOverlayLoader seeds (pairs/ipairs generic FunctionType, etc.)
            // that BuiltinSymbolSeeder already attached. Rebuilding from empty owned parameters
            // would collapse those to fun(): unknown and break completion/signature help (TASK-668).
            when (declaration.declaredType) {
                is FunctionType, is OverloadedFunctionType -> return declaration
                else -> Unit
            }
            if (declaration.kind != DeclarationKind.FUNCTION) {
                return declaration
            }
        }

        val functionType = FunctionType(
            parameters = parameters,
            returnType = returnType,
            typeParameters = typeParameters
        )
        return declaration.copy(
            declaredType = functionType,
            documentation = declaration.documentation.withResolved(
                parameterTypes = resolvedParameterTypes,
                returnTypes = returnTypes,
                overloadTypes = overloadTypes
            )
        )
    }

    private fun resolveOverloadTypes(
        declaration: BinderDeclaration,
        context: TypeResolutionContext
    ): List<FunctionType> {
        return declaration.documentation?.docComment?.tags
            .orEmpty()
            .filterIsInstance<OverloadTagSyntax>()
            .mapNotNull { resolveOverloadTagSyntax(it, context) }
    }

    private fun resolveOverloadTagSyntax(
        overloadTag: OverloadTagSyntax,
        context: TypeResolutionContext
    ): FunctionType? {
        val syntax = docFunctionTypeSyntaxParser.parseOrNull(overloadTag.signatureText) ?: return null
        return resolveSyntax(syntax, context) as? FunctionType
    }

    private fun combineMethodCallableType(primaryType: FunctionType?, overloadTypes: List<FunctionType>): Type? {
        val signatures = buildList {
            primaryType?.let(::add)
            addAll(overloadTypes)
        }
        return when (signatures.size) {
            0 -> null
            1 -> signatures.single()
            else -> OverloadedFunctionType(signatures)
        }
    }

    /**
     * GLOBAL may be either a non-local function declaration (`function f()`) or a plain
     * global value. Prefer the FUNCTION declaration path when the binder attached function
     * parameters/type-parameters or function doc tags; otherwise keep syntax-only value
     * resolution. Bare undocumented GLOBAL functions still avoid synthetic
     * `function(...): unknown` inside resolveFunctionDeclaration.
     */
    private fun resolveGlobalDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        if (shouldResolveGlobalAsFunction(declaration)) {
            return resolveFunctionDeclaration(declaration)
        }
        return resolveValueDeclaration(declaration)
    }

    private fun shouldResolveGlobalAsFunction(declaration: BinderDeclaration): Boolean {
        val owned = binder.declarationIndex.getOwnedDeclarations(DeclarationOwner.Declaration(declaration.id))
        if (owned.any { it.kind == DeclarationKind.PARAMETER || it.kind == DeclarationKind.TYPE_PARAMETER }) {
            return true
        }
        val tags = declaration.documentation?.docComment?.tags.orEmpty()
        return tags.any { tag ->
            tag is ReturnTagSyntax || tag is ParamTagSyntax || tag is OverloadTagSyntax || tag is VarargTagSyntax
        }
    }

    private fun resolveValueDeclaration(declaration: BinderDeclaration): BinderDeclaration {
        val syntax = declaration.declaredTypeSyntax ?: return declaration
        val context = TypeResolutionContext.forDeclaration(declaration.id, binder)
        val type = resolveSyntax(syntax, context)
        return declaration.copy(
            declaredType = type,
            documentation = declaration.documentation.withResolved(inlineType = type)
        )
    }

    private fun resolveSyntax(typeSyntax: TypeSyntax, context: TypeResolutionContext): Type = when (typeSyntax) {
        is NamedTypeSyntax -> resolveNamedType(typeSyntax.name, context)
        is LiteralTypeSyntax -> normalizeLiteral(typeSyntax.value)
        is UnionTypeSyntax -> makeUnionType(typeSyntax.options.map { resolveSyntax(it, context) })
        is IntersectionTypeSyntax -> makeIntersectionType(typeSyntax.types.map { resolveSyntax(it, context) })
        is ArrayTypeSyntax -> ArrayType(resolveSyntax(typeSyntax.elementType, context))
        is GenericTypeSyntax -> resolveGenericType(typeSyntax, context)
        is NullableTypeSyntax -> makeOptionalType(resolveSyntax(typeSyntax.innerType, context))
        is TupleTypeSyntax -> TupleType(typeSyntax.elements.map { resolveSyntax(it, context) })
        is MultiReturnTypeSyntax -> MultiReturnType(typeSyntax.types.map { resolveSyntax(it, context) })
        is VarargTypeSyntax -> VarargType(resolveSyntax(typeSyntax.elementType, context))
        is FunctionTypeSyntax -> resolveFunctionType(typeSyntax, context)
        is ObjectTypeSyntax -> resolveObjectType(typeSyntax, context)
        is IndexTableTypeSyntax -> TableType(
            indexSignature = TableType.IndexSignature(
                keyType = resolveSyntax(typeSyntax.keyType, context),
                valueType = resolveSyntax(typeSyntax.valueType, context)
            )
        )
        is KeyOfTypeSyntax -> resolveKeyOfType(typeSyntax, context)
        is IndexedAccessTypeSyntax -> resolveIndexedAccessType(typeSyntax, context)
        is SubtractionTypeSyntax -> resolveSubtractionType(typeSyntax, context)
    }

    private fun resolveKeyOfType(typeSyntax: KeyOfTypeSyntax, context: TypeResolutionContext): Type {
        val target = resolveSyntax(typeSyntax.targetType, context).unwrapAliases()
        val keyTypes = mutableListOf<Type>()
        when (target) {
            is TableType -> {
                target.fields.keys.forEach { keyTypes += LiteralType(it, PrimitiveType.STRING) }
                target.methods.keys.forEach { keyTypes += LiteralType(it, PrimitiveType.STRING) }
                target.indexSignature?.keyType?.let { keyTypes += it }
            }
            is ClassType -> {
                target.getAllFields().keys.forEach { keyTypes += LiteralType(it, PrimitiveType.STRING) }
                target.getAllMethods().keys.forEach { keyTypes += LiteralType(it, PrimitiveType.STRING) }
            }
            is ModuleType -> {
                target.fields.keys.forEach { keyTypes += LiteralType(it, PrimitiveType.STRING) }
                target.methods.keys.forEach { keyTypes += LiteralType(it, PrimitiveType.STRING) }
                target.indexSignature?.keyType?.let { keyTypes += it }
            }
            else -> return PrimitiveType.STRING
        }
        return if (keyTypes.isEmpty()) PrimitiveType.STRING else makeUnionType(keyTypes)
    }

    private fun resolveIndexedAccessType(typeSyntax: IndexedAccessTypeSyntax, context: TypeResolutionContext): Type {
        val base = resolveSyntax(typeSyntax.baseType, context).unwrapAliases()
        val index = resolveSyntax(typeSyntax.indexType, context).unwrapAliases()
        return when (base) {
            is TupleType -> {
                val litIndex = (index as? LiteralType)?.value as? Number
                if (litIndex != null) {
                    val zeroBased = litIndex.toInt() - 1
                    base.elementTypes.getOrNull(zeroBased) ?: PrimitiveType.NIL
                } else if (base.elementTypes.isEmpty()) {
                    UnknownType
                } else {
                    makeUnionType(base.elementTypes)
                }
            }
            is ArrayType -> base.elementType
            is TableType -> {
                val keyName = (index as? LiteralType)?.value as? String
                if (keyName != null) {
                    base.fields[keyName] ?: base.methods[keyName] ?: base.indexSignature?.valueType ?: UnknownType
                } else {
                    base.indexSignature?.valueType ?: UnknownType
                }
            }
            is ClassType -> {
                val keyName = (index as? LiteralType)?.value as? String
                if (keyName != null) {
                    base.getAllFields()[keyName] ?: base.getAllMethods()[keyName] ?: UnknownType
                } else {
                    UnknownType
                }
            }
            is ModuleType -> {
                val keyName = (index as? LiteralType)?.value as? String
                if (keyName != null) {
                    base.fields[keyName] ?: base.methods[keyName] ?: base.indexSignature?.valueType ?: UnknownType
                } else {
                    base.indexSignature?.valueType ?: UnknownType
                }
            }
            else -> UnknownType
        }
    }

    private fun resolveSubtractionType(typeSyntax: SubtractionTypeSyntax, context: TypeResolutionContext): Type {
        val left = TypeNormalizer.normalize(resolveSyntax(typeSyntax.leftType, context))
        val right = TypeNormalizer.normalize(resolveSyntax(typeSyntax.rightType, context))
        return when {
            left == right -> NeverType
            left is UnionType -> {
                val remaining = left.types.filterNot { member ->
                    member == right || (right is UnionType && member in right.types)
                }
                makeUnionType(remaining)
            }
            else -> left
        }
    }

    private fun resolveNamedType(name: String, context: TypeResolutionContext): Type {
        primitiveTypeFor(name)?.let { return it }
        val declaration = context.resolveTypeReference(name) ?: return CustomType(name)
        return when {
            declaration.kind == DeclarationKind.TYPE_PARAMETER -> resolveTypeParameterReference(declaration, context)
            binder.declarationIndex.getDeclaration(declaration.id) != null -> {
                val resolved = resolveDeclaration(declaration.id).declaredType ?: return CustomType(name)
                if (declaration.kind == DeclarationKind.TYPE_ALIAS) {
                    renameBareAliasTypeParameters(resolved, declaration)
                } else {
                    resolved
                }
            }
            else -> CustomType(name)
        }
    }

    /**
     * A parametrized alias used BARE (`---@param b Box` for `---@alias Box<T> { value: T }`)
     * keeps its own type parameters unbound — but they keep their bare source name (`T`), so
     * a later UNRELATED name-based substitution (`{T: number}` binding an enclosing generic,
     * e.g. CallChecker.instantiateGenericSignature) rewrote the alias internals: Box's
     * `value: T` silently became `value: number`. Rename each owned parameter to
     * `<Alias>.<Param>` (e.g. `Box.T`): still unbound (hover shows the alias's own parameter
     * instead of a lossy `unknown`) while the name can never collide with an enclosing
     * substitution.
     *
     * Callable targets merge the alias's parameters onto the function surface
     * (attachAliasOwnedTypeParameters), so the substitution runs on the TARGET with the
     * public substitute's top-level own-parameter masking off: the rename reaches the
     * signature (`fun(value: Mapper.T): Mapper.T`) instead of being shielded by the merged
     * slots. Those merged `fun<T>` slots are dead inference slots on a bare use (no type
     * arguments can ever bind them), so they are dropped once their occurrences were renamed
     * — same phantom rule as TypeSubstitutor.dropMappedTypeParameters. Tradeoff: the
     * signature no longer carries an explicit "is generic" marker, but a bare alias
     * reference binds nothing, and the qualified `Alias.Param` names keep the provenance;
     * inline slots whose names do NOT collide with the alias's own parameters (e.g.
     * `fun<U>`) are kept.
     */
    private fun renameBareAliasTypeParameters(resolved: Type, aliasDeclaration: BinderDeclaration): Type {
        val alias = resolved as? AliasType ?: return resolved
        val ownedTypeParameters = ownedTypeParameters(aliasDeclaration.id)
        if (ownedTypeParameters.isEmpty()) {
            return resolved
        }
        val mapping = ownedTypeParameters.associate { parameter ->
            parameter.name to TypeParameterType(
                name = "${aliasDeclaration.name}.${parameter.name}",
                constraint = parameter.constraint,
                defaultType = parameter.defaultType
            )
        }
        // Substitute the TARGET (not the whole AliasType): the substitutor's AliasType branch
        // re-enters the target with own-parameter masking ON, which lets a callable target's
        // merged fun<T> slots shield the mapping and left the stale marker in place.
        val renamedTarget = typeSubstitutor.substitute(alias.target, mapping)
        return AliasType(
            alias.name,
            typeSubstitutor.dropMappedTypeParameters(renamedTarget, mapping.keys, dropClassParameters = false)
        )
    }

    private fun resolveGenericType(typeSyntax: GenericTypeSyntax, context: TypeResolutionContext): Type {
        val baseName = (typeSyntax.baseType as? NamedTypeSyntax)?.name ?: resolveSyntax(typeSyntax.baseType, context).displayName
        val arguments = typeSyntax.arguments.map { resolveSyntax(it, context) }
        if (baseName == "table" && arguments.size == 2) {
            return TableType(indexSignature = TableType.IndexSignature(arguments[0], arguments[1]))
        }
        if (baseName == "JavaArray" && arguments.size == 1) {
            return JavaArrayType(arguments.single())
        }
        return AppliedType(baseName = baseName, typeArguments = arguments)
    }

    private fun resolveFunctionType(typeSyntax: FunctionTypeSyntax, context: TypeResolutionContext): FunctionType {
        val inlineDeclarations = typeSyntax.typeParameters.map(::inlineTypeParameterDeclaration)
        val childContext = context.withOverlayDeclarations(inlineDeclarations)
        val typeParameters = inlineDeclarations.map { resolveTypeParameterReference(it, childContext) }
        val parameters = typeSyntax.parameters.map { parameter ->
            val baseType = resolveSyntax(parameter.type, childContext)
            FunctionParameter(
                name = parameter.name ?: if (parameter.vararg) "..." else "_",
                type = if (parameter.vararg) VarargType(baseType) else baseType,
                optional = parameter.optional,
                vararg = parameter.vararg
            )
        }
        val returnType = resolveSyntax(typeSyntax.returnType, childContext)
        return FunctionType(parameters = parameters, returnType = returnType, typeParameters = typeParameters)
    }

    private fun resolveObjectType(typeSyntax: ObjectTypeSyntax, context: TypeResolutionContext): Type {
        val fields = linkedMapOf<String, Type>()
        typeSyntax.fields.forEach { field ->
            val name = when (val fieldName = field.name) {
                is IdentifierObjectFieldNameSyntax -> fieldName.value
                is QuotedObjectFieldNameSyntax -> fieldName.literal.removeSurrounding("\"").removeSurrounding("'")
            }
            val valueType = resolveSyntax(field.type, context)
            fields[name] = if (field.optional) makeOptionalType(valueType) else valueType
        }

        val indexTables = typeSyntax.indexers.map { indexer ->
            TableType(
                fields = emptyMap(),
                indexSignature = TableType.IndexSignature(
                    keyType = resolveSyntax(indexer.keyType, context),
                    valueType = resolveSyntax(indexer.valueType, context)
                )
            )
        }

        return when (indexTables.size) {
            0 -> TableType(fields = fields)
            1 -> TableType(fields = fields, indexSignature = indexTables.single().indexSignature)
            else -> makeIntersectionType(
                listOf(TableType(fields = fields, indexSignature = indexTables.first().indexSignature)) + indexTables.drop(1)
            )
        }
    }

    private fun resolveTypeParameterReference(
        declaration: BinderDeclaration,
        context: TypeResolutionContext
    ): TypeParameterType {
        if (binder.declarationIndex.getDeclaration(declaration.id) != null) {
            return if (resolvedDeclarations[declaration.id]?.declaredType is TypeParameterType) {
                resolvedDeclarations.getValue(declaration.id).declaredType as TypeParameterType
            } else if (!typeParameterStack.add(declaration.id)) {
                TypeParameterType(declaration.name)
            } else {
                try {
                    val constraint = declaration.declaredTypeSyntax?.let { resolveSyntax(it, context) }
                    val defaultType = declaration.documentation?.docComment?.tags
                        .orEmpty()
                        .filterIsInstance<GenericTagSyntax>()
                        .flatMap { it.parameters }
                        .lastOrNull { it.name == declaration.name && it.defaultTypeText != null }
                        ?.defaultTypeText
                        ?.let(::parseTypeSyntax)
                        ?.let { resolveSyntax(it, context) }
                    TypeParameterType(declaration.name, constraint, defaultType)
                } finally {
                    typeParameterStack.remove(declaration.id)
                }
            }
        }

        inlineTypeParameters[declaration.id]?.let { return it }
        if (!inlineTypeParameterStack.add(declaration.id)) {
            return TypeParameterType(declaration.name)
        }

        try {
            val constraint = declaration.declaredTypeSyntax?.let { resolveSyntax(it, context) }
            return TypeParameterType(declaration.name, constraint).also {
                inlineTypeParameters[declaration.id] = it
            }
        } finally {
            inlineTypeParameterStack.remove(declaration.id)
        }
    }

    private fun normalizeLiteral(value: String): Type {
        val normalized = value.trim()
        return when {
            normalized == "true" -> LiteralType(true, PrimitiveType.BOOLEAN)
            normalized == "false" -> LiteralType(false, PrimitiveType.BOOLEAN)
            normalized == "nil" -> PrimitiveType.NIL
            normalized.startsWith("\"") || normalized.startsWith("'") -> {
                LiteralType(normalized.removeSurrounding("\"").removeSurrounding("'"), PrimitiveType.STRING)
            }

            normalized.contains('.') -> LiteralType(normalized.toDoubleOrNull() ?: normalized, PrimitiveType.NUMBER)
            else -> LiteralType(normalized.toLongOrNull() ?: normalized, PrimitiveType.NUMBER)
        }
    }

    private fun inlineTypeParameterDeclaration(parameter: TypeParameterSyntax): BinderDeclaration {
        return BinderDeclaration(
            id = DeclarationId(nextSyntheticDeclarationId--),
            name = parameter.name,
            kind = DeclarationKind.TYPE_PARAMETER,
            origin = DeclarationOrigin.SYNTHETIC,
            owner = DeclarationOwner.Root,
            declaredTypeSyntax = parameter.constraint
        )
    }

    private fun parseTypeSyntax(text: String): TypeSyntax =
        TypeSyntaxParser.parseOrNull(text.trim()) ?: NamedTypeSyntax(text.trim())

    private fun materializeParentClassSurface(
        type: Type,
        context: TypeResolutionContext,
        aliasStack: MutableList<AliasType>
    ): ClassType? {
        return when (type) {
            is ClassType -> type
            is AppliedType -> materializeAppliedParentClassSurface(type, context, aliasStack)

            is AliasType -> {
                if (aliasStack.any { it === type }) {
                    null
                } else {
                    aliasStack += type
                    val result = materializeParentClassSurface(type.target, context, aliasStack)
                    aliasStack.removeAt(aliasStack.lastIndex)
                    result
                }
            }

            // Multi-parent @class (e.g. `LuaActivity: AndroidLuaContext|android.app.Activity`
            // or comma-separated `Child: Base1, Base2`): merge every resolvable branch's members.
            is UnionType -> mergeParentBranches(type.types, context, aliasStack)
            is MultiReturnType -> mergeParentBranches(type.types, context, aliasStack)

            else -> type.unwrapAliases() as? ClassType
        }
    }

    private fun mergeParentBranches(
        parentTypes: Iterable<Type>,
        context: TypeResolutionContext,
        aliasStack: MutableList<AliasType>
    ): ClassType? {
        val branches = parentTypes.mapNotNull { branch ->
            materializeParentClassSurface(branch, context, aliasStack)
        }
        return when (branches.size) {
            0 -> null
            1 -> branches.single()
            else -> {
                val primary = branches.first()
                val mergedFields = linkedMapOf<String, Type>()
                val mergedMethods = linkedMapOf<String, Type>()
                branches.forEach { branch ->
                    mergedFields.putAll(branch.getAllFields())
                    mergedMethods.putAll(branch.getAllMethods())
                }
                primary.copy(
                    fields = mergedFields,
                    methods = mergedMethods
                )
            }
        }
    }

    private fun materializeAppliedParentClassSurface(
        type: AppliedType,
        context: TypeResolutionContext,
        aliasStack: MutableList<AliasType>
    ): ClassType? {
        val declaration = typeSubstitutor.resolveAppliedTargetDeclaration(type.baseName, context) ?: return null

        val resolvedDeclaration = resolveDeclaration(declaration.id)
        val resolvedType = resolvedDeclaration.declaredType ?: return null
        val ownedTypeParameters = ownedTypeParameters(declaration.id)

        if (ownedTypeParameters.size != type.typeArguments.size) {
            return null
        }

        val mapping = ownedTypeParameters.zip(type.typeArguments).associate { (parameter, argument) ->
            parameter.name to argument
        }
        val substitutionTarget = (resolvedType as? AliasType)?.target ?: resolvedType
        val substituted = typeSubstitutor.substitute(substitutionTarget, mapping, preserveOwnTypeParameters = false)

        return materializeParentClassSurface(substituted, context, aliasStack)
    }

    private fun primitiveTypeFor(name: String): Type? = when (name) {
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
        else -> null
    }

    private fun BinderDeclaration.findOwningFunctionParamTag(): ParamTagSyntax? {
        val ownerId = (owner as? DeclarationOwner.Declaration)?.declarationId ?: return null
        val functionDeclaration = binder.declarationIndex.getDeclaration(ownerId) ?: return null
        return functionDeclaration.documentation?.docComment?.tags
            .orEmpty()
            .filterIsInstance<ParamTagSyntax>()
            .lastOrNull { tag -> tag.name == name || (tag.vararg && name == "...") }
    }

    private fun BinderDeclaration.findOwningFunctionVarargTag(): VarargTagSyntax? {
        val ownerId = (owner as? DeclarationOwner.Declaration)?.declarationId ?: return null
        val functionDeclaration = binder.declarationIndex.getDeclaration(ownerId) ?: return null
        return functionDeclaration.documentation?.docComment?.tags
            .orEmpty()
            .filterIsInstance<VarargTagSyntax>()
            .lastOrNull()
    }

    /** Shared flatten of composite type syntax (union of unions / intersection of intersections). */
    private fun flattenedComposite(types: List<Type>, nestedMembers: (Type) -> Set<Type>?): LinkedHashSet<Type> {
        val flattened = linkedSetOf<Type>()
        types.forEach { type ->
            val nested = nestedMembers(type)
            if (nested != null) {
                flattened += nested
            } else {
                flattened += type
            }
        }
        return flattened
    }

    private fun makeUnionType(types: List<Type>): Type {
        val flattened = flattenedComposite(types) { (it as? UnionType)?.types }
        return when (flattened.size) {
            0 -> NeverType
            1 -> flattened.single()
            else -> UnionType(flattened)
        }
    }

    private fun makeIntersectionType(types: List<Type>): Type {
        val flattened = flattenedComposite(types) { (it as? IntersectionType)?.types }
        return when (flattened.size) {
            0 -> PrimitiveType.ANY
            1 -> flattened.single()
            else -> IntersectionType(flattened)
        }
    }

    private fun makeOptionalType(type: Type): Type = makeUnionType(listOf(type, PrimitiveType.NIL))
}

private inline fun <reified T> DeclarationDocumentation?.findDocTag(): T? {
    return this?.docComment?.tags?.filterIsInstance<T>()?.lastOrNull()
}

private fun DeclarationDocumentation?.withResolved(
    inlineType: Type? = this?.resolvedInlineType,
    parameterTypes: Map<String, Type> = this?.resolvedParameterTypes.orEmpty(),
    returnTypes: List<Type> = this?.resolvedReturnTypes.orEmpty(),
    parentType: Type? = this?.resolvedParentType,
    overloadTypes: List<FunctionType> = this?.resolvedOverloadTypes.orEmpty()
): DeclarationDocumentation? {
    val current = this ?: if (
        inlineType == null && parameterTypes.isEmpty() && returnTypes.isEmpty() && parentType == null && overloadTypes.isEmpty()
    ) {
        return null
    } else {
        DeclarationDocumentation()
    }

    return current.copy(
        resolvedInlineType = inlineType,
        resolvedParameterTypes = parameterTypes,
        resolvedReturnTypes = returnTypes,
        resolvedParentType = parentType,
        resolvedOverloadTypes = overloadTypes
    )
}
