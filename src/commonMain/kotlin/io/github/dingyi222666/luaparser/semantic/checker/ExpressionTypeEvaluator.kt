package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.parser.ast.node.ArrayConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.AssignmentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.BinaryExpression
import io.github.dingyi222666.luaparser.parser.ast.node.BlockNode
import io.github.dingyi222666.luaparser.parser.ast.node.BreakStatement
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.CallStatement
import io.github.dingyi222666.luaparser.parser.ast.node.CaseCause
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.CommentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ConstantNode
import io.github.dingyi222666.luaparser.parser.ast.node.ContinueStatement
import io.github.dingyi222666.luaparser.parser.ast.node.DefaultCause
import io.github.dingyi222666.luaparser.parser.ast.node.DoStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ElseClause
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionOperator
import io.github.dingyi222666.luaparser.parser.ast.node.ForGenericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ForNumericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.GotoStatement
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.IfClause
import io.github.dingyi222666.luaparser.parser.ast.node.IfStatement
import io.github.dingyi222666.luaparser.parser.ast.node.IndexExpression
import io.github.dingyi222666.luaparser.parser.ast.node.LambdaDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.RepeatStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ReturnStatement
import io.github.dingyi222666.luaparser.parser.ast.node.StatementNode
import io.github.dingyi222666.luaparser.parser.ast.node.SwitchStatement
import io.github.dingyi222666.luaparser.parser.ast.node.TableCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableKey
import io.github.dingyi222666.luaparser.parser.ast.node.UnaryExpression
import io.github.dingyi222666.luaparser.parser.ast.node.VarargLiteral
import io.github.dingyi222666.luaparser.parser.ast.node.WhenStatement
import io.github.dingyi222666.luaparser.parser.ast.node.WhileStatement
import io.github.dingyi222666.luaparser.parser.ast.node.safeParent
import io.github.dingyi222666.luaparser.semantic.SemanticWorkspaceContext
import io.github.dingyi222666.luaparser.semantic.mergeWorkspaceGlobalExtension
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationNamespace
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOwner
import io.github.dingyi222666.luaparser.semantic.binder.Scope
import io.github.dingyi222666.luaparser.semantic.binder.ScopeId
import io.github.dingyi222666.luaparser.semantic.binder.comparePositions
import io.github.dingyi222666.luaparser.semantic.binder.isChunkGlobalFunctionDeclaration
import io.github.dingyi222666.luaparser.semantic.comments.CastMode
import io.github.dingyi222666.luaparser.semantic.comments.CastTagSyntax
import io.github.dingyi222666.luaparser.semantic.types.model.AliasType
import io.github.dingyi222666.luaparser.semantic.types.model.AppliedType
import io.github.dingyi222666.luaparser.semantic.types.model.ArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.CallableType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.CustomType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaConstructorType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaOverloadType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaPrimitiveType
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
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeExpansion
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeResolutionContext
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
import io.github.dingyi222666.luaparser.semantic.types.syntax.NamedTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.NullableTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.ObjectTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.QuotedObjectFieldNameSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TupleTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntaxParser
import io.github.dingyi222666.luaparser.semantic.types.syntax.UnionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.VarargTypeSyntax

