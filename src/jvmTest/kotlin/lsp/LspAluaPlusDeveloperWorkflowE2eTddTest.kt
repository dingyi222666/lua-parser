package lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.lsp.LuaWorkspaceService
import io.github.dingyi222666.luaparser.parser.LuaParser
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CompletionItemTag
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentSymbolCapabilities
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.LinkedEditingRangeParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end AndroLua+ developer workflow tests exercising a real [LuaLanguageService]
 * (with host Android SDK `android.jar` + sample `classes.dex`) across multi-step
 * editing, auto-import, layout navigation, hover, completion, references, rename,
 * formatting, live dynamic DEX mounting via `didChangeWatchedFiles`, and character-by-
 * character mid-keystroke recovery.
 */
class LspAluaPlusDeveloperWorkflowE2eTddTest {

    // -------------------------------------------------------------------------
    // Workflow 1 — End-to-End Auto-Import + Layout + Completion + Hover + Goto-Def + QuickFix
    // -------------------------------------------------------------------------

    @Test
    fun workflow1_auto_import_layout_completion_hover_gotodef_and_quickfix() {
        val androidJar = requireAndroidJarOrSkip() ?: return
        val tempRoot = Files.createTempDirectory("alua-wf1-")
        val service = createService(
            root = tempRoot,
            metadata = mapOf(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY to androidJar)
        )
        try {
            val alyPath = tempRoot.resolve("layout/profile.aly")
            alyPath.parent.createDirectories()
            val profileAly = """
                {
                  LinearLayout,
                  orientation = "vertical",
                  {
                    TextView,
                    id = "headerTitle",
                    text = "Profile",
                  },
                  {
                    Button,
                    id = "saveBtn",
                    text = "Save",
                  },
                  {
                    WebView,
                    id = "detailWeb",
                  },
                }
            """.trimIndent()
            alyPath.writeText(profileAly)
            val alyUri = alyPath.toUri().toString()

            val mainPath = tempRoot.resolve("main.lua")
            val mainUri = mainPath.toUri().toString()

            // Step 1: Open layout/profile.aly and main.lua (initially missing loadlayout so
            // headerTitle flags checker.global.unresolved, and GradientDrawable is unimported).
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(alyUri, "lua", 1, profileAly)))

