package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.lexer.LuaTokenTypes
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.semantic.api.SymbolKind as SemanticSymbolKind
import io.github.dingyi222666.luaparser.semantic.api.TypeInfoKind
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.SymbolId
import io.github.dingyi222666.luaparser.semantic.model.toSymbolHandle
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceLocation
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import org.eclipse.lsp4j.LinkedEditingRanges
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.PrepareRenameResult
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit

/**
 * TASK-518 + Wave 9 — Same-file local & cross-file workspace export prepareRename/rename handler.
 */
internal object LspRenameHandler {

    private data class LexerNameToken(
        val text: String,
        val range: Range
    )

    private data class RenameTarget(
        val placeholder: String,
        val identifierRange: Range,
        val parserPosition: Position,
        val isWorkspaceExport: Boolean = false
    )

    fun prepareRename(
        path: VirtualPath,
        source: String?,
        semanticFile: WorkspaceSemanticFile?,
        lspPosition: org.eclipse.lsp4j.Position?,
        sameFileHighlights: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileReferences: (VirtualPath, Position) -> List<WorkspaceLocation>,
        classifyTarget: (VirtualPath, Position) -> LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind =
            { _, _ -> LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind.DEFER_TO_LOCAL }
    ): PrepareRenameResult? {
        return resolveRenameTarget(
            path = path,
            source = source,
            semanticFile = semanticFile,
            lspPosition = lspPosition,
            sameFileHighlights = sameFileHighlights,
            sameFileReferences = sameFileReferences,
            classifyTarget = classifyTarget
        )?.let { target ->
            PrepareRenameResult(target.identifierRange, target.placeholder)
        }
    }

    fun rename(
        requestUri: String,
        requestPath: VirtualPath,
        source: String?,
        semanticFile: WorkspaceSemanticFile?,
        lspPosition: org.eclipse.lsp4j.Position?,
        newNameRaw: String?,
        uriFor: (VirtualPath) -> String,
        documentHighlights: (VirtualPath, Position) -> List<WorkspaceLocation>,
        references: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileHighlights: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileReferences: (VirtualPath, Position) -> List<WorkspaceLocation>,
        classifyTarget: (VirtualPath, Position) -> LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind =
            { _, _ -> LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind.DEFER_TO_LOCAL },
        isWorkspaceFile: (VirtualPath) -> Boolean = { it == requestPath },
        sourceFor: (VirtualPath) -> String? = { if (it == requestPath) source else null },
        semanticFileFor: (VirtualPath) -> WorkspaceSemanticFile? = { if (it == requestPath) semanticFile else null }
    ): WorkspaceEdit {
        val newName = newNameRaw?.trim().orEmpty()
        if (newName.isEmpty() || !isValidLuaIdentifier(newName)) {
            return WorkspaceEdit(emptyMap())
        }
        val target = resolveRenameTarget(
            path = requestPath,
            source = source,
            semanticFile = semanticFile,
            lspPosition = lspPosition,
            sameFileHighlights = sameFileHighlights,
            sameFileReferences = sameFileReferences,
            classifyTarget = classifyTarget
        ) ?: return WorkspaceEdit(emptyMap())

        if (target.isWorkspaceExport) {
            return buildCrossFileExportRenameEdit(
                requestUri = requestUri,
                requestPath = requestPath,
                target = target,
                newName = newName,
                uriFor = uriFor,
                references = references,
                isWorkspaceFile = isWorkspaceFile,
                sourceFor = sourceFor,
                semanticFileFor = semanticFileFor
            )
        }

        // Prefer same-file document highlights (already tightened to identifier spans)
        // so nested shadowing and local multi-occurrence renames stay lexical.
        val highlightLocations = documentHighlights(requestPath, target.parserPosition)
            .mapNotNull { location ->
                if (location.path != requestPath) {
                    return@mapNotNull null
                }
                val tightened = tightenDocumentHighlightLocation(
                    semanticFile,
                    requestPath,
                    location
                )
                Location(uriFor(tightened.path), tightened.range.toLspRange())
            }

        val referenceLocations = highlightLocations.ifEmpty {
            references(requestPath, target.parserPosition).map { Location(uriFor(it.path), it.range.toLspRange()) }
        }

        // Same-file lexical policy for locals and non-export members: only emit edits for the requesting URI.
        val resolvedRequestUri = uriFor(requestPath)
        val sameFile = referenceLocations.filter { it.uri == requestUri || it.uri == resolvedRequestUri }

        val ranges = linkedMapOf<Pair<String, Range>, Range>()
        // Always include the prepared identifier span at the caret.
        ranges[requestUri to target.identifierRange] = target.identifierRange
        sameFile.forEach { location ->
            val range = location.range
            // Only single-line spans of the expected identifier length are safe edits.
            // placeholder is a validated non-empty identifier, so an equal length is > 0.
            val length = range.end.character - range.start.character
            if (range.start.line == range.end.line && length == target.placeholder.length) {
                ranges[location.uri to range] = range
            }
        }

        if (ranges.isEmpty()) {
            return WorkspaceEdit(emptyMap())
        }

        val edits = ranges.values
            .sortedWith(
                compareBy({ it.start.line }, { it.start.character }, { it.end.line }, { it.end.character })
            )
            .map { range -> TextEdit(range, newName) }

        return WorkspaceEdit(mapOf(requestUri to edits))
    }

