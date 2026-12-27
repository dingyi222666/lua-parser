package io.github.dingyi222666.luaparser.semantic.workspace

import io.github.dingyi222666.luaparser.parser.ast.node.ArrayConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.AssignmentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.BinaryExpression
import io.github.dingyi222666.luaparser.parser.ast.node.BlockNode
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.CallStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.ConstantNode
import io.github.dingyi222666.luaparser.parser.ast.node.DoStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ElseClause
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.ForGenericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ForNumericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.IfClause
import io.github.dingyi222666.luaparser.parser.ast.node.IfStatement
import io.github.dingyi222666.luaparser.parser.ast.node.IndexExpression
import io.github.dingyi222666.luaparser.parser.ast.node.LambdaDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.parser.ast.node.RepeatStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ReturnStatement
import io.github.dingyi222666.luaparser.parser.ast.node.StatementNode
import io.github.dingyi222666.luaparser.parser.ast.node.StringCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.SwitchStatement
import io.github.dingyi222666.luaparser.parser.ast.node.TableCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableKey
import io.github.dingyi222666.luaparser.parser.ast.node.TableKeyString
import io.github.dingyi222666.luaparser.parser.ast.node.UnaryExpression
import io.github.dingyi222666.luaparser.parser.ast.node.WhenStatement
import io.github.dingyi222666.luaparser.parser.ast.node.WhileStatement

object DocumentFactsCollector {
    internal data class CollectedDocumentFacts(
        val facts: DocumentFacts,
        val freeReferencedNames: Set<String>
    )

    private val LUA_JAVA_HELPER_KINDS = mapOf(
        "bindClass" to DocumentFacts.JvmClassLoadKind.BIND_CLASS_CALL,
        "newInstance" to DocumentFacts.JvmClassLoadKind.NEW_INSTANCE_CALL,
        "createProxy" to DocumentFacts.JvmClassLoadKind.CREATE_PROXY_CALL,
        "loadLib" to DocumentFacts.JvmClassLoadKind.LOAD_LIB_CALL,
        "createArray" to DocumentFacts.JvmClassLoadKind.CREATE_ARRAY_CALL
    )

    fun collect(path: VirtualPath, chunk: ChunkNode): DocumentFacts =
        collectWithFreeNames(path, chunk).facts

    internal fun collectWithFreeNames(path: VirtualPath, chunk: ChunkNode): CollectedDocumentFacts {
        val state = CollectorState(path)
        state.addPathDerivedModuleNameCandidate()
        state.visitBlock(chunk.body, functionDepth = 0)
        val returnHint = state.collectReturnHint(chunk.body.returnStatement)
        val segments = state.buildEnvironmentSegments(chunk.range.start, chunk.range.end)
        val moduleNameCandidates = state.buildModuleNameCandidates()
        val fingerprint = buildFingerprint(
            path = path,
            moduleNameCandidates = moduleNameCandidates,
            requires = state.requires,
            dynamicRequires = state.dynamicRequires,
            legacyModuleCalls = state.legacyModuleCalls,
            sourceImports = state.sourceImports,
            jvmClassLoads = state.jvmClassLoads,
            returnHint = returnHint,
            environmentSegments = segments,
            exportWriteAnchors = state.exportWriteAnchors
        )

        val facts = DocumentFacts(
            path = path,
            fingerprint = fingerprint,
            moduleNameCandidates = moduleNameCandidates,
            requires = state.requires,
            dynamicRequires = state.dynamicRequires,
            legacyModuleCalls = state.legacyModuleCalls,
            sourceImports = state.sourceImports,
            jvmClassLoads = state.jvmClassLoads,
            returnHint = returnHint,
            environmentSegments = segments,
            exportWriteAnchors = state.exportWriteAnchors,
            referencedNames = state.referencedNames,
            classLikeNames = state.classLikeNames
        )
        return CollectedDocumentFacts(facts = facts, freeReferencedNames = state.freeReferencedNames)
    }

    private class CollectorState(private val path: VirtualPath) {
        val requires = mutableListOf<DocumentFacts.RequireFact>()
        val dynamicRequires = mutableListOf<DocumentFacts.DynamicRequireFact>()
        val legacyModuleCalls = mutableListOf<DocumentFacts.LegacyModuleCallFact>()
        val sourceImports = mutableListOf<DocumentFacts.SourceImportFact>()
        val jvmClassLoads = mutableListOf<DocumentFacts.JvmClassLoadFact>()
        val exportWriteAnchors = mutableListOf<DocumentFacts.ExportWriteAnchor>()
        val referencedNames = linkedSetOf<String>()
        val freeReferencedNames = linkedSetOf<String>()
        val classLikeNames = linkedSetOf<String>()
        private val moduleNameCandidates = linkedMapOf<ModuleNameCandidateKey, DocumentFacts.ModuleNameCandidate>()
        private val topLevelSegmentTriggers = mutableListOf<DocumentFacts.LegacyModuleCallFact>()
        // Lazy per-scope maps/sets: pushing a block appends null (zero allocation) and allocates
        // only when that scope declares an alias or local variable.
        private val aliasScopes = ArrayList<MutableMap<String, DocumentFacts.JvmClassLoadKind?>?>(8).apply {
            add(null)
        }
        // Names bound to the BARE global `require` (local r = require): calls through them
        // are require facts, not unknown callees (adversarial facts audit). Per-scope
        // name -> Boolean tombstones (false = the name was re-bound to something else),
        // index-aligned with [aliasScopes]; lookup walks innermost->outermost and the
        // FIRST scope mentioning the name decides (shadowing retires outward visibility).
        private val requireAliasScopes = ArrayList<MutableMap<String, Boolean>?>(8).apply {
            add(hashMapOf("require" to true))
        }
        private val localScopes = ArrayList<HashSet<String>?>(8).apply {
            add(null)
        }
        private val functionAliasBoundaries = ArrayList<Int>(4)
        private var hasAnyAlias = false

