package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.semantic.model.NodePositionIndex
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceLocation
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import org.eclipse.lsp4j.CallHierarchyIncomingCall
import org.eclipse.lsp4j.CallHierarchyItem
import org.eclipse.lsp4j.CallHierarchyOutgoingCall
import org.eclipse.lsp4j.SymbolKind

/**
 * TASK-520 — Call hierarchy (same-file local functions).
 */
internal object LspCallHierarchyProvider {

    fun resolveCallHierarchyItem(
        context: LspDocumentContext,
        uri: String,
        lspPosition: org.eclipse.lsp4j.Position,
        positionIndex: (ChunkNode, WorkspaceSemanticFile?) -> NodePositionIndex,
        gotoDefinitions: (VirtualPath, Position) -> List<WorkspaceLocation>
    ): CallHierarchyItem? {
        val path = context.path

        // Prefer AST identifier covering the caret.
        val identifier = callHierarchyIdentifierAt(
            context.semanticFile,
            context.chunk,
            lspPosition.toParserPosition(),
            positionIndex
        ) ?: return null
        // isValidLuaIdentifier already rejects reserved words (LUA_KEYWORDS).
        if (!isValidLuaIdentifier(identifier.name)) {
            return null
        }

        val functionDecl = resolveLocalFunctionDeclaration(
            context.chunk,
            context.semanticFile,
            path,
            identifier,
            positionIndex,
            gotoDefinitions
        ) ?: return null
        return callHierarchyItemForFunction(functionDecl, uri)
    }

    fun collectIncomingCalls(
        item: CallHierarchyItem,
        context: LspDocumentContext,
        uri: String,
        positionIndex: (ChunkNode, WorkspaceSemanticFile?) -> NodePositionIndex,
        gotoDefinitions: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileReferences: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileHighlights: (VirtualPath, Position) -> List<WorkspaceLocation>
    ): List<CallHierarchyIncomingCall> {
        val targetDecl = resolveLocalFunctionFromItem(
            context.chunk,
            context.semanticFile,
            context.path,
            item,
            positionIndex,
            gotoDefinitions
        ) ?: return emptyList()
        val path = context.path
        val semanticFile = context.semanticFile
        val chunk = context.chunk
        val targetName = localFunctionNameIdentifier(targetDecl) ?: return emptyList()

        // Use sites from references (exclude declaration) + document highlights as fallback.
        val useSites = sameFileReferences(path, targetName.range.start)
        val highlightSites = if (useSites.isEmpty()) sameFileHighlights(path, targetName.range.start) else emptyList()

        val sites = (useSites + highlightSites).distinctBy { it.range }

        // Group call sites by enclosing local function caller (ranges deduped per caller).
        val byCaller = linkedMapOf<FunctionDeclaration, MutableList<org.eclipse.lsp4j.Range>>()

        for (site in sites) {
            // Skip the declaration name itself (same start position as the target name).
            if (site.range.start == targetName.range.start &&
                rangesOverlapParser(site.range, targetName.range)
            ) {
                continue
            }
            val siteId = identifierAtHighlightOrNull(semanticFile, site.range)
                ?: findIdentifierAtRange(chunk, semanticFile, site.range, positionIndex)
                ?: continue
            val caller = enclosingLocalFunctionAllowSelf(siteId) ?: continue
            byCaller.getOrPut(caller) { mutableListOf() }
                .addCallRangeIfDistinct(site.range.toLspRange())
        }

        return byCaller.mapNotNull { (caller, fromRanges) ->
            val fromItem = callHierarchyItemForFunction(caller, uri) ?: return@mapNotNull null
            CallHierarchyIncomingCall(fromItem, fromRanges)
        }
    }