    private fun buildCrossFileExportRenameEdit(
        requestUri: String,
        requestPath: VirtualPath,
        target: RenameTarget,
        newName: String,
        uriFor: (VirtualPath) -> String,
        references: (VirtualPath, Position) -> List<WorkspaceLocation>,
        isWorkspaceFile: (VirtualPath) -> Boolean,
        sourceFor: (VirtualPath) -> String?,
        semanticFileFor: (VirtualPath) -> WorkspaceSemanticFile?
    ): WorkspaceEdit {
        val rangesByUri = linkedMapOf<String, LinkedHashMap<Pair<Int, Int>, Range>>()

        fun tryAddRange(path: VirtualPath, range: Range) {
            if (!isWorkspaceFile(path)) return
            if (range.start.line != range.end.line) return
            if (range.start.line < 0 || range.start.character < 0) return
            if (range.end.character - range.start.character != target.placeholder.length) return
            val fileSource = sourceFor(path)
            if (fileSource != null) {
                val startOffset = lspOffsetAt(fileSource, range.start)
                val endOffset = lspOffsetAt(fileSource, range.end)
                if (endOffset - startOffset != target.placeholder.length ||
                    fileSource.substring(startOffset, endOffset) != target.placeholder
                ) {
                    return
                }
            }
            val uri = if (path == requestPath) requestUri else uriFor(path)
            val perFile = rangesByUri.getOrPut(uri) { linkedMapOf() }
            perFile[range.start.line to range.start.character] = range
        }

        tryAddRange(requestPath, target.identifierRange)
        references(requestPath, target.parserPosition).forEach { location ->
            if (!isWorkspaceFile(location.path)) return@forEach
            val tightened = tightenDocumentHighlightLocation(
                semanticFileFor(location.path),
                location.path,
                location
            )
            tryAddRange(tightened.path, tightened.range.toLspRange())
        }

        if (rangesByUri.isEmpty()) {
            return WorkspaceEdit(emptyMap())
        }

        val changes = linkedMapOf<String, List<TextEdit>>()
        rangesByUri.forEach { (uri, perFileRanges) ->
            val edits = perFileRanges.values
                .sortedWith(
                    compareBy<Range>({ it.start.line }, { it.start.character }, { it.end.line }, { it.end.character })
                )
                .map { range -> TextEdit(range, newName) }
            if (edits.isNotEmpty()) {
                changes[uri] = edits
            }
        }
        return WorkspaceEdit(changes)
    }

