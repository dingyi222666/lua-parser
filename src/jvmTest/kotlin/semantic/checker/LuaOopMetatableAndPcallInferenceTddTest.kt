package semantic.checker

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.AttributeIdentifier
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.semantic.api.DiagnosticSeverity
import io.github.dingyi222666.luaparser.semantic.model.SemanticModel
import semantic.support.WorkspaceSemanticHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 7 TDD suite locking idiomatic Lua OOP `setmetatable` inference, cycle safety,
 * and stdlib higher-order return inference (`pcall`, `xpcall`, `table.remove`,
 * `table.unpack`, `rawget`).
 */
class LuaOopMetatableAndPcallInferenceTddTest {

    // =========================================================================
    // 1. Idiomatic Lua OOP `setmetatable` Inference
    // =========================================================================

    @Test
    fun idiomaticFooIndexSelfNewMergesInstanceFieldsAndMethodsWithCompletionAndHover() {
        val code = """
            local Foo = {}
            Foo.__index = Foo

            function Foo:bar()
              return 42
            end

            function Foo:getName()
              return self.name
            end

            function Foo:new(name)
              return setmetatable({ name = name }, self)
            end

            local fooInst = Foo:new("a")
            local gotName = fooInst.name
            local gotBar = fooInst:bar()
            local gotSelfName = fooInst:getName()
            return fooInst, gotName, gotBar, gotSelfName
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        val main = harness.path("main.lua")

        assertEquals("string", hoverType(harness, "main.lua", "gotName"), "fooInst.name must infer string")
        assertNumberish(hoverType(harness, "main.lua", "gotBar"), "fooInst:bar() must infer number")
        assertEquals("string", hoverType(harness, "main.lua", "gotSelfName"), "fooInst:getName() must infer string via self.name")

        val dotCompletions = completionLabelsAfter(harness, "main.lua", "fooInst.")
        assertTrue("name" in dotCompletions, "Expected instance field 'name' on fooInst.; got $dotCompletions")
        assertTrue("bar" in dotCompletions, "Expected Foo method 'bar' on fooInst.; got $dotCompletions")
        assertTrue("getName" in dotCompletions, "Expected Foo method 'getName' on fooInst.; got $dotCompletions")

        val colonCompletions = completionLabelsAfter(harness, "main.lua", "fooInst:")
        assertTrue("bar" in colonCompletions, "Expected Foo method 'bar' on fooInst:; got $colonCompletions")
        assertTrue("getName" in colonCompletions, "Expected Foo method 'getName' on fooInst:; got $colonCompletions")
        assertFalse("name" in colonCompletions, "Non-callable field 'name' should not appear on fooInst:; got $colonCompletions")

        val fHover = hoverType(harness, "main.lua", "fooInst")
        assertTrue(fHover == "table" || fHover.contains("name"), "Hover on fooInst should resolve to table surface; got $fHover")

        val barMemberHover = hoverType(harness, "main.lua", "bar", occurrence = 2)
        assertTrue(barMemberHover.contains("fun("), "Hover on fooInst:bar should show callable signature; got $barMemberHover")

        val (chunk, model) = analyzeLua(code)
        val instType = typeAtIdentifier(chunk, model, "fooInst", occurrence = 1)
        assertTrue(instType.contains("name: string"), "SemanticModel type of fooInst should include 'name: string'; got $instType")
        assertTrue(instType.contains("bar:"), "SemanticModel type of fooInst should include 'bar:'; got $instType")

        val errors = harness.queries.diagnostics(main).filter { it.severity == DiagnosticSeverity.ERROR }
        assertTrue(errors.isEmpty(), "Expected 0 error diagnostics; got $errors")
    }

    @Test
    fun setmetatableInlineIndexMergesBaseAndInstanceFieldsTakePrecedence() {
        val code = """
            local Base = {
              x = "from-base",
              shared = true
            }
            function Base:ping()
              return "pong"
            end

            local obj = setmetatable({ x = 1, own = "yes" }, { __index = Base })
            local xVal = obj.x
            local ownVal = obj.own
            local sharedVal = obj.shared
            local pingResult = obj:ping()
            return xVal, ownVal, sharedVal, pingResult
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertNumberish(hoverType(harness, "main.lua", "xVal"), "Instance field x=1 must override Base.x='from-base'")
        assertStringish(hoverType(harness, "main.lua", "ownVal"), "Instance field own must be preserved")
        assertBooleanish(hoverType(harness, "main.lua", "sharedVal"), "Inherited Base.shared must be boolean")
        assertStringish(hoverType(harness, "main.lua", "pingResult"), "Inherited Base:ping() must return string")

        val dotLabels = completionLabelsAfter(harness, "main.lua", "obj.")
        assertTrue(
            listOf("x", "own", "shared", "ping").all { it in dotLabels },
            "Expected merged fields & methods on obj.; got $dotLabels"
        )
    }