        private fun currentAliasScope(): MutableMap<String, DocumentFacts.JvmClassLoadKind?> {
            val idx = aliasScopes.lastIndex
            return aliasScopes[idx] ?: HashMap<String, DocumentFacts.JvmClassLoadKind?>(4).also {
                aliasScopes[idx] = it
            }
        }

        private fun currentRequireAliasScope(): MutableMap<String, Boolean> {
            val idx = requireAliasScopes.lastIndex
            return requireAliasScopes[idx] ?: HashMap<String, Boolean>(4).also {
                requireAliasScopes[idx] = it
            }
        }

        private fun declareLocalName(name: String) {
            if (name == "...") return
            val idx = localScopes.lastIndex
            val set = localScopes[idx] ?: HashSet<String>(4).also { localScopes[idx] = it }
            set.add(name)
        }

        private fun isLocalBound(name: String): Boolean {
            for (i in localScopes.lastIndex downTo 0) {
                val scope = localScopes[i] ?: continue
                if (name in scope) return true
            }
            return false
        }

        fun addPathDerivedModuleNameCandidate() {
            // Primary: full virtual-path dotted name (`resources/lua/import.lua` → `resources.lua.import`).
            // Secondary: basename-only aliases used by Android-Lua package.path (`import`, `loadlayout`,
            // `layout` for `.aly`). Nested dotted basenames (e.g. `socket/url.lua` → `socket.url`) stay.
            for (moduleName in pathDerivedModuleNameCandidates(path)) {
                addModuleNameCandidate(
                    moduleName = moduleName,
                    source = DocumentFacts.ModuleNameCandidateSource.VIRTUAL_PATH
                )
            }
        }

        fun buildModuleNameCandidates(): List<DocumentFacts.ModuleNameCandidate> = moduleNameCandidates.values.toList()

        fun collectReturnHint(returnStatement: ReturnStatement?): DocumentFacts.ReturnExportShapeHint {
            if (returnStatement == null) {
                return DocumentFacts.ReturnExportShapeHint.none()
            }
            if (returnStatement.arguments.size != 1) {
                return DocumentFacts.ReturnExportShapeHint(
                    kind = DocumentFacts.ReturnExportShapeKind.MULTI_VALUE,
                    range = returnStatement.range
                )
            }

            return when (val argument = returnStatement.arguments.first()) {
                is Identifier -> DocumentFacts.ReturnExportShapeHint(
                    kind = DocumentFacts.ReturnExportShapeKind.IDENTIFIER,
                    identifierName = argument.name,
                    range = argument.range
                )

                is TableConstructorExpression -> DocumentFacts.ReturnExportShapeHint(
                    kind = DocumentFacts.ReturnExportShapeKind.TABLE_LITERAL,
                    range = argument.range
                )

                else -> DocumentFacts.ReturnExportShapeHint(
                    kind = DocumentFacts.ReturnExportShapeKind.UNKNOWN,
                    range = argument.range
                )
            }
        }

        fun buildEnvironmentSegments(documentStart: Position, documentEnd: Position): List<DocumentFacts.EnvironmentSegment> {
            val segments = mutableListOf<DocumentFacts.EnvironmentSegment>()
            var currentMode = ModuleEnvironmentMode.CHUNK
            var currentStart = documentStart
            var currentTrigger: Range? = null

            for (trigger in topLevelSegmentTriggers) {
                segments += DocumentFacts.EnvironmentSegment(
                    mode = currentMode,
                    start = currentStart,
                    end = trigger.range.end,
                    triggerRange = currentTrigger
                )
                currentMode = trigger.mode
                currentStart = trigger.range.end
                currentTrigger = trigger.range
            }

            segments += DocumentFacts.EnvironmentSegment(
                mode = currentMode,
                start = currentStart,
                end = documentEnd,
                triggerRange = currentTrigger
            )

            return segments
        }

        fun visitBlock(block: BlockNode, functionDepth: Int) {
            for (statement in block.statements) {
                visitStatement(statement, functionDepth)
            }
            block.returnStatement?.arguments?.forEach { visitExpression(it, functionDepth) }
        }

        private fun visitStatement(statement: StatementNode, functionDepth: Int) {
            when (statement) {
                is LocalStatement -> {
                    for (rhs in statement.variables) {
                        visitExpression(rhs, functionDepth)
                    }
                    for (lhs in statement.init) {
                        declareLocalName(lhs.name)
                    }
                    collectLocalAliases(statement)
                }

                is AssignmentStatement -> {
                    for (target in statement.init) {
                        if (functionDepth == 0) {
                            collectAssignmentAnchor(target)
                        }
                        if (target !is Identifier) {
                            visitExpression(target, functionDepth)
                        }
                    }
                    for (rhs in statement.variables) {
                        visitExpression(rhs, functionDepth)
                    }
                    collectAssignmentAliases(statement)
                }

                is CallStatement -> {
                    visitExpression(statement.expression, functionDepth, isTopLevelStatementCall = functionDepth == 0)
                }

                is FunctionDeclaration -> {
                    if (functionDepth == 0) {
                        collectFunctionAnchor(statement)
                    }
                    if (statement.isLocal) {
                        (statement.identifier as? Identifier)?.let { declareLocalName(it.name) }
                    }
                    collectFunctionAliasShadow(statement)
                    statement.identifier?.let {
                        if (!(statement.isLocal && it is Identifier)) visitExpression(it, functionDepth)
                    }
                    statement.body?.let { body ->
                        withAliasScope(isFunctionBoundary = true) {
                            if ((statement.identifier as? MemberExpression)?.indexer == ":") {
                                declareLocalName("self")
                            }
                            for (param in statement.params) {
                                declareLocalName(param.name)
                                declareLocalAlias(param.name, null)
                            }
                            visitBlock(body, functionDepth + 1)
                        }
                    }
                }

                is IfStatement -> {
                    for (cause in statement.causes) {
                        visitIfClause(cause, functionDepth)
                    }
                }

                is DoStatement -> withAliasScope { visitBlock(statement.body, functionDepth) }
                is WhileStatement -> {
                    visitExpression(statement.condition, functionDepth)
                    withAliasScope { visitBlock(statement.body, functionDepth) }
                }

                is RepeatStatement -> {
                    // In Lua, locals declared inside repeat-body remain visible in until-condition,
                    // while alias scopes close after the body to preserve existing alias semantics.
                    localScopes.add(null)
                    try {
                        withAliasScopeOnly { visitBlock(statement.body, functionDepth) }
                        visitExpression(statement.condition, functionDepth)
                    } finally {
                        localScopes.removeAt(localScopes.lastIndex)
                    }
                }

                is ForNumericStatement -> {
                    visitExpression(statement.start, functionDepth)
                    visitExpression(statement.end, functionDepth)
                    statement.step?.let { visitExpression(it, functionDepth) }
                    withAliasScope {
                        declareLocalName(statement.variable.name)
                        declareLocalAlias(statement.variable.name, null)
                        visitBlock(statement.body, functionDepth)
                    }
                }

                is ForGenericStatement -> {
                    for (iter in statement.iterators) {
                        visitExpression(iter, functionDepth)
                    }
                    withAliasScope {
                        for (variable in statement.variables) {
                            declareLocalName(variable.name)
                            declareLocalAlias(variable.name, null)
                        }
                        visitBlock(statement.body, functionDepth)
                    }
                }

                is WhenStatement -> {
                    visitExpression(statement.condition, functionDepth)
                    visitStatement(statement.ifCause, functionDepth)
                    statement.elseCause?.let { visitStatement(it, functionDepth) }
                }

                is SwitchStatement -> {
                    visitExpression(statement.condition, functionDepth)
                    for (cause in statement.causes) {
                        when (cause) {
                            is io.github.dingyi222666.luaparser.parser.ast.node.CaseCause -> {
                                for (cond in cause.conditions) {
                                    visitExpression(cond, functionDepth)
                                }
                                withAliasScope { visitBlock(cause.body, functionDepth) }
                            }

                            is io.github.dingyi222666.luaparser.parser.ast.node.DefaultCause -> {
                                withAliasScope { visitBlock(cause.body, functionDepth) }
                            }
                        }
                    }
                }
            }
        }

