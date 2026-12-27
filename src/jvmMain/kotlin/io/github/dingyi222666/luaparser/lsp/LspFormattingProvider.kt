package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import io.github.dingyi222666.luaparser.source.AST2Lua
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

internal object LspFormattingProvider {

    /**
     * TASK-274 — textDocument/onTypeFormatting for Lua block keywords (`end` / `then`):
     * reuses the full-document formatting pipeline after typing the final character of
     * `end` / `then` (or newline). Unknown triggers, empty/missing docs, and OOB
     * positions soft-degrade to an empty edit list without throw.
     */
    fun onTypeFormatting(
        ch: String?,
        source: String?,
        analyzed: WorkspaceSemanticFile?,
        options: FormattingOptions?
    ): List<TextEdit> {
        val trigger = ch.orEmpty()
        // Accept advertised triggers: d (end), n (then), and newline after keyword line.
        if (trigger != "d" && trigger != "n" && trigger != "\n") {
            return emptyList()
        }
        return formatDocument(source, analyzed, options, range = null)
    }

    /**
     * Shared document / range formatting pipeline (TASK-544).
     * [range] null → full document. Invalid ranges (inverted, OOB, negative) → empty.
     * Returns at most one full-span replacement TextEdit when the formatted text differs.
     */
    fun formatDocument(
        source: String?,
        analyzed: WorkspaceSemanticFile?,
        options: FormattingOptions?,
        range: Range?
    ): List<TextEdit> {
        if (source.isNullOrEmpty()) {
            // Empty buffer: only a no-op is safe (tests reject non-origin ranges).
            return emptyList()
        }

        val tabSize = ((options?.tabSize ?: 4).takeIf { it > 0 } ?: 4).coerceIn(1, 16)
        val insertSpaces = options?.isInsertSpaces ?: true

        if (range == null) {
            val formatted = formatSourceText(source, tabSize, insertSpaces, analyzed) ?: return emptyList()
            if (formatted == source) {
                return emptyList()
            }
            return listOf(TextEdit(fullDocumentLspRange(source), formatted))
        }

        // Validate / clamp requested range; invalid → empty edits (safety contract).
        val clamped = validateAndClampFormatRange(range, source) ?: return emptyList()
        val startOffset = lspOffsetAt(source, clamped.start)
        val endOffset = lspOffsetAt(source, clamped.end).coerceAtLeast(startOffset)
        if (startOffset == endOffset) {
            // Zero-width selection: no-op is always safe.
            return emptyList()
        }
        val selected = source.substring(startOffset, endOffset)
        // Only a complete, parseable selection can produce a syntax-based replacement.
        val selectedFormatted = formatSourceText(selected, tabSize, insertSpaces)
            ?: return emptyList()
        if (selectedFormatted == selected) {
            return emptyList()
        }
        return listOf(TextEdit(clamped, selectedFormatted))
    }

    /**
     * @param analyzed the workspace's own parse of exactly this text, when available. Range
     *   formatting passes a substring that has no snapshot entry, so it parses here instead.
     *
     * Guard rail: the AST2Lua surface is re-parsed before it is returned. A printer defect
     * that drops or invents tokens would otherwise reach the editor as a full-document
     * replacement that corrupts the buffer; any recovery diagnostic (or throw) returns
     * null and the original source is preserved.
     */
    internal fun formatSourceText(
        source: String,
        tabSize: Int,
        insertSpaces: Boolean,
        analyzed: WorkspaceSemanticFile? = null,
        printer: (ChunkNode, Int) -> String = { chunk, indent ->
            AST2Lua().apply { indentSize = indent }.asCode(chunk)
        }
    ): String? {
        if (source.isEmpty()) {
            return source
        }
        // Prefer AST2Lua when the buffer parses without recovery diagnostics.
        try {
            val (chunk, recoveryDiagnostics) = analyzed?.let { it.chunk to it.recoveryDiagnostics }
                ?: LuaParser().parseWithDiagnostics(source).let { it.chunk to it.recoveryDiagnostics }
            if (recoveryDiagnostics.isEmpty()) {
                val indent = if (insertSpaces) tabSize else tabSize.coerceAtLeast(1)
                var printed = printer(chunk, indent)
                // AST2Lua often starts with a leading newline from visitBlock/statement.
                printed = printed.trimStart('\n', '\r')
                if (!insertSpaces) {
                    printed = convertLeadingSpacesToTabs(printed, tabSize)
                }
                // Preserve a trailing newline if the source had one.
                if (source.endsWith("\n") && !printed.endsWith("\n")) printed += "\n"
                else if (!source.endsWith("\n") && printed.endsWith("\n")) printed = printed.trimEnd('\n', '\r')
                // CRLF source → emit CRLF so editors don't thrash line endings.
                if (source.contains("\r\n")) {
                    printed = printed.replace("\r\n", "\n").replace("\n", "\r\n")
                }
                // The exact replacement text must re-parse cleanly (the KDoc guard rail);
                // any diagnostic (or throw) means no replacement is published.
                val printedReparsesCleanly = runCatching {
                    LuaParser().parseWithDiagnostics(printed).recoveryDiagnostics.isEmpty()
                }.getOrDefault(false)
                if (printedReparsesCleanly) {
                    return printed
                }
            }
        } catch (_: Exception) {
            return null
        }
        return null
    }

    private fun convertLeadingSpacesToTabs(text: String, tabSize: Int): String {
        val size = tabSize.coerceAtLeast(1)
        val nl = if (text.contains("\r\n")) "\r\n" else "\n"
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        return lines.joinToString(nl) { line ->
            val spaces = line.indexOfFirst { it != ' ' }.let { if (it < 0) line.length else it }
            if (spaces == 0) line
            else "\t".repeat(spaces / size) + " ".repeat(spaces % size) + line.substring(spaces)
        }
    }

    /**
     * Returns null when the range is invalid for formatting (inverted, negative,
     * clearly beyond EOF). Zero-width ranges at valid positions are allowed (caller
     * may still choose empty edits).
     */
    private fun validateAndClampFormatRange(
        range: Range,
        source: String
    ): Range? {
        val start = range.start ?: return null
        val end = range.end ?: return null
        if (start.line < 0 || start.character < 0 || end.line < 0 || end.character < 0) return null
        // Inverted: end before start.
        if (end.line < start.line || (end.line == start.line && end.character < start.character)) {
            return null
        }
        val lineCount = documentLineCount(source)
        // Beyond EOF (start past last line) → empty.
        if (start.line >= lineCount) {
            return null
        }
        val endLine = end.line.coerceAtMost(lineCount) // exclusive EOF line allowed
        val startClamped = Position(
            start.line,
            start.character.coerceAtMost(lineLengthAt(source, start.line))
        )
        val endClamped = if (endLine >= lineCount) Position(lineCount, 0)
        else Position(endLine, end.character.coerceAtMost(lineLengthAt(source, endLine)))
        if (endClamped.line < startClamped.line ||
            (endClamped.line == startClamped.line && endClamped.character < startClamped.character)
        ) {
            return null
        }
        return Range(startClamped, endClamped)
    }
}
