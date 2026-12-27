package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.parser.ast.node.CommentStatement
import io.github.dingyi222666.luaparser.semantic.api.Diagnostic
import io.github.dingyi222666.luaparser.semantic.comments.CommentAttachmentIndex

/**
 * Pure-KMP LuaLS / EmmyLua `---@diagnostic` suppression filter.
 *
 * Supports both doc-comment (`---`) and short-comment (`--`) forms:
 * - `---@diagnostic disable-next-line[: code1, code2]`
 * - `---@diagnostic disable-line[: code1, code2]`
 * - `---@diagnostic disable[: code1, code2]`
 * - `---@diagnostic enable[: code1, code2]`
 *
 * Accepts both canonical `lua-parser` diagnostic codes (e.g. `checker.global.unresolved`,
 * `checker.local.unused`, `checker.member.missing`, `checker.call.arity`,
 * `checker.call.argument_type`, `checker.assignment.type`, `checker.return.type`)
 * and standard LuaLS aliases (`undefined-global`, `unused-local`, `undefined-field`,
 * `missing-parameter`, `redundant-parameter`, `param-type-mismatch`, `assign-type-mismatch`,
 * `return-type-mismatch`, `lowercase-global`, `redefined-local`, `need-check-nil`).
 */
internal class DiagnosticSuppression(
    private val lineAllDisabled: Set<Int>,
    private val lineCodesDisabled: Map<Int, Set<String>>,
    private val rangeEvents: List<RangeEvent>
) {
    internal data class RangeEvent(
        val line: Int,
        val order: Int,
        val isDisable: Boolean,
        val codes: Set<String>?
    )

    fun isSuppressed(line: Int, code: String?): Boolean {
        if (line in lineAllDisabled) {
            return true
        }
        val lineCodes = lineCodesDisabled[line]
        if (lineCodes != null && matchesDiagnosticCode(code, lineCodes)) {
            return true
        }
        if (rangeEvents.isEmpty()) {
            return false
        }
        var allDisabled = false
        var disabledCodes: MutableSet<String>? = null
        var reEnabledCodes: MutableSet<String>? = null
        for (i in 0 until rangeEvents.size) {
            val event = rangeEvents[i]
            if (event.line > line) {
                break
            }
            val eventCodes = event.codes
            if (event.isDisable) {
                if (eventCodes == null) {
                    allDisabled = true
                    reEnabledCodes?.clear()
                } else {
                    val target = disabledCodes ?: hashSetOf<String>().also { disabledCodes = it }
                    target.addAll(eventCodes)
                    reEnabledCodes?.removeAll(eventCodes)
                }
            } else {
                if (eventCodes == null) {
                    allDisabled = false
                    disabledCodes?.clear()
                    reEnabledCodes?.clear()
                } else {
                    disabledCodes?.removeAll(eventCodes)
                    if (allDisabled) {
                        val target = reEnabledCodes ?: hashSetOf<String>().also { reEnabledCodes = it }
                        target.addAll(eventCodes)
                    }
                }
            }
        }
        if (allDisabled) {
            val reEnabled = reEnabledCodes
            return reEnabled == null || !matchesDiagnosticCode(code, reEnabled)
        }
        val activeDisabled = disabledCodes
        return activeDisabled != null && matchesDiagnosticCode(code, activeDisabled)
    }

    fun filter(diagnostics: List<Diagnostic>): List<Diagnostic> {
        if (diagnostics.isEmpty()) {
            return diagnostics
        }
        var result: MutableList<Diagnostic>? = null
        for (i in 0 until diagnostics.size) {
            val diagnostic = diagnostics[i]
            val line = diagnostic.range?.start?.line
            val suppressed = if (line != null) {
                isSuppressed(line, diagnostic.code)
            } else {
                isSuppressed(1, diagnostic.code)
            }
            if (suppressed) {
                if (result == null) {
                    result = ArrayList(diagnostics.size)
                    for (j in 0 until i) {
                        result.add(diagnostics[j])
                    }
                }
            } else if (result != null) {
                result.add(diagnostic)
            }
        }
        return result ?: diagnostics
    }

    private fun matchesDiagnosticCode(code: String?, expandedTargets: Set<String>): Boolean {
        if (code.isNullOrBlank()) {
            return false
        }
        val normalized = code.trim().lowercase()
        if (normalized in expandedTargets) {
            return true
        }
        val aliases = DiagnosticSuppressionParser.aliasesForDiagnosticCode(normalized)
        for (alias in aliases) {
            if (alias in expandedTargets) {
                return true
            }
        }
        return false
    }
}