        private fun visitIfClause(clause: IfClause, functionDepth: Int) {
            if (clause !is ElseClause) {
                visitExpression(clause.condition, functionDepth)
            }
            withAliasScope { visitBlock(clause.body, functionDepth) }
        }

        private fun visitExpression(
            expression: ExpressionNode,
            functionDepth: Int,
            isTopLevelStatementCall: Boolean = false
        ) {
            when (expression) {
                is Identifier -> {
                    val name = expression.name
                    referencedNames += name
                    if (!isLocalBound(name)) {
                        freeReferencedNames += name
                    }
                }
                is StringCallExpression, is TableCallExpression -> {
                    // Compact short-call nodes are CallExpression subclasses. Collect once using the
                    // specialized node, then walk only the semantic base/arguments.
                    collectCallFacts(expression, isTopLevel = isTopLevelStatementCall)
                    visitExpression(effectiveCallBase(expression), functionDepth)
                    for (arg in callArguments(expression)) {
                        visitExpression(arg, functionDepth)
                    }
                }

                is CallExpression -> {
                    (effectiveCallBase(expression) as? Identifier)?.name
                        ?.takeIf(::isUpperCamelClassCandidate)
                        ?.let(classLikeNames::add)
                    collectCallFacts(expression, isTopLevel = isTopLevelStatementCall)
                    val compactBase = expression.base
                    if (compactBase is StringCallExpression || compactBase is TableCallExpression) {
                        // Nested compact wrapper already contributed its arguments to this call.
                        // Walk only the semantic callee and the merged argument list so nested
                        // compact CallExpression subclasses are not collected a second time.
                        visitExpression(effectiveCallBase(expression), functionDepth)
                        for (arg in callArguments(expression)) {
                            visitExpression(arg, functionDepth)
                        }
                    } else {
                        visitExpression(expression.base, functionDepth)
                        for (arg in expression.arguments) {
                            visitExpression(arg, functionDepth)
                        }
                    }
                }

                is MemberExpression -> {
                    // Only the innermost MemberExpression whose base is an Identifier needs the
                    // class-like check; visiting expression.base traverses all nested members in O(1)/node.
                    val baseId = expression.base as? Identifier
                    if (baseId != null && isUpperCamelClassCandidate(baseId.name)) {
                        classLikeNames.add(baseId.name)
                    }
                    visitExpression(expression.base, functionDepth)
                }
                is IndexExpression -> {
                    visitExpression(expression.base, functionDepth)
                    visitExpression(expression.index, functionDepth)
                }

                is UnaryExpression -> visitExpression(expression.arg, functionDepth)
                is BinaryExpression -> {
                    expression.left?.let { visitExpression(it, functionDepth) }
                    expression.right?.let { visitExpression(it, functionDepth) }
                }

                is TableConstructorExpression -> {
                    for (field in expression.fields) {
                        visitTableKey(field, functionDepth)
                    }
                }
                is ArrayConstructorExpression -> {
                    for (v in expression.values) {
                        visitExpression(v, functionDepth)
                    }
                }
                is LambdaDeclaration -> withAliasScope {
                    for (param in expression.params) {
                        declareLocalName(param.name)
                        declareLocalAlias(param.name, null)
                    }
                    visitExpression(expression.expression, functionDepth + 1)
                }
                is FunctionDeclaration -> expression.body?.let { body ->
                    withAliasScope(isFunctionBoundary = true) {
                        for (param in expression.params) {
                            declareLocalName(param.name)
                            declareLocalAlias(param.name, null)
                        }
                        visitBlock(body, functionDepth + 1)
                    }
                }
            }
        }

        private fun visitTableKey(field: TableKey, functionDepth: Int) {
            if (field !is TableKeyString) visitExpression(field.key, functionDepth)
            visitExpression(field.value, functionDepth)
        }