    fun collectOutgoingCalls(
        item: CallHierarchyItem,
        context: LspDocumentContext,
        uri: String,
        positionIndex: (ChunkNode, WorkspaceSemanticFile?) -> NodePositionIndex,
        gotoDefinitions: (VirtualPath, Position) -> List<WorkspaceLocation>
    ): List<CallHierarchyOutgoingCall> {
        val rootDecl = resolveLocalFunctionFromItem(
            context.chunk,
            context.semanticFile,
            context.path,
            item,
            positionIndex,
            gotoDefinitions
        ) ?: return emptyList()
        val path = context.path
        val semanticFile = context.semanticFile
        val chunk = context.chunk
        val body = rootDecl.body ?: return emptyList()

        // Callee → call-site ranges (deduped per callee), preserving first-seen order.
        val byCallee = linkedMapOf<FunctionDeclaration, MutableList<org.eclipse.lsp4j.Range>>()

        val visitor = object : UnitVisitor() {
            override fun visitCallExpression(node: CallExpression, value: Unit) {
                val baseName = when (val base = node.base) {
                    is Identifier -> base
                    is MemberExpression -> base.identifier
                    else -> null
                }
                if (baseName != null) {
                    val callee = resolveLocalFunctionDeclaration(
                        chunk,
                        semanticFile,
                        path,
                        baseName,
                        positionIndex,
                        gotoDefinitions
                    )
                    if (callee != null) {
                        // Prefer calls whose nearest enclosing local function is rootDecl.
                        val enclosing = enclosingLocalFunctionAllowSelf(node)
                        if (enclosing === rootDecl) {
                            byCallee.getOrPut(callee) { mutableListOf() }
                                .addCallRangeIfDistinct(baseName.range.toLspRange())
                        }
                    }
                }
                super.visitCallExpression(node, value)
            }
        }
        // Visit only the root function body to avoid other top-level calls.
        body.accept(visitor, Unit)

        return byCallee.mapNotNull { (callee, fromRanges) ->
            val toItem = callHierarchyItemForFunction(callee, uri) ?: return@mapNotNull null
            CallHierarchyOutgoingCall(toItem, fromRanges)
        }
    }

    private fun callHierarchyIdentifierAt(
        semanticFile: WorkspaceSemanticFile?,
        chunk: ChunkNode,
        position: Position,
        positionIndex: (ChunkNode, WorkspaceSemanticFile?) -> NodePositionIndex
    ): Identifier? {
        identifierAt(semanticFile, position)?.let { return it }

        // Fallback: walk chunk identifiers via NodePositionIndex when semantic file is thin.
        val index = positionIndex(chunk, semanticFile)
        return when (val node = index.findInnermost(position)) {
            is Identifier -> node
            is MemberExpression -> node.identifier.takeIf {
                rangeContainsHighlight(it.range, position)
            }
            else -> null
        }
    }

    /**
     * Direct lexical resolution of [identifier]'s local function binding:
     * the name of a local FunctionDeclaration, or an anonymous function bound
     * by `local add = function(...)` (LocalStatement.init = names,
     * LocalStatement.variables = RHS — AST quirk).
     */
    private fun localFunctionDeclarationOf(identifier: Identifier): FunctionDeclaration? {
        val parent = identifier.parentOrNull() ?: return null
        if (parent is FunctionDeclaration &&
            parent.isLocal &&
            functionDeclarationNameIs(parent.identifier, identifier)
        ) {
            return parent
        }
        if (parent is LocalStatement) {
            val index = parent.init.indexOfFirst { it === identifier }
            val rhs = parent.variables.getOrNull(index)
            if (rhs is FunctionDeclaration) {
                return rhs
            }
        }
        return null
    }

    /**
     * Resolve the local [FunctionDeclaration] for [identifier] (definition name or
     * call-site name bound to a local function / local assigned function expression).
     */
    private fun resolveLocalFunctionDeclaration(
        chunk: ChunkNode,
        semanticFile: WorkspaceSemanticFile?,
        path: VirtualPath,
        identifier: Identifier,
        positionIndex: (ChunkNode, WorkspaceSemanticFile?) -> NodePositionIndex,
        gotoDefinitions: (VirtualPath, Position) -> List<WorkspaceLocation>
    ): FunctionDeclaration? {
        // Direct: identifier is the name of a local FunctionDeclaration.
        localFunctionDeclarationOf(identifier)?.let { return it }

        // Call-site / use: resolve via definition/goto to the declaration, then map to AST.
        val defLocations = gotoDefinitions(path, identifier.range.start).filter { it.path == path }

        for (location in defLocations) {
            val declId = identifierAtHighlightOrNull(semanticFile, location.range)
                ?: findIdentifierAtRange(chunk, semanticFile, location.range, positionIndex)
                ?: continue
            localFunctionDeclarationOf(declId)?.let { return it }
        }

        // No lexical binding means no call-graph edge, even when one declaration
        // elsewhere in the file happens to have the same spelling.
        return null
    }