    @Test
    fun statementFormSetmetatableOnUnannotatedLocalPreservesOwnFieldsAndSurfacesBaseMembers() {
        val code = """
            local Base = { version = 2 }
            function Base:describe()
              return "base"
            end

            local t = { x = 1, version = "local-override" }
            setmetatable(t, { __index = Base })

            local tx = t.x
            local tv = t.version
            local td = t:describe()
            return tx, tv, td
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertNumberish(hoverType(harness, "main.lua", "tx"), "Local own field t.x must be preserved")
        assertStringish(hoverType(harness, "main.lua", "tv"), "Local own field t.version must take precedence over Base.version")
        assertStringish(hoverType(harness, "main.lua", "td"), "Base:describe() must be surfaced on t")

        val dotLabels = completionLabelsAfter(harness, "main.lua", "t.")
        assertTrue(
            listOf("x", "version", "describe").all { it in dotLabels },
            "Expected own & metatable members on t.; got $dotLabels"
        )

        val errors = harness.queries.diagnostics(harness.path("main.lua"))
            .filter { it.severity == DiagnosticSeverity.ERROR }
        assertTrue(errors.isEmpty(), "Expected 0 error diagnostics; got $errors")
    }

    @Test
    fun setmetatableFunctionIndexSupportsDynamicFallbackAndParentDelegation() {
        val code = """
            local dyn = setmetatable({ fixed = 10 }, {
              __index = function(self, k)
                return "default"
              end
            })
            local fixedVal = dyn.fixed
            local fallbackDot = dyn.anything
            local fallbackIdx = dyn["other"]

            local Parent = { tag = "p" }
            function Parent:hello()
              return 99
            end
            local delegated = setmetatable({ localFlag = true }, {
              __index = function(self, k)
                return Parent[k]
              end
            })
            local dFlag = delegated.localFlag
            local dTag = delegated.tag
            local dHello = delegated:hello()
            return fixedVal, fallbackDot, fallbackIdx, dFlag, dTag, dHello
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertNumberish(typeAtIdentifier(chunk, model, "fixedVal"), "Own field fixed must beat __index function")
        assertStringish(typeAtIdentifier(chunk, model, "fallbackDot"), "Dot access must use __index function return type")
        assertStringish(typeAtIdentifier(chunk, model, "fallbackIdx"), "Index access must use __index function return type")
        assertBooleanish(typeAtIdentifier(chunk, model, "dFlag"), "Delegated table must keep own field")
        assertStringish(typeAtIdentifier(chunk, model, "dTag"), "Delegated __index must surface Parent.tag")
        assertNumberish(typeAtIdentifier(chunk, model, "dHello"), "Delegated __index must surface Parent:hello()")
    }