        private fun collectCallFacts(call: CallExpression, isTopLevel: Boolean) {
            val callBase = effectiveCallBase(call)
            if (isLuaJavaHelperColonMember(callBase)) {
                return
            }
            when (callBase) {
                is Identifier -> {
                    val calleeName = callBase.name
                    when {
                        // Bare `require` resolves through the alias tombstones too: the file-scope
                        // seed makes it true unless a local re-bind wrote a false tombstone over
                        // the name (`local require = print; require("x")` must NOT fabricate a
                        // require fact). A hard-coded name check would short-circuit that lookup.
                        isRequireAliasCall(calleeName) -> collectRequireFact(call)
                        calleeName == "module" -> extractLegacyModuleCall(call, isTopLevel)?.let { fact ->
                            legacyModuleCalls += fact
                            addModuleNameCandidate(
                                moduleName = fact.moduleName,
                                source = DocumentFacts.ModuleNameCandidateSource.LEGACY_MODULE_CALL,
                                range = fact.range
                            )
                            if (fact.isTopLevel) {
                                topLevelSegmentTriggers += fact
                            }
                        }
                        else -> jvmClassLoadKindForIdentifier(calleeName)?.let { kind ->
                            collectJvmClassLoadFact(call, kind)
                        }
                    }
                }
                is MemberExpression -> {
                    if (callBase.indexer != ".") return
                    val baseId = callBase.base as? Identifier ?: return
                    if (baseId.name != "luajava") return
                    val helperKind = LUA_JAVA_HELPER_KINDS[callBase.identifier.name] ?: return
                    if (hasAnyAlias && isAliasDeclared("luajava")) return
                    collectJvmClassLoadFact(call, helperKind)
                }
            }
        }

        private fun collectRequireFact(call: CallExpression) {
            val firstArgument = callArguments(call).firstOrNull()
            val stringArgument = firstArgument as? ConstantNode
            if (stringArgument != null && stringArgument.constantType == ConstantNode.TYPE.STRING) {
                val moduleName = stringArgument.stringOf()
                requires += DocumentFacts.RequireFact(
                    moduleName = moduleName,
                    range = call.range
                )
                return
            }

            dynamicRequires += DocumentFacts.DynamicRequireFact(
                kind = if (firstArgument == null) {
                    DocumentFacts.DynamicRequireKind.MISSING_ARGUMENT
                } else {
                    DocumentFacts.DynamicRequireKind.NON_STRING_LITERAL
                },
                range = call.range
            )
        }

        private fun collectLocalAliases(statement: LocalStatement) {
            // LocalStatement: .init = names/LHS, .variables = RHS (AST quirk).
            statement.init.forEachIndexed { index, identifier ->
                val value = statement.variables.getOrNull(index)
                // Android-Lua helpers (loadlayout/loadmenu) capture globals with identity
                // rebinds such as `local luajava = luajava` then `local bindClass = luajava.bindClass`.
                // Registering a null-kind shadow for that identity would blank every `luajava.*`
                // helper via isAliasDeclared and yield empty jvmClassLoads (ViewGroup got []).
                if (isIdentityAliasRebind(identifier.name, value)) {
                    return@forEachIndexed
                }
                // `local luajava = require "luajava"` re-binds the module global from its
                // own loader — identity-equivalent to `local luajava = luajava`: a null-kind
                // shadow here would blank every luajava.* helper fact (adversarial audit).
                if (value != null && extractRequireString(value) == identifier.name) {
                    // The name now holds a module value, not the bare loader: retire the
                    // require-alias tombstone BEFORE the alias-kind skip so a prior true
                    // (`local r = require` then `local r = require "r"`) does not leak
                    // through the re-bind. The null-kind shadow skip itself stays.
                    currentRequireAliasScope()[identifier.name] = false
                    return@forEachIndexed
                }
                // `local r = require` binds the bare global loader: calls through r are
                // require facts, not unknown callees. A rebind whose RHS still READS
                // bare require (local require = require or print — polyfill idiom)
                // keeps the seed alive; anything else retires it.
                val readsReq = readsBareRequire(value)
                if (readsReq || isRequireAliasMentioned(identifier.name)) {
                    currentRequireAliasScope()[identifier.name] = readsReq
                }
                declareLocalAlias(identifier.name, value?.let(::jvmClassLoadKindForAliasExpression))
            }
        }

        private fun collectAssignmentAliases(statement: AssignmentStatement) {
            // AssignmentStatement: .init = LHS, .variables = RHS (AST quirk).
            statement.init.forEachIndexed { index, target ->
                val identifier = target as? Identifier ?: return@forEachIndexed
                val value = statement.variables.getOrNull(index)
                if (isIdentityAliasRebind(identifier.name, value)) {
                    return@forEachIndexed
                }
                // Same self-require identity exemption as collectLocalAliases.
                if (value != null && extractRequireString(value) == identifier.name) {
                    // Retire the tombstone where the alias entry lives (boundary targeting,
                    // mirroring the writer below) BEFORE the alias-kind skip: `r = require "r"`
                    // replaces the bare loader with a module value, so later calls through
                    // the name are no longer require facts.
                    requireAliasScopeForWrite(identifier.name)[identifier.name] = false
                    return@forEachIndexed
                }
                // Mirror assignAlias's boundary targeting: a bare rebind inside a nested
                // block rewrites the OUTER scope's registration, so the tombstone must be
                // written where the alias entry lives (adversarial audit wave X).
                val readsReq = readsBareRequire(value)
                if (readsReq || isRequireAliasMentioned(identifier.name)) {
                    requireAliasScopeForWrite(identifier.name)[identifier.name] = readsReq
                }
                assignAlias(identifier.name, value?.let(::jvmClassLoadKindForAliasExpression))
            }
        }

        /**
         * True when [value] still READS the bare global `require` somewhere (binary
         * expressions like `require or print`, parenthesized forms) — the rebind keeps
         * the real loader alive, so the require-alias seed must not retire.
         */
        private fun readsBareRequire(value: ExpressionNode?): Boolean {
            val current = value ?: return false
            when (current) {
                is Identifier -> return current.name == "require"
                is io.github.dingyi222666.luaparser.parser.ast.node.UnaryExpression ->
                    return readsBareRequire(current.arg)
                is io.github.dingyi222666.luaparser.parser.ast.node.BinaryExpression ->
                    return readsBareRequire(current.left) || readsBareRequire(current.right)
            }
            return false
        }

