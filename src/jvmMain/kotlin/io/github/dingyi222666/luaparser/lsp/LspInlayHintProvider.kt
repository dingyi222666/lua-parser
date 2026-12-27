package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.StringCallExpression
import io.github.dingyi222666.luaparser.parser.compactCallBase
import io.github.dingyi222666.luaparser.semantic.api.SignatureHelp
import io.github.dingyi222666.luaparser.semantic.api.TypeInfoKind
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.comparePositions
import io.github.dingyi222666.luaparser.semantic.binder.isChunkGlobalFunctionDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.isVisibleAtPosition
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.VarargType
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.Position as LspPosition
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.jsonrpc.messages.Either

/**
 * TASK-543 — Parameter-name inlay hint provider for call arguments.
 */
internal object LspInlayHintProvider {

    private val BARE_IDENT_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")

    internal data class ComputedInlayHint(
        val position: LspPosition,
        val label: String
    ) {
        fun toLsp(): InlayHint = InlayHint(position, Either.forLeft(label)).apply {
            kind = InlayHintKind.Parameter
            paddingRight = true
        }
    }

    private sealed interface CalleeKey {
        data class Decl(val id: DeclarationId) : CalleeKey
        data class FreeIdent(val name: String) : CalleeKey
        data class Member(
            val baseDeclId: DeclarationId?,
            val baseName: String,
            val indexer: String,
            val memberName: String
        ) : CalleeKey
        data class MemberType(
            val baseTypeKey: String,
            val indexer: String,
            val memberName: String
        ) : CalleeKey
    }

    /**
     * Collect Parameter-kind inlay hints for call arguments intersecting [requestRange].
     * Formal names come from direct single-signature binder declarations or SignatureHelp
     * (same ranking / formals as caret signature help) — no invented overload selection.
     */
    fun collectParameterInlayHints(
        context: LspDocumentContext,
        requestRange: Range?,
        signatureHelp: (VirtualPath, Position) -> SignatureHelp?
    ): List<InlayHint> =
        collectComputedParameterInlayHints(context, requestRange, signatureHelp).map { it.toLsp() }

    internal fun collectComputedParameterInlayHints(
        context: LspDocumentContext,
        requestRange: Range?,
        signatureHelp: (VirtualPath, Position) -> SignatureHelp?
    ): List<ComputedInlayHint> {
        val path = context.path
        val chunk = context.chunk

        val calls = mutableListOf<CallExpression>()
        // One hook covers every call shape: the ASTVisitor dispatches String/Table call
        // sugar through visitCallExpression (which routes the subclasses to their own
        // walkers), so each call node is collected exactly once here. Null request
        // range (full-document hint request) accepts every call.
        val visitor = object : UnitVisitor() {
            override fun visitCallExpression(node: CallExpression, value: Unit) {
                if (requestRange == null || lspRangesIntersect(node.range.toLspRange(), requestRange)) {
                    calls += node
                }
                super.visitCallExpression(node, value)
            }
        }
        visitor.visitChunkNode(chunk, Unit)
        if (calls.isEmpty()) {
            return emptyList()
        }

        val resolver = PassFormalNameResolver(context.semanticFile, path, signatureHelp)
        val hints = ArrayList<ComputedInlayHint>(calls.size * 2)
        for (call in calls) {
            appendParameterInlayHintsForCall(call, requestRange, resolver, hints)
        }
        return hints
    }

    private fun appendParameterInlayHintsForCall(
        call: CallExpression,
        requestRange: Range?,
        resolver: PassFormalNameResolver,
        out: MutableList<ComputedInlayHint>
    ) {
        // String-call sugar (`f"str"`) carries its argument on the base expression;
        // regular call arguments follow it.
        val arguments = (call.base as? StringCallExpression)?.arguments.orEmpty() + call.arguments
        if (arguments.isEmpty()) {
            return
        }

        val formalNames = resolver.resolveFormalNames(call, arguments.first().range.start)
        if (formalNames.isNullOrEmpty()) {
            return
        }

        // Colon method calls: signature formals may include leading `self` while the
        // call site only has explicit args (value, label, ...). Skip the implicit self.
        val formalOffset = if ((call.base as? MemberExpression)?.indexer == ":" &&
            formalNames.firstOrNull() == "self"
        ) 1 else 0

        arguments.forEachIndexed { index, argument ->
            val name = formalNames.getOrNull(formalOffset + index) ?: return@forEachIndexed
            if (name.isBlank() || name == "...") {
                return@forEachIndexed
            }
            val position = argument.range.start.toLspPosition()
            if (position.line < 0 || position.character < 0 ||
                (requestRange != null && !lspPositionInRange(position, requestRange))
            ) {
                return@forEachIndexed
            }
            out += ComputedInlayHint(position, "$name:")
        }
    }