    @Test
    fun twoLevelInheritanceExpressionAndStatementFormsWorkWithInheritedConstructorAndOverrides() {
        val exprInheritance = """
            local Parent = {}
            Parent.__index = Parent
            function Parent:new(name)
              return setmetatable({ name = name }, self)
            end
            function Parent:greet()
              return "parent"
            end
            function Parent:shared()
              return 100
            end

            local Child = setmetatable({}, { __index = Parent })
            Child.__index = Child
            function Child:greet()
              return 42
            end
            function Child:wave()
              return "wave"
            end

            local c = Child:new("bob")
            local cName = c.name
            local cGreet = c:greet()
            local cShared = c:shared()
            local cWave = c:wave()
            return cName, cGreet, cShared, cWave
        """.trimIndent()

        val harnessExpr = luaHarness("main.lua" to exprInheritance)
        assertEquals("string", hoverType(harnessExpr, "main.lua", "cName"), "Child:new inherited from Parent must bind name: string")
        assertNumberish(hoverType(harnessExpr, "main.lua", "cGreet"), "Child:greet must override Parent:greet")
        assertNumberish(hoverType(harnessExpr, "main.lua", "cShared"), "Child instance must inherit Parent:shared")
        assertStringish(hoverType(harnessExpr, "main.lua", "cWave"), "Child instance must expose Child:wave")

        val stmtInheritance = """
            local Parent = {}
            Parent.__index = Parent
            function Parent:greet()
              return "hello"
            end

            local Child = {}
            Child.__index = Child
            setmetatable(Child, { __index = Parent })
            function Child:wave()
              return true
            end
            function Child:new(id)
              local o = { id = id }
              setmetatable(o, self)
              return o
            end

            local c = Child:new(7)
            local cId = c.id
            local cGreet = c:greet()
            local cWave = c:wave()
            return cId, cGreet, cWave
        """.trimIndent()

        val harnessStmt = luaHarness("main.lua" to stmtInheritance)
        assertEquals("number", hoverType(harnessStmt, "main.lua", "cId"), "PiL-style Child:new must bind id: number")
        assertStringish(hoverType(harnessStmt, "main.lua", "cGreet"), "Statement setmetatable(Child, {__index=Parent}) must inherit Parent:greet")
        assertBooleanish(hoverType(harnessStmt, "main.lua", "cWave"), "Child instance must expose Child:wave")

        val childColonCompletions = completionLabelsAfter(harnessStmt, "main.lua", "c:")
        assertTrue(
            listOf("greet", "wave", "new").all { it in childColonCompletions },
            "Expected Child + Parent methods on c:; got $childColonCompletions"
        )
    }