        /**
         * True for `local x = x` / `x = x` identity captures of the outer binding.
         * These must not register a null-kind local shadow for LuaJava helper resolution.
         */
        private fun isIdentityAliasRebind(aliasName: String, value: ExpressionNode?): Boolean {
            val identifier = value as? Identifier ?: return false
            return identifier.name == aliasName
        }

        private fun collectFunctionAliasShadow(function: FunctionDeclaration) {
            val identifier = function.identifier as? Identifier ?: return
            // Non-local `function r() end` re-binds through assignAlias's boundary
            // targeting — the tombstone must land on the same scope, not last() (the
            // do-block tombstone would pop while the null-kind shadow persists).
            if (isRequireAliasMentioned(identifier.name)) {
                if (function.isLocal) {
                    currentRequireAliasScope()[identifier.name] = false
                } else {
                    requireAliasScopeForWrite(identifier.name)[identifier.name] = false
                }
            }
            if (function.isLocal) {
                declareLocalAlias(identifier.name, null)
            } else {
                assignAlias(identifier.name, null)
            }
        }

        private fun declareLocalAlias(aliasName: String, kind: DocumentFacts.JvmClassLoadKind?) {
            if (kind != null || hasAnyAlias || aliasName == "import" || aliasName == "luajava") {
                hasAnyAlias = true
                currentAliasScope()[aliasName] = kind
            }
            // Params, loop vars, and every other local binding tombstone the require
            // alias unless THIS scope already bound it to the bare global loader
            // (the bare-require true writers run immediately before this call).
            if (isRequireAliasMentioned(aliasName) && requireAliasScopes.last()?.get(aliasName) != true) {
                currentRequireAliasScope()[aliasName] = false
            }
        }

        private fun assignAlias(aliasName: String, kind: DocumentFacts.JvmClassLoadKind?) {
            if (kind == null && !hasAnyAlias && aliasName != "import" && aliasName != "luajava") {
                return
            }
            hasAnyAlias = true
            val boundaryIndex = if (functionAliasBoundaries.isEmpty()) 0 else functionAliasBoundaries[functionAliasBoundaries.lastIndex]
            var targetIdx = boundaryIndex
            for (i in aliasScopes.lastIndex downTo boundaryIndex) {
                val scope = aliasScopes[i] ?: continue
                if (aliasName in scope) {
                    targetIdx = i
                    break
                }
            }
            val targetScope = aliasScopes[targetIdx]
                ?: HashMap<String, DocumentFacts.JvmClassLoadKind?>(4).also { aliasScopes[targetIdx] = it }
            targetScope[aliasName] = kind
        }

        private inline fun <T> withAliasScopeOnly(
            isFunctionBoundary: Boolean = false,
            block: () -> T
        ): T {
            aliasScopes.add(null)
            requireAliasScopes.add(null)
            if (isFunctionBoundary) {
                functionAliasBoundaries.add(aliasScopes.lastIndex)
            }
            return try {
                block()
            } finally {
                if (isFunctionBoundary) {
                    functionAliasBoundaries.removeAt(functionAliasBoundaries.lastIndex)
                }
                aliasScopes.removeAt(aliasScopes.lastIndex)
                requireAliasScopes.removeAt(requireAliasScopes.lastIndex)
            }
        }

        private inline fun <T> withAliasScope(
            isFunctionBoundary: Boolean = false,
            block: () -> T
        ): T {
            localScopes.add(null)
            aliasScopes.add(null)
            requireAliasScopes.add(null)
            if (isFunctionBoundary) {
                functionAliasBoundaries.add(aliasScopes.lastIndex)
            }
            return try {
                block()
            } finally {
                if (isFunctionBoundary) {
                    functionAliasBoundaries.removeAt(functionAliasBoundaries.lastIndex)
                }
                aliasScopes.removeAt(aliasScopes.lastIndex)
                requireAliasScopes.removeAt(requireAliasScopes.lastIndex)
                localScopes.removeAt(localScopes.lastIndex)
            }
        }

        private fun jvmClassLoadKindForAliasExpression(expression: ExpressionNode): DocumentFacts.JvmClassLoadKind? {
            if (extractRequireString(expression) == "import") {
                return DocumentFacts.JvmClassLoadKind.IMPORT_CALL
            }
            if (isLuaJavaHelperColonMember(expression)) {
                return null
            }
            return when (expression) {
                is Identifier -> jvmClassLoadKindForIdentifier(expression.name)
                is MemberExpression -> {
                    if (expression.indexer != ".") return null
                    val baseId = expression.base as? Identifier ?: return null
                    if (baseId.name != "luajava") return null
                    val helperKind = LUA_JAVA_HELPER_KINDS[expression.identifier.name] ?: return null
                    if (hasAnyAlias && isAliasDeclared("luajava")) null else helperKind
                }
                else -> null
            }
        }

        private fun isLuaJavaHelperColonMember(expression: ExpressionNode): Boolean {
            val member = expression as? MemberExpression ?: return false
            return member.indexer == ":" &&
                member.identifier.name in LUA_JAVA_HELPER_KINDS &&
                identifierName(member.base) == "luajava"
        }

        private fun jvmClassLoadKindForIdentifier(calleeName: String): DocumentFacts.JvmClassLoadKind? {
            if (hasAnyAlias) {
                for (i in aliasScopes.lastIndex downTo 0) {
                    val scope = aliasScopes[i] ?: continue
                    if (calleeName in scope) {
                        return scope[calleeName]
                    }
                }
            }
            return if (calleeName == "import") DocumentFacts.JvmClassLoadKind.IMPORT_CALL else null
        }

        private fun isAliasDeclared(aliasName: String): Boolean {
            for (i in aliasScopes.lastIndex downTo 0) {
                val scope = aliasScopes[i] ?: continue
                if (aliasName in scope) return true
            }
            return false
        }

        private fun isRequireAliasMentioned(name: String): Boolean {
            for (i in requireAliasScopes.lastIndex downTo 0) {
                val scope = requireAliasScopes[i] ?: continue
                if (name in scope) return true
            }
            return false
        }

