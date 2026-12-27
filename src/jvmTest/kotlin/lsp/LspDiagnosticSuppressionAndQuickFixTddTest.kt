package lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LspDiagnosticSuppressionAndQuickFixTddTest {

    // -------------------------------------------------------------------------
    // 1. Pure-KMP `---@diagnostic` suppression directives
    // -------------------------------------------------------------------------

    @Test
    fun disable_next_line_suppresses_matching_luals_alias_and_preserves_other_lines_and_codes() {
        val source = """
            ---@diagnostic disable-next-line: unused-local
            local suppressedUnused = 1
            local visibleUnused = 2
            ---@diagnostic disable-next-line: unused-local
            local x = missingGlobal
            return x
        """.trimIndent()

        val diagnostics = analyzeStandaloneDiagnostics(source)
        val unusedMessages = diagnostics.filter { it.code == "checker.local.unused" }.map { it.message }
        val globalMessages = diagnostics.filter { it.code == "checker.global.unresolved" }.map { it.message }

        assertFalse(
            unusedMessages.any { "suppressedUnused" in it },
            "suppressedUnused should be suppressed; actual: $unusedMessages"
        )
        assertTrue(
            unusedMessages.any { "visibleUnused" in it },
            "visibleUnused on the line outside disable-next-line scope must NOT be suppressed; actual: $unusedMessages"
        )
        assertTrue(
            globalMessages.any { "missingGlobal" in it },
            "Non-matching code (undefined-global vs unused-local) must NOT be suppressed; actual: $globalMessages"
        )
    }

    @Test
    fun disable_next_line_accepts_canonical_codes_short_comments_and_bare_form() {
        val source = """
            --@diagnostic disable-next-line: checker.local.unused
            local a = 1
            ---@diagnostic disable-next-line: checker.global.unresolved
            local b = ghostOne
            --@diagnostic disable-next-line
            local c = ghostTwo
            local d = ghostThree
            return b, d
        """.trimIndent()

        val diagnostics = analyzeStandaloneDiagnostics(source)

        assertFalse(
            diagnostics.any { "Unused local 'a'" in it.message },
            "Short comment canonical checker.local.unused should suppress 'a'; actual: $diagnostics"
        )
        assertFalse(
            diagnostics.any { "ghostOne" in it.message },
            "Canonical checker.global.unresolved should suppress 'ghostOne'; actual: $diagnostics"
        )
        assertFalse(
            diagnostics.any { "Unused local 'c'" in it.message || "ghostTwo" in it.message },
            "Bare disable-next-line should suppress all diagnostics on the next line; actual: $diagnostics"
        )
        assertTrue(
            diagnostics.any { it.code == "checker.global.unresolved" && "ghostThree" in it.message },
            "Line after bare disable-next-line must NOT be suppressed; actual: $diagnostics"
        )
    }

    @Test
    fun disable_next_line_supports_comma_separated_multiple_codes_and_return_type_mismatch() {
        val source = """
            ---@return number
            local function badReturn()
                ---@diagnostic disable-next-line: return-type-mismatch
                return "not-a-number"
            end

            ---@diagnostic disable-next-line: unused-local, undefined-global
            local ignored = unknownName
            return badReturn()
        """.trimIndent()

        val diagnostics = analyzeStandaloneDiagnostics(source)
        assertTrue(
            diagnostics.isEmpty(),
            "Expected all suppressed diagnostics to disappear; actual: $diagnostics"
        )
    }

    @Test
    fun disable_line_suppresses_same_line_with_doc_and_short_comments() {
        val source = """
            local a = 1 ---@diagnostic disable-line: unused-local
            local b = 2 --@diagnostic disable-line: checker.local.unused
            local c = unknownA --@diagnostic disable-line: undefined-global
            local d = unknownB --@diagnostic disable-line: unused-local
            local e = 5
            return c, d
        """.trimIndent()

        val diagnostics = analyzeStandaloneDiagnostics(source)

        assertFalse(diagnostics.any { "Unused local 'a'" in it.message }, "actual: $diagnostics")
        assertFalse(diagnostics.any { "Unused local 'b'" in it.message }, "actual: $diagnostics")
        assertFalse(diagnostics.any { "unknownA" in it.message }, "actual: $diagnostics")
        assertTrue(
            diagnostics.any { it.code == "checker.global.unresolved" && "unknownB" in it.message },
            "disable-line with unused-local must NOT suppress undefined-global on same line; actual: $diagnostics"
        )
        assertTrue(
            diagnostics.any { it.code == "checker.local.unused" && "Unused local 'e'" in it.message },
            "Following line must NOT be suppressed by disable-line; actual: $diagnostics"
        )
    }

    @Test
    fun disable_and_enable_block_scope_and_eof_scope_work_accurately() {
        val source = """
            local beforeUnused = 1
            ---@diagnostic disable: unused-local, lowercase-global
            local insideUnused = unknownInside
            ---@diagnostic enable: unused-local
            local afterReEnabledUnused = unknownStillDisabled
            ---@diagnostic enable: undefined-global
            local afterAllEnabled = unknownAfterEnable
            ---@diagnostic disable
            local eofSuppressed = unknownAtEof
            return afterAllEnabled
        """.trimIndent()

        val diagnostics = analyzeStandaloneDiagnostics(source)

        assertTrue(
            diagnostics.any { it.code == "checker.local.unused" && "beforeUnused" in it.message },
            "Line before disable block must NOT be suppressed; actual: $diagnostics"
        )
        assertFalse(
            diagnostics.any { "insideUnused" in it.message || "unknownInside" in it.message },
            "Lines inside disable block should be suppressed; actual: $diagnostics"
        )
        assertTrue(
            diagnostics.any { it.code == "checker.local.unused" && "afterReEnabledUnused" in it.message },
            "unused-local was re-enabled and must fire; actual: $diagnostics"
        )
        assertFalse(
            diagnostics.any { "unknownStillDisabled" in it.message },
            "undefined-global/lowercase-global is still disabled until enabled; actual: $diagnostics"
        )
        assertTrue(
            diagnostics.any { it.code == "checker.global.unresolved" && "unknownAfterEnable" in it.message },
            "After enable: undefined-global, unknownAfterEnable must fire; actual: $diagnostics"
        )
        assertFalse(
            diagnostics.any { "eofSuppressed" in it.message || "unknownAtEof" in it.message },
            "Bare disable without matching enable must suppress until EOF; actual: $diagnostics"
        )
    }

    @Test
    fun lsp_publishes_filtered_diagnostics_with_suppression_directives() {
        val service = initializedService()
        val uri = "file:///workspace/suppression_lsp.lua"
        val source = """
            ---@diagnostic disable-next-line: unused-local
            local hidden = 1
            local shown = 2
            return 0
        """.trimIndent()

        val published = service.didOpen(openParams(uri, source, version = 1))
        val unused = published.diagnostics.filter { it.code?.left == "checker.local.unused" }
        assertEquals(1, unused.size, "Only 'shown' should remain; actual: ${published.diagnostics}")
        assertTrue("shown" in unused.single().message)
    }

    // -------------------------------------------------------------------------
    // 2. ALua+ Auto-Import Quick Fix (`ArrayList`, `TextView`, `GradientDrawable`)
    // -------------------------------------------------------------------------

    @Test
    fun auto_import_quick_fix_for_arraylist_inserts_import_after_require_import_and_clears_diagnostic() {
        val service = initializedService()
        val uri = "file:///workspace/auto_import_arraylist.lua"
        val source = """
            require "import"

            local list = ArrayList()
            return list
        """.trimIndent()

        service.didOpen(openParams(uri, source, version = 1))
        val identRange = rangeOf(source, "ArrayList")
        val unresolvedDiag = Diagnostic(
            identRange,
            "Unresolved global 'ArrayList'.",
            DiagnosticSeverity.Warning,
            "lua-parser"
        ).apply {
            code = Either.forLeft("checker.global.unresolved")
        }

        val actions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                identRange,
                CodeActionContext(listOf(unresolvedDiag), listOf(CodeActionKind.QuickFix))
            )
        ).mapNotNull { if (it.isRight) it.right else null }

        val importAction = actions.firstOrNull { it.title == "Import 'java.util.ArrayList'" }
        assertNotNull(
            importAction,
            "Expected Import 'java.util.ArrayList' quick fix; actual titles: ${actions.map(CodeAction::getTitle)}"
        )
        assertEquals(CodeActionKind.QuickFix, importAction.kind)

        val updated = applyWorkspaceEdit(source, uri, importAction.edit)
        val expected = """
            require "import"
            import "java.util.ArrayList"

            local list = ArrayList()
            return list
        """.trimIndent()
        assertEquals(expected, updated)

        val republished = service.didChange(fullChange(uri, version = 2, text = updated)).first()
        assertTrue(
            republished.diagnostics.none { it.code?.left == "checker.global.unresolved" },
            "Diagnostic should stay clear after applying import; actual: ${republished.diagnostics}"
        )

        // No duplicate import quick fix once `import "java.util.ArrayList"` is already present.
        val afterActions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                rangeOf(updated, "ArrayList", occurrence = 2),
                CodeActionContext(emptyList(), listOf(CodeActionKind.QuickFix))
            )
        ).mapNotNull { if (it.isRight) it.right else null }
        assertTrue(
            afterActions.none { it.title == "Import 'java.util.ArrayList'" },
            "Already-imported class must not offer duplicate import; actual: ${afterActions.map(CodeAction::getTitle)}"
        )
    }

    @Test
    fun auto_import_quick_fix_for_textview_and_gradient_drawable_when_android_jar_available() {
        val androidJar = JvmWorkspaceConfiguration.discoverReflectiveAndroidJarPath()
        if (androidJar == null) {
            return
        }

        val service = initializedService(
            mapOf(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY to androidJar)
        )
        val uri = "file:///workspace/auto_import_android.lua"
        val source = """
            require "import"
            import "android.app.Activity"

            local tv = TextView(activity)
            local bg = GradientDrawable()
            return tv, bg
        """.trimIndent()

        service.didOpen(openParams(uri, source, version = 1))

        val tvRange = rangeOf(source, "TextView")
        val tvDiag = Diagnostic(
            tvRange,
            "Unresolved global 'TextView'.",
            DiagnosticSeverity.Warning,
            "lua-parser"
        ).apply {
            code = Either.forLeft("checker.global.unresolved")
        }

        val tvActions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                tvRange,
                CodeActionContext(listOf(tvDiag), listOf(CodeActionKind.QuickFix))
            )
        ).mapNotNull { if (it.isRight) it.right else null }

        val tvImport = tvActions.firstOrNull { it.title == "Import 'android.widget.TextView'" }
        assertNotNull(
            tvImport,
            "Expected Import 'android.widget.TextView'; actual: ${tvActions.map(CodeAction::getTitle)}"
        )
        assertEquals(CodeActionKind.QuickFix, tvImport.kind)

        val afterTv = applyWorkspaceEdit(source, uri, tvImport.edit)
        val expectedAfterTv = """
            require "import"
            import "android.app.Activity"
            import "android.widget.TextView"

            local tv = TextView(activity)
            local bg = GradientDrawable()
            return tv, bg
        """.trimIndent()
        assertEquals(expectedAfterTv, afterTv)

        val republished = service.didChange(fullChange(uri, version = 2, text = afterTv)).first()
        assertTrue(
            republished.diagnostics.none { it.code?.left == "checker.global.unresolved" && "TextView" in it.message },
            "TextView diagnostic should be clear after import; actual: ${republished.diagnostics}"
        )

        // Verify GradientDrawable (outside DEFAULT_IMPORT_PREFIXES, in android.graphics.drawable) resolves via android.jar index!
        val bgRange = rangeOf(afterTv, "GradientDrawable")
        val bgActions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                bgRange,
                CodeActionContext(emptyList(), listOf(CodeActionKind.QuickFix))
            )
        ).mapNotNull { if (it.isRight) it.right else null }

        val bgImport = bgActions.firstOrNull { it.title == "Import 'android.graphics.drawable.GradientDrawable'" }
        assertNotNull(
            bgImport,
            "Expected cursor auto-import for GradientDrawable; actual: ${bgActions.map(CodeAction::getTitle)}"
        )
    }

    @Test
    fun auto_import_quick_fix_inserts_at_line_zero_when_no_import_header_exists() {
        val service = initializedService()
        val uri = "file:///workspace/auto_import_line0.lua"
        val source = "local f = File(\"/tmp/a\")\nreturn f"

        service.didOpen(openParams(uri, source, version = 1))
        val fileRange = rangeOf(source, "File")
        val diag = Diagnostic(
            fileRange,
            "Unresolved global 'File'.",
            DiagnosticSeverity.Warning,
            "lua-parser"
        ).apply {
            code = Either.forLeft("checker.global.unresolved")
        }

        val actions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                fileRange,
                CodeActionContext(listOf(diag), listOf(CodeActionKind.QuickFix))
            )
        ).mapNotNull { if (it.isRight) it.right else null }

        val importAction = actions.firstOrNull { it.title == "Import 'java.io.File'" }
        assertNotNull(importAction, "Expected Import 'java.io.File'; actual: ${actions.map(CodeAction::getTitle)}")

        val updated = applyWorkspaceEdit(source, uri, importAction.edit)
        assertEquals("import \"java.io.File\"\nlocal f = File(\"/tmp/a\")\nreturn f", updated)
    }

    // -------------------------------------------------------------------------
    // 3. Suppress Diagnostic & Unused Local Quick Fixes
    // -------------------------------------------------------------------------

    @Test
    fun suppress_diagnostic_quick_fix_inserts_indented_directive_and_clears_diagnostic_on_reanalysis() {
        val service = initializedService()
        val uri = "file:///workspace/quickfix_suppress.lua"
        val source = """
            local function run()
                local value = mysteryGlobal
                return value
            end
            return run
        """.trimIndent()

        val opened = service.didOpen(openParams(uri, source, version = 1))
        val globalDiag = opened.diagnostics.firstOrNull { it.code?.left == "checker.global.unresolved" }
        assertNotNull(globalDiag, "Expected unresolved global diagnostic; actual: ${opened.diagnostics}")

        val actions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                globalDiag.range,
                CodeActionContext(listOf(globalDiag), listOf(CodeActionKind.QuickFix))
            )
        ).mapNotNull { if (it.isRight) it.right else null }

        val suppressAction = actions.firstOrNull { it.title == "Disable 'undefined-global' on this line" }
        assertNotNull(
            suppressAction,
            "Expected suppress quick fix; actual: ${actions.map(CodeAction::getTitle)}"
        )
        assertEquals(CodeActionKind.QuickFix, suppressAction.kind)

        val updated = applyWorkspaceEdit(source, uri, suppressAction.edit)
        val expected = """
            local function run()
                ---@diagnostic disable-next-line: undefined-global
                local value = mysteryGlobal
                return value
            end
            return run
        """.trimIndent()
        assertEquals(expected, updated)

        val republished = service.didChange(fullChange(uri, version = 2, text = updated)).first()
        assertTrue(
            republished.diagnostics.isEmpty(),
            "Diagnostic must disappear on re-analysis after applying suppress quick fix; actual: ${republished.diagnostics}"
        )
    }

    @Test
    fun unused_local_quick_fix_prefixes_with_underscore_and_clears_diagnostic() {
        val service = initializedService()
        val uri = "file:///workspace/quickfix_unused_local.lua"
        val source = """
            local tempValue = 42
            return 1
        """.trimIndent()

        val opened = service.didOpen(openParams(uri, source, version = 1))
        val unusedDiag = opened.diagnostics.firstOrNull { it.code?.left == "checker.local.unused" }
        assertNotNull(unusedDiag, "Expected unused-local diagnostic; actual: ${opened.diagnostics}")

        val actions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                unusedDiag.range,
                CodeActionContext(listOf(unusedDiag), listOf(CodeActionKind.QuickFix))
            )
        ).mapNotNull { if (it.isRight) it.right else null }

        val prefixAction = actions.firstOrNull { it.title == "Prefix 'tempValue' with '_'" }
        assertNotNull(
            prefixAction,
            "Expected unused-local prefix quick fix; actual: ${actions.map(CodeAction::getTitle)}"
        )
        assertTrue(
            actions.any { it.title == "Disable 'unused-local' on this line" },
            "Expected suppress quick fix alongside prefix quick fix; actual: ${actions.map(CodeAction::getTitle)}"
        )

        val updated = applyWorkspaceEdit(source, uri, prefixAction.edit)
        assertEquals("local _tempValue = 42\nreturn 1", updated)

        val republished = service.didChange(fullChange(uri, version = 2, text = updated)).first()
        assertTrue(
            republished.diagnostics.isEmpty(),
            "Unused local diagnostic must disappear after prefixing with '_'; actual: ${republished.diagnostics}"
        )
    }

    @Test
    fun code_actions_respect_only_filter_and_skip_parse_diagnostics() {
        val service = initializedService()
        val uri = "file:///workspace/quickfix_filters.lua"
        val source = "local unusedOne = 1\nlocal =\nreturn 0"

        val opened = service.didOpen(openParams(uri, source, version = 1))
        val parseDiag = opened.diagnostics.firstOrNull { it.code?.left == "lua-parse" }
        assertNotNull(parseDiag, "Expected parse diagnostic; actual: ${opened.diagnostics}")

        val parseActions = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                parseDiag.range,
                CodeActionContext(listOf(parseDiag), listOf(CodeActionKind.QuickFix))
            )
        )
        assertTrue(parseActions.isEmpty(), "Parse diagnostics should not emit checker quick fixes; actual: $parseActions")

        val refactorOnly = service.codeActions(
            CodeActionParams(
                TextDocumentIdentifier(uri),
                Range(Position(0, 0), Position(0, 15)),
                CodeActionContext(opened.diagnostics, listOf(CodeActionKind.Refactor))
            )
        )
        assertTrue(refactorOnly.isEmpty(), "Refactor-only request must not return QuickFix actions; actual: $refactorOnly")
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun analyzeStandaloneDiagnostics(source: String) =
        SemanticPipeline().analyze(LuaParser().parse(source)).model.getDiagnostics()

    private fun initializedService(metadata: Map<String, String> = emptyMap()): LuaLanguageService {
        return LuaLanguageService(initialWorkspaceMetadata = metadata).apply {
            initialize(InitializeParams())
            flushBackgroundRebuild()
        }
    }

    private fun openParams(uri: String, text: String, version: Int = 1): DidOpenTextDocumentParams =
        DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", version, text))

    private fun fullChange(uri: String, version: Int, text: String): DidChangeTextDocumentParams =
        DidChangeTextDocumentParams(
            VersionedTextDocumentIdentifier(uri, version),
            listOf(TextDocumentContentChangeEvent(text))
        )

    private fun rangeOf(source: String, needle: String, occurrence: Int = 1): Range {
        var from = 0
        var found = 0
        while (from <= source.length) {
            val idx = source.indexOf(needle, from)
            require(idx >= 0) { "Needle '$needle' (occurrence=$occurrence) not found in:\n$source" }
            found++
            if (found == occurrence) {
                val start = offsetToPosition(source, idx)
                val end = offsetToPosition(source, idx + needle.length)
                return Range(start, end)
            }
            from = idx + needle.length
        }
        error("Unreachable")
    }

    private fun offsetToPosition(source: String, offset: Int): Position {
        var line = 0
        var lastBreak = -1
        for (i in 0 until offset) {
            if (source[i] == '\n') {
                line++
                lastBreak = i
            }
        }
        return Position(line, offset - (lastBreak + 1))
    }

    private fun applyWorkspaceEdit(source: String, uri: String, edit: WorkspaceEdit?): String {
        assertNotNull(edit, "Expected non-null WorkspaceEdit")
        val edits: List<TextEdit> = edit.changes?.get(uri).orEmpty()
        assertTrue(edits.isNotEmpty(), "Expected TextEdits for $uri")
        var current = source
        val sortedDesc = edits.sortedWith(
            compareByDescending<TextEdit> { it.range.start.line }
                .thenByDescending { it.range.start.character }
        )
        for (textEdit in sortedDesc) {
            val startOffset = positionToOffset(current, textEdit.range.start)
            val endOffset = positionToOffset(current, textEdit.range.end)
            current = current.substring(0, startOffset) + textEdit.newText + current.substring(endOffset)
        }
        return current
    }

    private fun positionToOffset(source: String, pos: Position): Int {
        var line = 0
        var i = 0
        while (i < source.length && line < pos.line) {
            if (source[i] == '\n') {
                line++
            }
            i++
        }
        return (i + pos.character).coerceIn(0, source.length)
    }
}
