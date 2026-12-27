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
import io.github.dingyi222666.luaparser.semantic.binder.BinderPass
import io.github.dingyi222666.luaparser.semantic.checker.CallChecker
import io.github.dingyi222666.luaparser.semantic.checker.CallFailureReason
import io.github.dingyi222666.luaparser.semantic.checker.ExpressionTypeEvaluator
import io.github.dingyi222666.luaparser.semantic.comments.CommentAttachPass
import io.github.dingyi222666.luaparser.semantic.model.SemanticModel
import io.github.dingyi222666.luaparser.semantic.types.model.MultiReturnType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.TableType
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeResolver
import semantic.support.WorkspaceSemanticHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 8 TDD suite locking:
 * 1. Lua 5.4 `<const>` & `<close>` variable reassignment diagnostics (`checker.assignment.const`)
 *    and diagnostic suppression compatibility.
 * 2. Callable tables & metatable `__call` support (expression/statement `setmetatable`,
 *    Penlight / middleclass / classic OOP classes, EmmyLua `@class` `@overload` & `__call`).
 * 3. Stdlib `select('#', ...)` / `select(n, ...)` and multi-return destructuring without
 *    leaking raw `MultiReturnType` onto single variables.
 */
class Lua54ConstMetatableCallAndSelectTddTest {

    // =========================================================================
    // 1. Lua 5.4 <const> & <close> Assignment Checking
    // =========================================================================

    @Test
    fun constAndCloseVariableReassignmentEmitsCheckerAssignmentConstError() {
        val code = """
            local x <const> = 1
            x = 2

            local function open()
              return {}
            end
            local handle <close> = open()
            handle = nil

            return x, handle
        """.trimIndent()

        val (_, model) = analyzeLua(code, LuaVersion.LUA_5_4)
        val constDiags = model.getDiagnostics().filter { it.code == "checker.assignment.const" }

        assertEquals(2, constDiags.size, "Expected 2 const/close reassignment errors; got $constDiags")
        assertEquals(DiagnosticSeverity.ERROR, constDiags[0].severity)
        assertEquals("Cannot reassign <const> variable 'x'", constDiags[0].message)
        assertEquals(2, constDiags[0].range?.start?.line)

        assertEquals(DiagnosticSeverity.ERROR, constDiags[1].severity)
        assertEquals("Cannot reassign <close> variable 'handle'", constDiags[1].message)
        assertEquals(8, constDiags[1].range?.start?.line)
    }

    @Test
    fun multiTargetAssignmentFlagsOnlyConstAndCloseVariables() {
        val code = """
            local function acquire()
              return {}
            end
            local a <const>, b <close>, c = 1, acquire(), 3
            a, b, c = 10, nil, 30
            return a, b, c
        """.trimIndent()

        val (_, model) = analyzeLua(code, LuaVersion.LUA_5_4)
        val constDiags = model.getDiagnostics().filter { it.code == "checker.assignment.const" }

        assertEquals(2, constDiags.size, "Expected diagnostics only for a and b; got $constDiags")
        assertTrue(constDiags.any { it.message == "Cannot reassign <const> variable 'a'" })
        assertTrue(constDiags.any { it.message == "Cannot reassign <close> variable 'b'" })
        assertTrue(constDiags.none { it.message.contains("'c'") })
    }

    @Test
    fun mutatingFieldOrIndexOfConstTableEmitsZeroDiagnostics() {
        val code = """
            local t <const> = { a = 0 }
            t.a = 1
            t[1] = 2
            t.nested = { k = "v" }
            t.nested.k = "updated"
            return t
        """.trimIndent()

        val (_, model) = analyzeLua(code, LuaVersion.LUA_5_4)
        val diags = model.getDiagnostics()
        assertTrue(
            diags.none { it.code == "checker.assignment.const" },
            "Mutating fields/indices of a <const> table is legal in Lua 5.4; got $diags"
        )
        assertTrue(
            diags.none { it.severity == DiagnosticSeverity.ERROR },
            "Expected zero error diagnostics; got $diags"
        )
    }

