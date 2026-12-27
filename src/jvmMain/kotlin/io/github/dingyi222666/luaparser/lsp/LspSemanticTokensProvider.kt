package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.semantic.api.Symbol
import io.github.dingyi222666.luaparser.semantic.api.SymbolKind as SemanticSymbolKind
import io.github.dingyi222666.luaparser.semantic.api.TypeInfoKind
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.compareRangeSpecificity
import io.github.dingyi222666.luaparser.semantic.binder.isChunkGlobalFunctionDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.isPositionWithin
import io.github.dingyi222666.luaparser.semantic.binder.isVisibleAtPosition
import io.github.dingyi222666.luaparser.semantic.checker.ExpressionTypeEvaluator
import io.github.dingyi222666.luaparser.semantic.checker.MemberAccessKind
import io.github.dingyi222666.luaparser.semantic.checker.MemberResolver
import io.github.dingyi222666.luaparser.semantic.checker.hydrateJavaProviderType
import io.github.dingyi222666.luaparser.semantic.checker.isJavaBackedModule
import io.github.dingyi222666.luaparser.semantic.model.DefaultSemanticModel
import io.github.dingyi222666.luaparser.semantic.model.SemanticModel
import io.github.dingyi222666.luaparser.semantic.model.declarationSpecificRange
import io.github.dingyi222666.luaparser.semantic.model.localDeclarationInitializer
import io.github.dingyi222666.luaparser.semantic.types.model.IntersectionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeExpansion
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import org.eclipse.lsp4j.SemanticTokenModifiers
import org.eclipse.lsp4j.SemanticTokenTypes
import org.eclipse.lsp4j.SemanticTokensLegend

// TASK-541 legend indices — keep stable; clients map by name from the legend list.
// TYPE_* constants below index into this list (Keyword=0 … Comment=6).
internal val SEMANTIC_TOKENS_LEGEND = SemanticTokensLegend(
    listOf(
        SemanticTokenTypes.Keyword, SemanticTokenTypes.Function, SemanticTokenTypes.Variable,
        SemanticTokenTypes.Parameter, SemanticTokenTypes.String, SemanticTokenTypes.Number,
        SemanticTokenTypes.Comment
    ),
    listOf(SemanticTokenModifiers.Declaration, SemanticTokenModifiers.Readonly)
)

internal data class CachedSemanticTokens(
    val resultId: String,
    val data: List<Int>,
    val source: String,
    val semanticFile: WorkspaceSemanticFile?
)

internal object LspSemanticTokensProvider {
    private const val TYPE_KEYWORD = 0
    private const val TYPE_FUNCTION = 1
    private const val TYPE_VARIABLE = 2
    private const val TYPE_PARAMETER = 3
    private const val TYPE_STRING = 4
    private const val TYPE_NUMBER = 5
    private const val TYPE_COMMENT = 6

    private val LINE_BREAK_CHARS = charArrayOf('\n', '\r')

    private class AbsoluteSemanticToken(
        val line: Int,
        val startChar: Int,
        val length: Int,
        var tokenType: Int
    )

    private class PendingNameToken(
        val absoluteIndex: Int,
        val key: NameKey,
        var isAutoFunction: Boolean
    )

    private data class NameKey(val line: Int, val column: Int, val name: String)

    /**
     * Resolves an identifier's semantic symbol directly from the AST node when backed by
     * [DefaultSemanticModel], bypassing `NodePositionIndex.findInnermost`.
     */
    private fun resolveIdentifierSymbol(model: SemanticModel, identifier: Identifier): Symbol? =
        (model as? DefaultSemanticModel)?.getSymbolForNode(identifier)
            ?: model.getSymbolAt(identifier.range.start)

