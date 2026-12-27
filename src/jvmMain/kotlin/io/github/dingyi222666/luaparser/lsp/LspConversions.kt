package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.parser.ast.node.AttributeIdentifier
import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.ForGenericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ForNumericStatement
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.api.CompletionItemKind
import io.github.dingyi222666.luaparser.semantic.api.DIAGNOSTIC_TAG_UNNECESSARY
import io.github.dingyi222666.luaparser.semantic.api.DiagnosticSeverity
import io.github.dingyi222666.luaparser.semantic.api.SymbolKind as SemanticSymbolKind
import io.github.dingyi222666.luaparser.semantic.binder.comparePositions
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceLocation
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64

internal val DEBUG_LSP_DEVICE: Boolean = java.lang.Boolean.getBoolean("lua.parser.debug.lsp")

internal inline fun lspDeviceLog(message: () -> String) {
    if (DEBUG_LSP_DEVICE) {
        System.err.println(message())
    }
}

/** org.eclipse.lsp4j.DiagnosticTag.Deprecated. */
internal const val DIAGNOSTIC_TAG_DEPRECATED = 2

/** Bound for the per-document published diagnostic payload (adversarial audit wave N). */
internal const val PUBLISH_DIAGNOSTICS_CAP = 300

/** Lua reserved words — never accepted as prepareRename identifier placeholders. */
internal val LUA_KEYWORDS: Set<String> = setOf(
    "and", "break", "do", "else", "elseif", "end", "false", "for", "function",
    "goto", "if", "in", "local", "nil", "not", "or", "repeat", "return",
    "then", "true", "until", "while",
    // Project extensions seen in lexer keyword set:
    "case", "continue", "default", "lambda", "switch", "when"
)

internal class LspDocumentContext(
    val path: VirtualPath,
    /** Non-null by construction: documentContextFor rejects unresolvable sources. */
    val source: String,
    val semanticFile: WorkspaceSemanticFile?,
    /** Non-null by construction: documentContextFor rejects unresolvable chunks. */
    val chunk: ChunkNode
)

/** Hoists the anonymous-visitor no-op visitAttributeIdentifier boilerplate into one base class. */
internal open class UnitVisitor : ASTVisitor<Unit> {
    override fun visitAttributeIdentifier(
        identifier: AttributeIdentifier,
        value: Unit
    ) = Unit
}

/**
 * Unlinked nodes throw on the [BaseASTNode.parent] access itself, so every AST-parent
 * walk soft-degrades through this accessor.
 */
internal fun BaseASTNode.parentOrNull(): BaseASTNode? =
    runCatching { parent }.getOrNull()

internal fun isValidLuaIdentifier(name: String): Boolean {
    if (name.isEmpty()) return false
    val first = name[0]
    if (first != '_' && !first.isLetter()) return false
    for (i in 1 until name.length) {
        val ch = name[i]
        if (ch != '_' && !ch.isLetterOrDigit()) return false
    }
    return name !in LUA_KEYWORDS
}

internal fun org.eclipse.lsp4j.Position.toParserPosition(): Position = Position(line + 1, character + 1)

internal fun Range.toLspRange(): org.eclipse.lsp4j.Range =
    org.eclipse.lsp4j.Range(start.toLspPosition(), end.toLspPosition())

internal fun Position.toLspPosition(): org.eclipse.lsp4j.Position = org.eclipse.lsp4j.Position(line - 1, column - 1)

internal fun DiagnosticSeverity.toLspDiagnosticSeverity(): org.eclipse.lsp4j.DiagnosticSeverity = when (this) {
    DiagnosticSeverity.ERROR -> org.eclipse.lsp4j.DiagnosticSeverity.Error
    DiagnosticSeverity.WARNING -> org.eclipse.lsp4j.DiagnosticSeverity.Warning
    DiagnosticSeverity.INFO -> org.eclipse.lsp4j.DiagnosticSeverity.Information
}