class ExpressionTypeEvaluator internal constructor(
    private val binder: BinderPassResult,
    private val workspaceContext: SemanticWorkspaceContext
) {

    constructor(binder: BinderPassResult) : this(binder, SemanticWorkspaceContext())

    data class ReturnSite(
        val statement: ReturnStatement?,
        val values: ValueSequence
    )

    data class Context(
        val lexicalScopeId: ScopeId,
        val localOverrides: Map<String, Type> = emptyMap(),
        val excludedDeclarations: Set<DeclarationId> = emptySet(),
        val varargType: Type = VarargType(UnknownType),
        val selfDeclarationId: DeclarationId? = null,
        val selfDeclarationName: String = "self"
    ) {
        // Contexts are the keys of contextualExpressionTypeCache / declarationValueTypeCache,
        // so hashCode runs on EVERY evaluate()/typeOfDeclaration() cache lookup. The default
        // data-class hashCode re-walks localOverrides/varargType structurally each time, and
        // those values can be large Java class graphs (android.jar surfaces). Contexts are
        // immutable after construction, so compute the hash once per instance and reuse it.
        private val cachedHashCode: Int by lazy(LazyThreadSafetyMode.PUBLICATION) {
            var result = lexicalScopeId.hashCode()
            result = 31 * result + localOverrides.hashCode()
            result = 31 * result + excludedDeclarations.hashCode()
            result = 31 * result + varargType.hashCode()
            result = 31 * result + (selfDeclarationId?.hashCode() ?: 0)
            result = 31 * result + selfDeclarationName.hashCode()
            result
        }

        override fun hashCode(): Int = cachedHashCode

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Context) return false
            return lexicalScopeId == other.lexicalScopeId &&
                localOverrides == other.localOverrides &&
                excludedDeclarations == other.excludedDeclarations &&
                varargType == other.varargType &&
                selfDeclarationId == other.selfDeclarationId &&
                selfDeclarationName == other.selfDeclarationName
        }
    }

    private val expressionTypeCache = mutableMapOf<ExpressionNode, Type>()
    private val contextualExpressionTypeCache = mutableMapOf<ExpressionNode, MutableMap<Context, Type>>()
    private val declarationValueTypeCache = mutableMapOf<DeclarationId, MutableMap<Context, Type>>()
    // Single-pass LuaJava helper classification cache (value is LuaJavaHelperKind or NO_LUAJAVA_HELPER).
    private val luaJavaHelperKindCache = mutableMapOf<ExpressionNode, MutableMap<Context, Any>>()
    // Per-evaluator memos over immutable workspaceContext callbacks / require lookups.
    private val importedSymbolCache = hashMapOf<String, Any>()
    private val builtinRequireCache = hashMapOf<String, Any>()
    // Active declaration call-stack depth map (DeclarationId -> 0-indexed depth).
    // A computation at stack depth `entryDepth` is only provisional if it observed a cycle
    // break on a declaration strictly above it (`observedMinCycleDepth < entryDepth`).
    // Internal cycles (`observedMinCycleDepth >= entryDepth`) are self-contained and
    // deterministic, so their results are final and safe to cache permanently.
    private val activeDeclarationDepth = hashMapOf<DeclarationId, Int>()
    private var activeDepth = 0
    private var currentMinCycleDepth = Int.MAX_VALUE
    private data class ProvisionalDeclarationResult(val type: Type, val minCycleDepth: Int)
    // Per-depth provisional declaration cache: valid only while the exact ancestor stack
    // activeStack[0 until depth] remains unchanged; cleared when the parent frame pops.
    private val provisionalDeclCacheByDepth = mutableListOf<MutableMap<DeclarationId, MutableMap<Context, ProvisionalDeclarationResult>>?>()
    private val rootScopeId: ScopeId = binder.scopeGraph.rootScope.id
    private val rootScopeContext: Context = Context(rootScopeId)
    private val memberResolver = MemberResolver(binder) { workspaceContext.analysisCheckpoint() }
    private val callChecker = CallChecker(binder)

    private val luaJavaSupport = LuaJavaTypeSupport(
        binder = binder,
        workspaceContext = workspaceContext,
        memberResolver = memberResolver,
        callChecker = callChecker,
        evaluate = ::evaluate,
        evaluateReferenceBaseType = ::evaluateReferenceBaseType,
        buildCallArgumentSequences = ::buildCallArgumentSequences,
        callArgumentSequences = ::callArgumentSequences,
        classifyLuaJavaHelper = ::luaJavaHelperKind,
        isImportCallBase = ::isImportCallBase,
        isLuaJavaHelperOwner = ::isLuaJavaHelperOwner,
        findVisibleValueDeclaration = ::findVisibleValueDeclaration,
        localDeclarationInitializer = ::localDeclarationInitializer,
        staticTableKeyName = ::staticTableKeyName
    )

    private val luaLayoutSupport = LuaLayoutTypeSupport(
        binder = binder,
        workspaceContext = workspaceContext,
        evaluateExpression = ::evaluate,
        findVisibleValueDeclaration = ::findVisibleValueDeclaration,
        localDeclarationInitializer = ::localDeclarationInitializer,
        functionNodeForDeclaration = ::functionNodeForDeclaration,
        resolveLuaJavaImportTarget = luaJavaSupport::resolveLuaJavaImportTarget,
        androidLuaHydratedSurface = luaJavaSupport::androidLuaHydratedSurface,
        staticTableKeyName = ::staticTableKeyName
    )

    // Pre-partitioned root-name -> direct vs nested member assignments, built once per evaluator.
    private var memberAssignmentsByRoot: Map<String, MemberAssignmentBucket>? = null
    // Pre-indexed target-name -> `setmetatable(target, mt)` calls in the chunk, built lazily once.
    private var setmetatableCallsByTarget: Map<String, List<CallExpression>>? = null
    // Cycle guards for metatable merging and OOP constructor call-site specialization.
    private val activeMetatableCalls = hashSetOf<CallExpression>()
    private val activeSpecializedFunctions = hashSetOf<FunctionDeclaration>()
    private val functionBodyFlagsCache = hashMapOf<FunctionDeclaration, Int>()
    private val selfIndexedDeclarationCache = hashMapOf<DeclarationId, Boolean>()
    // Control-flow narrowing & @cast caches (lazy, O(1) fast-path when no flow effects exist).
    private val activeNarrowingNodes = hashSetOf<Identifier>()
    private val castDirectivesByComment: Map<CommentStatement, List<CastTagSyntax>> by lazy {
        buildCastDirectivesByComment()
    }
    private val blockFlowIndexCache = hashMapOf<BlockNode, BlockFlowIndex>()

    /** Root Context anchored at [node]'s position — shared entry-point prologue. */
    private fun rootContextAt(node: BaseASTNode): Context = Context(
        lexicalScopeId = binder.positionQueries.getScopeAt(node.range.start)?.id ?: binder.scopeGraph.rootScope.id
    )

    fun evaluate(node: ExpressionNode): Type {
        expressionTypeCache[node]?.let { return it }
        val entryDepth = activeDepth
        val savedMin = currentMinCycleDepth
        currentMinCycleDepth = Int.MAX_VALUE
        return try {
            val type = evaluate(node, rootContextAt(node))
            if (currentMinCycleDepth >= entryDepth) {
                expressionTypeCache[node] = type
            }
            type
        } finally {
            if (currentMinCycleDepth < savedMin) {
                // Keep observed minCycleDepth for caller
            } else {
                currentMinCycleDepth = savedMin
            }
        }
    }

    /** Root-scoped [Context] for whole-declaration queries (derivation / value typing). */
    private fun rootDeclarationContext(declaration: BinderDeclaration): Context =
        Context(binder.scopeGraph.getDeclarationScope(declaration.id)?.id ?: binder.scopeGraph.rootScope.id)

    internal fun inferDeclarationType(declaration: BinderDeclaration): Type {
        val ctx = rootDeclarationContext(declaration)
        val base = deriveDeclarationValueType(declaration, ctx, preferDeclaredReturn = false)
        if (declaration.id in activeDeclarationDepth) return base
        val myDepth = activeDepth
        activeDeclarationDepth[declaration.id] = myDepth
        activeDepth = myDepth + 1
        return try {
            attachSetmetatableIndexMembers(declaration, base, ctx)
        } finally {
            activeDeclarationDepth.remove(declaration.id)
            activeDepth = myDepth
        }
    }

    internal fun callableDeclarationAt(node: ExpressionNode): BinderDeclaration? =
        callableDeclaration(node, rootContextAt(node))

    internal fun callArgumentValues(node: CallExpression, lexicalScopeId: ScopeId): List<ValueSequence> =
        buildCallArgumentSequences(node, Context(lexicalScopeId))

    internal fun declarationValueType(declaration: BinderDeclaration): Type =
        typeOfDeclaration(declaration, rootDeclarationContext(declaration))

    internal fun hydrateWorkspaceProviderType(type: Type): Type =
        luaJavaSupport.hydrateWorkspaceProviderType(type)

    internal fun resolveWorkspaceImportTarget(target: String) =
        luaJavaSupport.resolveWorkspaceImportTarget(target)

    internal fun isLuaJavaHelperCall(node: CallExpression, name: String): Boolean {
        val expected = LuaJavaHelperKind.fromName(name) ?: return false
        return luaJavaHelperKind(effectiveLuaCallBase(node), rootContextAt(node)) == expected
    }

    internal fun isImportCall(node: CallExpression): Boolean =
        isImportCallBase(effectiveLuaCallBase(node), rootContextAt(node), mutableSetOf())

    /**
     * TASK-525: Public-facing helper for checker diagnostics. True when [node] is a LuaJava
     * `newArray` call whose dimensions are missing/zero/negative/nil/non-numeric/mixed-invalid.
     */
    internal fun isInvalidNewArrayDimensionCall(node: CallExpression): Boolean {
        val context = rootContextAt(node)
        if (luaJavaHelperKind(effectiveLuaCallBase(node), context) != LuaJavaHelperKind.NEW_ARRAY) {
            return false
        }
        return !luaJavaSupport.hasValidNewArrayDimensions(node, context)
    }

    /**
     * TASK-593: Public-facing helper for checker diagnostics. True when [node] is a LuaJava
     * `loadLib` / loadLib-alias call whose arguments are missing, non-string, empty-string,
     * dynamic, or otherwise not the documented `(className: string, methodName: string)` surface.
     *
     * Colon calls (`luajava:loadLib`) and shadowed locals are not loadLib helpers and return false.
     */
    internal fun isInvalidLoadLibArgumentCall(node: CallExpression): Boolean {
        val context = rootContextAt(node)
        if (luaJavaHelperKind(effectiveLuaCallBase(node), context) != LuaJavaHelperKind.LOAD_LIB) {
            return false
        }
        return !luaJavaSupport.hasValidLoadLibArguments(node)
    }

    fun loadlayoutInjectedGlobalNames(): Set<String> = luaLayoutSupport.loadlayoutInjectedGlobalNames()

    fun isLoadlayoutInjectedGlobal(name: String): Boolean = luaLayoutSupport.isLoadlayoutInjectedGlobal(name)

    fun loadlayoutInjectedGlobals(context: Context): Map<String, Type> =
        luaLayoutSupport.loadlayoutInjectedGlobals(context)

    fun layoutPropertyClassAt(root: TableConstructorExpression, target: TableConstructorExpression): LuaLayoutClassMatch? =
        luaLayoutSupport.layoutPropertyClassAt(root, target)

    fun layoutPropertySuggestions(match: LuaLayoutClassMatch): List<LuaLayoutPropertySuggestion> =
        luaLayoutSupport.layoutPropertySuggestions(match)

    /** Workspace module names usable as require / import string arguments. */
    fun workspaceModuleCompletionNames(): List<String> =
        workspaceContext.workspaceResolver?.completionModuleNames().orEmpty()

    private fun isImportCallBase(base: ExpressionNode, context: Context, visited: MutableSet<DeclarationId>): Boolean {
        val identifier = base as? Identifier ?: return false
        val declaration = findVisibleValueDeclaration(identifier.name, identifier.range.start, context)
        if (identifier.name == "import" &&
            (declaration == null || declaration.origin == DeclarationOrigin.BUILTIN)
        ) return true
        declaration ?: return false
        if (!visited.add(declaration.id)) return false
        val initializer = localDeclarationInitializer(declaration) ?: return false
        val initializerContext = localInitializerContext(declaration, initializer, context)
        return when (initializer) {
            is CallExpression -> isBuiltinRequireImportCall(initializer, initializerContext)
            is Identifier -> isImportCallBase(initializer, initializerContext, visited)
            else -> false
        }
    }

    fun evaluate(node: ExpressionNode, context: Context): Type {
        workspaceContext.analysisCheckpoint()
        contextualExpressionTypeCache[node]?.get(context)?.let { return it }
        val entryDepth = activeDepth
        val savedMin = currentMinCycleDepth
        currentMinCycleDepth = Int.MAX_VALUE
        workspaceContext.onExpressionEvaluation?.invoke(node)
        return try {
            val type = when (node) {
                is ConstantNode -> evaluateConstant(node, context)
                is Identifier -> evaluateIdentifier(node, context)
                is VarargLiteral -> context.varargType
                is UnaryExpression -> evaluateUnary(node)
                is BinaryExpression -> evaluateBinary(node, context)
                is ArrayConstructorExpression -> evaluateArrayConstructor(node, context)
                is TableConstructorExpression -> evaluateTableConstructor(node, context)
                is MemberExpression -> evaluateMemberExpression(node, context)
                is IndexExpression -> evaluateIndexExpression(node, context)
                // StringCallExpression / TableCallExpression are CallExpression subtypes.
                is CallExpression -> evaluateCallExpression(node, context)
                is FunctionDeclaration -> evaluateFunctionDeclaration(node, context, preferDeclaredReturn = true)
                is LambdaDeclaration -> evaluateLambdaDeclaration(node, context)
                else -> UnknownType
            }
            if (currentMinCycleDepth >= entryDepth) {
                contextualExpressionTypeCache.getOrPut(node) { mutableMapOf() }[context] = type
            }
            type
        } finally {
            if (savedMin < currentMinCycleDepth) {
                currentMinCycleDepth = savedMin
            }
        }
    }

    private fun evaluateConstant(node: ConstantNode, context: Context): Type {
        if (node.constantType == ConstantNode.TYPE.STRING) {
            luaJavaSupport.resolveLuaJavaStringArgumentType(node, context)?.let { return it }
        }
        return evaluateLiteralConstant(node)
    }

    private fun evaluateLiteralConstant(node: ConstantNode): Type {
        return when (node.constantType) {
            ConstantNode.TYPE.NIL -> PrimitiveType.NIL
            ConstantNode.TYPE.BOOLEAN -> LiteralType(node.rawValue.toString() == "true", PrimitiveType.BOOLEAN)
            ConstantNode.TYPE.STRING -> LiteralType(node.stringOf(), PrimitiveType.STRING)
            ConstantNode.TYPE.INTERGER -> LiteralType(node.rawValue.toString().toIntOrNull() ?: node.rawValue, PrimitiveType.NUMBER)
            ConstantNode.TYPE.FLOAT -> LiteralType(node.rawValue.toString().toDoubleOrNull() ?: node.rawValue, PrimitiveType.NUMBER)
            ConstantNode.TYPE.UNKNOWN -> UnknownType
        }
    }

    private fun evaluateIdentifier(node: Identifier, context: Context): Type {
        val declaration = findVisibleValueDeclaration(node.name, node.range.start, context)
        val baseType = evaluateUnnarrowedIdentifier(node, declaration, context)
        return applyFlowNarrowing(node, declaration, baseType, context)
    }

    private fun evaluateUnnarrowedIdentifier(
        node: Identifier,
        declaration: BinderDeclaration?,
        context: Context
    ): Type {
        if (declaration == null || declaration.kind == DeclarationKind.PARAMETER) {
            context.localOverrides[node.name]?.let { return it }
        }
        // A source declaration shadows imports. Resolve it before consulting
        // workspace globals, which can evaluate other documents on demand.
        val imported = if (declaration?.origin != DeclarationOrigin.AST)
            resolveWorkspaceImportedSymbol(node.name)
        else null
        if (declaration != null) {
            luaJavaLocalInitializerType(declaration, context)?.let { return it }
            val declarationType = typeOfDeclaration(declaration, context)
            return if (imported?.extendsExistingGlobal == true) {
                mergeWorkspaceGlobalExtension(declarationType, imported.valueType)
            } else {
                declarationType
            }
        }
        imported?.let { return it.valueType }
        // AndroLua loadlayout registers `id="..."` views into _G when no ids table is
        // passed (`loadlayout("layout/main")`); type those reads from the layout row class.
        luaLayoutSupport.loadlayoutInjectedGlobals(context)[node.name]?.let { return it }
        if (node.name == "self") {
            implicitSelfType(node)?.let { return it }
        }
        return UnknownType
    }

    /**
     * The implicit `self` inside a colon-method body is not bound as a parameter, so plain
     * identifier resolution falls through to UnknownType. Consult the method's binder
     * declaration for its synthesized `---@param self T` type first, then fall back to the
     * colon-method's owning receiver expression (e.g. `Foo` in `function Foo:bar()`).
     */
    private fun implicitSelfType(node: Identifier): Type? {
        val functionNode = findAncestorFunction(node) ?: return null
        val anchor = when (val identifier = functionNode.identifier) {
            is MemberExpression -> identifier.identifier
            is Identifier -> identifier
            else -> null
        } ?: return null
        binder.declarationIndex.getDeclarations(anchor)
            .mapNotNull { declaration -> declaration.documentation?.resolvedParameterTypes?.get("self") }
            .firstOrNull()
            ?.let { return it }
        val member = functionNode.identifier as? MemberExpression ?: return null
        if (member.indexer != ":") return null
        return evaluateReferenceBaseType(member.base, rootContextAt(member.base))
    }

    private fun evaluateUnary(node: UnaryExpression): Type {
        return when (node.operator) {
            ExpressionOperator.MINUS,
            ExpressionOperator.BIT_TILDE,
            ExpressionOperator.GETLEN -> PrimitiveType.NUMBER

            ExpressionOperator.NOT -> PrimitiveType.BOOLEAN
            else -> UnknownType
        }
    }

    private fun evaluateBinary(node: BinaryExpression, context: Context): Type {
        val leftType = node.left?.let { evaluate(it, context) } ?: UnknownType
        val rightType = node.right?.let { evaluate(it, context) } ?: UnknownType

        return when (node.operator) {
            ExpressionOperator.ADD,
            ExpressionOperator.MINUS,
            ExpressionOperator.MULT,
            ExpressionOperator.DIV,
            ExpressionOperator.MOD,
            ExpressionOperator.DOUBLE_DIV,
            ExpressionOperator.BIT_EXP,
            ExpressionOperator.BIT_AND,
            ExpressionOperator.BIT_OR,
            ExpressionOperator.BIT_LT,
            ExpressionOperator.BIT_GT -> PrimitiveType.NUMBER

            ExpressionOperator.CONCAT -> PrimitiveType.STRING

            ExpressionOperator.LT,
            ExpressionOperator.GT,
            ExpressionOperator.LE,
            ExpressionOperator.GE,
            ExpressionOperator.EQ,
            ExpressionOperator.NE -> PrimitiveType.BOOLEAN

            ExpressionOperator.AND -> evaluateLogicalAnd(singleValueOf(leftType), singleValueOf(rightType))
            ExpressionOperator.OR -> evaluateLogicalOr(singleValueOf(leftType), singleValueOf(rightType))

            else -> UnknownType
        }
    }

    /**
     * Lua `A and B`: short-circuits ONLY to the falsy subset of `A` (`false` / `nil`),
     * never to `true` or other truthy values; otherwise evaluates to `B`.
     */
    private fun evaluateLogicalAnd(leftType: Type, rightType: Type): Type {
        if (isDefinitelyFalsy(leftType)) {
            return leftType
        }
        val falsyLeft = falsySubsetOf(leftType)
        return if (falsyLeft.isEmpty()) {
            rightType
        } else {
            unionTypeOf(falsyLeft + rightType)
        }
    }

    /**
     * Lua `A or B`: evaluates to `A` ONLY when `A` is truthy (never `false` or `nil`),
     * otherwise evaluates to `B`. Combined with [evaluateLogicalAnd], ternary expressions
     * `cond and truthyA or B` infer `truthyA | B` without leaking `boolean` or `nil`.
     */
    private fun evaluateLogicalOr(leftType: Type, rightType: Type): Type {
        val truthyLeft = truthySubsetOf(leftType)
        return if (truthyLeft.isEmpty()) {
            rightType
        } else {
            unionTypeOf(truthyLeft + rightType)
        }
    }

    private fun isDefinitelyFalsy(type: Type): Boolean = when (val unwrapped = type.unwrapAliases()) {
        PrimitiveType.NIL -> true
        is LiteralType -> unwrapped.baseType == PrimitiveType.BOOLEAN && unwrapped.value == false
        is UnionType -> unwrapped.types.isNotEmpty() && unwrapped.types.all(::isDefinitelyFalsy)
        else -> false
    }

    private fun falsySubsetOf(type: Type): List<Type> = when (val unwrapped = type.unwrapAliases()) {
        PrimitiveType.NIL -> listOf(PrimitiveType.NIL)
        PrimitiveType.BOOLEAN -> listOf(FALSE_LITERAL)
        is JavaPrimitiveType -> if (unwrapped.kind == JavaPrimitiveType.Kind.BOOLEAN) listOf(FALSE_LITERAL) else emptyList()
        is LiteralType -> if (unwrapped.baseType == PrimitiveType.BOOLEAN && unwrapped.value == false) {
            listOf(unwrapped)
        } else {
            emptyList()
        }
        is UnionType -> unwrapped.types.flatMap(::falsySubsetOf)
        UnknownType, PrimitiveType.UNKNOWN, PrimitiveType.ANY, is TypeParameterType ->
            listOf(FALSE_LITERAL, PrimitiveType.NIL)
        else -> emptyList()
    }

    private fun truthySubsetOf(type: Type): List<Type> = when (val unwrapped = type.unwrapAliases()) {
        PrimitiveType.NIL -> emptyList()
        PrimitiveType.BOOLEAN -> listOf(TRUE_LITERAL)
        is JavaPrimitiveType -> if (unwrapped.kind == JavaPrimitiveType.Kind.BOOLEAN) listOf(TRUE_LITERAL) else listOf(unwrapped)
        is LiteralType -> if (unwrapped.baseType == PrimitiveType.BOOLEAN && unwrapped.value == false) {
            emptyList()
        } else {
            listOf(unwrapped)
        }
        is UnionType -> unwrapped.types.flatMap(::truthySubsetOf)
        else -> listOf(unwrapped)
    }

    private fun evaluateArrayConstructor(node: ArrayConstructorExpression, context: Context): Type {
        val elementTypes = node.values.map { evaluate(it, context) }
        return ArrayType(
            elementType = if (elementTypes.isEmpty()) UnknownType else unionTypeOf(elementTypes)
        )
    }

    private fun singleValueOf(type: Type): Type = when (val unwrapped = type.unwrapAliases()) {
        is MultiReturnType, is VarargType, PrimitiveType.VOID ->
            ValueSequence.of(unwrapped).collapseToSingle().typeAt(0)
        else -> type
    }

    private fun evaluateTableConstructor(node: TableConstructorExpression, context: Context): Type {
        val fields = linkedMapOf<String, Type>()
        val methods = linkedMapOf<String, Type>()

        node.fields.forEach { field ->
            val keyName = staticTableKeyName(field)
            if (keyName != null) {
                // Keyed table fields always adjust multi-return expressions to a single value in Lua.
                val valueType = singleValueOf(evaluate(field.value, context))
                fields[keyName] = valueType
                if (callChecker.resolveCallable(valueType, context.lexicalScopeId).isSuccess) {
                    methods[keyName] = valueType
                }
            }
        }

        return TableType(fields = fields, methods = methods)
    }

    /** Hydrated member/index resolution result; unknown when nothing resolved. */
    private fun MemberResolution.hydratedType(): Type =
        type?.let(luaJavaSupport::hydrateWorkspaceProviderType) ?: UnknownType

    private fun evaluateMemberExpression(node: MemberExpression, context: Context): Type {
        val baseType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(node.base, context))
        return memberResolver
            .resolveMember(baseType, node.identifier.name, node.indexer == ":", context.lexicalScopeId)
            .hydratedType()
    }

    private fun evaluateIndexExpression(node: IndexExpression, context: Context): Type {
        // `loadlayout(src, _pageids[i])` registers ids onto the BASE table's elements, so
        // every `_pageids[k]` read surfaces the ids table (recy/progress/...) — checked
        // before plain index resolution, which on an empty `{}` table yields nothing.
        (node.base as? Identifier)?.let { base ->
            luaLayoutSupport.loadlayoutSinkIdFields(LoadlayoutIdsSink.Elements(base.name), context)
                .takeIf { it.isNotEmpty() }
                ?.let { return luaLayoutSupport.loadlayoutIdsTableSurface(it) }
        }
        val baseType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(node.base, context))
        val indexType = evaluate(node.index, context)
        return memberResolver
            .resolveIndex(baseType, node.index, indexType, context.lexicalScopeId)
            .hydratedType()
    }

    private fun evaluateCallExpression(node: CallExpression, context: Context): Type {
        // `f{table}` sugar: the parser emits a bare CallExpression whose base is the
        // TableCallExpression carrying the real member and its table argument. Delegate to
        // the inner call so fluent chains through a table argument keep their return type.
        if (node.arguments.isEmpty() && !node.bad) {
            (node.base as? TableCallExpression)?.let { return evaluateCallExpression(it, context) }
        }
        val effectiveBase = effectiveLuaCallBase(node)
        resolveBuiltinRequire(node, effectiveBase, context)?.let { return it }
        luaJavaSupport.resolveDynamicImportCall(node, effectiveBase, context)?.let { return it }
        luaJavaSupport.resolveLuaJavaHelperColonCall(effectiveBase, context)?.let { return it }
        // Single-pass LuaJava helper classification replaces 6-7 repeated scope/alias walks per call site.
        when (val helperKind = luaJavaHelperKind(effectiveBase, context)) {
            LuaJavaHelperKind.BIND_CLASS -> luaJavaSupport.resolveBindClassCall(node, context)?.let { return it }
            LuaJavaHelperKind.NEW -> return luaJavaSupport.resolveLuaJavaNewCall(node, context)
            LuaJavaHelperKind.NEW_INSTANCE -> return luaJavaSupport.resolveLuaJavaDegradingHelperCall(node, context, helperKind)
            LuaJavaHelperKind.CREATE_PROXY -> luaJavaSupport.resolveCreateProxyCall(node)?.let { return it }
            LuaJavaHelperKind.OVERRIDE -> return luaJavaSupport.resolveLuaJavaOverrideCall(node, context)
            LuaJavaHelperKind.LOAD_LIB -> return luaJavaSupport.resolveLuaJavaDegradingHelperCall(node, context, helperKind)
            LuaJavaHelperKind.NEW_ARRAY -> return luaJavaSupport.resolveLuaJavaNewArrayCall(node, context)
            LuaJavaHelperKind.CREATE_ARRAY -> return luaJavaSupport.resolveLuaJavaCreateArrayCall(node)
            LuaJavaHelperKind.GET_CONTEXT -> return luaJavaSupport.resolveGetContextCall()
            null -> Unit
        }
        luaJavaSupport.resolveLuaJavaAsTableCall(node, context)?.let { return it }
        resolveBuiltinAssertCall(node, effectiveBase, context)?.let { return it }
        resolveBuiltinSetmetatableCall(node, effectiveBase, context)?.let { return it }
        resolveBuiltinSelectCall(node, effectiveBase, context)?.let { return it }
        resolveBuiltinPcallCall(node, effectiveBase, context)?.let { return it }
        resolveBuiltinTableStdlibCall(node, effectiveBase, context)?.let { return it }
        resolveBuiltinRawgetCall(node, effectiveBase, context)?.let { return it }
        luaJavaSupport.resolveJvmConstructorCall(node, context)?.let { return it }
        luaJavaSupport.resolveGetSystemServiceCall(node, context)?.let { return it }
        val declaration = callableDeclaration(node.base, context)
        val callableType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(node.base, context))
        val callableResolution = callChecker.resolveCallable(callableType, context.lexicalScopeId, declaration)
        if (!callableResolution.isSuccess) {
            return UnknownType
        }
        val isJavaCall = isJavaCallTarget(effectiveBase, callableType, context)
        val argumentSequences = buildCallArgumentSequences(node, context)
        val resolution = callChecker.checkCallValues(
            callableType,
            argumentSequences,
            context.lexicalScopeId,
            declaration,
            preResolved = callableResolution,
            isJavaCall = isJavaCall
        )
        val rawReturnType = resolution.returnType
            ?: if (isJavaCall && resolution.failureReason == CallFailureReason.NO_MATCHING_SIGNATURE) {
                callChecker.commonArityCompatibleReturnType(callableResolution, argumentSequences)
            } else {
                null
            }
        if (!isJavaCall) {
            specializeLuaOopCallReturn(node, effectiveBase, declaration, rawReturnType, context)?.let { return it }
        }
        return rawReturnType?.let(luaJavaSupport::hydrateWorkspaceProviderType)
            ?.let { luaClassSelfReturnType(node, context, resolution.selectedSignature, it) }
            ?.let { luaJavaSupport.aluaJavaFluentReturnType(node, context, it) }
            ?: UnknownType
    }

    private fun isJavaCallTarget(
        effectiveBase: ExpressionNode,
        callableType: Type,
        context: Context
    ): Boolean {
        if (callableType is JavaOverloadType ||
            callableType is JavaConstructorType ||
            (callableType is ModuleType && callableType.isJavaBackedModule())
        ) {
            return true
        }
        val member = effectiveBase as? MemberExpression ?: return false
        val receiverType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(member.base, context))
        return when (receiverType) {
            is JavaInstanceType, is JavaClassType, is JavaArrayType -> true
            is ModuleType -> receiverType.isJavaBackedModule()
            is ClassType -> receiverType.isJavaProviderClassReference()
            else -> false
        }
    }

    /** Preserve the concrete receiver surface for Lua methods declared to return their own class. */
    private fun luaClassSelfReturnType(
        node: CallExpression,
        context: Context,
        signature: FunctionType?,
        returnType: Type
    ): Type {
        val member = effectiveLuaCallBase(node) as? MemberExpression ?: return returnType
        if (member.indexer != ":") return returnType
        val selfType = signature?.parameters?.firstOrNull { it.name == "self" }?.type ?: return returnType
        val selfClassName = luaClassName(selfType) ?: return returnType
        if (luaClassName(returnType) != selfClassName) return returnType
        return luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(member.base, context))
    }

    private fun luaClassName(type: Type): String? = when (type) {
        is ClassType -> type.name
        is AppliedType -> type.baseName
        is ModuleType -> type.moduleName.substringAfterLast('/').removeSuffix(".lua").substringAfterLast('.')
        else -> null
    }

    /**
     * Positional argument materialization shared by the call checker and the newInstance
     * constructor ranking: every argument becomes a [ValueSequence]; only the LAST argument
     * keeps its multi-value tail, earlier ones collapse to single values.
     */
    private fun callArgumentSequences(
        arguments: List<ExpressionNode>,
        context: Context
    ): List<ValueSequence> = arguments.mapIndexed { index, argument ->
        val sequence = ValueSequence.of(callArgumentType(argument, context))
        if (index == arguments.lastIndex) sequence else sequence.collapseToSingle()
    }

    //region Single-pass LuaJava helper classification (cached per base + context)

    private fun luaJavaHelperKind(base: ExpressionNode, context: Context): LuaJavaHelperKind? {
        return when (base) {
            is MemberExpression -> memberLuaJavaHelperKind(base, context)
            is Identifier -> {
                luaJavaHelperKindCache[base]?.get(context)?.let { cached ->
                    return if (cached === NO_LUAJAVA_HELPER) null else cached as LuaJavaHelperKind
                }
                val kind = resolveIdentifierLuaJavaHelperKind(base, context)
                luaJavaHelperKindCache.getOrPut(base) { mutableMapOf() }[context] = kind ?: NO_LUAJAVA_HELPER
                kind
            }
            else -> null
        }
    }

    private fun memberLuaJavaHelperKind(member: MemberExpression, context: Context): LuaJavaHelperKind? {
        if (member.indexer != ".") return null
        val kind = LuaJavaHelperKind.fromName(member.identifier.name) ?: return null
        val owner = member.base as? Identifier ?: return null
        return if (isLuaJavaHelperOwner(owner, context)) kind else null
    }

    private fun resolveIdentifierLuaJavaHelperKind(base: Identifier, context: Context): LuaJavaHelperKind? {
        val declaration = callableDeclaration(base, context)
            ?: findVisibleValueDeclarationIgnoringScope(base.name, base.range.start, context.excludedDeclarations)
        if (!context.localOverrides.containsKey(base.name) && isUnshadowedBuiltinHelperDeclaration(declaration)) {
            LuaJavaHelperKind.fromName(base.name)?.takeIf { it.allowBareBuiltin }?.let { return it }
        }
        declaration ?: return null
        declarationResolvesToLuaJavaHelperKind(declaration, context, linkedSetOf())?.let { return it }
        return declarationResolvesToLuaJavaHelperKindByDeclarationChain(
            declaration,
            context.excludedDeclarations,
            linkedSetOf()
        )
    }

    private fun declarationResolvesToLuaJavaHelperKind(
        declaration: BinderDeclaration?,
        context: Context,
        visited: MutableSet<DeclarationId>
    ): LuaJavaHelperKind? {
        declaration ?: return null
        if (declaration.kind != DeclarationKind.LOCAL || !visited.add(declaration.id)) {
            return null
        }
        val initializer = localDeclarationInitializer(declaration) ?: return null
        val initializerContext = localInitializerContext(declaration, initializer, context)
        return when (initializer) {
            is MemberExpression -> memberLuaJavaHelperKind(initializer, initializerContext)
            is Identifier -> {
                val next = findVisibleValueDeclaration(initializer.name, initializer.range.start, initializerContext)
                declarationResolvesToLuaJavaHelperKind(next, initializerContext, visited)
            }
            else -> null
        }
    }

    private fun declarationResolvesToLuaJavaHelperKindByDeclarationChain(
        declaration: BinderDeclaration,
        excludedDeclarations: Set<DeclarationId>,
        visited: MutableSet<DeclarationId>
    ): LuaJavaHelperKind? {
        if (declaration.kind != DeclarationKind.LOCAL ||
            declaration.id in excludedDeclarations ||
            !visited.add(declaration.id)
        ) {
            return null
        }
        // Exclude only the current alias hop's same-statement locals. Do not accumulate prior hops:
        // transitive chains like `bindClass -> bind -> again` must still see earlier alias decls.
        val hopExclusions = localStatementDeclarationIds(declaration)
        return when (val initializer = localDeclarationInitializer(declaration)) {
            is MemberExpression -> memberLuaJavaHelperKindByDeclarationChain(initializer, hopExclusions)
            is Identifier -> {
                val next = findVisibleValueDeclarationIgnoringScope(
                    name = initializer.name,
                    position = initializer.range.start,
                    excludedDeclarations = hopExclusions
                ) ?: return null
                declarationResolvesToLuaJavaHelperKindByDeclarationChain(next, hopExclusions, visited)
            }
            else -> null
        }
    }

    private fun memberLuaJavaHelperKindByDeclarationChain(
        member: MemberExpression,
        excludedDeclarations: Set<DeclarationId>
    ): LuaJavaHelperKind? {
        if (member.indexer != ".") return null
        val kind = LuaJavaHelperKind.fromName(member.identifier.name) ?: return null
        val owner = member.base as? Identifier ?: return null
        if (!isLuaJavaOwnerName(owner.name)) return null
        return if (isUnshadowedBuiltinHelperDeclaration(
                findVisibleValueDeclarationIgnoringScope(owner.name, owner.range.start, excludedDeclarations)
            )
        ) kind else null
    }

    private fun isLuaJavaHelperOwner(owner: Identifier?, context: Context): Boolean {
        if (owner == null || !isLuaJavaOwnerName(owner.name) || context.localOverrides.containsKey(owner.name)) {
            return false
        }
        // TASK-572: Unshadowed `luajava` remains the helper owner so real/realiased helpers
        // and transitive local alias chains keep working when the builtin is not position-visible.
        return isUnshadowedBuiltinHelperDeclaration(findVisibleValueDeclaration(owner.name, owner.range.start, context))
    }

    //endregion

    /** (local statement, initializer index) for a LOCAL declaration's anchor, or null. */
    private fun localDeclarationEntry(declaration: BinderDeclaration): Pair<LocalStatement, Int>? {
        val localStatement = declaration.anchorNode?.safeParent as? LocalStatement ?: return null
        val initializerIndex = localStatement.init.indexOf(declaration.anchorNode)
        return if (initializerIndex < 0) null else localStatement to initializerIndex
    }

    private fun localDeclarationInitializer(declaration: BinderDeclaration): ExpressionNode? =
        localDeclarationEntry(declaration)?.let { (statement, index) -> statement.variables.getOrNull(index) }

    private fun localInitializerContext(
        declaration: BinderDeclaration,
        initializer: ExpressionNode,
        fallback: Context
    ): Context {
        val scopeId = binder.positionQueries.getScopeAt(initializer.range.start)?.id ?: fallback.lexicalScopeId
        if (declaration.anchorNode?.safeParent !is LocalStatement) return fallback.copy(lexicalScopeId = scopeId)
        return fallback.copy(
            lexicalScopeId = scopeId,
            excludedDeclarations = fallback.excludedDeclarations.filterTo(linkedSetOf()) { id ->
                binder.declarationIndex.getDeclaration(id)?.let { isVisibleAt(it, initializer.range.start) } == true
            } + localStatementDeclarationIds(declaration)
        )
    }

    private fun resolveWorkspaceImportedSymbol(name: String): io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol? {
        workspaceContext.importedSymbols[name]?.let { return it }
        val resolver = workspaceContext.resolveImportedSymbol ?: return null
        val cached = importedSymbolCache[name]
        if (cached != null) {
            return if (cached === MISSING_WORKSPACE_LOOKUP) null
            else cached as io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol
        }
        val resolved = resolver(name)
        importedSymbolCache[name] = resolved ?: MISSING_WORKSPACE_LOOKUP
        return resolved
    }

    private fun resolveBuiltinRequire(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: Context
    ): Type? {
        val moduleName = builtinRequireModuleName(node, effectiveBase, context) ?: return null
        val currentPath = workspaceContext.currentPath ?: return null
        val resolver = workspaceContext.workspaceResolver ?: return null
        val cached = builtinRequireCache[moduleName]
        if (cached != null) {
            return if (cached === MISSING_WORKSPACE_LOOKUP) null else cached as Type
        }
        val resolved = resolver.resolveRequire(currentPath, moduleName, workspaceContext.moduleResolutionPath)
        val resultType = if (resolved == null) {
            null
        } else if (resolved.provider?.path?.value.orEmpty().endsWith(".aly")) {
            CustomType("LuaLayoutSpec")
        } else {
            resolved.moduleType
        }
        builtinRequireCache[moduleName] = resultType ?: MISSING_WORKSPACE_LOOKUP
        return resultType
    }

    private fun builtinRequireModuleName(
        node: CallExpression,
        effectiveBase: ExpressionNode = effectiveLuaCallBase(node),
        context: Context
    ): String? {
        val identifier = effectiveBase as? Identifier ?: return null
        if (identifier.name != "require") return null
        val declaration = findVisibleValueDeclaration(identifier.name, identifier.range.start, context) ?: return null
        if (declaration.origin != DeclarationOrigin.BUILTIN || declaration.name != "require") return null
        return stringLiteralOf(effectiveLuaCallArguments(node).singleOrNull() ?: return null)
    }

    private fun isBuiltinRequireImportCall(node: CallExpression, context: Context): Boolean =
        builtinRequireModuleName(node, effectiveLuaCallBase(node), context) == "import"

    internal fun inferImplementationFunctionType(node: FunctionDeclaration): CallableType? {
        val scopeId = node.body
            ?.let(binder.scopeGraph::getScope)
            ?.id
            ?: binder.positionQueries.getScopeAt(node.range.start)?.id
            ?: binder.scopeGraph.rootScope.id
        return evaluateFunctionDeclaration(
            node = node,
            context = Context(lexicalScopeId = scopeId),
            preferDeclaredReturn = false
        ) as? CallableType
    }

    private fun evaluateFunctionDeclaration(
        node: FunctionDeclaration,
        context: Context,
        preferDeclaredReturn: Boolean
    ): Type {
        val functionScope = node.body?.let(binder.scopeGraph::getScope)
        val ownedDeclaration = functionScope
            ?.ownerDeclarationId
            ?.let(binder.declarationIndex::getDeclaration)
        val declaredSignature = (ownedDeclaration?.declaredType as? CallableType)?.callSignatures?.firstOrNull()
        val declaredParameterOffset = if (ownedDeclaration?.let { isColonMethodDeclaration(binder, it) } == true) 1 else 0
        val documentedParameterTypes = ownedDeclaration?.documentation?.resolvedParameterTypes.orEmpty()
        val documentedReturnType = ownedDeclaration?.documentation?.resolvedReturnTypes
            ?.takeIf { it.isNotEmpty() }
            ?.let { if (it.size == 1) it.single() else MultiReturnType(it) }

        val functionScopeId = functionScope?.id ?: context.lexicalScopeId
        val parameterDeclarations = functionScope
            ?.declarationIds
            .orEmpty()
            .mapNotNull(binder.declarationIndex::getDeclaration)
            .filter { it.kind == DeclarationKind.PARAMETER }

        val parameters = node.params.mapIndexed { index, parameterNode ->
            val declaration = parameterDeclarations.getOrNull(index)
            val declaredParameterType = declaredSignature?.parameters?.getOrNull(index + declaredParameterOffset)?.type
            val parameterType = listOfNotNull(
                declaration?.declaredType, declaredParameterType,
                documentedParameterTypes[parameterNode.name], context.localOverrides[parameterNode.name]
            ).firstOrNull { it != UnknownType }
                ?: luaJavaSupport.contextualCallbackParameterType(node, index, context)
                ?: declaration?.let(luaLayoutSupport::layoutListenerParameterType)
                ?: UnknownType
            functionParameter(parameterNode.name, parameterType)
        }

        val varargType = parameters.lastOrNull { it.vararg }?.type ?: VarargType(UnknownType)
        val childContext = buildFunctionBodyContext(
            function = node,
            parameters = parameters,
            fallbackScopeId = functionScopeId,
            fallbackVarargType = varargType
        )
        val knownReturnType = if (preferDeclaredReturn) {
            declaredSignature?.returnType?.takeIf { it != UnknownType }
                ?: documentedReturnType?.takeIf { it != UnknownType }
        } else null
        val returnType = knownReturnType
            ?: node.body?.let { inferFunctionReturnType(it, childContext) }
            ?: PrimitiveType.VOID
        // Prefer declared/owned @generic type parameters so value types keep fun<T> labels
        // even when body inference only rebuilds parameters/return (TASK-670).
        val typeParameters = declaredSignature?.typeParameters.orEmpty().ifEmpty {
            ownedDeclaration?.let { binder.declarationIndex.getOwnedDeclarations(DeclarationOwner.Declaration(it.id)) }
                .orEmpty().filter { it.kind == DeclarationKind.TYPE_PARAMETER }
                .map { (it.declaredType as? TypeParameterType) ?: TypeParameterType(name = it.name) }
        }
        return FunctionType(
            parameters = parameters,
            returnType = returnType,
            typeParameters = typeParameters
        )
    }

    private fun evaluateLambdaDeclaration(node: LambdaDeclaration, context: Context): Type {
        val parameters = node.params.mapIndexed { index, parameter ->
            val paramType = context.localOverrides[parameter.name]?.takeIf { it != UnknownType }
                ?: luaJavaSupport.contextualCallbackParameterType(node, index, context)
                ?: UnknownType
            functionParameter(parameter.name, paramType)
        }
        val childContext = context.copy(
            localOverrides = context.localOverrides + parameters.associate { it.name to it.type },
            varargType = parameters.lastOrNull { it.vararg }?.type ?: context.varargType
        )
        return FunctionType(
            parameters = parameters,
            returnType = evaluate(node.expression, childContext)
        )
    }

    /** `...` names and VarargType-typed values stay vararg in both declaration forms. */
    private fun functionParameter(name: String, type: Type) =
        FunctionParameter(name = name, type = type, vararg = name == "..." || type is VarargType)

    private fun typeOfDeclaration(declaration: BinderDeclaration, context: Context): Type {
        if (declaration.id in context.excludedDeclarations) {
            return UnknownType
        }

        if (declaration.kind == DeclarationKind.PARAMETER) {
            val paramType = parameterTypeOfDeclaration(declaration, context)
            return attachSetmetatableIndexMembers(declaration, paramType, context)
        }

        activeDeclarationDepth[declaration.id]?.let { hitDepth ->
            if (hitDepth < currentMinCycleDepth) {
                currentMinCycleDepth = hitDepth
            }
            return UnknownType
        }
        val usesCallerScope = luaLayoutSupport.isPotentialLoadlayoutIdsLocal(declaration)
        val derivationScope = if (usesCallerScope) {
            context.lexicalScopeId
        } else {
            binder.scopeGraph.getDeclarationScope(declaration.id)?.id ?: rootScopeId
        }
        val derivationContext = when {
            context.lexicalScopeId == derivationScope -> context
            !usesCallerScope && derivationScope == rootScopeId -> rootScopeContext
            else -> context.copy(lexicalScopeId = derivationScope)
        }
        declarationValueTypeCache[declaration.id]?.get(derivationContext)?.let { return it }
        val myDepth = activeDepth
        if (myDepth > 0 && myDepth < provisionalDeclCacheByDepth.size) {
            provisionalDeclCacheByDepth[myDepth]?.get(declaration.id)?.get(derivationContext)?.let { cached ->
                if (cached.minCycleDepth < currentMinCycleDepth) {
                    currentMinCycleDepth = cached.minCycleDepth
                }
                return cached.type
            }
        }
        workspaceContext.analysisCheckpoint()
        val savedMinCycleDepth = currentMinCycleDepth
        currentMinCycleDepth = Int.MAX_VALUE
        activeDeclarationDepth[declaration.id] = myDepth
        activeDepth = myDepth + 1
        return try {
            val declared = declaration.declaredType.takeIf {
                declaration.kind !in DECLARED_TYPE_UNAVAILABLE_KINDS
            }
            val withAstMembers = attachVisibleAstMembersToType(
                declaration,
                declared ?: deriveDeclarationValueType(declaration, derivationContext),
                derivationContext
            )
            val type = attachSetmetatableIndexMembers(declaration, withAstMembers, derivationContext)
            val observed = currentMinCycleDepth
            if (observed >= myDepth) {
                declarationValueTypeCache.getOrPut(declaration.id) { mutableMapOf() }[derivationContext] = type
            } else if (myDepth > 0) {
                while (provisionalDeclCacheByDepth.size <= myDepth) {
                    provisionalDeclCacheByDepth.add(null)
                }
                val depthMap = provisionalDeclCacheByDepth[myDepth]
                    ?: mutableMapOf<DeclarationId, MutableMap<Context, ProvisionalDeclarationResult>>().also {
                        provisionalDeclCacheByDepth[myDepth] = it
                    }
                depthMap.getOrPut(declaration.id) { mutableMapOf() }[derivationContext] =
                    ProvisionalDeclarationResult(type, observed)
            }
            type
        } finally {
            val observed = currentMinCycleDepth
            activeDeclarationDepth.remove(declaration.id)
            activeDepth = myDepth
            val childDepth = myDepth + 1
            if (childDepth < provisionalDeclCacheByDepth.size) {
                provisionalDeclCacheByDepth[childDepth]?.clear()
            }
            // Bubble only strict-ancestor cycle breaks (observed < myDepth); an internal
            // cycle at myDepth itself is now resolved because myDepth has been popped.
            currentMinCycleDepth = if (observed < myDepth) {
                minOf(savedMinCycleDepth, observed)
            } else {
                savedMinCycleDepth
            }
        }
    }

    private fun deriveDeclarationValueType(
        declaration: BinderDeclaration,
        context: Context,
        preferDeclaredReturn: Boolean = true
    ): Type {
        return when (declaration.kind) {
            DeclarationKind.LOCAL -> deriveLocalDeclarationValueType(declaration, context)
            DeclarationKind.FUNCTION -> declaredOrInferredFunctionValueType(declaration, context, preferDeclaredReturn)
            DeclarationKind.PARAMETER -> parameterTypeOfDeclaration(declaration, context)
            DeclarationKind.GLOBAL -> deriveGlobalDeclarationValueType(declaration, context, preferDeclaredReturn)
            DeclarationKind.METHOD -> deriveMethodDeclarationValueType(declaration, context, preferDeclaredReturn)
            DeclarationKind.FIELD -> deriveFieldDeclarationValueType(declaration, context)
            DeclarationKind.MODULE -> declaration.declaredType ?: UnknownType
            else -> UnknownType
        }
    }

    private fun deriveLocalDeclarationValueType(declaration: BinderDeclaration, context: Context): Type {
        deriveForGenericLoopVariableType(declaration, context)?.let { return it }
        luaJavaLocalInitializerType(declaration, context)?.let { return it }
        luaLayoutSupport.loadlayoutIdsTableType(declaration, context)?.let { return it }
        val (localStatement, initializerIndex) = localDeclarationEntry(declaration) ?: return UnknownType
        val initializer = localStatement.variables.getOrNull(initializerIndex)
            ?: localStatement.variables.lastOrNull() ?: return PrimitiveType.NIL
        val initializerContext = localInitializerContext(declaration, initializer, context)
        return resolveAssignedValueType(localStatement.variables, initializerIndex, initializerContext)
    }

    private fun functionNodeForDeclaration(declaration: BinderDeclaration): FunctionDeclaration? {
        return resolveOwningFunctionDeclaration(binder, declaration)
            ?: declaration.anchorNode?.safeParent as? FunctionDeclaration
    }

    private fun declaredOrInferredFunctionValueType(
        declaration: BinderDeclaration,
        context: Context,
        preferDeclaredReturn: Boolean = true
    ): Type {
        val functionNode = functionNodeForDeclaration(declaration)
            ?: return declaration.declaredType ?: UnknownType
        val inferred = inferImplementationFunctionType(functionNode)
        val declared = declaration.declaredType as? CallableType
            ?: return inferred
                ?: evaluateFunctionDeclaration(functionNode, context, preferDeclaredReturn = preferDeclaredReturn)
        val inferredCallable = inferred as? CallableType ?: return declared
        return mergeDeclaredAndInferredCallableType(declaration, declared, inferredCallable, preferDeclaredReturn = preferDeclaredReturn)
    }

    private fun deriveGlobalDeclarationValueType(
        declaration: BinderDeclaration,
        context: Context,
        preferDeclaredReturn: Boolean = true
    ): Type {
        val declaredType = declaration.declaredType
        if (declaredType != null && declaredType !is CallableType) {
            return declaredType
        }
        globalAssignmentValueType(declaration, context)?.let { return it }
        return declaredOrInferredFunctionValueType(declaration, context, preferDeclaredReturn)
    }

    private inline fun assignmentValueTypeOf(
        anchor: BaseASTNode,
        context: Context,
        scopeAdjust: (Context, AssignmentStatement) -> Context
    ): Type? {
        val assignment = anchor.safeParent as? AssignmentStatement ?: return null
        val targetIndex = assignment.init.indexOf(anchor)
        if (targetIndex < 0) {
            return null
        }
        return resolveAssignedValueType(assignment.variables, targetIndex, scopeAdjust(context, assignment))
    }

    private fun globalAssignmentValueType(declaration: BinderDeclaration, context: Context): Type? {
        val anchor = declaration.anchorNode ?: return null
        return assignmentValueTypeOf(anchor, context) { ctx, assignment ->
            val scopeId = binder.positionQueries.getScopeAt(assignment.range.start)?.id ?: ctx.lexicalScopeId
            ctx.copy(
                lexicalScopeId = scopeId,
                excludedDeclarations = ctx.excludedDeclarations + declaration.id
            )
        }
    }

    private fun deriveMethodDeclarationValueType(
        declaration: BinderDeclaration,
        context: Context,
        preferDeclaredReturn: Boolean = true
    ): Type {
        assignedMemberValueType(declaration, context)?.let { inferred ->
            val declared = declaration.declaredType as? CallableType ?: return inferred
            val inferredCallable = inferred as? CallableType ?: return declared
            return mergeDeclaredAndInferredCallableType(declaration, declared, inferredCallable, preferDeclaredReturn = preferDeclaredReturn)
        }
        val functionNode = resolveOwningFunctionDeclaration(binder, declaration) ?: return declaration.declaredType ?: UnknownType
        val inferred = inferImplementationFunctionType(functionNode)
        val declared = declaration.declaredType as? CallableType ?: return inferred ?: UnknownType
        val inferredCallable = inferred as? CallableType ?: return enrichMethodCallableType(binder, declaration, declared)
        return mergeDeclaredAndInferredCallableType(declaration, declared, inferredCallable, preferDeclaredReturn = preferDeclaredReturn)
    }

    private fun deriveFieldDeclarationValueType(declaration: BinderDeclaration, context: Context): Type {
        return declaration.declaredType ?: assignedMemberValueType(declaration, context) ?: UnknownType
    }

    private fun assignedMemberValueType(declaration: BinderDeclaration, context: Context): Type? {
        val member = declaration.anchorNode?.safeParent as? MemberExpression ?: return null
        return assignmentValueTypeOf(member, context) { ctx, assignment ->
            val scopeId = binder.positionQueries.getScopeAt(assignment.range.start)?.id ?: ctx.lexicalScopeId
            ctx.copy(lexicalScopeId = scopeId)
        }
    }

    private fun findVisibleValueDeclaration(name: String, position: Position, context: Context): BinderDeclaration? {
        var scope: Scope? = binder.scopeGraph.getScope(context.lexicalScopeId)
        while (scope != null) {
            val declaration = binder.positionQueries.valueDeclarationsInScope(scope.id, name)
                .firstOrNull { candidate ->
                    candidate.id !in context.excludedDeclarations &&
                        isVisibleAt(candidate, position)
                }
            if (declaration != null) {
                return declaration
            }
            scope = scope.parentId?.let(binder.scopeGraph::getScope)
        }
        return null
    }

    private fun evaluateReferenceBaseType(node: ExpressionNode, context: Context): Type {
        val identifier = node as? Identifier ?: return evaluate(node, context)
        val declaration = findVisibleValueDeclaration(identifier.name, identifier.range.start, context)
        val baseType = if ((declaration == null || declaration.kind == DeclarationKind.PARAMETER) &&
            context.localOverrides.containsKey(identifier.name)
        ) {
            context.localOverrides.getValue(identifier.name)
        } else {
            declaration?.let { luaJavaLocalInitializerType(it, context) }
                ?: declaration?.let { typeOfDeclaration(it, context) }
                ?: evaluateUnnarrowedIdentifier(identifier, declaration, context)
        }
        return applyFlowNarrowing(identifier, declaration, baseType, context)
    }

    private fun luaJavaLocalInitializerType(declaration: BinderDeclaration, context: Context): Type? {
        if (declaration.kind != DeclarationKind.LOCAL) {
            return null
        }
        val initializer = localDeclarationInitializer(declaration) as? CallExpression ?: return null
        val initializerContext = localInitializerContext(declaration, initializer, context)
        val base = effectiveLuaCallBase(initializer)
        val target = callStringArgumentAt(initializer)
        val helperKind = luaJavaHelperKind(base, initializerContext)
        if (target == null) {
            // Dynamic class-name newInstance/bindClass/loadLib must stay unknown rather than
            // falling through to the JavaObject stub declaredType (TASK-682).
            return if (helperKind == LuaJavaHelperKind.NEW_INSTANCE ||
                helperKind == LuaJavaHelperKind.BIND_CLASS ||
                helperKind == LuaJavaHelperKind.LOAD_LIB
            ) UnknownType else null
        }
        if (helperKind != null) {
            luaJavaSupport.luaJavaHelperCallReturn(helperKind, initializer, target, initializerContext)
                ?.let { return it }
        }
        return luaJavaHelperCallTypeFromDeclarationChain(initializer, target, declaration)
    }

    private fun luaJavaHelperCallTypeFromDeclarationChain(
        call: CallExpression,
        target: String,
        assignedDeclaration: BinderDeclaration
    ): Type? {
        val base = effectiveLuaCallBase(call) as? Identifier ?: return null
        val excluded = localStatementDeclarationIds(assignedDeclaration)
        val baseDeclaration = findVisibleValueDeclarationIgnoringScope(base.name, base.range.start, excluded)
            ?: return null
        val helperKind = declarationResolvesToLuaJavaHelperKindByDeclarationChain(
            baseDeclaration,
            excluded,
            linkedSetOf()
        ) ?: return null
        val chainContext = rootContextAt(call).copy(excludedDeclarations = excluded)
        return luaJavaSupport.luaJavaHelperCallReturn(helperKind, call, target, chainContext)
    }

    private fun localStatementDeclarationIds(declaration: BinderDeclaration): Set<DeclarationId> {
        val localStatement = declaration.anchorNode?.safeParent as? LocalStatement ?: return emptySet()
        return localStatement.init.mapNotNull { identifier ->
            binder.declarationIndex.getDeclarations(identifier)
                .firstOrNull { it.kind == DeclarationKind.LOCAL }
                ?.id
        }.toSet()
    }

    private fun findVisibleValueDeclarationIgnoringScope(
        name: String,
        position: Position,
        excludedDeclarations: Set<DeclarationId>
    ): BinderDeclaration? {
        return findVisibleValueDeclaration(
            name = name,
            position = position,
            context = Context(
                lexicalScopeId = binder.positionQueries.getScopeAt(position)?.id ?: binder.scopeGraph.rootScope.id,
                excludedDeclarations = excludedDeclarations
            )
        )
    }

    private fun parameterTypeOfDeclaration(declaration: BinderDeclaration, context: Context): Type {
        val overrideType = context.localOverrides[declaration.name]
        if (overrideType != null && overrideType != UnknownType) {
            return overrideType
        }
        val declared = declaration.declaredType
        if (declared != null && declared != UnknownType) {
            return declared
        }
        luaJavaSupport.contextualCallbackParameterType(declaration, context)?.let { return it }
        luaLayoutSupport.layoutListenerParameterType(declaration)?.let { return it }
        return declared ?: overrideType ?: UnknownType
    }

    private fun callableDeclaration(node: ExpressionNode, context: Context): BinderDeclaration? {
        val identifier = node as? Identifier ?: return null
        if (context.localOverrides.containsKey(identifier.name)) return null
        return findVisibleValueDeclaration(identifier.name, identifier.range.start, context)
    }

    /**
     * START_ONLY visibility gate — deliberately NOT the shared strict predicate
     * `BinderDeclaration.isVisibleAtPosition`.
     */
    private fun isVisibleAt(declaration: BinderDeclaration, position: Position): Boolean {
        if (declaration.origin == DeclarationOrigin.BUILTIN) {
            return true
        }
        if (binder.isChunkGlobalFunctionDeclaration(declaration)) {
            return true
        }
        val range = declaration.range ?: return true
        return comparePositions(range.start, position) <= 0
    }

    private fun resolveAssignedValueType(expressions: List<ExpressionNode>, targetIndex: Int, context: Context): Type {
        if (expressions.isEmpty()) return PrimitiveType.NIL
        val lastExpressionIndex = expressions.lastIndex
        return if (targetIndex < lastExpressionIndex) {
            ValueSequence.of(evaluate(expressions[targetIndex], context)).collapseToSingle().typeAt(0)
        } else {
            ValueSequence.of(evaluate(expressions[lastExpressionIndex], context)).typeAt(targetIndex - lastExpressionIndex)
        }
    }

    private fun attachVisibleAstMembersToType(
        declaration: BinderDeclaration,
        baseType: Type,
        context: Context
    ): Type {
        if (declaration.kind.namespace != DeclarationNamespace.VALUE) {
            return baseType
        }
        if (baseType is JavaInstanceType || baseType is JavaClassType || baseType is JavaArrayType) {
            return baseType
        }
        val bucket = memberAssignmentsByRootName()[declaration.name] ?: return baseType
        val merged = if (bucket.direct.isEmpty()) {
            baseType
        } else {
            val memberDeclarations = visibleMemberDeclarationsForValue(declaration, bucket.direct, context)
            if (memberDeclarations.isEmpty()) {
                baseType
            } else {
                val fields = linkedMapOf<String, Type>()
                val methods = linkedMapOf<String, Type>()
                memberDeclarations.forEach { memberDeclaration ->
                    workspaceContext.analysisCheckpoint()
                    val memberType = typeOfDeclaration(memberDeclaration, context)
                    if (memberType != UnknownType) {
                        if (memberDeclaration.kind == DeclarationKind.METHOD) methods[memberDeclaration.name] = memberType
                        else fields[memberDeclaration.name] = memberType
                    }
                }
                baseType.withMergedMemberSurfaces(fields, methods)
            }
        }
        if (bucket.nested.isEmpty()) {
            return merged
        }
        return attachNestedMemberAssignments(merged, declaration, bucket.nested, context)
    }

    private fun Type.withMergedMemberSurfaces(fields: Map<String, Type>, methods: Map<String, Type>): Type {
        if (fields.isEmpty() && methods.isEmpty()) {
            return this
        }
        return when (this) {
            is TableType -> copy(fields = this.fields + fields, methods = this.methods + methods)
            is ModuleType -> copy(fields = this.fields + fields, methods = this.methods + methods)
            is ClassType -> copy(fields = this.fields + fields, methods = this.methods + methods)
            else -> this
        }
    }

    private fun attachNestedMemberAssignments(
        baseType: Type,
        declaration: BinderDeclaration,
        nestedAnchors: List<NestedMemberAssignmentAnchor>,
        context: Context
    ): Type {
        val nested = nestedMemberAssignmentsFor(declaration, nestedAnchors, context)
        if (nested.isEmpty()) {
            return baseType
        }
        return nested.entries.fold(baseType) { merged, (path, members) -> attachMemberPath(merged, path, members) }
    }

    private fun nestedMemberAssignmentsFor(
        declaration: BinderDeclaration,
        nestedAnchors: List<NestedMemberAssignmentAnchor>,
        context: Context
    ): Map<List<String>, List<Pair<String, Type>>> {
        val grouped = linkedMapOf<List<String>, MutableList<Pair<String, Type>>>()
        nestedAnchors.forEach { anchor ->
            workspaceContext.analysisCheckpoint()
            val root = anchor.root
            val scopeId = binder.positionQueries.getScopeAt(root.range.start)?.id ?: context.lexicalScopeId
            val resolvedRoot = findVisibleValueDeclaration(
                root.name,
                root.range.start,
                context.copy(lexicalScopeId = scopeId)
            ) ?: return@forEach
            if (!isSameDeclaration(declaration, resolvedRoot)) {
                return@forEach
            }
            val memberType = typeOfDeclaration(anchor.declaration, context)
            grouped.getOrPut(anchor.path) { mutableListOf() }.add(anchor.declaration.name to memberType)
        }
        return grouped
    }

    private fun attachMemberPath(base: Type, path: List<String>, members: List<Pair<String, Type>>): Type {
        val memberFields = members.toMap()
        val parents = ArrayList<Pair<Type, String>>(path.size)
        var current = base
        for (segment in path) {
            parents += current to segment
            current = when (current) {
                is TableType -> current.fields[segment]
                is ModuleType -> current.fields[segment]
                else -> return base
            } ?: TableType()
        }
        var enriched = when (current) {
            is TableType, is ModuleType -> current.withMergedMemberSurfaces(memberFields, emptyMap())
            else -> TableType(fields = memberFields)
        }
        parents.asReversed().forEach { (parent, segment) ->
            enriched = parent.withMergedMemberSurfaces(mapOf(segment to enriched), emptyMap())
        }
        return enriched
    }

    /**
     * Pre-partitioned member assignments for one root identifier name:
     * - [direct]: depth-1 `root.member = ...` declarations
     * - [nested]: depth >= 2 `root.a.b = ...` declarations with precomputed root and path
     */
    private class MemberAssignmentBucket {
        val direct = mutableListOf<BinderDeclaration>()
        val nested = mutableListOf<NestedMemberAssignmentAnchor>()
    }

    private data class NestedMemberAssignmentAnchor(
        val declaration: BinderDeclaration,
        val root: Identifier,
        val path: List<String>
    )

    /** Root-name index over member-assignment declarations, built once per evaluator. */
    private fun memberAssignmentsByRootName(): Map<String, MemberAssignmentBucket> {
        memberAssignmentsByRoot?.let { return it }
        val index = linkedMapOf<String, MemberAssignmentBucket>()
        binder.declarationIndex.declarations.forEach { candidate ->
            workspaceContext.analysisCheckpoint()
            if (candidate.kind != DeclarationKind.FIELD && candidate.kind != DeclarationKind.METHOD) {
                return@forEach
            }
            val anchorMember = candidate.anchorNode?.safeParent as? MemberExpression ?: return@forEach
            val directBase = anchorMember.base as? Identifier
            if (directBase != null) {
                index.getOrPut(directBase.name) { MemberAssignmentBucket() }.direct.add(candidate)
                return@forEach
            }
            val segments = ArrayDeque<String>()
            var cursor: ExpressionNode = anchorMember
            while (cursor is MemberExpression) {
                segments.addFirst(cursor.identifier.name)
                cursor = cursor.base
            }
            val root = cursor as? Identifier ?: return@forEach
            if (segments.size < 2) {
                return@forEach
            }
            index.getOrPut(root.name) { MemberAssignmentBucket() }.nested.add(
                NestedMemberAssignmentAnchor(candidate, root, segments.dropLast(1))
            )
        }
        memberAssignmentsByRoot = index
        return index
    }

    private fun visibleMemberDeclarationsForValue(
        declaration: BinderDeclaration,
        candidates: List<BinderDeclaration>,
        context: Context
    ): List<BinderDeclaration> {
        val valueName = declaration.name
        val lexicalOwner = binder.scopeGraph.getScope(context.lexicalScopeId)?.ownerNode
        val boundCandidates = candidates.filter { candidate ->
            workspaceContext.analysisCheckpoint()
            isMemberBoundToValueDeclaration(candidate, declaration, valueName, context)
        }
        if (lexicalOwner == null) {
            return boundCandidates
        }
        val scopedMatches = boundCandidates.filter { candidate ->
            workspaceContext.analysisCheckpoint()
            isDeclaredInLexicalOwnerChain(candidate, lexicalOwner)
        }
        return if (scopedMatches.isNotEmpty()) scopedMatches else boundCandidates
    }

    private fun isMemberBoundToValueDeclaration(
        memberDeclaration: BinderDeclaration,
        valueDeclaration: BinderDeclaration,
        baseName: String,
        context: Context
    ): Boolean {
        val anchorMember = memberDeclaration.anchorNode?.safeParent as? MemberExpression
        val anchorBase = anchorMember?.base as? Identifier
        if (anchorBase?.name != baseName) {
            return false
        }
        val scopeId = binder.positionQueries.getScopeAt(anchorBase.range.start)?.id ?: context.lexicalScopeId
        val resolvedBase = findVisibleValueDeclaration(
            anchorBase.name,
            anchorBase.range.start,
            context.copy(lexicalScopeId = scopeId)
        ) ?: return false
        return isSameDeclaration(valueDeclaration, resolvedBase)
    }

    private fun isSameDeclaration(left: BinderDeclaration, right: BinderDeclaration): Boolean =
        if (left.symbolId != null && right.symbolId != null) {
            left.symbolId == right.symbolId
        } else {
            left.id == right.id
        }

    private fun mergeDeclaredAndInferredCallableType(
        declaration: BinderDeclaration,
        declared: CallableType,
        inferred: CallableType,
        preferDeclaredReturn: Boolean = false
    ): CallableType {
        val declaredSignature = declared.callSignatures.firstOrNull() ?: return inferred
        val inferredSignature = inferred.callSignatures.firstOrNull() ?: return declared
        val declaredParameterOffset = if (declaration.kind == DeclarationKind.METHOD &&
            declaredSignature.parameters.firstOrNull()?.name == "self" &&
            inferredSignature.parameters.firstOrNull()?.name != "self"
        ) 1 else 0
        val mergedParameters = inferredSignature.parameters.mapIndexed { index, parameter ->
            val declaredParameter = declaredSignature.parameters.getOrNull(index + declaredParameterOffset)
            parameter.copy(
                type = declaredParameter?.type?.takeIf { it != UnknownType } ?: parameter.type,
                optional = declaredParameter?.optional ?: parameter.optional,
                vararg = declaredParameter?.vararg ?: parameter.vararg
            )
        }
        val returnType = when {
            preferDeclaredReturn && declaredSignature.returnType != UnknownType -> declaredSignature.returnType
            inferredSignature.returnType != UnknownType -> inferredSignature.returnType
            else -> declaredSignature.returnType
        }
        val typeParameters = declaredSignature.typeParameters.ifEmpty {
            inferredSignature.typeParameters
        }
        val mergedSignature = FunctionType(
            parameters = mergedParameters,
            returnType = returnType,
            typeParameters = typeParameters
        )
        val signatures = listOf(mergedSignature) + declared.callSignatures.drop(1)
        val merged = if (signatures.size == 1) mergedSignature else OverloadedFunctionType(signatures)
        return if (declaration.kind == DeclarationKind.METHOD) {
            enrichMethodCallableType(binder, declaration, merged)
        } else {
            merged
        }
    }

    private fun staticTableKeyName(field: TableKey): String? = when (val key = field.key) {
        is Identifier -> key.name
        is ConstantNode -> when (key.constantType) {
            ConstantNode.TYPE.STRING -> key.stringOf()
            ConstantNode.TYPE.INTERGER ->
                key.rawValue.toString().toIntOrNull()?.toString() ?: key.rawValue.toString()
            else -> null
        }

        else -> null
    }

    private fun callArgumentType(node: ExpressionNode, context: Context): Type {
        val type = evaluate(node, context)
        return if (type is ClassType || type is CustomType) {
            luaJavaSupport.hydrateWorkspaceProviderType(type)
        } else type
    }

    private fun buildCallArgumentSequences(node: CallExpression, context: Context): List<ValueSequence> {
        val argumentSequences = mutableListOf<ValueSequence>()
        (effectiveLuaCallBase(node) as? MemberExpression)?.takeIf { it.indexer == ":" }?.let { member ->
            argumentSequences += ValueSequence.of(callArgumentType(member.base, context)).collapseToSingle()
        }

        argumentSequences += callArgumentSequences(effectiveLuaCallArguments(node), context)
        return argumentSequences
    }

    private fun inferFunctionReturnType(body: BlockNode, context: Context): Type {
        val returnSites = collectReturnSites(body, context)
        if (returnSites.isEmpty()) {
            return PrimitiveType.VOID
        }

        val returnSequences = returnSites.map(ReturnSite::values).let { sites ->
            if (mayFallThrough(body)) sites + ValueSequence() else sites
        }
        val openTailTypes = returnSequences.mapNotNull(ValueSequence::variadicTail)
        val maxFixedArity = returnSequences.maxOf { it.fixed.size }
        val totalArity = if (openTailTypes.isEmpty()) maxFixedArity else maxOf(maxFixedArity, 1)

        if (totalArity == 0) return PrimitiveType.VOID
        if (totalArity <= 1 && openTailTypes.isEmpty()) {
            return unionTypeOf(returnSequences.map { it.typeAt(0) })
        }

        val slots = (0 until maxFixedArity).map { index -> unionTypeOf(returnSequences.map { it.typeAt(index) }) }.toMutableList()
        if (openTailTypes.isNotEmpty()) {
            slots += VarargType(unionTypeOf(openTailTypes))
        }

        return if (slots.size == 1 && slots.single() is VarargType) {
            slots.single()
        } else {
            MultiReturnType(types = slots)
        }
    }

    internal fun buildFunctionBodyContext(
        function: FunctionDeclaration,
        parameters: List<FunctionParameter>,
        fallbackScopeId: ScopeId,
        fallbackVarargType: Type = VarargType(UnknownType)
    ): Context {
        val functionScopeId = function.body?.let(binder.scopeGraph::getScope)?.id ?: fallbackScopeId
        return Context(
            lexicalScopeId = functionScopeId,
            localOverrides = parameters.associate { it.name to it.type },
            varargType = parameters.lastOrNull { it.vararg }?.type ?: fallbackVarargType
        )
    }

    internal fun collectReturnSites(body: BlockNode, context: Context): List<ReturnSite> {
        val output = mutableListOf<ReturnSite>()
        collectReturnTypes(body, context, output)
        return output
    }

    private fun collectReturnTypes(block: BlockNode, context: Context, output: MutableList<ReturnSite>) {
        val blockScopeId = binder.scopeGraph.getScope(block)?.id
        val blockContext = if (blockScopeId != null && blockScopeId != context.lexicalScopeId) {
            context.copy(lexicalScopeId = blockScopeId)
        } else {
            context
        }
        block.returnStatement?.let { statement ->
            output += ReturnSite(
                statement = statement,
                values = ValueSequence.fromExpressionResults(statement.arguments.map { evaluate(it, blockContext) })
            )
        }

        block.statements.forEach { statement ->
            when (statement) {
                is IfStatement -> statement.causes.forEach { collectReturnTypes(it.body, blockContext, output) }
                is WhileStatement -> collectReturnTypes(statement.body, blockContext, output)
                is DoStatement -> collectReturnTypes(statement.body, blockContext, output)
                is RepeatStatement -> collectReturnTypes(statement.body, blockContext, output)
                is ForGenericStatement -> collectReturnTypes(statement.body, blockContext, output)
                is ForNumericStatement -> collectReturnTypes(statement.body, blockContext, output)
                is SwitchStatement -> statement.causes.forEach { cause ->
                    when (cause) {
                        is CaseCause -> collectReturnTypes(cause.body, blockContext, output)
                        is DefaultCause -> collectReturnTypes(cause.body, blockContext, output)
                    }
                }

                is WhenStatement -> listOfNotNull(statement.ifCause, statement.elseCause)
                    .filterIsInstance<IfClause>()
                    .forEach { collectReturnTypes(it.body, blockContext, output) }

                else -> Unit
            }
        }
    }

    //region Iterator Loop Variable Typing (ipairs / pairs / gmatch / utf8.codes / generic iterators)

    private fun deriveForGenericLoopVariableType(
        declaration: BinderDeclaration,
        context: Context
    ): Type? {
        val anchor = declaration.anchorNode as? Identifier ?: return null
        val forStatement = anchor.safeParent as? ForGenericStatement ?: return null
        val varIndex = forStatement.variables.indexOf(anchor)
        if (varIndex < 0) return null
        val iterExpr = forStatement.iterators.firstOrNull() ?: return null
        val iterScopeId = binder.positionQueries.getScopeAt(forStatement.range.start)?.id
            ?: binder.scopeGraph.getScope(context.lexicalScopeId)?.parentId
            ?: context.lexicalScopeId
        val iterContext = context.copy(lexicalScopeId = iterScopeId)

        if (iterExpr is CallExpression) {
            val base = effectiveLuaCallBase(iterExpr)
            val args = effectiveLuaCallArguments(iterExpr)
            when {
                isBuiltinGlobalIdentifier(base, "ipairs", iterContext) -> {
                    if (varIndex == 0) return PrimitiveType.NUMBER
                    if (varIndex == 1) {
                        val target = args.firstOrNull() ?: return UnknownType
                        val targetType = luaJavaSupport.hydrateWorkspaceProviderType(evaluate(target, iterContext))
                        return inferIpairsElementType(targetType)
                    }
                    return UnknownType
                }

                isBuiltinGlobalIdentifier(base, "pairs", iterContext) -> {
                    val target = args.firstOrNull() ?: return UnknownType
                    val targetType = luaJavaSupport.hydrateWorkspaceProviderType(evaluate(target, iterContext))
                    val (keyType, valueType) = inferPairsKeyValueTypes(targetType)
                    return when (varIndex) {
                        0 -> keyType
                        1 -> valueType
                        else -> UnknownType
                    }
                }

                isStringGmatchCall(base, iterContext) -> return PrimitiveType.STRING

                isUtf8CodesCall(base, iterContext) -> return when (varIndex) {
                    0, 1 -> PrimitiveType.NUMBER
                    else -> UnknownType
                }
            }
        }

        // General typed iterator protocol: `for v1, v2 in iteratorExpr do`
        val iterResult = evaluate(iterExpr, iterContext)
        val iterFn = ValueSequence.of(iterResult).typeAt(0).unwrapAliases() as? CallableType ?: return null
        val returnTypes = iterFn.callSignatures
            .map { it.returnType }
            .filter { it != UnknownType && it != PrimitiveType.VOID }
        if (returnTypes.isEmpty()) return null
        val slotTypes = returnTypes.map { ValueSequence.of(it).typeAt(varIndex) }
            .filter { it != UnknownType && it != PrimitiveType.VOID }
        if (slotTypes.isEmpty()) return null
        val merged = luaJavaSupport.hydrateWorkspaceProviderType(unionTypeOf(slotTypes))
        return if (varIndex == 0) narrowNonNil(merged) else merged
    }

    private fun inferIpairsElementType(type: Type): Type {
        val unwrapped = type.unwrapAliases()
        return when (unwrapped) {
            is ArrayType -> unwrapped.elementType
            is JavaArrayType -> if (unwrapped.dimensions > 1) {
                JavaArrayType(unwrapped.elementType, unwrapped.dimensions - 1)
            } else {
                unwrapped.elementType
            }
            is TupleType -> if (unwrapped.elementTypes.isEmpty()) UnknownType else unionTypeOf(unwrapped.elementTypes)
            is TableType -> {
                val indexSig = unwrapped.indexSignature
                if (indexSig != null) {
                    indexSig.valueType
                } else {
                    val intFieldValues = unwrapped.fields
                        .filterKeys { it.toIntOrNull() != null }
                        .values
                    if (intFieldValues.isEmpty()) UnknownType else unionTypeOf(intFieldValues)
                }
            }
            is ModuleType -> {
                val indexSig = unwrapped.indexSignature
                if (indexSig != null) {
                    indexSig.valueType
                } else {
                    val intFieldValues = unwrapped.fields
                        .filterKeys { it.toIntOrNull() != null }
                        .values
                    if (intFieldValues.isEmpty()) UnknownType else unionTypeOf(intFieldValues)
                }
            }
            is JavaInstanceType, is AppliedType ->
                luaJavaSupport.javaSequenceElementType(unwrapped) ?: UnknownType
            is UnionType -> {
                val arms = unwrapped.types
                    .filter { it != PrimitiveType.NIL }
                    .map(::inferIpairsElementType)
                    .filter { it != UnknownType }
                if (arms.isEmpty()) UnknownType else unionTypeOf(arms)
            }
            else -> UnknownType
        }
    }

    private fun inferPairsKeyValueTypes(type: Type): Pair<Type, Type> {
        val unwrapped = type.unwrapAliases()
        return when (unwrapped) {
            is ArrayType -> PrimitiveType.NUMBER to unwrapped.elementType
            is JavaArrayType -> PrimitiveType.NUMBER to (
                if (unwrapped.dimensions > 1) JavaArrayType(unwrapped.elementType, unwrapped.dimensions - 1)
                else unwrapped.elementType
                )
            is TupleType -> PrimitiveType.NUMBER to (
                if (unwrapped.elementTypes.isEmpty()) UnknownType else unionTypeOf(unwrapped.elementTypes)
                )
            is TableType -> tableLikePairsKeyValueTypes(
                unwrapped.fields,
                unwrapped.methods,
                unwrapped.indexSignature?.keyType,
                unwrapped.indexSignature?.valueType
            )
            is ModuleType -> tableLikePairsKeyValueTypes(
                unwrapped.fields,
                unwrapped.methods,
                unwrapped.indexSignature?.keyType,
                unwrapped.indexSignature?.valueType
            )
            is ClassType -> {
                val allMembers = unwrapped.getAllFields().values + unwrapped.getAllMethods().values
                if (allMembers.isEmpty()) UnknownType to UnknownType
                else PrimitiveType.STRING to unionTypeOf(allMembers)
            }
            is JavaInstanceType, is AppliedType -> {
                luaJavaSupport.javaMapEntryTypes(unwrapped)?.let { return it }
                luaJavaSupport.javaSequenceElementType(unwrapped)?.let { return PrimitiveType.NUMBER to it }
                UnknownType to UnknownType
            }
            is UnionType -> {
                val nonNil = unwrapped.types.filter { it != PrimitiveType.NIL }.map(::inferPairsKeyValueTypes)
                val keys = nonNil.map { it.first }.filter { it != UnknownType }
                val vals = nonNil.map { it.second }.filter { it != UnknownType }
                (if (keys.isEmpty()) UnknownType else unionTypeOf(keys)) to
                    (if (vals.isEmpty()) UnknownType else unionTypeOf(vals))
            }
            else -> UnknownType to UnknownType
        }
    }

    private fun tableLikePairsKeyValueTypes(
        fields: Map<String, Type>,
        methods: Map<String, Type>,
        indexKeyType: Type?,
        indexValueType: Type?
    ): Pair<Type, Type> {
        if (fields.isEmpty() && methods.isEmpty()) {
            return if (indexKeyType != null && indexValueType != null) indexKeyType to indexValueType
            else UnknownType to UnknownType
        }
        val keyTypes = mutableListOf<Type>()
        var hasStringKey = false
        var hasIntKey = false
        for (key in fields.keys) {
            if (key.toIntOrNull() != null) hasIntKey = true else hasStringKey = true
        }
        if (methods.isNotEmpty()) hasStringKey = true
        if (hasStringKey) keyTypes += PrimitiveType.STRING
        if (hasIntKey) keyTypes += PrimitiveType.NUMBER
        indexKeyType?.let { keyTypes += it }

        val valueTypes = mutableListOf<Type>()
        valueTypes += fields.values
        valueTypes += methods.values
        indexValueType?.let { valueTypes += it }

        val keyType = if (keyTypes.isEmpty()) UnknownType else unionTypeOf(keyTypes)
        val valueType = if (valueTypes.isEmpty()) UnknownType else unionTypeOf(valueTypes)
        return keyType to valueType
    }

    private fun isBuiltinGlobalIdentifier(base: ExpressionNode, name: String, context: Context): Boolean {
        val id = base as? Identifier ?: return false
        if (id.name != name || context.localOverrides.containsKey(name)) return false
        val decl = findVisibleValueDeclaration(name, id.range.start, context)
        return decl == null || decl.origin == DeclarationOrigin.BUILTIN
    }

    private fun isStringGmatchCall(base: ExpressionNode, context: Context): Boolean {
        val member = base as? MemberExpression ?: return false
        if (member.identifier.name != "gmatch") return false
        return if (member.indexer == ":") {
            true
        } else {
            isBuiltinGlobalIdentifier(member.base, "string", context)
        }
    }

    private fun isUtf8CodesCall(base: ExpressionNode, context: Context): Boolean {
        val member = base as? MemberExpression ?: return false
        return member.indexer == "." &&
            member.identifier.name == "codes" &&
            isBuiltinGlobalIdentifier(member.base, "utf8", context)
    }

    private fun resolveBuiltinAssertCall(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: Context
    ): Type? {
        if (!isBuiltinGlobalIdentifier(effectiveBase, "assert", context)) return null
        val args = effectiveLuaCallArguments(node)
        val firstArg = args.firstOrNull() ?: return null
        val argType = evaluate(firstArg, context)
        if (argType == UnknownType || argType == PrimitiveType.ANY) return null
        val unwrapped = argType.unwrapAliases()
        if (unwrapped is MultiReturnType && unwrapped.types.isNotEmpty()) {
            val narrowedFirst = narrowTruthy(unwrapped.types[0])
            return if (args.size == 1 && unwrapped.types.size > 1) {
                MultiReturnType(listOf(narrowedFirst) + unwrapped.types.drop(1))
            } else {
                narrowedFirst
            }
        }
        return narrowTruthy(singleValueOf(argType))
    }

    private fun resolveBuiltinSelectCall(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: Context
    ): Type? {
        if (!isBuiltinGlobalIdentifier(effectiveBase, "select", context)) return null
        val args = effectiveLuaCallArguments(node)
        val selector = args.firstOrNull() ?: return null
        if (stringLiteralOf(selector) == "#") {
            return PrimitiveType.NUMBER
        }
        val restArgs = args.drop(1)
        val restSequence = ValueSequence.fromExpressionResults(restArgs.map { evaluate(it, context) })
        val index = staticSignedIntegerLiteralOf(selector)
        if (index != null) {
            if (index == 0) return null
            if (index > 0) {
                val from = index - 1
                val tail = restSequence.variadicTail
                val fixedSlice = if (from < restSequence.fixed.size) {
                    restSequence.fixed.subList(from, restSequence.fixed.size)
                } else {
                    emptyList()
                }
                return when {
                    fixedSlice.isEmpty() && tail == null -> PrimitiveType.VOID
                    fixedSlice.isEmpty() && tail != null -> VarargType(tail)
                    fixedSlice.size == 1 && tail == null -> fixedSlice[0]
                    tail == null -> MultiReturnType(fixedSlice)
                    else -> MultiReturnType(fixedSlice + VarargType(tail))
                }
            } else {
                // Negative index counts from the end of the argument list.
                val tail = restSequence.variadicTail
                if (tail != null) {
                    val allTypes = buildList {
                        addAll(restSequence.fixed)
                        add(tail)
                    }
                    return VarargType(unionTypeOf(allTypes))
                }
                if (restSequence.fixed.isEmpty()) return PrimitiveType.VOID
                val from = (restSequence.fixed.size + index).coerceAtLeast(0)
                val fixedSlice = restSequence.fixed.subList(from, restSequence.fixed.size)
                return when (fixedSlice.size) {
                    0 -> PrimitiveType.VOID
                    1 -> fixedSlice[0]
                    else -> MultiReturnType(fixedSlice)
                }
            }
        }
        // Dynamic numeric selector: surface a vararg union of the candidate argument slots.
        val candidateTypes = buildList {
            addAll(restSequence.fixed)
            restSequence.variadicTail?.let(::add)
        }.filter { it != UnknownType && it != PrimitiveType.VOID }
        return if (candidateTypes.isNotEmpty()) VarargType(unionTypeOf(candidateTypes)) else null
    }

    private fun staticSignedIntegerLiteralOf(node: ExpressionNode): Int? {
        staticIntegerLiteralOf(node)?.let { return it }
        val unary = node as? UnaryExpression ?: return null
        if (unary.operator == ExpressionOperator.MINUS) {
            return staticIntegerLiteralOf(unary.arg)?.let { -it }
        }
        return null
    }

    //endregion

    //region Lua OOP setmetatable & Stdlib Higher-Order Return Inference

    private fun resolveBuiltinSetmetatableCall(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: Context
    ): Type? {
        if (!isBuiltinGlobalIdentifier(effectiveBase, "setmetatable", context)) return null
        val args = effectiveLuaCallArguments(node)
        val targetExpr = args.firstOrNull() ?: return null
        if (!activeMetatableCalls.add(node)) {
            return evaluateReferenceBaseType(targetExpr, context)
        }
        return try {
            val targetType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(targetExpr, context))
            val mtExpr = args.getOrNull(1) ?: return targetType
            val mtType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(mtExpr, context))
            if (mtType == PrimitiveType.NIL) return targetType
            var result = targetType
            val indexTarget = resolveMetatableIndexTarget(mtExpr, mtType, context, hashSetOf())
            if (indexTarget != null) {
                result = mergeMetatableIndexIntoType(result, indexTarget, context)
            }
            val callTarget = resolveMetatableCallTarget(mtExpr, mtType, context)
            if (callTarget != null) {
                result = mergeMetatableCallIntoType(result, callTarget, context)
            }
            result
        } finally {
            activeMetatableCalls.remove(node)
        }
    }

    private fun attachSetmetatableIndexMembers(
        declaration: BinderDeclaration,
        baseType: Type,
        context: Context
    ): Type {
        if (declaration.kind.namespace != DeclarationNamespace.VALUE) return baseType
        if (baseType is JavaInstanceType || baseType is JavaClassType || baseType is JavaArrayType) return baseType
        val calls = setmetatableCallsByTargetName()[declaration.name] ?: return baseType
        var current = baseType
        for (call in calls) {
            if (!activeMetatableCalls.add(call)) continue
            try {
                val args = effectiveLuaCallArguments(call)
                val targetId = args.firstOrNull() as? Identifier ?: continue
                val mtExpr = args.getOrNull(1) ?: continue
                val callScopeId = binder.positionQueries.getScopeAt(call.range.start)?.id ?: context.lexicalScopeId
                val callContext = if (callScopeId == context.lexicalScopeId) {
                    context
                } else {
                    context.copy(lexicalScopeId = callScopeId)
                }
                if (!isBuiltinGlobalIdentifier(effectiveLuaCallBase(call), "setmetatable", callContext)) continue
                val resolvedTarget = findVisibleValueDeclaration(targetId.name, targetId.range.start, callContext)
                    ?: continue
                if (!isSameDeclaration(declaration, resolvedTarget)) continue
                val mtType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(mtExpr, callContext))
                if (mtType == PrimitiveType.NIL) continue
                val indexTarget = resolveMetatableIndexTarget(mtExpr, mtType, callContext, hashSetOf())
                if (indexTarget != null) {
                    current = mergeMetatableIndexIntoType(current, indexTarget, callContext)
                }
                val callTarget = resolveMetatableCallTarget(mtExpr, mtType, callContext)
                if (callTarget != null) {
                    current = mergeMetatableCallIntoType(current, callTarget, callContext)
                }
            } finally {
                activeMetatableCalls.remove(call)
            }
        }
        return current
    }

    private fun setmetatableCallsByTargetName(): Map<String, List<CallExpression>> {
        setmetatableCallsByTarget?.let { return it }
        val rootBlock = when (val owner = binder.scopeGraph.rootScope.ownerNode) {
            is BlockNode -> owner
            is ChunkNode -> owner.body
            else -> null
        }
        if (rootBlock == null) {
            setmetatableCallsByTarget = emptyMap()
            return emptyMap()
        }
        val index = hashMapOf<String, MutableList<CallExpression>>()
        scanBlockForSetmetatableCalls(rootBlock, index)
        setmetatableCallsByTarget = index
        return index
    }

    private fun scanExprForSetmetatableCalls(
        expr: ExpressionNode?,
        index: MutableMap<String, MutableList<CallExpression>>
    ) {
        when (expr) {
            null -> Unit
            is CallExpression -> {
                val base = effectiveLuaCallBase(expr)
                val args = effectiveLuaCallArguments(expr)
                if (base is Identifier && base.name == "setmetatable") {
                    val targetId = args.firstOrNull() as? Identifier
                    if (targetId != null && args.size >= 2) {
                        index.getOrPut(targetId.name) { mutableListOf() }.add(expr)
                    }
                }
                scanExprForSetmetatableCalls(expr.base, index)
                expr.arguments.forEach { scanExprForSetmetatableCalls(it, index) }
            }
            is TableConstructorExpression -> expr.fields.forEach { field ->
                scanExprForSetmetatableCalls(field.key, index)
                scanExprForSetmetatableCalls(field.value, index)
            }
            is ArrayConstructorExpression -> expr.values.forEach { scanExprForSetmetatableCalls(it, index) }
            is BinaryExpression -> {
                scanExprForSetmetatableCalls(expr.left, index)
                scanExprForSetmetatableCalls(expr.right, index)
            }
            is UnaryExpression -> scanExprForSetmetatableCalls(expr.arg, index)
            is MemberExpression -> scanExprForSetmetatableCalls(expr.base, index)
            is IndexExpression -> {
                scanExprForSetmetatableCalls(expr.base, index)
                scanExprForSetmetatableCalls(expr.index, index)
            }
            is FunctionDeclaration -> expr.body?.let { scanBlockForSetmetatableCalls(it, index) }
            is LambdaDeclaration -> scanExprForSetmetatableCalls(expr.expression, index)
            else -> Unit
        }
    }

    private fun scanBlockForSetmetatableCalls(
        block: BlockNode,
        index: MutableMap<String, MutableList<CallExpression>>
    ) {
        for (stmt in block.statements) {
            when (stmt) {
                is CallStatement -> scanExprForSetmetatableCalls(stmt.expression, index)
                is LocalStatement -> stmt.variables.forEach { scanExprForSetmetatableCalls(it, index) }
                is AssignmentStatement -> {
                    stmt.init.forEach { scanExprForSetmetatableCalls(it, index) }
                    stmt.variables.forEach { scanExprForSetmetatableCalls(it, index) }
                }
                is FunctionDeclaration -> stmt.body?.let { scanBlockForSetmetatableCalls(it, index) }
                is IfStatement -> stmt.causes.forEach { clause ->
                    if (clause !is ElseClause) scanExprForSetmetatableCalls(clause.condition, index)
                    scanBlockForSetmetatableCalls(clause.body, index)
                }
                is WhileStatement -> {
                    scanExprForSetmetatableCalls(stmt.condition, index)
                    scanBlockForSetmetatableCalls(stmt.body, index)
                }
                is RepeatStatement -> {
                    scanBlockForSetmetatableCalls(stmt.body, index)
                    scanExprForSetmetatableCalls(stmt.condition, index)
                }
                is DoStatement -> scanBlockForSetmetatableCalls(stmt.body, index)
                is ForGenericStatement -> {
                    stmt.iterators.forEach { scanExprForSetmetatableCalls(it, index) }
                    scanBlockForSetmetatableCalls(stmt.body, index)
                }
                is ForNumericStatement -> {
                    scanExprForSetmetatableCalls(stmt.start, index)
                    scanExprForSetmetatableCalls(stmt.end, index)
                    scanExprForSetmetatableCalls(stmt.step, index)
                    scanBlockForSetmetatableCalls(stmt.body, index)
                }
                is SwitchStatement -> stmt.causes.forEach { cause ->
                    when (cause) {
                        is CaseCause -> scanBlockForSetmetatableCalls(cause.body, index)
                        is DefaultCause -> scanBlockForSetmetatableCalls(cause.body, index)
                    }
                }
                is WhenStatement -> {
                    scanExprForSetmetatableCalls(stmt.condition, index)
                    (stmt.ifCause as? IfClause)?.let { scanBlockForSetmetatableCalls(it.body, index) }
                    (stmt.elseCause as? IfClause)?.let { scanBlockForSetmetatableCalls(it.body, index) }
                }
                else -> Unit
            }
        }
        block.returnStatement?.arguments?.forEach { scanExprForSetmetatableCalls(it, index) }
    }

    private fun resolveMetatableIndexTarget(
        mtExpr: ExpressionNode,
        mtType: Type,
        context: Context,
        visitedDecls: MutableSet<DeclarationId>
    ): Type? {
        // 1. Check inline `{ __index = function(self, k) return Parent[k] end }` delegation first.
        if (mtExpr is TableConstructorExpression) {
            val indexField = mtExpr.fields.lastOrNull { staticTableKeyName(it) == "__index" }
            if (indexField != null) {
                val delegated = delegatedIndexParentExpression(indexField.value)
                if (delegated != null) {
                    return luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(delegated, context))
                }
            }
        }

        // 2. Check explicit `__index` field/method already on `mtType`.
        val expandedMt = TypeExpansion.expandForSurface(mtType, context.lexicalScopeId, binder)
        val explicitIndex = when (expandedMt) {
            is TableType -> expandedMt.fields["__index"] ?: expandedMt.methods["__index"]
            is ModuleType -> expandedMt.fields["__index"] ?: expandedMt.methods["__index"]
            is ClassType -> expandedMt.getAllFields()["__index"] ?: expandedMt.getAllMethods()["__index"]
            else -> null
        }
        if (explicitIndex != null && explicitIndex != UnknownType && explicitIndex != PrimitiveType.NIL) {
            return luaJavaSupport.hydrateWorkspaceProviderType(explicitIndex)
        }

        // 3. Check `self.__index = self` inside enclosing colon method (`Account:new` PiL pattern).
        if (mtExpr is Identifier && mtExpr.name == "self") {
            val enclosingFn = findAncestorFunction(mtExpr)
            if (enclosingFn != null && (functionBodyFlags(enclosingFn) and FLAG_HAS_SELF_INDEX_ASSIGN) != 0) {
                return mtType
            }
        }

        // 4. Resolve metatable declaration (including `self` -> `selfDeclarationId` and local aliases)
        //    to detect self-referential `Foo.__index = Foo` or separate `mt.__index = Proto`.
        val mtDecl = resolveMetatableDeclaration(mtExpr, context) ?: return null
        if (!visitedDecls.add(mtDecl.id)) return null

        if (hasSelfIndexAssignment(mtDecl, context)) {
            return mtType
        }
        findAssignedIndexRhs(mtDecl, context)?.let { rhsExpr ->
            val delegated = delegatedIndexParentExpression(rhsExpr)
            val effectiveRhs = delegated ?: rhsExpr
            val rhsContext = rootContextAt(effectiveRhs)
            val rhsType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(effectiveRhs, rhsContext))
            if (rhsType != UnknownType && rhsType != PrimitiveType.NIL) {
                return rhsType
            }
        }

        // 5. If `mtDecl` itself inherits `__index` via its own metatable (`setmetatable(Child, { __index = Parent })`
        //    where `Parent.__index = Parent`), resolve through the parent metatable chain.
        val parentMtExpr = findMetatableExpressionForDeclaration(mtDecl) ?: return null
        val parentMtContext = rootContextAt(parentMtExpr)
        val parentMtType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(parentMtExpr, parentMtContext))
        val parentIndex = resolveMetatableIndexTarget(parentMtExpr, parentMtType, parentMtContext, visitedDecls)
            ?: return null
        // Check if parentIndex itself has a self-index (meaning `Child.__index` resolves to `Parent`).
        val parentId = extractDirectIndexIdentifier(parentMtExpr)
        if (parentId != null) {
            val parentDecl = findVisibleValueDeclaration(parentId.name, parentId.range.start, parentMtContext)
            if (parentDecl != null && hasSelfIndexAssignment(parentDecl, parentMtContext)) {
                return parentIndex
            }
        }
        return null
    }

    /**
     * Detects `__index = function(self, k) return Parent[k] end` or `return rawget(Parent, k)`
     * so table-delegating `__index` functions surface `Parent`'s concrete member set.
     */
    private fun delegatedIndexParentExpression(expr: ExpressionNode): ExpressionNode? {
        val fn = expr as? FunctionDeclaration ?: return null
        val keyParamName = fn.params.getOrNull(1)?.name ?: return null
        val body = fn.body ?: return null
        val retExpr = body.returnStatement?.arguments?.singleOrNull() ?: return null
        return when (retExpr) {
            is IndexExpression -> {
                val idx = retExpr.index as? Identifier
                if (idx?.name == keyParamName) retExpr.base else null
            }
            is CallExpression -> {
                val base = effectiveLuaCallBase(retExpr) as? Identifier
                val args = effectiveLuaCallArguments(retExpr)
                if (base?.name == "rawget" && args.size == 2 && (args[1] as? Identifier)?.name == keyParamName) {
                    args[0]
                } else null
            }
            else -> null
        }
    }

    /**
     * Resolve a direct `__call` metamethod on [mtExpr] / [mtType].
     *
     * Important Lua invariant: `__call` is ONLY inherited from [mtExpr] when [mtExpr] itself
     * directly defines `__call` (table literal `{ __call = ... }`, direct member `mt.__call = ...` /
     * `function mt:__call(...)`, or declared ClassType/ModuleType `__call`), NOT merely because
     * [mtExpr] itself has its own metatable with `__call` (so `local obj = Class("a")` does not
     * falsely inherit `Class`'s metatable `__call`).
     */
    private fun resolveMetatableCallTarget(
        mtExpr: ExpressionNode,
        mtType: Type,
        context: Context
    ): Type? {
        if (mtExpr is TableConstructorExpression) {
            val callField = mtExpr.fields.lastOrNull { staticTableKeyName(it) == "__call" } ?: return null
            val valueType = singleValueOf(evaluate(callField.value, context))
            return valueType.takeIf { it != UnknownType && it != PrimitiveType.NIL }
        }
        val mtDecl = resolveMetatableDeclaration(mtExpr, context)
        if (mtDecl != null && !hasDirectCallMemberOnDeclaration(mtDecl, context)) {
            return null
        }
        val expandedMt = TypeExpansion.expandForSurface(mtType, context.lexicalScopeId, binder)
        val explicitCall = when (expandedMt) {
            is TableType -> expandedMt.fields["__call"] ?: expandedMt.methods["__call"]
            is ModuleType -> expandedMt.fields["__call"] ?: expandedMt.methods["__call"]
            is ClassType -> expandedMt.getAllFields()["__call"] ?: expandedMt.getAllMethods()["__call"]
            else -> null
        }
        return explicitCall?.takeIf { it != UnknownType && it != PrimitiveType.NIL }
            ?.let(luaJavaSupport::hydrateWorkspaceProviderType)
    }

    private fun hasDirectCallMemberOnDeclaration(
        declaration: BinderDeclaration,
        context: Context
    ): Boolean {
        val bucket = memberAssignmentsByRootName()[declaration.name]
        if (bucket != null) {
            for (candidate in bucket.direct) {
                if (candidate.name == "__call" &&
                    isMemberBoundToValueDeclaration(candidate, declaration, declaration.name, context)
                ) {
                    return true
                }
            }
        }
        if (declaration.kind == DeclarationKind.LOCAL) {
            val tableCtor = localDeclarationInitializer(declaration) as? TableConstructorExpression
            if (tableCtor != null && tableCtor.fields.any { staticTableKeyName(it) == "__call" }) {
                return true
            }
        }
        val declared = declaration.declaredType
        if (declared is ClassType && (declared.getAllFields()["__call"] != null || declared.getAllMethods()["__call"] != null)) {
            return true
        }
        if (declared is ModuleType && (declared.fields["__call"] != null || declared.methods["__call"] != null)) {
            return true
        }
        return false
    }

    private fun mergeMetatableCallIntoType(
        targetType: Type,
        callTargetType: Type,
        context: Context
    ): Type {
        val expandedTarget = TypeExpansion.expandForSurface(targetType, context.lexicalScopeId, binder)
        return when (expandedTarget) {
            is TableType -> TableType(
                fields = expandedTarget.fields + ("__call" to callTargetType),
                methods = expandedTarget.methods,
                indexSignature = expandedTarget.indexSignature
            )
            is ModuleType -> {
                val directCallable = (callTargetType as? CallableType)
                    ?.let(callChecker::stripMetamethodSelfParameter)
                    ?: callTargetType
                expandedTarget.copy(fields = expandedTarget.fields + ("__call" to directCallable))
            }
            is ClassType -> expandedTarget.copy(fields = expandedTarget.fields + ("__call" to callTargetType))
            PrimitiveType.TABLE, UnknownType, PrimitiveType.ANY ->
                TableType(fields = mapOf("__call" to callTargetType))
            else -> targetType
        }
    }

    private fun resolveMetatableDeclaration(mtExpr: ExpressionNode, context: Context): BinderDeclaration? {
        val id = mtExpr as? Identifier ?: return null
        if (id.name == context.selfDeclarationName) {
            context.selfDeclarationId?.let { idDecl ->
                binder.declarationIndex.getDeclaration(idDecl)?.let { return it }
            }
        }
        if (id.name == "self") {
            context.selfDeclarationId?.let { idDecl ->
                binder.declarationIndex.getDeclaration(idDecl)?.let { return it }
            }
            val enclosingFn = findAncestorFunction(id) ?: return null
            val member = enclosingFn.identifier as? MemberExpression ?: return null
            if (member.indexer != ":") return null
            val ownerId = member.base as? Identifier ?: return null
            return findVisibleValueDeclaration(ownerId.name, ownerId.range.start, rootContextAt(ownerId))
        }
        var current = findVisibleValueDeclaration(id.name, id.range.start, context) ?: return null
        val visited = hashSetOf(current.id)
        while (current.kind == DeclarationKind.LOCAL) {
            val init = localDeclarationInitializer(current) as? Identifier ?: break
            val initCtx = localInitializerContext(current, init, context)
            val next = findVisibleValueDeclaration(init.name, init.range.start, initCtx) ?: break
            if (!visited.add(next.id)) break
            current = next
        }
        return current
    }

    private fun hasSelfIndexAssignment(declaration: BinderDeclaration, context: Context): Boolean {
        selfIndexedDeclarationCache[declaration.id]?.let { return it }
        val rhs = findAssignedIndexRhs(declaration, context)
        val result = if (rhs is Identifier) {
            val rhsCtx = rootContextAt(rhs)
            val resolvedRhs = findVisibleValueDeclaration(rhs.name, rhs.range.start, rhsCtx)
            resolvedRhs != null && isSameDeclaration(declaration, resolvedRhs)
        } else {
            false
        }
        selfIndexedDeclarationCache[declaration.id] = result
        return result
    }

    private fun findAssignedIndexRhs(declaration: BinderDeclaration, context: Context): ExpressionNode? {
        val bucket = memberAssignmentsByRootName()[declaration.name] ?: return null
        for (candidate in bucket.direct) {
            if (candidate.name != "__index") continue
            if (!isMemberBoundToValueDeclaration(candidate, declaration, declaration.name, context)) continue
            val member = candidate.anchorNode?.safeParent as? MemberExpression ?: continue
            val assignment = member.safeParent as? AssignmentStatement ?: continue
            val targetIdx = assignment.init.indexOf(member)
            if (targetIdx >= 0) {
                return assignment.variables.getOrNull(targetIdx)
            }
        }
        return null
    }

    private fun findMetatableExpressionForDeclaration(declaration: BinderDeclaration): ExpressionNode? {
        if (declaration.kind == DeclarationKind.LOCAL) {
            val init = localDeclarationInitializer(declaration) as? CallExpression
            if (init != null) {
                val base = effectiveLuaCallBase(init)
                val initCtx = rootContextAt(init)
                if (isBuiltinGlobalIdentifier(base, "setmetatable", initCtx)) {
                    effectiveLuaCallArguments(init).getOrNull(1)?.let { return it }
                }
            }
        }
        val calls = setmetatableCallsByTargetName()[declaration.name] ?: return null
        for (call in calls) {
            val args = effectiveLuaCallArguments(call)
            val targetId = args.firstOrNull() as? Identifier ?: continue
            val callCtx = rootContextAt(call)
            if (!isBuiltinGlobalIdentifier(effectiveLuaCallBase(call), "setmetatable", callCtx)) continue
            val resolvedTarget = findVisibleValueDeclaration(targetId.name, targetId.range.start, callCtx) ?: continue
            if (isSameDeclaration(declaration, resolvedTarget)) {
                return args.getOrNull(1)
            }
        }
        return null
    }

    private fun extractDirectIndexIdentifier(mtExpr: ExpressionNode): Identifier? {
        if (mtExpr is TableConstructorExpression) {
            val field = mtExpr.fields.lastOrNull { staticTableKeyName(it) == "__index" }
            return field?.value as? Identifier
        }
        return mtExpr as? Identifier
    }

    private fun mergeMetatableIndexIntoType(
        targetType: Type,
        indexTargetType: Type,
        context: Context
    ): Type {
        val expandedIndex = TypeExpansion.expandForSurface(indexTargetType, context.lexicalScopeId, binder)
        val idxFields: Map<String, Type>
        val idxMethods: Map<String, Type>
        val idxIndexSig: TableType.IndexSignature?

        when (expandedIndex) {
            is TableType -> {
                idxFields = expandedIndex.fields
                idxMethods = expandedIndex.methods
                idxIndexSig = expandedIndex.indexSignature
            }
            is ModuleType -> {
                idxFields = expandedIndex.fields
                idxMethods = expandedIndex.methods
                idxIndexSig = expandedIndex.indexSignature?.let {
                    TableType.IndexSignature(it.keyType, it.valueType)
                }
            }
            is ClassType -> {
                idxFields = expandedIndex.getAllFields()
                idxMethods = expandedIndex.getAllMethods()
                idxIndexSig = null
            }
            is CallableType -> {
                val sig = expandedIndex.callSignatures.firstOrNull() ?: return targetType
                val retType = ValueSequence.of(sig.returnType).typeAt(0)
                if (retType == UnknownType || retType == PrimitiveType.VOID) return targetType
                val keyType = sig.parameters.getOrNull(1)?.type?.takeIf { it != UnknownType } ?: PrimitiveType.ANY
                idxFields = emptyMap()
                idxMethods = emptyMap()
                idxIndexSig = TableType.IndexSignature(keyType = keyType, valueType = retType)
            }
            is JavaInstanceType -> {
                val expandedTarget = TypeExpansion.expandForSurface(targetType, context.lexicalScopeId, binder)
                return if (expandedTarget is TableType &&
                    expandedTarget.fields.isEmpty() &&
                    expandedTarget.methods.isEmpty() &&
                    expandedTarget.indexSignature == null
                ) {
                    expandedIndex
                } else {
                    intersectionTypeOf(targetType, expandedIndex)
                }
            }
            else -> return targetType
        }

        if (idxFields.isEmpty() && idxMethods.isEmpty() && idxIndexSig == null) {
            return targetType
        }

        val expandedTarget = TypeExpansion.expandForSurface(targetType, context.lexicalScopeId, binder)
        return when (expandedTarget) {
            is TableType -> {
                val ownFields = expandedTarget.fields
                val ownMethods = expandedTarget.methods
                val mergedFields = linkedMapOf<String, Type>()
                idxFields.forEach { (k, v) ->
                    if (k != "__index" && k != "__call" && k !in ownFields && k !in ownMethods) {
                        mergedFields[k] = v
                    }
                }
                mergedFields.putAll(ownFields)

                val mergedMethods = linkedMapOf<String, Type>()
                idxMethods.forEach { (k, v) ->
                    if (k != "__index" && k != "__call" && k !in ownMethods && k !in ownFields) {
                        mergedMethods[k] = v
                    }
                }
                mergedMethods.putAll(ownMethods)

                TableType(
                    fields = mergedFields,
                    methods = mergedMethods,
                    indexSignature = expandedTarget.indexSignature ?: idxIndexSig
                )
            }
            is ModuleType -> {
                val ownFields = expandedTarget.fields
                val ownMethods = expandedTarget.methods
                val mergedFields = linkedMapOf<String, Type>()
                idxFields.forEach { (k, v) ->
                    if (k != "__index" && k != "__call" && k !in ownFields && k !in ownMethods) {
                        mergedFields[k] = v
                    }
                }
                mergedFields.putAll(ownFields)

                val mergedMethods = linkedMapOf<String, Type>()
                idxMethods.forEach { (k, v) ->
                    if (k != "__index" && k != "__call" && k !in ownMethods && k !in ownFields) {
                        mergedMethods[k] = v
                    }
                }
                mergedMethods.putAll(ownMethods)

                expandedTarget.copy(
                    fields = mergedFields,
                    methods = mergedMethods,
                    indexSignature = expandedTarget.indexSignature ?: idxIndexSig?.let {
                        ModuleType.IndexSignature(it.keyType, it.valueType)
                    }
                )
            }
            is ClassType -> {
                val ownFields = expandedTarget.fields
                val ownMethods = expandedTarget.methods
                val mergedFields = linkedMapOf<String, Type>()
                idxFields.forEach { (k, v) ->
                    if (k != "__index" && k != "__call" && k !in ownFields && k !in ownMethods) {
                        mergedFields[k] = v
                    }
                }
                mergedFields.putAll(ownFields)

                val mergedMethods = linkedMapOf<String, Type>()
                idxMethods.forEach { (k, v) ->
                    if (k != "__index" && k != "__call" && k !in ownMethods && k !in ownFields) {
                        mergedMethods[k] = v
                    }
                }
                mergedMethods.putAll(ownMethods)

                expandedTarget.copy(fields = mergedFields, methods = mergedMethods)
            }
            PrimitiveType.TABLE, UnknownType, PrimitiveType.ANY -> TableType(
                fields = idxFields.filterKeys { it != "__index" && it != "__call" },
                methods = idxMethods.filterKeys { it != "__index" && it != "__call" },
                indexSignature = idxIndexSig
            )
            else -> targetType
        }
    }

    /**
     * Call-site return specialization for unannotated Lua OOP constructors (`Foo:new("a")`,
     * `Child:new("bob")`, factory functions calling `setmetatable(...)`) and self-dependent
     * instance methods whose default return inferred to `unknown`.
     */
    private fun specializeLuaOopCallReturn(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        declaration: BinderDeclaration?,
        rawReturnType: Type?,
        context: Context
    ): Type? {
        if (activeSpecializedFunctions.size >= MAX_SPECIALIZATION_DEPTH) return null
        val target = resolveSpecializedCallTarget(effectiveBase, declaration, context) ?: return null
        val fn = target.function
        val body = fn.body ?: return null
        if (hasExplicitDeclaredReturnType(target.declaration)) return null

        val flags = functionBodyFlags(fn)
        val usesSetmetatable = (flags and FLAG_USES_SETMETATABLE) != 0
        val usesSelfWithUnknownReturn = (flags and FLAG_USES_SELF) != 0 &&
            target.isColonMethod &&
            (rawReturnType == null || rawReturnType == UnknownType)
        if (!usesSetmetatable && !usesSelfWithUnknownReturn && !target.isMetatableCall) return null
        if (!activeSpecializedFunctions.add(fn)) return null

        return try {
            val callArgs = effectiveLuaCallArguments(node)
            val expandedArgTypes = mutableListOf<Type>()
            callArgumentSequences(callArgs, context).forEach { seq ->
                seq.fixed.forEach { expandedArgTypes += it }
                seq.variadicTail?.let { expandedArgTypes += it }
            }
            val overrides = linkedMapOf<String, Type>()
            val effectiveSelfDeclId: DeclarationId?
            val effectiveSelfDeclName: String
            val argOffset: Int
            val paramStartIndex: Int
            var specializedVarargType: Type = VarargType(UnknownType)

            if (target.isMetatableCall) {
                val receiverExpr = target.receiverExpr
                val receiverType = receiverExpr?.let {
                    luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(it, context))
                } ?: UnknownType
                val receiverDeclId = receiverExpr?.let { resolveMetatableDeclaration(it, context)?.id }
                if (target.isColonMethod) {
                    // Colon-style `function M:__call(...)` has an implicit `self` receiver not in fn.params.
                    overrides["self"] = receiverType
                    effectiveSelfDeclId = receiverDeclId
                    effectiveSelfDeclName = "self"
                    paramStartIndex = 0
                    argOffset = 0
                } else {
                    val firstParam = fn.params.firstOrNull()
                    if (firstParam != null && firstParam.name != "...") {
                        overrides[firstParam.name] = receiverType
                        effectiveSelfDeclId = receiverDeclId
                        effectiveSelfDeclName = firstParam.name
                        paramStartIndex = 1
                        argOffset = 0
                    } else {
                        effectiveSelfDeclId = receiverDeclId
                        effectiveSelfDeclName = "self"
                        paramStartIndex = 0
                        argOffset = 0
                    }
                }
            } else if (target.isColonMethod) {
                effectiveSelfDeclName = "self"
                paramStartIndex = 0
                if (target.receiverExpr != null) {
                    overrides["self"] = luaJavaSupport.hydrateWorkspaceProviderType(
                        evaluateReferenceBaseType(target.receiverExpr, context)
                    )
                    effectiveSelfDeclId = resolveMetatableDeclaration(target.receiverExpr, context)?.id
                    argOffset = 0
                } else {
                    // Dot-style invocation of a colon method: `Foo.new(Foo, "a")`
                    val firstArg = callArgs.firstOrNull()
                    if (firstArg != null) {
                        overrides["self"] = luaJavaSupport.hydrateWorkspaceProviderType(
                            evaluateReferenceBaseType(firstArg, context)
                        )
                        effectiveSelfDeclId = resolveMetatableDeclaration(firstArg, context)?.id
                    } else {
                        effectiveSelfDeclId = null
                    }
                    argOffset = 1
                }
            } else {
                effectiveSelfDeclId = null
                effectiveSelfDeclName = "self"
                paramStartIndex = 0
                argOffset = 0
            }

            val functionScope = binder.scopeGraph.getScope(body)
            val parameterDeclarations = functionScope?.declarationIds.orEmpty()
                .mapNotNull(binder.declarationIndex::getDeclaration)
                .filter { it.kind == DeclarationKind.PARAMETER }
            val declaredSig = (target.declaration?.declaredType as? CallableType)?.callSignatures?.firstOrNull()
            val declaredParamOffset = if (target.isColonMethod && declaredSig?.parameters?.firstOrNull()?.name == "self") 1 else 0
            val documentedParams = target.declaration?.documentation?.resolvedParameterTypes.orEmpty()

            var fixedConsumed = 0
            for (index in paramStartIndex until fn.params.size) {
                val paramNode = fn.params[index]
                if (paramNode.name == "...") {
                    val remaining = expandedArgTypes.drop(fixedConsumed + argOffset)
                        .map(::widenLiteralForParamOverride)
                    specializedVarargType = when (remaining.size) {
                        0 -> PrimitiveType.VOID
                        1 -> remaining[0]
                        else -> MultiReturnType(remaining)
                    }
                    break
                }
                val paramDecl = parameterDeclarations.getOrNull(index)
                val declaredParamType = listOfNotNull(
                    paramDecl?.declaredType,
                    declaredSig?.parameters?.getOrNull(index + declaredParamOffset)?.type,
                    documentedParams[paramNode.name]
                ).firstOrNull { it != UnknownType }
                if (declaredParamType != null) {
                    overrides[paramNode.name] = declaredParamType
                } else {
                    val argType = expandedArgTypes.getOrNull(fixedConsumed + argOffset)
                    if (argType != null && argType != UnknownType) {
                        overrides[paramNode.name] = widenLiteralForParamOverride(argType)
                    }
                }
                fixedConsumed++
            }

            val specializedScopeId = functionScope?.id ?: context.lexicalScopeId
            val specializedContext = Context(
                lexicalScopeId = specializedScopeId,
                localOverrides = overrides,
                varargType = specializedVarargType,
                selfDeclarationId = effectiveSelfDeclId,
                selfDeclarationName = effectiveSelfDeclName
            )
            inferFunctionReturnType(body, specializedContext).takeIf { it != UnknownType }
        } finally {
            activeSpecializedFunctions.remove(fn)
        }
    }

    private data class SpecializedCallTarget(
        val function: FunctionDeclaration,
        val declaration: BinderDeclaration?,
        val receiverExpr: ExpressionNode?,
        val isColonMethod: Boolean,
        val isMetatableCall: Boolean = false
    )

    private fun resolveSpecializedCallTarget(
        effectiveBase: ExpressionNode,
        declaration: BinderDeclaration?,
        context: Context
    ): SpecializedCallTarget? {
        return when (effectiveBase) {
            is MemberExpression -> {
                val receiverExpr = effectiveBase.base
                val methodName = effectiveBase.identifier.name
                val receiverDecl = resolveMetatableDeclaration(receiverExpr, context) ?: return null
                val (fnDecl, memberDecl) = resolveMethodFunctionOnDeclaration(
                    receiverDecl,
                    methodName,
                    context,
                    hashSetOf()
                ) ?: return null
                val isColon = (fnDecl.identifier as? MemberExpression)?.indexer == ":" ||
                    (memberDecl != null && isColonMethodDeclaration(binder, memberDecl))
                SpecializedCallTarget(
                    function = fnDecl,
                    declaration = memberDecl,
                    receiverExpr = if (effectiveBase.indexer == ":") receiverExpr else null,
                    isColonMethod = isColon
                )
            }
            is Identifier -> {
                val decl = declaration ?: findVisibleValueDeclaration(effectiveBase.name, effectiveBase.range.start, context)
                    ?: return null
                val directFn = functionNodeForDeclaration(decl)
                    ?: (if (decl.kind == DeclarationKind.LOCAL) localDeclarationInitializer(decl) as? FunctionDeclaration else null)
                if (directFn != null) {
                    return SpecializedCallTarget(
                        function = directFn,
                        declaration = decl,
                        receiverExpr = null,
                        isColonMethod = isColonMethodDeclaration(binder, decl)
                    )
                }
                val (callFn, callDecl) = resolveMetatableCallFunctionOnDeclaration(decl, context, hashSetOf())
                    ?: return null
                val isColon = (callFn.identifier as? MemberExpression)?.indexer == ":" ||
                    (callDecl != null && isColonMethodDeclaration(binder, callDecl))
                SpecializedCallTarget(
                    function = callFn,
                    declaration = callDecl,
                    receiverExpr = effectiveBase,
                    isColonMethod = isColon,
                    isMetatableCall = true
                )
            }
            else -> null
        }
    }

    private fun resolveMetatableCallFunctionOnDeclaration(
        declaration: BinderDeclaration,
        context: Context,
        visited: MutableSet<DeclarationId>
    ): Pair<FunctionDeclaration, BinderDeclaration?>? {
        if (!visited.add(declaration.id)) return null
        val mtExpr = findMetatableExpressionForDeclaration(declaration)
        if (mtExpr != null) {
            val mtCtx = rootContextAt(mtExpr)
            if (mtExpr is TableConstructorExpression) {
                val field = mtExpr.fields.lastOrNull { staticTableKeyName(it) == "__call" }
                if (field != null) {
                    resolveFunctionFromExpression(field.value, mtCtx, visited)?.let { return it }
                }
            } else {
                val mtDecl = resolveMetatableDeclaration(mtExpr, mtCtx)
                if (mtDecl != null) {
                    resolveMethodFunctionOnDeclaration(mtDecl, "__call", mtCtx, visited)?.let { return it }
                }
            }
        }
        // Fallback: direct `__call` field/method on the table declaration itself.
        return resolveMethodFunctionOnDeclaration(declaration, "__call", context, visited)
    }

    private fun resolveFunctionFromExpression(
        expr: ExpressionNode,
        context: Context,
        visited: MutableSet<DeclarationId>
    ): Pair<FunctionDeclaration, BinderDeclaration?>? {
        return when (expr) {
            is FunctionDeclaration -> expr to null
            is Identifier -> {
                val decl = findVisibleValueDeclaration(expr.name, expr.range.start, context) ?: return null
                if (!visited.add(decl.id)) return null
                val fn = functionNodeForDeclaration(decl)
                    ?: (if (decl.kind == DeclarationKind.LOCAL) localDeclarationInitializer(decl) as? FunctionDeclaration else null)
                fn?.let { it to decl }
            }
            else -> null
        }
    }

    private fun resolveMethodFunctionOnDeclaration(
        declaration: BinderDeclaration,
        methodName: String,
        context: Context,
        visited: MutableSet<DeclarationId>
    ): Pair<FunctionDeclaration, BinderDeclaration?>? {
        if (!visited.add(declaration.id)) return null

        // 1. Direct AST member declarations (`function Foo:new(...)` or `Foo.new = function(...)`).
        val bucket = memberAssignmentsByRootName()[declaration.name]
        if (bucket != null) {
            for (candidate in bucket.direct) {
                if (candidate.name != methodName) continue
                if (!isMemberBoundToValueDeclaration(candidate, declaration, declaration.name, context)) continue
                val fn = functionNodeForDeclaration(candidate)
                    ?: assignedMemberFunctionNode(candidate)
                if (fn != null) {
                    return fn to candidate
                }
            }
        }

        // 2. Inline function field in table constructor (`local Foo = { new = function(...) ... end }`).
        if (declaration.kind == DeclarationKind.LOCAL) {
            val tableCtor = localDeclarationInitializer(declaration) as? TableConstructorExpression
            if (tableCtor != null) {
                val field = tableCtor.fields.lastOrNull { staticTableKeyName(it) == methodName }
                val fn = field?.value as? FunctionDeclaration
                if (fn != null) return fn to null
            }
        }

        // 3. Inherited via metatable `__index` (`setmetatable(Child, { __index = Parent })`).
        val mtExpr = findMetatableExpressionForDeclaration(declaration)
        if (mtExpr != null) {
            val parentId = extractDirectIndexIdentifier(mtExpr)
            if (parentId != null) {
                val parentCtx = rootContextAt(parentId)
                val parentDecl = findVisibleValueDeclaration(parentId.name, parentId.range.start, parentCtx)
                if (parentDecl != null) {
                    resolveMethodFunctionOnDeclaration(parentDecl, methodName, parentCtx, visited)?.let { return it }
                }
            }
        }

        // 4. Instance created by OOP constructor call (`local f = Foo:new(...)` or `local f = Foo(...)`).
        if (declaration.kind == DeclarationKind.LOCAL) {
            val initCall = localDeclarationInitializer(declaration) as? CallExpression
            val initBase = initCall?.let(::effectiveLuaCallBase)
            val ownerId = when (initBase) {
                is MemberExpression -> initBase.takeIf { it.indexer == ":" }?.base as? Identifier
                is Identifier -> initBase
                else -> null
            }
            if (ownerId != null) {
                val ownerCtx = rootContextAt(ownerId)
                val ownerDecl = findVisibleValueDeclaration(ownerId.name, ownerId.range.start, ownerCtx)
                if (ownerDecl != null) {
                    return resolveMethodFunctionOnDeclaration(ownerDecl, methodName, ownerCtx, visited)
                }
            }
        }
        return null
    }

    private fun assignedMemberFunctionNode(candidate: BinderDeclaration): FunctionDeclaration? {
        val member = candidate.anchorNode?.safeParent as? MemberExpression ?: return null
        val assignment = member.safeParent as? AssignmentStatement ?: return null
        val idx = assignment.init.indexOf(member)
        return if (idx >= 0) assignment.variables.getOrNull(idx) as? FunctionDeclaration else null
    }

    private fun hasExplicitDeclaredReturnType(declaration: BinderDeclaration?): Boolean {
        if (declaration == null) return false
        val documented = declaration.documentation?.resolvedReturnTypes.orEmpty()
        if (documented.any { it != UnknownType }) return true
        val declaredRet = (declaration.declaredType as? CallableType)?.callSignatures?.firstOrNull()?.returnType
        return declaredRet != null && declaredRet != UnknownType
    }

    private fun widenLiteralForParamOverride(type: Type): Type = when (type) {
        is LiteralType -> type.baseType
        else -> type
    }

    private fun functionBodyFlags(fn: FunctionDeclaration): Int {
        functionBodyFlagsCache[fn]?.let { return it }
        val body = fn.body ?: return 0
        var flags = 0
        fun scanExpr(expr: ExpressionNode?) {
            when (expr) {
                null -> Unit
                is Identifier -> if (expr.name == "self") flags = flags or FLAG_USES_SELF
                is CallExpression -> {
                    val base = effectiveLuaCallBase(expr)
                    if (base is Identifier && base.name == "setmetatable") {
                        flags = flags or FLAG_USES_SETMETATABLE
                    }
                    scanExpr(expr.base)
                    expr.arguments.forEach(::scanExpr)
                }
                is TableConstructorExpression -> expr.fields.forEach { f ->
                    scanExpr(f.key)
                    scanExpr(f.value)
                }
                is ArrayConstructorExpression -> expr.values.forEach(::scanExpr)
                is BinaryExpression -> {
                    scanExpr(expr.left)
                    scanExpr(expr.right)
                }
                is UnaryExpression -> scanExpr(expr.arg)
                is MemberExpression -> scanExpr(expr.base)
                is IndexExpression -> {
                    scanExpr(expr.base)
                    scanExpr(expr.index)
                }
                else -> Unit
            }
        }
        fun scanBlock(block: BlockNode) {
            for (stmt in block.statements) {
                when (stmt) {
                    is CallStatement -> scanExpr(stmt.expression)
                    is LocalStatement -> stmt.variables.forEach(::scanExpr)
                    is AssignmentStatement -> {
                        stmt.init.forEachIndexed { i, lhs ->
                            if (lhs is MemberExpression &&
                                (lhs.base as? Identifier)?.name == "self" &&
                                lhs.identifier.name == "__index" &&
                                (stmt.variables.getOrNull(i) as? Identifier)?.name == "self"
                            ) {
                                flags = flags or FLAG_HAS_SELF_INDEX_ASSIGN
                            }
                            scanExpr(lhs)
                        }
                        stmt.variables.forEach(::scanExpr)
                    }
                    is IfStatement -> stmt.causes.forEach { clause ->
                        if (clause !is ElseClause) scanExpr(clause.condition)
                        scanBlock(clause.body)
                    }
                    is WhileStatement -> {
                        scanExpr(stmt.condition)
                        scanBlock(stmt.body)
                    }
                    is RepeatStatement -> {
                        scanBlock(stmt.body)
                        scanExpr(stmt.condition)
                    }
                    is DoStatement -> scanBlock(stmt.body)
                    is ForGenericStatement -> {
                        stmt.iterators.forEach(::scanExpr)
                        scanBlock(stmt.body)
                    }
                    is ForNumericStatement -> {
                        scanExpr(stmt.start)
                        scanExpr(stmt.end)
                        scanExpr(stmt.step)
                        scanBlock(stmt.body)
                    }
                    is SwitchStatement -> stmt.causes.forEach { cause ->
                        when (cause) {
                            is CaseCause -> scanBlock(cause.body)
                            is DefaultCause -> scanBlock(cause.body)
                        }
                    }
                    is WhenStatement -> {
                        scanExpr(stmt.condition)
                        (stmt.ifCause as? IfClause)?.let { scanBlock(it.body) }
                        (stmt.elseCause as? IfClause)?.let { scanBlock(it.body) }
                    }
                    else -> Unit
                }
            }
            block.returnStatement?.arguments?.forEach(::scanExpr)
        }
        scanBlock(body)
        functionBodyFlagsCache[fn] = flags
        return flags
    }

    private fun resolveBuiltinPcallCall(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: Context
    ): Type? {
        val isPcall = isBuiltinGlobalIdentifier(effectiveBase, "pcall", context)
        val isXpcall = !isPcall && isBuiltinGlobalIdentifier(effectiveBase, "xpcall", context)
        if (!isPcall && !isXpcall) return null

        val args = effectiveLuaCallArguments(node)
        val fnExpr = args.firstOrNull()
            ?: return MultiReturnType(listOf(PrimitiveType.BOOLEAN, VarargType(PrimitiveType.ANY)))
        val forwardedArgs = if (isPcall) args.drop(1) else args.drop(2)

        // Special case: `pcall(require, "mod")` / `xpcall(require, msgh, "mod")`
        if (isBuiltinGlobalIdentifier(fnExpr, "require", context)) {
            val modName = stringLiteralOf(forwardedArgs.singleOrNull())
            val currentPath = workspaceContext.currentPath
            val resolver = workspaceContext.workspaceResolver
            if (modName != null && currentPath != null && resolver != null) {
                val resolved = resolver.resolveRequire(currentPath, modName, workspaceContext.moduleResolutionPath)
                if (resolved != null) {
                    val modType = if (resolved.provider?.path?.value.orEmpty().endsWith(".aly")) {
                        CustomType("LuaLayoutSpec")
                    } else {
                        resolved.moduleType
                    }
                    return MultiReturnType(listOf(PrimitiveType.BOOLEAN, modType))
                }
            }
        }

        val fnReturn = inferHigherOrderCallReturn(fnExpr, forwardedArgs, context)
        return prependBooleanStatusReturn(fnReturn)
    }

    private fun inferHigherOrderCallReturn(
        fnExpr: ExpressionNode,
        forwardedArgs: List<ExpressionNode>,
        context: Context
    ): Type? {
        val declaration = callableDeclaration(fnExpr, context)
        val fnType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(fnExpr, context))
        val callableResolution = callChecker.resolveCallable(fnType, context.lexicalScopeId, declaration)
        if (!callableResolution.isSuccess) return null

        val isJavaCall = isJavaCallTarget(fnExpr, fnType, context)
        val argumentSequences = callArgumentSequences(forwardedArgs, context)
        val resolution = callChecker.checkCallValues(
            fnType,
            argumentSequences,
            context.lexicalScopeId,
            declaration,
            preResolved = callableResolution,
            isJavaCall = isJavaCall
        )
        val rawReturnType = resolution.returnType
            ?: if (isJavaCall && resolution.failureReason == CallFailureReason.NO_MATCHING_SIGNATURE) {
                callChecker.commonArityCompatibleReturnType(callableResolution, argumentSequences)
            } else {
                null
            }
            ?: fallbackCallableReturnType(callableResolution)
        return rawReturnType?.let(luaJavaSupport::hydrateWorkspaceProviderType)
    }

    private fun fallbackCallableReturnType(callableResolution: CallableResolution): Type? {
        val signatures = callableResolution.signatures
        if (signatures.isEmpty()) return null
        if (signatures.size == 1) return signatures[0].returnType
        val concrete = signatures.map { it.returnType }
            .filter { it != UnknownType && it != PrimitiveType.VOID }
            .distinct()
        return when (concrete.size) {
            0 -> null
            1 -> concrete[0]
            else -> unionTypeOf(concrete)
        }
    }

    private fun prependBooleanStatusReturn(fnReturn: Type?): Type {
        if (fnReturn == null || fnReturn == UnknownType || fnReturn == PrimitiveType.VOID) {
            return MultiReturnType(listOf(PrimitiveType.BOOLEAN, VarargType(PrimitiveType.ANY)))
        }
        val sequence = ValueSequence.of(fnReturn)
        val slots = buildList {
            add(PrimitiveType.BOOLEAN)
            addAll(sequence.fixed)
            sequence.variadicTail?.let { add(VarargType(it)) }
        }
        return if (slots.size == 1) {
            MultiReturnType(listOf(PrimitiveType.BOOLEAN, VarargType(PrimitiveType.ANY)))
        } else {
            MultiReturnType(slots)
        }
    }

    private fun resolveBuiltinTableStdlibCall(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: Context
    ): Type? {
        val helperName = resolveTableStdlibHelperName(effectiveBase, context) ?: return null
        val args = effectiveLuaCallArguments(node)
        val listExpr = args.firstOrNull() ?: return null
        val listType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(listExpr, context))
        return when (helperName) {
            "remove" -> inferTableRemoveReturnType(listType, args, context)
            "unpack" -> inferTableUnpackReturnType(listType, args, context)
            else -> null
        }
    }

    private fun resolveTableStdlibHelperName(base: ExpressionNode, context: Context): String? {
        when (base) {
            is MemberExpression -> {
                if (base.indexer != ".") return null
                val name = base.identifier.name
                if (name != "remove" && name != "unpack") return null
                if (isBuiltinGlobalIdentifier(base.base, "table", context)) return name
                val baseType = evaluateReferenceBaseType(base.base, context).unwrapAliases()
                if (baseType is ModuleType && baseType.moduleName == "table") return name
                return null
            }
            is Identifier -> {
                if (base.name == "unpack" && isBuiltinGlobalIdentifier(base, "unpack", context)) {
                    return "unpack"
                }
                val decl = findVisibleValueDeclaration(base.name, base.range.start, context) ?: return null
                if (decl.kind != DeclarationKind.LOCAL) return null
                val init = localDeclarationInitializer(decl) as? MemberExpression ?: return null
                return resolveTableStdlibHelperName(init, localInitializerContext(decl, init, context))
            }
            else -> return null
        }
    }

    private fun inferTableRemoveReturnType(
        listType: Type,
        args: List<ExpressionNode>,
        context: Context
    ): Type? {
        val expanded = TypeExpansion.expandForSurface(listType, context.lexicalScopeId, binder)
        val posLiteral = args.getOrNull(1)?.let(::staticIntegerLiteralOf)
        return when (expanded) {
            is ArrayType -> unionTypeOf(expanded.elementType, PrimitiveType.NIL)
            is JavaArrayType -> {
                val elem = if (expanded.dimensions > 1) {
                    JavaArrayType(expanded.elementType, expanded.dimensions - 1)
                } else {
                    expanded.elementType
                }
                unionTypeOf(elem, PrimitiveType.NIL)
            }
            is TupleType -> when {
                expanded.elementTypes.isEmpty() -> PrimitiveType.NIL
                posLiteral != null -> expanded.elementTypes.getOrNull(posLiteral - 1)
                    ?.let { unionTypeOf(it, PrimitiveType.NIL) }
                    ?: PrimitiveType.NIL
                args.size == 1 -> unionTypeOf(expanded.elementTypes.last(), PrimitiveType.NIL)
                else -> unionTypeOf(expanded.elementTypes + PrimitiveType.NIL)
            }
            is TableType -> {
                val indexSig = expanded.indexSignature
                if (indexSig != null && indexSig.keyType.isAssignableFrom(PrimitiveType.NUMBER)) {
                    unionTypeOf(indexSig.valueType, PrimitiveType.NIL)
                } else {
                    val intValues = expanded.fields.filterKeys { it.toIntOrNull() != null }.values
                    if (intValues.isNotEmpty()) unionTypeOf(intValues.toList() + PrimitiveType.NIL) else null
                }
            }
            is UnionType -> {
                val arms = expanded.types
                    .filter { it != PrimitiveType.NIL }
                    .mapNotNull { inferTableRemoveReturnType(it, args, context) }
                if (arms.isNotEmpty()) unionTypeOf(arms + PrimitiveType.NIL) else null
            }
            else -> null
        }
    }

    private fun inferTableUnpackReturnType(
        listType: Type,
        args: List<ExpressionNode>,
        context: Context
    ): Type? {
        val expanded = TypeExpansion.expandForSurface(listType, context.lexicalScopeId, binder)
        val startPos = if (args.size >= 2) staticIntegerLiteralOf(args[1]) else 1
        val hasEndArg = args.size >= 3
        val endPos = if (hasEndArg) staticIntegerLiteralOf(args[2]) else null

        fun sliceElements(elements: List<Type>): Type {
            if (elements.isEmpty()) return PrimitiveType.VOID
            if (startPos != null && (!hasEndArg || endPos != null)) {
                val from = (startPos - 1).coerceAtLeast(0)
                val to = (endPos ?: elements.size).coerceAtMost(elements.size)
                if (from >= to) return PrimitiveType.VOID
                val slice = elements.subList(from, to)
                return if (slice.size == 1) slice[0] else MultiReturnType(slice)
            }
            return VarargType(unionTypeOf(elements))
        }

        fun unpackRepeated(elementType: Type): Type {
            if (startPos != null && hasEndArg && endPos != null) {
                val count = endPos - startPos + 1
                if (count <= 0) return PrimitiveType.VOID
                if (count == 1) return elementType
                if (count <= 16) return MultiReturnType(List(count) { elementType })
            }
            return VarargType(elementType)
        }

        return when (expanded) {
            is TupleType -> sliceElements(expanded.elementTypes)
            is ArrayType -> unpackRepeated(expanded.elementType)
            is JavaArrayType -> {
                val elem = if (expanded.dimensions > 1) {
                    JavaArrayType(expanded.elementType, expanded.dimensions - 1)
                } else {
                    expanded.elementType
                }
                unpackRepeated(elem)
            }
            is TableType -> {
                val indexSig = expanded.indexSignature
                if (indexSig != null && indexSig.keyType.isAssignableFrom(PrimitiveType.NUMBER)) {
                    unpackRepeated(indexSig.valueType)
                } else {
                    val contiguous = collectContiguousArrayElements(expanded.fields)
                    if (contiguous.isNotEmpty()) sliceElements(contiguous) else null
                }
            }
            is UnionType -> {
                val arms = expanded.types
                    .filter { it != PrimitiveType.NIL }
                    .mapNotNull { inferTableUnpackReturnType(it, args, context) }
                if (arms.isEmpty()) return null
                val elemTypes = arms.map { arm ->
                    when (val unwrapped = arm.unwrapAliases()) {
                        is VarargType -> unwrapped.elementType
                        is MultiReturnType -> unionTypeOf(unwrapped.types)
                        else -> unwrapped
                    }
                }
                VarargType(unionTypeOf(elemTypes))
            }
            else -> null
        }
    }

    private fun collectContiguousArrayElements(fields: Map<String, Type>): List<Type> {
        val result = mutableListOf<Type>()
        var idx = 1
        while (true) {
            val value = fields[idx.toString()] ?: break
            result += value
            idx++
        }
        return result
    }

    private fun resolveBuiltinRawgetCall(
        node: CallExpression,
        effectiveBase: ExpressionNode,
        context: Context
    ): Type? {
        if (!isBuiltinGlobalIdentifier(effectiveBase, "rawget", context)) return null
        val args = effectiveLuaCallArguments(node)
        if (args.size < 2) return null
        val tableType = luaJavaSupport.hydrateWorkspaceProviderType(evaluateReferenceBaseType(args[0], context))
        if (tableType == UnknownType || tableType == PrimitiveType.ANY || tableType == PrimitiveType.TABLE) {
            return null
        }
        val keyType = evaluate(args[1], context)
        val resolution = memberResolver.resolveIndex(tableType, args[1], keyType, context.lexicalScopeId)
        return resolution.takeIf { it.isSuccess }?.type?.let(luaJavaSupport::hydrateWorkspaceProviderType)
    }

    private fun staticIntegerLiteralOf(node: ExpressionNode): Int? {
        val constant = node as? ConstantNode ?: return null
        return when (constant.constantType) {
            ConstantNode.TYPE.INTERGER -> constant.rawValue.toString().toIntOrNull()
            ConstantNode.TYPE.FLOAT -> constant.rawValue.toString().toDoubleOrNull()?.let { d ->
                d.toInt().takeIf { it.toDouble() == d }
            }
            else -> null
        }
    }

    //endregion

    //region Control-Flow Narrowing & EmmyLua @cast

    private sealed interface NarrowingFact {
        data object Truthy : NarrowingFact
        data object Falsy : NarrowingFact
        data object NonNil : NarrowingFact
        data object IsNil : NarrowingFact
        data class LuaTypeIs(val luaTypeName: String) : NarrowingFact
        data class LuaTypeIsNot(val luaTypeName: String) : NarrowingFact
        data class JavaInstanceOf(val classExpr: ExpressionNode, val positive: Boolean) : NarrowingFact
        data class Cast(val tag: CastTagSyntax, val scopeId: ScopeId, val position: Position) : NarrowingFact
    }

    private sealed interface FlowEffect {
        data class Narrow(val fact: NarrowingFact, val position: Position) : FlowEffect
        data class Reassignment(
            val assignment: AssignmentStatement? = null,
            val targetIndex: Int = -1
        ) : FlowEffect
    }

    private data class IndexedFlowEffect(
        val statementIndex: Int,
        val effect: FlowEffect
    )

    private class BlockFlowIndex(
        val effectsByVar: Map<String, List<IndexedFlowEffect>>,
        val statementIndices: Map<StatementNode, Int>
    )

    private fun buildCastDirectivesByComment(): Map<CommentStatement, List<CastTagSyntax>> {
        var result: MutableMap<CommentStatement, MutableList<CastTagSyntax>>? = null
        for (attachment in binder.commentAttachments.attachments) {
            val tags = attachment.docComment?.tags ?: continue
            var foundAny = false
            for (tag in tags) {
                if (tag is CastTagSyntax) {
                    if (!foundAny) {
                        foundAny = true
                    }
                    val anchorComment = attachment.comments.lastOrNull() ?: break
                    val map = result ?: hashMapOf<CommentStatement, MutableList<CastTagSyntax>>().also { result = it }
                    map.getOrPut(anchorComment) { mutableListOf() }.add(tag)
                }
            }
        }
        return result ?: emptyMap()
    }

    private fun blockFlowIndex(block: BlockNode): BlockFlowIndex {
        blockFlowIndexCache[block]?.let { return it }
        val built = buildBlockFlowIndex(block)
        blockFlowIndexCache[block] = built
        return built
    }

    private fun buildBlockFlowIndex(block: BlockNode): BlockFlowIndex {
        val statements = block.statements
        if (statements.isEmpty()) return EMPTY_BLOCK_FLOW_INDEX

        var effectsByVar: MutableMap<String, MutableList<IndexedFlowEffect>>? = null
        val blockScopeId by lazy {
            binder.scopeGraph.getScope(block)?.id
                ?: binder.positionQueries.getScopeAt(block.range.start)?.id
                ?: rootScopeId
        }
        val hasAnyCasts = castDirectivesByComment.isNotEmpty()

        fun record(varName: String, index: Int, effect: FlowEffect) {
            val map = effectsByVar ?: hashMapOf<String, MutableList<IndexedFlowEffect>>().also { effectsByVar = it }
            map.getOrPut(varName) { mutableListOf() }.add(IndexedFlowEffect(index, effect))
        }

        fun recordConditionForAllVars(condition: ExpressionNode, positive: Boolean, index: Int) {
            val pairs = mutableListOf<Pair<String, NarrowingFact>>()
            extractAllConditionFacts(condition, positive, pairs)
            for ((varName, fact) in pairs) {
                record(varName, index, FlowEffect.Narrow(fact, condition.range.start))
            }
        }

        for (index in statements.indices) {
            val stmt = statements[index]
            when (stmt) {
                is CommentStatement -> if (hasAnyCasts) {
                    val casts = castDirectivesByComment[stmt]
                    if (casts != null) {
                        for (castTag in casts) {
                            val castPos = castTag.range?.start ?: stmt.range.start
                            record(
                                castTag.targetName,
                                index,
                                FlowEffect.Narrow(NarrowingFact.Cast(castTag, blockScopeId, castPos), castPos)
                            )
                        }
                    }
                }

                is CallStatement -> {
                    val call = stmt.expression
                    if (isAssertCallNode(call, blockScopeId)) {
                        effectiveLuaCallArguments(call).firstOrNull()?.let { arg ->
                            recordConditionForAllVars(arg, positive = true, index = index)
                        }
                    }
                }

                is LocalStatement -> {
                    for (rhs in stmt.variables) {
                        if (rhs is CallExpression && isAssertCallNode(rhs, blockScopeId)) {
                            effectiveLuaCallArguments(rhs).firstOrNull()?.let { arg ->
                                recordConditionForAllVars(arg, positive = true, index = index)
                            }
                        }
                    }
                }

                is AssignmentStatement -> {
                    stmt.init.forEachIndexed { lhsIndex, lhs ->
                        if (lhs is Identifier) {
                            record(lhs.name, index, FlowEffect.Reassignment(stmt, lhsIndex))
                        }
                    }
                }

                is IfStatement -> {
                    val hasElse = stmt.causes.any { it is ElseClause }
                    if (!hasElse && stmt.causes.isNotEmpty() && stmt.causes.all { blockAlwaysExits(it.body) }) {
                        // Early-return / diverging guard: every branch exits, so all conditions
                        // are guaranteed false for statements following this `if`.
                        for (clause in stmt.causes) {
                            if (clause !is ElseClause) {
                                recordConditionForAllVars(clause.condition, positive = false, index = index)
                            }
                        }
                    }
                    // Record reassignments from any branch that may fall through.
                    val reassigned = hashSetOf<String>()
                    for (clause in stmt.causes) {
                        if (!blockAlwaysExits(clause.body)) {
                            collectAssignedIdentifiersInBlock(clause.body, reassigned)
                        }
                    }
                    for (name in reassigned) {
                        record(name, index, FlowEffect.Reassignment())
                    }
                }

                is WhileStatement,
                is RepeatStatement,
                is DoStatement,
                is ForGenericStatement,
                is ForNumericStatement,
                is SwitchStatement,
                is WhenStatement -> {
                    val reassigned = hashSetOf<String>()
                    collectAssignedIdentifiersInStatement(stmt, reassigned)
                    for (name in reassigned) {
                        record(name, index, FlowEffect.Reassignment())
                    }
                }

                else -> Unit
            }
        }

        val finalEffects = effectsByVar ?: return EMPTY_BLOCK_FLOW_INDEX
        val indexMap = HashMap<StatementNode, Int>(statements.size * 2)
        for (i in statements.indices) {
            indexMap[statements[i]] = i
        }
        return BlockFlowIndex(finalEffects, indexMap)
    }

    private fun collectAssignedIdentifiersInBlock(block: BlockNode, out: MutableSet<String>) {
        for (stmt in block.statements) {
            collectAssignedIdentifiersInStatement(stmt, out)
        }
    }

    private fun collectAssignedIdentifiersInStatement(stmt: StatementNode, out: MutableSet<String>) {
        when (stmt) {
            is AssignmentStatement -> {
                for (lhs in stmt.init) {
                    if (lhs is Identifier) out += lhs.name
                }
            }
            is IfStatement -> stmt.causes.forEach { collectAssignedIdentifiersInBlock(it.body, out) }
            is WhileStatement -> collectAssignedIdentifiersInBlock(stmt.body, out)
            is RepeatStatement -> collectAssignedIdentifiersInBlock(stmt.body, out)
            is DoStatement -> collectAssignedIdentifiersInBlock(stmt.body, out)
            is ForGenericStatement -> collectAssignedIdentifiersInBlock(stmt.body, out)
            is ForNumericStatement -> collectAssignedIdentifiersInBlock(stmt.body, out)
            is SwitchStatement -> stmt.causes.forEach { cause ->
                when (cause) {
                    is CaseCause -> collectAssignedIdentifiersInBlock(cause.body, out)
                    is DefaultCause -> collectAssignedIdentifiersInBlock(cause.body, out)
                }
            }
            is WhenStatement -> {
                collectAssignedIdentifiersInStatement(stmt.ifCause, out)
                stmt.elseCause?.let { collectAssignedIdentifiersInStatement(it, out) }
            }
            // Do not cross FunctionDeclaration / LambdaDeclaration boundaries.
            else -> Unit
        }
    }

    private fun blockAlwaysExits(block: BlockNode): Boolean {
        if (block.returnStatement != null) return true
        val lastStmt = block.statements.lastOrNull { it !is CommentStatement } ?: return false
        return when (lastStmt) {
            is BreakStatement, is ContinueStatement, is GotoStatement -> true
            is CallStatement -> isErrorCallNode(lastStmt.expression)
            is DoStatement -> blockAlwaysExits(lastStmt.body)
            is IfStatement -> lastStmt.causes.any { it is ElseClause } &&
                lastStmt.causes.all { blockAlwaysExits(it.body) }
            else -> false
        }
    }

    private fun isAssertCallNode(call: CallExpression, scopeId: ScopeId): Boolean {
        val id = effectiveLuaCallBase(call) as? Identifier ?: return false
        if (id.name != "assert") return false
        val decl = findVisibleValueDeclaration("assert", id.range.start, Context(scopeId))
        return decl == null || decl.origin == DeclarationOrigin.BUILTIN
    }

    private fun isErrorCallNode(call: CallExpression): Boolean {
        val id = effectiveLuaCallBase(call) as? Identifier ?: return false
        if (id.name != "error") return false
        val scopeId = binder.positionQueries.getScopeAt(id.range.start)?.id ?: rootScopeId
        val decl = findVisibleValueDeclaration("error", id.range.start, Context(scopeId))
        return decl == null || decl.origin == DeclarationOrigin.BUILTIN
    }

    private data class CollectedFlowState(
        val facts: List<NarrowingFact>,
        val directReassignment: FlowEffect.Reassignment? = null
    )

    private fun applyFlowNarrowing(
        node: Identifier,
        declaration: BinderDeclaration?,
        baseType: Type,
        context: Context
    ): Type {
        if (!activeNarrowingNodes.add(node)) return baseType
        return try {
            var current = baseType
            // Unannotated uninitialized local directly on the LHS of `a, b = fn()` takes its slot type.
            if (declaration != null &&
                declaration.kind == DeclarationKind.LOCAL &&
                declaration.declaredType == null &&
                (current == PrimitiveType.NIL || current == UnknownType)
            ) {
                val parentAssign = node.safeParent as? AssignmentStatement
                val targetIdx = parentAssign?.init?.indexOf(node) ?: -1
                if (parentAssign != null && targetIdx >= 0) {
                    val assignScopeId = binder.positionQueries.getScopeAt(parentAssign.range.start)?.id
                        ?: context.lexicalScopeId
                    val assigned = resolveAssignedValueType(
                        parentAssign.variables,
                        targetIdx,
                        context.copy(lexicalScopeId = assignScopeId)
                    )
                    if (assigned != UnknownType) {
                        return assigned
                    }
                }
            }
            val collected = collectFlowFacts(node, declaration) ?: return current
            val reassignment = collected.directReassignment
            if (reassignment?.assignment != null &&
                reassignment.targetIndex >= 0 &&
                declaration != null &&
                declaration.declaredType == null &&
                (declaration.kind == DeclarationKind.LOCAL || declaration.kind == DeclarationKind.GLOBAL) &&
                reassignment.assignment.init.getOrNull(reassignment.targetIndex) !== declaration.anchorNode
            ) {
                val assignScopeId = binder.positionQueries.getScopeAt(reassignment.assignment.range.start)?.id
                    ?: context.lexicalScopeId
                val assignContext = context.copy(lexicalScopeId = assignScopeId)
                val assigned = resolveAssignedValueType(
                    reassignment.assignment.variables,
                    reassignment.targetIndex,
                    assignContext
                )
                if (assigned != UnknownType &&
                    (assigned != PrimitiveType.NIL || current == PrimitiveType.NIL || current == UnknownType)
                ) {
                    current = if (current == PrimitiveType.NIL || current == UnknownType) {
                        enrichReassignedDeclarationType(declaration, assigned, assignContext)
                    } else {
                        assigned
                    }
                }
            }
            for (fact in collected.facts) {
                current = applyNarrowingFact(current, fact, context)
            }
            current
        } finally {
            activeNarrowingNodes.remove(node)
        }
    }

    private fun enrichReassignedDeclarationType(
        declaration: BinderDeclaration,
        assignedType: Type,
        context: Context
    ): Type {
        if (assignedType !is TableType && assignedType !is ModuleType && assignedType !is ClassType) {
            return assignedType
        }
        if (declaration.id in activeDeclarationDepth) {
            return assignedType
        }
        val myDepth = activeDepth
        val savedMinCycleDepth = currentMinCycleDepth
        currentMinCycleDepth = Int.MAX_VALUE
        activeDeclarationDepth[declaration.id] = myDepth
        activeDepth = myDepth + 1
        return try {
            val withAstMembers = attachVisibleAstMembersToType(declaration, assignedType, context)
            attachSetmetatableIndexMembers(declaration, withAstMembers, context)
        } finally {
            val observed = currentMinCycleDepth
            activeDeclarationDepth.remove(declaration.id)
            activeDepth = myDepth
            val childDepth = myDepth + 1
            if (childDepth < provisionalDeclCacheByDepth.size) {
                provisionalDeclCacheByDepth[childDepth]?.clear()
            }
            currentMinCycleDepth = if (observed < myDepth) {
                minOf(savedMinCycleDepth, observed)
            } else {
                savedMinCycleDepth
            }
        }
    }

    private fun collectFlowFacts(
        node: Identifier,
        declaration: BinderDeclaration?
    ): CollectedFlowState? {
        val varName = node.name
        val declStart = declaration
            ?.takeIf { it.kind == DeclarationKind.LOCAL || it.kind == DeclarationKind.PARAMETER }
            ?.range?.start
        val declBlock = declaration
            ?.takeIf { it.kind == DeclarationKind.LOCAL }
            ?.anchorNode?.safeParent?.safeParent as? BlockNode

        var reversedFacts: MutableList<NarrowingFact>? = null
        var directReassignment: FlowEffect.Reassignment? = null
        fun addFact(fact: NarrowingFact, factPosition: Position) {
            if (declStart != null && comparePositions(factPosition, declStart) < 0) return
            val list = reversedFacts ?: mutableListOf<NarrowingFact>().also { reversedFacts = it }
            list.add(fact)
        }

        fun addConditionFacts(condition: ExpressionNode, positive: Boolean) {
            if (declStart != null && comparePositions(condition.range.start, declStart) < 0) return
            val extracted = mutableListOf<NarrowingFact>()
            extractConditionFactsForVar(condition, varName, positive, extracted)
            if (extracted.isNotEmpty()) {
                val list = reversedFacts ?: mutableListOf<NarrowingFact>().also { reversedFacts = it }
                // Push in reverse so final `.asReversed()` preserves left-to-right condition order.
                for (i in extracted.lastIndex downTo 0) {
                    list.add(extracted[i])
                }
            }
        }

        var child: BaseASTNode = node
        var parent: BaseASTNode? = node.safeParent
        var hops = 0
        var visitedParents: MutableSet<BaseASTNode>? = null
        while (parent != null && parent !== child) {
            hops++
            if (hops > 64) {
                val seen = visitedParents ?: hashSetOf<BaseASTNode>().also { visitedParents = it }
                if (!seen.add(parent)) break
            }
            when (parent) {
                is FunctionDeclaration, is LambdaDeclaration, is ChunkNode -> break

                is BinaryExpression -> {
                    if (child === parent.right) {
                        val left = parent.left
                        if (left != null) {
                            when (parent.operator) {
                                ExpressionOperator.AND -> addConditionFacts(left, positive = true)
                                ExpressionOperator.OR -> addConditionFacts(left, positive = false)
                                else -> Unit
                            }
                        }
                    }
                }

                is IfClause -> {
                    if (child === parent.body) {
                        if (parent !is ElseClause) {
                            addConditionFacts(parent.condition, positive = true)
                        }
                        val ifStmt = parent.safeParent as? IfStatement
                        if (ifStmt != null) {
                            val clauseIdx = ifStmt.causes.indexOf(parent)
                            for (i in (clauseIdx - 1) downTo 0) {
                                val prev = ifStmt.causes[i]
                                if (prev !is ElseClause) {
                                    addConditionFacts(prev.condition, positive = false)
                                }
                            }
                        }
                    }
                }

                is WhileStatement -> {
                    if (child === parent.body) {
                        addConditionFacts(parent.condition, positive = true)
                    }
                }

                is WhenStatement -> {
                    if (child === parent.ifCause) {
                        addConditionFacts(parent.condition, positive = true)
                    } else if (child === parent.elseCause) {
                        addConditionFacts(parent.condition, positive = false)
                    }
                }

                is BlockNode -> {
                    val blockIndex = blockFlowIndex(parent)
                    val varEffects = blockIndex.effectsByVar[varName]
                    var stoppedByReassignment = false
                    if (varEffects != null) {
                        val stmtIdx = when {
                            child === parent.returnStatement -> parent.statements.size
                            child is StatementNode -> blockIndex.statementIndices[child] ?: -1
                            else -> -1
                        }
                        for (i in varEffects.lastIndex downTo 0) {
                            val entry = varEffects[i]
                            if (entry.statementIndex >= stmtIdx) continue
                            when (val eff = entry.effect) {
                                is FlowEffect.Reassignment -> {
                                    if (eff.assignment != null &&
                                        eff.assignment.init.getOrNull(eff.targetIndex) !== declaration?.anchorNode &&
                                        (declStart == null || comparePositions(eff.assignment.range.start, declStart) >= 0)
                                    ) {
                                        directReassignment = eff
                                    }
                                    stoppedByReassignment = true
                                    break
                                }
                                is FlowEffect.Narrow -> addFact(eff.fact, eff.position)
                            }
                        }
                    }
                    if (stoppedByReassignment) break
                    if (declBlock != null && parent === declBlock) break
                }
            }
            child = parent
            parent = parent.safeParent
        }

        if (reversedFacts == null && directReassignment == null) return null
        return CollectedFlowState(
            facts = reversedFacts?.asReversed().orEmpty(),
            directReassignment = directReassignment
        )
    }

    private fun extractConditionFactsForVar(
        condition: ExpressionNode,
        targetVar: String,
        positive: Boolean,
        out: MutableList<NarrowingFact>
    ) {
        when (condition) {
            is Identifier -> {
                if (condition.name == targetVar) {
                    out += if (positive) NarrowingFact.Truthy else NarrowingFact.Falsy
                }
            }

            is UnaryExpression -> {
                if (condition.operator == ExpressionOperator.NOT) {
                    extractConditionFactsForVar(condition.arg, targetVar, !positive, out)
                }
            }

            is BinaryExpression -> {
                val left = condition.left ?: return
                val right = condition.right ?: return
                when (condition.operator) {
                    ExpressionOperator.AND -> if (positive) {
                        extractConditionFactsForVar(left, targetVar, true, out)
                        extractConditionFactsForVar(right, targetVar, true, out)
                    }
                    ExpressionOperator.OR -> if (!positive) {
                        extractConditionFactsForVar(left, targetVar, false, out)
                        extractConditionFactsForVar(right, targetVar, false, out)
                    }
                    ExpressionOperator.EQ, ExpressionOperator.NE -> {
                        val isEquality = condition.operator == ExpressionOperator.EQ
                        val effectiveEq = if (positive) isEquality else !isEquality
                        // `x == nil` / `nil == x` / `x ~= nil` / `nil ~= x`
                        val nilCheckVar = matchNilComparisonVar(left, right)
                        if (nilCheckVar == targetVar) {
                            out += if (effectiveEq) NarrowingFact.IsNil else NarrowingFact.NonNil
                            return
                        }
                        // `type(x) == "string"` / `"string" == type(x)` / `type(x) ~= "string"`
                        matchTypeOfComparison(left, right)?.let { (varName, luaType) ->
                            if (varName == targetVar) {
                                out += if (effectiveEq) {
                                    NarrowingFact.LuaTypeIs(luaType)
                                } else {
                                    NarrowingFact.LuaTypeIsNot(luaType)
                                }
                            }
                        }
                    }
                    else -> Unit
                }
            }

            is CallExpression -> {
                matchInstanceOfCall(condition)?.let { (varName, classExpr) ->
                    if (varName == targetVar) {
                        out += NarrowingFact.JavaInstanceOf(classExpr, positive)
                    }
                }
            }

            else -> Unit
        }
    }

    private fun extractAllConditionFacts(
        condition: ExpressionNode,
        positive: Boolean,
        out: MutableList<Pair<String, NarrowingFact>>
    ) {
        when (condition) {
            is Identifier -> {
                out += condition.name to (if (positive) NarrowingFact.Truthy else NarrowingFact.Falsy)
            }

            is UnaryExpression -> {
                if (condition.operator == ExpressionOperator.NOT) {
                    extractAllConditionFacts(condition.arg, !positive, out)
                }
            }

            is BinaryExpression -> {
                val left = condition.left ?: return
                val right = condition.right ?: return
                when (condition.operator) {
                    ExpressionOperator.AND -> if (positive) {
                        extractAllConditionFacts(left, true, out)
                        extractAllConditionFacts(right, true, out)
                    }
                    ExpressionOperator.OR -> if (!positive) {
                        extractAllConditionFacts(left, false, out)
                        extractAllConditionFacts(right, false, out)
                    }
                    ExpressionOperator.EQ, ExpressionOperator.NE -> {
                        val isEquality = condition.operator == ExpressionOperator.EQ
                        val effectiveEq = if (positive) isEquality else !isEquality
                        matchNilComparisonVar(left, right)?.let { varName ->
                            out += varName to (if (effectiveEq) NarrowingFact.IsNil else NarrowingFact.NonNil)
                            return
                        }
                        matchTypeOfComparison(left, right)?.let { (varName, luaType) ->
                            out += varName to (
                                if (effectiveEq) NarrowingFact.LuaTypeIs(luaType)
                                else NarrowingFact.LuaTypeIsNot(luaType)
                                )
                        }
                    }
                    else -> Unit
                }
            }

            is CallExpression -> {
                matchInstanceOfCall(condition)?.let { (varName, classExpr) ->
                    out += varName to NarrowingFact.JavaInstanceOf(classExpr, positive)
                }
            }

            else -> Unit
        }
    }

    private fun matchNilComparisonVar(left: ExpressionNode, right: ExpressionNode): String? {
        if (left is Identifier && right is ConstantNode && right.constantType == ConstantNode.TYPE.NIL) {
            return left.name
        }
        if (right is Identifier && left is ConstantNode && left.constantType == ConstantNode.TYPE.NIL) {
            return right.name
        }
        return null
    }

    private fun matchTypeOfComparison(left: ExpressionNode, right: ExpressionNode): Pair<String, String>? {
        val (call, strNode) = when {
            left is CallExpression && right is ConstantNode -> left to right
            right is CallExpression && left is ConstantNode -> right to left
            else -> return null
        }
        val luaTypeName = stringLiteralOf(strNode)?.takeIf { it in LUA_TYPE_TAGS } ?: return null
        val base = effectiveLuaCallBase(call) as? Identifier ?: return null
        if (base.name != "type") return null
        val scopeId = binder.positionQueries.getScopeAt(base.range.start)?.id ?: rootScopeId
        val decl = findVisibleValueDeclaration("type", base.range.start, Context(scopeId))
        if (decl != null && decl.origin != DeclarationOrigin.BUILTIN) return null
        val argId = effectiveLuaCallArguments(call).singleOrNull() as? Identifier ?: return null
        return argId.name to luaTypeName
    }

    private fun matchInstanceOfCall(call: CallExpression): Pair<String, ExpressionNode>? {
        val args = effectiveLuaCallArguments(call)
        if (args.size != 2) return null
        val targetId = args[0] as? Identifier ?: return null
        val base = effectiveLuaCallBase(call)
        val callScopeId = binder.positionQueries.getScopeAt(call.range.start)?.id ?: rootScopeId
        if (!luaJavaSupport.isLuaJavaInstanceOfBase(base, Context(callScopeId))) return null
        return targetId.name to args[1]
    }

    private fun applyNarrowingFact(
        current: Type,
        fact: NarrowingFact,
        context: Context
    ): Type = when (fact) {
        NarrowingFact.Truthy -> narrowTruthy(current)
        NarrowingFact.Falsy -> narrowFalsy(current)
        NarrowingFact.NonNil -> narrowNonNil(current)
        NarrowingFact.IsNil -> PrimitiveType.NIL
        is NarrowingFact.LuaTypeIs -> narrowLuaTypeIs(current, fact.luaTypeName)
        is NarrowingFact.LuaTypeIsNot -> narrowLuaTypeIsNot(current, fact.luaTypeName)
        is NarrowingFact.JavaInstanceOf -> narrowJavaInstanceOf(current, fact.classExpr, fact.positive)
        is NarrowingFact.Cast -> applyCastTag(current, fact.tag, fact.scopeId, fact.position, context)
    }

    private fun narrowTruthy(type: Type): Type {
        val truthy = truthySubsetOf(type)
        return if (truthy.isEmpty()) type else unionTypeOf(truthy)
    }

    private fun narrowFalsy(type: Type): Type {
        val falsy = falsySubsetOf(type)
        return if (falsy.isEmpty()) type else unionTypeOf(falsy)
    }

    private fun narrowNonNil(type: Type): Type = when (val unwrapped = type.unwrapAliases()) {
        PrimitiveType.NIL -> type
        is UnionType -> {
            val remaining = unwrapped.types.filter { it.unwrapAliases() != PrimitiveType.NIL }
            if (remaining.isEmpty()) type else unionTypeOf(remaining)
        }
        else -> type
    }

    private fun narrowLuaTypeIs(type: Type, luaTypeName: String): Type {
        val fallback = luaPrimitiveForTypeTag(luaTypeName)
        val unwrapped = type.unwrapAliases()
        if (unwrapped == UnknownType || unwrapped == PrimitiveType.UNKNOWN ||
            unwrapped == PrimitiveType.ANY || unwrapped is TypeParameterType
        ) {
            return fallback
        }
        val candidates = if (unwrapped is UnionType) unwrapped.types.toList() else listOf(type)
        val matching = candidates.filter { matchesLuaTypeTag(it, luaTypeName) }
        return if (matching.isNotEmpty()) unionTypeOf(matching) else fallback
    }

    private fun narrowLuaTypeIsNot(type: Type, luaTypeName: String): Type {
        val unwrapped = type.unwrapAliases()
        if (unwrapped !is UnionType) return type
        val remaining = unwrapped.types.filterNot { matchesLuaTypeTag(it, luaTypeName) }
        return if (remaining.isEmpty()) type else unionTypeOf(remaining)
    }

    private fun matchesLuaTypeTag(type: Type, luaTypeName: String): Boolean {
        val unwrapped = type.unwrapAliases()
        return when (luaTypeName) {
            "string" -> unwrapped == PrimitiveType.STRING ||
                (unwrapped is LiteralType && unwrapped.baseType == PrimitiveType.STRING) ||
                (unwrapped is JavaInstanceType && unwrapped.javaName.binaryName == "java.lang.String")
            "number" -> unwrapped == PrimitiveType.NUMBER ||
                (unwrapped is LiteralType && unwrapped.baseType == PrimitiveType.NUMBER) ||
                (unwrapped is JavaPrimitiveType &&
                    unwrapped.kind != JavaPrimitiveType.Kind.BOOLEAN &&
                    unwrapped.kind != JavaPrimitiveType.Kind.VOID)
            "boolean" -> unwrapped == PrimitiveType.BOOLEAN ||
                (unwrapped is LiteralType && unwrapped.baseType == PrimitiveType.BOOLEAN) ||
                (unwrapped is JavaPrimitiveType && unwrapped.kind == JavaPrimitiveType.Kind.BOOLEAN)
            "table" -> unwrapped == PrimitiveType.TABLE ||
                unwrapped is TableType ||
                unwrapped is ArrayType ||
                unwrapped is TupleType ||
                unwrapped is ClassType ||
                unwrapped is ModuleType
            "function" -> unwrapped == PrimitiveType.FUNCTION || unwrapped is CallableType
            "thread" -> unwrapped == PrimitiveType.THREAD
            "userdata" -> unwrapped == PrimitiveType.USERDATA ||
                unwrapped is JavaInstanceType ||
                unwrapped is JavaClassType ||
                unwrapped is JavaArrayType
            "nil" -> unwrapped == PrimitiveType.NIL
            else -> false
        }
    }

    private fun luaPrimitiveForTypeTag(luaTypeName: String): Type = when (luaTypeName) {
        "string" -> PrimitiveType.STRING
        "number" -> PrimitiveType.NUMBER
        "boolean" -> PrimitiveType.BOOLEAN
        "table" -> PrimitiveType.TABLE
        "function" -> PrimitiveType.FUNCTION
        "thread" -> PrimitiveType.THREAD
        "userdata" -> PrimitiveType.USERDATA
        "nil" -> PrimitiveType.NIL
        else -> UnknownType
    }

    private fun narrowJavaInstanceOf(
        current: Type,
        classExpr: ExpressionNode,
        positive: Boolean
    ): Type {
        val condScopeId = binder.positionQueries.getScopeAt(classExpr.range.start)?.id ?: rootScopeId
        val targetType = luaJavaSupport.resolveInstanceOfTargetType(classExpr, Context(condScopeId))
            ?: return current
        return if (positive) {
            targetType
        } else {
            val unwrapped = current.unwrapAliases()
            if (unwrapped is UnionType) subtractType(current, targetType) else current
        }
    }

    private fun applyCastTag(
        current: Type,
        tag: CastTagSyntax,
        scopeId: ScopeId,
        position: Position,
        context: Context
    ): Type {
        val rawTypeText = tag.typeText
            ?: if (tag.description.trimStart().startsWith("?")) "nil" else return current
        val resolvedType = resolveCastTypeText(rawTypeText, scopeId, position, context) ?: return current
        return when (tag.mode) {
            CastMode.REPLACE -> resolvedType
            CastMode.ADD -> unionTypeOf(current, resolvedType)
            CastMode.REMOVE -> subtractType(current, resolvedType)
        }
    }

    private fun resolveCastTypeText(
        typeText: String,
        scopeId: ScopeId,
        position: Position,
        context: Context
    ): Type? {
        val trimmed = typeText.trim()
        if (trimmed.isEmpty()) return null
        val syntax = TypeSyntaxParser.parseOrNull(trimmed) ?: NamedTypeSyntax(trimmed)
        return resolveCastTypeSyntax(syntax, scopeId, position, context)
    }

    private fun resolveCastTypeSyntax(
        syntax: TypeSyntax,
        scopeId: ScopeId,
        position: Position,
        context: Context
    ): Type = when (syntax) {
        is NamedTypeSyntax -> resolveCastNamedType(syntax.name, scopeId, position, context)
        is LiteralTypeSyntax -> resolveCastLiteralType(syntax.value)
        is UnionTypeSyntax -> unionTypeOf(syntax.options.map { resolveCastTypeSyntax(it, scopeId, position, context) })
        is IntersectionTypeSyntax -> intersectionTypeOf(syntax.types.map { resolveCastTypeSyntax(it, scopeId, position, context) })
        is NullableTypeSyntax -> unionTypeOf(resolveCastTypeSyntax(syntax.innerType, scopeId, position, context), PrimitiveType.NIL)
        is ArrayTypeSyntax -> ArrayType(resolveCastTypeSyntax(syntax.elementType, scopeId, position, context))
        is TupleTypeSyntax -> TupleType(syntax.elements.map { resolveCastTypeSyntax(it, scopeId, position, context) })
        is VarargTypeSyntax -> VarargType(resolveCastTypeSyntax(syntax.elementType, scopeId, position, context))
        is IndexTableTypeSyntax -> TableType(
            indexSignature = TableType.IndexSignature(
                keyType = resolveCastTypeSyntax(syntax.keyType, scopeId, position, context),
                valueType = resolveCastTypeSyntax(syntax.valueType, scopeId, position, context)
            )
        )
        is GenericTypeSyntax -> {
            val baseName = (syntax.baseType as? NamedTypeSyntax)?.name
                ?: resolveCastTypeSyntax(syntax.baseType, scopeId, position, context).displayName
            val args = syntax.arguments.map { resolveCastTypeSyntax(it, scopeId, position, context) }
            when {
                baseName == "table" && args.size == 2 ->
                    TableType(indexSignature = TableType.IndexSignature(args[0], args[1]))
                baseName == "JavaArray" && args.size == 1 ->
                    JavaArrayType(args.single())
                else -> {
                    val baseJava = luaJavaSupport.resolveJavaInstanceByName(baseName) as? JavaInstanceType
                    if (baseJava != null) {
                        baseJava.copy(typeArguments = args)
                    } else {
                        luaJavaSupport.hydrateWorkspaceProviderType(AppliedType(baseName, args))
                    }
                }
            }
        }
        is ObjectTypeSyntax -> {
            val fields = linkedMapOf<String, Type>()
            syntax.fields.forEach { field ->
                val fieldName = when (val fn = field.name) {
                    is IdentifierObjectFieldNameSyntax -> fn.value
                    is QuotedObjectFieldNameSyntax -> fn.literal.removeSurrounding("\"").removeSurrounding("'")
                }
                val valueType = resolveCastTypeSyntax(field.type, scopeId, position, context)
                fields[fieldName] = if (field.optional) unionTypeOf(valueType, PrimitiveType.NIL) else valueType
            }
            val firstIndexer = syntax.indexers.firstOrNull()?.let { idx ->
                TableType.IndexSignature(
                    keyType = resolveCastTypeSyntax(idx.keyType, scopeId, position, context),
                    valueType = resolveCastTypeSyntax(idx.valueType, scopeId, position, context)
                )
            }
            TableType(fields = fields, indexSignature = firstIndexer)
        }
        is FunctionTypeSyntax -> FunctionType(
            parameters = syntax.parameters.map { p ->
                val base = resolveCastTypeSyntax(p.type, scopeId, position, context)
                FunctionParameter(
                    name = p.name ?: if (p.vararg) "..." else "_",
                    type = if (p.vararg) VarargType(base) else base,
                    optional = p.optional,
                    vararg = p.vararg
                )
            },
            returnType = resolveCastTypeSyntax(syntax.returnType, scopeId, position, context)
        )
        else -> UnknownType
    }

    private fun resolveCastNamedType(
        name: String,
        scopeId: ScopeId,
        position: Position,
        context: Context
    ): Type {
        castPrimitiveTypeFor(name)?.let { return it }
        val typeScope = binder.typeScopeGraph.getLexicalScope(scopeId)
        if (typeScope != null) {
            val typeDecl = TypeResolutionContext.forLexicalScope(scopeId, binder).resolveTypeReference(name)
            typeDecl?.declaredType?.let { return luaJavaSupport.hydrateWorkspaceProviderType(it) }
        }
        luaJavaSupport.resolveJavaInstanceByName(name)?.let { return it }
        // Support `local TextView = luajava.bindClass("android.widget.TextView")` followed by `---@cast v TextView`
        val valueDecl = findVisibleValueDeclaration(name, position, context.copy(lexicalScopeId = scopeId))
        if (valueDecl != null && valueDecl.kind == DeclarationKind.LOCAL) {
            val valueType = luaJavaSupport.hydrateWorkspaceProviderType(typeOfDeclaration(valueDecl, Context(scopeId)))
            when (valueType) {
                is ModuleType -> valueType.javaInstanceSurface()
                    ?.let(luaJavaSupport::hydrateLuaJavaProviderType)
                    ?.let { return it }
                is JavaClassType -> return luaJavaSupport.hydrateLuaJavaProviderType(JavaInstanceType(valueType))
                else -> Unit
            }
        }
        return luaJavaSupport.hydrateWorkspaceProviderType(CustomType(name))
    }

    private fun castPrimitiveTypeFor(name: String): Type? = when (name) {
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

    private fun resolveCastLiteralType(value: String): Type {
        val normalized = value.trim()
        return when {
            normalized == "true" -> TRUE_LITERAL
            normalized == "false" -> FALSE_LITERAL
            normalized == "nil" -> PrimitiveType.NIL
            normalized.startsWith("\"") || normalized.startsWith("'") ->
                LiteralType(normalized.removeSurrounding("\"").removeSurrounding("'"), PrimitiveType.STRING)
            normalized.contains('.') -> LiteralType(normalized.toDoubleOrNull() ?: normalized, PrimitiveType.NUMBER)
            else -> LiteralType(normalized.toLongOrNull() ?: normalized, PrimitiveType.NUMBER)
        }
    }

    private fun subtractType(base: Type, toRemove: Type): Type {
        val unwrappedBase = base.unwrapAliases()
        val unwrappedRemove = toRemove.unwrapAliases()
        val removeMembers: Set<Type> = if (unwrappedRemove is UnionType) {
            unwrappedRemove.types
        } else {
            setOf(unwrappedRemove)
        }

        fun matchesRemoval(candidate: Type, target: Type): Boolean {
            val c = candidate.unwrapAliases()
            val t = target.unwrapAliases()
            if (c == t) return true
            return when (t) {
                PrimitiveType.NIL -> c == PrimitiveType.NIL
                PrimitiveType.BOOLEAN -> c == PrimitiveType.BOOLEAN ||
                    (c is LiteralType && c.baseType == PrimitiveType.BOOLEAN) ||
                    (c is JavaPrimitiveType && c.kind == JavaPrimitiveType.Kind.BOOLEAN)
                PrimitiveType.STRING -> c == PrimitiveType.STRING ||
                    (c is LiteralType && c.baseType == PrimitiveType.STRING)
                PrimitiveType.NUMBER -> c == PrimitiveType.NUMBER ||
                    (c is LiteralType && c.baseType == PrimitiveType.NUMBER) ||
                    (c is JavaPrimitiveType &&
                        c.kind != JavaPrimitiveType.Kind.BOOLEAN &&
                        c.kind != JavaPrimitiveType.Kind.VOID)
                PrimitiveType.TABLE -> c == PrimitiveType.TABLE ||
                    c is TableType || c is ArrayType || c is TupleType
                PrimitiveType.FUNCTION -> c == PrimitiveType.FUNCTION || c is CallableType
                is JavaInstanceType -> c is JavaInstanceType && c.javaName.binaryName == t.javaName.binaryName
                is ClassType -> c is ClassType && c.name == t.name
                else -> false
            }
        }

        fun subtractFromMember(member: Type): List<Type> {
            val m = member.unwrapAliases()
            if (removeMembers.any { matchesRemoval(m, it) }) {
                return emptyList()
            }
            if (m == PrimitiveType.BOOLEAN) {
                val removesFalse = removeMembers.any {
                    it is LiteralType && it.baseType == PrimitiveType.BOOLEAN && it.value == false
                }
                val removesTrue = removeMembers.any {
                    it is LiteralType && it.baseType == PrimitiveType.BOOLEAN && it.value == true
                }
                if (removesFalse && !removesTrue) return listOf(TRUE_LITERAL)
                if (removesTrue && !removesFalse) return listOf(FALSE_LITERAL)
                if (removesFalse && removesTrue) return emptyList()
            }
            return listOf(member)
        }

        val remaining = when (unwrappedBase) {
            is UnionType -> unwrappedBase.types.flatMap(::subtractFromMember)
            else -> subtractFromMember(base)
        }
        return if (remaining.isEmpty()) base else unionTypeOf(remaining)
    }

    //endregion

    private companion object {
        val DECLARED_TYPE_UNAVAILABLE_KINDS = setOf(
            DeclarationKind.FUNCTION,
            DeclarationKind.GLOBAL,
            DeclarationKind.METHOD,
            DeclarationKind.FIELD
        )

        val NO_LUAJAVA_HELPER = Any()
        val MISSING_WORKSPACE_LOOKUP = Any()
        val FALSE_LITERAL = LiteralType(false, PrimitiveType.BOOLEAN)
        val TRUE_LITERAL = LiteralType(true, PrimitiveType.BOOLEAN)
        val EMPTY_BLOCK_FLOW_INDEX = BlockFlowIndex(emptyMap(), emptyMap())
        val LUA_TYPE_TAGS = setOf("string", "number", "boolean", "table", "function", "thread", "userdata", "nil")
        const val FLAG_USES_SETMETATABLE = 1
        const val FLAG_USES_SELF = 2
        const val FLAG_HAS_SELF_INDEX_ASSIGN = 4
        const val MAX_SPECIALIZATION_DEPTH = 4
    }
}