        /**
         * True when [calleeName] is bound to the bare global `require` in the nearest
         * scope that mentions it. Tombstoned rebinds (false) retire outward visibility,
         * mirroring [jvmClassLoadKindForIdentifier]'s innermost-to-outermost walk.
         */
        private fun requireAliasScopeForWrite(aliasName: String): MutableMap<String, Boolean> {
            val boundaryIndex = if (functionAliasBoundaries.isEmpty()) 0 else functionAliasBoundaries[functionAliasBoundaries.lastIndex]
            var targetIdx = boundaryIndex
            for (i in requireAliasScopes.lastIndex downTo boundaryIndex) {
                val scope = requireAliasScopes[i] ?: continue
                if (aliasName in scope) {
                    targetIdx = i
                    break
                }
            }
            return requireAliasScopes[targetIdx]
                ?: HashMap<String, Boolean>(4).also { requireAliasScopes[targetIdx] = it }
        }

        private fun isRequireAliasCall(calleeName: String): Boolean {
            for (i in requireAliasScopes.lastIndex downTo 0) {
                val scope = requireAliasScopes[i] ?: continue
                if (calleeName in scope) {
                    return scope.getValue(calleeName)
                }
            }
            return false
        }

        private fun collectJvmClassLoadFact(
            call: CallExpression,
            kind: DocumentFacts.JvmClassLoadKind
        ) {
            val targets = when (kind) {
                DocumentFacts.JvmClassLoadKind.IMPORT_CALL -> extractImportTargets(call)
                DocumentFacts.JvmClassLoadKind.BIND_CLASS_CALL,
                DocumentFacts.JvmClassLoadKind.NEW_INSTANCE_CALL,
                DocumentFacts.JvmClassLoadKind.LOAD_LIB_CALL,
                DocumentFacts.JvmClassLoadKind.CREATE_ARRAY_CALL -> extractStringTargets(call)
                DocumentFacts.JvmClassLoadKind.CREATE_PROXY_CALL -> extractCreateProxyTargets(call)
            }
            if (targets.isEmpty()) {
                return
            }
            if (kind == DocumentFacts.JvmClassLoadKind.IMPORT_CALL) {
                targets.forEach { target ->
                    sourceImports += DocumentFacts.SourceImportFact(
                        target = target,
                        range = call.range
                    )
                }
            }
            val classLoadTargets = if (kind == DocumentFacts.JvmClassLoadKind.IMPORT_CALL) {
                targets.filterNot(::isWildcardImportTarget)
            } else {
                targets
            }
            classLoadTargets.forEach { target ->
                jvmClassLoads += DocumentFacts.JvmClassLoadFact(
                    target = target,
                    kind = kind,
                    range = call.range
                )
            }
        }

        private fun addModuleNameCandidate(
            moduleName: String,
            source: DocumentFacts.ModuleNameCandidateSource,
            range: Range? = null
        ) {
            val key = ModuleNameCandidateKey(moduleName = moduleName, source = source)
            if (key !in moduleNameCandidates) {
                moduleNameCandidates[key] = DocumentFacts.ModuleNameCandidate(
                    moduleName = moduleName,
                    source = source,
                    range = range
                )
            }
        }

        private fun extractLegacyModuleCall(
            call: CallExpression,
            isTopLevel: Boolean
        ): DocumentFacts.LegacyModuleCallFact? {
            val moduleName = extractStringArgument(call) ?: return null
            val mode = when (call.arguments.size) {
                1 -> ModuleEnvironmentMode.LEGACY_MODULE
                2 -> if (isPackageSeeAll(call.arguments[1])) ModuleEnvironmentMode.LEGACY_MODULE_SEEALL else return null
                else -> return null
            }

            return DocumentFacts.LegacyModuleCallFact(
                moduleName = moduleName,
                mode = mode,
                range = call.range,
                isTopLevel = isTopLevel
            )
        }

        private fun collectAssignmentAnchor(target: ExpressionNode) {
            val identifier = target as? Identifier
            if (identifier != null) {
                exportWriteAnchors += DocumentFacts.ExportWriteAnchor(
                    rootIdentifier = identifier.name,
                    accessPath = emptyList(),
                    kind = DocumentFacts.ExportWriteAnchorKind.BARE_ASSIGNMENT,
                    range = target.range
                )
                return
            }

            when (val access = extractAccessPath(target)) {
                is AccessPath.Member -> exportWriteAnchors += DocumentFacts.ExportWriteAnchor(
                    rootIdentifier = access.rootIdentifier,
                    accessPath = access.path,
                    kind = DocumentFacts.ExportWriteAnchorKind.MEMBER_ASSIGNMENT,
                    range = target.range
                )

                is AccessPath.Index -> exportWriteAnchors += DocumentFacts.ExportWriteAnchor(
                    rootIdentifier = access.rootIdentifier,
                    accessPath = access.path,
                    kind = DocumentFacts.ExportWriteAnchorKind.INDEX_ASSIGNMENT,
                    range = target.range
                )

                null -> Unit
            }
        }

        private fun collectFunctionAnchor(function: FunctionDeclaration) {
            val identifier = function.identifier ?: return
            val bareIdentifier = identifier as? Identifier
            if (bareIdentifier != null && !function.isLocal) {
                exportWriteAnchors += DocumentFacts.ExportWriteAnchor(
                    rootIdentifier = bareIdentifier.name,
                    accessPath = emptyList(),
                    kind = DocumentFacts.ExportWriteAnchorKind.BARE_FUNCTION_DECLARATION,
                    range = identifier.range
                )
                return
            }

            val access = extractAccessPath(identifier) ?: return
            exportWriteAnchors += DocumentFacts.ExportWriteAnchor(
                rootIdentifier = access.rootIdentifier,
                accessPath = access.path,
                kind = DocumentFacts.ExportWriteAnchorKind.FUNCTION_DECLARATION,
                range = identifier.range
            )
        }
    }

    private sealed class AccessPath {
        abstract val rootIdentifier: String
        abstract val path: List<String>