internal object DiagnosticSuppressionParser {
    private const val DIAGNOSTIC_TAG = "@diagnostic"

    /**
     * Equivalence groups of diagnostic codes and standard LuaLS aliases.
     * The first element in each group is the preferred LuaLS alias used by quick fixes.
     * Any code/alias in a group expands to the entire group so `disable` and `enable`
     * remain exact symmetric inverses across canonical codes and aliases.
     */
    private val EQUIVALENCE_GROUPS: List<List<String>> = listOf(
        listOf("undefined-global", "checker.global.unresolved", "lowercase-global"),
        listOf("unused-local", "checker.local.unused"),
        listOf("undefined-field", "checker.member.missing"),
        listOf("missing-parameter", "redundant-parameter", "checker.call.arity"),
        listOf("param-type-mismatch", "checker.call.argument_type"),
        listOf("assign-type-mismatch", "checker.assignment.type"),
        listOf("return-type-mismatch", "checker.return.type", "checker.function.return.typemismatch"),
        listOf("redundant-return-value", "checker.function.return.extravalues"),
        listOf("redefined-local", "checker.local.redefined"),
        listOf("need-check-nil", "checker.nil.check"),
        listOf("undefined-doc-param", "checker.function.signature.unknownparam")
    )

    private val CODE_TO_EQUIVALENTS: Map<String, List<String>> = buildMap {
        EQUIVALENCE_GROUPS.forEach { group ->
            group.forEach { member ->
                put(member, group)
            }
        }
    }

    private val CODE_TO_PREFERRED_ALIAS: Map<String, String> = buildMap {
        EQUIVALENCE_GROUPS.forEach { group ->
            val preferred = group.first()
            group.forEach { member ->
                put(member, preferred)
            }
        }
    }

    private val ALL_KNOWN_CODES: Set<String> = CODE_TO_EQUIVALENTS.keys

    /**
     * Fast-path entry point for [CheckerPass]: skips allocation and parsing completely when
     * no comment in [comments] contains `@diagnostic`.
     */
    fun filterDiagnostics(
        diagnostics: List<Diagnostic>,
        comments: CommentAttachmentIndex
    ): List<Diagnostic> {
        if (diagnostics.isEmpty()) {
            return diagnostics
        }
        val attachments = comments.attachments
        if (attachments.isEmpty()) {
            return diagnostics
        }
        var hasDirective = false
        outer@ for (i in 0 until attachments.size) {
            val group = attachments[i].comments
            for (j in 0 until group.size) {
                if (group[j].comment.indexOf(DIAGNOSTIC_TAG, ignoreCase = true) >= 0) {
                    hasDirective = true
                    break@outer
                }
            }
        }
        if (!hasDirective) {
            return diagnostics
        }
        val suppression = parse(comments) ?: return diagnostics
        return suppression.filter(diagnostics)
    }

    fun parse(comments: CommentAttachmentIndex): DiagnosticSuppression? {
        val attachments = comments.attachments
        if (attachments.isEmpty()) {
            return null
        }
        return parseComments(
            sequence {
                for (i in 0 until attachments.size) {
                    val group = attachments[i].comments
                    for (j in 0 until group.size) {
                        yield(group[j])
                    }
                }
            }
        )
    }