    /**
     * Lex [source] and emit LSP semantic-token data:
     * `[deltaLine, deltaStart, length, tokenType, tokenModifiers]*`.
     * Multi-line comments/strings are split into per-line spans (LSP contract).
     */
    fun encodeSemanticTokens(
        source: String,
        semanticFile: WorkspaceSemanticFile?
    ): List<Int> {
        if (source.isEmpty()) {
            return emptyList()
        }
        val absolute = ArrayList<AbsoluteSemanticToken>(source.length / 6 + 16)
        val pendingNames = if (semanticFile != null) HashMap<NameKey, PendingNameToken>(128) else null
        var lastPendingName: PendingNameToken? = null
        val lexer = LuaLexer(source)
        var previousWasFunctionKeyword = false
        var pendingNameAsFunctionCall = false
        try {
            while (true) {
                val type = lexer.nextToken()
                if (type == LuaTokenTypes.EOF) {
                    break
                }
                // Whitespace / newlines must NOT clear function-name lookahead
                // (`function   greet`) or call-site lookahead (`greet  (`).
                if (type == LuaTokenTypes.WHITE_SPACE || type == LuaTokenTypes.NEW_LINE) continue
                if (type == LuaTokenTypes.BAD_CHARACTER) {
                    previousWasFunctionKeyword = false
                    pendingNameAsFunctionCall = false
                    lastPendingName = null
                    continue
                }

                if (type == LuaTokenTypes.NAME) {
                    val line1 = lexer.tokenLine
                    val col0 = lexer.tokenColumn.coerceAtLeast(0)
                    val line0 = (line1 - 1).coerceAtLeast(0)
                    val tokenText = lexer.tokenText
                    val isAutoFunction = previousWasFunctionKeyword
                    val initialType = if (isAutoFunction) TYPE_FUNCTION else TYPE_VARIABLE
                    val tokenStartIndex = absolute.size
                    appendAbsoluteTokenSpans(absolute, line0, col0, tokenText, initialType)
                    if (pendingNames != null && absolute.size > tokenStartIndex) {
                        val key = NameKey(line1, lexer.tokenColumn + 1, tokenText.toString())
                        val pending = PendingNameToken(tokenStartIndex, key, isAutoFunction)
                        pendingNames[key] = pending
                        lastPendingName = pending
                    } else {
                        lastPendingName = null
                    }
                    previousWasFunctionKeyword = false
                    pendingNameAsFunctionCall = true
                    continue
                }

                val mapped = mapNonNameTokenToSemanticType(type)

                if (type == LuaTokenTypes.FUNCTION || type == LuaTokenTypes.LAMBDA) {
                    previousWasFunctionKeyword = true
                    pendingNameAsFunctionCall = false
                    lastPendingName = null
                } else if (type == LuaTokenTypes.LPAREN) {
                    // NAME ( … ) → treat the preceding NAME as a function/call when no
                    // stronger classification (PARAMETER) applies later.
                    if (pendingNameAsFunctionCall) {
                        val last = absolute.lastOrNull()
                        if (last != null && last.tokenType == TYPE_VARIABLE) {
                            last.tokenType = TYPE_FUNCTION
                        }
                        lastPendingName?.isAutoFunction = true
                    }
                    previousWasFunctionKeyword = false
                    pendingNameAsFunctionCall = false
                    lastPendingName = null
                } else if (type != LuaTokenTypes.DOT && type != LuaTokenTypes.COLON) {
                    previousWasFunctionKeyword = false
                    pendingNameAsFunctionCall = false
                    lastPendingName = null
                }

                if (mapped == null) {
                    continue
                }
                val line0 = (lexer.tokenLine - 1).coerceAtLeast(0)
                val col0 = lexer.tokenColumn.coerceAtLeast(0)
                appendAbsoluteTokenSpans(absolute, line0, col0, lexer.tokenText, mapped)
            }
        } catch (_: Exception) {
            // Partial tokens already collected are still useful for editor highlighting.
        }

        if (semanticFile != null && pendingNames != null && pendingNames.isNotEmpty()) {
            applyNameClassification(semanticFile, pendingNames, absolute)
        }

        return deltaEncodeSemanticTokens(absolute)
    }