/**
 * api Diagnostic.tags (raw LSP DiagnosticTag values as Ints, so the common api stays
 * lsp4j-free) → lsp4j DiagnosticTag. Unknown values are dropped, not crash the publish pass.
 */
internal fun Int.toLspDiagnosticTag(): org.eclipse.lsp4j.DiagnosticTag? = when (this) {
    DIAGNOSTIC_TAG_UNNECESSARY -> org.eclipse.lsp4j.DiagnosticTag.Unnecessary
    DIAGNOSTIC_TAG_DEPRECATED -> org.eclipse.lsp4j.DiagnosticTag.Deprecated
    else -> null
}

/** Blank docs stay null; otherwise a markdown MarkupContent Either (shared with hover). */
internal fun String?.toLspMarkdownDoc(): Either<String, MarkupContent>? {
    return this?.takeIf { it.isNotBlank() }?.let { Either.forRight(MarkupContent(MarkupKind.MARKDOWN, it)) }
}

/** Fast O(1) mapping from semantic [CompletionItemKind] to LSP4J [org.eclipse.lsp4j.CompletionItemKind]. */
internal fun CompletionItemKind.toLspKind(): org.eclipse.lsp4j.CompletionItemKind = when (this) {
    CompletionItemKind.TEXT -> org.eclipse.lsp4j.CompletionItemKind.Text
    CompletionItemKind.VARIABLE -> org.eclipse.lsp4j.CompletionItemKind.Variable
    CompletionItemKind.PARAMETER -> org.eclipse.lsp4j.CompletionItemKind.Variable
    CompletionItemKind.FUNCTION -> org.eclipse.lsp4j.CompletionItemKind.Function
    CompletionItemKind.METHOD -> org.eclipse.lsp4j.CompletionItemKind.Method
    CompletionItemKind.FIELD -> org.eclipse.lsp4j.CompletionItemKind.Field
    CompletionItemKind.CLASS -> org.eclipse.lsp4j.CompletionItemKind.Class
    CompletionItemKind.TYPE_ALIAS -> org.eclipse.lsp4j.CompletionItemKind.TypeParameter
    CompletionItemKind.MODULE -> org.eclipse.lsp4j.CompletionItemKind.Module
    CompletionItemKind.KEYWORD -> org.eclipse.lsp4j.CompletionItemKind.Keyword
    CompletionItemKind.SNIPPET -> org.eclipse.lsp4j.CompletionItemKind.Snippet
}

/** Fast O(1) mapping from semantic [SemanticSymbolKind] to LSP4J [org.eclipse.lsp4j.SymbolKind]. */
internal fun SemanticSymbolKind.toLspSymbolKind(): org.eclipse.lsp4j.SymbolKind = when (this) {
    SemanticSymbolKind.VARIABLE -> org.eclipse.lsp4j.SymbolKind.Variable
    SemanticSymbolKind.FUNCTION -> org.eclipse.lsp4j.SymbolKind.Function
    SemanticSymbolKind.PARAMETER -> org.eclipse.lsp4j.SymbolKind.Variable
    SemanticSymbolKind.LOCAL -> org.eclipse.lsp4j.SymbolKind.Variable
    SemanticSymbolKind.CLASS -> org.eclipse.lsp4j.SymbolKind.Class
    SemanticSymbolKind.TYPE_ALIAS -> org.eclipse.lsp4j.SymbolKind.TypeParameter
    SemanticSymbolKind.FIELD -> org.eclipse.lsp4j.SymbolKind.Field
    SemanticSymbolKind.METHOD -> org.eclipse.lsp4j.SymbolKind.Method
    SemanticSymbolKind.MODULE -> org.eclipse.lsp4j.SymbolKind.Module
    SemanticSymbolKind.UNKNOWN -> org.eclipse.lsp4j.SymbolKind.Property
}

