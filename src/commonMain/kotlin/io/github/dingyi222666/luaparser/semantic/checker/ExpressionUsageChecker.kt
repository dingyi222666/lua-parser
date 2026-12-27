package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.parser.ast.node.AssignmentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.AttributeIdentifier
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.ConstantNode
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.ForGenericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ForNumericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.GotoStatement
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.IndexExpression
import io.github.dingyi222666.luaparser.parser.ast.node.LabelStatement
import io.github.dingyi222666.luaparser.parser.ast.node.LambdaDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.parser.ast.node.StringCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableKeyString
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.SemanticWorkspaceContext
import io.github.dingyi222666.luaparser.semantic.api.DIAGNOSTIC_TAG_UNNECESSARY
import io.github.dingyi222666.luaparser.semantic.api.Diagnostic
import io.github.dingyi222666.luaparser.semantic.api.DiagnosticSeverity
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationNamespace
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.Scope
import io.github.dingyi222666.luaparser.semantic.binder.ScopeId
import io.github.dingyi222666.luaparser.semantic.binder.isVisibleAtPosition
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.IntersectionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.TypeParameterType
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeExpansion

/**
 * Expression-surface diagnostics plus value-local unused reporting.
 *
 * Unused-local policy:
 * - Report [DeclarationKind.LOCAL] value locals that are never *read* after declaration,
 *   plus local `function name() end` declarations ([DeclarationKind.FUNCTION] anchored to
 *   a local [FunctionDeclaration]) that are never read — a zero-caller local function is
 *   the same dead code an unreferenced `local f = function() end` is.
 * - Pure writes (assignment LHS) do not count as a use.
 * - Suppress `_` and names starting with `_`.
 * - Parameters, bare globals, non-local function re-binds, and loop-control names are out
 *   of scope for this code; method declarations (`function M.f()`) are
 *   [DeclarationKind.METHOD] members and stay excluded.
 * - Table field names (`{ name = ... }`) and member selectors (`.name` / `:name`) are not reads.
 */