    /**
     * Same-file linked editing ranges for local identifiers (locals, parameters,
     * local functions, for-loop variables). Rejects keywords, builtins, free globals,
     * member accesses, literals, comments, whitespace, and non-identifiers cleanly.
     */
    fun linkedEditingRanges(
        path: VirtualPath,
        source: String?,
        semanticFile: WorkspaceSemanticFile?,
        lspPosition: org.eclipse.lsp4j.Position?,
        sameFileHighlights: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileReferences: (VirtualPath, Position) -> List<WorkspaceLocation>
    ): LinkedEditingRanges? {
        if (source.isNullOrEmpty() || lspPosition == null || lspPosition.line < 0 || lspPosition.character < 0) {
            return null
        }
        val target = resolveRenameTarget(
            path = path,
            source = source,
            semanticFile = semanticFile,
            lspPosition = lspPosition,
            sameFileHighlights = sameFileHighlights,
            sameFileReferences = sameFileReferences,
            allowMemberField = false
        ) ?: return null

        val candidateLocations = sameFileHighlights(path, target.parserPosition)
            .ifEmpty { sameFileReferences(path, target.parserPosition) }
            .filter { it.path == path }
            .map { tightenDocumentHighlightLocation(semanticFile, path, it) }

        val rangesByKey = linkedMapOf<Pair<Int, Int>, Range>()
        fun tryAddRange(range: Range) {
            if (range.start.line != range.end.line) return
            if (range.start.line < 0 || range.start.character < 0) return
            if (range.end.character - range.start.character != target.placeholder.length) return
            val startOffset = lspOffsetAt(source, range.start)
            val endOffset = lspOffsetAt(source, range.end)
            if (endOffset - startOffset != target.placeholder.length) return
            if (source.substring(startOffset, endOffset) != target.placeholder) return
            rangesByKey[range.start.line to range.start.character] = range
        }

        tryAddRange(target.identifierRange)
        candidateLocations.forEach { loc -> tryAddRange(loc.range.toLspRange()) }

        val ordered = rangesByKey.values.sortedWith(
            compareBy<Range>({ it.start.line }, { it.start.character }, { it.end.line }, { it.end.character })
        )
        if (ordered.isEmpty()) return null

        // Enforce strictly non-overlapping ranges (LSP LinkedEditingRanges contract).
        val nonOverlapping = mutableListOf<Range>()
        for (range in ordered) {
            val prev = nonOverlapping.lastOrNull()
            if (prev == null ||
                prev.end.line < range.start.line ||
                (prev.end.line == range.start.line && prev.end.character <= range.start.character)
            ) {
                nonOverlapping += range
            }
        }
        return if (nonOverlapping.isEmpty()) null
        else LinkedEditingRanges(nonOverlapping, "[A-Za-z_][A-Za-z0-9_]*")
    }

    /**
     * Resolve a renamable identifier at [lspPosition]. Returns null for non-identifiers,
     * keywords, builtins, Java members, free globals without a local binding, and missing documents.
     */
    private fun resolveRenameTarget(
        path: VirtualPath,
        source: String?,
        semanticFile: WorkspaceSemanticFile?,
        lspPosition: org.eclipse.lsp4j.Position?,
        sameFileHighlights: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileReferences: (VirtualPath, Position) -> List<WorkspaceLocation>,
        allowMemberField: Boolean = true,
        classifyTarget: (VirtualPath, Position) -> LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind =
            { _, _ -> LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind.DEFER_TO_LOCAL }
    ): RenameTarget? {
        if (source == null || lspPosition == null || lspPosition.line < 0 || lspPosition.character < 0) {
            return null
        }
        val parserPosition = lspPosition.toParserPosition()

        // Prefer AST identifier when available (covers locals, params, for vars, fields, exports).
        val identifier = identifierAt(semanticFile, parserPosition)
        if (identifier != null) {
            if (!isValidLuaIdentifier(identifier.name)) {
                return null
            }
            val parent = identifier.parentOrNull()
            val isMemberSelector = parent is MemberExpression && parent.identifier === identifier
            if (isMemberSelector) {
                if (!allowMemberField) {
                    return null
                }
                when (classifyTarget(path, parserPosition)) {
                    LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind.WORKSPACE_EXPORT -> {
                        return RenameTarget(
                            placeholder = identifier.name,
                            identifierRange = identifier.range.toLspRange(),
                            parserPosition = parserPosition,
                            isWorkspaceExport = true
                        )
                    }
                    LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind.NON_RENAMABLE -> return null
                    LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind.DEFER_TO_LOCAL -> {
                        if (isNonRenamableMember(semanticFile, parent as MemberExpression, parserPosition)) {
                            return null
                        }
                    }
                }
            } else {
                if (allowMemberField &&
                    classifyTarget(path, parserPosition) ==
                    LuaWorkspaceQueryFacade.WorkspaceRenameTargetKind.WORKSPACE_EXPORT
                ) {
                    return RenameTarget(
                        placeholder = identifier.name,
                        identifierRange = identifier.range.toLspRange(),
                        parserPosition = parserPosition,
                        isWorkspaceExport = true
                    )
                }
                if (!isRenamableLocalLike(
                        semanticFile,
                        path,
                        identifier,
                        parserPosition,
                        sameFileHighlights,
                        sameFileReferences
                    )
                ) {
                    return null
                }
            }
            return RenameTarget(
                placeholder = identifier.name,
                identifierRange = identifier.range.toLspRange(),
                parserPosition = parserPosition
            )
        }

        // Fallback: lexer NAME token at caret when semantic file is incomplete.
        val lexerName = lexerNameTokenAt(source, lspPosition) ?: return null
        // Without AST identifier, only accept when a same-file local AST binding of
        // this name exists (rejects free globals / builtins).
        if (!hasSameFileLocalBinding(semanticFile, lexerName.text)) {
            return null
        }
        return RenameTarget(
            placeholder = lexerName.text,
            identifierRange = lexerName.range,
            parserPosition = parserPosition
        )
    }