internal fun lspVirtualPathFromUri(
    uri: String,
    workspaceFolderUriPrefixes: Map<String, String> = emptyMap(),
    collapseSyntheticWorkspaceRoot: Boolean = false
): VirtualPath {
    val parsedPath = normalizeLspFileUriPath(uri)
    val workspacePath = parsedPath?.workspaceRelativePath(workspaceFolderUriPrefixes)
        ?.syntheticWorkspaceRelativePath(collapseSyntheticWorkspaceRoot)
    return workspacePath?.toVirtualPathOrNull() ?: encodedUriPath(uri)
}

/**
 * Cross-platform LSP URI → path-string policy (shared by rootUri, workspace folders,
 * document mapping, and watched-file handling):
 *
 * - `file:` URIs yield a filesystem path string:
 *   - Unix absolute paths keep their leading slash (`/home/...`).
 *   - Windows drive paths are returned as `C:/...` (only the slash before the drive is stripped).
 *   - Percent-encoded segments are decoded (via [URI]) so path text round-trips safely with [lspFileUri].
 * - Scheme-less values are treated as raw filesystem/path text.
 * - Non-file / custom schemes return `null` so callers map them to a synthetic virtual path
 *   while preserving the original document URI separately (never force `file:///...`).
 */
internal fun normalizeLspFileUriPath(uri: String): String? {
    // java.net.URI rejects unencoded spaces and other reserved characters with
    // URISyntaxException (a checked Exception, not IllegalArgumentException). Editors
    // and tests may still hand file:///.../My Screen.lua URIs; fall back to manual
    // path extraction so didOpen/didChange/diagnostics never throw on the URI alone.
    val parsed = try {
        URI(uri)
    } catch (_: Exception) {
        return fallbackFileUriPath(uri)
    }

    return when {
        parsed.scheme.equals("file", ignoreCase = true) -> parsed.fileWorkspacePath(uri)
        parsed.scheme.isNullOrBlank() -> {
            val raw = parsed.path?.takeIf { it.isNotBlank() } ?: uri
            normalizeFileSystemPathFromUriPath(raw.replace('\\', '/'))
        }
        else -> null
    }
}

/** Strips a leading `//authority` (including the extra `//` of `file:///path`), keeping the path part. */
private fun String.uriAuthoritySuffix(): String {
    if (!startsWith("//")) return this
    val authorityAndPath = substring(2)
    val slash = authorityAndPath.indexOf('/')
    return if (slash >= 0) authorityAndPath.substring(slash) else authorityAndPath
}

private fun fallbackFileUriPath(uri: String): String? {
    val trimmed = uri.trim()
    if (!trimmed.regionMatches(0, "file:", 0, 5, ignoreCase = true)) {
        return trimmed.takeIf { it.isNotBlank() }
    }
    // file:///path, file://localhost/path, file:/path → ensure a leading '/', then strip authority.
    var rest = trimmed.substring(5)
    if (!rest.startsWith("/")) rest = "/$rest"
    return normalizeFileSystemPathFromUriPath(rest.uriAuthoritySuffix().replace('\\', '/'))
}

private fun URI.fileWorkspacePath(originalUri: String): String {
    val rawPath = when {
        !path.isNullOrBlank() -> path
        !schemeSpecificPart.isNullOrBlank() -> schemeSpecificPart.uriAuthoritySuffix()
        else -> return fallbackFileUriPath(originalUri) ?: originalUri
    }
    return normalizeFileSystemPathFromUriPath(rawPath.replace('\\', '/'))
}

/**
 * Normalize a URI path component into a cross-platform filesystem path string.
 * Keeps Unix absolute leading `/`; strips only the extra slash before a Windows drive.
 */
internal fun normalizeFileSystemPathFromUriPath(uriPath: String): String {
    if (uriPath.isEmpty()) {
        return uriPath
    }
    // Windows drive encoded as "/C:/..." or "/c|/..." from file URIs, or already "C:/...".
    val driveIndex = when {
        uriPath.length >= 3 && uriPath[0] == '/' && uriPath[1].isLetter() &&
            (uriPath[2] == ':' || uriPath[2] == '|') -> 1
        uriPath.length >= 2 && uriPath[0].isLetter() && (uriPath[1] == ':' || uriPath[1] == '|') -> 0
        // Unix absolute and all other forms keep their shape (including leading '/').
        else -> return uriPath
    }
    val rest = uriPath.substring(driveIndex + 2)
    return buildString {
        append(uriPath[driveIndex])
        append(':')
        if (driveIndex == 1 && rest.isNotEmpty() && !rest.startsWith('/')) {
            append('/')
        }
        append(rest.replace('|', ':'))
    }
}