    /**
     * Classifies each identifier in [semanticFile] matching a lexed NAME token and patches
     * its semantic token type in-place.
     *
     * Fast path for [DefaultSemanticModel]: resolves declaration/lexical/member symbol kinds
     * directly from [BinderPassResult] and [MemberResolver] without invoking
     * `preferDeclaredOrInferredSymbolType`, `TypeInfo` string formatting, `collectMemberSurface`
     * (500+ Java member maps), or O(N_ident * N_decl) linear declaration scans. Produces
     * bit-for-bit identical token types to [resolveIdentifierSymbol].
     */
    private fun applyNameClassification(
        semanticFile: WorkspaceSemanticFile,
        pendingNames: Map<NameKey, PendingNameToken>,
        absolute: ArrayList<AbsoluteSemanticToken>
    ) {
        val model = semanticFile.model
        if (model !is DefaultSemanticModel) {
            semanticFile.identifiers.forEach { identifier ->
                val pending = pendingNames[nameKey(identifier)] ?: return@forEach
                when (resolveIdentifierSymbol(model, identifier)?.kind) {
                    SemanticSymbolKind.PARAMETER -> absolute[pending.absoluteIndex].tokenType = TYPE_PARAMETER
                    SemanticSymbolKind.FUNCTION, SemanticSymbolKind.METHOD ->
                        if (absolute[pending.absoluteIndex].tokenType != TYPE_PARAMETER) {
                            absolute[pending.absoluteIndex].tokenType = TYPE_FUNCTION
                        }
                    else -> Unit
                }
            }
            return
        }

        val classifier = FastIdentifierKindClassifier(semanticFile, model)
        semanticFile.identifiers.forEach { identifier ->
            val pending = pendingNames[nameKey(identifier)] ?: return@forEach
            val token = absolute[pending.absoluteIndex]
            // PARAMETER has highest priority; once set, nothing can override it.
            if (token.tokenType == TYPE_PARAMETER) return@forEach
            val kind = classifier.classifyKind(identifier, needFunctionCheck = !pending.isAutoFunction)
            when (kind) {
                SemanticSymbolKind.PARAMETER -> token.tokenType = TYPE_PARAMETER
                SemanticSymbolKind.FUNCTION, SemanticSymbolKind.METHOD -> token.tokenType = TYPE_FUNCTION
                else -> Unit
            }
        }
    }

    private fun nameKey(identifier: Identifier): NameKey =
        NameKey(identifier.range.start.line, identifier.range.start.column, identifier.name)