    @Test
    fun selfReferentialAndMutualMetatableCyclesTerminateCleanlyWithoutOverflow() {
        val code = """
            local SelfCycle = {}
            SelfCycle.__index = SelfCycle
            setmetatable(SelfCycle, SelfCycle)
            function SelfCycle:ok()
              return "fine"
            end

            local A = { a = 1 }
            local B = { b = "two" }
            setmetatable(A, { __index = B })
            setmetatable(B, { __index = A })

            local r1 = SelfCycle:ok()
            local r2 = A.a
            local r3 = A.b
            local r4 = B.b
            local r5 = B.a
            return r1, r2, r3, r4, r5
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertStringish(typeAtIdentifier(chunk, model, "r1"), "SelfCycle:ok() must resolve cleanly")
        assertNumberish(typeAtIdentifier(chunk, model, "r2"), "A.a must remain number")
        assertStringish(typeAtIdentifier(chunk, model, "r3"), "A.b must resolve from B without infinite loop")
        assertStringish(typeAtIdentifier(chunk, model, "r4"), "B.b must remain string")
        assertNumberish(typeAtIdentifier(chunk, model, "r5"), "B.a must resolve from A without infinite loop")
    }

    // =========================================================================
    // 2. Stdlib Higher-Order Return Inference (`pcall`, `xpcall`, `table.remove`,
    //    `table.unpack`, `rawget`)
    // =========================================================================

    @Test
    fun pcallAndXpcallInferSingleMultiInlineAndGenericReturnTypes() {
        val code = """
            ---@param raw string
            ---@return string, integer
            local function parsePair(raw)
              return raw, 1
            end

            ---@generic T
            ---@param x T
            ---@return T
            local function identity(x)
              return x
            end

            ---@param msg any
            ---@return string
            local function errHandler(msg)
              return tostring(msg)
            end

            local ok1, res1, extra1 = pcall(parsePair, "abc")
            local ok2, num2, str2 = pcall(function()
              return 1, "ok"
            end)
            local ok3, idVal = pcall(identity, "hello")
            local ok4, xRes, xExtra = xpcall(parsePair, errHandler, "xyz")
            local ok5, xInline = xpcall(function() return true end, errHandler)

            return ok1, res1, extra1, ok2, num2, str2, ok3, idVal, ok4, xRes, xExtra, ok5, xInline
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertEquals("boolean", hoverType(harness, "main.lua", "ok1"))
        assertEquals("string", hoverType(harness, "main.lua", "res1"))
        assertEquals("number", hoverType(harness, "main.lua", "extra1"))

        assertEquals("boolean", hoverType(harness, "main.lua", "ok2"))
        assertNumberish(hoverType(harness, "main.lua", "num2"), "pcall inline return slot 1")
        assertStringish(hoverType(harness, "main.lua", "str2"), "pcall inline return slot 2")

        assertEquals("boolean", hoverType(harness, "main.lua", "ok3"))
        assertStringish(hoverType(harness, "main.lua", "idVal"), "pcall generic identity return")

        assertEquals("boolean", hoverType(harness, "main.lua", "ok4"))
        assertEquals("string", hoverType(harness, "main.lua", "xRes"))
        assertEquals("number", hoverType(harness, "main.lua", "xExtra"))

        assertEquals("boolean", hoverType(harness, "main.lua", "ok5"))
        assertBooleanish(hoverType(harness, "main.lua", "xInline"), "xpcall inline return")

        val errors = harness.queries.diagnostics(harness.path("main.lua"))
            .filter { it.severity == DiagnosticSeverity.ERROR }
        assertTrue(errors.isEmpty(), "Expected 0 error diagnostics; got $errors")
    }

    @Test
    fun pcallWithAndroLuaCjsonAndWorkspaceRequireInfersConcreteTypes() {
        val harness = WorkspaceSemanticHarness.build(
            "helper.lua" to """
                local M = {}
                function M.answer()
                  return 42
                end
                return M
            """.trimIndent(),
            "main.lua" to """
                local cjson = require("cjson")
                local raw = '{"a":1}'
                local okDec, decoded = pcall(cjson.decode, raw)
                local okEnc, encoded = pcall(cjson.encode, { a = 1 })
                local okSparse, conv, ratio, safe = pcall(cjson.encode_sparse_array)
                local okReq, helper = pcall(require, "helper")
                local ans = helper.answer()
                return okDec, decoded, okEnc, encoded, okSparse, conv, ratio, safe, okReq, ans
            """.trimIndent(),
            standardLibraryOverlayVersion = LuaVersion.ANDROLUA_5_3,
            engine = JvmWorkspaceEngine(
                workspaceParserFactory = { LuaParser(luaVersion = LuaVersion.ANDROLUA_5_3, errorRecovery = false) }
            )
        )

        assertEquals("boolean", hoverType(harness, "main.lua", "okDec"))
        assertEquals("any", hoverType(harness, "main.lua", "decoded"))

        assertEquals("boolean", hoverType(harness, "main.lua", "okEnc"))
        assertEquals("string", hoverType(harness, "main.lua", "encoded"))

        assertEquals("boolean", hoverType(harness, "main.lua", "okSparse"))
        assertEquals("boolean", hoverType(harness, "main.lua", "conv"))
        assertEquals("number", hoverType(harness, "main.lua", "ratio"))
        assertEquals("number", hoverType(harness, "main.lua", "safe"))

        assertEquals("boolean", hoverType(harness, "main.lua", "okReq"))
        assertNumberish(hoverType(harness, "main.lua", "ans"), "pcall(require, 'helper') must surface helper.answer()")

        val helperDot = completionLabelsAfter(harness, "main.lua", "helper.")
        assertTrue("answer" in helperDot, "Expected 'answer' completion on pcall(require, 'helper'); got $helperDot")
    }