/**
 * Shared file/scheme-less URI → filesystem [Path] conversion used by rootUri,
 * workspace folders, watched-file events, and disk reads.
 */
internal fun pathFromFileUri(uri: String): Path? {
    return try {
        val parsed = URI(uri)
        val scheme = parsed.scheme
        val path = when {
            scheme.equals("file", ignoreCase = true) -> Paths.get(parsed)
            scheme.isNullOrBlank() -> Paths.get(uri)
            else -> return null
        }
        path.toAbsolutePath().normalize()
    } catch (_: Exception) {
        // URISyntaxException / IllegalArgumentException / FileSystemNotFoundException:
        // unencoded spaces and other reserved characters in file URIs must not crash
        // workspace open/watch paths; fall back to manual path extraction.
        val fallback = normalizeLspFileUriPath(uri) ?: return null
        try {
            Paths.get(fallback).toAbsolutePath().normalize()
        } catch (_: Exception) {
            null
        }
    }
}

internal fun String.toVirtualPathOrNull(): VirtualPath? =
    takeIf { it.isNotBlank() }?.let { runCatching { VirtualPath.of(it) }.getOrNull() }

internal fun String.workspaceRelativePath(workspaceFolderUriPrefixes: Map<String, String>): String {
    val normalized = normalizeWorkspacePathPrefix()
    val match = workspaceFolderUriPrefixes.keys
        .filter { prefix ->
            val key = prefix.normalizeWorkspacePathPrefix()
            normalized == key || normalized.startsWith("$key/")
        }
        .maxByOrNull { it.length }
        ?: return normalized
    return normalized.removePrefix(match.normalizeWorkspacePathPrefix()).removePrefix("/").ifBlank { normalized }
}

internal fun String.syntheticWorkspaceRelativePath(enabled: Boolean): String {
    if (!enabled) return this
    val normalized = replace('\\', '/')
    val rel = normalized.removePrefix("/")
    return when {
        normalized == "workspace" || normalized == "/workspace" -> normalized
        rel.startsWith("workspace/") -> rel.removePrefix("workspace/").ifBlank { this }
        else -> this
    }
}

internal fun String.normalizeWorkspacePathPrefix(): String {
    return replace('\\', '/').trimEnd('/')
}

internal fun String.looksLikeUri(): Boolean {
    val separator = indexOf(':')
    if (separator <= 1) {
        return false
    }
    val scheme = substring(0, separator)
    return scheme.first().isLetter() && scheme.all { character ->
        character.isLetterOrDigit() || character == '+' || character == '-' || character == '.'
    }
}

private fun encodedUriPath(uri: String): VirtualPath {
    val encoded = Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(uri.toByteArray(StandardCharsets.UTF_8))
    return VirtualPath.of("__lsp_uri__/$encoded.lua")
}

/**
 * Build a `file:` URI from a virtual path, percent-encoding path segments so that
 * paths containing spaces or other reserved characters round-trip with [normalizeLspFileUriPath].
 */
internal fun lspFileUri(path: VirtualPath): String {
    // Windows drive paths (C:/...) get the leading slash too, like every relative form.
    val normalized = path.value.replace('\\', '/')
    val uriPath = if (normalized.startsWith("/")) normalized else "/$normalized"
    return URI("file", "", uriPath, null).toASCIIString()
}

internal fun documentLineCount(source: String): Int =
    if (source.isEmpty()) 0 else source.count { it == '\n' } + 1