    /**
     * Per-file O(1) indexed symbol-kind classifier mirroring `ReferenceQueries.getSymbolAt`
     * without allocating `Symbol` / `TypeInfo` objects or expanding full member surfaces.
     */
    private class FastIdentifierKindClassifier(
        semanticFile: WorkspaceSemanticFile,
        private val model: DefaultSemanticModel
    ) {
        private val binder: BinderPassResult = semanticFile.snapshot.binder
        private val workspaceContext = semanticFile.snapshot.workspaceContext

        private val exactTokenStartMap: HashMap<Position, Pair<BinderDeclaration, Range>>
        private val astIdentDeclsByRangeAndName: HashMap<Pair<Range, String>, MutableList<BinderDeclaration>>
        private val docDecls: ArrayList<Pair<BinderDeclaration, Range>>
        private val singleLineSiteDecls: HashMap<Int, ArrayList<Pair<BinderDeclaration, Range>>>
        private val multiLineSiteDecls: ArrayList<Pair<BinderDeclaration, Range>>
        private val importedKindCache = HashMap<String, SemanticSymbolKind?>()
        private val evaluatedBaseTypeByKey = HashMap<String, Type>()
        private val memberKindCache = HashMap<Triple<String, String, String>, SemanticSymbolKind?>()

        private var lazyEvaluator: ExpressionTypeEvaluator? = null
        private var lazyMemberResolver: MemberResolver? = null

        init {
            val allDecls = binder.declarationIndex.declarations
            exactTokenStartMap = HashMap(64)
            astIdentDeclsByRangeAndName = HashMap(64)
            docDecls = ArrayList(8)
            singleLineSiteDecls = HashMap(64)
            multiLineSiteDecls = ArrayList(16)

            for (decl in allDecls) {
                // 1. exactTokenStartMap (AST & DOC_COMMENT only)
                val exactRange = exactDeclarationTokenRange(decl)
                if (exactRange != null) {
                    val start = exactRange.start
                    val existing = exactTokenStartMap[start]
                    if (existing == null || compareRankedDecl(decl, exactRange, existing.first, existing.second) < 0) {
                        exactTokenStartMap[start] = decl to exactRange
                    }
                }

                // 2. AST identifier declarations by (range, name)
                if (decl.origin == DeclarationOrigin.AST) {
                    val anchor = decl.anchorNode
                    if (anchor is Identifier) {
                        astIdentDeclsByRangeAndName
                            .getOrPut(anchor.range to decl.name) { ArrayList(2) }
                            .add(decl)
                    }
                }

                // 3. DOC_COMMENT declarations
                if (decl.origin == DeclarationOrigin.DOC_COMMENT) {
                    val docRange = decl.declarationSpecificRange()
                    if (docRange != null) {
                        docDecls.add(decl to docRange)
                    }
                }

                // 4. Non-BUILTIN declaration site ranges (for resolveDeclarationAtPosition)
                if (decl.origin != DeclarationOrigin.BUILTIN) {
                    val siteRange = declarationSiteRange(decl)
                    if (siteRange != null) {
                        if (siteRange.start.line == siteRange.end.line) {
                            singleLineSiteDecls
                                .getOrPut(siteRange.start.line) { ArrayList(4) }
                                .add(decl to siteRange)
                        } else {
                            multiLineSiteDecls.add(decl to siteRange)
                        }
                    }
                }
            }
        }

        fun classifyKind(identifier: Identifier, needFunctionCheck: Boolean): SemanticSymbolKind? {
            val position = identifier.range.start
            val memberBase = (identifier.parentOrNull() as? MemberExpression)
                ?.takeIf { it.identifier === identifier }

            val tokenStartDecl = exactTokenStartMap[position]?.first
            val exactNodeDecl = if (tokenStartDecl == null) resolveExactNodeDeclaration(identifier) else null

            // Mirror localJavaMemberInitializerSymbolAt(position, identifier):
            // only reachable for non-member identifiers whose resolved declaration is a LOCAL
            // initialized by a MemberExpression.
            var lexDeclComputed = false
            var lexDecl: BinderDeclaration? = null
            fun getLexDecl(): BinderDeclaration? {
                if (!lexDeclComputed) {
                    lexDecl = lexicalValueDeclaration(identifier.name, position)
                    lexDeclComputed = true
                }
                return lexDecl
            }

            if (memberBase == null) {
                val localInitCandidate = tokenStartDecl ?: exactNodeDecl ?: getLexDecl()
                if (localInitCandidate != null &&
                    localInitCandidate.kind == DeclarationKind.LOCAL &&
                    localDeclarationInitializer(localInitCandidate) is MemberExpression
                ) {
                    return resolveIdentifierSymbol(model, identifier)?.kind
                }
            }

            // Declaration-backed symbol ladder (identical precedence to ReferenceQueries.getSymbolAt)
            val declaration = tokenStartDecl
                ?: exactNodeDecl
                ?: resolveExactDocDeclaration(position)
                ?: resolveDeclarationAtPosition(position)
                ?: binder.positionQueries.getDeclarationAt(position)

            if (declaration != null) {
                val declKind = declaration.kind.toSemanticSymbolKind()
                if (declKind == SemanticSymbolKind.VARIABLE || declKind == SemanticSymbolKind.UNKNOWN) {
                    if (getLexDecl() == null) {
                        val importedKind = resolveImportedKind(identifier.name, needFunctionCheck)
                        if (importedKind != null) {
                            return importedKind
                        }
                    }
                }
                return declKind
            }

            // Use-site member identifier: can ONLY be METHOD or FIELD (never PARAMETER).
            if (memberBase != null) {
                if (!needFunctionCheck) {
                    return null
                }
                return resolveMemberAccessKind(memberBase, identifier)
            }

            // Free identifier use-site: check lexical scope first, then imported symbol.
            val visibleDecl = getLexDecl()
            if (visibleDecl != null) {
                return visibleDecl.kind.toSemanticSymbolKind()
            }
            // Imported symbols are never PARAMETER (only MODULE/FUNCTION/CLASS/VARIABLE).
            if (!needFunctionCheck) {
                return null
            }
            return resolveImportedKind(identifier.name, needFunctionCheck = true)
        }

        private fun resolveMemberAccessKind(
            memberBase: MemberExpression,
            identifier: Identifier
        ): SemanticSymbolKind? {
            // Fast O(1) short-circuit using DefaultSemanticModel's already-warmed expression
            // type cache: avoids spinning up a cold ExpressionTypeEvaluator for non-callable
            // fields (numbers, strings, booleans, class instances, tables, modules) or unknown
            // receivers that cannot resolve to METHOD.
            val baseTypeInfo = model.getTypeAt(memberBase.base)
            if (baseTypeInfo != null &&
                baseTypeInfo.kind == TypeInfoKind.UNKNOWN &&
                isNonMemberBaseDisplay(baseTypeInfo.displayName)
            ) {
                return null
            }
            val memberTypeInfo = model.getTypeAt(memberBase)
            if (memberTypeInfo != null) {
                when (memberTypeInfo.kind) {
                    TypeInfoKind.MODULE,
                    TypeInfoKind.TABLE -> return SemanticSymbolKind.FIELD
                    // On Java-backed modules (`WindowManager.LayoutParams`), an inner
                    // JavaClassType implements CallableType so MemberResolver reports METHOD.
                    // On non-module receivers (`activity.actionBar`), CLASS is always FIELD.
                    TypeInfoKind.CLASS -> {
                        if (baseTypeInfo?.kind != TypeInfoKind.MODULE) {
                            return SemanticSymbolKind.FIELD
                        }
                    }
                    TypeInfoKind.UNKNOWN -> {
                        if (isPrimitiveNonCallableDisplay(memberTypeInfo.displayName)) {
                            return SemanticSymbolKind.FIELD
                        }
                    }
                    else -> Unit
                }
            }

            val memberCacheKey = baseTypeInfo?.typeKey?.let {
                Triple(it, memberBase.indexer, memberBase.identifier.name)
            }
            if (memberCacheKey != null && memberKindCache.containsKey(memberCacheKey)) {
                return memberKindCache[memberCacheKey]
            }

            val evaluator = lazyEvaluator ?: ExpressionTypeEvaluator(binder, workspaceContext).also {
                lazyEvaluator = it
            }
            val memberResolver = lazyMemberResolver ?: MemberResolver(binder).also {
                lazyMemberResolver = it
            }
            val lexicalScopeId = binder.positionQueries.getScopeAt(memberBase.range.start)?.id
                ?: binder.scopeGraph.rootScope.id
            val baseTypeKey = baseTypeInfo?.typeKey
            val baseType = if (baseTypeKey != null) {
                evaluatedBaseTypeByKey.getOrPut(baseTypeKey) {
                    evaluator.evaluate(memberBase.base)
                        .hydrateJavaProviderType(workspaceContext.resolveImportTarget)
                }
            } else {
                evaluator.evaluate(memberBase.base)
                    .hydrateJavaProviderType(workspaceContext.resolveImportTarget)
            }
            val resolution = memberResolver.resolveMember(
                baseType = baseType,
                memberName = memberBase.identifier.name,
                preferMethod = memberBase.indexer == ":",
                lexicalScopeId = lexicalScopeId
            )
            val resolvedKind = if (resolution.isSuccess) {
                if (resolution.accessKind == MemberAccessKind.METHOD) {
                    SemanticSymbolKind.METHOD
                } else {
                    SemanticSymbolKind.FIELD
                }
            } else {
                val normalizedBase = TypeExpansion.expandForSurface(baseType, lexicalScopeId, binder)
                if (isJavaMemberProviderBase(normalizedBase)) {
                    resolveIdentifierSymbol(model, identifier)?.kind
                } else {
                    null
                }
            }
            if (memberCacheKey != null) {
                memberKindCache[memberCacheKey] = resolvedKind
            }
            return resolvedKind
        }

        private fun isNonMemberBaseDisplay(displayName: String): Boolean =
            displayName == "unknown" ||
                displayName == "any" ||
                displayName == "number" ||
                displayName == "integer" ||
                displayName == "boolean" ||
                displayName == "nil"

        private fun isPrimitiveNonCallableDisplay(displayName: String): Boolean =
            displayName == "number" ||
                displayName == "integer" ||
                displayName == "string" ||
                displayName == "boolean" ||
                displayName == "nil"

        private fun resolveImportedKind(name: String, needFunctionCheck: Boolean): SemanticSymbolKind? {
            if (name.isBlank() || !needFunctionCheck) {
                return null
            }
            return importedKindCache.getOrPut(name) {
                val imported = workspaceContext.importedSymbols[name]
                    ?: workspaceContext.resolveImportedSymbol?.invoke(name)
                imported?.kind
            }
        }

        private fun resolveExactNodeDeclaration(node: Identifier): BinderDeclaration? {
            val directMatches = binder.declarationIndex.getDeclarations(node)
            val matches = if (directMatches.isNotEmpty()) {
                directMatches
            } else {
                astIdentDeclsByRangeAndName[node.range to node.name].orEmpty()
            }
            if (matches.isEmpty()) return null
            if (matches.size == 1) return matches[0]
            var best = matches[0]
            var bestRange = declarationSiteRange(best)
            for (i in 1 until matches.size) {
                val candidate = matches[i]
                val candidateRange = declarationSiteRange(candidate)
                val cmp = compareSpecificity(candidateRange, bestRange)
                    .takeIf { it != 0 } ?: candidate.id.value.compareTo(best.id.value)
                if (cmp < 0) {
                    best = candidate
                    bestRange = candidateRange
                }
            }
            return best
        }

        private fun resolveExactDocDeclaration(position: Position): BinderDeclaration? {
            if (docDecls.isEmpty()) return null
            var best: BinderDeclaration? = null
            var bestSpan = Int.MAX_VALUE
            for ((decl, range) in docDecls) {
                if (!isPositionWithin(range.start, range.end, position)) continue
                val span = rangeSpan(range)
                if (best == null || span < bestSpan || (span == bestSpan && decl.id.value < best.id.value)) {
                    best = decl
                    bestSpan = span
                }
            }
            return best
        }

        private fun resolveDeclarationAtPosition(position: Position): BinderDeclaration? {
            var best: BinderDeclaration? = null
            var bestRange: Range? = null
            fun consider(list: List<Pair<BinderDeclaration, Range>>?) {
                if (list == null) return
                for ((decl, range) in list) {
                    if (!isPositionWithin(range.start, range.end, position)) continue
                    if (best == null || compareRankedDecl(decl, range, best!!, bestRange!!) < 0) {
                        best = decl
                        bestRange = range
                    }
                }
            }
            consider(singleLineSiteDecls[position.line])
            if (multiLineSiteDecls.isNotEmpty()) {
                consider(multiLineSiteDecls)
            }
            return best
        }

        private fun lexicalValueDeclaration(name: String, position: Position): BinderDeclaration? {
            var found: BinderDeclaration? = null
            var scope = binder.positionQueries.scopeForFreePositionQuery(position)
            while (scope != null) {
                found = binder.positionQueries.valueDeclarationsInScope(scope.id, name)
                    .firstOrNull { isVisibleAt(it, position) }
                if (found != null) break
                scope = scope.parentId?.let(binder.scopeGraph::getScope)
            }
            binder.positionQueries.valueDeclarationsInScope(binder.scopeGraph.rootScope.id, name)
                .forEach { candidate ->
                    if (isVisibleAt(candidate, position)) {
                        if (found == null || isPreferredVisibleDeclaration(candidate, found!!)) {
                            found = candidate
                        }
                    }
                }
            return found
        }

        private fun isVisibleAt(declaration: BinderDeclaration, position: Position): Boolean =
            declaration.isVisibleAtPosition(
                position,
                isChunkGlobalFunction = { binder.isChunkGlobalFunctionDeclaration(it) },
                builtinIsFileGlobal = true,
                chunkGlobalIsFileGlobal = true
            )

        private fun isPreferredVisibleDeclaration(
            candidate: BinderDeclaration,
            existing: BinderDeclaration
        ): Boolean {
            val candidateRank = visibleDeclarationRank(candidate)
            val existingRank = visibleDeclarationRank(existing)
            if (candidateRank != existingRank) return candidateRank > existingRank
            return candidate.declaredType != null && existing.declaredType == null
        }

        private fun visibleDeclarationRank(declaration: BinderDeclaration): Int = when {
            declaration.kind == DeclarationKind.PARAMETER -> 500
            declaration.kind == DeclarationKind.LOCAL -> 400
            declaration.kind == DeclarationKind.FUNCTION && declaration.origin != DeclarationOrigin.BUILTIN -> 350
            declaration.origin == DeclarationOrigin.BUILTIN && declaration.declaredType != null -> 300
            declaration.origin == DeclarationOrigin.BUILTIN -> 250
            declaration.declaredType != null -> 200
            declaration.kind == DeclarationKind.FUNCTION -> 150
            declaration.kind == DeclarationKind.GLOBAL -> 100
            else -> 0
        }

        private fun isJavaMemberProviderBase(type: Type): Boolean = when (type) {
            is ModuleType -> type.isJavaBackedModule()
            is JavaClassType,
            is JavaInstanceType -> true
            is IntersectionType -> type.types.any(::isJavaMemberProviderBase)
            is UnionType -> type.types.all(::isJavaMemberProviderBase)
            else -> false
        }

        private fun declarationSiteRange(declaration: BinderDeclaration): Range? = when (declaration.origin) {
            DeclarationOrigin.AST -> declaration.anchorNode?.range ?: declaration.range
            DeclarationOrigin.DOC_COMMENT -> declaration.declarationSpecificRange() ?: declaration.range
            else -> declaration.range
        }

        private fun exactDeclarationTokenRange(declaration: BinderDeclaration): Range? = when (declaration.origin) {
            DeclarationOrigin.AST -> declaration.anchorNode?.range
            DeclarationOrigin.DOC_COMMENT -> declaration.declarationSpecificRange()
            else -> null
        }

        private fun declarationRank(declaration: BinderDeclaration): Int = when (declaration.origin) {
            DeclarationOrigin.AST -> 0
            DeclarationOrigin.DOC_COMMENT -> 1
            DeclarationOrigin.SYNTHETIC -> 2
            DeclarationOrigin.BUILTIN -> 3
        }

        private fun rangeSpan(range: Range): Int =
            (range.end.line - range.start.line) * 10_000 + (range.end.column - range.start.column)

        private fun compareRankedDecl(
            aDecl: BinderDeclaration,
            aRange: Range,
            bDecl: BinderDeclaration,
            bRange: Range
        ): Int {
            val rankCmp = declarationRank(aDecl).compareTo(declarationRank(bDecl))
            if (rankCmp != 0) return rankCmp
            val spanCmp = rangeSpan(aRange).compareTo(rangeSpan(bRange))
            if (spanCmp != 0) return spanCmp
            return aDecl.id.value.compareTo(bDecl.id.value)
        }

        private fun compareSpecificity(a: Range?, b: Range?): Int {
            if (a == null) return if (b == null) 0 else 1
            if (b == null) return -1
            return compareRangeSpecificity(a, b)
        }

        private fun DeclarationKind.toSemanticSymbolKind(): SemanticSymbolKind = when (this) {
            DeclarationKind.LOCAL -> SemanticSymbolKind.LOCAL
            DeclarationKind.GLOBAL -> SemanticSymbolKind.VARIABLE
            DeclarationKind.FUNCTION -> SemanticSymbolKind.FUNCTION
            DeclarationKind.MODULE -> SemanticSymbolKind.MODULE
            DeclarationKind.PARAMETER -> SemanticSymbolKind.PARAMETER
            DeclarationKind.CLASS -> SemanticSymbolKind.CLASS
            DeclarationKind.TYPE_ALIAS,
            DeclarationKind.TYPE_PARAMETER -> SemanticSymbolKind.TYPE_ALIAS
            DeclarationKind.FIELD -> SemanticSymbolKind.FIELD
            DeclarationKind.METHOD -> SemanticSymbolKind.METHOD
        }
    }