    private fun isNonRenamableMember(
        semanticFile: WorkspaceSemanticFile?,
        member: MemberExpression,
        position: Position
    ): Boolean {
        val model = semanticFile?.model ?: return false
        val symbol = model.getSymbolAt(position) ?: model.getSymbolAt(member.identifier.range.start)
        val symbolId = symbol?.symbolId
        if (symbolId != null && (
                symbolId.startsWith("java:") ||
                symbolId.startsWith("java-array:") ||
                symbolId.startsWith("imported:") ||
                symbolId.startsWith("builtin-import:") ||
                symbolId.startsWith("require-module:")
            )
        ) {
            return true
        }
        val memberDecl = resolveDeclarationBySymbolId(semanticFile, symbolId)
        if (memberDecl?.origin == DeclarationOrigin.BUILTIN) {
            return true
        }
        val baseType = model.getTypeAt(member.base)
        if (baseType != null) {
            val display = baseType.displayName.substringBefore('<').trim()
            val isUserDocClass = semanticFile.snapshot.binder.declarationIndex.declarations.any {
                it.kind == DeclarationKind.CLASS &&
                    it.origin == DeclarationOrigin.DOC_COMMENT &&
                    it.name == display
            }
            if (display in NON_RENAMABLE_RECEIVER_TYPES || ('.' in display && !isUserDocClass)) {
                return true
            }
            if (baseType.kind == TypeInfoKind.MODULE && baseType.moduleName in NON_RENAMABLE_BUILTIN_MODULES) {
                return true
            }
        }
        val baseIdent = member.base as? Identifier
        if (baseIdent != null) {
            val baseSymbol = model.getSymbolAt(baseIdent.range.start)
            val baseId = baseSymbol?.symbolId
            if (baseId != null && (baseId.startsWith("imported:") || baseId.startsWith("builtin-import:"))) {
                return true
            }
            val baseDecl = resolveDeclarationBySymbolId(semanticFile, baseId)
            if (baseDecl?.origin == DeclarationOrigin.BUILTIN) {
                return true
            }
        }
        return false
    }

    private fun resolveDeclarationBySymbolId(
        semanticFile: WorkspaceSemanticFile?,
        symbolId: String?
    ): BinderDeclaration? {
        val index = semanticFile?.snapshot?.binder?.declarationIndex ?: return null
        val handle = symbolId?.toSymbolHandle() ?: return null
        return when {
            handle.binderSymbolId != null -> index.getPrimaryDeclaration(SymbolId(handle.binderSymbolId))
            handle.declarationId != null -> index.getDeclaration(DeclarationId(handle.declarationId))
            else -> null
        }
    }