internal fun lineLengthAt(source: String, line: Int): Int {
    // Splits on '\n' only (matching lspOffsetAt's line model): a lone '\r' stays in the
    // line, with a trailing CR before the newline excluded on CRLF sources.
    if (source.isEmpty() || line < 0) {
        return 0
    }
    var lineStart = 0
    repeat(line) {
        val nl = source.indexOf('\n', lineStart)
        if (nl < 0) return 0
        lineStart = nl + 1
    }
    val nl = source.indexOf('\n', lineStart)
    val end = if (nl < 0) source.length else nl
    return (if (end > lineStart && source[end - 1] == '\r') end - 1 else end) - lineStart
}

/**
 * Whole-document replacement span: end position is (lastLineIndex, lastLineLength).
 * Uses direct index scans without allocating a line list.
 */
internal fun fullDocumentLspRange(source: String): org.eclipse.lsp4j.Range {
    if (source.isEmpty()) {
        return org.eclipse.lsp4j.Range(org.eclipse.lsp4j.Position(0, 0), org.eclipse.lsp4j.Position(0, 0))
    }
    val lastLf = source.lastIndexOf('\n')
    val lastCr = source.lastIndexOf('\r')
    if (lastLf < 0 && lastCr < 0) {
        return org.eclipse.lsp4j.Range(
            org.eclipse.lsp4j.Position(0, 0),
            org.eclipse.lsp4j.Position(0, source.length)
        )
    }
    if (lastCr < 0) {
        var lineIndex = 0
        var pos = source.indexOf('\n')
        while (pos >= 0) {
            lineIndex++
            pos = source.indexOf('\n', pos + 1)
        }
        return org.eclipse.lsp4j.Range(
            org.eclipse.lsp4j.Position(0, 0),
            org.eclipse.lsp4j.Position(lineIndex, source.length - lastLf - 1)
        )
    }
    var lineIndex = 0
    var lastLineStart = 0
    var i = 0
    val len = source.length
    while (i < len) {
        val c = source[i]
        if (c == '\n') {
            lineIndex++
            lastLineStart = i + 1
        } else if (c == '\r') {
            lineIndex++
            if (i + 1 < len && source[i + 1] == '\n') {
                i++
            }
            lastLineStart = i + 1
        }
        i++
    }
    return org.eclipse.lsp4j.Range(
        org.eclipse.lsp4j.Position(0, 0),
        org.eclipse.lsp4j.Position(lineIndex, len - lastLineStart)
    )
}

internal fun lspRangesIntersect(
    left: org.eclipse.lsp4j.Range,
    right: org.eclipse.lsp4j.Range
): Boolean =
    // Empty / inverted ranges: still accept if either endpoint is inside the other.
    lspPositionInRange(left.start, right) || lspPositionInRange(left.end, right) ||
        lspPositionInRange(right.start, left) || lspPositionInRange(right.end, left)

internal fun lspPositionInRange(
    position: org.eclipse.lsp4j.Position,
    range: org.eclipse.lsp4j.Range
): Boolean {
    val start = range.start
    val end = range.end
    return (position.line > start.line ||
        (position.line == start.line && position.character >= start.character)) &&
        (position.line < end.line ||
            (position.line == end.line && position.character <= end.character))
}

internal fun containsRangeLsp(
    outer: org.eclipse.lsp4j.Range,
    inner: org.eclipse.lsp4j.Range
): Boolean = lspPositionInRange(inner.start, outer) && lspPositionInRange(inner.end, outer)

internal fun rangesOverlapParser(left: Range, right: Range): Boolean =
    // Standard interval overlap over 1-based (line, column) positions.
    (left.start.line < right.end.line ||
        (left.start.line == right.end.line && left.start.column <= right.end.column)) &&
        (right.start.line < left.end.line ||
            (right.start.line == left.end.line && right.start.column <= left.end.column))

internal fun rangeContainsHighlight(range: Range, position: Position): Boolean =
    comparePositions(range.start, position) <= 0 && comparePositions(position, range.end) <= 0

internal fun isOrderedAstRange(range: Range): Boolean =
    range.start.line >= 1 && range.start.column >= 1 && range.end.line >= 1 && range.end.column >= 1 &&
        (range.end.line > range.start.line || (range.end.line == range.start.line && range.end.column >= range.start.column))