    private fun findIdentifierAtRange(
        chunk: ChunkNode,
        semanticFile: WorkspaceSemanticFile?,
        range: Range,
        positionIndex: (ChunkNode, WorkspaceSemanticFile?) -> NodePositionIndex
    ): Identifier? {
        val index = positionIndex(chunk, semanticFile)
        return when (val node = index.findInnermost(range.start)) {
            is Identifier -> node
            is MemberExpression -> node.identifier
            else -> {
                var found: Identifier? = null
                object : UnitVisitor() {
                    override fun visitIdentifier(node: Identifier, value: Unit) {
                        if (found == null && node.range.start == range.start) found = node
                        super.visitIdentifier(node, value)
                    }
                }.visitChunkNode(chunk, Unit)
                found
            }
        }
    }

    private fun collectLocalFunctionDeclarations(chunk: ChunkNode): List<FunctionDeclaration> {
        val out = mutableListOf<FunctionDeclaration>()
        object : UnitVisitor() {
            override fun visitFunctionDeclaration(node: FunctionDeclaration, value: Unit) {
                if (isLocalFunctionDeclaration(node)) out += node
                super.visitFunctionDeclaration(node, value)
            }
        }.visitChunkNode(chunk, Unit)
        return out
    }

    private fun isLocalFunctionDeclaration(node: FunctionDeclaration): Boolean =
        localFunctionNameIdentifier(node) != null &&
            (node.isLocal || node.parentOrNull() is LocalStatement)

    private fun localFunctionNameIdentifier(node: FunctionDeclaration): Identifier? {
        when (val name = node.identifier) {
            is Identifier -> return name
            is MemberExpression -> return name.identifier
        }
        val parent = node.parentOrNull() as? LocalStatement ?: return null
        val idx = parent.variables.indexOfFirst { it === node }
        return parent.init.getOrNull(idx) as? Identifier
    }

    private fun callHierarchyItemForFunction(
        functionDecl: FunctionDeclaration,
        uri: String
    ): CallHierarchyItem? {
        val nameId = localFunctionNameIdentifier(functionDecl) ?: return null
        val name = nameId.name
        if (name.isBlank()) {
            return null
        }
        val selection = nameId.range.toLspRange()
        val full = functionDecl.range.toLspRange()
        // Ensure selection is inside range; if function range is odd, fall back to selection.
        val range = if (containsRangeLsp(full, selection)) full else selection
        val kind = if (functionDecl.identifier is MemberExpression) SymbolKind.Method else SymbolKind.Function
        return CallHierarchyItem(name, kind, uri, range, selection)
    }

    private fun resolveLocalFunctionFromItem(
        chunk: ChunkNode,
        semanticFile: WorkspaceSemanticFile?,
        path: VirtualPath,
        item: CallHierarchyItem,
        positionIndex: (ChunkNode, WorkspaceSemanticFile?) -> NodePositionIndex,
        gotoDefinitions: (VirtualPath, Position) -> List<WorkspaceLocation>
    ): FunctionDeclaration? {
        val selection = item.selectionRange ?: item.range ?: return null
        val parserPos = selection.start.toParserPosition()
        val id = callHierarchyIdentifierAt(semanticFile, chunk, parserPos, positionIndex)
        if (id != null) {
            resolveLocalFunctionDeclaration(
                chunk,
                semanticFile,
                path,
                id,
                positionIndex,
                gotoDefinitions
            )?.let { return it }
        }
        // Match by name + selection range against collected local functions.
        val name = item.name ?: return null
        return collectLocalFunctionDeclarations(chunk)
            .filter { localFunctionNameIdentifier(it)?.name == name }
            .firstOrNull { decl ->
                val nameId = localFunctionNameIdentifier(decl) ?: return@firstOrNull false
                val sel = nameId.range.toLspRange()
                sel == selection || containsRangeLsp(selection, sel) || containsRangeLsp(sel, selection)
            }
    }

    private fun enclosingLocalFunctionAllowSelf(node: BaseASTNode): FunctionDeclaration? {
        var current: BaseASTNode? = node
        repeat(256) {
            if (current is FunctionDeclaration && isLocalFunctionDeclaration(current)) {
                return current
            }
            current = current?.parentOrNull() ?: return null
        }
        return null
    }

    private fun MutableList<org.eclipse.lsp4j.Range>.addCallRangeIfDistinct(range: org.eclipse.lsp4j.Range) {
        if (none { it == range }) {
            add(range)
        }
    }
}
