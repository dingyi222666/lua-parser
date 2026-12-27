package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.parser.ast.node.AssignmentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.ConstantNode
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.LambdaDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableKey
import io.github.dingyi222666.luaparser.parser.ast.node.UnaryExpression
import io.github.dingyi222666.luaparser.parser.ast.node.safeParent
import io.github.dingyi222666.luaparser.semantic.SemanticWorkspaceContext
import io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationNamespace
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOwner
import io.github.dingyi222666.luaparser.semantic.types.model.AppliedType
import io.github.dingyi222666.luaparser.semantic.types.model.ArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.CallableType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.CustomType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.IntersectionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaContainerKind
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaMemberKind
import io.github.dingyi222666.luaparser.semantic.types.model.LiteralType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.TableType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.TypeParameterType
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import io.github.dingyi222666.luaparser.semantic.types.model.javaContainerKind
import io.github.dingyi222666.luaparser.semantic.types.model.unwrapAliases
import io.github.dingyi222666.luaparser.semantic.types.resolve.intersectionTypeOf
import io.github.dingyi222666.luaparser.semantic.types.resolve.unionTypeOf

/**
 * LuaJava / Android-Lua reflective type support extracted from [ExpressionTypeEvaluator]:
 * handles `bindClass`, `newInstance`, `createProxy`, `loadLib`, `newArray`, `createArray`,
 * `getContext`, dynamic `import`, JVM constructor calls, and Java fluent void/nil returns.
 */