/**
 * One identifier-at-caret scan shared by rename, highlight and call-hierarchy:
 * exact start match first, then the identifier covering the caret (inclusive
 * start) from the public identifiers index.
 */
internal fun identifierAt(
    semanticFile: WorkspaceSemanticFile?,
    position: Position
): Identifier? {
    if (semanticFile == null) {
        return null
    }
    semanticFile.identifiers.firstOrNull { identifier ->
        identifier.range.start == position
    }?.let { return it }
    return semanticFile.identifiers.lastOrNull { identifier ->
        rangeContainsHighlight(identifier.range, position)
    }
}

internal fun identifierAtHighlight(
    semanticFile: WorkspaceSemanticFile,
    range: Range
): Identifier? {
    semanticFile.identifiers.firstOrNull { identifier ->
        identifier.range.start == range.start
    }?.let { return it }

    // Identifier fully contained by an over-extended highlight (declaration lines).
    semanticFile.identifiers.firstOrNull { identifier ->
        comparePositions(range.start, identifier.range.start) <= 0 &&
            comparePositions(identifier.range.end, range.end) <= 0 &&
            identifier.range.start.line == range.start.line
    }?.let { return it }

    return identifierAt(semanticFile, range.start)
}

/** [identifierAtHighlight] behind a null-safe semantic file (shared by call-graph walkers). */
internal fun identifierAtHighlightOrNull(
    semanticFile: WorkspaceSemanticFile?,
    range: Range
): Identifier? = semanticFile?.let { identifierAtHighlight(it, range) }

/**
 * Prefer identifier-token ranges when the workspace highlight surface over-extends
 * (e.g. binary RHS or multi-line declaration spans). Same-file only.
 */
internal fun tightenDocumentHighlightLocation(
    semanticFile: WorkspaceSemanticFile?,
    requestPath: VirtualPath,
    location: WorkspaceLocation
): WorkspaceLocation {
    if (semanticFile == null || location.path != requestPath) {
        return location
    }
    val identifier = identifierAtHighlight(semanticFile, location.range) ?: return location
    val idRange = identifier.range
    return if (comparePositions(location.range.start, idRange.start) <= 0 &&
        comparePositions(idRange.end, location.range.end) <= 0 &&
        location.range != idRange
    ) {
        WorkspaceLocation(location.path, idRange)
    } else {
        location
    }
}

internal fun functionDeclarationNameIs(nameExpression: ExpressionNode?, identifier: Identifier): Boolean =
    when (nameExpression) {
        is Identifier -> nameExpression === identifier
        is MemberExpression -> nameExpression.identifier === identifier
        else -> false
    }

/**
 * Shared local-binding-site predicate (single owner for rename eligibility,
 * document-highlight write kinds and same-file local-binding scans):
 * attribute identifiers, `local`-flagged declarations, local-statement init
 * names, for-loop variables, function parameters and local function names.
 */
internal fun isLocalBindingSite(identifier: Identifier): Boolean {
    if (identifier.isLocal || identifier is AttributeIdentifier) {
        return true
    }
    val parent = identifier.parentOrNull() ?: return false
    return when (parent) {
        is LocalStatement -> parent.init.any { it === identifier }
        is ForNumericStatement -> parent.variable === identifier
        is ForGenericStatement -> parent.variables.any { it === identifier }
        is FunctionDeclaration -> {
            parent.params.any { it === identifier } ||
                (parent.isLocal && functionDeclarationNameIs(parent.identifier, identifier))
        }
        else -> false
    }
}

/**
 * True when a same-file AST local binding of [name] exists — the gate that
 * rejects free globals / builtins in the rename paths.
 */
internal fun hasSameFileLocalBinding(semanticFile: WorkspaceSemanticFile?, name: String): Boolean =
    semanticFile?.identifiers?.any { other ->
        other.name == name && isLocalBindingSite(other)
    } == true
