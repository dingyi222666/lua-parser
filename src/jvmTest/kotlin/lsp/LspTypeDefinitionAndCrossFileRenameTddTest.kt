package lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.lsp.LspTextDocumentRequestPolicy
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.lsp.LuaTextDocumentService
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TypeDefinitionParams
import org.eclipse.lsp4j.WorkspaceEdit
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

class LspTypeDefinitionAndCrossFileRenameTddTest {

    // -------------------------------------------------------------------------
    // 1. Capabilities & TextDocumentService wiring for textDocument/typeDefinition
    // -------------------------------------------------------------------------

    @Test
    fun initialize_advertises_type_definition_provider_and_text_document_service_respects_policy() {
        val root = tempWorkspace("typedef-cap")
        try {
            val modelsPath = root.resolve("models.lua").writeLua(
                """
                ---@class User
                ---@field name string
                local User = {}
                return User
                """.trimIndent()
            )
            val mainPath = root.resolve("main.lua").writeLua(
                """
                ---@type User
                local current = {}
                return current
                """.trimIndent()
            )

            val service = initializedService(root)
            try {
                val caps = service.initialize(
                    InitializeParams().apply {
                        workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), root.fileName.toString()))
                    }
                ).capabilities
                assertNotNull(caps.typeDefinitionProvider, "typeDefinitionProvider must be advertised")
                assertTrue(
                    caps.typeDefinitionProvider.isLeft && caps.typeDefinitionProvider.left == true,
                    "Expected typeDefinitionProvider = Either.forLeft(true); got ${caps.typeDefinitionProvider}"
                )

                var policy: LspTextDocumentRequestPolicy = LspTextDocumentRequestPolicy.Accept
                val textDocs = LuaTextDocumentService(service, requestPolicy = { policy })
                textDocs.open(mainPath)

                val params = TypeDefinitionParams(
                    TextDocumentIdentifier(mainPath.uri),
                    mainPath.positionOf("current", 2)
                )

                val accepted = textDocs.typeDefinition(params).get()
                assertTrue(accepted.isLeft, "typeDefinition should return Either.forLeft(locations)")
                assertEquals(1, accepted.left.size)
                assertEquals(modelsPath.uri, accepted.left.single().uri)
                assertEquals(0, accepted.left.single().range.start.line)