    /**
     * True when [identifier] resolves to a renamable local-like binding:
     * LOCAL / PARAMETER / local FUNCTION, for-loop vars, attribute locals.
     * Free globals (print, freeName), builtins, and MODULE/import aliases reject under lexical policy.
     */
    private fun isRenamableLocalLike(
        semanticFile: WorkspaceSemanticFile?,
        path: VirtualPath,
        identifier: Identifier,
        position: Position,
        sameFileHighlights: (VirtualPath, Position) -> List<WorkspaceLocation>,
        sameFileReferences: (VirtualPath, Position) -> List<WorkspaceLocation>
    ): Boolean {
        if (isLocalBindingSite(identifier)) {
            return true
        }

        val symbol = semanticFile?.model?.getSymbolAt(position)
            ?: semanticFile?.model?.getSymbolAt(identifier.range.start)

        val symbolId = symbol?.symbolId
        if (symbolId != null && (
                symbolId.startsWith("imported:") ||
                symbolId.startsWith("builtin-import:") ||
                symbolId.startsWith("require-module:") ||
                symbolId.startsWith("java:") ||
                symbolId.startsWith("java-array:")
            )
        ) {
            return false
        }

        val resolvedDecl = resolveDeclarationBySymbolId(semanticFile, symbolId)
        if (resolvedDecl != null) {
            if (resolvedDecl.origin == DeclarationOrigin.BUILTIN) {
                return false
            }
            return when (resolvedDecl.kind) {
                DeclarationKind.LOCAL, DeclarationKind.PARAMETER -> true
                DeclarationKind.FUNCTION -> {
                    val anchor = resolvedDecl.anchorNode
                    (anchor is Identifier && isLocalBindingSite(anchor)) ||
                        (anchor is FunctionDeclaration && anchor.isLocal)
                }
                else -> false
            }
        }

        when (symbol?.kind) {
            SemanticSymbolKind.MODULE, SemanticSymbolKind.FIELD, SemanticSymbolKind.METHOD,
            SemanticSymbolKind.CLASS, SemanticSymbolKind.TYPE_ALIAS -> return false
            SemanticSymbolKind.PARAMETER, SemanticSymbolKind.LOCAL -> return true
            else -> Unit
        }

        // VARIABLE / FUNCTION / unknown: require a same-file AST local binding of this name
        // so free globals (print, freeName) and builtins are rejected.
        if (!hasSameFileLocalBinding(semanticFile, identifier.name)) {
            return false
        }

        // Confirm the caret symbol participates in that local binding via highlights/refs.
        return sameFileHighlights(path, position).isNotEmpty() ||
            sameFileReferences(path, position).isNotEmpty()
    }

    private val NON_RENAMABLE_BUILTIN_MODULES = setOf(
        "luajava", "string", "table", "math", "io", "os", "utf8",
        "coroutine", "debug", "package", "cjson", "json", "import", "loadlayout"
    )

    private val NON_RENAMABLE_RECEIVER_TYPES = setOf(
        "LuaActivity", "LuaService", "AndroidLuaContext", "AndroidView",
        "AndroidMenu", "JavaObject", "LuaAdapter", "LuaArrayAdapter",
        "LuaDialog", "LuaDrawable", "LuaTimer", "LuaThread", "LuaRunnable",
        "Ticker", "Bitmap"
    )

    /**
     * Find a NAME lexer token covering [lspPosition] (0-based). Returns null for
     * keywords, numbers, strings, operators, comments, whitespace, past-EOF.
     */
    private fun lexerNameTokenAt(source: String, lspPosition: org.eclipse.lsp4j.Position): LexerNameToken? {
        if (source.isEmpty()) {
            return null
        }
        val lexer = LuaLexer(source)
        try {
            while (true) {
                val type = lexer.nextToken()
                if (type == LuaTokenTypes.EOF) {
                    return null
                }
                val line0 = (lexer.tokenLine - 1).coerceAtLeast(0)
                if (line0 != lspPosition.line) {
                    continue
                }
                val col0 = lexer.tokenColumn.coerceAtLeast(0)
                val tokenLen = lexer.tokenText.length
                if (tokenLen == 0 || lspPosition.character !in col0 until col0 + tokenLen) {
                    continue
                }
                val text = lexer.tokenText.toString()
                if ('\n' in text || '\r' in text) {
                    continue
                }
                if (type != LuaTokenTypes.NAME || !isValidLuaIdentifier(text)) return null
                return LexerNameToken(
                    text,
                    Range(
                        org.eclipse.lsp4j.Position(line0, col0),
                        org.eclipse.lsp4j.Position(line0, col0 + text.length)
                    )
                )
            }
        } catch (_: Exception) {
            return null
        }
    }
}