    private fun mapNonNameTokenToSemanticType(type: LuaTokenTypes): Int? {
        return when (type) {
            LuaTokenTypes.SHORT_COMMENT,
            LuaTokenTypes.BLOCK_COMMENT,
            LuaTokenTypes.DOC_COMMENT,
            LuaTokenTypes.SHEBANG_CONTENT -> TYPE_COMMENT

            LuaTokenTypes.STRING,
            LuaTokenTypes.LONG_STRING -> TYPE_STRING

            LuaTokenTypes.NUMBER -> TYPE_NUMBER

            // Keywords (incl. literals true/false/nil and operators and/or/not/in).
            LuaTokenTypes.AND, LuaTokenTypes.BREAK, LuaTokenTypes.CASE, LuaTokenTypes.CONTINUE,
            LuaTokenTypes.DEFAULT, LuaTokenTypes.DO, LuaTokenTypes.ELSE, LuaTokenTypes.ELSEIF,
            LuaTokenTypes.END, LuaTokenTypes.FALSE, LuaTokenTypes.FOR, LuaTokenTypes.FUNCTION,
            LuaTokenTypes.GOTO, LuaTokenTypes.IF, LuaTokenTypes.IN, LuaTokenTypes.LAMBDA,
            LuaTokenTypes.LOCAL, LuaTokenTypes.NIL, LuaTokenTypes.NOT, LuaTokenTypes.OR,
            LuaTokenTypes.REPEAT, LuaTokenTypes.RETURN, LuaTokenTypes.SWITCH, LuaTokenTypes.THEN,
            LuaTokenTypes.TRUE, LuaTokenTypes.UNTIL, LuaTokenTypes.WHEN, LuaTokenTypes.WHILE -> TYPE_KEYWORD

            else -> null
        }
    }