    @Test
    fun tableRemoveTableUnpackAndRawgetInferElementTupleAndFieldTypes() {
        val code = """
            ---@type string[]
            local names = { "a", "b" }
            local popped = table.remove(names)
            local poppedFirst = table.remove(names, 1)
            local first, second = table.unpack(names)

            ---@type [string, number, boolean]
            local tuple = { "x", 10, true }
            local t1, t2, t3 = table.unpack(tuple)
            local tail1, tail2 = table.unpack(tuple, 2)
            local tuplePopped = table.remove(tuple)

            local record = { title = "hi", count = 5 }
            local rawTitle = rawget(record, "title")
            local rawCount = rawget(record, "count")
            local rawElem = rawget(names, 1)
            local rawTuple2 = rawget(tuple, 2)

            return popped, poppedFirst, first, second, t1, t2, t3, tail1, tail2, tuplePopped,
                rawTitle, rawCount, rawElem, rawTuple2
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)

        assertEquals("string | nil", hoverType(harness, "main.lua", "popped"), "table.remove(string[]) must be string | nil")
        assertEquals("string | nil", hoverType(harness, "main.lua", "poppedFirst"), "table.remove(string[], 1) must be string | nil")
        assertEquals("string", hoverType(harness, "main.lua", "first"), "table.unpack(string[]) slot 1 must be string")
        assertEquals("string", hoverType(harness, "main.lua", "second"), "table.unpack(string[]) slot 2 must be string")

        assertEquals("string", hoverType(harness, "main.lua", "t1"))
        assertEquals("number", hoverType(harness, "main.lua", "t2"))
        assertEquals("boolean", hoverType(harness, "main.lua", "t3"))
        assertEquals("number", hoverType(harness, "main.lua", "tail1"))
        assertEquals("boolean", hoverType(harness, "main.lua", "tail2"))
        assertEquals("boolean | nil", hoverType(harness, "main.lua", "tuplePopped"))

        assertStringish(hoverType(harness, "main.lua", "rawTitle"), "rawget(record, 'title') must be string")
        assertNumberish(hoverType(harness, "main.lua", "rawCount"), "rawget(record, 'count') must be number")
        assertEquals("string", hoverType(harness, "main.lua", "rawElem"), "rawget(string[], 1) must be string")
        assertEquals("number", hoverType(harness, "main.lua", "rawTuple2"), "rawget(tuple, 2) must be number")

        val errors = harness.queries.diagnostics(harness.path("main.lua"))
            .filter { it.severity == DiagnosticSeverity.ERROR }
        assertTrue(errors.isEmpty(), "Expected 0 error diagnostics; got $errors")
    }

    @Test
    fun shadowedStdlibLocalsDoNotTriggerBuiltinOverrides() {
        val code = """
            local function pcall(x)
              return 123
            end
            local function setmetatable(t, mt)
              return "custom"
            end
            local table = {
              remove = function(_) return true end,
              unpack = function(_) return 99 end
            }

            local p = pcall(function() return "ignored" end)
            local s = setmetatable({}, { __index = { a = 1 } })
            local r = table.remove({})
            local u = table.unpack({})
            return p, s, r, u
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertNumberish(typeAtIdentifier(chunk, model, "p"), "Shadowed local pcall must return 123")
        assertStringish(typeAtIdentifier(chunk, model, "s"), "Shadowed local setmetatable must return 'custom'")
        assertBooleanish(typeAtIdentifier(chunk, model, "r"), "Shadowed local table.remove must return true")
        assertNumberish(typeAtIdentifier(chunk, model, "u"), "Shadowed local table.unpack must return 99")
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun luaHarness(vararg files: Pair<String, String>): WorkspaceSemanticHarness =
        WorkspaceSemanticHarness.build(
            *files,
            standardLibraryOverlayVersion = LuaVersion.LUA_5_3,
            engine = JvmWorkspaceEngine(
                workspaceParserFactory = { LuaParser(luaVersion = LuaVersion.LUA_5_3, errorRecovery = false) }
            )
        )

    private fun analyzeLua(code: String): Pair<ChunkNode, SemanticModel> {
        val parser = LuaParser(luaVersion = LuaVersion.LUA_5_3, errorRecovery = false)
        val chunk = parser.parse(code)
        val result = SemanticPipeline().analyze(chunk)
        return chunk to result.model
    }

    private fun hoverType(harness: WorkspaceSemanticHarness, file: String, needle: String, occurrence: Int = 1): String {
        val pos = harness.positionOf(file, needle, occurrence)
        val hover = assertNotNull(
            harness.queries.hover(harness.path(file), pos),
            "Expected hover at '$needle' (occurrence $occurrence) in $file"
        )
        return hover.typeInfo?.displayName ?: hover.symbol?.type?.displayName ?: "unknown"
    }

    private fun completionLabelsAfter(
        harness: WorkspaceSemanticHarness,
        file: String,
        prefix: String,
        occurrence: Int = 1
    ): List<String> {
        val content = harness.files.getValue(harness.path(file))
        val pos = positionAfter(content, prefix, occurrence)
        return harness.queries.completions(harness.path(file), pos).map { it.label }
    }

    private fun positionAfter(source: String, needle: String, occurrence: Int = 1): Position {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            require(idx >= 0) { "Occurrence $occurrence of `$needle` not found" }
            from = idx + 1
        }
        return offsetToPosition(source, idx + needle.length)
    }

