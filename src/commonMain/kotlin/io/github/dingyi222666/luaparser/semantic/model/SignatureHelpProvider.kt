package io.github.dingyi222666.luaparser.semantic.model

import io.github.dingyi222666.luaparser.parser.compactCallBase
import io.github.dingyi222666.luaparser.parser.compactCallArguments

import io.github.dingyi222666.luaparser.parser.ast.node.AssignmentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.BlockNode
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.parser.ast.node.ReturnStatement
import io.github.dingyi222666.luaparser.semantic.api.ParameterInformation
import io.github.dingyi222666.luaparser.semantic.api.SignatureHelp
import io.github.dingyi222666.luaparser.semantic.api.SignatureInformation
import io.github.dingyi222666.luaparser.semantic.SemanticWorkspaceContext
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.ScopeId
import io.github.dingyi222666.luaparser.semantic.binder.comparePositions
import io.github.dingyi222666.luaparser.semantic.binder.positionLt
import io.github.dingyi222666.luaparser.semantic.binder.positionLte
import io.github.dingyi222666.luaparser.semantic.binder.rangeContains
import io.github.dingyi222666.luaparser.semantic.checker.CallChecker
import io.github.dingyi222666.luaparser.semantic.checker.CallResolution
import io.github.dingyi222666.luaparser.semantic.checker.ExpressionTypeEvaluator
import io.github.dingyi222666.luaparser.semantic.checker.hydrateJavaProviderType
import io.github.dingyi222666.luaparser.semantic.types.model.AliasType
import io.github.dingyi222666.luaparser.semantic.types.model.IntersectionType
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.AppliedType
import io.github.dingyi222666.luaparser.semantic.types.model.TypeParameterType
import io.github.dingyi222666.luaparser.semantic.types.model.CallableType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.OverloadedFunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.VarargType
import io.github.dingyi222666.luaparser.semantic.types.model.callableSummary