    @Test
    fun innerShadowingAllowsReassignmentWhileClosureWriteFlagsOuterConst() {
        val code = """
            local x <const> = 1
            do
              local x = 2
              x = 3
              local _ = x
            end

            local outer <const> = 10
            local function mutate()
              outer = 20
            end
            mutate()
            return x, outer
        """.trimIndent()

        val (_, model) = analyzeLua(code, LuaVersion.LUA_5_4)
        val constDiags = model.getDiagnostics().filter { it.code == "checker.assignment.const" }

        assertEquals(1, constDiags.size, "Only closure write to outer <const> should error; got $constDiags")
        assertEquals("Cannot reassign <const> variable 'outer'", constDiags.single().message)
    }

    @Test
    fun diagnosticSuppressionSilencesCheckerAssignmentConst() {
        val code = """
            local x <const> = 1
            ---@diagnostic disable-next-line: checker.assignment.const
            x = 2
            return x
        """.trimIndent()

        val (_, model) = analyzeLua(code, LuaVersion.LUA_5_4)
        val constDiags = model.getDiagnostics().filter { it.code == "checker.assignment.const" }

        assertTrue(constDiags.isEmpty(), "disable-next-line must suppress checker.assignment.const; got $constDiags")
    }

    // =========================================================================
    // 2. Callable Tables & Metatable __call Support
    // =========================================================================

    @Test
    fun setmetatableExpressionFormWithCallInfersReturnAndSkipsImplicitSelf() {
        val code = """
            local Greeter = setmetatable({}, {
              __call = function(self, name)
                return "hi " .. name
              end
            })
            local msg = Greeter("lua")
            local ok, pcallMsg = pcall(Greeter, "world")
            return Greeter, msg, ok, pcallMsg
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertEquals("string", hoverType(harness, "main.lua", "msg"), "Greeter('lua') must infer string")
        assertEquals("boolean", hoverType(harness, "main.lua", "ok"))
        assertEquals("string", hoverType(harness, "main.lua", "pcallMsg"), "pcall(Greeter, 'world') must infer string")

        // Verify CallChecker directly: 1 arg matches, 0 args rejected, plain table stays NON_CALLABLE.
        val chunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(code)
        val binder = TypeResolver().resolve(BinderPass().bind(chunk, CommentAttachPass().attach(chunk)))
        val evaluator = ExpressionTypeEvaluator(binder)
        val callChecker = CallChecker(binder)
        val scopeId = binder.scopeGraph.rootScope.id
        val greeterId = collectIdentifiers(chunk, "Greeter").last()
        val greeterType = evaluator.evaluate(greeterId)

        val okCall = callChecker.checkCall(greeterType, listOf(PrimitiveType.STRING), scopeId)
        assertTrue(okCall.isSuccess, "Expected Greeter('lua') to succeed; got $okCall")
        assertEquals(PrimitiveType.STRING, okCall.returnType)

        val missingArgCall = callChecker.checkCall(greeterType, emptyList(), scopeId)
        assertEquals(CallFailureReason.NO_MATCHING_SIGNATURE, missingArgCall.failureReason)

        val plainTableCall = callChecker.checkCall(TableType(), emptyList(), scopeId)
        assertEquals(CallFailureReason.NON_CALLABLE, plainTableCall.failureReason)
    }

    @Test
    fun callableClassStatementSetmetatableDelegatesToClsNewWithoutMakingInstancesCallable() {
        val code = """
            local Class = {}
            Class.__index = Class

            function Class:new(name)
              return setmetatable({ name = name }, self)
            end

            function Class:greet()
              return "hello " .. self.name
            end

            setmetatable(Class, {
              __call = function(cls, name)
                return cls:new(name)
              end
            })

            local obj = Class("a")
            local objName = obj.name
            local objGreet = obj:greet()
            return Class, obj, objName, objGreet
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertEquals("string", hoverType(harness, "main.lua", "objName"), "obj.name must infer string")
        assertEquals("string", hoverType(harness, "main.lua", "objGreet"), "obj:greet() must infer string")

        val dotLabels = completionLabelsAfter(harness, "main.lua", "obj.")
        assertTrue(
            listOf("name", "greet", "new").all { it in dotLabels },
            "Expected instance fields and class methods on obj.; got $dotLabels"
        )
        assertFalse("__call" in dotLabels, "Instance obj must not inherit Class metatable __call; got $dotLabels")

        // Verify obj itself is NOT callable while Class IS callable.
        val chunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(code)
        val binder = TypeResolver().resolve(BinderPass().bind(chunk, CommentAttachPass().attach(chunk)))
        val evaluator = ExpressionTypeEvaluator(binder)
        val callChecker = CallChecker(binder)
        val scopeId = binder.scopeGraph.rootScope.id
        val classType = evaluator.evaluate(collectIdentifiers(chunk, "Class").last())
        val objType = evaluator.evaluate(collectIdentifiers(chunk, "obj").last())

        assertTrue(callChecker.resolveCallable(classType, scopeId).isSuccess, "Class must be callable")
        assertEquals(
            CallFailureReason.NON_CALLABLE,
            callChecker.resolveCallable(objType, scopeId).failureReason,
            "Instance obj must remain NON_CALLABLE"
        )

        val errors = harness.queries.diagnostics(harness.path("main.lua"))
            .filter { it.severity == DiagnosticSeverity.ERROR }
        assertTrue(errors.isEmpty(), "Expected 0 error diagnostics; got $errors")
    }