        data class Member(
            override val rootIdentifier: String,
            override val path: List<String>
        ) : AccessPath()

        data class Index(
            override val rootIdentifier: String,
            override val path: List<String>
        ) : AccessPath()
    }

    private data class ModuleNameCandidateKey(
        val moduleName: String,
        val source: DocumentFacts.ModuleNameCandidateSource
    )

    private fun identifierName(expression: ExpressionNode): String? =
        (expression as? Identifier)?.name

    private fun isUpperCamelClassCandidate(name: String): Boolean {
        if (name.isEmpty()) return false
        val first = name[0]
        if (!first.isUpperCase() || !first.isLetter()) return false
        for (i in 1 until name.length) {
            val ch = name[i]
            if (!ch.isLetterOrDigit() && ch != '_') return false
        }
        return true
    }

    private fun effectiveCallBase(call: CallExpression): ExpressionNode {
        return unwrapCompactCallBase(call.base)
    }

    private fun unwrapCompactCallBase(expression: ExpressionNode): ExpressionNode {
        var current = expression
        while (true) {
            current = when (current) {
                is StringCallExpression -> current.base
                is TableCallExpression -> current.base
                else -> return current
            }
        }
    }

    private fun callArguments(call: CallExpression): List<ExpressionNode> {
        val base = call.base
        if (base !is StringCallExpression && base !is TableCallExpression) {
            return call.arguments
        }
        return buildList {
            fun appendFrom(expression: ExpressionNode) {
                when (expression) {
                    is StringCallExpression -> {
                        appendFrom(expression.base)
                        addAll(expression.arguments)
                    }
                    is TableCallExpression -> {
                        appendFrom(expression.base)
                        addAll(expression.arguments)
                    }
                    is CallExpression -> {
                        val nestedBase = expression.base
                        if (nestedBase is StringCallExpression || nestedBase is TableCallExpression) {
                            appendFrom(nestedBase)
                        }
                        addAll(expression.arguments)
                    }
                }
            }
            appendFrom(call)
        }
    }

    private fun extractStringTargets(call: CallExpression): List<String> {
        return extractStringTargets(callArguments(call).firstOrNull())
    }

    private fun extractCreateProxyTargets(call: CallExpression): List<String> {
        val arguments = callArguments(call)
        if (arguments.isEmpty()) {
            return emptyList()
        }
        return arguments.flatMap { argument ->
            extractStringTargets(argument).flatMap(::splitCreateProxyTargetList)
        }
    }

    private fun extractImportTargets(call: CallExpression): List<String> {
        // AndroLua import accepts multiple targets per call (`import("a.*", "b.*")`, chained
        // compact-call forms, tables, arrays). Every argument — not just the first — feeds the
        // same per-argument parse path so all string-literal targets activate.
        return callArguments(call).flatMap { argument ->
            when (argument) {
                is ArrayConstructorExpression -> argument.values.flatMap(::extractStringTargets)
                is TableConstructorExpression -> argument.fields
                    .filter(::isImplicitTableSequenceField)
                    .flatMap { extractStringTargets(it.value) }
                else -> extractStringTargets(argument)
            }
        }
    }

    /**
     * True only for list/array fields written as bare values (`"java.io.File"`), not
     * named keys (`ignored = ...`) or explicit sparse numeric keys (`[3] = ...`).
     *
     * The parser synthesizes ConstantNode.INTERGER keys for implicit array slots and
     * marks those keys with a zero-width range (start == end). Explicit bracket keys
     * keep a non-degenerate source range over the key expression and must not be
     * collected as import targets.
     */
    private fun isImplicitTableSequenceField(field: TableKey): Boolean {
        if (field is TableKeyString) {
            return false
        }
        val key = field.key as? ConstantNode ?: return false
        if (key.constantType != ConstantNode.TYPE.INTERGER) {
            return false
        }
        // Synthetic implicit array keys are zero-width; explicit [n] keys span source text.
        return key.range.start == key.range.end
    }

    private fun extractStringTargets(expression: ExpressionNode?): List<String> {
        val constant = expression as? ConstantNode ?: return emptyList()
        if (constant.constantType != ConstantNode.TYPE.STRING) {
            return emptyList()
        }
        return listOf(constant.stringOf())
    }

    private fun isWildcardImportTarget(target: String): Boolean {
        return target.endsWith(".*")
    }

    private fun extractStringArgument(call: CallExpression): String? {
        return extractStringTargets(call).singleOrNull()
    }

    private fun extractRequireString(expression: ExpressionNode): String? {
        val call = expression as? CallExpression ?: return null
        val base = effectiveCallBase(call) as? Identifier ?: return null
        if (base.name != "require") {
            return null
        }
        return extractStringArgument(call)
    }

    private fun isPackageSeeAll(expression: ExpressionNode): Boolean {
        val member = expression as? MemberExpression ?: return false
        val base = member.base as? Identifier ?: return false
        return base.name == "package" && member.identifier.name == "seeall" && member.indexer == "."
    }

    private fun extractAccessPath(expression: ExpressionNode): AccessPath? {
        val base = extractAccessPathSegments(expression) ?: return null
        if (base.segments.isEmpty()) {
            return null
        }
        return if (expression is IndexExpression) {
            AccessPath.Index(base.rootIdentifier, base.segments)
        } else {
            AccessPath.Member(base.rootIdentifier, base.segments)
        }
    }