internal class SignatureHelpProvider(
    private val binder: BinderPassResult,
    private val nodePositionIndex: NodePositionIndex,
    private val evaluator: ExpressionTypeEvaluator,
    private val workspaceContext: SemanticWorkspaceContext = SemanticWorkspaceContext()
) {
    private val callChecker = CallChecker(binder)
    private val importTargetCache = hashMapOf<String, Any>()
    private val memoizedResolveImportTarget: ((String) -> io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol?)? =
        workspaceContext.resolveImportTarget?.let { resolver ->
            { target: String ->
                val cached = importTargetCache[target]
                if (cached != null) {
                    if (cached === MISSING_TARGET) null
                    else cached as io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol
                } else {
                    val resolved = resolver(target)
                    importTargetCache[target] = resolved ?: MISSING_TARGET
                    resolved
                }
            }
        }

    private data class ResolvedCallPresentation(
        val signatures: List<SignatureInformation>,
        val resolutionSignatures: List<FunctionType>,
        val activeSignature: Int
    )

    // Immutable per-model cache of CallExpression -> presentation signatures & activeSignature.
    // Only activeParameter depends on cursor position within the call's argument region.
    private val callPresentationCache = hashMapOf<CallExpression, Any>()

    fun getSignatureHelpAt(position: Position): SignatureHelp? {
        val call = enclosingCallExpression(position) ?: return null
        if (!isWithinCallArguments(call, position)) {
            return null
        }
        val presentation = resolveCallPresentation(call) ?: return null
        val activeParameter = activeParameterIndex(call, position)
        return SignatureHelp(
            signatures = presentation.signatures,
            activeSignature = presentation.activeSignature,
            activeParameter = clampActiveParameter(
                presentation.resolutionSignatures.getOrNull(presentation.activeSignature),
                activeParameter
            )
        )
    }

    private fun resolveCallPresentation(call: CallExpression): ResolvedCallPresentation? {
        val cached = callPresentationCache[call]
        if (cached != null) {
            return if (cached === NO_PRESENTATION) null else cached as ResolvedCallPresentation
        }
        val computed = computeCallPresentation(call)
        callPresentationCache[call] = computed ?: NO_PRESENTATION
        return computed
    }

    private fun computeCallPresentation(call: CallExpression): ResolvedCallPresentation? {
        val lexicalScopeId = binder.positionQueries.getScopeAt(call.range.start)?.id ?: binder.scopeGraph.rootScope.id
        val callableBase = callableBase(call)
        val declaration = evaluator.callableDeclarationAt(callableBase)
        val (callableType, callableResolution) = resolveCallableType(callableBase, lexicalScopeId, declaration)
            ?: return null
        // Rank with CallChecker using the pre-resolved CallableResolution so we never
        // re-hydrate or re-deduplicate overload sets 2-3x per call site.
        val argumentTypes = argumentTypesForResolution(call, lexicalScopeId)
        val callResolution = resolveCallForPresentation(
            callableType,
            argumentTypes,
            lexicalScopeId,
            declaration,
            callableResolution
        )
        val resolutionSignatures = callResolution.callableResolution?.signatures.orEmpty()
        if (resolutionSignatures.isEmpty()) {
            return null
        }

        val methodName = callableMethodName(callableBase)
        val signatures = resolutionSignatures.map { signature ->
            SignatureInformation(
                label = signatureHelpLabel(signature, methodName),
                parameters = signature.parameters.map { ParameterInformation(parameterLabel(it)) }
            )
        }
        val activeSignature = selectActiveSignatureIndex(resolutionSignatures, callResolution)
            .coerceIn(0, signatures.lastIndex)
        return ResolvedCallPresentation(
            signatures = signatures,
            resolutionSignatures = resolutionSignatures,
            activeSignature = activeSignature
        )
    }

    fun getCallableHoverAt(position: Position): CallableHoverInfo? {
        val enclosing = nodePositionIndex.findEnclosing(position)
        val expression = enclosing.filterIsInstance<MemberExpression>()
            .firstOrNull { contains(it.identifier.range, position) }
            ?: enclosing.filterIsInstance<Identifier>().firstOrNull()
            ?: return null
        val scope = binder.positionQueries.getScopeAt(expression.range.start)?.id ?: binder.scopeGraph.rootScope.id
        val declaration = evaluator.callableDeclarationAt(expression)
        val type = evaluateCallableType(expression, scope, declaration) ?: return null
        return CallableHoverInfo(callableDetail(type, expression, position, declaration))
    }

    fun callableDetail(
        type: Type,
        expression: ExpressionNode?,
        position: Position,
        declaration: BinderDeclaration? = null
    ): String {
        // Other rows need no callable expansion, normalization, or argument analysis.
        if (type !is CallableType && type !is AliasType && type !is IntersectionType &&
            type !is UnionType && type !is AppliedType && type !is TypeParameterType && type !is ModuleType) return type.displayName
        if (type is CallableType && expression == null && declaration == null) return callableSummary(type.callSignatures)
        val call = expression?.let { node ->
            (runCatching { node.parent }.getOrNull() as? CallExpression)
                ?.takeIf { callableBase(it) === node }
        }
        // Completion rows at `receiver.` / `receiver:prefix` are not calls yet. Do not
        // resolve every overload for every row; signature help performs the contextual
        // selection once the call actually exists.
        if (expression != null && call == null) {
            // Function declarations keep @overload tags separately from the primary type.
            // Include that metadata for the idle preview as well as at actual call sites.
            val overloads = declaration?.documentation?.resolvedOverloadTypes.orEmpty()
            return (type as? CallableType)?.let {
                callableSummary((it.callSignatures + overloads).distinct())
            } ?: type.displayName
        }
        val scope = binder.positionQueries.getScopeAt(position)?.id ?: binder.scopeGraph.rootScope.id
        val resolved = callChecker.resolveCallable(type, scope, declaration)
        if (!resolved.isSuccess) {
            return (type as? CallableType)?.let { callableSummary(it.callSignatures) }
                ?: type.displayName
        }
        // The checker ranks complete and partial calls deterministically. Even tied candidates
        // have a best preview; show that signature rather than resetting to the entire set.
        val selection = call?.let {
            resolveCallForPresentation(type, argumentTypesForResolution(it, scope), scope, declaration, resolved)
        }
        return selection?.selectedSignature?.let { FunctionType(it.parameters, it.returnType, it.typeParameters).displayName }
            ?: callableSummary(resolved.signatures)
    }

    private fun resolveCallForPresentation(
        type: Type,
        arguments: List<Type>,
        scope: ScopeId,
        declaration: BinderDeclaration?,
        preResolved: io.github.dingyi222666.luaparser.semantic.checker.CallableResolution? = null
    ): CallResolution {
        val checked = callChecker.checkCall(type, arguments, scope, declaration, preResolved = preResolved)
        return if (checked.selectedSignature != null) checked else
            callChecker.checkCall(type, arguments, scope, declaration, allowIncomplete = true, preResolved = checked.callableResolution ?: preResolved)
    }

    /**
     * Map CallChecker-selected [CallResolution.selectedSignature] onto the multi-signature
     * help list. Prefer exact identity/equality, then label, then parameter-shape so
     * activeSignature is the ranked best match (not always 0) when argument types discriminate.
     */
    private fun selectActiveSignatureIndex(
        signatures: List<FunctionType>,
        callResolution: CallResolution
    ): Int {
        if (signatures.isEmpty()) {
            return 0
        }
        callResolution.selectedSignatureIndex?.takeIf { it in signatures.indices }?.let { return it }
        val selected = callResolution.selectedSignature ?: return 0
        // Exact identity/equality, then label/name, then parameter shape; 0 when nothing discriminates.
        return listOf(
            signatures.indexOf(selected),
            signatures.indexOfFirst { it.displayName == selected.displayName || it.name == selected.name },
            signatures.indexOfFirst { signatureShapeMatches(it, selected) }
        ).firstOrNull { it >= 0 } ?: 0
    }

    private fun signatureShapeMatches(left: FunctionType, right: FunctionType): Boolean =
        left.parameters.size == right.parameters.size &&
            (left.returnType == right.returnType || left.returnType.displayName == right.returnType.displayName) &&
            left.parameters.zip(right.parameters).all { (a, b) ->
                a.name == b.name &&
                    a.optional == b.optional &&
                    a.vararg == b.vararg &&
                    (a.type == b.type || a.type.displayName == b.type.displayName)
            }

    /** Vararg / trailing optionals: keep the cursor index inside the active signature. */
    private fun clampActiveParameter(signature: FunctionType?, activeParameter: Int): Int =
        if (signature == null || signature.parameters.isEmpty()) 0
        else activeParameter.coerceIn(0, signature.parameters.lastIndex)

    /** Render canonical type parameters and the call-site member name. */
    private fun signatureHelpLabel(signature: FunctionType, methodName: String?): String {
        val display = FunctionType(signature.parameters, signature.returnType, signature.typeParameters).displayName
        return if (signature.typeParameters.isNotEmpty() && !methodName.isNullOrBlank()) "$methodName $display" else display
    }

    private fun callableMethodName(callableBase: ExpressionNode): String? =
        // Only member-access call sites need a discoverable method-name prefix on generic
        // labels (Arrays.asList, receiver:method). Bare Identifier/local function calls must
        // keep the pure fun(...) / fun<T>(...) form expected by workspace exact-label asserts.
        (callableBase as? MemberExpression)?.identifier?.name?.takeIf { it.isNotBlank() }

    private fun parameterLabel(parameter: FunctionParameter): String = buildString {
        if (parameter.name != "...") {
            append(parameter.name)
            if (parameter.optional) append('?')
            append(": ")
        }
        append(parameter.type.displayName)
        if (parameter.vararg && parameter.type !is VarargType) {
            append("...")
        }
    }

    private fun callArguments(call: CallExpression): List<ExpressionNode> = call.compactCallArguments()

    private fun activeParameterIndex(call: CallExpression, position: Position): Int {
        val arguments = callArguments(call)
        val receiverOffset = receiverOffset(call)
        // No arguments, or the cursor sits before the first argument: the receiver slot.
        if (arguments.isEmpty() || comparePositions(position, arguments.first().range.start) < 0) {
            return receiverOffset
        }
        return receiverOffset + (argumentSlotAt(arguments, position) ?: arguments.lastIndex)
    }

    /**
     * Argument slot under [position]: the covering argument's index, else the gap index
     * between it and the next argument. Half-open per-argument coverage keeps a cursor on
     * an argument's exact end in the following gap slot; null when position is past the
     * last argument's end.
     */
    private fun argumentSlotAt(arguments: List<ExpressionNode>, position: Position): Int? {
        arguments.forEachIndexed { index, argument ->
            if (rangeContains(argument.range, position)) {
                return index
            }
            val nextArgumentStart = arguments.getOrNull(index + 1)?.range?.start
            if (nextArgumentStart != null &&
                comparePositions(position, argument.range.end) >= 0 &&
                comparePositions(position, nextArgumentStart) < 0
            ) {
                return index + 1
            }
        }
        return null
    }

    private fun receiverOffset(call: CallExpression): Int =
        if ((callableBase(call) as? MemberExpression)?.indexer == ":") 1 else 0

    private fun argumentTypesForResolution(call: CallExpression, lexicalScopeId: ScopeId): List<Type> = buildList {
        evaluator.callArgumentValues(call, lexicalScopeId).forEach { it.appendToCallArguments(this) }
    }

    private fun evaluateCallableType(node: ExpressionNode, lexicalScopeId: ScopeId, declaration: BinderDeclaration?): Type? =
        resolveCallableType(node, lexicalScopeId, declaration)?.first

    private fun resolveCallableType(
        node: ExpressionNode,
        lexicalScopeId: ScopeId,
        declaration: BinderDeclaration?
    ): Pair<Type, io.github.dingyi222666.luaparser.semantic.checker.CallableResolution>? {
        val type = evaluator.evaluate(node, ExpressionTypeEvaluator.Context(lexicalScopeId))
            .hydrateJavaProviderType(memoizedResolveImportTarget)
        val resolved = callChecker.resolveCallable(type, lexicalScopeId, declaration)
        return if (resolved.isSuccess) type to resolved else null
    }

    private fun callableBase(call: CallExpression): ExpressionNode = call.compactCallBase()

    private fun enclosingCallExpression(position: Position): CallExpression? {
        // Prefer the most-specific enclosing call from the half-open node index.
        findCallInEnclosingNodes(position, position)?.let { return it }

        // NodePositionIndex is half-open [start, end): the exact call.range.end cursor
        // (immediately after `)`) is outside the call node. Probe the previous column so
        // end-inclusive argument-region help can still resolve the call.
        if (position.column > 1) {
            val probe = Position(line = position.line, column = position.column - 1)
            findCallInEnclosingNodes(probe, position)?.let { return it }
        }

        // Parser-tight call ranges (and historical next-token finishNode inflation) leave
        // the following significant statement token outside the call node while product
        // policy still treats that token as inside the argument region. Scan preceding
        // siblings under the enclosing block for a covering call.
        return findCallCoveringFromEnclosingContext(position)
    }

    private fun findCallInEnclosingNodes(indexPosition: Position, argumentPosition: Position): CallExpression? {
        // StringCallExpression is a CallExpression subclass, so one filter covers both
        // `f(args)` and `f"str"` call shapes in enclosing-order.
        return nodePositionIndex.findEnclosing(indexPosition)
            .filterIsInstance<CallExpression>()
            .firstOrNull { isWithinCallArguments(it, argumentPosition) }
    }

    private fun findCallCoveringFromEnclosingContext(position: Position): CallExpression? =
        binder.scopeGraph.calls.asSequence()
            .filter { isWithinCallArguments(it, position) }
            .minWithOrNull(compareBy({ argumentRegionSpan(it) }, { it.range.start.line }, { it.range.start.column }))

    private fun argumentRegionSpan(call: CallExpression): Int {
        val start = call.base.range.end
        val end = effectiveArgumentRegionEnd(call)
        return (end.line - start.line).coerceAtLeast(0) * 1_000_000 + (end.column - start.column)
    }

    private fun isWithinCallArguments(call: CallExpression, position: Position): Boolean {
        val arguments = callArguments(call)
        val regionEnd = effectiveArgumentRegionEnd(call)
        if (arguments.isEmpty()) {
            // End-inclusive argument region (empty `f()` and inflated next-token end).
            val start = call.base.range.end
            return positionLt(start, regionEnd) &&
                positionLte(start, position) && positionLte(position, regionEnd)
        }

        // Gap between the call base and the first argument.
        if (comparePositions(position, call.base.range.end) >= 0 &&
            comparePositions(position, arguments.first().range.start) < 0
        ) {
            return true
        }
        if (argumentSlotAt(arguments, position) != null) {
            return true
        }

        // From the last argument through call.range.end (inclusive) and, when product policy
        // inflates past a tight `)`, through the next significant statement token start.
        return comparePositions(position, arguments.last().range.end) >= 0 &&
            comparePositions(position, regionEnd) <= 0
    }

    /**
     * Inclusive end of the call argument region used for signature help.
     *
     * Always at least [CallExpression.range].end so the exact post-`)` cursor stays inside.
     * When the next sibling statement / return begins after that end, inflate to that token
     * start so help remains available on the historical finishNode next-token end (e.g. the
     * following `local` / `return`) while positions past it (e.g. `sentinel`) stay outside.
     */
    private fun effectiveArgumentRegionEnd(call: CallExpression): Position {
        val callEnd = call.range.end
        val inflated = nextSiblingStatementStart(call) ?: return callEnd
        return if (comparePositions(inflated, callEnd) > 0) inflated else callEnd
    }

    private fun nextSiblingStatementStart(call: CallExpression): Position? {
        var current: BaseASTNode = call
        while (true) {
            val parent = runCatching { current.parent }.getOrNull() ?: return null
            // Expression slots (nested call arguments, local/assignment initializers, return
            // arguments): a later slot owns the following token, so do not inflate into it.
            val expressionSlots: List<ExpressionNode>? = when (parent) {
                is CallExpression -> callArguments(parent)
                is LocalStatement -> parent.variables
                is AssignmentStatement -> parent.variables
                is ReturnStatement -> parent.arguments
                else -> null
            }
            if (expressionSlots != null) {
                val idx = expressionSlots.indexOf(current)
                if (idx >= 0 && idx + 1 < expressionSlots.size) {
                    return null
                }
                current = parent
                continue
            }
            if (parent is BlockNode) {
                val statements = parent.statements
                val idx = statements.indexOf(current)
                if (idx >= 0) {
                    if (idx + 1 < statements.size) {
                        return statements[idx + 1].range.start
                    }
                    return parent.returnStatement?.range?.start
                }
                if (parent.returnStatement === current) {
                    return null
                }
            }
            // Wrapper statements (CallStatement), member chains and any other container:
            // climb through them unchanged.
            current = parent
        }
    }

    private fun contains(range: Range, position: Position): Boolean =
        positionLte(range.start, position) && positionLte(position, range.end)

    private companion object {
        val MISSING_TARGET = Any()
        val NO_PRESENTATION = Any()
    }
}