    @Test
    fun penlightMiddleclassAndClassicCallableClassPatternsInferInstancesCleanly() {
        val code = """
            -- Penlight-style shared class metatable with mt.__call
            local classMt = {}
            classMt.__call = function(class_tbl, ...)
              local obj = setmetatable({}, class_tbl)
              return obj
            end
            local Person = setmetatable({}, classMt)
            Person.__index = Person
            function Person:speak()
              return "hi"
            end
            local p = Person("alice")
            local pSpeak = p:speak()

            -- middleclass-style __call forwarding varargs to cls:new(...)
            local Account = {}
            Account.__index = Account
            function Account:new(balance, owner)
              return setmetatable({ balance = balance, owner = owner }, self)
            end
            function Account:getOwner()
              return self.owner
            end
            setmetatable(Account, {
              __call = function(cls, ...)
                return cls:new(...)
              end
            })
            local acc = Account(100, "bob")
            local accBal = acc.balance
            local accOwner = acc:getOwner()

            -- classic-style Object:__call inherited by subclass via metatable
            local Object = {}
            Object.__index = Object
            function Object:__call(label)
              return setmetatable({ label = label }, self)
            end
            local Sub = setmetatable({}, Object)
            Sub.__index = Sub
            function Sub:tag()
              return self.label
            end
            local subInst = Sub("tag1")
            local subLabel = subInst.label
            local subTag = subInst:tag()

            return pSpeak, accBal, accOwner, subLabel, subTag
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertStringish(hoverType(harness, "main.lua", "pSpeak"), "Penlight Person('alice'):speak() must infer string")
        assertNumberish(hoverType(harness, "main.lua", "accBal"), "middleclass Account(100, 'bob').balance must infer number")
        assertStringish(hoverType(harness, "main.lua", "accOwner"), "middleclass Account(100, 'bob'):getOwner() must infer string")
        assertStringish(hoverType(harness, "main.lua", "subLabel"), "classic Sub('tag1').label must infer string")
        assertStringish(hoverType(harness, "main.lua", "subTag"), "classic Sub('tag1'):tag() must infer string")
    }

    @Test
    fun emmyLuaClassOverloadAndCallFieldAndDirectTableCallWorkAndCyclesTerminate() {
        val code = """
            ---@class Callable
            ---@overload fun(x: string): integer
            ---@overload fun(x: number): string
            local Callable = {}

            local r1 = Callable("hello")
            local r2 = Callable(42)

            ---@type Callable
            local aliasCallable
            local r3 = aliasCallable("world")

            ---@class FieldCallable
            ---@field __call fun(self: FieldCallable, flag: boolean): string
            ---@type FieldCallable
            local fc
            local r4 = fc(true)

            local directTable = {
              __call = function(self, n)
                return n + 1
              end
            }
            local r5 = directTable(9)

            -- Self-referential __call cycle must terminate cleanly without StackOverflowError
            local cycle
            cycle = setmetatable({}, { __call = cycle })
            local r6 = cycle(1)

            return r1, r2, r3, r4, r5, r6
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertEquals("number", hoverType(harness, "main.lua", "r1"), "Callable('hello') must resolve @overload -> number")
        assertEquals("string", hoverType(harness, "main.lua", "r2"), "Callable(42) must resolve second @overload -> string")
        assertEquals("number", hoverType(harness, "main.lua", "r3"), "@type Callable call must resolve -> number")
        assertEquals("string", hoverType(harness, "main.lua", "r4"), "@field __call must strip self and return string")
        assertNumberish(hoverType(harness, "main.lua", "r5"), "Table with direct __call must strip self and return number")

        // Verify non-matching call on @class Callable returns NO_MATCHING_SIGNATURE.
        val chunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(code)
        val binder = TypeResolver().resolve(BinderPass().bind(chunk, CommentAttachPass().attach(chunk)))
        val evaluator = ExpressionTypeEvaluator(binder)
        val callChecker = CallChecker(binder)
        val scopeId = binder.scopeGraph.rootScope.id
        val callableType = evaluator.evaluate(collectIdentifiers(chunk, "aliasCallable").last())
        val badArg = callChecker.checkCall(callableType, listOf(PrimitiveType.BOOLEAN), scopeId)
        assertEquals(CallFailureReason.NO_MATCHING_SIGNATURE, badArg.failureReason)
    }