            val step1Source = """
                require "import"
                import "android.widget.*"
                import "android.view.*"
                import "android.webkit.*"

                -- Profile screen setup
                local bg = GradientDrawable()
                local preview = headerTitle
                return bg, preview
            """.trimIndent()
            mainPath.writeText(step1Source)
            val step1Diags = service.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(mainUri, "lua", 1, step1Source))
            )
            assertTrue(
                step1Diags.diagnostics.any { codeOf(it) == "checker.global.unresolved" && "headerTitle" in it.message },
                "Expected checker.global.unresolved for headerTitle before loadlayout; got ${step1Diags.diagnostics}"
            )

            // Step 2: Add loadlayout("layout/profile") and probe GradientDrawable before import.
            var version = 2
            val step2Source = """
                require "import"
                import "android.widget.*"
                import "android.view.*"
                import "android.webkit.*"

                -- Profile screen setup
                activity.setContentView(loadlayout("layout/profile"))
                local bg = GradientDrawable()
                bg:
            """.trimIndent()
            val step2Diags = service.didChange(fullChange(mainUri, version++, step2Source)).first()
            assertTrue(
                step2Diags.diagnostics.none { codeOf(it) == "checker.global.unresolved" && "headerTitle" in it.message },
                "loadlayout(\"layout/profile\") should register headerTitle; got ${step2Diags.diagnostics}"
            )

            // Before importing GradientDrawable, bg: must NOT resolve GradientDrawable methods.
            val bgColonPosBefore = positionAfter(step2Source, "bg:")
            val beforeBgLabels = service.completion(mainUri, bgColonPosBefore.line, bgColonPosBefore.character)
                .items.map { it.label }
            assertFalse(
                "setCornerRadius" in beforeBgLabels,
                "Before auto-import, bg: should not complete GradientDrawable.setCornerRadius; got $beforeBgLabels"
            )

            // Request textDocument/codeAction on GradientDrawable both with an explicit
            // checker.global.unresolved diagnostic AND via cursor-based auto-import.
            val gdRange = rangeOf(step2Source, "GradientDrawable")
            val syntheticUnresolved = Diagnostic(
                gdRange,
                "Unresolved global 'GradientDrawable'.",
                DiagnosticSeverity.Warning,
                "lua-parser"
            ).apply { code = Either.forLeft("checker.global.unresolved") }

            val diagBackedActions = extractCodeActions(
                service.codeActions(
                    CodeActionParams(
                        TextDocumentIdentifier(mainUri),
                        gdRange,
                        CodeActionContext(listOf(syntheticUnresolved), listOf(CodeActionKind.QuickFix))
                    )
                )
            )
            val cursorActions = extractCodeActions(
                service.codeActions(
                    CodeActionParams(
                        TextDocumentIdentifier(mainUri),
                        gdRange,
                        CodeActionContext(step2Diags.diagnostics, listOf(CodeActionKind.QuickFix))
                    )
                )
            )
            val importAction = diagBackedActions.firstOrNull {
                it.title == "Import 'android.graphics.drawable.GradientDrawable'"
            }
            assertNotNull(
                importAction,
                "Expected diagnostic-backed auto-import for GradientDrawable; got ${diagBackedActions.map(CodeAction::getTitle)}"
            )
            assertTrue(
                cursorActions.any { it.title == "Import 'android.graphics.drawable.GradientDrawable'" },
                "Expected cursor auto-import for GradientDrawable even with real diagnostics; got ${cursorActions.map(CodeAction::getTitle)}"
            )

            // Apply the auto-import WorkspaceEdit via didChange.
            val afterImportSource = applyWorkspaceEdit(step2Source, mainUri, importAction.edit)
            assertTrue(
                afterImportSource.contains("""import "android.graphics.drawable.GradientDrawable""""),
                "Expected GradientDrawable import inserted:\n$afterImportSource"
            )
            val afterImportDiags = service.didChange(fullChange(mainUri, version++, afterImportSource)).first()
            assertTrue(
                afterImportDiags.diagnostics.none { codeOf(it) == "checker.global.unresolved" },
                "Expected no unresolved-global diagnostics after auto-import; got ${afterImportDiags.diagnostics}"
            )

            // Verify bg: NOW completes setColor and setCornerRadius!
            val bgColonPosAfter = positionAfter(afterImportSource, "bg:")
            val afterBgLabels = service.completion(mainUri, bgColonPosAfter.line, bgColonPosAfter.character)
                .items.map { it.label }
            assertTrue(
                "setColor" in afterBgLabels && "setCornerRadius" in afterBgLabels,
                "Expected bg: completion to contain setColor & setCornerRadius after auto-import; got $afterBgLabels"
            )

            // Step 3: Write real layout property/event code -> verify 0 diagnostics, goto-def, hover, null non-symbol hover.
            val step3Source = """
                require "import"
                import "android.widget.*"
                import "android.view.*"
                import "android.webkit.*"
                import "android.graphics.drawable.GradientDrawable"

                -- Profile screen setup
                activity.setContentView(loadlayout("layout/profile"))
                local bg = GradientDrawable()
                bg:setColor(0xFFFFFFFF)
                bg:setCornerRadius(12)
                headerTitle.textColor = 0xFF2196F3
                saveBtn.onClick = function(v)
                  headerTitle.text = tostring(v)
                end
                detailWeb.loadUrl("https://example.com")
            """.trimIndent()
            val step3Diags = service.didChange(fullChange(mainUri, version++, step3Source)).first()
            assertTrue(
                step3Diags.diagnostics.isEmpty(),
                "Expected 0 diagnostics on valid ALua+ layout + GradientDrawable code; got ${step3Diags.diagnostics}"
            )

            // Goto-definition on headerTitle jumps to layout/profile.aly at `id = "headerTitle"`.
            val headerPos = positionOf(step3Source, "headerTitle.textColor")
            val headerDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), headerPos))
            val expectedHeaderLine = positionOf(profileAly, """id = "headerTitle"""").line
            assertTrue(
                headerDefs.any { it.uri == alyUri && it.range.start.line == expectedHeaderLine },
                "Expected headerTitle definition at $alyUri:${expectedHeaderLine + 1}; got $headerDefs"
            )

            // Hover on headerTitle -> TextView; saveBtn -> Button; detailWeb -> WebView.
            val headerHover = assertNotNull(
                hoverAt(service, mainUri, headerPos),
                "Expected hover on headerTitle"
            )
            assertTrue(
                headerHover.contains("TextView"),
                "Expected TextView in headerTitle hover; got:\n$headerHover"
            )
            val saveBtnPos = positionOf(step3Source, "saveBtn.onClick")
            val saveBtnHover = assertNotNull(
                hoverAt(service, mainUri, saveBtnPos),
                "Expected hover on saveBtn"
            )
            assertTrue(
                saveBtnHover.contains("Button"),
                "Expected Button in saveBtn hover; got:\n$saveBtnHover"
            )
            val detailWebPos = positionOf(step3Source, "detailWeb.loadUrl")
            val detailWebHover = assertNotNull(
                hoverAt(service, mainUri, detailWebPos),
                "Expected hover on detailWeb"
            )
            assertTrue(
                detailWebHover.contains("WebView"),
                "Expected WebView in detailWeb hover; got:\n$detailWebHover"
            )

            // Layout path string goto-definition -> layout/profile.aly.
            val layoutPathPos = positionOf(step3Source, "layout/profile")
            val layoutPathDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), layoutPathPos))
            assertTrue(
                layoutPathDefs.any { it.uri == alyUri },
                "Expected loadlayout(\"layout/profile\") definition to jump to $alyUri; got $layoutPathDefs"
            )

            // Layout view member completions: write-only JavaBean property, event sugar, WebView method.
            val headerDotPos = positionAfter(step3Source, "headerTitle.")
            val headerLabels = service.completion(mainUri, headerDotPos.line, headerDotPos.character).items.map { it.label }
            assertTrue(
                "textColor" in headerLabels && "setText" in headerLabels,
                "Expected textColor & setText on headerTitle.; got $headerLabels"
            )
            val saveDotPos = positionAfter(step3Source, "saveBtn.")
            val saveLabels = service.completion(mainUri, saveDotPos.line, saveDotPos.character).items.map { it.label }
            assertTrue(
                "onClick" in saveLabels,
                "Expected ALua+ event sugar onClick on saveBtn.; got $saveLabels"
            )
            val webDotPos = positionAfter(step3Source, "detailWeb.")
            val webLabels = service.completion(mainUri, webDotPos.line, webDotPos.character).items.map { it.label }
            assertTrue(
                "loadUrl" in webLabels,
                "Expected WebView.loadUrl on detailWeb.; got $webLabels"
            )

            // Hover on whitespace, keywords, and comments MUST return null.
            val commentLine = positionOf(step3Source, "-- Profile screen setup").line
            assertNull(hoverAt(service, mainUri, Position(commentLine, 3)), "Comment hover must be null")
            assertNull(hoverAt(service, mainUri, Position(commentLine - 1, 0)), "Blank line hover must be null")
            val localLine = positionOf(step3Source, "local bg =").line
            assertNull(hoverAt(service, mainUri, Position(localLine, 0)), "'local' keyword hover must be null")
            val funcPos = positionOf(step3Source, "function(v)")
            assertNull(hoverAt(service, mainUri, funcPos), "'function' keyword hover must be null")
            val endPos = positionOf(step3Source, "end\ndetailWeb")
            assertNull(hoverAt(service, mainUri, endPos), "'end' keyword hover must be null")

            // Step 4: Add unused local `local tempDebug = 1` -> verify BOTH quick fixes work cleanly.
            val step4Source = "$step3Source\nlocal tempDebug = 1\n"
            val step4Diags = service.didChange(fullChange(mainUri, version++, step4Source)).first()
            val unusedDiag = step4Diags.diagnostics.firstOrNull {
                codeOf(it) == "checker.local.unused" && "tempDebug" in it.message
            }
            assertNotNull(
                unusedDiag,
                "Expected checker.local.unused for tempDebug; got ${step4Diags.diagnostics}"
            )

            val unusedActions = extractCodeActions(
                service.codeActions(
                    CodeActionParams(
                        TextDocumentIdentifier(mainUri),
                        unusedDiag.range,
                        CodeActionContext(listOf(unusedDiag), listOf(CodeActionKind.QuickFix))
                    )
                )
            )
            val prefixAction = unusedActions.firstOrNull { it.title == "Prefix 'tempDebug' with '_'" }
            val suppressAction = unusedActions.firstOrNull { it.title == "Disable 'unused-local' on this line" }
            assertNotNull(
                prefixAction,
                "Expected \"Prefix 'tempDebug' with '_'\" quick fix; got ${unusedActions.map(CodeAction::getTitle)}"
            )
            assertNotNull(
                suppressAction,
                "Expected \"Disable 'unused-local' on this line\" quick fix; got ${unusedActions.map(CodeAction::getTitle)}"
            )

            // Apply QuickFix A: Prefix with '_'
            val prefixedSource = applyWorkspaceEdit(step4Source, mainUri, prefixAction.edit)
            assertTrue("local _tempDebug = 1" in prefixedSource, "Expected prefixed local:\n$prefixedSource")
            val prefixedDiags = service.didChange(fullChange(mainUri, version++, prefixedSource)).first()
            assertTrue(
                prefixedDiags.diagnostics.isEmpty(),
                "Expected 0 diagnostics after prefixing tempDebug with '_'; got ${prefixedDiags.diagnostics}"
            )

            // Restore step4Source and apply QuickFix B: Disable 'unused-local' on this line
            val restoredDiags = service.didChange(fullChange(mainUri, version++, step4Source)).first()
            assertTrue(
                restoredDiags.diagnostics.any { codeOf(it) == "checker.local.unused" && "tempDebug" in it.message },
                "Expected unused-local to reappear before testing suppression"
            )
            val suppressedSource = applyWorkspaceEdit(step4Source, mainUri, suppressAction.edit)
            assertTrue(
                "---@diagnostic disable-next-line: unused-local" in suppressedSource,
                "Expected suppression comment inserted:\n$suppressedSource"
            )
            val suppressedDiags = service.didChange(fullChange(mainUri, version++, suppressedSource)).first()
            assertTrue(
                suppressedDiags.diagnostics.isEmpty(),
                "Expected 0 diagnostics after suppressing unused-local; got ${suppressedDiags.diagnostics}"
            )
        } finally {
            service.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Workflow 2 — Cross-File Module Export, Incremental Edit, Rename, References & Formatting
    // -------------------------------------------------------------------------

    @Test
    fun workflow2_cross_file_exports_incremental_edit_rename_references_and_formatting() {
        val tempRoot = Files.createTempDirectory("alua-wf2-")
        val repoPath = tempRoot.resolve("mods/repo.lua")
        repoPath.parent.createDirectories()
        val repoSourceV1 = """
            local cjson = require("cjson")

            --- Repository for remote user profiles.
            ---@class ProfileRepo
            ---@field endpoint string
            local ProfileRepo = {}
            ProfileRepo.__index = ProfileRepo

            local M = {}

            ---@param endpoint string
            ---@return ProfileRepo
            function M.new(endpoint)
              local instance = { endpoint = endpoint }
              return setmetatable(instance, ProfileRepo)
            end

            --- Legacy profile loader slated for removal.
            ---@deprecated Use fetchProfileV2 instead
            ---@overload fun(id: integer): table?
            ---@overload fun(id: string, raw: string): table?
            ---@param id integer|string
            ---@param raw? string
            ---@return table?
            function M.legacyFetch(id, raw)
              local ok, decoded = pcall(cjson.decode, raw or "{}")
              if not ok then
                return nil
              end
              return { id = id, payload = decoded }
            end

            --- Fetches and decodes a profile payload safely.
            ---@param id integer
            ---@param raw string
            ---@return table?
            function M.fetchProfileV2(id, raw)
              local ok, decoded = pcall(cjson.decode, raw)
              if not ok then
                return nil
              end
              return { id = id, data = decoded }
            end

            return M
        """.trimIndent()
        repoPath.writeText(repoSourceV1)

        val mainPath = tempRoot.resolve("main.lua")
        val mainSourceV1 = """
            local repo = require("mods.repo")

            local client = repo.new("https://api.example.com")
            local legacy = repo.legacyFetch(1, '{"ok":true}')
            local current = repo.fetchProfileV2(2, '{"ok":true}')

            local count = 1
            local function bump()
              local count = 10
              return count + 1
            end
            local total = count + bump()
            return client, legacy, current, total
        """.trimIndent()
        mainPath.writeText(mainSourceV1)

        val repoUri = repoPath.toUri().toString()
        val mainUri = mainPath.toUri().toString()
        val service = createService(root = tempRoot)
        try {
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(repoUri, "lua", 1, repoSourceV1)))
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(mainUri, "lua", 1, mainSourceV1)))

            // 1. Completion on `repo.` marks deprecated export with CompletionItemTag.Deprecated.
            val repoDotPos = positionAfter(mainSourceV1, "repo.")
            val repoCompletions = service.completion(mainUri, repoDotPos.line, repoDotPos.character).items
            val legacyItem = repoCompletions.firstOrNull { it.label == "legacyFetch" }
            val currentItem = repoCompletions.firstOrNull { it.label == "fetchProfileV2" }
            assertNotNull(legacyItem, "Expected legacyFetch in repo. completions; got ${repoCompletions.map { it.label }}")
            assertNotNull(currentItem, "Expected fetchProfileV2 in repo. completions; got ${repoCompletions.map { it.label }}")
            assertTrue(
                legacyItem.tags.orEmpty().contains(CompletionItemTag.Deprecated),
                "Expected CompletionItemTag.Deprecated on repo.legacyFetch; actual tags=${legacyItem.tags}"
            )
            assertFalse(
                currentItem.tags.orEmpty().contains(CompletionItemTag.Deprecated),
                "Non-deprecated export fetchProfileV2 must not carry Deprecated tag; actual tags=${currentItem.tags}"
            )

            // 2. Hover on `repo.legacyFetch` renders doc prose + `*Deprecated*`.
            val legacyUsePos = positionOf(mainSourceV1, "repo.legacyFetch").let {
                Position(it.line, it.character + "repo.".length)
            }
            val legacyHover = assertNotNull(
                hoverAt(service, mainUri, legacyUsePos),
                "Expected hover on repo.legacyFetch"
            )
            assertTrue(
                legacyHover.contains("*Deprecated*") && legacyHover.contains("fetchProfileV2"),
                "Expected *Deprecated* notice in hover; got:\n$legacyHover"
            )
            assertTrue(
                legacyHover.contains("Legacy profile loader slated for removal."),
                "Expected doc prose in hover; got:\n$legacyHover"
            )

            // 3. Goto-definition jumps cross-file to mods/repo.lua.
            val fetchUsePos = positionOf(mainSourceV1, "repo.fetchProfileV2").let {
                Position(it.line, it.character + "repo.".length)
            }
            val defs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), fetchUsePos))
            val expectedRepoDefLine = positionOf(repoSourceV1, "function M.fetchProfileV2").line
            assertTrue(
                defs.any { it.uri == repoUri && it.range.start.line == expectedRepoDefLine },
                "Expected cross-file definition in $repoUri:${expectedRepoDefLine + 1}; got $defs"
            )

            // 4. References finds BOTH mods/repo.lua AND main.lua.
            val refs = service.references(
                ReferenceParams(TextDocumentIdentifier(mainUri), fetchUsePos, ReferenceContext(true))
            )
            val refUris = refs.map { it.uri }.toSet()
            assertTrue(
                repoUri in refUris && mainUri in refUris,
                "Expected cross-file references in both $repoUri and $mainUri; got $refs"
            )

            // 5. linkedEditingRange + rename cleanly rename outer `count` without corrupting shadowed inner `count`.
            val outerCountPos = positionOf(mainSourceV1, "local count = 1").let {
                Position(it.line, it.character + "local ".length)
            }
            val innerCountDeclLine = positionOf(mainSourceV1, "local count = 10").line
            val innerCountUseLine = positionOf(mainSourceV1, "return count + 1").line

            val linked = assertNotNull(
                service.linkedEditingRanges(LinkedEditingRangeParams(TextDocumentIdentifier(mainUri), outerCountPos)),
                "Expected linkedEditingRanges for outer local count"
            )
            assertEquals(2, linked.ranges.size, "Outer count should have 2 linked ranges (decl + total use); got ${linked.ranges}")
            assertTrue(
                linked.ranges.none { it.start.line == innerCountDeclLine || it.start.line == innerCountUseLine },
                "Shadowed inner count must not appear in outer linked ranges; got ${linked.ranges}"
            )

            val renameEdit = service.rename(
                RenameParams(TextDocumentIdentifier(mainUri), outerCountPos, "outerCount")
            )
            val renamedMain = applyWorkspaceEdit(mainSourceV1, mainUri, renameEdit)
            assertTrue("local outerCount = 1" in renamedMain, "Outer declaration not renamed:\n$renamedMain")
            assertTrue("local total = outerCount + bump()" in renamedMain, "Outer usage not renamed:\n$renamedMain")
            assertTrue("local count = 10" in renamedMain, "Shadowed inner decl was corrupted:\n$renamedMain")
            assertTrue("return count + 1" in renamedMain, "Shadowed inner usage was corrupted:\n$renamedMain")

            // 6. Formatting produces valid reparsable Lua with zero parse diagnostics.
            for ((uri, original) in listOf(mainUri to mainSourceV1, repoUri to repoSourceV1)) {
                val edits = service.formatting(
                    DocumentFormattingParams(TextDocumentIdentifier(uri), FormattingOptions(2, true))
                )
                val formatted = applyTextEdits(original, edits)
                val reparsed = LuaParser().parseWithDiagnostics(formatted)
                assertTrue(
                    reparsed.recoveryDiagnostics.isEmpty(),
                    "Formatted output for $uri must reparse cleanly; diagnostics=${reparsed.recoveryDiagnostics}\n$formatted"
                )
            }

            // 7. Incremental didChange on mods/repo.lua adding M.syncNow() -> main.lua immediately completes repo.syncNow!
            val repoSourceV2 = repoSourceV1.replace(
                "return M",
                """
                --- Synchronizes cached profiles immediately.
                ---@return boolean
                function M.syncNow()
                  return true
                end

                return M
                """.trimIndent()
            )
            service.didChange(fullChange(repoUri, 2, repoSourceV2))
            val updatedRepoLabels = service.completion(mainUri, repoDotPos.line, repoDotPos.character)
                .items.map { it.label }
            assertTrue(
                "syncNow" in updatedRepoLabels,
                "Expected main.lua to immediately complete newly added repo.syncNow after didChange on mods/repo.lua; got $updatedRepoLabels"
            )

            // Use repo.syncNow() in main.lua and verify cross-file hover doc + definition immediately work.
            val mainSourceV2 = mainSourceV1.replace(
                "return client, legacy, current, total",
                "local synced = repo.syncNow()\nreturn client, legacy, current, total, synced"
            )
            service.didChange(fullChange(mainUri, 2, mainSourceV2))
            val syncPos = positionOf(mainSourceV2, "repo.syncNow").let {
                Position(it.line, it.character + "repo.".length)
            }
            val syncHover = assertNotNull(
                hoverAt(service, mainUri, syncPos),
                "Expected hover on newly added repo.syncNow"
            )
            assertTrue(
                syncHover.contains("Synchronizes cached profiles immediately."),
                "Expected doc prose on newly added repo.syncNow hover; got:\n$syncHover"
            )
            val syncDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), syncPos))
            assertTrue(
                syncDefs.any { it.uri == repoUri },
                "Expected cross-file definition for newly added repo.syncNow in $repoUri; got $syncDefs"
            )
        } finally {
            service.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Workflow 3 — Live Dynamic DEX Mounting + Subclass Inheritance + didChangeWatchedFiles
    // -------------------------------------------------------------------------

    @Test
    fun workflow3_live_dynamic_dex_mounting_subclass_inheritance_and_watched_files() {
        val androidJar = requireAndroidJarOrSkip() ?: return
        val sourceDex = findSampleClassesDex()
        assertNotNull(
            sourceDex,
            "Expected sample classes.dex fixture at android/sample/src/main/assets/project/libs/classes.dex"
        )

        val tempRoot = Files.createTempDirectory("alua-wf3-")
        val mainPath = tempRoot.resolve("main.lua")
        val mainUri = mainPath.toUri().toString()
        val initialMain = """
            require "import"
            import "com.LuaRecyclerAdapter"

            local AdapterCls = luajava.bindClass("com.LuaRecyclerAdapter")
            return AdapterCls
        """.trimIndent()
        mainPath.writeText(initialMain)

        val service = createService(
            root = tempRoot,
            metadata = mapOf(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY to androidJar)
        )
        val workspaceService = LuaWorkspaceService(service)
        try {
            // Step 1: Without libs/classes.dex, com.LuaRecyclerAdapter is unresolved.
            val beforeDiags = service.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(mainUri, "lua", 1, initialMain))
            )
            assertTrue(
                beforeDiags.diagnostics.any {
                    codeOf(it) == "checker.luajava.target.unresolved" &&
                        "LuaRecyclerAdapter" in it.message
                },
                "Expected com.LuaRecyclerAdapter to be unresolved before libs/classes.dex is mounted; got ${beforeDiags.diagnostics}"
            )

            // Step 2: Copy classes.dex into workspace libs/, notify didChangeWatchedFiles + didChange importing it.
            val workspaceDexPath = tempRoot.resolve("libs/classes.dex")
            workspaceDexPath.parent.createDirectories()
            Files.copy(sourceDex.toPath(), workspaceDexPath)

            workspaceService.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(
                    listOf(FileEvent(workspaceDexPath.toUri().toString(), FileChangeType.Created))
                )
            )

            // Pure watched-file mount alone must immediately clear the unresolved LuaJava target.
            val afterWatchDiags = service.diagnosticsForUri(mainUri).diagnostics
            assertTrue(
                afterWatchDiags.none { codeOf(it) == "checker.luajava.target.unresolved" },
                "Expected didChangeWatchedFiles(Created) on libs/classes.dex to resolve com.LuaRecyclerAdapter immediately; got $afterWatchDiags"
            )

            val mountedMain = """
                require "import"
                import "com.LuaRecyclerAdapter"
                import "com.AdapterCreator"

                local creator = AdapterCreator({
                  getItemCount = function()
                    return 3
                  end,
                })
                local adapter = LuaRecyclerAdapter(creator)
                adapter:notifyDataSetChanged()
                adapter:notifyItemChanged(0)
                local count = adapter:getItemCount()
                return adapter, count
            """.trimIndent()
            val afterDiags = service.didChange(fullChange(mainUri, 2, mountedMain)).first()

            val errorDiagnostics = afterDiags.diagnostics.filter {
                it.severity == DiagnosticSeverity.Error || codeOf(it) == "checker.luajava.target.unresolved"
            }
            assertTrue(
                errorDiagnostics.isEmpty(),
                "Expected 0 error/unresolved diagnostics after mounting classes.dex; got ${afterDiags.diagnostics}"
            )

            // Verify hover on adapter resolves LuaRecyclerAdapter.
            val adapterHover = assertNotNull(
                hoverAt(service, mainUri, positionOf(mountedMain, "adapter:notifyDataSetChanged")),
                "Expected hover on DEX adapter instance"
            )
            assertTrue(
                adapterHover.contains("LuaRecyclerAdapter"),
                "Expected LuaRecyclerAdapter in hover; got:\n$adapterHover"
            )

            // Verify com.LuaRecyclerAdapter resolves BOTH direct (getItemCount) AND
            // inherited RecyclerView$Adapter methods (notifyDataSetChanged, notifyItemChanged).
            val adapterColonPos = positionAfter(mountedMain, "adapter:")
            val adapterMembers = service.completion(mainUri, adapterColonPos.line, adapterColonPos.character)
                .items.map { it.label }
            for (expectedMethod in listOf("notifyDataSetChanged", "notifyItemChanged", "getItemCount")) {
                assertTrue(
                    expectedMethod in adapterMembers,
                    "Expected '$expectedMethod' in LuaRecyclerAdapter completions after dynamic DEX mount; got $adapterMembers"
                )
            }
        } finally {
            service.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Workflow 4 — Real-Time Mid-Keystroke Recovery Editing Sequence
    // -------------------------------------------------------------------------

    @Test
    fun workflow4_mid_keystroke_character_by_character_recovery_never_throws() {
        val androidJar = requireAndroidJarOrSkip() ?: return
        val tempRoot = Files.createTempDirectory("alua-wf4-")
        val mainPath = tempRoot.resolve("typing.lua")
        val mainUri = mainPath.toUri().toString()

        val header = """
            require "import"
            import "android.widget.*"
            import "android.view.*"

        """.trimIndent()
        mainPath.writeText(header)

        val service = createService(
            root = tempRoot,
            metadata = mapOf(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY to androidJar)
        )
        try {
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(mainUri, "lua", 1, header)))
            var version = 2
            var current = header
            val docId = TextDocumentIdentifier(mainUri)

            fun assertAllEndpointsSurvive(source: String, milestone: String) {
                val lines = source.split('\n')
                val lastLine = (lines.size - 1).coerceAtLeast(0)
                val lastCol = lines.last().length
                val caret = Position(lastLine, lastCol)
                val fullRange = Range(Position(0, 0), caret)

                // 1. didChange
                service.didChange(fullChange(mainUri, version++, source))

                // 2. completion at caret
                val completionList = service.completion(mainUri, caret.line, caret.character)
                assertNotNull(completionList, "completion returned null at $milestone")

                // 3. hover at caret and start of line
                service.hover(HoverParams(docId, caret))
                service.hover(HoverParams(docId, Position(lastLine, 0)))

                // 4. semanticTokens/full
                val tokens = service.semanticTokensFull(SemanticTokensParams(docId))
                val data = tokens.data.orEmpty()
                assertEquals(
                    0,
                    data.size % 5,
                    "Semantic tokens length must be multiple of 5 at $milestone; size=${data.size}"
                )

                // 5. inlayHint
                val hints = service.inlayHints(InlayHintParams(docId, fullRange))
                assertNotNull(hints, "inlayHints returned null at $milestone")

                // 6. foldingRange
                val folds = service.foldingRanges(FoldingRangeRequestParams(docId))
                assertNotNull(folds, "foldingRanges returned null at $milestone")

                // 7. documentSymbol (hierarchical & flat)
                val hierarchical = service.hierarchicalDocumentSymbols(mainUri)
                assertNotNull(hierarchical, "hierarchicalDocumentSymbols returned null at $milestone")
                val flat = service.documentSymbols(mainUri)
                assertNotNull(flat, "documentSymbols returned null at $milestone")
            }

            fun typeCharByChar(fragment: String, label: String) {
                for (index in fragment.indices) {
                    current += fragment[index]
                    assertAllEndpointsSurvive(current, "$label[+$index:'${fragment[index]}']")
                }
            }

            // Segment 1: `local v = TextView(activity)\nv.`
            typeCharByChar("local v = TextView(activity)\nv.", "dot-access")
            val dotPos = endPositionOf(current)
            val dotLabels = service.completion(mainUri, dotPos.line, dotPos.character).items.map { it.label }
            assertTrue(
                "setText" in dotLabels || "text" in dotLabels,
                "Expected TextView member completion after 'v.'; got $dotLabels"
            )

            // Segment 2: backspace `.` -> type `:` (`v:`), then complete method call
            current = current.dropLast(1)
            assertAllEndpointsSurvive(current, "backspace-dot")
            typeCharByChar(":", "colon-access")
            val colonPos = endPositionOf(current)
            val colonLabels = service.completion(mainUri, colonPos.line, colonPos.character).items.map { it.label }
            assertTrue(
                "setText" in colonLabels,
                "Expected TextView method 'setText' after 'v:'; got $colonLabels"
            )
            typeCharByChar("setText(\"hi\")\n", "finish-call")

            // Segment 3: `if luajava.instanceof(v, TextView) then\n  v.`
            typeCharByChar("if luajava.instanceof(v, TextView) then\n  v.", "instanceof-narrow")
            val narrowedPos = endPositionOf(current)
            val narrowedLabels = service.completion(mainUri, narrowedPos.line, narrowedPos.character).items.map { it.label }
            assertTrue(
                "getText" in narrowedLabels || "setText" in narrowedLabels,
                "Expected TextView completion inside luajava.instanceof guard; got $narrowedLabels"
            )
            typeCharByChar("getText()\nend\n", "finish-if")

            // Segment 4: `switch (x) do\n  case 1` (incomplete ALua+ switch/case!)
            typeCharByChar("local x = 1\nswitch (x) do\n  case 1", "switch-incomplete")
            typeCharByChar("\n    print(v)\n  default\n    print(x)\nend\n", "switch-complete")

            val finalDiags = service.diagnosticsForUri(mainUri).diagnostics
            assertTrue(
                finalDiags.none { codeOf(it) == "lua-parse" },
                "Final completed ALua+ snippet must have zero parse errors; got $finalDiags"
            )
        } finally {
            service.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun createService(
        root: Path,
        metadata: Map<String, String> = emptyMap()
    ): LuaLanguageService {
        return LuaLanguageService(initialWorkspaceMetadata = metadata).apply {
            initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), root.fileName.toString()))
                    capabilities = ClientCapabilities().apply {
                        textDocument = TextDocumentClientCapabilities().apply {
                            documentSymbol = DocumentSymbolCapabilities().apply {
                                hierarchicalDocumentSymbolSupport = true
                            }
                        }
                    }
                }
            )
            check(awaitWorkspaceReady(60_000)) { "Workspace background build did not finish" }
        }
    }

    private fun requireAndroidJarOrSkip(): String? {
        val discovered = JvmWorkspaceConfiguration.discoverReflectiveAndroidJarPath()
        if (discovered != null && File(discovered).isFile) {
            return discovered
        }
        val fallback = File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH)
        return fallback.takeIf(File::isFile)?.absolutePath
    }

    private fun findSampleClassesDex(): File? {
        val candidates = listOf(
            File("android/sample/src/main/assets/project/libs/classes.dex"),
            File("../android/sample/src/main/assets/project/libs/classes.dex"),
            File("tools/monaco-lsp-demo/workspace/libs/classes.dex"),
            File("../tools/monaco-lsp-demo/workspace/libs/classes.dex")
        )
        return candidates.firstOrNull { it.isFile }?.absoluteFile
    }

    private fun hoverAt(service: LuaLanguageService, uri: String, position: Position): String? {
        val hover = service.hover(HoverParams(TextDocumentIdentifier(uri), position)) ?: return null
        return hoverMarkup(hover)
    }

    private fun extractCodeActions(
        raw: List<Either<org.eclipse.lsp4j.Command, CodeAction>>
    ): List<CodeAction> = raw.mapNotNull { if (it.isRight) it.right else null }

    private fun positionOf(source: String, needle: String, occurrence: Int = 1): Position {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            require(idx >= 0) { "Needle '$needle' (occ=$occurrence) not found in:\n$source" }
            from = idx + needle.length
        }
        return offsetToPosition(source, idx)
    }

    private fun positionAfter(source: String, needle: String, occurrence: Int = 1): Position {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            require(idx >= 0) { "Needle '$needle' (occ=$occurrence) not found in:\n$source" }
            from = idx + needle.length
        }
        return offsetToPosition(source, idx + needle.length)
    }

    private fun rangeOf(source: String, needle: String, occurrence: Int = 1): Range {
        val start = positionOf(source, needle, occurrence)
        val end = positionAfter(source, needle, occurrence)
        return Range(start, end)
    }

    private fun endPositionOf(source: String): Position {
        val lines = source.split('\n')
        return Position((lines.size - 1).coerceAtLeast(0), lines.last().length)
    }

    private fun offsetToPosition(source: String, offset: Int): Position {
        var line = 0
        var lineStart = 0
        for (i in 0 until offset) {
            if (source[i] == '\n') {
                line++
                lineStart = i + 1
            }
        }
        return Position(line, offset - lineStart)
    }

    private fun applyWorkspaceEdit(source: String, uri: String, edit: WorkspaceEdit?): String {
        assertNotNull(edit, "Expected non-null WorkspaceEdit")
        val edits = edit.changes?.get(uri).orEmpty()
        assertTrue(edits.isNotEmpty(), "Expected TextEdits for $uri in $edit")
        return applyTextEdits(source, edits)
    }

    private fun applyTextEdits(source: String, edits: List<TextEdit>): String {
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