                policy = LspTextDocumentRequestPolicy.QuietEmpty
                val quiet = textDocs.typeDefinition(params).get()
                assertTrue(quiet.isLeft && quiet.left.isEmpty(), "QuietEmpty must return empty left list")
            } finally {
                service.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. textDocument/typeDefinition: same-file & cross-file @class, @alias, @enum,
    //    ArrayType, Optional, Union
    // -------------------------------------------------------------------------

    @Test
    fun type_definition_resolves_same_file_class_alias_enum_array_optional_and_field() {
        val root = tempWorkspace("typedef-samefile")
        try {
            val file = root.resolve("app.lua").writeLua(
                """
                ---@class Author
                ---@field name string
                local Author = {}

                ---@class Task
                ---@field title string
                ---@field author Author
                local Task = {}

                ---@alias TaskStatus "open" | "done"

                ---@enum Priority
                local Priority = {
                  LOW = 1,
                  HIGH = 2,
                }

                ---@param task Task
                ---@param status TaskStatus
                ---@param prio Priority
                ---@param items Task[]
                ---@param maybeTask Task?
                local function inspect(task, status, prio, items, maybeTask)
                  local a = task.author
                  return task, status, prio, items, maybeTask, a
                end
                """.trimIndent()
            )

            val service = initializedService(root)
            try {
                service.open(file)

                val authorClassLine = file.lineOf("---@class Author")
                val taskClassLine = file.lineOf("---@class Task")
                val statusAliasLine = file.lineOf("---@alias TaskStatus")
                val priorityEnumLine = file.lineOf("---@enum Priority")

                // @class on param use
                val taskLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(file.uri), file.positionOf("task", 3))
                )
                assertEquals(listOf(file.uri to taskClassLine), taskLocs.map { it.uri to it.range.start.line })

                // @alias on param use
                val statusLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(file.uri), file.positionOf("status", 3))
                )
                assertEquals(listOf(file.uri to statusAliasLine), statusLocs.map { it.uri to it.range.start.line })

                // @enum on param use
                val prioLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(file.uri), file.positionOf("prio", 3))
                )
                assertEquals(listOf(file.uri to priorityEnumLine), prioLocs.map { it.uri to it.range.start.line })

                // ArrayType<@class> (`Task[]`)
                val itemsLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(file.uri), file.positionOf("items", 3))
                )
                assertEquals(listOf(file.uri to taskClassLine), itemsLocs.map { it.uri to it.range.start.line })

                // Optional<@class> (`Task?`)
                val maybeLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(file.uri), file.positionOf("maybeTask", 3))
                )
                assertEquals(listOf(file.uri to taskClassLine), maybeLocs.map { it.uri to it.range.start.line })

                // Field typed as @class (`task.author` and local `a`)
                val fieldLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(file.uri), file.positionOf("author", 2))
                )
                assertEquals(listOf(file.uri to authorClassLine), fieldLocs.map { it.uri to it.range.start.line })

                val returnLine = file.lineOf("return task")
                val localAPos = Position(returnLine, file.lines[returnLine].lastIndexOf("a"))
                val localALocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(file.uri), localAPos)
                )
                assertEquals(listOf(file.uri to authorClassLine), localALocs.map { it.uri to it.range.start.line })
            } finally {
                service.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun type_definition_resolves_cross_file_class_alias_enum_pcall_ipairs_and_setmetatable() {
        val root = tempWorkspace("typedef-crossfile")
        try {
            val models = root.resolve("mods/models.lua").writeLua(
                """
                ---@class Note
                ---@field id integer
                ---@field body string
                local Note = {}

                ---@alias NoteKind "quick" | "pinned"

                ---@enum NoteLevel
                local NoteLevel = {
                  INFO = 1,
                  WARN = 2,
                }

                return Note
                """.trimIndent()
            )
            val counter = root.resolve("mods/counter.lua").writeLua(
                """
                ---@class Counter
                ---@field count integer
                local Counter = {}
                Counter.__index = Counter

                function Counter.new(start)
                  return setmetatable({ count = start or 0 }, Counter)
                end

                return Counter
                """.trimIndent()
            )
            val main = root.resolve("main.lua").writeLua(
                """
                local Counter = require("mods.counter")

                ---@return Note
                local function fetchNote()
                  return { id = 1, body = "hi" }
                end

                ---@param kind NoteKind
                ---@param level NoteLevel
                ---@param notes Note[]
                ---@param optNote Note?
                local function run(kind, level, notes, optNote)
                  local ok, fetched = pcall(fetchNote)
                  for _, item in ipairs(notes) do
                    local current = item
                    local _ = current
                  end
                  local c1 = setmetatable({ count = 1 }, Counter)
                  local c2 = Counter.new(5)
                  local okMod, modRef = pcall(require, "mods.counter")
                  return ok, fetched, kind, level, optNote, c1, c2, okMod, modRef
                end
                """.trimIndent()
            )

            val service = initializedService(root)
            try {
                service.open(main)

                val noteLine = models.lineOf("---@class Note")
                val kindLine = models.lineOf("---@alias NoteKind")
                val levelLine = models.lineOf("---@enum NoteLevel")
                val counterClassLine = counter.lineOf("---@class Counter")

                // Cross-file @alias
                val kindLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("kind", 3))
                )
                assertEquals(listOf(models.uri to kindLine), kindLocs.map { it.uri to it.range.start.line })

                // Cross-file @enum
                val levelLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("level", 3))
                )
                assertEquals(listOf(models.uri to levelLine), levelLocs.map { it.uri to it.range.start.line })

                // Cross-file Optional<@class>
                val optLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("optNote", 3))
                )
                assertEquals(listOf(models.uri to noteLine), optLocs.map { it.uri to it.range.start.line })

                // Cross-file @class via pcall(fetchNote)
                val pcallLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("fetched", 2))
                )
                assertEquals(listOf(models.uri to noteLine), pcallLocs.map { it.uri to it.range.start.line })

                // Cross-file @class via ipairs(notes)
                val ipairsLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("current", 2))
                )
                assertEquals(listOf(models.uri to noteLine), ipairsLocs.map { it.uri to it.range.start.line })

                // Cross-file setmetatable({}, Counter)
                val c1Locs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("c1", 2))
                )
                assertEquals(listOf(counter.uri to counterClassLine), c1Locs.map { it.uri to it.range.start.line })

                // Cross-file factory Counter.new() returning setmetatable(..., Counter)
                val c2Locs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("c2", 2))
                )
                assertEquals(listOf(counter.uri to counterClassLine), c2Locs.map { it.uri to it.range.start.line })

                // Workspace ModuleType via require("mods.counter")
                val modAliasLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("Counter", 1))
                )
                assertTrue(
                    modAliasLocs.any { it.uri == counter.uri },
                    "Expected Counter module alias typeDefinition to jump to mods/counter.lua; got $modAliasLocs"
                )

                // Workspace ModuleType via pcall(require, "mods.counter")
                val pcallModLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("modRef", 2))
                )
                assertTrue(
                    pcallModLocs.any { it.uri == counter.uri },
                    "Expected pcall(require) modRef typeDefinition to jump to mods/counter.lua; got $pcallModLocs"
                )
            } finally {
                service.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun type_definition_handles_loadlayout_view_id_and_returns_empty_for_primitives_java_whitespace_comments() {
        val root = tempWorkspace("typedef-layout-and-empty")
        try {
            val layout = root.resolve("layout/main_home.aly").writeLua(
                """
                return {
                  LinearLayout,
                  {
                    TextView,
                    id = "titleTv",
                    text = "Hello",
                  },
                }
                """.trimIndent()
            )
            val main = root.resolve("main.lua").writeLua(
                """
                -- A plain comment about types
                import "java.lang.StringBuilder"
                loadlayout("layout/main_home")
                local name = "hello"
                local count = 42
                local sb = StringBuilder()
                titleTv.text = name
                return name, count, sb
                """.trimIndent()
            )

            val service = initializedService(root, jvmMetadata())
            try {
                service.open(main)

                // loadlayout-injected view ID -> layout/main_home.aly id = "titleTv"
                val layoutLocs = service.typeDefinition(
                    TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("titleTv", 1))
                )
                assertEquals(1, layoutLocs.size, "Expected layout definition for titleTv; got $layoutLocs")
                assertEquals(layout.uri, layoutLocs.single().uri)
                assertEquals(layout.lineOf("id = \"titleTv\""), layoutLocs.single().range.start.line)

                // Primitive string -> empty
                assertTrue(
                    service.typeDefinition(
                        TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("name", 2))
                    ).isEmpty(),
                    "Primitive string local should return empty typeDefinition"
                )

                // Primitive number -> empty
                assertTrue(
                    service.typeDefinition(
                        TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("count", 2))
                    ).isEmpty(),
                    "Primitive number local should return empty typeDefinition"
                )

                // Non-user Java instance (StringBuilder) -> empty gracefully
                assertTrue(
                    service.typeDefinition(
                        TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("sb", 2))
                    ).isEmpty(),
                    "Java StringBuilder local should return empty typeDefinition"
                )

                // Comment -> empty
                assertTrue(
                    service.typeDefinition(
                        TypeDefinitionParams(TextDocumentIdentifier(main.uri), Position(0, 5))
                    ).isEmpty(),
                    "Comment position should return empty typeDefinition"
                )

                // Whitespace -> empty
                assertTrue(
                    service.typeDefinition(
                        TypeDefinitionParams(TextDocumentIdentifier(main.uri), Position(3, 5))
                    ).isEmpty(),
                    "Whitespace position should return empty typeDefinition"
                )

                // String literal -> empty
                assertTrue(
                    service.typeDefinition(
                        TypeDefinitionParams(TextDocumentIdentifier(main.uri), main.positionOf("hello", 1))
                    ).isEmpty(),
                    "String literal should return empty typeDefinition"
                )
            } finally {
                service.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 3. Cross-File Export prepareRename + rename (definition site & call site)
    // -------------------------------------------------------------------------

    @Test
    fun cross_file_export_rename_from_definition_and_call_site_updates_all_files_cleanly() {
        val root = tempWorkspace("rename-crossfile-export")
        try {
            val repo = root.resolve("mods/repo.lua").writeLua(
                """
                local M = {}

                function M.helper(x)
                  return x + 1
                end

                function M.runAll(x)
                  return M.helper(x)
                end

                return M
                """.trimIndent()
            )
            val main = root.resolve("main.lua").writeLua(
                """
                local repo = require("mods.repo")
                local a = repo.helper(1)
                local b = repo.helper(2)
                return a + b
                """.trimIndent()
            )
            val other = root.resolve("other.lua").writeLua(
                """
                local r = require("mods.repo")
                return r.helper(3)
                """.trimIndent()
            )
            val unrelated = root.resolve("unrelated.lua").writeLua(
                """
                local localObj = { helper = function(v) return v end }
                return localObj.helper(9)
                """.trimIndent()
            )

            val service = initializedService(root)
            try {
                service.open(repo)
                service.open(main)
                service.open(other)
                service.open(unrelated)

                // A) Trigger prepareRename + rename from CALL SITE (`repo.helper` in main.lua)
                val callSitePos = main.positionOf("helper", 1)
                val callPrep = assertNotNull(
                    service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(main.uri), callSitePos)),
                    "prepareRename must accept cross-file workspace module export call site (dotted module mods.repo)"
                )
                assertEquals("helper", callPrep.placeholder)
                assertEquals("helper", main.slice(callPrep.range))

                val callEdit = service.rename(RenameParams(TextDocumentIdentifier(main.uri), callSitePos, "syncNow"))
                assertCrossFileExportEdit(callEdit, repo, main, other, unrelated, "syncNow")

                // B) Trigger prepareRename + rename from DEFINITION SITE (`M.helper` in mods/repo.lua)
                val defSitePos = repo.positionOf("helper", 1)
                val defPrep = assertNotNull(
                    service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(repo.uri), defSitePos)),
                    "prepareRename must accept workspace module export definition site M.helper"
                )
                assertEquals("helper", defPrep.placeholder)
                assertEquals("helper", repo.slice(defPrep.range))

                val defEdit = service.rename(RenameParams(TextDocumentIdentifier(repo.uri), defSitePos, "computeNext"))
                assertCrossFileExportEdit(defEdit, repo, main, other, unrelated, "computeNext")

                // C) Trigger prepareRename + rename from INTERNAL CALL SITE (`M.helper(x)` in mods/repo.lua)
                val internalPos = repo.positionOf("helper", 2)
                val internalPrep = assertNotNull(
                    service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(repo.uri), internalPos)),
                    "prepareRename must accept provider internal call site M.helper"
                )
                assertEquals("helper", internalPrep.placeholder)

                val internalEdit = service.rename(
                    RenameParams(TextDocumentIdentifier(repo.uri), internalPos, "doWork")
                )
                assertCrossFileExportEdit(internalEdit, repo, main, other, unrelated, "doWork")
            } finally {
                service.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun cross_file_export_rename_supports_direct_return_table_literal_export_keys() {
        val root = tempWorkspace("rename-table-export")
        try {
            val helperMod = root.resolve("mods/math_util.lua").writeLua(
                """
                local function double(n)
                  return n * 2
                end
                return {
                  scale = double,
                }
                """.trimIndent()
            )
            val main = root.resolve("main.lua").writeLua(
                """
                local util = require("mods.math_util")
                return util.scale(21)
                """.trimIndent()
            )

            val service = initializedService(root)
            try {
                service.open(helperMod)
                service.open(main)

                // From export key `scale` inside `return { scale = double }`
                val keyPos = helperMod.positionOf("scale", 1)
                val prep = assertNotNull(
                    service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(helperMod.uri), keyPos)),
                    "prepareRename should accept direct return-table export key"
                )
                assertEquals("scale", prep.placeholder)

                val editFromKey = service.rename(RenameParams(TextDocumentIdentifier(helperMod.uri), keyPos, "multiply"))
                assertEquals(setOf(helperMod.uri, main.uri), editFromKey.changes.orEmpty().keys)
                val updatedMod = applyEdits(helperMod.source, editFromKey.changes[helperMod.uri].orEmpty())
                val updatedMain = applyEdits(main.source, editFromKey.changes[main.uri].orEmpty())
                assertTrue("multiply = double," in updatedMod, "Export key not renamed:\n$updatedMod")
                assertTrue("return util.multiply(21)" in updatedMain, "Consumer call not renamed:\n$updatedMain")

                // From consumer call site `util.scale`
                val usePos = main.positionOf("scale", 1)
                val editFromUse = service.rename(RenameParams(TextDocumentIdentifier(main.uri), usePos, "timesTwo"))
                assertEquals(setOf(helperMod.uri, main.uri), editFromUse.changes.orEmpty().keys)
                val updatedMod2 = applyEdits(helperMod.source, editFromUse.changes[helperMod.uri].orEmpty())
                val updatedMain2 = applyEdits(main.source, editFromUse.changes[main.uri].orEmpty())
                assertTrue("timesTwo = double," in updatedMod2, "Export key not renamed from use site:\n$updatedMod2")
                assertTrue("return util.timesTwo(21)" in updatedMain2, "Consumer call not renamed:\n$updatedMain2")
            } finally {
                service.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun cross_file_export_rename_rejects_java_dex_stdlib_and_builtin_members() {
        val root = tempWorkspace("rename-reject-external")
        try {
            val main = root.resolve("main.lua").writeLua(
                """
                import "java.io.File"
                import "java.lang.StringBuilder"
                local url = require("socket.url")
                local s = string.format("%s", File.separator)
                local sb = StringBuilder()
                sb.append(s)
                local parsed = url.parse("https://example.com")
                local cls = luajava.bindClass("java.lang.String")
                activity.setTheme(0)
                return parsed, cls
                """.trimIndent()
            )

            val service = initializedService(root, jvmMetadata())
            try {
                service.open(main)

                val forbiddenMembers = listOf(
                    "string.format" to main.positionOf("string.format", 1).let { Position(it.line, it.character + 7) },
                    "File.separator" to main.positionOf("File.separator", 1).let { Position(it.line, it.character + 5) },
                    "sb.append" to main.positionOf("sb.append", 1).let { Position(it.line, it.character + 3) },
                    "url.parse (stdlib overlay)" to main.positionOf("url.parse", 1).let { Position(it.line, it.character + 4) },
                    "luajava.bindClass" to main.positionOf("luajava.bindClass", 1).let { Position(it.line, it.character + 8) },
                    "activity.setTheme" to main.positionOf("activity.setTheme", 1).let { Position(it.line, it.character + 9) },
                )

                for ((label, pos) in forbiddenMembers) {
                    assertNull(
                        service.prepareRename(PrepareRenameParams(TextDocumentIdentifier(main.uri), pos)),
                        "prepareRename MUST reject $label"
                    )
                    val edit = service.rename(RenameParams(TextDocumentIdentifier(main.uri), pos, "renamedBad"))
                    assertTrue(
                        edit.changes.isNullOrEmpty(),
                        "rename MUST return empty WorkspaceEdit for $label; got ${edit.changes}"
                    )
                }
            } finally {
                service.close()
            }

            // Also verify DEX class/member rejection when sample classes.dex is present in repo
            val sampleDex = findSampleClassesDexFile()
            if (sampleDex != null) {
                val dexFile = root.resolve("dex_check.lua").writeLua(
                    """
                    import "com.androlua.LuaUtil"
                    local x = LuaUtil.readDir("/")
                    return x
                    """.trimIndent()
                )
                val dexService = initializedService(root, jvmMetadata(extraClasspath = listOf(sampleDex.absolutePath)))
                try {
                    dexService.open(dexFile)
                    val memberPos = dexFile.positionOf("readDir", 1)
                    assertNull(
                        dexService.prepareRename(PrepareRenameParams(TextDocumentIdentifier(dexFile.uri), memberPos)),
                        "prepareRename MUST reject DEX class member LuaUtil.readDir"
                    )
                    val edit = dexService.rename(
                        RenameParams(TextDocumentIdentifier(dexFile.uri), memberPos, "renamedDex")
                    )
                    assertTrue(
                        edit.changes.isNullOrEmpty(),
                        "rename MUST return empty WorkspaceEdit for DEX member; got ${edit.changes}"
                    )
                } finally {
                    dexService.close()
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun assertCrossFileExportEdit(
        edit: WorkspaceEdit,
        repo: WorkspaceFile,
        main: WorkspaceFile,
        other: WorkspaceFile,
        unrelated: WorkspaceFile,
        newName: String
    ) {
        val changes = edit.changes.orEmpty()
        assertEquals(
            setOf(repo.uri, main.uri, other.uri),
            changes.keys,
            "Expected edits in repo.lua, main.lua, and other.lua ONLY (no unrelated.lua); got ${changes.keys}"
        )
        assertFalse(unrelated.uri in changes, "unrelated.lua must NEVER be edited")

        val updatedRepo = applyEdits(repo.source, changes[repo.uri].orEmpty())
        val updatedMain = applyEdits(main.source, changes[main.uri].orEmpty())
        val updatedOther = applyEdits(other.source, changes[other.uri].orEmpty())

        assertTrue("function M.$newName(x)" in updatedRepo, "Definition in repo.lua not renamed:\n$updatedRepo")
        assertTrue("return M.$newName(x)" in updatedRepo, "Internal call in repo.lua not renamed:\n$updatedRepo")
        assertFalse("helper" in updatedRepo, "Stale 'helper' left in repo.lua:\n$updatedRepo")

        assertTrue("local a = repo.$newName(1)" in updatedMain, "First call in main.lua not renamed:\n$updatedMain")
        assertTrue("local b = repo.$newName(2)" in updatedMain, "Second call in main.lua not renamed:\n$updatedMain")
        assertFalse("helper" in updatedMain, "Stale 'helper' left in main.lua:\n$updatedMain")

        assertTrue("return r.$newName(3)" in updatedOther, "Call in other.lua not renamed:\n$updatedOther")
        assertFalse("helper" in updatedOther, "Stale 'helper' left in other.lua:\n$updatedOther")
    }

    private fun applyEdits(source: String, edits: List<org.eclipse.lsp4j.TextEdit>): String {
        val sortedDesc = edits.sortedWith(
            compareByDescending<org.eclipse.lsp4j.TextEdit> { it.range.start.line }
                .thenByDescending { it.range.start.character }
        )
        var text = source
        for (edit in sortedDesc) {
            val start = offsetAt(text, edit.range.start)
            val end = offsetAt(text, edit.range.end)
            text = text.replaceRange(start, end, edit.newText)
        }
        return text
    }

    private fun offsetAt(source: String, pos: Position): Int {
        var line = 0
        var lineStart = 0
        var index = 0
        while (index < source.length && line < pos.line) {
            if (source[index] == '\n') {
                line += 1
                lineStart = index + 1
            }
            index += 1
        }
        return (lineStart + pos.character).coerceIn(0, source.length)
    }

    private fun initializedService(
        root: Path,
        metadata: Map<String, String> = emptyMap()
    ): LuaLanguageService {
        return LuaLanguageService(initialWorkspaceMetadata = metadata).also { service ->
            service.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), root.fileName.toString()))
                }
            )
            service.flushBackgroundRebuild()
        }
    }

    private fun jvmMetadata(extraClasspath: List<String> = emptyList()): Map<String, String> {
        val config = JvmWorkspaceConfiguration(
            classes = setOf(
                "java.io.File",
                "java.lang.String",
                "java.lang.StringBuilder",
            ),
            classpathEntries = extraClasspath,
            importPrefixes = listOf("java.lang", "java.io"),
        )
        return config.applyToMetadata(mutableMapOf())
    }

    private fun findSampleClassesDexFile(): File? {
        val candidates = listOf(
            File("tools/monaco-lsp-demo/workspace/libs/classes.dex"),
            File("../tools/monaco-lsp-demo/workspace/libs/classes.dex"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    private fun tempWorkspace(prefix: String): Path = Files.createTempDirectory("lua-parser-$prefix-")

    private fun Path.writeLua(source: String): WorkspaceFile {
        parent?.createDirectories()
        writeText(source)
        return WorkspaceFile(this, source)
    }

    private fun LuaLanguageService.open(file: WorkspaceFile) {
        didOpen(DidOpenTextDocumentParams(TextDocumentItem(file.uri, "lua", 1, file.source)))
    }

    private fun LuaTextDocumentService.open(file: WorkspaceFile) {
        didOpen(DidOpenTextDocumentParams(TextDocumentItem(file.uri, "lua", 1, file.source)))
    }

    private data class WorkspaceFile(
        val path: Path,
        val source: String
    ) {
        val uri: String = path.toUri().toString()
        val lines: List<String> = source.lines()

        fun lineOf(needle: String): Int {
            val idx = lines.indexOfFirst { needle in it }
            require(idx >= 0) { "Line containing '$needle' not found in $path" }
            return idx
        }

        fun positionOf(needle: String, occurrence: Int = 1): Position {
            var index = -1
            var from = 0
            repeat(occurrence) {
                index = source.indexOf(needle, from)
                require(index >= 0) { "Occurrence $occurrence of '$needle' not found in $path" }
                from = index + needle.length
            }
            var line = 0
            var lineStart = 0
            for (i in 0 until index) {
                if (source[i] == '\n') {
                    line += 1
                    lineStart = i + 1
                }
            }
            return Position(line, index - lineStart)
        }

        fun slice(range: org.eclipse.lsp4j.Range): String {
            var line = 0
            var lineStart = 0
            var startOffset = 0
            var endOffset = 0
            var i = 0
            while (i <= source.length) {
                if (line == range.start.line) {
                    startOffset = (lineStart + range.start.character).coerceIn(0, source.length)
                }
                if (line == range.end.line) {
                    endOffset = (lineStart + range.end.character).coerceIn(0, source.length)
                    break
                }
                if (i < source.length && source[i] == '\n') {
                    line += 1
                    lineStart = i + 1
                }
                i += 1
            }
            return source.substring(startOffset, endOffset)
        }
    }
}