    @Test
    fun callableLuaModuleWithSetmetatablePreservesCallAcrossRequire() {
        val harness = luaHarness(
            "greeter.lua" to """
                local M = {}
                function M.version()
                  return 1
                end
                return M
            """.trimIndent(),
            "main.lua" to """
                local G = require("greeter")
                setmetatable(G, {
                  __call = function(self, name)
                    return "hello " .. name
                  end
                })
                local v = G.version()
                local msg = G("androlua")
                return v, msg
            """.trimIndent()
        )

        assertNumberish(hoverType(harness, "main.lua", "v"), "Module member G.version() must stay intact")
        assertEquals("string", hoverType(harness, "main.lua", "msg"), "setmetatable(G, {__call=...}) on ModuleType must be callable")
    }

    // =========================================================================
    // 3. Stdlib select('#', ...) & select(n, ...) + Multi-Return Destructuring
    // =========================================================================

    @Test
    fun selectHashAndStaticPositiveNegativeIndexSlicingWork() {
        val code = """
            ---@return string, integer, boolean
            local function triple()
              return "a", 42, true
            end

            local count = select('#', "a", 42, true)
            local s2a, s2b = select(2, "a", 42, true)
            local s3 = select(3, "a", 42, true)
            local neg1 = select(-1, "a", 42, true)
            local neg2a, neg2b = select(-2, "a", 42, true)
            local fromMulti1, fromMulti2 = select(2, triple())
            local fromPcall1, fromPcall2, fromPcall3 = select(2, pcall(triple))

            return count, s2a, s2b, s3, neg1, neg2a, neg2b, fromMulti1, fromMulti2,
                fromPcall1, fromPcall2, fromPcall3
        """.trimIndent()

        val harness = luaHarness("main.lua" to code)
        assertEquals("number", hoverType(harness, "main.lua", "count"), "select('#', ...) must infer number")
        assertNumberish(hoverType(harness, "main.lua", "s2a"), "select(2, 'a', 42, true) slot 1 must be 42/number")
        assertBooleanish(hoverType(harness, "main.lua", "s2b"), "select(2, 'a', 42, true) slot 2 must be true/boolean")
        assertBooleanish(hoverType(harness, "main.lua", "s3"), "select(3, 'a', 42, true) must be true/boolean")
        assertBooleanish(hoverType(harness, "main.lua", "neg1"), "select(-1, ...) must be true/boolean")
        assertNumberish(hoverType(harness, "main.lua", "neg2a"), "select(-2, ...) slot 1 must be 42/number")
        assertBooleanish(hoverType(harness, "main.lua", "neg2b"), "select(-2, ...) slot 2 must be true/boolean")
        assertEquals("number", hoverType(harness, "main.lua", "fromMulti1"), "select(2, triple()) slot 1 must be number")
        assertEquals("boolean", hoverType(harness, "main.lua", "fromMulti2"), "select(2, triple()) slot 2 must be boolean")
        assertEquals("string", hoverType(harness, "main.lua", "fromPcall1"), "select(2, pcall(triple)) slot 1 must be string")
        assertEquals("number", hoverType(harness, "main.lua", "fromPcall2"), "select(2, pcall(triple)) slot 2 must be number")
        assertEquals("boolean", hoverType(harness, "main.lua", "fromPcall3"), "select(2, pcall(triple)) slot 3 must be boolean")
    }