    fun parseComments(comments: Sequence<CommentStatement>): DiagnosticSuppression? {
        var lineAllDisabled: MutableSet<Int>? = null
        var lineCodesDisabled: MutableMap<Int, MutableSet<String>>? = null
        var rangeEvents: MutableList<DiagnosticSuppression.RangeEvent>? = null
        var orderCounter = 0

        for (comment in comments) {
            val text = comment.comment
            if (text.indexOf(DIAGNOSTIC_TAG, ignoreCase = true) < 0) {
                continue
            }
            val startLine = comment.range.start.line
            var lineIndex = 0
            var cursor = 0
            val len = text.length
            while (cursor <= len) {
                val nl = text.indexOf('\n', cursor)
                val end = if (nl >= 0) nl else len
                val lineEnd = if (end > cursor && text[end - 1] == '\r') end - 1 else end
                if (lineEnd > cursor) {
                    val rawLine = text.substring(cursor, lineEnd)
                    if (rawLine.indexOf(DIAGNOSTIC_TAG, ignoreCase = true) >= 0) {
                        val parsed = parseDirectiveLine(rawLine)
                        if (parsed != null) {
                            val sourceLine = startLine + lineIndex
                            when (parsed.kind) {
                                DirectiveKind.DISABLE_NEXT_LINE -> {
                                    val targetLine = sourceLine + 1
                                    if (parsed.codes == null) {
                                        (lineAllDisabled ?: hashSetOf<Int>().also { lineAllDisabled = it })
                                            .add(targetLine)
                                    } else {
                                        val map = lineCodesDisabled
                                            ?: hashMapOf<Int, MutableSet<String>>().also { lineCodesDisabled = it }
                                        map.getOrPut(targetLine) { hashSetOf() }.addAll(parsed.codes)
                                    }
                                }
                                DirectiveKind.DISABLE_LINE -> {
                                    val targetLine = sourceLine
                                    if (parsed.codes == null) {
                                        (lineAllDisabled ?: hashSetOf<Int>().also { lineAllDisabled = it })
                                            .add(targetLine)
                                    } else {
                                        val map = lineCodesDisabled
                                            ?: hashMapOf<Int, MutableSet<String>>().also { lineCodesDisabled = it }
                                        map.getOrPut(targetLine) { hashSetOf() }.addAll(parsed.codes)
                                    }
                                }
                                DirectiveKind.DISABLE -> {
                                    val list = rangeEvents
                                        ?: mutableListOf<DiagnosticSuppression.RangeEvent>().also { rangeEvents = it }
                                    list.add(
                                        DiagnosticSuppression.RangeEvent(
                                            line = sourceLine,
                                            order = orderCounter++,
                                            isDisable = true,
                                            codes = parsed.codes
                                        )
                                    )
                                }
                                DirectiveKind.ENABLE -> {
                                    val list = rangeEvents
                                        ?: mutableListOf<DiagnosticSuppression.RangeEvent>().also { rangeEvents = it }
                                    list.add(
                                        DiagnosticSuppression.RangeEvent(
                                            line = sourceLine,
                                            order = orderCounter++,
                                            isDisable = false,
                                            codes = parsed.codes
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                if (nl < 0) {
                    break
                }
                cursor = nl + 1
                lineIndex += 1
            }
        }

        if (lineAllDisabled == null && lineCodesDisabled == null && rangeEvents == null) {
            return null
        }

        val sortedEvents = rangeEvents
            ?.sortedWith(compareBy<DiagnosticSuppression.RangeEvent>({ it.line }, { it.order }))
            ?: emptyList()

        return DiagnosticSuppression(
            lineAllDisabled = lineAllDisabled ?: emptySet(),
            lineCodesDisabled = lineCodesDisabled ?: emptyMap(),
            rangeEvents = sortedEvents
        )
    }

    /**
     * Preferred LuaLS alias for a checker diagnostic code (used by LSP quick fixes).
     * Falls back to the canonical code itself when no standard LuaLS alias exists.
     */
    fun preferredLuaLsAlias(code: String): String {
        val trimmed = code.trim()
        return CODE_TO_PREFERRED_ALIAS[trimmed.lowercase()] ?: trimmed
    }

    /**
     * True when [code] identifies a semantic checker diagnostic (not a parse or synthetic diagnostic).
     */
    fun isCheckerDiagnosticCode(code: String?): Boolean {
        if (code.isNullOrBlank()) {
            return false
        }
        val normalized = code.trim().lowercase()
        return normalized.startsWith("checker.") || normalized in ALL_KNOWN_CODES
    }

    internal fun aliasesForDiagnosticCode(normalizedCode: String): List<String> =
        CODE_TO_EQUIVALENTS[normalizedCode] ?: emptyList()

    private enum class DirectiveKind {
        DISABLE_NEXT_LINE,
        DISABLE_LINE,
        DISABLE,
        ENABLE
    }

    private data class ParsedDirective(
        val kind: DirectiveKind,
        val codes: Set<String>?
    )

    private fun parseDirectiveLine(rawLine: String): ParsedDirective? {
        var content = rawLine.trim()
        if (content.startsWith("--[[")) {
            content = content.removePrefix("--[[").removeSuffix("]]").trim()
        } else if (content.startsWith("--")) {
            var idx = 0
            while (idx < content.length && content[idx] == '-') {
                idx++
            }
            content = content.substring(idx).trim()
        } else if (!content.startsWith(DIAGNOSTIC_TAG, ignoreCase = true)) {
            return null
        }

        if (!content.startsWith(DIAGNOSTIC_TAG, ignoreCase = true)) {
            return null
        }
        val afterTag = content.substring(DIAGNOSTIC_TAG.length)
        if (afterTag.isEmpty() || !afterTag[0].isWhitespace()) {
            return null
        }
        val rest = afterTag.trimStart()
        if (rest.isEmpty()) {
            return null
        }

        // Split action keyword before whitespace or ':'.
        var actionEnd = 0
        while (actionEnd < rest.length && !rest[actionEnd].isWhitespace() && rest[actionEnd] != ':') {
            actionEnd++
        }
        val action = rest.substring(0, actionEnd).lowercase()
        val kind = when (action) {
            "disable-next-line" -> DirectiveKind.DISABLE_NEXT_LINE
            "disable-line" -> DirectiveKind.DISABLE_LINE
            "disable" -> DirectiveKind.DISABLE
            "enable" -> DirectiveKind.ENABLE
            else -> return null
        }

        val tail = rest.substring(actionEnd).trimStart()
        if (tail.isEmpty()) {
            return ParsedDirective(kind = kind, codes = null)
        }
        val codeSection = if (tail[0] == ':') {
            tail.substring(1)
        } else if (tail.startsWith("--")) {
            // Bare directive followed by an inline comment (`---@diagnostic disable-next-line -- why`)
            return ParsedDirective(kind = kind, codes = null)
        } else {
            return null
        }

        val withoutComment = stripTrailingComment(codeSection).trim()
        if (withoutComment.isEmpty()) {
            return ParsedDirective(kind = kind, codes = null)
        }

        val expanded = hashSetOf<String>()
        withoutComment.split(',').forEach { part ->
            val token = extractCodeToken(part.trim())
            if (token != null) {
                expandToken(token, expanded)
            }
        }
        if (expanded.isEmpty()) {
            return ParsedDirective(kind = kind, codes = null)
        }
        return ParsedDirective(kind = kind, codes = expanded)
    }

    private fun stripTrailingComment(text: String): String {
        val commentIdx = text.indexOf("--")
        return if (commentIdx >= 0) text.substring(0, commentIdx) else text
    }

    private fun extractCodeToken(segment: String): String? {
        if (segment.isEmpty()) return null
        var end = 0
        while (end < segment.length) {
            val ch = segment[end]
            if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') {
                end++
            } else {
                break
            }
        }
        return if (end > 0) segment.substring(0, end).lowercase() else null
    }

    private fun expandToken(normalizedToken: String, out: MutableSet<String>) {
        val group = CODE_TO_EQUIVALENTS[normalizedToken]
        if (group != null) {
            out.addAll(group)
        } else {
            out.add(normalizedToken)
        }
    }
}