    /**
     * Path-derived module names for workspace providers.
     *
     * Always includes the full slash→dot path module name when present. For nested
     * Android-Lua trees (`resources/lua/…`, `assets/…`), also claims leaf / relative
     * basename module names that runtime `package.path` searchers resolve (`import`,
     * `loadlayout`, `socket.url`, `layout` for `.aly`).
     */
    private fun pathDerivedModuleNameCandidates(path: VirtualPath): List<String> {
        val primary = deriveModuleNameFromPath(path) ?: return emptyList()
        val names = linkedSetOf(primary)
        val normalized = path.value.replace('\\', '/')
        // Package entry files claim both their package and explicit entry module names.
        if (normalized.endsWith("/init.lua") || normalized == "init.lua" ||
            normalized.endsWith("/index.lua") || normalized == "index.lua"
        ) {
            val withEntry = when {
                normalized == "init.lua" -> "init"
                normalized == "index.lua" -> "index"
                else -> normalized.removeSuffix(".lua").replace('/', '.')
            }
            if (withEntry.isNotEmpty()) {
                names += withEntry
            }
        }
        // Basename / package-relative aliases only for Android-Lua full-tree layouts so
        // simple harness paths (`pkg/runtime.lua`, `import.lua`) keep a single candidate.
        val isAndroidLuaTree =
            normalized.startsWith("resources/") ||
                normalized.startsWith("assets/") ||
                normalized.startsWith("lua/")
        if (!isAndroidLuaTree) {
            return names.toList()
        }
        val withoutExt = when {
            normalized.endsWith("/init.lua") -> normalized.removeSuffix("/init.lua")
            normalized.endsWith("/index.lua") -> normalized.removeSuffix("/index.lua")
            normalized == "init.lua" || normalized == "index.lua" -> ""
            normalized.endsWith(".lua") -> normalized.removeSuffix(".lua")
            normalized.endsWith(".aly") -> normalized.removeSuffix(".aly")
            else -> normalized
        }
        if (withoutExt.isEmpty()) {
            return names.toList()
        }
        val segments = withoutExt.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            return names.toList()
        }
        // Leaf basename (import.lua → import; layout.aly → layout).
        names += segments.last()
        // Nested package under any directory (socket/url.lua → socket.url).
        if (segments.size >= 2) {
            names += segments.takeLast(2).joinToString(".")
        }
        // Package-relative names under common Android-Lua roots so require("import")
        // maps to resources/lua/import.lua rather than only resources.lua.import.
        for (rootPrefix in listOf("resources/lua", "resources", "assets", "lua")) {
            val prefix = "$rootPrefix/"
            if (withoutExt.startsWith(prefix)) {
                val relative = withoutExt.removePrefix(prefix)
                if (relative.isNotEmpty()) {
                    names += relative.replace('/', '.')
                }
            }
        }
        return names.filter { it.isNotEmpty() }.toList()
    }

    private fun deriveModuleNameFromPath(path: VirtualPath): String? {
        val normalized = path.value
        return when {
            normalized.endsWith("/init.lua") -> normalized.removeSuffix("/init.lua").replace('/', '.').ifEmpty { null }
            normalized.endsWith("/index.lua") -> normalized.removeSuffix("/index.lua").replace('/', '.').ifEmpty { null }
            normalized == "init.lua" || normalized == "index.lua" -> null
            normalized.endsWith(".lua") -> normalized.removeSuffix(".lua").replace('/', '.')
            // Android-Lua layout modules (.aly) are require()-able without a .lua suffix.
            normalized.endsWith(".aly") -> normalized.removeSuffix(".aly").replace('/', '.')
            else -> normalized.replace('/', '.')
        }
    }

    private fun buildFingerprint(
        path: VirtualPath,
        moduleNameCandidates: List<DocumentFacts.ModuleNameCandidate>,
        requires: List<DocumentFacts.RequireFact>,
        dynamicRequires: List<DocumentFacts.DynamicRequireFact>,
        legacyModuleCalls: List<DocumentFacts.LegacyModuleCallFact>,
        sourceImports: List<DocumentFacts.SourceImportFact>,
        jvmClassLoads: List<DocumentFacts.JvmClassLoadFact>,
        returnHint: DocumentFacts.ReturnExportShapeHint,
        environmentSegments: List<DocumentFacts.EnvironmentSegment>,
        exportWriteAnchors: List<DocumentFacts.ExportWriteAnchor>
    ): String {
        val payload = StringBuilder(256).apply {
            append("path=")
            append(path.value)
            append('\n')
            append("moduleNameCandidates=")
            for (i in moduleNameCandidates.indices) {
                if (i > 0) append('|')
                val it = moduleNameCandidates[i]
                append(it.source).append(':').append(it.moduleName)
            }
            append('\n')
            append("requires=")
            for (i in requires.indices) {
                if (i > 0) append('|')
                append(requires[i].moduleName)
            }
            append('\n')
            append("dynamicRequires=")
            for (i in dynamicRequires.indices) {
                if (i > 0) append('|')
                append(dynamicRequires[i].kind.name)
            }
            append('\n')
            append("legacyModuleCalls=")
            for (i in legacyModuleCalls.indices) {
                if (i > 0) append('|')
                val it = legacyModuleCalls[i]
                append(it.moduleName).append(':').append(it.mode).append(':').append(it.isTopLevel)
            }
            append('\n')
            append("sourceImports=")
            for (i in sourceImports.indices) {
                if (i > 0) append('|')
                append(sourceImports[i].target)
            }
            append('\n')
            append("jvmClassLoads=")
            for (i in jvmClassLoads.indices) {
                if (i > 0) append('|')
                val it = jvmClassLoads[i]
                append(it.kind).append(':').append(it.target)
            }
            append('\n')
            append("returnHint=")
            append(returnHint.kind)
            append(':')
            returnHint.identifierName?.let { append(it) }
            append('\n')
            append("environmentSegments=")
            for (i in environmentSegments.indices) {
                if (i > 0) append('|')
                append(environmentSegments[i].mode.name)
            }
            append('\n')
            append("exportWriteAnchors=")
            for (i in exportWriteAnchors.indices) {
                if (i > 0) append('|')
                val it = exportWriteAnchors[i]
                append(it.kind).append(':').append(it.rootIdentifier).append(':')
                val accessPath = it.accessPath
                for (j in accessPath.indices) {
                    if (j > 0) append('.')
                    append(accessPath[j])
                }
            }
        }
        return workspaceFingerprintHash(payload)
    }

}

/**
 * Splits an AndroLua `createProxy`/`import` comma-separated target list, shared by
 * DocumentFactsCollector and ExpressionTypeEvaluator (previously two identical private copies).
 */
internal fun splitCreateProxyTargetList(targetList: String): List<String> {
    return targetList.split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)
}