    /**
     * Per-pass formal-parameter resolver:
     * 1. Direct O(1) binder fast path for single-signature local/builtin `Identifier` calls
     *    (`import`, `require`, `print`, `pairs`, `xpcall`, `thread`, `loadlayout`, local
     *    functions) — skips `NodePositionIndex.findEnclosing`, `CallChecker`, and label formatting.
     * 2. Per-pass cache for single-signature / non-callable callees so repeated calls to the
     *    same function or member (`ViewUtil.dp2px`, `activity.runOnUiThread`, `AppListStream:mode`,
     *    `pop.showAsDropDown`, `MyLuaAdapter`) only invoke [signatureHelp] once per pass.
     * 3. Overloaded callables always fall through to [signatureHelp] so argument-driven
     *    overload ranking remains 100% identical.
     */
    private class PassFormalNameResolver(
        private val semanticFile: WorkspaceSemanticFile?,
        private val path: VirtualPath,
        private val signatureHelp: (VirtualPath, Position) -> SignatureHelp?
    ) {
        private val binder: BinderPassResult? = semanticFile?.snapshot?.binder
        private val workspaceContext = semanticFile?.snapshot?.workspaceContext
        private val declFormalNamesCache = HashMap<DeclarationId, List<String>>()
        private val singleSignatureCache = HashMap<CalleeKey, List<String>?>()

        fun resolveFormalNames(call: CallExpression, firstArgStart: Position): List<String>? {
            val currentBinder = binder
            val callableBase = if (currentBinder != null && !call.bad) call.compactCallBase() else null
            // Use compactCallBase().range.end (not call.base.range.end) so StringCallExpression
            // (`import "android.app.*"`, `require "import"`) and TableCallExpression pass the check.
            val calleeKey = if (
                currentBinder != null &&
                callableBase != null &&
                comparePositions(callableBase.range.end, firstArgStart) <= 0
            ) {
                // Fast Path A: direct single-signature binder FunctionType (no @overload).
                if (callableBase is Identifier) {
                    val decl = findVisibleValueDeclaration(currentBinder, callableBase.name, callableBase.range.start)
                    if (decl != null &&
                        decl.documentation?.resolvedOverloadTypes.isNullOrEmpty() &&
                        decl.declaredType is FunctionType &&
                        isDirectSingleSignatureDecl(decl, callableBase.name)
                    ) {
                        val fnType = decl.declaredType as FunctionType
                        return declFormalNamesCache.getOrPut(decl.id) {
                            formalNamesFromFunctionParameters(fnType.parameters)
                        }
                    }
                }

                // Fast Path A2: non-callable unknown member expression (e.g. unannotated receiver
                // `ids.foo(...)`, `parent.getPageIds(...)`) with no local binder declaration cannot
                // produce a signature — skip NodePositionIndex + CallChecker completely.
                if (callableBase is MemberExpression && semanticFile != null) {
                    val baseTypeInfo = semanticFile.model.getTypeAt(callableBase.base)
                    if (baseTypeInfo != null &&
                        baseTypeInfo.kind == TypeInfoKind.UNKNOWN &&
                        (baseTypeInfo.displayName == "unknown" || baseTypeInfo.displayName == "any") &&
                        currentBinder.declarationIndex.getDeclarations(callableBase.identifier).isEmpty()
                    ) {
                        return null
                    }
                }

                // Fast Path B: per-pass cache for single-signature or non-callable callees.
                buildCalleeKey(currentBinder, callableBase)
            } else {
                null
            }

            if (calleeKey != null && singleSignatureCache.containsKey(calleeKey)) {
                return singleSignatureCache[calleeKey]
            }

            // Probe signature help at the first argument start so we reuse the same
            // formal metadata / activeSignature ranking as SignatureHelpProvider.
            val help = signatureHelp(path, firstArgStart)
            if (help == null) {
                if (calleeKey != null) {
                    singleSignatureCache[calleeKey] = null
                }
                return null
            }
            val signature = help.signatures.getOrNull(help.activeSignature.coerceAtLeast(0))
                ?: help.signatures.firstOrNull()
            if (signature == null) {
                if (calleeKey != null) {
                    singleSignatureCache[calleeKey] = null
                }
                return null
            }
            val formalNames = signature.parameters.mapNotNull { formalNameFromParameterLabel(it.label) }
            if (calleeKey != null && help.signatures.size == 1) {
                singleSignatureCache[calleeKey] = formalNames
            }
            return formalNames
        }

        private fun isDirectSingleSignatureDecl(decl: BinderDeclaration, name: String): Boolean = when (decl.origin) {
            DeclarationOrigin.BUILTIN ->
                workspaceContext?.importedSymbols?.get(name)?.extendsExistingGlobal != true
            DeclarationOrigin.AST ->
                decl.kind == DeclarationKind.FUNCTION
            else -> false
        }

        private fun buildCalleeKey(binder: BinderPassResult, callableBase: ExpressionNode): CalleeKey? =
            when (callableBase) {
                is Identifier -> {
                    val decl = findVisibleValueDeclaration(binder, callableBase.name, callableBase.range.start)
                    if (decl != null) CalleeKey.Decl(decl.id) else CalleeKey.FreeIdent(callableBase.name)
                }
                is MemberExpression -> {
                    val baseIdent = callableBase.base as? Identifier
                    if (baseIdent != null) {
                        val baseDecl = findVisibleValueDeclaration(binder, baseIdent.name, baseIdent.range.start)
                        CalleeKey.Member(baseDecl?.id, baseIdent.name, callableBase.indexer, callableBase.identifier.name)
                    } else {
                        // Chained calls (`MyPopMenu:new():addItem(...):addItem(...)`,
                        // `GradientDrawable().setShape(...).setColor(...)`): key by the
                        // already-warmed receiver typeKey in DefaultSemanticModel.
                        val baseTypeKey = semanticFile?.model?.getTypeAt(callableBase.base)?.typeKey
                        if (baseTypeKey != null) {
                            CalleeKey.MemberType(baseTypeKey, callableBase.indexer, callableBase.identifier.name)
                        } else null
                    }
                }
                else -> null
            }

        private fun findVisibleValueDeclaration(
            binder: BinderPassResult,
            name: String,
            position: Position
        ): BinderDeclaration? {
            var scope = binder.positionQueries.scopeForFreePositionQuery(position)
            while (scope != null) {
                val found = binder.positionQueries.valueDeclarationsInScope(scope.id, name)
                    .firstOrNull { isVisibleAt(binder, it, position) }
                if (found != null) return found
                scope = scope.parentId?.let(binder.scopeGraph::getScope)
            }
            return binder.positionQueries.valueDeclarationsInScope(binder.scopeGraph.rootScope.id, name)
                .firstOrNull { isVisibleAt(binder, it, position) }
        }

        private fun isVisibleAt(
            binder: BinderPassResult,
            declaration: BinderDeclaration,
            position: Position
        ): Boolean = declaration.isVisibleAtPosition(
            position,
            isChunkGlobalFunction = { binder.isChunkGlobalFunctionDeclaration(it) },
            builtinIsFileGlobal = true,
            chunkGlobalIsFileGlobal = true
        )

        private fun formalNamesFromFunctionParameters(parameters: List<FunctionParameter>): List<String> =
            parameters.mapNotNull { parameter ->
                if (parameter.name != "...") {
                    parameter.name.trim().trimEnd('?').takeIf { it.isNotEmpty() && it != "..." }
                } else {
                    val rendered = buildString {
                        append(parameter.type.displayName)
                        if (parameter.vararg && parameter.type !is VarargType) {
                            append("...")
                        }
                    }
                    formalNameFromParameterLabel(rendered)
                }
            }
    }

    /**
     * SignatureHelp parameter labels look like `value: number`, `label?: string`,
     * or bare type-only labels (`number`). Extract a formal name when present.
     */
    private fun formalNameFromParameterLabel(label: String): String? {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        // `name: type` / `name?: type` / `...: type` (skip pure vararg marker);
        // otherwise a bare identifier formal (no type annotation in the label).
        val colon = trimmed.indexOf(':')
        if (colon > 0) {
            return trimmed.substring(0, colon).trim().trimEnd('?')
                .takeIf { it.isNotEmpty() && it != "..." }
        }
        return trimmed.takeIf { BARE_IDENT_REGEX.matches(it) }
    }
}
