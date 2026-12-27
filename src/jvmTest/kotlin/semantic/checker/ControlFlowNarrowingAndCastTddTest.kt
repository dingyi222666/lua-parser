package semantic.checker

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.AttributeIdentifier
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.semantic.model.SemanticModel
import org.junit.Assume
import semantic.support.WorkspaceSemanticHarness
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 6 TDD suite locking control-flow narrowing, EmmyLua `---@cast`, `luajava.instanceof`,
 * `assert(...)` / early-return guards, and generic `for` iterator loop variable typing.
 */
class ControlFlowNarrowingAndCastTddTest {

    // =========================================================================
    // 1. EmmyLua ---@cast (replace / +add / +? / -nil / -? / -type / Java class)
    // =========================================================================

    @Test
    fun castReplaceAddRemoveAndNullableModifiersWorkInEnclosingBlockOnly() {
        val code = """
            ---@param x string|boolean|nil
            local function demo(x)
              local beforeCast = x
              ---@cast x -?
              local withoutNil = x
              ---@cast x -boolean
              local onlyString = x
              ---@cast x +number
              local strOrNum = x
              ---@cast x +?
              local nullableAgain = x
              ---@cast x table
              local replaced = x
              return beforeCast, withoutNil, onlyString, strOrNum, nullableAgain, replaced
            end
            return demo
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "beforeCast", occurrence = 1, expected = "string | boolean | nil")
        assertTypeAtIdentifier(chunk, model, "withoutNil", occurrence = 1, expected = "string | boolean")
        assertTypeAtIdentifier(chunk, model, "onlyString", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "strOrNum", occurrence = 1, expected = "string | number")
        assertTypeAtIdentifier(chunk, model, "nullableAgain", occurrence = 1, expected = "string | number | nil")
        assertTypeAtIdentifier(chunk, model, "replaced", occurrence = 1, expected = "table")
    }

    @Test
    fun castDoesNotLeakOutsideIfBlockAndInvalidatesOnReassignment() {
        val code = """
            ---@param x string|nil
            ---@param cond boolean
            local function checkScope(x, cond)
              if cond then
                ---@cast x -nil
                local narrowed = x
                x = nil
                local afterReassign = x
                return narrowed, afterReassign
              end
              local outside = x
              return outside
            end
            return checkScope
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "narrowed", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "afterReassign", occurrence = 1, expected = "string | nil")
        assertTypeAtIdentifier(chunk, model, "outside", occurrence = 1, expected = "string | nil")
    }

    @Test
    fun castToImportedAndroidJavaClassProvidesCompletionsAndZeroDiagnostics() {
        val harness = androidHarness(
            "main.lua" to """
                require "import"
                import "android.view.View"
                import "android.widget.TextView"

                ---@param v View
                local function setLabel(v)
                  ---@cast v TextView
                  v.setText("hello")
                  return v.getText()
                end
                return setLabel
            """.trimIndent()
        )

        val completions = completionLabelsAfter(harness, "main.lua", "v.")
        assertTrue(
            listOf("setText", "getText", "setTextSize").all { it in completions },
            "Expected TextView completions after `---@cast v TextView`; got: $completions"
        )
        val memberDiags = harness.queries.diagnostics(harness.path("main.lua"))
            .filter { it.code == "checker.member.missing" }
        assertTrue(memberDiags.isEmpty(), "Expected 0 missing-member diagnostics after @cast; got: $memberDiags")
    }

    // =========================================================================
    // 2. Control-Flow Narrowing (if / elseif / else / while / and / or)
    // =========================================================================

    @Test
    fun ifTruthyAndNonNilAndElseBranchesNarrowAndNeverLeak() {
        val code = """
            ---@param a string|false|nil
            ---@param b string|nil
            ---@param c string|nil
            ---@return string
            local function narrowChecks(a, b, c)
              if a then
                local aTrue = a
              end
              local aAfter = a

              if a ~= nil then
                local aNonNil = a
              end

              if nil ~= b then
                local bNonNil = b
                return bNonNil
              end
              local bAfterEarlyReturn = b

              if c == nil then
                local cNil = c
              else
                local cElse = c
                return cElse
              end

              return ""
            end
            return narrowChecks
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "aTrue", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "aAfter", occurrence = 1, expected = "string | false | nil")
        assertTypeAtIdentifier(chunk, model, "aNonNil", occurrence = 1, expected = "string | false")
        assertTypeAtIdentifier(chunk, model, "bNonNil", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "bAfterEarlyReturn", occurrence = 1, expected = "nil")
        assertTypeAtIdentifier(chunk, model, "cNil", occurrence = 1, expected = "nil")
        assertTypeAtIdentifier(chunk, model, "cElse", occurrence = 1, expected = "string")

        val returnMismatches = model.getDiagnostics().filter { it.code == "checker.function.return.typeMismatch" }
        assertTrue(returnMismatches.isEmpty(), "Expected 0 return mismatch diagnostics; got: $returnMismatches")
    }

    @Test
    fun whileAndShortCircuitLogicalOperatorsNarrowOperands() {
        val code = """
            ---@param x string|nil
            ---@param y string|number
            local function flowOps(x, y)
              while x do
                local inWhile = x
                break
              end
              local afterWhile = x
              local rhsAnd = x and x
              local typeAnd = type(y) == "string" and y
              local orRight = x == nil or x
              return afterWhile, rhsAnd, typeAnd, orRight
            end
            return flowOps
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "inWhile", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "afterWhile", occurrence = 1, expected = "string | nil")
        val xIds = collectIdentifiers(chunk, "x")
        // Occurrences of x: param(0), while x(1), inWhile = x(2), afterWhile = x(3), x and(4), and x(5), x == nil(6), or x(7)
        assertEquals("string", model.getTypeAt(xIds[5])?.displayName, "RHS of `x and x` must narrow to string")
        assertEquals("string", model.getTypeAt(xIds[7])?.displayName, "RHS of `x == nil or x` must narrow to string")
        val yIds = collectIdentifiers(chunk, "y")
        // param(0), type(y)(1), and y(2)
        assertEquals("string", model.getTypeAt(yIds[2])?.displayName, "RHS of `type(y) == 'string' and y` must narrow to string")
    }

    @Test
    fun typeOfBranchingNarrowsTrueBranchAndSubtractsInElseIfAndElse() {
        val code = """
            ---@param v string|number|boolean|table
            local function classify(v)
              if type(v) == "string" then
                local s = v
                return s
              elseif type(v) == "number" then
                local n = v
                return n
              elseif "boolean" == type(v) then
                local b = v
                return b
              else
                local t = v
                return t
              end
            end

            ---@param u string|number
            local function negatedTypeCheck(u)
              if type(u) ~= "string" then
                local numVal = u
                return numVal
              else
                local strVal = u
                return strVal
              end
            end

            ---@param untyped any
            local function narrowAny(untyped)
              if type(untyped) == "function" then
                local fn = untyped
                return fn
              elseif type(untyped) == "userdata" then
                local ud = untyped
                return ud
              elseif type(untyped) == "thread" then
                local th = untyped
                return th
              end
              return nil
            end
            return classify, negatedTypeCheck, narrowAny
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "s", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "n", occurrence = 1, expected = "number")
        assertTypeAtIdentifier(chunk, model, "b", occurrence = 1, expected = "boolean")
        assertTypeAtIdentifier(chunk, model, "t", occurrence = 1, expected = "table")
        assertTypeAtIdentifier(chunk, model, "numVal", occurrence = 1, expected = "number")
        assertTypeAtIdentifier(chunk, model, "strVal", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "fn", occurrence = 1, expected = "function")
        assertTypeAtIdentifier(chunk, model, "ud", occurrence = 1, expected = "userdata")
        assertTypeAtIdentifier(chunk, model, "th", occurrence = 1, expected = "thread")
    }

    @Test
    fun earlyReturnGuardsAndAssertNarrowSubsequentStatements() {
        val code = """
            ---@param x string|nil
            ---@param y number|nil
            ---@return string
            local function guardReturn(x, y)
              if not x or y == nil then
                return ""
              end
              local safeX = x
              local safeY = y
              return safeX
            end

            ---@param v string|number
            ---@return string
            local function guardType(v)
              if type(v) ~= "string" then
                error("expected string")
              end
              local safeStr = v
              return safeStr
            end

            ---@param a string|nil
            ---@param b string|number
            ---@return string
            local function assertGuards(a, b)
              assert(a, "a is required")
              assert(type(b) == "string")
              local fromAssert = assert(a)
              local afterA = a
              local afterB = b
              return afterA
            end
            return guardReturn, guardType, assertGuards
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "safeX", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "safeY", occurrence = 1, expected = "number")
        assertTypeAtIdentifier(chunk, model, "safeStr", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "fromAssert", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "afterA", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "afterB", occurrence = 1, expected = "string")

        val returnMismatches = model.getDiagnostics().filter { it.code == "checker.function.return.typeMismatch" }
        assertTrue(returnMismatches.isEmpty(), "Expected 0 return mismatch diagnostics; got: $returnMismatches")
    }

    @Test
    fun reassignmentAndInnerShadowingInvalidatePriorNarrowing() {
        val code = """
            ---@param x string|nil
            ---@param cond boolean
            local function mutationCheck(x, cond)
              assert(x)
              local beforeMut = x
              if cond then
                x = nil
              end
              local afterIfMut = x
              if x then
                local x ---@type number|nil
                local shadowed = x
                return shadowed
              end
              return beforeMut, afterIfMut
            end
            return mutationCheck
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "beforeMut", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "afterIfMut", occurrence = 1, expected = "string | nil")
        assertTypeAtIdentifier(chunk, model, "shadowed", occurrence = 1, expected = "number | nil")
    }

    // =========================================================================
    // 3. luajava.instanceof Narrowing (if, early-return, assert, no-leak)
    // =========================================================================

    @Test
    fun luajavaInstanceOfNarrowsAndroidViewToTextViewAndDoesNotLeak() {
        val harness = androidHarness(
            "main.lua" to """
                require "import"
                import "android.view.View"
                import "android.widget.TextView"
                local instanceof = luajava.instanceof

                ---@param v View
                local function inspectView(v)
                  if luajava.instanceof(v, TextView) then
                    v.setText("narrowed")
                    local tvRef = v
                  end
                  local stillView = v
                  if not instanceof(v, TextView) then
                    return nil
                  end
                  v.setTextSize(14)
                  return v.getText()
                end
                return inspectView
            """.trimIndent()
        )

        val insideIfCompletions = completionLabelsAfter(harness, "main.lua", "v.", occurrence = 1)
        assertTrue(
            listOf("setText", "getText", "setTextSize").all { it in insideIfCompletions },
            "Expected TextView completions inside `if luajava.instanceof(v, TextView)`; got: $insideIfCompletions"
        )

        val afterGuardCompletions = completionLabelsAfter(harness, "main.lua", "v.", occurrence = 2)
        assertTrue(
            listOf("setText", "getText", "setTextSize").all { it in afterGuardCompletions },
            "Expected TextView completions after `if not instanceof(v, TextView) then return end`; got: $afterGuardCompletions"
        )

        val tvRefHover = hoverAt(harness, "main.lua", "tvRef")
        assertTrue(
            tvRefHover?.contains("TextView") == true,
            "Expected tvRef inside instanceof block to be TextView; got: $tvRefHover"
        )

        val stillViewHover = hoverAt(harness, "main.lua", "stillView")
        assertTrue(
            stillViewHover?.contains("android.view.View") == true && !stillViewHover.contains("TextView"),
            "Expected stillView outside instanceof block to remain View (no leak); got: $stillViewHover"
        )

        val memberDiags = harness.queries.diagnostics(harness.path("main.lua"))
            .filter { it.code == "checker.member.missing" }
        assertTrue(memberDiags.isEmpty(), "Expected 0 missing-member diagnostics; got: $memberDiags")
    }

    // =========================================================================
    // 4. Generic `for` Iterator Loop Variable Typing
    // =========================================================================

    @Test
    fun ipairsPairsGmatchUtf8CodesAndCustomIteratorTypeLoopVariables() {
        val code = """
            ---@class User
            ---@field name string
            ---@field age number

            ---@param users User[]
            ---@param scores table<string, User>
            ---@param text string
            local function iterateAll(users, scores, text)
              for idx, user in ipairs(users) do
                local uIdx = idx
                local uVal = user
                local uName = user.name
              end

              local literals = { "alpha", "beta" }
              for li, lv in ipairs(literals) do
                local litIdx = li
                local litVal = lv
              end

              for key, val in pairs(scores) do
                local mapK = key
                local mapV = val
                local mapAge = val.age
              end

              local cfg = { host = "localhost", path = "/api" }
              for ck, cv in pairs(cfg) do
                local cfgK = ck
                local cfgV = cv
              end

              for word in string.gmatch(text, "%w+") do
                local w = word
              end

              for k, v in text:gmatch("(%w+)=(%w+)") do
                local gk = k
                local gv = v
              end

              for pos, cp in utf8.codes(text) do
                local p = pos
                local c = cp
              end
            end

            ---@return fun(): string|nil
            local function customIter()
              return function() return nil end
            end

            local function useCustom()
              for item in customIter() do
                local gotItem = item
              end
            end
            return iterateAll, useCustom
        """.trimIndent()

        val (chunk, model) = analyzeLua(code)
        assertTypeAtIdentifier(chunk, model, "uIdx", occurrence = 1, expected = "number")
        assertTypeAtIdentifier(chunk, model, "uVal", occurrence = 1, expected = "User")
        assertTypeAtIdentifier(chunk, model, "uName", occurrence = 1, expected = "string")

        assertTypeAtIdentifier(chunk, model, "litIdx", occurrence = 1, expected = "number")
        assertTypeAtIdentifier(chunk, model, "litVal", occurrence = 1, expected = "\"alpha\" | \"beta\"")

        assertTypeAtIdentifier(chunk, model, "mapK", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "mapV", occurrence = 1, expected = "User")
        assertTypeAtIdentifier(chunk, model, "mapAge", occurrence = 1, expected = "number")

        assertTypeAtIdentifier(chunk, model, "cfgK", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "cfgV", occurrence = 1, expected = "\"localhost\" | \"/api\"")

        assertTypeAtIdentifier(chunk, model, "w", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "gk", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "gv", occurrence = 1, expected = "string")
        assertTypeAtIdentifier(chunk, model, "p", occurrence = 1, expected = "number")
        assertTypeAtIdentifier(chunk, model, "c", occurrence = 1, expected = "number")
        assertTypeAtIdentifier(chunk, model, "gotItem", occurrence = 1, expected = "string")
    }

    @Test
    fun luajavaAsTableWithJavaListAndJavaMapTypesIpairsAndPairsIterators() {
        val harness = androidHarness(
            "main.lua" to """
                require "import"
                import "android.widget.TextView"
                import "java.util.List"
                import "java.util.Map"

                ---@param javaList List<TextView>
                ---@param javaMap Map<string, TextView>
                local function iterateJavaContainers(javaList, javaMap)
                  for i, tv in ipairs(luajava.astable(javaList)) do
                    local idxCopy = i
                    tv.setText("item")
                  end

                  for name, tv2 in pairs(luajava.astable(javaMap)) do
                    local keyCopy = name
                    tv2.setText("mapped")
                  end
                end
                return iterateJavaContainers
            """.trimIndent()
        )

        val idxHover = hoverAt(harness, "main.lua", "idxCopy")
        assertEquals("number", idxHover, "Expected integer/number index for ipairs(luajava.astable(javaList))")

        val tvCompletions = completionLabelsAfter(harness, "main.lua", "tv.")
        assertTrue(
            listOf("setText", "getText", "setTextSize").all { it in tvCompletions },
            "Expected TextView completions for `tv` in `ipairs(luajava.astable(javaList))`; got: $tvCompletions"
        )

        val keyHover = hoverAt(harness, "main.lua", "keyCopy")
        assertEquals("string", keyHover, "Expected string key for pairs(luajava.astable(javaMap))")

        val tv2Completions = completionLabelsAfter(harness, "main.lua", "tv2.")
        assertTrue(
            listOf("setText", "getText", "setTextSize").all { it in tv2Completions },
            "Expected TextView completions for `tv2` in `pairs(luajava.astable(javaMap))`; got: $tv2Completions"
        )

        val memberDiags = harness.queries.diagnostics(harness.path("main.lua"))
            .filter { it.code == "checker.member.missing" }
        assertTrue(memberDiags.isEmpty(), "Expected 0 missing-member diagnostics; got: $memberDiags")
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun analyzeLua(code: String): Pair<ChunkNode, SemanticModel> {
        val chunk = LuaParser(LuaVersion.LUA_5_3).parse(code)
        return chunk to SemanticPipeline().analyze(chunk).model
    }

    private fun assertTypeAtIdentifier(
        chunk: ChunkNode,
        model: SemanticModel,
        name: String,
        occurrence: Int,
        expected: String
    ) {
        val ids = collectIdentifiers(chunk, name)
        assertTrue(ids.size >= occurrence, "Identifier '$name' occurrence #$occurrence not found (total=${ids.size})")
        val actual = model.getTypeAt(ids[occurrence - 1])?.displayName
        assertEquals(expected, actual, "Unexpected type for '$name' (occurrence #$occurrence)")
    }

    private fun collectIdentifiers(root: ChunkNode, name: String): List<Identifier> {
        val found = mutableListOf<Identifier>()
        val visitor = object : ASTVisitor<Unit> {
            override fun visitIdentifier(node: Identifier, value: Unit) {
                if (node.name == name) found += node
                super<ASTVisitor>.visitIdentifier(node, value)
            }

            override fun visitAttributeIdentifier(identifier: AttributeIdentifier, value: Unit) {
                if (identifier.name == name) found += identifier
            }
        }
        visitor.visitChunkNode(root, Unit)
        return found
    }

    private fun resolveAndroidJar(): File? {
        File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH).takeIf(File::isFile)?.let { return it }
        val sdkHome = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: return null
        val platforms = File(sdkHome, "platforms")
        if (!platforms.isDirectory) return null
        File(platforms, "android-35/android.jar").takeIf(File::isFile)?.let { return it }
        return platforms.listFiles()
            ?.filter(File::isDirectory)
            ?.sortedByDescending { it.name }
            ?.map { File(it, "android.jar") }
            ?.firstOrNull(File::isFile)
    }

    private fun androidHarness(vararg files: Pair<String, String>): WorkspaceSemanticHarness {
        val jar = resolveAndroidJar()
        Assume.assumeTrue("Android SDK android.jar required for Android interop assertions", jar != null)
        return WorkspaceSemanticHarness.build(
            *files,
            metadata = mapOf(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY to jar!!.path),
            engine = JvmWorkspaceEngine()
        )
    }

    private fun hoverAt(
        harness: WorkspaceSemanticHarness,
        path: String,
        needle: String,
        occurrence: Int = 1
    ): String? = harness.queries.hover(
        harness.path(path),
        harness.positionOf(path, needle, occurrence)
    )?.typeInfo?.displayName

    private fun completionLabelsAfter(
        harness: WorkspaceSemanticHarness,
        path: String,
        needle: String,
        occurrence: Int = 1
    ): List<String> {
        val content = harness.files.getValue(harness.path(path))
        val pos = positionAfter(content, needle, occurrence)
        return harness.queries.completions(harness.path(path), pos).map { it.label }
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
}