    private fun appendAbsoluteTokenSpans(
        out: MutableList<AbsoluteSemanticToken>,
        startLine: Int,
        startChar: Int,
        text: CharSequence,
        tokenType: Int
    ) {
        val length = text.length
        if (length == 0) return
        var line = startLine
        var col = startChar
        var index = 0
        while (index < length) {
            // Span end = next line break (or end of text).
            val end = text.indexOfAny(LINE_BREAK_CHARS, index).takeIf { it >= 0 } ?: length
            if (end > index) {
                out += AbsoluteSemanticToken(line, col, end - index, tokenType)
            }
            if (end >= length) {
                break
            }
            // Consume newline sequence (LF, CR, or CRLF).
            index = if (text[end] == '\r' && end + 1 < length && text[end + 1] == '\n') end + 2 else end + 1
            line += 1
            col = 0
        }
    }

    private fun deltaEncodeSemanticTokens(tokens: List<AbsoluteSemanticToken>): List<Int> {
        if (tokens.isEmpty()) {
            return emptyList()
        }
        val ordered = if (isMonotonic(tokens)) {
            tokens
        } else {
            tokens.sortedWith(compareBy<AbsoluteSemanticToken> { it.line }.thenBy { it.startChar })
        }
        val data = ArrayList<Int>(ordered.size * 5)
        var prevLine = 0
        var prevChar = 0
        for (token in ordered) {
            val deltaLine = token.line - prevLine
            val deltaStart = if (deltaLine == 0) token.startChar - prevChar else token.startChar
            data += deltaLine
            data += deltaStart
            data += token.length
            data += token.tokenType
            data += 0 // no modifiers in this provider
            prevLine = token.line
            prevChar = token.startChar
        }
        return data
    }

    private fun isMonotonic(tokens: List<AbsoluteSemanticToken>): Boolean {
        for (i in 1 until tokens.size) {
            val prev = tokens[i - 1]
            val curr = tokens[i]
            if (curr.line < prev.line || (curr.line == prev.line && curr.startChar < prev.startChar)) {
                return false
            }
        }
        return true
    }
}