    private fun offsetToPosition(source: String, offset: Int): Position {
        var line = 1
        var column = 1
        for (i in 0 until offset.coerceAtMost(source.length)) {
            if (source[i] == '\n') {
                line++
                column = 1
            } else {
                column++
            }
        }
        return Position(line, column)
    }

    private fun typeAtIdentifier(chunk: ChunkNode, model: SemanticModel, name: String, occurrence: Int = 1): String {
        val ids = collectIdentifiers(chunk, name)
        assertTrue(ids.size >= occurrence, "Expected at least $occurrence occurrence(s) of '$name', found ${ids.size}")
        val typeInfo = model.getTypeAt(ids[occurrence - 1])
        return typeInfo?.displayName ?: "unknown"
    }

    private fun collectIdentifiers(chunk: ChunkNode, name: String): List<Identifier> {
        val out = mutableListOf<Identifier>()
        object : ASTVisitor<Unit> {
            override fun visitIdentifier(node: Identifier, value: Unit) {
                if (node.name == name) out += node
                super<ASTVisitor>.visitIdentifier(node, value)
            }

            override fun visitAttributeIdentifier(identifier: AttributeIdentifier, value: Unit) {
                if (identifier.name == name) out += identifier
            }
        }.visitChunkNode(chunk, Unit)
        return out
    }

    private fun assertNumberish(display: String, message: String) {
        val ok = display == "number" || display == "integer" || display.toDoubleOrNull() != null
        assertTrue(ok, "$message (got '$display')")
    }

    private fun assertStringish(display: String, message: String) {
        val ok = display == "string" || (display.startsWith("\"") && display.endsWith("\""))
        assertTrue(ok, "$message (got '$display')")
    }

    private fun assertBooleanish(display: String, message: String) {
        val ok = display == "boolean" || display == "true" || display == "false"
        assertTrue(ok, "$message (got '$display')")
    }
}
