package lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.lsp.LuaLanguageServer
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.lsp.LuaTextDocumentService
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionItemTag
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentHighlightKind
import org.eclipse.lsp4j.DocumentHighlightParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolCapabilities
import org.eclipse.lsp4j.FoldingRange
import org.eclipse.lsp4j.FoldingRangeKind
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.LinkedEditingRangeParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SelectionRangeParams
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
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
 * End-to-end hardening suite covering real-world Lua 5.3/5.4, EmmyLua, ALua+,
 * LuaJava, and Android `.aly` layout IDE/LSP capabilities.
 */
class LspRealWorldCapabilitiesHardeningTddTest {

    // -------------------------------------------------------------------------
    // 1. Layout ID Goto-Definition (.aly <-> .lua) & Hover
    // -------------------------------------------------------------------------

    @Test
    fun layout_id_goto_definition_and_hover_across_aly_and_inline_layouts() {
        withCorpusService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readCorpusResource("main.lua")
            val mainAlyUri = uriOf("layout/main_home.aly")
            val mainAlySrc = readCorpusResource("layout/main_home.aly")

            val adapterUri = uriOf("mods/adapter_and_dialog.lua")
            val adapterSrc = readCorpusResource("mods/adapter_and_dialog.lua")
            val itemAlyUri = uriOf("layout/item_card.aly")
            val itemAlySrc = readCorpusResource("layout/item_card.aly")

            // 1) Global layout ID `titleTv` in main.lua -> `id = "titleTv"` in layout/main_home.aly
            val titlePos = lspPositionOf(mainSrc, "titleTv.text =")
            val titleDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), titlePos))
            val expectedTitleLine = lspLineOf(mainAlySrc, """id = "titleTv"""")
            assertTrue(
                titleDefs.any { it.uri == mainAlyUri && it.range.start.line == expectedTitleLine },
                "Expected titleTv definition at $mainAlyUri:${expectedTitleLine + 1}; got $titleDefs"
            )

            // 2) Global layout ID `submitBtn` -> `id = "submitBtn"` in layout/main_home.aly
            val submitPos = lspPositionOf(mainSrc, "submitBtn.onClick")
            val submitDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), submitPos))
            val expectedSubmitLine = lspLineOf(mainAlySrc, """id = "submitBtn"""")
            assertTrue(
                submitDefs.any { it.uri == mainAlyUri && it.range.start.line == expectedSubmitLine },
                "Expected submitBtn definition at $mainAlyUri:${expectedSubmitLine + 1}; got $submitDefs"
            )

            // 3) Hover on `titleTv` shows BOTH symbol name `titleTv` and Android view class `TextView`
            val titleHover = assertNotNull(
                hoverText(service, mainUri, titlePos.line, titlePos.character),
                "Expected hover on layout ID titleTv"
            )
            assertTrue(titleHover.contains("titleTv"), "Hover must name titleTv; got: $titleHover")
            assertTrue(titleHover.contains("TextView"), "Hover must show TextView class; got: $titleHover")

            // 4) Layout path string `loadlayout("layout/main_home")` -> layout/main_home.aly
            val layoutStrPos = lspPositionOf(mainSrc, "layout/main_home")
            val layoutStrDefs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), layoutStrPos))
            assertTrue(
                layoutStrDefs.any { it.uri == mainAlyUri },
                "Expected loadlayout(\"layout/main_home\") string definition in $mainAlyUri; got $layoutStrDefs"
            )

            // 5) Named sink table ID `holder.itemTitle` -> `id = "itemTitle"` in layout/item_card.aly
            val holderItemPos = lspPositionOf(adapterSrc, "holder.itemTitle").let {
                Position(it.line, it.character + "holder.".length)
            }
            val holderDefs = service.definition(DefinitionParams(TextDocumentIdentifier(adapterUri), holderItemPos))
            val expectedItemTitleLine = lspLineOf(itemAlySrc, """id = "itemTitle"""")
            assertTrue(
                holderDefs.any { it.uri == itemAlyUri && it.range.start.line == expectedItemTitleLine },
                "Expected holder.itemTitle definition at $itemAlyUri:${expectedItemTitleLine + 1}; got $holderDefs"
            )

            // 6) Inline layout ID `rootTable.inlineCaption` -> inline table `id = "inlineCaption"` in same file
            val inlineCapPos = lspPositionOf(adapterSrc, "rootTable.inlineCaption").let {
                Position(it.line, it.character + "rootTable.".length)
            }
            val inlineDefs = service.definition(DefinitionParams(TextDocumentIdentifier(adapterUri), inlineCapPos))
            val expectedInlineLine = lspLineOf(adapterSrc, """id = "inlineCaption"""")
            assertTrue(
                inlineDefs.any { it.uri == adapterUri && it.range.start.line == expectedInlineLine },
                "Expected rootTable.inlineCaption definition at $adapterUri:${expectedInlineLine + 1}; got $inlineDefs"
            )
        }
    }

    @Test
    fun shadowed_local_with_same_name_as_layout_id_jumps_to_local_not_aly() {
        val service = workspaceService()
        val alyUri = "file:///workspace/layout/demo.aly"
        val mainUri = "file:///workspace/main.lua"
        service.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    alyUri,
                    "lua",
                    1,
                    """
                    {
                      LinearLayout,
                      {
                        TextView,
                        id = "titleTv",
                      },
                    }
                    """.trimIndent()
                )
            )
        )
        val mainSrc = """
            require "import"
            import "android.widget.*"
            activity.setContentView(loadlayout("layout/demo"))
            local function f()
              local titleTv = 42
              return titleTv
            end
            return f
        """.trimIndent()
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(mainUri, "lua", 1, mainSrc)))

        val usePos = lspPositionOf(mainSrc, "return titleTv").let { Position(it.line, it.character + 7) }
        val defs = service.definition(DefinitionParams(TextDocumentIdentifier(mainUri), usePos))
        assertTrue(
            defs.all { it.uri == mainUri },
            "Shadowed local titleTv must stay in $mainUri, not jump to $alyUri; got $defs"
        )
    }

    // -------------------------------------------------------------------------
    // 2. Hover Quality & Precision (EmmyLua, LuaJava, JavaBean, DEX, Non-symbols)
    // -------------------------------------------------------------------------

    @Test
    fun hover_quality_on_emmy_class_field_alias_enum_overload_and_deprecated() {
        val service = service()
        val uri = "file:///workspace/emmy-hover-quality.lua"
        val source = """
            --- Represents a build target mode.
            ---@enum BuildMode
            local BuildMode = {
              DEBUG = 1,
              RELEASE = 2,
            }

            ---@alias TaskId integer | string

            --- Holds task configuration.
            ---@class TaskConfig
            ---@field name string Display title of the task
            ---@field retries integer

            --- Legacy helper slated for removal.
            ---@deprecated Use runTaskV2 instead
            ---@overload fun(id: integer): boolean
            ---@overload fun(id: string, force: boolean): boolean
            ---@param id TaskId
            ---@param force? boolean
            ---@return boolean
            local function runTask(id, force)
              return true
            end

            ---@type TaskConfig
            local cfg = { name = "sync", retries = 3 }
            local ok = runTask(cfg.name, true)
            local mode = BuildMode.DEBUG
            return ok, mode
        """.trimIndent()
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, source)))

        // @class hover
        val cfgHover = assertNotNull(hoverText(service, uri, lspPositionOf(source, "cfg.name")))
        assertTrue(cfgHover.contains("cfg") && cfgHover.contains("TaskConfig"), cfgHover)

        // @field hover
        val fieldPos = lspPositionOf(source, "cfg.name").let { Position(it.line, it.character + 4) }
        val fieldHover = assertNotNull(hoverText(service, uri, fieldPos))
        assertTrue(fieldHover.contains("name") && fieldHover.contains("string"), fieldHover)

        // @enum usage hover
        val modeHover = assertNotNull(hoverText(service, uri, lspPositionOf(source, "BuildMode.DEBUG")))
        assertTrue(modeHover.contains("BuildMode"), modeHover)

        // @deprecated + @overload + free-text doc comment hover
        val runPos = lspPositionOf(source, "runTask(cfg.name")
        val runHover = assertNotNull(hoverText(service, uri, runPos))
        assertTrue(runHover.contains("runTask"), runHover)
        assertTrue(runHover.contains("boolean"), runHover)
        assertTrue(
            runHover.contains("Deprecated", ignoreCase = true) && runHover.contains("runTaskV2"),
            "Expected @deprecated notice in hover; got:\n$runHover"
        )
        assertTrue(
            runHover.contains("Legacy helper slated for removal."),
            "Expected free-text doc description in hover; got:\n$runHover"
        )

        // Non-symbol positions MUST return null
        assertNull(hoverText(service, uri, lspLineOf(source, "local function runTask"), 0), "local keyword")
        assertNull(hoverText(service, uri, lspLineOf(source, "local function runTask"), 6), "function keyword")
        assertNull(hoverText(service, uri, lspLineOf(source, "return true"), 2), "return keyword")
        assertNull(hoverText(service, uri, lspLineOf(source, "local cfg =") - 2, 0), "blank line")
    }

    @Test
    fun hover_on_javabean_write_only_onclick_luajava_and_dex_inherited_methods() {
        withCorpusService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readCorpusResource("main.lua")
            val interopUri = uriOf("mods/luajava_interop.lua")
            val interopSrc = readCorpusResource("mods/luajava_interop.lua")
            val dexUri = uriOf("mods/dex_plugin_usage.lua")
            val dexSrc = readCorpusResource("mods/dex_plugin_usage.lua")
            val syntaxUri = uriOf("mods/alua_syntax_showcase.lua")
            val syntaxSrc = readCorpusResource("mods/alua_syntax_showcase.lua")

            val hasAndroid = findAndroidDexFile() != null || File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH).isFile
            val hasDex = findSampleClassesDexFile() != null

            // luajava.new(ArrayList) local `list`
            val listHover = assertNotNull(hoverText(service, interopUri, lspPositionOf(interopSrc, "list.add")))
            assertTrue(listHover.contains("ArrayList"), "Expected ArrayList hover; got: $listHover")

            // luajava.override(Handler, {...}) local `mainHandler`
            if (hasAndroid) {
                val handlerHover = assertNotNull(
                    hoverText(service, interopUri, lspPositionOf(interopSrc, "mainHandler"))
                )
                assertTrue(handlerHover.contains("Handler"), "Expected Handler hover; got: $handlerHover")

                // Write-only JavaBean property `titleTv.textColor`
                val textColorPos = lspPositionOf(mainSrc, "titleTv.textColor").let {
                    Position(it.line, it.character + "titleTv.".length)
                }
                val textColorHover = assertNotNull(
                    hoverText(service, mainUri, textColorPos),
                    "Expected hover on write-only JavaBean property titleTv.textColor"
                )
                assertTrue(
                    textColorHover.contains("textColor"),
                    "Expected textColor in hover; got: $textColorHover"
                )

                // Event sugar `submitBtn.onClick`
                val onClickPos = lspPositionOf(mainSrc, "submitBtn.onClick").let {
                    Position(it.line, it.character + "submitBtn.".length)
                }
                val onClickHover = assertNotNull(
                    hoverText(service, mainUri, onClickPos),
                    "Expected hover on event sugar submitBtn.onClick"
                )
                assertTrue(
                    onClickHover.contains("onClick"),
                    "Expected onClick in hover; got: $onClickHover"
                )
            }

            // DEX inherited method `state.adapter:notifyDataSetChanged`
            if (hasDex) {
                val notifyPos = lspPositionOf(dexSrc, "state.adapter:notifyDataSetChanged").let {
                    Position(it.line, it.character + "state.adapter:".length)
                }
                val notifyHover = assertNotNull(
                    hoverText(service, dexUri, notifyPos),
                    "Expected hover on DEX inherited method notifyDataSetChanged"
                )
                assertTrue(
                    notifyHover.contains("notifyDataSetChanged"),
                    "Expected notifyDataSetChanged in hover; got: $notifyHover"
                )
            }

            // Zero false hovers on ALua+ keywords, punctuation, comments, whitespace
            assertNull(hoverText(service, syntaxUri, lspPositionOf(syntaxSrc, "switch level")), "switch keyword")
            assertNull(hoverText(service, syntaxUri, lspPositionOf(syntaxSrc, "case 1")), "case keyword")
            assertNull(
                hoverText(service, syntaxUri, lspPositionOf(syntaxSrc, "    default\n").let { Position(it.line, it.character + 4) }),
                "default keyword"
            )
            assertNull(hoverText(service, syntaxUri, lspPositionOf(syntaxSrc, "when v >")), "when keyword")
            assertNull(hoverText(service, syntaxUri, lspPositionOf(syntaxSrc, "continue")), "continue keyword")
            assertNull(hoverText(service, syntaxUri, lspPositionOf(syntaxSrc, "lambda x:")), "lambda keyword")
        }
    }

    // -------------------------------------------------------------------------
    // 3. Completion Quality (deprecated tags, kinds, details, zero duplicates)
    // -------------------------------------------------------------------------

    @Test
    fun completion_items_carry_deprecated_tag_and_zero_duplicates() {
        val service = service()
        val libUri = "file:///workspace/legacy_lib.lua"
        val mainUri = "file:///workspace/consumer.lua"

        service.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(
                    libUri,
                    "lua",
                    1,
                    """
                    local M = {}

                    ---@deprecated Use M.fetchV2 instead
                    ---@return string
                    function M.oldFetch()
                      return "old"
                    end

                    ---@return string
                    function M.fetchV2()
                      return "new"
                    end

                    return M
                    """.trimIndent()
                )
            )
        )
        val mainSrc = """
            local lib = require("legacy_lib")

            ---@class DepBox
            ---@field activeField string
            local DepBox = {}

            ---@deprecated Use activeField
            function DepBox:legacyMethod()
              return self.activeField
            end

            ---@deprecated Use modernLocal
            local oldLocal = 1
            local modernLocal = 2

            local a = old
            local b = lib.oldFetch()
            local c = DepBox:legacyMethod()
            return a, b, c
        """.trimIndent()
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(mainUri, "lua", 1, mainSrc)))

        // Lexical completion: `oldLocal` must have CompletionItemTag.Deprecated; `modernLocal` must NOT
        val lexicalPos = lspPositionAfter(mainSrc, "local a = old")
        val lexicalItems = service.completion(mainUri, lexicalPos.line, lexicalPos.character).items
        assertNoDuplicateCompletions(lexicalItems, "lexical completion")
        val oldLocalItem = assertNotNull(
            lexicalItems.firstOrNull { it.label == "oldLocal" },
            "Missing oldLocal in ${lexicalItems.map { it.label }}"
        )
        val modernLocalItem = assertNotNull(
            lexicalItems.firstOrNull { it.label == "modernLocal" },
            "Missing modernLocal in ${lexicalItems.map { it.label }}"
        )
        assertTrue(
            oldLocalItem.tags?.contains(CompletionItemTag.Deprecated) == true,
            "oldLocal must have CompletionItemTag.Deprecated; got tags=${oldLocalItem.tags}"
        )
        assertTrue(
            modernLocalItem.tags.isNullOrEmpty(),
            "modernLocal must not be marked deprecated; got tags=${modernLocalItem.tags}"
        )

        // Member completion on `lib.`: `oldFetch` must carry Deprecated tag, `fetchV2` must NOT
        val memberPos = lspPositionAfter(mainSrc, "local b = lib.")
        val memberItems = service.completion(mainUri, memberPos.line, memberPos.character).items
        assertNoDuplicateCompletions(memberItems, "lib. member completion")
        val oldFetchItem = assertNotNull(
            memberItems.firstOrNull { it.label == "oldFetch" },
            "Missing oldFetch in ${memberItems.map { it.label }}"
        )
        val fetchV2Item = assertNotNull(
            memberItems.firstOrNull { it.label == "fetchV2" },
            "Missing fetchV2 in ${memberItems.map { it.label }}"
        )
        assertEquals(CompletionItemKind.Function, oldFetchItem.kind)
        assertTrue(
            oldFetchItem.tags?.contains(CompletionItemTag.Deprecated) == true,
            "lib.oldFetch must have CompletionItemTag.Deprecated; got tags=${oldFetchItem.tags}"
        )
        assertTrue(
            fetchV2Item.tags.isNullOrEmpty(),
            "lib.fetchV2 must not be marked deprecated; got tags=${fetchV2Item.tags}"
        )

        // Same-file class method completion on `DepBox:`: `legacyMethod` must carry Deprecated tag
        val classPos = lspPositionAfter(mainSrc, "local c = DepBox:")
        val classItems = service.completion(mainUri, classPos.line, classPos.character).items
        assertNoDuplicateCompletions(classItems, "DepBox: member completion")
        val legacyMethodItem = assertNotNull(
            classItems.firstOrNull { it.label == "legacyMethod" },
            "Missing legacyMethod in ${classItems.map { it.label }}"
        )
        assertTrue(
            legacyMethodItem.tags?.contains(CompletionItemTag.Deprecated) == true,
            "DepBox:legacyMethod must have CompletionItemTag.Deprecated; got tags=${legacyMethodItem.tags}"
        )
    }

    @Test
    fun completion_quality_across_alua_cjson_luajava_activity_and_aly_has_no_duplicates() {
        withCorpusService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readCorpusResource("main.lua")
            val interopUri = uriOf("mods/luajava_interop.lua")
            val interopSrc = readCorpusResource("mods/luajava_interop.lua")
            val asyncUri = uriOf("mods/async_and_http.lua")
            val asyncSrc = readCorpusResource("mods/async_and_http.lua")
            val alyUri = uriOf("layout/main_home.aly")
            val alySrc = readCorpusResource("layout/main_home.aly")

            val checks = listOf(
                Triple(mainUri, lspPositionAfter(mainSrc, "activity."), "activity.") to listOf("getLuaDir", "setContentView"),
                Triple(interopUri, lspPositionAfter(interopSrc, "luajava."), "luajava.") to listOf("bindClass", "new", "override"),
                Triple(asyncUri, lspPositionAfter(asyncSrc, "cjson."), "cjson.") to listOf("decode", "encode"),
                Triple(alyUri, lspPositionOf(alySrc, "textSize"), "aly keys") to listOf("id", "layout_width"),
            )
            for ((probe, expected) in checks) {
                val (uri, pos, name) = probe
                val items = service.completion(uri, pos.line, pos.character).items
                assertNoDuplicateCompletions(items, name)
                val labels = items.map { it.label }.toSet()
                for (exp in expected) {
                    assertTrue(exp in labels, "$name completion missing '$exp'; got sample=${items.take(20).map { it.label }}")
                }
                items.forEach { item ->
                    assertTrue(!item.label.isNullOrBlank(), "$name has blank label")
                    assertNotNull(item.kind, "$name item '${item.label}' missing kind")
                    assertTrue(!item.insertText.isNullOrBlank(), "$name item '${item.label}' missing insertText")
                    assertTrue(!item.sortText.isNullOrBlank(), "$name item '${item.label}' missing sortText")
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. Folding Ranges & Selection Ranges on ALua+
    // -------------------------------------------------------------------------

    @Test
    fun folding_and_selection_ranges_cover_alua_switch_functions_tables_and_comments() {
        withCorpusService { service, uriOf ->
            val syntaxUri = uriOf("mods/alua_syntax_showcase.lua")
            val syntaxSrc = readCorpusResource("mods/alua_syntax_showcase.lua")
            val alyUri = uriOf("layout/main_home.aly")
            val alySrc = readCorpusResource("layout/main_home.aly")

            // 1) ALua+ syntax showcase: switch...end, function...end, for...end, if...end, doc comment block
            val syntaxFolds = service.foldingRanges(FoldingRangeRequestParams(TextDocumentIdentifier(syntaxUri)))
            assertWellFormedFolds(syntaxFolds, syntaxSrc.lines().size, "alua_syntax_showcase.lua")

            val switchLine = lspLineOf(syntaxSrc, "switch level do")
            assertTrue(
                syntaxFolds.any { it.startLine == switchLine && it.endLine > switchLine },
                "Expected folding range starting at switch line $switchLine; got ${describeFolds(syntaxFolds)}"
            )

            val fnLine = lspLineOf(syntaxSrc, "function M.priorityLabel")
            assertTrue(
                syntaxFolds.any { it.startLine == fnLine && it.endLine > fnLine },
                "Expected folding range starting at function line $fnLine; got ${describeFolds(syntaxFolds)}"
            )

            // Consecutive EmmyLua doc comment block at top of file (lines 0..4)
            assertTrue(
                syntaxFolds.any { it.kind == FoldingRangeKind.Comment && it.startLine == 0 && it.endLine >= 3 },
                "Expected comment folding range for top doc block; got ${describeFolds(syntaxFolds)}"
            )

            // 2) Multi-line .aly layout tables
            val alyFolds = service.foldingRanges(FoldingRangeRequestParams(TextDocumentIdentifier(alyUri)))
            assertWellFormedFolds(alyFolds, alySrc.lines().size, "layout/main_home.aly")
            assertTrue(alyFolds.size >= 5, "Expected multiple nested table folds in main_home.aly; got ${alyFolds.size}")

            // 3) Multi-line block comment `--[[ ... ]]` + ALua+ `defer` + multi-line `[...]` array
            val extraUri = "file:///workspace/extra-folds.lua"
            val extraSrc = """
                --[[
                  Multi-line block comment
                  explaining ALua+ defer
                ]]
                local arr = [
                  1,
                  2,
                  3,
                ]
                local function run()
                  defer do
                    local x = 1
                  end
                  return arr
                end
            """.trimIndent()
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(extraUri, "lua", 1, extraSrc)))
            val extraFolds = service.foldingRanges(FoldingRangeRequestParams(TextDocumentIdentifier(extraUri)))
            assertWellFormedFolds(extraFolds, extraSrc.lines().size, "extra-folds.lua")
            assertTrue(
                extraFolds.any { it.kind == FoldingRangeKind.Comment && it.startLine == 0 && it.endLine == 3 },
                "Expected --[[...]] block comment fold (0..3); got ${describeFolds(extraFolds)}"
            )
            assertTrue(
                extraFolds.any { it.startLine == 4 && it.endLine == 8 },
                "Expected multi-line ALua+ array literal fold (4..8); got ${describeFolds(extraFolds)}"
            )
            assertTrue(
                extraFolds.any { it.startLine == 10 && it.endLine == 12 },
                "Expected defer/do block fold (10..12); got ${describeFolds(extraFolds)}"
            )

            // 4) Selection ranges on ALua+ switch, when, lambda, and .aly
            val switchSelPos = lspPositionOf(syntaxSrc, """label = "medium"""")
            val whenSelPos = lspPositionOf(syntaxSrc, "MAX_PRIORITY", occurrence = 2)
            val selRanges = service.selectionRanges(
                SelectionRangeParams(TextDocumentIdentifier(syntaxUri), listOf(switchSelPos, whenSelPos))
            )
            assertEquals(2, selRanges.size)
            selRanges.forEach { sel ->
                var cur: org.eclipse.lsp4j.SelectionRange? = sel
                var depth = 0
                while (cur != null) {
                    assertValidLspRange(cur.range, "selectionRange depth=$depth")
                    val parent = cur.parent
                    if (parent != null) {
                        assertRangeContains(parent.range, cur.range, "selectionRange parent must contain child")
                    }
                    cur = parent
                    depth++
                    assertTrue(depth < 128, "selectionRange chain too deep / cyclic")
                }
                assertTrue(depth >= 2, "Expected nested selection range chain; depth=$depth")
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5. Rename & PrepareRename Hardening
    // -------------------------------------------------------------------------

    @Test
    fun prepare_rename_rejects_keywords_builtins_java_members_strings_and_shadowed_builtins() {
        withCorpusService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readCorpusResource("main.lua")
            val syntaxUri = uriOf("mods/alua_syntax_showcase.lua")
            val syntaxSrc = readCorpusResource("mods/alua_syntax_showcase.lua")
            val interopUri = uriOf("mods/luajava_interop.lua")
            val interopSrc = readCorpusResource("mods/luajava_interop.lua")

            // Keywords
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(syntaxUri), lspPositionOf(syntaxSrc, "switch level"))), "keyword switch")
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(syntaxUri), lspPositionOf(syntaxSrc, "when v >"))), "keyword when")
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(mainUri), lspPositionOf(mainSrc, "local function"))), "keyword local")

            // Builtins
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(mainUri), lspPositionOf(mainSrc, "activity.setTheme"))), "builtin activity")
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(mainUri), lspPositionOf(mainSrc, "loadlayout("))), "builtin loadlayout")
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(interopUri), lspPositionOf(interopSrc, "luajava.bindClass"))), "builtin luajava")

            // Java & builtin members (must NOT be accepted for rename!)
            assertNull(
                service.prepareRename(
                    PrepareRenameParams(
                        TextDocumentIdentifier(mainUri),
                        lspPositionOf(mainSrc, "titleTv.textColor").let { Position(it.line, it.character + 8) }
                    )
                ),
                "JavaBean member titleTv.textColor"
            )
            assertNull(
                service.prepareRename(
                    PrepareRenameParams(
                        TextDocumentIdentifier(interopUri),
                        lspPositionOf(interopSrc, "luajava.bindClass").let { Position(it.line, it.character + 8) }
                    )
                ),
                "luajava.bindClass member"
            )
            assertNull(
                service.prepareRename(
                    PrepareRenameParams(
                        TextDocumentIdentifier(mainUri),
                        lspPositionOf(mainSrc, "activity.setTheme").let { Position(it.line, it.character + 9) }
                    )
                ),
                "activity.setTheme member"
            )
            assertNull(
                service.prepareRename(
                    PrepareRenameParams(
                        TextDocumentIdentifier(mainUri),
                        lspPositionOf(mainSrc, "string.format").let { Position(it.line, it.character + 7) }
                    )
                ),
                "string.format stdlib member"
            )

            // String literals & layout-injected globals
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(mainUri), lspPositionOf(mainSrc, "TaskPulse"))), "string literal")
            assertNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(mainUri), lspPositionOf(mainSrc, "titleTv.text"))), "layout global titleTv")
        }

        // Shadowed builtin guard: outer unshadowed `print` must be rejected even when inner `local print` exists!
        val service = service()
        val uri = "file:///workspace/shadow-builtin-rename.lua"
        val src = """
            print("outer builtin")
            local function inner()
              local print = function(x) return x end
              return print("inner local")
            end
            return inner
        """.trimIndent()
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, src)))

        assertNull(
            service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri), Position(0, 1))),
            "Outer unshadowed builtin `print` must be rejected even when inner `local print` exists"
        )
        assertNotNull(
            service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri), lspPositionOf(src, "local print").let { Position(it.line, it.character + 6) })),
            "Inner shadowed `local print` declaration must be renamable"
        )
    }

    @Test
    fun rename_respects_shadowed_scopes_for_locals_params_and_local_functions() {
        val service = service()
        val uri = "file:///workspace/rename-shadow-scopes.lua"
        val src = """
            local count = 1
            local function step(count)
              local doubled = count * 2
              return doubled
            end
            local total = step(count) + count
            return total
        """.trimIndent()
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, src)))

        // Rename outer `count` -> must touch lines 0 and 5 (3 edits), NEVER lines 1 or 2!
        val outerPos = Position(0, 6)
        val outerPrep = assertNotNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri), outerPos)))
        assertEquals("count", outerPrep.placeholder)
        val outerEdit = service.rename(RenameParams(TextDocumentIdentifier(uri), outerPos, "outerCount"))
        val outerChanges = outerEdit.changes[uri].orEmpty()
        assertEquals(3, outerChanges.size, "Expected 3 outer count occurrences; got $outerChanges")
        assertTrue(outerChanges.all { it.range.start.line == 0 || it.range.start.line == 5 }, "Outer rename touched shadowed param: $outerChanges")

        // Rename inner parameter `count` -> must touch ONLY lines 1 and 2 (2 edits), NEVER lines 0 or 5!
        val innerPos = lspPositionOf(src, "step(count)").let { Position(it.line, it.character + 5) }
        val innerPrep = assertNotNull(service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri), innerPos)))
        assertEquals("count", innerPrep.placeholder)
        val innerEdit = service.rename(RenameParams(TextDocumentIdentifier(uri), innerPos, "paramCount"))
        val innerChanges = innerEdit.changes[uri].orEmpty()
        assertEquals(2, innerChanges.size, "Expected 2 inner param occurrences; got $innerChanges")
        assertTrue(innerChanges.all { it.range.start.line == 1 || it.range.start.line == 2 }, "Inner rename touched outer local: $innerChanges")
    }

    // -------------------------------------------------------------------------
    // 6. Document Symbols, Workspace Symbols, Call Hierarchy, Highlights, Linked Editing
    // -------------------------------------------------------------------------

    @Test
    fun symbols_call_hierarchy_highlights_and_linked_editing_on_alua_corpus() {
        withCorpusService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readCorpusResource("main.lua")
            val syntaxUri = uriOf("mods/alua_syntax_showcase.lua")
            val modelsUri = uriOf("mods/models.lua")
            val alyUri = uriOf("layout/main_home.aly")

            // 1) Document Symbols: zero duplicates & valid LSP ranges across all key ALua+ files
            for (uri in listOf(mainUri, syntaxUri, modelsUri, alyUri)) {
                val hier = service.hierarchicalDocumentSymbols(uri)
                val seen = linkedSetOf<String>()
                fun auditTree(nodes: List<DocumentSymbol>) {
                    for (node in nodes) {
                        assertTrue(node.name.isNotBlank(), "Blank symbol name in $uri")
                        assertValidLspRange(node.range, "DocumentSymbol.range ${node.name} in $uri")
                        assertValidLspRange(node.selectionRange, "DocumentSymbol.selectionRange ${node.name} in $uri")
                        assertRangeContains(node.range, node.selectionRange, "selectionRange inside range for ${node.name} in $uri")
                        val key = "${node.name}:${node.selectionRange.start.line}:${node.selectionRange.start.character}"
                        assertTrue(seen.add(key), "Duplicate DocumentSymbol $key in $uri")
                        auditTree(node.children.orEmpty())
                    }
                }
                auditTree(hier)
            }

            // 2) Workspace Symbols: zero duplicates & valid LSP ranges
            val wsAll = service.workspaceSymbols("")
            val wsKeys = wsAll.map { "${it.location.uri}:${it.name}:${it.location.range.start.line}:${it.location.range.start.character}" }
            assertEquals(wsKeys.toSet().size, wsKeys.size, "Duplicate workspace symbols detected")
            wsAll.forEach { sym -> assertValidLspRange(sym.location.range, "WorkspaceSymbol ${sym.name}") }

            // 3) Call Hierarchy on main.lua: `applySearch` calls `renderTasks`
            val renderPos = lspPositionOf(mainSrc, "local function renderTasks").let {
                Position(it.line, it.character + "local function ".length)
            }
            val preparedRender = service.prepareCallHierarchy(
                CallHierarchyPrepareParams(TextDocumentIdentifier(mainUri), renderPos)
            )
            assertEquals(1, preparedRender.size, "Expected CallHierarchyItem for renderTasks")
            val incoming = service.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(preparedRender.first()))
            assertTrue(
                incoming.any { it.from.name == "applySearch" },
                "Expected applySearch in renderTasks incomingCalls; got ${incoming.map { it.from.name }}"
            )

            val applyPos = lspPositionOf(mainSrc, "local function applySearch").let {
                Position(it.line, it.character + "local function ".length)
            }
            val preparedApply = service.prepareCallHierarchy(
                CallHierarchyPrepareParams(TextDocumentIdentifier(mainUri), applyPos)
            )
            assertEquals(1, preparedApply.size)
            val outgoing = service.callHierarchyOutgoingCalls(CallHierarchyOutgoingCallsParams(preparedApply.first()))
            assertTrue(
                outgoing.any { it.to.name == "renderTasks" },
                "Expected renderTasks in applySearch outgoingCalls; got ${outgoing.map { it.to.name }}"
            )

            // 4) Document Highlights on `renderTasks` (Write at decl + Reads at call sites)
            val highlights = service.documentHighlights(
                DocumentHighlightParams(TextDocumentIdentifier(mainUri), renderPos)
            )
            assertTrue(highlights.size >= 4, "Expected >= 4 highlights for renderTasks; got ${highlights.size}")
            assertTrue(highlights.any { it.kind == DocumentHighlightKind.Write }, "Expected Write highlight at decl")
            assertTrue(highlights.any { it.kind == DocumentHighlightKind.Read }, "Expected Read highlight at calls")
            highlights.forEach { assertValidLspRange(it.range, "DocumentHighlight") }

            // 5) Linked Editing Ranges: live on local `renderTasks`, null on keywords/builtins/Java members
            val linked = assertNotNull(
                service.linkedEditingRanges(LinkedEditingRangeParams(TextDocumentIdentifier(mainUri), renderPos)),
                "Expected linkedEditingRanges for local function renderTasks"
            )
            assertTrue(linked.ranges.size >= 4, "Expected >= 4 linked ranges for renderTasks; got ${linked.ranges.size}")
            linked.ranges.forEach { r ->
                assertValidLspRange(r, "LinkedEditingRange")
                assertEquals(r.start.line, r.end.line)
                assertEquals("renderTasks".length, r.end.character - r.start.character)
            }
            assertNull(
                service.linkedEditingRanges(LinkedEditingRangeParams(TextDocumentIdentifier(mainUri), lspPositionOf(mainSrc, "activity.setTheme"))),
                "linkedEditingRange must return null on builtin activity"
            )
            assertNull(
                service.linkedEditingRanges(LinkedEditingRangeParams(TextDocumentIdentifier(mainUri), lspPositionOf(mainSrc, "local function"))),
                "linkedEditingRange must return null on keyword local"
            )
        }

        // Verify capability advertisement & wire path through LuaLanguageServer/LuaTextDocumentService
        val server = LuaLanguageServer()
        val caps = server.initialize(InitializeParams()).get().capabilities
        assertNotNull(caps.linkedEditingRangeProvider, "linkedEditingRangeProvider must be advertised")
        val textDocs = server.textDocumentService
        val uri = "file:///workspace/linked-wire.lua"
        textDocs.didOpen(
            DidOpenTextDocumentParams(
                TextDocumentItem(uri, "lua", 1, "local count = 1\nreturn count + count")
            )
        )
        val wireLinked = assertNotNull(
            textDocs.linkedEditingRange(LinkedEditingRangeParams(TextDocumentIdentifier(uri), Position(0, 6))).get()
        )
        assertEquals(3, wireLinked.ranges.size)
        assertNull(
            textDocs.linkedEditingRange(LinkedEditingRangeParams(TextDocumentIdentifier(uri), Position(0, 0))).get(),
            "Keyword position over wire must return null"
        )
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun withCorpusService(block: (LuaLanguageService, (String) -> String) -> Unit) {
        val tempRoot: Path = Files.createTempDirectory("lsp-hardening-corpus-")
        val uris = linkedMapOf<String, String>()
        val metadata = buildCorpusMetadata()
        val service = LuaLanguageService(initialWorkspaceMetadata = metadata)
        try {
            for (relPath in CORPUS_WORKSPACE_FILES) {
                val target = tempRoot.resolve(relPath)
                target.parent?.createDirectories()
                target.writeText(readCorpusResource(relPath))
                uris[relPath] = target.toUri().toString()
            }
            service.initialize(
                InitializeParams().apply {
                    rootUri = tempRoot.toUri().toString()
                    workspaceFolders = listOf(WorkspaceFolder(tempRoot.toUri().toString(), "alua-plus-corpus"))
                    capabilities = ClientCapabilities().apply {
                        textDocument = TextDocumentClientCapabilities().apply {
                            documentSymbol = DocumentSymbolCapabilities().apply {
                                hierarchicalDocumentSymbolSupport = true
                            }
                        }
                    }
                }
            )
            assertTrue(service.awaitWorkspaceReady(60_000), "Corpus workspace failed to settle")
            for (relPath in CORPUS_WORKSPACE_FILES) {
                service.didOpen(
                    DidOpenTextDocumentParams(
                        TextDocumentItem(uris.getValue(relPath), "lua", 1, readCorpusResource(relPath))
                    )
                )
            }
            block(service) { rel -> uris.getValue(rel) }
        } finally {
            runCatching { service.close() }
            runCatching { tempRoot.toFile().deleteRecursively() }
        }
    }

    private fun buildCorpusMetadata(): Map<String, String> {
        val classpathEntries = buildList {
            findSampleClassesDexFile()?.let { add(it.absolutePath) }
        }
        val androidDex = findAndroidDexFile()?.absolutePath
        val androidJar = File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH)
            .takeIf(File::isFile)?.absolutePath
        val config = JvmWorkspaceConfiguration(
            classes = setOf(
                "java.lang.StringBuilder",
                "java.lang.String",
                "java.lang.System",
                "java.lang.Runnable",
                "java.io.File",
                "java.util.ArrayList",
                "java.util.HashMap",
                "java.util.regex.Pattern",
                "java.util.regex.Matcher",
            ),
            classpathEntries = classpathEntries,
            androidJar = if (androidDex == null) androidJar else null,
            androidDex = androidDex,
            importPrefixes = listOf("java.lang", "java.util", "android.widget", "android.view", "android.app", "android.os"),
        )
        return config.applyToMetadata(mutableMapOf())
    }

    private fun findAndroidDexFile(): File? {
        val candidates = listOf(
            File("android-sample/app/src/main/assets/android.dex"),
            File("../android-sample/app/src/main/assets/android.dex"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    private fun findSampleClassesDexFile(): File? {
        val candidates = listOf(
            File("tools/monaco-lsp-demo/workspace/libs/classes.dex"),
            File("../tools/monaco-lsp-demo/workspace/libs/classes.dex"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    private fun readCorpusResource(relativePath: String): String {
        val stream = javaClass.classLoader.getResourceAsStream("integration/alua-plus-corpus/$relativePath")
            ?: error("Missing corpus resource: integration/alua-plus-corpus/$relativePath")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun hoverText(service: LuaLanguageService, uri: String, line: Int, character: Int): String? =
        hoverText(service, uri, Position(line, character))

    private fun hoverText(service: LuaLanguageService, uri: String, position: Position): String? {
        val hover = service.hover(HoverParams(TextDocumentIdentifier(uri), position)) ?: return null
        return hoverMarkup(hover)
    }

    private fun lspPositionOf(source: String, needle: String, occurrence: Int = 1): Position {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            require(idx >= 0) { "Needle '$needle' (occ=$occurrence) not found" }
            from = idx + needle.length
        }
        return offsetToLspPosition(source, idx)
    }

    private fun lspPositionAfter(source: String, needle: String, occurrence: Int = 1): Position {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            require(idx >= 0) { "Needle '$needle' (occ=$occurrence) not found" }
            from = idx + needle.length
        }
        return offsetToLspPosition(source, idx + needle.length)
    }

    private fun lspLineOf(source: String, needle: String): Int = lspPositionOf(source, needle).line

    private fun offsetToLspPosition(source: String, offset: Int): Position {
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

    private fun assertNoDuplicateCompletions(items: List<CompletionItem>, context: String) {
        val labels = items.map { it.label }
        assertEquals(
            labels.toSet().size,
            labels.size,
            "Duplicate completion labels in $context: ${labels.groupingBy { it }.eachCount().filter { it.value > 1 }}"
        )
    }

    private fun assertWellFormedFolds(folds: List<FoldingRange>, lineCount: Int, context: String) {
        val seen = linkedSetOf<Pair<Int, Int>>()
        folds.forEach { f ->
            assertTrue(f.startLine >= 0, "$context: negative startLine ${f.startLine}")
            assertTrue(f.endLine > f.startLine, "$context: non-increasing fold ${f.startLine}..${f.endLine}")
            assertTrue(f.endLine < lineCount, "$context: endLine ${f.endLine} >= lineCount $lineCount")
            assertTrue(seen.add(f.startLine to f.endLine), "$context: duplicate fold ${f.startLine}..${f.endLine}")
        }
    }

    private fun describeFolds(folds: List<FoldingRange>): String =
        folds.joinToString(", ", "[", "]") { "${it.startLine}..${it.endLine}(${it.kind ?: "region"})" }

    private fun assertValidLspRange(range: Range, context: String) {
        assertTrue(range.start.line >= 0 && range.start.character >= 0, "$context: negative start $range")
        assertTrue(range.end.line >= 0 && range.end.character >= 0, "$context: negative end $range")
        val ordered = range.end.line > range.start.line ||
            (range.end.line == range.start.line && range.end.character >= range.start.character)
        assertTrue(ordered, "$context: inverted range $range")
    }

    private fun assertRangeContains(outer: Range, inner: Range, context: String) {
        val startOk = inner.start.line > outer.start.line ||
            (inner.start.line == outer.start.line && inner.start.character >= outer.start.character)
        val endOk = inner.end.line < outer.end.line ||
            (inner.end.line == outer.end.line && inner.end.character <= outer.end.character)
        assertTrue(startOk && endOk, "$context: outer=$outer does not contain inner=$inner")
    }

    private companion object {
        val CORPUS_WORKSPACE_FILES = listOf(
            "init.lua",
            "main.lua",
            "layout/main_home.aly",
            "layout/item_card.aly",
            "mods/models.lua",
            "mods/luajava_interop.lua",
            "mods/alua_syntax_showcase.lua",
            "mods/async_and_http.lua",
            "mods/adapter_and_dialog.lua",
            "mods/dex_plugin_usage.lua",
        )
    }
}