internal class LuaJavaTypeSupport(
    private val binder: BinderPassResult,
    private val workspaceContext: SemanticWorkspaceContext,
    private val memberResolver: MemberResolver,
    private val callChecker: CallChecker,
    private val evaluate: (ExpressionNode, ExpressionTypeEvaluator.Context) -> Type,
    private val evaluateReferenceBaseType: (ExpressionNode, ExpressionTypeEvaluator.Context) -> Type,
    private val buildCallArgumentSequences: (CallExpression, ExpressionTypeEvaluator.Context) -> List<ValueSequence>,
    private val callArgumentSequences: (List<ExpressionNode>, ExpressionTypeEvaluator.Context) -> List<ValueSequence>,
    private val classifyLuaJavaHelper: (ExpressionNode, ExpressionTypeEvaluator.Context) -> LuaJavaHelperKind?,
    private val isImportCallBase: (ExpressionNode, ExpressionTypeEvaluator.Context, MutableSet<DeclarationId>) -> Boolean,
    private val isLuaJavaHelperOwner: (Identifier?, ExpressionTypeEvaluator.Context) -> Boolean,
    private val findVisibleValueDeclaration: (String, Position, ExpressionTypeEvaluator.Context) -> BinderDeclaration?,
    private val localDeclarationInitializer: (BinderDeclaration) -> ExpressionNode?,
    private val staticTableKeyName: (TableKey) -> String?
) {
    // Re-entry guard for contextual callback parameter inference (prevents cycles when a call's
    // argument callback queries its enclosing call or assignment target).
    private val activeContextualCallbacks = mutableSetOf<ExpressionNode>()
    // Context-dependent results belong to this document's semantic model. Provider-owned
    // class metadata is cached separately by classpath identity.
    private val androidLuaHydratedSurfaceCache = mutableMapOf<String, Type>()
    // Per-evaluator memo over workspaceContext.resolveImportTarget: avoids repeatedly
    // rebuilding activeImportTargets / scanning reflection caches for the same class names.
    private val workspaceImportTargetCache = hashMapOf<String, Any>()
    private val luaJavaImportTargetCache = hashMapOf<String, Any>()
    // Per-evaluator ClassType hydration memos: Java-backed overlay ClassTypes like LuaActivity
    // otherwise rebuild a fresh JavaClassType copy and re-flatten Activity's ~600-member hierarchy
    // on every `activity.xxx` access in the document.
    private val hydratedWorkspaceClassTypes = hashMapOf<ClassType, Type>()
    private val hydratedLuaJavaClassTypes = hashMapOf<ClassType, Type>()
    private val memoizedWorkspaceImportResolver: JavaImportResolver = workspaceContext.resolveImportTarget?.let { resolver ->
        { target: String ->
            val cached = workspaceImportTargetCache[target]
            if (cached != null) {
                if (cached === MISSING_IMPORT_TARGET) null else cached as WorkspaceImportedSymbol
            } else {
                val resolved = resolver(target)
                workspaceImportTargetCache[target] = resolved ?: MISSING_IMPORT_TARGET
                resolved
            }
        }
    }
    private val memoizedLuaJavaImportResolver: (String) -> WorkspaceImportedSymbol? = { target ->
        resolveLuaJavaImportTarget(target)
    }

    fun resolveWorkspaceImportTarget(target: String): WorkspaceImportedSymbol? =
        memoizedWorkspaceImportResolver?.invoke(target)

    fun resolveLuaJavaImportTarget(target: String): WorkspaceImportedSymbol? {
        val cached = luaJavaImportTargetCache[target]
        if (cached != null) {
            return if (cached === MISSING_IMPORT_TARGET) null else cached as WorkspaceImportedSymbol
        }
        val resolved = memoizedWorkspaceImportResolver?.invoke(target)
            ?: workspaceContext.workspaceResolver?.importTargetSymbol(target)
        luaJavaImportTargetCache[target] = resolved ?: MISSING_IMPORT_TARGET
        return resolved
    }

    fun hydrateLuaJavaProviderType(type: Type): Type = when (type) {
        is ClassType -> hydratedLuaJavaClassTypes.getOrPut(type) {
            type.hydrateJavaProviderType(memoizedLuaJavaImportResolver)
        }
        else -> type.hydrateJavaProviderType(memoizedLuaJavaImportResolver)
    }

    fun hydrateWorkspaceProviderType(type: Type): Type = when (type) {
        is ClassType -> hydratedWorkspaceClassTypes.getOrPut(type) {
            type.hydrateJavaProviderType(memoizedWorkspaceImportResolver)
        }
        else -> type.hydrateJavaProviderType(memoizedWorkspaceImportResolver)
    }

    /**
     * ALua keeps the Java receiver when an instance method returns Java void/null, enabling
     * `JavaType().setA(...).setB(...)`. Lua callables and Java static calls keep their declared
     * return types.
     */
    fun aluaJavaFluentReturnType(
        node: CallExpression,
        context: ExpressionTypeEvaluator.Context,
        returnType: Type
    ): Type {
        if (returnType != PrimitiveType.VOID && returnType != PrimitiveType.NIL &&
            (returnType !is UnionType || PrimitiveType.NIL !in returnType.types)
        ) return returnType
        val member = effectiveLuaCallBase(node) as? MemberExpression ?: return returnType
        val receiverType = hydrateWorkspaceProviderType(evaluateReferenceBaseType(member.base, context))
        if (receiverType !is JavaInstanceType && receiverType !is JavaArrayType) {
            return returnType
        }
        return when (returnType) {
            PrimitiveType.VOID, PrimitiveType.NIL -> receiverType
            is UnionType -> {
                if (PrimitiveType.NIL !in returnType.types) {
                    returnType
                } else {
                    unionTypeOf(returnType.types.map { type ->
                        if (type == PrimitiveType.NIL) receiverType else type
                    })
                }
            }
            else -> returnType
        }
    }

    fun resolveDynamicImportCall(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        if (!isImportCallBase(effectiveBase, context, mutableSetOf())) return null
        val importedTargets = extractImportCallStringTargets(node, requireSingleArgument = true)
        val importedTypes = importedTargets.mapNotNull { workspaceContext.resolveImportTarget?.invoke(it)?.moduleType }
        if (importedTypes.isEmpty()) return null
        return if (importedTargets.size == 1 && importedTypes.size == 1) importedTypes.single()
        else ArrayType(elementType = unionTypeOf(importedTypes))
    }

    fun resolveLuaJavaHelperColonCall(
        effectiveBase: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        val base = effectiveBase as? MemberExpression ?: return null
        if (base.indexer != ":" || LuaJavaHelperKind.fromName(base.identifier.name) == null) return null
        val owner = base.base as? Identifier ?: return null
        if (!isLuaJavaHelperOwner(owner, context)) {
            return null
        }
        return PrimitiveType.UNKNOWN
    }

    fun resolveBindClassCall(node: CallExpression, context: ExpressionTypeEvaluator.Context): ModuleType? {
        val target = callStringArgumentAt(node) ?: return null
        return luaJavaHelperCallReturn(LuaJavaHelperKind.BIND_CLASS, node, target, context) as? ModuleType
    }

    /**
     * Shared probe for the degrading direct LuaJava helper calls (newInstance / loadLib):
     * a recognized helper with missing/dynamic string targets degrades to unknown instead
     * of null — dynamic class names must not inherit the JavaObject stub return from
     * newInstance overlays (TASK-682), and invalid loadLib args must not keep a silent
     * static-member surface (TASK-593).
     */
    fun resolveLuaJavaDegradingHelperCall(
        node: CallExpression,
        context: ExpressionTypeEvaluator.Context,
        helperKind: LuaJavaHelperKind
    ): Type {
        val target = callStringArgumentAt(node) ?: return UnknownType
        return luaJavaHelperCallReturn(helperKind, node, target, context) ?: UnknownType
    }

    fun resolveCreateProxyCall(node: CallExpression): Type? {
        val interfaceTargets = extractCreateProxyTargets(node)
        if (interfaceTargets.isEmpty()) return null
        return createProxySurface(interfaceTargets)
    }

    fun resolveLuaJavaCreateArrayCall(node: CallExpression): Type {
        // createArray(className, values) is always a single-rank JVM array.
        // Element display: java.lang.String/char/string map to PrimitiveType.STRING so
        // hover is honest `string[]` (LuaJavaArrayHelpersTddTest hard lock). Object
        // classes stay reflected instance surfaces (e.g. java.util.Locale[]).
        val elementType = callStringArgumentAt(node)?.let(::javaArrayElementTypeForTarget) ?: UnknownType
        return JavaArrayType(elementType = hydrateWorkspaceProviderType(elementType))
    }

    /**
     * TASK-246 / TASK-525 / TASK-592 / TASK-588: LuaJava `newArray(class, dim1 [, dim2, ...])` typing.
     *
     * Valid multi-dimensional allocations return nested single-rank [JavaArrayType] wrappers
     * equal to the dimension-argument count (`T[][]` for two dims). Index peeling then yields
     * intermediate array surfaces (`T[]`) before the component root. Display uses repeated
     * "[]" only (never "[[]]"). Invalid/missing dimensions still degrade to `unknown[]`
     * without inventing a component class (TASK-525 diagnostics).
     */
    fun resolveLuaJavaNewArrayCall(node: CallExpression, context: ExpressionTypeEvaluator.Context): Type {
        if (!hasValidNewArrayDimensions(node, context)) {
            return JavaArrayType(elementType = UnknownType)
        }
        val arguments = effectiveLuaCallArguments(node)
        val componentType = arguments.firstOrNull()?.let { evaluate(it, context) }?.let(::javaClassElementType)
            ?: UnknownType
        val hydratedComponent = hydrateWorkspaceProviderType(componentType)
        val rank = (arguments.size - 1).coerceAtLeast(1)
        return nestedJavaArrayType(hydratedComponent, rank)
    }

    fun resolveJvmConstructorCall(node: CallExpression, context: ExpressionTypeEvaluator.Context): Type? {
        // Only class modules (or AndroLua preloaded @java-class globals like LuaAdapter)
        // can become constructor modules. Hydrating ordinary Lua function signatures here
        // repeats the regular call path's work.
        val rawBase = evaluateReferenceBaseType(node.base, context)
        val baseModule = when (rawBase) {
            is ModuleType -> rawBase
            is ClassType -> rawBase.javaClassName?.let { resolveLuaJavaImportTarget(it)?.moduleType }
            is JavaClassType -> resolveLuaJavaImportTarget(rawBase.javaName.canonicalName)?.moduleType
                ?: resolveLuaJavaImportTarget(rawBase.javaName.binaryName)?.moduleType
            else -> null
        } ?: return null
        val moduleType = hydrateWorkspaceProviderType(baseModule) as? ModuleType ?: return null
        val instanceType = moduleType.javaInstanceSurface() ?: return null
        val constructorSurface = moduleType.constructorSurface()
        if (constructorSurface == null) {
            // ALua+ interface / SAM proxy construction sugar: `View.OnTouchListener { onTouch = ... }`
            // or `Runnable { run = ... }` where the Java class is an interface with no constructors.
            val javaInstance = hydrateWorkspaceProviderType(instanceType) as? JavaInstanceType
            val args = effectiveLuaCallArguments(node)
            val isProxyArg = args.size == 1 && (
                args[0] is TableConstructorExpression ||
                    args[0] is FunctionDeclaration ||
                    args[0] is LambdaDeclaration
                )
            if (isProxyArg && javaInstance != null &&
                javaInstance.classType.constructors.isEmpty &&
                javaInstance.classType.superClass == null
            ) {
                return javaInstance
            }
            return UnknownType
        }
        val result = callChecker.checkCallValues(
            constructorSurface,
            buildCallArgumentSequences(node, context),
            context.lexicalScopeId,
            isJavaCall = true
        )
        return if (result.isSuccess) hydrateWorkspaceProviderType(instanceType) else UnknownType
    }

    /**
     * `luajava.new(BoundClass, ...)` constructs an instance of `BoundClass` using the
     * trailing arguments against its JVM constructors, returning its resolved [JavaInstanceType].
     */
    fun resolveLuaJavaNewCall(node: CallExpression, context: ExpressionTypeEvaluator.Context): Type {
        val arguments = effectiveLuaCallArguments(node)
        val classArg = arguments.firstOrNull() ?: return UnknownType
        val moduleType = resolveBoundJavaClassModule(classArg, context) ?: return UnknownType
        val instanceType = moduleType.javaInstanceSurface() ?: return UnknownType
        val constructorSurface = moduleType.constructorSurface() ?: return UnknownType
        val result = callChecker.checkCallValues(
            constructorSurface,
            callArgumentSequences(arguments.drop(1), context),
            context.lexicalScopeId,
            isJavaCall = true
        )
        return if (result.isSuccess) hydrateLuaJavaProviderType(instanceType) else UnknownType
    }

    /**
     * RW-GAP-06: Narrows `Context.getSystemService(Context.*_SERVICE)` and
     * `Context.getSystemService("service_name")` (as well as API 23 `getSystemService(ManagerClass)`)
     * to the concrete Android manager [JavaInstanceType] so completions and hover resolve directly.
     */
    fun resolveGetSystemServiceCall(
        node: CallExpression,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        val member = effectiveLuaCallBase(node) as? MemberExpression ?: return null
        if (member.identifier.name != "getSystemService") return null
        val receiverType = hydrateWorkspaceProviderType(evaluateReferenceBaseType(member.base, context))
        if (!isAndroidContextLikeType(receiverType)) return null
        val arg = effectiveLuaCallArguments(node).singleOrNull() ?: return null
        val managerFqcn = resolveSystemServiceManagerFqcn(arg, context)
        if (managerFqcn != null) {
            return resolveHydratedJavaInstance(managerFqcn)
        }
        // Android API 23 `Context.getSystemService(Class<T>)` overload: `getSystemService(ClipboardManager)`
        val classModule = resolveBoundJavaClassModule(arg, context)
        return classModule?.javaInstanceSurface()?.let(::hydrateLuaJavaProviderType)
    }

    /**
     * RW-GAP-05: Contextual callback parameter type inference for untyped `function(...)` /
     * `lambda ...:` parameters passed to:
     * - `LuaDrawable(function(canvas, paint, selfDrawable) ... end)` (and `luajava.new`/`newInstance`)
     * - `Http.get`/`post`/`put`/`delete`/`download` callbacks
     * - Java SAM listener method/constructor calls (`view.setOnClickListener(function(v) ...)`)
     * - Java SAM / proxy / `luajava.override` / `luajava.createProxy` tables
     *   (`View.OnTouchListener { onTouch = function(v, ev) ... }`,
     *   `luajava.override(WebViewClient, { onPageFinished = function(view, url) ... })`)
     * - ALua+ event property assignments (`btn.onClick = function(v) ...`,
     *   `hdSwitch.onCheckedChange = function(btn, isChecked) ...`)
     */
    fun contextualCallbackParameterType(
        declaration: BinderDeclaration,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        if (declaration.kind != DeclarationKind.PARAMETER) return null
        val ownerLambda = (declaration.owner as? DeclarationOwner.Lexical)?.node as? LambdaDeclaration
        if (ownerLambda != null) {
            val paramIndex = ownerLambda.params.indexOfFirst { it.name == declaration.name }
            if (paramIndex < 0) return null
            return contextualCallbackParameterType(ownerLambda, paramIndex, context)
        }
        val function = resolveOwningFunctionDeclaration(binder, declaration) ?: return null
        val paramIndex = function.params.indexOfFirst { it.name == declaration.name }
        if (paramIndex < 0) return null
        return contextualCallbackParameterType(function, paramIndex, context)
    }

    fun contextualCallbackParameterType(
        callbackNode: ExpressionNode,
        paramIndex: Int,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        if (paramIndex < 0) return null
        if (!activeContextualCallbacks.add(callbackNode)) return null
        return try {
            resolveContextualCallbackParameterType(callbackNode, paramIndex, context)
        } finally {
            activeContextualCallbacks.remove(callbackNode)
        }
    }

    private fun resolveContextualCallbackParameterType(
        callbackNode: ExpressionNode,
        paramIndex: Int,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        val parent = callbackNode.safeParent ?: return null
        val outerScopeId = binder.positionQueries.getScopeAt(parent.range.start)?.id ?: context.lexicalScopeId
        val outerContext = ExpressionTypeEvaluator.Context(lexicalScopeId = outerScopeId)

        return when (parent) {
            is CallExpression -> resolveCallArgumentCallbackParameterType(parent, callbackNode, paramIndex, outerContext)
            is TableKey -> resolveTableEntryCallbackParameterType(parent, callbackNode, paramIndex, outerContext)
            is AssignmentStatement -> resolveAssignmentCallbackParameterType(parent, callbackNode, paramIndex, outerContext)
            else -> null
        }
    }

    private fun resolveCallArgumentCallbackParameterType(
        call: CallExpression,
        callbackNode: ExpressionNode,
        paramIndex: Int,
        outerContext: ExpressionTypeEvaluator.Context
    ): Type? {
        val args = effectiveLuaCallArguments(call)
        val argIndex = args.indexOf(callbackNode)
        if (argIndex < 0) return null

        // 1. Known ALua+ runtime callback helpers/constructors (`LuaDrawable`, `Http.*`)
        resolveAluaCallbackCallParameterType(call, args, argIndex, paramIndex, outerContext)?.let { return it }

        // 2. General callable / Java SAM parameter extraction from the callee's signatures
        val base = effectiveLuaCallBase(call)
        val receiverOffset = if (base is MemberExpression && base.indexer == ":") 1 else 0
        val baseType = hydrateLuaJavaProviderType(evaluateReferenceBaseType(base, outerContext))
        val signatures = when {
            baseType is ModuleType && baseType.fields["__call"] != null -> {
                (baseType.constructorSurface() as? CallableType)?.callSignatures.orEmpty()
            }
            else -> callChecker.resolveCallable(baseType, outerContext.lexicalScopeId).signatures
        }
        if (signatures.isEmpty()) return null
        val effectiveArgIndex = if (baseType is ModuleType && baseType.fields["__call"] != null) {
            argIndex
        } else {
            argIndex + receiverOffset
        }
        val expectedArgCount = args.size + if (baseType is ModuleType && baseType.fields["__call"] != null) 0 else receiverOffset
        val arityMatched = signatures.filter { sig ->
            val required = sig.parameters.count { !it.optional && !it.vararg }
            val hasVararg = sig.parameters.any { it.vararg }
            expectedArgCount >= required && (hasVararg || expectedArgCount <= sig.parameters.size)
        }.ifEmpty { signatures }

        val candidates = arityMatched.mapNotNull { sig ->
            val expectedParamType = sig.parameters.getOrNull(effectiveArgIndex)?.type ?: return@mapNotNull null
            extractCallbackParameterType(expectedParamType, paramIndex)
        }.distinct()
        return candidates.singleOrNull()
    }

    private fun resolveAluaCallbackCallParameterType(
        call: CallExpression,
        args: List<ExpressionNode>,
        argIndex: Int,
        paramIndex: Int,
        outerContext: ExpressionTypeEvaluator.Context
    ): Type? {
        val base = effectiveLuaCallBase(call)
        val helperKind = classifyLuaJavaHelper(base, outerContext)

        // `LuaDrawable(fn)`, `luajava.new(LuaDrawable, fn)`, `luajava.newInstance("com.androlua.LuaDrawable", fn)`
        val isLuaDrawableCallback = when {
            helperKind == LuaJavaHelperKind.NEW && argIndex == 1 ->
                args.firstOrNull()?.let { targetJavaClassName(it, outerContext) } == LUA_DRAWABLE_FQCN
            helperKind == LuaJavaHelperKind.NEW_INSTANCE && argIndex == 1 ->
                callStringArgumentAt(call) == LUA_DRAWABLE_FQCN
            helperKind == null && argIndex == 0 ->
                targetJavaClassName(base, outerContext) == LUA_DRAWABLE_FQCN
            else -> false
        }
        if (isLuaDrawableCallback) {
            val fqcn = LUA_DRAWABLE_CALLBACK_PARAM_FQCNS.getOrNull(paramIndex) ?: return null
            return resolveHydratedJavaInstance(fqcn)
        }

        // `Http.get`/`post`/`put`/`delete`/`download`(..., callback)
        if (base is MemberExpression && argIndex == args.lastIndex) {
            val ownerName = targetJavaClassName(base.base, outerContext)
                ?: (base.base as? Identifier)?.name
            if ((ownerName == "com.androlua.Http" || ownerName == "Http") &&
                base.identifier.name in HTTP_CALLBACK_METHODS
            ) {
                return HTTP_CALLBACK_PARAM_TYPES.getOrNull(paramIndex)
            }
        }
        return null
    }

    private fun resolveTableEntryCallbackParameterType(
        tableKey: TableKey,
        callbackNode: ExpressionNode,
        paramIndex: Int,
        outerContext: ExpressionTypeEvaluator.Context
    ): Type? {
        val methodName = staticTableKeyName(tableKey) ?: return null
        val tableExpr = tableKey.safeParent as? TableConstructorExpression ?: return null
        val parentCall = tableExpr.safeParent as? CallExpression ?: return null
        val callScopeId = binder.positionQueries.getScopeAt(parentCall.range.start)?.id ?: outerContext.lexicalScopeId
        val callContext = ExpressionTypeEvaluator.Context(lexicalScopeId = callScopeId)

        val targetInstances = resolveProxyTableTargetJavaInstances(parentCall, tableExpr, callContext)
        if (targetInstances.isEmpty()) return null

        val callbackParamCount = when (callbackNode) {
            is FunctionDeclaration -> callbackNode.params.size
            is LambdaDeclaration -> callbackNode.params.size
            else -> -1
        }
        val candidates = targetInstances.mapNotNull { instance ->
            val member = instance.allInstanceMembers()[methodName] ?: return@mapNotNull null
            if (member.memberKind != JavaMemberKind.METHOD) return@mapNotNull null
            val callable = member.valueType.withJavaCallableSurface(
                resolveImportTarget = memoizedLuaJavaImportResolver,
                signatureMetadata = member.signatureMetadata
            ) as? CallableType ?: return@mapNotNull null
            val matchingSigs = callable.callSignatures
                .filter { callbackParamCount < 0 || callbackParamCount <= it.parameters.size }
                .ifEmpty { callable.callSignatures }
            matchingSigs.mapNotNull { sig ->
                sig.parameters.getOrNull(paramIndex)?.type
                    ?.let(::hydrateLuaJavaProviderType)
                    ?.takeIf { it != UnknownType }
            }.distinct().singleOrNull()
        }.distinct()
        return candidates.singleOrNull()
    }

    private fun resolveProxyTableTargetJavaInstances(
        parentCall: CallExpression,
        tableExpr: TableConstructorExpression,
        callContext: ExpressionTypeEvaluator.Context
    ): List<JavaInstanceType> {
        val base = effectiveLuaCallBase(parentCall)
        val args = effectiveLuaCallArguments(parentCall)
        when (classifyLuaJavaHelper(base, callContext)) {
            LuaJavaHelperKind.OVERRIDE -> {
                val classArg = args.firstOrNull() ?: return emptyList()
                val instance = resolveJavaInstanceFromExpression(classArg, callContext)
                return listOfNotNull(instance)
            }
            LuaJavaHelperKind.CREATE_PROXY -> {
                return extractCreateProxyTargets(parentCall).mapNotNull(::resolveHydratedJavaInstance)
            }
            else -> Unit
        }
        // SAM interface proxy sugar: `View.OnTouchListener { onTouch = ... }`,
        // `LuaBroadcastReceiver.OnReceiveListener { onReceive = ... }`, `Runnable { run = ... }`.
        // Multi-method custom adapter interfaces (e.g. `AdapterCreator({ onBindViewHolder = ... })`)
        // frequently narrow erased Java supertypes at runtime and stay opt-in via `luajava.override`
        // or explicit `---@param` annotations.
        resolveJavaInstanceFromExpression(base, callContext)
            ?.takeIf { it.javaSamMethod(memoizedLuaJavaImportResolver) != null }
            ?.let { return listOf(it) }

        // Method call expecting a Java interface/listener table: `view.setOnTouchListener({ onTouch = ... })`
        val argIndex = args.indexOf(tableExpr)
        if (argIndex < 0) return emptyList()
        val receiverOffset = if (base is MemberExpression && base.indexer == ":") 1 else 0
        val baseType = hydrateLuaJavaProviderType(evaluateReferenceBaseType(base, callContext))
        val signatures = callChecker.resolveCallable(baseType, callContext.lexicalScopeId).signatures
        return signatures.mapNotNull { sig ->
            val expected = sig.parameters.getOrNull(argIndex + receiverOffset)?.type
                ?.let(::hydrateLuaJavaProviderType)
            expected as? JavaInstanceType
        }.distinct()
    }

    private fun resolveAssignmentCallbackParameterType(
        assignment: AssignmentStatement,
        callbackNode: ExpressionNode,
        paramIndex: Int,
        outerContext: ExpressionTypeEvaluator.Context
    ): Type? {
        val rhsIndex = assignment.variables.indexOf(callbackNode)
        if (rhsIndex < 0) return null
        val member = assignment.init.getOrNull(rhsIndex) as? MemberExpression ?: return null
        val baseType = hydrateLuaJavaProviderType(evaluateReferenceBaseType(member.base, outerContext))
        if (baseType !is JavaInstanceType) return null
        val propertyType = memberResolver
            .resolveMember(baseType, member.identifier.name, preferMethod = false, outerContext.lexicalScopeId)
            .type
            ?.let(::hydrateLuaJavaProviderType)
            ?: return null
        return extractCallbackParameterType(propertyType, paramIndex)
    }

    private fun extractCallbackParameterType(expectedType: Type, paramIndex: Int): Type? {
        val hydrated = hydrateLuaJavaProviderType(expectedType)
        return when (hydrated) {
            is CallableType -> {
                hydrated.callSignatures
                    .mapNotNull { sig ->
                        sig.parameters.getOrNull(paramIndex)?.type
                            ?.let(::hydrateLuaJavaProviderType)
                            ?.takeIf { it != UnknownType }
                    }
                    .distinct()
                    .singleOrNull()
            }
            is JavaInstanceType -> {
                val sam = hydrated.javaSamMethod(memoizedLuaJavaImportResolver) ?: return null
                extractCallbackParameterType(sam, paramIndex)
            }
            is UnionType -> {
                hydrated.types.mapNotNull { branch ->
                    extractCallbackParameterType(branch, paramIndex)
                }.distinct().singleOrNull()
            }
            else -> null
        }
    }

    private fun resolveJavaInstanceFromExpression(
        expression: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): JavaInstanceType? {
        val module = resolveBoundJavaClassModule(expression, context)
        if (module != null) {
            return module.javaInstanceSurface()?.let(::hydrateLuaJavaProviderType) as? JavaInstanceType
        }
        val raw = hydrateLuaJavaProviderType(evaluateReferenceBaseType(expression, context))
        return when (raw) {
            is JavaClassType -> hydrateLuaJavaProviderType(JavaInstanceType(raw)) as? JavaInstanceType
            is JavaInstanceType -> raw
            else -> null
        }
    }

    private fun targetJavaClassName(
        expression: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): String? {
        val raw = evaluateReferenceBaseType(expression, context)
        return when (raw) {
            is ModuleType -> raw.javaClassSurface()?.javaName?.binaryName
                ?: raw.javaClassSurface()?.javaName?.canonicalName
            is JavaClassType -> raw.javaName.binaryName
            is JavaInstanceType -> raw.javaName.binaryName
            is ClassType -> raw.javaClassName
            else -> null
        }
    }

    private fun resolveHydratedJavaInstance(fqcn: String): JavaInstanceType? =
        resolveLuaJavaImportTarget(fqcn)
            ?.moduleType
            ?.javaInstanceSurface()
            ?.let(::hydrateLuaJavaProviderType) as? JavaInstanceType

    private fun isAndroidContextLikeType(type: Type): Boolean = when (type) {
        is JavaInstanceType -> type.isSubtypeOfJavaBinaryName("android.content.Context") ||
            type.isSubtypeOfJavaBinaryName("com.androlua.LuaContext")
        is ClassType -> type.name in ANDROID_CONTEXT_TYPE_NAMES ||
            type.javaClassName in ANDROID_CONTEXT_JAVA_SUPER_NAMES
        is UnionType -> type.types.any(::isAndroidContextLikeType)
        is IntersectionType -> type.types.any(::isAndroidContextLikeType)
        else -> false
    }

    private fun resolveSystemServiceManagerFqcn(
        arg: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): String? {
        when (arg) {
            is MemberExpression -> {
                SYSTEM_SERVICE_CONSTANT_TO_CLASS[arg.identifier.name]?.let { return it }
            }
            is ConstantNode -> {
                stringLiteralOf(arg)?.let { name ->
                    SYSTEM_SERVICE_NAME_TO_CLASS[name]?.let { return it }
                }
            }
            is Identifier -> {
                val declaration = findVisibleValueDeclaration(arg.name, arg.range.start, context)
                val init = declaration?.let(localDeclarationInitializer)
                if (init != null && init !== arg) {
                    resolveSystemServiceManagerFqcn(init, context)?.let { return it }
                }
            }
            else -> Unit
        }
        val evaluated = evaluate(arg, context)
        if (evaluated is LiteralType && evaluated.baseType == PrimitiveType.STRING) {
            (evaluated.value as? String)?.let { name ->
                SYSTEM_SERVICE_NAME_TO_CLASS[name]?.let { return it }
            }
        }
        return null
    }

    /**
     * `luajava.override(BoundClass, implTable)` creates an AndroLua+ subclass override proxy
     * whose runtime type is a subtype of `BoundClass`.
     */
    fun resolveLuaJavaOverrideCall(node: CallExpression, context: ExpressionTypeEvaluator.Context): Type {
        val classArg = effectiveLuaCallArguments(node).firstOrNull() ?: return UnknownType
        val moduleType = resolveBoundJavaClassModule(classArg, context)
        if (moduleType != null) {
            return moduleType.javaInstanceSurface()?.let(::hydrateLuaJavaProviderType) ?: UnknownType
        }
        val rawType = hydrateLuaJavaProviderType(evaluateReferenceBaseType(classArg, context))
        return when (rawType) {
            is JavaClassType -> hydrateLuaJavaProviderType(JavaInstanceType(rawType))
            is JavaInstanceType -> rawType
            else -> UnknownType
        }
    }

    /**
     * Resolves the target class argument of `luajava.instanceof(v, TargetClass)` (or
     * `instanceof(v, TargetClass)`) to its hydrated [JavaInstanceType] so control-flow
     * narrowing can refine `View` / `Object` / `unknown` to `TextView`, `Button`, etc.
     */
    fun resolveInstanceOfTargetType(
        classExpr: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        stringLiteralOf(classExpr)?.let { targetName ->
            return resolveHydratedJavaInstance(targetName)
        }
        return resolveJavaInstanceFromExpression(classExpr, context)
    }

    /**
     * Resolves a Java class name (simple imported name like `TextView` or FQCN like
     * `android.widget.TextView`) to its hydrated [JavaInstanceType] for `---@cast` and
     * generic container element hydration.
     */
    fun resolveJavaInstanceByName(name: String): Type? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val imported = workspaceContext.importedSymbols[trimmed]
            ?: workspaceContext.resolveImportedSymbol?.invoke(trimmed)
        imported?.moduleType?.javaInstanceSurface()?.let(::hydrateLuaJavaProviderType)?.let { return it }
        (imported?.valueType as? ModuleType)?.javaInstanceSurface()?.let(::hydrateLuaJavaProviderType)?.let { return it }
        return resolveHydratedJavaInstance(trimmed)
    }

    /**
     * Converts `luajava.astable(javaContainer)` (or unshadowed `astable(javaContainer)`)
     * into a typed Lua [ArrayType] (for `List<T>` / `Collection<T>` / `Iterable<T>` / `T[]`)
     * or indexed [TableType] (for `Map<K, V>`) so indexing and `ipairs`/`pairs` iteration
     * preserve element/key/value types.
     */
    fun resolveLuaJavaAsTableCall(
        node: CallExpression,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        val base = effectiveLuaCallBase(node)
        if (!isLuaJavaNamedMethodBase(base, "astable", context, linkedSetOf())) {
            return null
        }
        val targetArg = effectiveLuaCallArguments(node).firstOrNull() ?: return null
        val targetType = hydrateWorkspaceProviderType(evaluate(targetArg, context)).unwrapAliases()
        return javaContainerAsLuaTableType(targetType)
    }

    fun isLuaJavaInstanceOfBase(
        base: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): Boolean = isLuaJavaNamedMethodBase(base, "instanceof", context, linkedSetOf())

    private fun isLuaJavaNamedMethodBase(
        base: ExpressionNode,
        helperName: String,
        context: ExpressionTypeEvaluator.Context,
        visited: MutableSet<DeclarationId>
    ): Boolean = when (base) {
        is MemberExpression ->
            base.indexer == "." &&
                base.identifier.name == helperName &&
                isLuaJavaHelperOwner(base.base as? Identifier, context)
        is Identifier -> {
            val declaration = findVisibleValueDeclaration(base.name, base.range.start, context)
            when {
                base.name == helperName &&
                    !context.localOverrides.containsKey(base.name) &&
                    isUnshadowedBuiltinHelperDeclaration(declaration) -> true
                declaration != null && declaration.kind == DeclarationKind.LOCAL && visited.add(declaration.id) -> {
                    val init = localDeclarationInitializer(declaration)
                    init != null && isLuaJavaNamedMethodBase(init, helperName, context, visited)
                }
                else -> false
            }
        }
        else -> false
    }

    fun javaSequenceElementType(type: Type): Type? {
        val hydrated = hydrateWorkspaceProviderType(type).unwrapAliases()
        return when (hydrated) {
            is JavaArrayType -> if (hydrated.dimensions > 1) {
                JavaArrayType(hydrated.elementType, hydrated.dimensions - 1)
            } else {
                hydrated.elementType
            }
            is JavaInstanceType -> {
                if (hydrated.javaContainerKind() != JavaContainerKind.SEQUENCE) return null
                extractJavaSequenceElementType(hydrated)
            }
            is AppliedType -> {
                val simpleName = hydrated.baseName.substringAfterLast('.')
                if (simpleName in JAVA_SEQUENCE_SIMPLE_NAMES && hydrated.typeArguments.isNotEmpty()) {
                    hydrateContainerTypeArgument(hydrated.typeArguments[0])
                } else {
                    null
                }
            }
            is UnionType -> {
                val arms = hydrated.types.filter { it != PrimitiveType.NIL }.mapNotNull(::javaSequenceElementType)
                if (arms.isEmpty()) null else unionTypeOf(arms)
            }
            else -> null
        }
    }

    fun javaMapEntryTypes(type: Type): Pair<Type, Type>? {
        val hydrated = hydrateWorkspaceProviderType(type).unwrapAliases()
        return when (hydrated) {
            is JavaInstanceType -> {
                if (hydrated.javaContainerKind() != JavaContainerKind.MAP) return null
                val keyType = hydrated.typeArguments.getOrNull(0)
                    ?.let(::hydrateContainerTypeArgument)
                    ?.takeUnless { it is TypeParameterType }
                    ?: UnknownType
                val valType = hydrated.typeArguments.getOrNull(1)
                    ?.let(::hydrateContainerTypeArgument)
                    ?.takeUnless { it is TypeParameterType }
                    ?: UnknownType
                keyType to valType
            }
            is AppliedType -> {
                val simpleName = hydrated.baseName.substringAfterLast('.')
                if (simpleName in JAVA_MAP_SIMPLE_NAMES && hydrated.typeArguments.size >= 2) {
                    hydrateContainerTypeArgument(hydrated.typeArguments[0]) to
                        hydrateContainerTypeArgument(hydrated.typeArguments[1])
                } else {
                    null
                }
            }
            is UnionType -> {
                val pairs = hydrated.types.filter { it != PrimitiveType.NIL }.mapNotNull(::javaMapEntryTypes)
                if (pairs.isEmpty()) null else unionTypeOf(pairs.map { it.first }) to unionTypeOf(pairs.map { it.second })
            }
            else -> null
        }
    }

    private fun javaContainerAsLuaTableType(type: Type): Type? = when (val unwrapped = type.unwrapAliases()) {
        is JavaArrayType -> ArrayType(
            if (unwrapped.dimensions > 1) JavaArrayType(unwrapped.elementType, unwrapped.dimensions - 1)
            else unwrapped.elementType
        )
        is JavaInstanceType -> when (unwrapped.javaContainerKind()) {
            JavaContainerKind.SEQUENCE -> ArrayType(extractJavaSequenceElementType(unwrapped))
            JavaContainerKind.MAP -> {
                val (k, v) = javaMapEntryTypes(unwrapped) ?: (UnknownType to UnknownType)
                TableType(indexSignature = TableType.IndexSignature(k, v))
            }
            null -> null
        }
        is AppliedType -> {
            val simpleName = unwrapped.baseName.substringAfterLast('.')
            when {
                simpleName in JAVA_SEQUENCE_SIMPLE_NAMES && unwrapped.typeArguments.isNotEmpty() ->
                    ArrayType(hydrateContainerTypeArgument(unwrapped.typeArguments[0]))
                simpleName in JAVA_MAP_SIMPLE_NAMES && unwrapped.typeArguments.size >= 2 ->
                    TableType(
                        indexSignature = TableType.IndexSignature(
                            hydrateContainerTypeArgument(unwrapped.typeArguments[0]),
                            hydrateContainerTypeArgument(unwrapped.typeArguments[1])
                        )
                    )
                else -> null
            }
        }
        is UnionType -> {
            val nonNil = unwrapped.types.filter { it != PrimitiveType.NIL }
            val converted = nonNil.mapNotNull(::javaContainerAsLuaTableType)
            if (converted.isNotEmpty() && converted.size == nonNil.size) unionTypeOf(converted) else null
        }
        else -> null
    }

    private fun extractJavaSequenceElementType(instance: JavaInstanceType): Type {
        instance.typeArguments.firstOrNull()
            ?.let(::hydrateContainerTypeArgument)
            ?.takeUnless { it == UnknownType || it is TypeParameterType }
            ?.let { return it }
        // Fallback for concrete non-generic List subclasses overriding `get(int)`
        val getMember = instance.allInstanceMembers()["get"]
        val callable = getMember?.valueType as? CallableType
        val ret = callable?.callSignatures
            ?.firstOrNull { it.parameters.size == 1 }
            ?.returnType
            ?.let(::hydrateLuaJavaProviderType)
            ?.takeUnless {
                it == UnknownType ||
                    it is TypeParameterType ||
                    (it is JavaInstanceType && it.javaName.binaryName == "java.lang.Object")
            }
        return ret ?: UnknownType
    }

    private fun hydrateContainerTypeArgument(type: Type): Type {
        val hydrated = hydrateWorkspaceProviderType(type)
        if (hydrated is CustomType) {
            resolveJavaInstanceByName(hydrated.name)?.let { return it }
        }
        return hydrated
    }

    private fun resolveBoundJavaClassModule(
        expression: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): ModuleType? {
        val raw = evaluateReferenceBaseType(expression, context)
        val module = when (raw) {
            is ModuleType -> raw
            is ClassType -> raw.javaClassName?.let { resolveLuaJavaImportTarget(it)?.moduleType }
            is JavaClassType -> resolveLuaJavaImportTarget(raw.javaName.canonicalName)?.moduleType
                ?: resolveLuaJavaImportTarget(raw.javaName.binaryName)?.moduleType
            else -> null
        } ?: return null
        return hydrateLuaJavaProviderType(module) as? ModuleType ?: module
    }

    /**
     * TASK-575: `luajava.getContext()` returns the Android-Lua host context surface.
     *
     * Prefer the documented [ClassType] named `AndroidLuaContext` (and its members from
     * the AndroLua `_G` overlay) so hover is non-unknown and completion can list
     * expected context helpers. Do not invent android.jar-only members here.
     */
    fun resolveGetContextCall(): Type {
        return androidLuaHydratedSurfaceCache.getOrPut("AndroidLuaContext") {
            resolveDocumentedAndroidLuaContextType() ?: UnknownType
        }
    }

    /**
     * Shared LuaJava helper return typing for a recognized helper call
     * (bindClass / newInstance / createProxy / loadLib). Single source of truth for the
     * direct-initializer path and the transitive declaration-chain path; null means
     * "helper not applicable here", letting the caller fall through.
     */
    fun luaJavaHelperCallReturn(
        helperKind: LuaJavaHelperKind,
        call: CallExpression,
        target: String,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        return when (helperKind) {
            LuaJavaHelperKind.BIND_CLASS -> resolveLuaJavaImportTarget(target)?.moduleType

            LuaJavaHelperKind.NEW_INSTANCE -> {
                val moduleType = resolveLuaJavaImportTarget(target)?.moduleType ?: return null
                if (!newInstanceConstructorShapeMatches(moduleType, call, context)) {
                    UnknownType
                } else {
                    moduleType.javaInstanceSurface()
                        ?.let(::hydrateLuaJavaProviderType)
                        ?: UnknownType
                }
            }

            LuaJavaHelperKind.CREATE_PROXY -> createProxySurface(extractCreateProxyTargets(call))

            LuaJavaHelperKind.LOAD_LIB -> {
                if (!hasValidLoadLibArguments(call)) {
                    UnknownType
                } else {
                    val memberName = callStringArgumentAt(call, argumentIndex = 1) ?: return UnknownType
                    resolveLoadLibMemberType(target, memberName, context)
                }
            }

            else -> null
        }
    }

    /**
     * O(1) string-argument resolution for `bindClass("...")` and `loadLib("...", "...")`.
     * Only inspects the constant's direct enclosing call instead of walking up to `ChunkNode`.
     */
    fun resolveLuaJavaStringArgumentType(node: ConstantNode, context: ExpressionTypeEvaluator.Context): Type? {
        val call = directEnclosingCallExpression(node) ?: return null
        val helperKind = classifyLuaJavaHelper(effectiveLuaCallBase(call), context) ?: return null
        return when (helperKind) {
            LuaJavaHelperKind.BIND_CLASS -> {
                if (effectiveLuaCallArguments(call).getOrNull(0) !== node) return null
                resolveLuaJavaImportTarget(node.stringOf())?.moduleType
            }
            LuaJavaHelperKind.LOAD_LIB -> {
                if (effectiveLuaCallArguments(call).getOrNull(1) !== node) return null
                val target = callStringArgumentAt(call) ?: return null
                resolveLoadLibMemberType(target, node.stringOf(), context).takeIf { it != UnknownType }
            }
            else -> null
        }
    }

    fun hasValidLoadLibArguments(node: CallExpression): Boolean =
        effectiveLuaCallArguments(node).let { arguments ->
            arguments.size == 2 && arguments.all { !stringLiteralOf(it).isNullOrEmpty() }
        }

    fun hasValidNewArrayDimensions(node: CallExpression, context: ExpressionTypeEvaluator.Context): Boolean {
        val arguments = effectiveLuaCallArguments(node)
        return arguments.size >= 2 && arguments.drop(1).all { isValidNewArrayDimension(it, context) }
    }

    /** Resolve native load* return classes through the configured provider. */
    fun androidLuaHydratedSurface(alias: String): Type =
        androidLuaHydratedSurfaceCache.getOrPut(alias) {
            val fqcn = when (alias) {
                "AndroidView" -> "android.view.View"
                "AndroidMenu" -> "android.view.Menu"
                "AndroidMenuItem" -> "android.view.MenuItem"
                "Bitmap" -> "android.graphics.Bitmap"
                "Drawable" -> "android.graphics.drawable.Drawable"
                else -> return@getOrPut UnknownType
            }
            val imported = resolveLuaJavaImportTarget(fqcn)
            imported?.moduleType?.javaInstanceSurface() ?: UnknownType
        }

    private fun ModuleType.constructorSurface(): Type? =
        fields["__call"]?.withJavaCallableSurface(resolveImportTarget = memoizedWorkspaceImportResolver)

    private fun newInstanceConstructorShapeMatches(
        moduleType: ModuleType,
        node: CallExpression,
        context: ExpressionTypeEvaluator.Context
    ): Boolean {
        val constructorType = moduleType.constructorSurface() ?: return false
        return callChecker.checkCallValues(
            constructorType,
            callArgumentSequences(effectiveLuaCallArguments(node).drop(1), context),
            context.lexicalScopeId,
            isJavaCall = true
        ).isSuccess
    }

    private fun createProxySurface(interfaceTargets: List<String>): Type {
        val interfaceTypes = interfaceTargets.mapNotNull { target ->
            resolveLuaJavaImportTarget(target)?.moduleType?.javaInstanceSurface()
                ?.let(::hydrateLuaJavaProviderType)
        }
        return if (interfaceTypes.isEmpty()) UnknownType else intersectionTypeOf(interfaceTypes)
    }

    private fun nestedJavaArrayType(componentType: Type, rank: Int): Type {
        var current = componentType
        repeat(rank.coerceAtLeast(1)) { current = JavaArrayType(elementType = current, dimensions = 1) }
        return current
    }

    private fun isValidNewArrayDimension(
        expression: ExpressionNode,
        context: ExpressionTypeEvaluator.Context
    ): Boolean = when (expression) {
        is ConstantNode -> isPositiveNumericConstantDimension(expression)
        is UnaryExpression -> false
        else -> isPositiveNumberLikeDimensionType(evaluate(expression, context))
    }

    private fun isPositiveNumericConstantDimension(node: ConstantNode): Boolean {
        return when (node.constantType) {
            ConstantNode.TYPE.INTERGER -> {
                val typed = runCatching { node.intOf() }.getOrNull()
                if (typed != null && typed > 0) return true
                val text = node.rawValue.toString().trim()
                val value = text.toLongOrNull()
                    ?: text.toDoubleOrNull()?.takeIf { it == it.toLong().toDouble() && !it.isNaN() }?.toLong()
                return value != null && value > 0L
            }
            ConstantNode.TYPE.FLOAT -> {
                val floatValue = runCatching { node.floatOf() }.getOrNull()?.toDouble()
                val value = floatValue?.takeUnless { it.isNaN() } ?: node.rawValue.toString().trim().toDoubleOrNull()
                value != null && value > 0.0 && value == value.toLong().toDouble() && !value.isNaN()
            }
            else -> false
        }
    }

    private fun isPositiveNumberLikeDimensionType(type: Type): Boolean {
        return when (type) {
            is LiteralType -> type.baseType == PrimitiveType.NUMBER && isPositiveNumberLiteral(type.value)
            PrimitiveType.NUMBER -> true
            is UnionType -> type.types.isNotEmpty() && type.types.all(::isPositiveNumberLikeDimensionType)
            else -> false
        }
    }

    private fun isPositiveNumberLiteral(value: Any?): Boolean {
        return when (value) {
            is Double -> value > 0.0 && !value.isNaN() && value == value.toLong().toDouble()
            is Float -> value > 0f && !value.isNaN() && value == value.toLong().toFloat()
            is Number -> {
                val d = value.toDouble()
                d > 0.0 && !d.isNaN()
            }
            is String -> {
                value.trim().toLongOrNull()?.let { it > 0L }
                    ?: value.trim().toDoubleOrNull()?.let { it > 0.0 && !it.isNaN() && it == it.toLong().toDouble() }
                    ?: false
            }
            else -> false
        }
    }

    private fun resolveDocumentedAndroidLuaContextType(): Type? {
        for (name in ANDROID_CONTEXT_GLOBAL_NAMES) {
            val declaration = binder.declarationIndex.declarations.firstOrNull { candidate ->
                candidate.origin == DeclarationOrigin.BUILTIN &&
                    candidate.name == name && candidate.kind.namespace == DeclarationNamespace.VALUE
            } ?: continue
            extractAndroidLuaContextType(declaration.declaredType)?.let { return it }
        }
        return binder.declarationIndex.declarations.asSequence()
            .filter { it.origin == DeclarationOrigin.BUILTIN }
            .mapNotNull { extractAndroidLuaContextType(it.declaredType) }
            .firstOrNull()
    }

    private fun extractAndroidLuaContextType(type: Type?): Type? = when (type) {
        null -> null
        is ClassType -> when (type.name) {
            "AndroidLuaContext" -> type
            "LuaActivity", "LuaService" ->
                type.superClass?.let(::extractAndroidLuaContextType)
                    ?: extractAndroidLuaContextType(type.superType)
            else -> null
        }
        is UnionType -> type.types.asSequence().mapNotNull(::extractAndroidLuaContextType).firstOrNull()
        is IntersectionType -> type.types.asSequence().mapNotNull(::extractAndroidLuaContextType).firstOrNull()
        else -> null
    }

    private fun resolveLoadLibMemberType(
        target: String,
        memberName: String,
        context: ExpressionTypeEvaluator.Context
    ): Type {
        val moduleType = resolveLuaJavaImportTarget(target)?.moduleType ?: return UnknownType
        return memberResolver
            .resolveMember(hydrateLuaJavaProviderType(moduleType), memberName, preferMethod = true, context.lexicalScopeId)
            .type?.let(::hydrateLuaJavaProviderType) ?: UnknownType
    }

    private fun javaArrayElementTypeForTarget(target: String): Type {
        primitiveArrayElementTypeFor(target)?.let { return it }
        val moduleType = resolveLuaJavaImportTarget(target)?.moduleType ?: return UnknownType
        val surface = moduleType.javaInstanceSurface()
            ?.let(::hydrateLuaJavaProviderType)
            ?: return UnknownType
        return primitiveArrayElementTypeFor(surface.displayName) ?: surface
    }

    private fun javaClassElementType(type: Type): Type? {
        val hydrated = hydrateWorkspaceProviderType(type)
        return when (hydrated) {
            is ModuleType -> hydrated.javaInstanceSurface()?.let(::hydrateWorkspaceProviderType)
                ?.let { surface -> primitiveArrayElementTypeFor(surface.displayName) ?: surface }
            is JavaClassType -> JavaInstanceType(hydrated)
            else -> null
        }
    }

    private fun primitiveArrayElementTypeFor(name: String): Type? = when (name) {
        "boolean", "java.lang.Boolean" -> PrimitiveType.BOOLEAN
        "byte", "short", "int", "integer", "long", "float", "double",
        "number", "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
        "java.lang.Long", "java.lang.Float", "java.lang.Double", "java.math.BigDecimal",
        "java.math.BigInteger" -> PrimitiveType.NUMBER
        "char", "string", "java.lang.Character", "java.lang.String", "java.lang.CharSequence" -> PrimitiveType.STRING
        else -> null
    }

    private companion object {
        val ANDROID_CONTEXT_GLOBAL_NAMES = listOf("activity", "this", "service", "context")
        val MISSING_IMPORT_TARGET = Any()

        val JAVA_SEQUENCE_SIMPLE_NAMES = setOf(
            "List", "ArrayList", "LinkedList", "Collection", "Set",
            "HashSet", "LinkedHashSet", "TreeSet", "Iterable",
            "Queue", "Deque", "ArrayDeque", "Vector", "Stack"
        )
        val JAVA_MAP_SIMPLE_NAMES = setOf(
            "Map", "HashMap", "LinkedHashMap", "TreeMap", "ConcurrentHashMap", "Hashtable"
        )

        const val LUA_DRAWABLE_FQCN = "com.androlua.LuaDrawable"
        val LUA_DRAWABLE_CALLBACK_PARAM_FQCNS = listOf(
            "android.graphics.Canvas",
            "android.graphics.Paint",
            "com.androlua.LuaDrawable"
        )
        val HTTP_CALLBACK_METHODS = setOf("get", "post", "put", "delete", "download")
        val HTTP_CALLBACK_PARAM_TYPES = listOf(
            PrimitiveType.NUMBER,
            PrimitiveType.STRING,
            PrimitiveType.STRING,
            PrimitiveType.TABLE
        )

        val ANDROID_CONTEXT_TYPE_NAMES = setOf(
            "AndroidLuaContext",
            "LuaContext",
            "LuaActivity",
            "LuaService",
            "Context",
            "Activity",
            "Service"
        )
        val ANDROID_CONTEXT_JAVA_SUPER_NAMES = setOf(
            "android.content.Context",
            "android.app.Activity",
            "android.app.Service",
            "com.androlua.LuaContext",
            "com.androlua.LuaActivity",
            "com.androlua.LuaService",
            "com.androlua.LuaActivityX"
        )

        val SYSTEM_SERVICE_CONSTANT_TO_CLASS = mapOf(
            "CLIPBOARD_SERVICE" to "android.content.ClipboardManager",
            "CONNECTIVITY_SERVICE" to "android.net.ConnectivityManager",
            "NOTIFICATION_SERVICE" to "android.app.NotificationManager",
            "WINDOW_SERVICE" to "android.view.WindowManager",
            "LAYOUT_INFLATER_SERVICE" to "android.view.LayoutInflater",
            "INPUT_METHOD_SERVICE" to "android.view.inputmethod.InputMethodManager",
            "AUDIO_SERVICE" to "android.media.AudioManager",
            "POWER_SERVICE" to "android.os.PowerManager",
            "ALARM_SERVICE" to "android.app.AlarmManager",
            "LOCATION_SERVICE" to "android.location.LocationManager",
            "DOWNLOAD_SERVICE" to "android.app.DownloadManager",
            "ACTIVITY_SERVICE" to "android.app.ActivityManager",
            "SENSOR_SERVICE" to "android.hardware.SensorManager",
            "WIFI_SERVICE" to "android.net.wifi.WifiManager",
            "VIBRATOR_SERVICE" to "android.os.Vibrator",
            "TELEPHONY_SERVICE" to "android.telephony.TelephonyManager",
            "BLUETOOTH_SERVICE" to "android.bluetooth.BluetoothManager",
            "CAMERA_SERVICE" to "android.hardware.camera2.CameraManager",
            "STORAGE_SERVICE" to "android.os.storage.StorageManager",
            "KEYGUARD_SERVICE" to "android.app.KeyguardManager",
            "SEARCH_SERVICE" to "android.app.SearchManager",
            "DISPLAY_SERVICE" to "android.hardware.display.DisplayManager",
            "BATTERY_SERVICE" to "android.os.BatteryManager",
            "JOB_SCHEDULER_SERVICE" to "android.app.job.JobScheduler",
            "UI_MODE_SERVICE" to "android.app.UiModeManager",
            "USB_SERVICE" to "android.hardware.usb.UsbManager",
            "NFC_SERVICE" to "android.nfc.NfcManager",
            "MEDIA_PROJECTION_SERVICE" to "android.media.projection.MediaProjectionManager",
            "PRINT_SERVICE" to "android.print.PrintManager"
        )

        val SYSTEM_SERVICE_NAME_TO_CLASS = mapOf(
            "clipboard" to "android.content.ClipboardManager",
            "connectivity" to "android.net.ConnectivityManager",
            "notification" to "android.app.NotificationManager",
            "window" to "android.view.WindowManager",
            "layout_inflater" to "android.view.LayoutInflater",
            "input_method" to "android.view.inputmethod.InputMethodManager",
            "audio" to "android.media.AudioManager",
            "power" to "android.os.PowerManager",
            "alarm" to "android.app.AlarmManager",
            "location" to "android.location.LocationManager",
            "download" to "android.app.DownloadManager",
            "activity" to "android.app.ActivityManager",
            "sensor" to "android.hardware.SensorManager",
            "wifi" to "android.net.wifi.WifiManager",
            "vibrator" to "android.os.Vibrator",
            "phone" to "android.telephony.TelephonyManager",
            "bluetooth" to "android.bluetooth.BluetoothManager",
            "camera" to "android.hardware.camera2.CameraManager",
            "storage" to "android.os.storage.StorageManager",
            "keyguard" to "android.app.KeyguardManager",
            "search" to "android.app.SearchManager",
            "display" to "android.hardware.display.DisplayManager",
            "batterymanager" to "android.os.BatteryManager",
            "jobscheduler" to "android.app.job.JobScheduler",
            "uimode" to "android.app.UiModeManager",
            "usb" to "android.hardware.usb.UsbManager",
            "nfc" to "android.nfc.NfcManager",
            "media_projection" to "android.media.projection.MediaProjectionManager",
            "print" to "android.print.PrintManager"
        )
    }
}