    @Test
    fun shadowedLocalSelectDoesNotTriggerBuiltinOverride() {
        val code = """
            local function select(k, ...)
              return "custom"
            end
            local res = select('#', 1, 2, 3)
            return res
        """.trimIndent()

        val (chunk, model) = analyzeLua(code, LuaVersion.LUA_5_4)
        assertStringish(typeAtIdentifier(chunk, model, "res"), "Shadowed local select must return 'custom'")
    }

    @Test
    fun multiReturnAssignmentDestructuringNeverLeaksMultiReturnType() {
        val code = """
            ---@type fun(): (string, integer)
            local pairFn

            ---@return string|nil, string
            local function maybeOpen()
              return "ok", "err"
            end

            ---@type [string, integer]
            local tuple = { "x", 7 }

            local a, b = pairFn()
            local single = pairFn()

            local ra, rb
            ra, rb = pairFn()

            ga, gb = pairFn()

            local pok, p1, p2 = pcall(pairFn)
            local u1, u2 = table.unpack(tuple)
            local sel1, sel2 = select(1, "hello", 99)
            local selSingle = select(2, "hello", 99, true)

            local holder = { first = pairFn() }
            local holderFirst = holder.first
            local defaulted = maybeOpen() or "fallback"
            local asserted = assert(maybeOpen())

            return a, b, single, ra, rb, ga, gb, pok, p1, p2, u1, u2, sel1, sel2, selSingle,
                holderFirst, defaulted, asserted
        """.trimIndent()

        val chunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(code)
        val binder = TypeResolver().resolve(BinderPass().bind(chunk, CommentAttachPass().attach(chunk)))
        val evaluator = ExpressionTypeEvaluator(binder)

        fun evalLast(name: String) = evaluator.evaluate(collectIdentifiers(chunk, name).last())

        val singleVarNames = listOf(
            "a", "b", "single", "ra", "rb", "ga", "gb", "pok", "p1", "p2",
            "u1", "u2", "sel1", "sel2", "selSingle", "holderFirst", "defaulted", "asserted"
        )
        for (name in singleVarNames) {
            val type = evalLast(name)
            assertFalse(
                type is MultiReturnType,
                "Single variable '$name' must NEVER receive raw MultiReturnType; got ${type.displayName}"
            )
        }

        assertEquals(PrimitiveType.STRING, evalLast("a"))
        assertEquals(PrimitiveType.NUMBER, evalLast("b"))
        assertEquals(PrimitiveType.STRING, evalLast("single"))
        assertEquals(PrimitiveType.STRING, evalLast("ra"))
        assertEquals(PrimitiveType.NUMBER, evalLast("rb"))
        assertEquals(PrimitiveType.STRING, evalLast("ga"))
        assertEquals(PrimitiveType.NUMBER, evalLast("gb"))
        assertEquals(PrimitiveType.BOOLEAN, evalLast("pok"))
        assertEquals(PrimitiveType.STRING, evalLast("p1"))
        assertEquals(PrimitiveType.NUMBER, evalLast("p2"))
        assertEquals(PrimitiveType.STRING, evalLast("u1"))
        assertEquals(PrimitiveType.NUMBER, evalLast("u2"))
        assertStringish(evalLast("sel1").displayName, "sel1 must be string-ish")
        assertNumberish(evalLast("sel2").displayName, "sel2 must be number-ish")
        assertNumberish(evalLast("selSingle").displayName, "selSingle must unpack slot 0 of select(2, ...)")
        assertEquals(PrimitiveType.STRING, evalLast("holderFirst"))
        assertStringish(evalLast("defaulted").displayName, "maybeOpen() or 'fallback' must unpack and narrow to string")
        assertEquals(PrimitiveType.STRING, evalLast("asserted"))
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun luaHarness(vararg files: Pair<String, String>): WorkspaceSemanticHarness =
        WorkspaceSemanticHarness.build(
            *files,
            standardLibraryOverlayVersion = LuaVersion.LUA_5_4,
            engine = JvmWorkspaceEngine(
                workspaceParserFactory = { LuaParser(luaVersion = LuaVersion.LUA_5_4, errorRecovery = false) }
            )
        )

    private fun analyzeLua(code: String, version: LuaVersion = LuaVersion.LUA_5_4): Pair<ChunkNode, SemanticModel> {
        val parser = LuaParser(luaVersion = version, errorRecovery = false)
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
        return model.getTypeAt(ids[occurrence - 1])?.displayName ?: "unknown"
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