internal class ExpressionUsageChecker(
    private val binder: BinderPassResult,
    private val workspaceContext: SemanticWorkspaceContext,
    private val evaluator: ExpressionTypeEvaluator = ExpressionTypeEvaluator(binder, workspaceContext)
) : ASTVisitor<MutableList<Diagnostic>> {
    private val memberResolver = MemberResolver(binder) { workspaceContext.analysisCheckpoint() }
    private val seenDiagnostics = linkedSetOf<String>()
    private val readLocalDeclarationIds = linkedSetOf<DeclarationId>()

    fun check(chunk: ChunkNode): List<Diagnostic> {
        val diagnostics = mutableListOf<Diagnostic>()
        workspaceContext.unresolvedLuaJavaTargets.forEach { target ->
            addDiagnostic(
                diagnostics,
                key = "luajava-target:${target.range?.start?.line}:${target.range?.start?.column}:${target.helperName}:${target.target}",
                message = "Unresolved LuaJava target '${target.target}' for ${target.helperName}.",
                range = target.range,
                // WARNING, not ERROR: hosts without android.jar / the target class on the
                // classpath still run this code fine on-device (e.g. bindClass on an
                // Android-only class), so a hard error would flag valid programs.
                // Dead WILDCARD imports are INFO: a pkg.* import is declarative scoping
                // whose members may come from workspace dex the analyzer cannot mount —
                // a different epistemic state from an explicitly written bindClass string.
                severity = if (target.fromWildcardImport) DiagnosticSeverity.INFO else DiagnosticSeverity.WARNING,
                code = LUAJAVA_TARGET_UNRESOLVED_CODE
            )
        }
        readLocalDeclarationIds.clear()
        seenDiagnostics.clear()
        // Wave O memos are per-pass: clear them so a future double check() on one
        // instance cannot suppress diagnostics for imports activated between runs.
        importRootMemo.clear()
        importedSymbolMemo.clear()
        visitChunkNode(chunk, diagnostics)
        emitUnusedLocalDiagnostics(diagnostics)
        return diagnostics
    }

    override fun visitLocalStatement(node: LocalStatement, value: MutableList<Diagnostic>) {
        // Names live in .init (declarations). Only RHS expressions in .variables can read locals.
        visitExpressionNodes(node.variables, value)
    }

    override fun visitAssignmentStatement(node: AssignmentStatement, value: MutableList<Diagnostic>) {
        // RHS (.variables) is always a read surface.
        visitExpressionNodes(node.variables, value)
        // LHS bare identifiers are pure writes (do not count as a use), except Lua 5.4
        // <const>/<close> locals cannot be reassigned. Member/index LHS still need
        // base/index walks for reads and Java member diagnostics (and mutating fields
        // of a <const> table is valid Lua 5.4).
        node.init.forEach { lhs ->
            when (lhs) {
                is Identifier -> checkImmutableLocalReassignment(lhs, value)
                else -> visitExpressionNode(lhs, value)
            }
        }
    }

    override fun visitFunctionDeclaration(node: FunctionDeclaration, value: MutableList<Diagnostic>) {
        when (val identifier = node.identifier) {
            is MemberExpression -> visitExpressionNode(identifier.base, value)
            is Identifier -> if (!node.isLocal) {
                checkImmutableLocalReassignment(identifier, value, excludeAnchor = identifier)
            }
            null -> Unit
            else -> visitExpressionNode(identifier, value)
        }
        // Parameters are out of unused-local policy; skip their declaration identifiers.
        node.body?.let { visitBlockNode(it, value) }
    }

    override fun visitLambdaDeclaration(node: LambdaDeclaration, value: MutableList<Diagnostic>) {
        // Lambda formals are not value-local declarations for this checker; only the body expression.
        visitExpressionNode(node.expression, value)
    }

    override fun visitForNumericStatement(node: ForNumericStatement, value: MutableList<Diagnostic>) {
        visitExpressionNode(node.start, value)
        visitExpressionNode(node.end, value)
        node.step?.let { visitExpressionNode(it, value) }
        // Loop-control name is a declaration, not a value-local use site.
        visitBlockNode(node.body, value)
    }

    override fun visitForGenericStatement(node: ForGenericStatement, value: MutableList<Diagnostic>) {
        visitExpressionNodes(node.iterators, value)
        // Loop-control names are declarations; do not walk them as reads.
        visitBlockNode(node.body, value)
    }

    override fun visitGotoStatement(node: GotoStatement, value: MutableList<Diagnostic>) {
        // Label names are not value-local references.
    }

    override fun visitLabelStatement(node: LabelStatement, value: MutableList<Diagnostic>) {
        // Label names are not value-local references.
    }

    override fun visitIdentifier(node: Identifier, value: MutableList<Diagnostic>) {
        val scopeId = scopeIdFor(node)
        val visibleDeclaration = findVisibleValueLocal(node.name, node.range.start, scopeId)
        if (visibleDeclaration != null) {
            markLocalRead(node, visibleDeclaration)
            return
        }
        emitUnresolvedGlobalDiagnostic(node, value)
    }

    /**
     * Per-pass memos for the POSITION-INDEPENDENT resolution layers only. Imports are
     * file-global: isImportTargetRoot and the resolveImportedSymbol/resolveImportTarget
     * lambdas return the same answer for a given name regardless of where in the file
     * the read sits. The local-scope walk (Oracle 1) is position-dependent and is NEVER
     * memoized — a name-keyed memo there poisoned later sites (reverted, 2c2c9e1).
     */
    private val importRootMemo = hashMapOf<String, Boolean>()
    private val importedSymbolMemo = hashMapOf<String, Boolean>()

    /**
     * Free-identifier (global read) diagnostic: `checker.global.unresolved`.
     *
     * Oracle — flag a READ identifier only when every resolution surface misses:
     * 1. No visible VALUE-namespace declaration ([findVisibleValueLocal] walk): locals,
     *    parameters, bare-write AST GLOBALs, non-local function GLOBALs, and BUILTIN
     *    overlay globals all resolve here.
     * 2. Not an imported symbol: [SemanticWorkspaceContext.importedSymbols] plus the
     *    composed [SemanticWorkspaceContext.resolveImportedSymbol] fallback cover explicit
     *    imports, wildcard package members (android.widget.* → TextView), and dependency
     *    export surfaces.
     * 3. Not the first segment of any active import target. AndroLua env_import installs
     *    package roots (free `android`/`com` resolve once a wildcard import activated the
     *    package). Closest available surface: wildcard activations alias by the FULL
     *    package name (key `android.widget` in importedSymbols), so the bare root is
     *    derivable from the active import keys; [SemanticWorkspaceContext.resolveImportTarget]
     *    covers engine-level dynamic targets as an extra fallback.
     *
     * Suppression policy (ordered, before flagging):
     * S1. Assignment-LHS bare identifiers never reach this path (visitAssignmentStatement
     *     skips them), so only reads of names never WRITTEN anywhere in the file can flag.
     * S2. `_`-prefixed names never flag ([isIgnoredLocalName]) — covers `_ENV`/`_G`.
     * S3. Uppercase-first names never flag: AndroLua convention for cross-file runtime
     *     globals without require edges (FileUtil in the demo corpus).
     * S4. No blanket `_ENV`-param disable: `_ENV`-param functions keep checking, because
     *     the env chains back to the global surface (the audit's corpus FN — free `h` in
     *     dingyi.lua:137 — lives inside an `_ENV`-param lambda).
     *
     * Corpus-driven tightenings (recorded in tasks/agent-runs/FIXER-UNDEF.last.txt):
     * T1. `.aly` layout documents never flag: layout tables are alyloader data — free
     *     lowercase ids inside them (searchBar/navBar/searchText) and host-page globals
     *     (refresh/search) are injected/defined by the runtime at layout-load time.
     * T2. AndroLua runtime free-id helpers missing from the overlay catalog (`apply`,
     *     primitive array constructors `int`/`long`/…) stay silent — same class as
     *     BuiltinSymbolSeeder.ANDROLUA_IMPORT_INSTALL_HELPER_GLOBALS.
     */
    private fun emitUnresolvedGlobalDiagnostic(
        node: Identifier,
        diagnostics: MutableList<Diagnostic>
    ) {
        val name = node.name
        if (isIgnoredLocalName(name)) {
            return // S2: `_`-prefixed / blank recovery names never flag.
        }
        if (name.firstOrNull()?.isUpperCase() == true) {
            return // S3: UpperCamel cross-file runtime globals without require edges.
        }
        // T1: alyloader wraps `.aly` documents as `return <table>` (LuaParser
        // .parseTopLevelTableReturn) and injects the id names as globals at layout-load time,
        // so free lowercase identifiers in layout tables are runtime-injected, not
        // unresolved user globals.
        if (workspaceContext.currentPath?.value?.endsWith(".aly") == true) {
            return
        }
        // T5: `loadlayout(t)` / `loadlayout(t, nil)` registers the layout's `id="..."`
        // views into _G at layout-load time — same epistemic state as T1, host page side.
        if (evaluator.isLoadlayoutInjectedGlobal(name)) {
            return
        }
        // T2: AndroLua runtime helpers (luajava numeric coercions, apply) that the
        // overlay catalog does not model — gated to the AndroLua flavor so plain-Lua
        // workspaces keep diagnosing typos of user globals with these plausible names.
        if ("loadlayout" in workspaceContext.overlayGlobals.globalNames &&
            name in ANDROLUA_RUNTIME_HELPER_GLOBALS
        ) {
            return
        }
        // Oracle 1 (local/parameter/GLOBAL/BUILTIN visible declaration) was already checked
        // by visitIdentifier; reaching here guarantees findVisibleValueLocal returned null.
        // Oracle 2/3 memoization: file-global layers, keyed per name for this pass.
        val importedResolved = importedSymbolMemo.getOrPut(name) {
            workspaceContext.importedSymbols.containsKey(name) ||
                workspaceContext.resolveImportedSymbol?.invoke(name) != null
        }
        if (importedResolved) {
            return // Oracle 2: active imported symbol (explicit / wildcard / dependency).
        }
        val importRoot = importRootMemo.getOrPut(name) { isImportTargetRoot(name) }
        if (importRoot) {
            return // Oracle 3: first segment of an active import target (package root).
        }
        addDiagnostic(
            diagnostics,
            key = "unresolved-global:${node.range.start.line}:${node.range.start.column}:$name",
            message = "Unresolved global '$name'.",
            range = node.range,
            // WARNING, not ERROR: AndroLua hosts inject cross-file runtime globals
            // (loadlayout ids, dependency exports) that this static surface cannot
            // always see, so a hard error would flag valid on-device programs.
            severity = DiagnosticSeverity.WARNING,
            code = GLOBAL_UNRESOLVED_CODE
        )
    }

    /**
     * True when [name] is the first segment of any active import target. Primary
     * surface: [SemanticWorkspaceContext.importedSymbols] keys, which carry full-package
     * aliases from wildcard activations (`android.widget` → root `android`). The composed
     * [SemanticWorkspaceContext.resolveImportTarget] still runs first so engine-level
     * dynamic targets resolve even when not (yet) in the active map.
     */
    private fun isImportTargetRoot(name: String): Boolean {
        if (evaluator.resolveWorkspaceImportTarget(name) != null) {
            return true
        }
        return workspaceContext.importedSymbols.keys.any { key ->
            key != name && key.substringBefore('.').substringBefore('/') == name
        }
    }

    override fun visitMemberExpression(node: MemberExpression, value: MutableList<Diagnostic>) {
        // Only the base can be a local read; the member identifier is a field/method name.
        visitExpressionNode(node.base, value)
        val baseType = evaluator.hydrateWorkspaceProviderType(evaluator.evaluate(node.base))
        if (baseType === UnknownType) {
            return
        }
        val lexicalScopeId = scopeIdFor(node)
        val resolution = memberResolver.resolveMember(
            baseType = baseType,
            memberName = node.identifier.name,
            preferMethod = node.indexer == ":",
            lexicalScopeId = lexicalScopeId
        )
        if (!resolution.isSuccess && isJavaDiagnosticSurface(resolution.baseType ?: baseType, lexicalScopeId)) {
            addDiagnostic(
                value,
                key = "member:${node.identifier.range.start.line}:${node.identifier.range.start.column}:${node.identifier.name}",
                message = "Unknown Java member '${node.identifier.name}' on ${baseType.displayName}.",
                range = node.identifier.range,
                code = MEMBER_MISSING_CODE
            )
        }
    }

    override fun visitIndexExpression(node: IndexExpression, value: MutableList<Diagnostic>) {
        visitExpressionNode(node.base, value)
        visitExpressionNode(node.index, value)
        val baseType = evaluator.hydrateWorkspaceProviderType(evaluator.evaluate(node.base))
        if (baseType === UnknownType) {
            return
        }
        val lexicalScopeId = scopeIdFor(node)
        val indexType = evaluator.evaluate(node.index)
        val resolution = memberResolver.resolveIndex(baseType, node.index, indexType, lexicalScopeId)
        if (!resolution.isSuccess && isJavaDiagnosticSurface(resolution.baseType ?: baseType, lexicalScopeId)) {
            addDiagnostic(
                value,
                key = "index:${node.index.range.start.line}:${node.index.range.start.column}:${baseType.displayName}",
                message = "Unknown Java member '${indexKeyText(node.index)}' on ${baseType.displayName}.",
                range = node.index.range,
                code = MEMBER_MISSING_CODE
            )
        }
    }

    override fun visitCallExpression(node: CallExpression, value: MutableList<Diagnostic>) {
        when (node) {
            is StringCallExpression -> visitStringCallExpression(node, value)
            is TableCallExpression -> visitTableCallExpression(node, value)
            else -> {
                visitExpressionNode(node.base, value)
                visitExpressionNodes(node.arguments, value)
            }
        }
        emitLuaJavaCallSurfaceDiagnostics(node, value)
    }

    /**
     * Dual-path LuaJava call-site diagnostics (TASK-525 dimension / TASK-593 loadLib arity)
     * that pair with the evaluator's unknown[] / silent-unknown degrades — structured
     * [Diagnostic] only, never stdout; severity ERROR is [addDiagnostic]'s default.
     */
    private fun emitLuaJavaCallSurfaceDiagnostics(node: CallExpression, value: MutableList<Diagnostic>) {
        if (evaluator.isInvalidNewArrayDimensionCall(node)) {
            addDiagnostic(
                value,
                key = "newarray-dimension:${node.range.start.line}:${node.range.start.column}",
                message = LuaJavaNewArrayDimensionDiagnostics.MESSAGE,
                range = node.range,
                code = LuaJavaNewArrayDimensionDiagnostics.CODE
            )
        }
        if (evaluator.isInvalidLoadLibArgumentCall(node)) {
            addDiagnostic(
                value,
                key = "loadlib-args:${node.range.start.line}:${node.range.start.column}",
                message = LuaJavaLoadLibArgumentDiagnostics.MESSAGE,
                range = node.range,
                code = LuaJavaLoadLibArgumentDiagnostics.CODE
            )
        }
    }


    override fun visitTableKeyString(node: TableKeyString, value: MutableList<Diagnostic>) {
        // `name = expr` field keys are literal field names, not value-local reads.
        visitExpressionNode(node.value, value)
    }

    override fun visitAttributeIdentifier(identifier: AttributeIdentifier, value: MutableList<Diagnostic>) {
        // Attribute identifiers appear only on declaration sites (local names).
    }

    private fun emitUnusedLocalDiagnostics(diagnostics: MutableList<Diagnostic>) {
        binder.declarationIndex.declarations
            .asSequence()
            .filter { declaration ->
                declaration.origin == DeclarationOrigin.AST &&
                    isUnusedLocalCandidateKind(declaration) &&
                    !isLoopControlLocal(declaration) &&
                    !isIgnoredLocalName(declaration.name) &&
                    declaration.id !in readLocalDeclarationIds
            }
            .sortedWith(
                compareBy(
                    { it.range?.start?.line ?: Int.MAX_VALUE },
                    { it.range?.start?.column ?: Int.MAX_VALUE },
                    { it.name }
                )
            )
            .forEach { declaration ->
                addDiagnostic(
                    diagnostics,
                    key = "unused-local:${declaration.id.value}:${declaration.name}",
                    message = "Unused local '${declaration.name}'.",
                    range = declaration.range,
                    // INFO, not WARNING: unused locals are editor hints, not defects. The
                    // LSP publish surface maps this to lsp Information and only publishes
                    // it while the analyzed snapshot matches the current buffer.
                    severity = DiagnosticSeverity.INFO,
                    code = UNUSED_LOCAL_CODE,
                    // Canonical LSP unused signal (DiagnosticTag.Unnecessary): clients
                    // fade/gray tagged ranges. The only tagged diagnostic today.
                    tags = listOf(DIAGNOSTIC_TAG_UNNECESSARY)
                )
            }
    }

    /**
     * Human-readable key text for index-access diagnostics: string keys are unquoted
     * (matching the member-path message shape), other constants render by value, and
     * non-constant index expressions fall back to a stable placeholder.
     */
    private fun indexKeyText(node: ExpressionNode): String {
        val constant = node as? ConstantNode ?: return "<expression>"
        return when (constant.constantType) {
            ConstantNode.TYPE.STRING -> constant.stringOf()
            else -> constant.rawValue.toString()
        }
    }

    private fun markLocalRead(node: Identifier, declaration: BinderDeclaration) {
        // FUNCTION joins LOCAL: reads of a local `function name() end` declaration must
        // mark it referenced (table-dispatch `{ readyLoad = readyLoad }` surfaces here as
        // a plain identifier read of the FUNCTION declaration; `readyLoad(self)` is the
        // ordinary call read).
        if (declaration.kind != DeclarationKind.LOCAL && declaration.kind != DeclarationKind.FUNCTION) {
            return
        }
        // Never treat the declaring identifier itself as a read.
        if (declaration.anchorNode === node) {
            return
        }
        // Mark every declaration sharing the symbol: `local f = ...; function f() end`
        // re-binds attach the re-bind declaration to the SAME symbol, and a read may
        // resolve to the re-bind — without symbol-wide marking the original would be
        // flagged unused despite the read (adversarial audit wave Z).
        declaration.symbolId?.let { symbolId ->
            binder.declarationIndex.getDeclarations(symbolId).forEach { sibling ->
                readLocalDeclarationIds += sibling.id
            }
        }
        readLocalDeclarationIds += declaration.id
    }

    /**
     * Unused-local emission candidates: [DeclarationKind.LOCAL] value locals plus local
     * `function name() end` declarations — [DeclarationKind.FUNCTION] whose anchor is the
     * name identifier of a local [FunctionDeclaration] (zero-caller local functions are
     * dead code, matching `local f = function() end`).
     *
     * Non-local `function x() end` statements re-binding an existing local/parameter
     * produce FUNCTION-kind declarations too, but their anchor carries isLocal = false:
     * they are global-surface re-bindings and stay emission-exempt. Method declarations
     * (`function M.f()`) are [DeclarationKind.METHOD] members — excluded, unchanged.
     * Builtin FUNCTION seeds carry origin BUILTIN and are already filtered by origin.
     */
    private fun isUnusedLocalCandidateKind(declaration: BinderDeclaration): Boolean {
        if (declaration.kind == DeclarationKind.LOCAL) {
            return true
        }
        if (declaration.kind != DeclarationKind.FUNCTION) {
            return false
        }
        val parent = declaration.anchorNode?.parent
        return parent is FunctionDeclaration && parent.isLocal
    }

    private fun checkImmutableLocalReassignment(
        node: Identifier,
        diagnostics: MutableList<Diagnostic>,
        excludeAnchor: Identifier? = null
    ) {
        val scopeId = scopeIdFor(node)
        val visibleDeclaration = findVisibleValueLocal(node.name, node.range.start, scopeId, excludeAnchor) ?: return
        if (visibleDeclaration.kind != DeclarationKind.LOCAL) {
            return
        }
        val attribute = (visibleDeclaration.anchorNode as? AttributeIdentifier)?.attributeName ?: return
        if (attribute != "const" && attribute != "close") {
            return
        }
        addDiagnostic(
            diagnostics,
            key = "const-reassign:${node.range.start.line}:${node.range.start.column}:${node.name}",
            message = "Cannot reassign <$attribute> variable '${node.name}'",
            range = node.range,
            severity = DiagnosticSeverity.ERROR,
            code = ASSIGNMENT_CONST_CODE
        )
    }

    private fun findVisibleValueLocal(
        name: String,
        position: Position,
        lexicalScopeId: ScopeId,
        excludeAnchor: Identifier? = null
    ): BinderDeclaration? {
        var scope: Scope? = binder.scopeGraph.getScope(lexicalScopeId)
        while (scope != null) {
            val declaration = binder.positionQueries.valueDeclarationsInScope(scope.id, name)
                .firstOrNull { candidate ->
                    (excludeAnchor == null || candidate.anchorNode !== excludeAnchor) &&
                        candidate.isVisibleAtPosition(position)
                }
            if (declaration != null) {
                return declaration
            }
            scope = scope.parentId?.let(binder.scopeGraph::getScope)
        }
        return null
    }

    private fun isLoopControlLocal(declaration: BinderDeclaration): Boolean {
        val parent = runCatching { declaration.anchorNode?.parent }.getOrNull()
        return parent is ForNumericStatement || parent is ForGenericStatement
    }

    // Blank names are parse-recovery placeholders (`local =`), `self` is the implicit
    // colon-method receiver, and `_`-prefixed names are deliberate throwaways.
    private fun isIgnoredLocalName(name: String): Boolean =
        name.isBlank() || name == "self" || name.startsWith("_")

    private fun isJavaDiagnosticSurface(type: Type, lexicalScopeId: ScopeId): Boolean {
        if (type == UnknownType) {
            return false
        }
        return when (val normalized = TypeExpansion.expandForSurface(type, lexicalScopeId, binder)) {
            is JavaClassType,
            is JavaInstanceType,
            is JavaArrayType -> true
            // Bare Lua stdlib module names (string/table/math/…) must not raise "Unknown Java
            // member" when member resolution is incomplete — they are Lua modules, not Java.
            is ClassType ->
                normalized.isJavaProviderClassReference() &&
                    normalized.name !in LUA_STDLIB_MODULE_NAMES
            is ModuleType ->
                normalized.isJavaBackedModule() &&
                    normalized.moduleName !in LUA_STDLIB_MODULE_NAMES
            is TypeParameterType -> normalized.constraint?.let { isJavaDiagnosticSurface(it, lexicalScopeId) } == true
            is UnionType -> normalized.types.isNotEmpty() && normalized.types.all { isJavaDiagnosticSurface(it, lexicalScopeId) }
            is IntersectionType -> normalized.types.any { isJavaDiagnosticSurface(it, lexicalScopeId) }
            else -> false
        }
    }

    private fun scopeIdFor(node: ExpressionNode): ScopeId {
        return binder.positionQueries.getScopeAt(node.range.start)?.id ?: binder.scopeGraph.rootScope.id
    }

    /**
     * Deduplicated emission shared by every emit site: [key] is the per-pass de-dup
     * identity ([seenDiagnostics]); the remaining parameters mirror the [Diagnostic]
     * constructor (severity defaults to ERROR, as [Diagnostic] itself does).
     */
    private fun addDiagnostic(
        diagnostics: MutableList<Diagnostic>,
        key: String,
        message: String,
        range: Range? = null,
        severity: DiagnosticSeverity = DiagnosticSeverity.ERROR,
        code: String? = null,
        tags: List<Int> = emptyList()
    ) {
        if (seenDiagnostics.add(key)) {
            diagnostics += Diagnostic(
                range = range,
                message = message,
                severity = severity,
                code = code,
                tags = tags
            )
        }
    }

    private companion object {
        const val MEMBER_MISSING_CODE = "checker.member.missing"
        const val LUAJAVA_TARGET_UNRESOLVED_CODE = "checker.luajava.target.unresolved"
        const val GLOBAL_UNRESOLVED_CODE = "checker.global.unresolved"
        const val ASSIGNMENT_CONST_CODE = "checker.assignment.const"

        /**
         * AndroLua runtime free-id helpers the builtin overlay catalog does not model.
         * Corpus sweep false positives without this set: free `int{}` primitive-array
         * constructor (demo main.lua) and free `apply(env, fn)` helper (demo
         * mods/dingyi.lua). Same helper class as
         * [io.github.dingyi222666.luaparser.semantic.binder.BuiltinSymbolSeeder.ANDROLUA_IMPORT_INSTALL_HELPER_GLOBALS];
         * kept checker-side because the overlay seed surface is catalog-owned
         * (tightening recorded in tasks/agent-runs/FIXER-UNDEF.last.txt).
         */
        private val ANDROLUA_RUNTIME_HELPER_GLOBALS = setOf(
            "apply",
            "byte", "short", "int", "long", "float", "double", "boolean", "char"
        )

        /** Lua 5.3/5.4 (+ AndroLua bit32) standard library module globals. */
        private val LUA_STDLIB_MODULE_NAMES = setOf(
            "string", "table", "math", "io", "os", "coroutine", "debug",
            "package", "utf8", "bit32"
        )
    }
}
