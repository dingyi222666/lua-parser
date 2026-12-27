package lsp

import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for the "hover everywhere shows function" bug:
 * hovering on whitespace, blank lines, indentation, comments, keywords, or
 * punctuation inside functions, tables, calls, or multiline member chains must
 * return null instead of leaking the enclosing FunctionDeclaration/BlockNode/
 * TableConstructorExpression/CallExpression/MemberExpression or overlay builtin.
 */
class LspHoverNonSymbolPositionsTddTest {

    @Test
    fun hover_inside_annotated_and_unannotated_named_functions_returns_null_on_non_symbols() {
        val source = """
            ---@param x number
            ---@param label string
            ---@return string
            local function formatValue(x, label)

                local prefix = label
                -- plain comment inside function
                if x > 0 then
                    return prefix
                else
                    return ""
                end

            end

            function refresh(t)

                for i = 1, 3 do
                    local v = t
                end

            end
        """.trimIndent()
        val (service, uri) = openDocument("workspace/hover-named-fn.lua", source)

        // Keywords, punctuation, indentation, blank lines, comments, and EOL inside formatValue
        assertNull(hoverAt(service, uri, 3, 0), "local keyword")
        assertNull(hoverAt(service, uri, 3, 6), "function keyword")
        assertNull(hoverAt(service, uri, 3, 26), "'(' in parameter list")
        assertNull(hoverAt(service, uri, 3, 28), "',' in parameter list")
        assertNull(hoverAt(service, uri, 3, 35), "')' in parameter list")
        assertNull(hoverAt(service, uri, 4, 0), "blank line inside annotated function body")
        assertNull(hoverAt(service, uri, 5, 0), "leading indentation inside function body")
        assertNull(hoverAt(service, uri, 5, 4), "local keyword inside body")
        assertNull(hoverAt(service, uri, 5, 17), "'=' operator")
        assertNull(hoverAt(service, uri, 6, 4), "plain comment inside function body")
        assertNull(hoverAt(service, uri, 7, 4), "if keyword")
        assertNull(hoverAt(service, uri, 7, 9), "'>' operator")
        assertNull(hoverAt(service, uri, 7, 13), "then keyword")
        assertNull(hoverAt(service, uri, 8, 8), "return keyword")
        assertNull(hoverAt(service, uri, 9, 4), "else keyword")
        assertNull(hoverAt(service, uri, 10, 15), "plain string literal")
        assertNull(hoverAt(service, uri, 11, 4), "if end keyword")
        assertNull(hoverAt(service, uri, 12, 0), "trailing blank line inside function body")
        assertNull(hoverAt(service, uri, 13, 0), "function end keyword")

        // Same for unannotated global function refresh(t)
        assertNull(hoverAt(service, uri, 15, 0), "function keyword of refresh")
        assertNull(hoverAt(service, uri, 15, 16), "'(' of refresh")
        assertNull(hoverAt(service, uri, 16, 0), "blank line inside refresh")
        assertNull(hoverAt(service, uri, 17, 4), "for keyword")
        assertNull(hoverAt(service, uri, 17, 16), "do keyword")
        assertNull(hoverAt(service, uri, 20, 0), "blank line before end of refresh")
        assertNull(hoverAt(service, uri, 21, 0), "end of refresh")

        // Real symbols still hover accurately
        val formatHover = assertNotNull(hoverAt(service, uri, 3, 15), "function name formatValue")
        assertTrue(formatHover.contains("formatValue") && formatHover.contains("string"), formatHover)

        val paramHover = assertNotNull(hoverAt(service, uri, 3, 27), "parameter x")
        assertTrue(paramHover.contains("x") && paramHover.contains("number"), paramHover)

        val prefixHover = assertNotNull(hoverAt(service, uri, 8, 15), "return prefix")
        assertTrue(prefixHover.contains("prefix") && prefixHover.contains("string"), prefixHover)

        val refreshHover = assertNotNull(hoverAt(service, uri, 15, 9), "function name refresh")
        assertTrue(refreshHover.contains("refresh"), refreshHover)
    }

    @Test
    fun hover_inside_anonymous_functions_callbacks_tables_and_chains_returns_null_on_non_symbols() {
        val source = """
            local M = {
                count = 1,

            }

            ---@param n number
            ---@return number
            M.double = function(n)

                return n * 2

            end

            local function apply(fn)
                return fn(1)
            end

            local out = apply(function(a)

                return a

            end)

            ---@class Chain
            ---@field step fun(self: Chain): Chain
            ---@field done fun(self: Chain): number
            ---@type Chain
            local chain = {}

            local res = chain
                :step()

                :done()
        """.trimIndent()
        val (service, uri) = openDocument("workspace/hover-compounds.lua", source)

        // Table constructor punctuation, whitespace, blank lines, literals
        assertNull(hoverAt(service, uri, 0, 10), "'{' of table")
        assertNull(hoverAt(service, uri, 1, 0), "indentation inside table")
        assertNull(hoverAt(service, uri, 1, 10), "'=' inside table")
        assertNull(hoverAt(service, uri, 1, 12), "number literal inside table")
        assertNull(hoverAt(service, uri, 1, 13), "',' inside table")
        assertNull(hoverAt(service, uri, 2, 0), "blank line inside table")
        assertNull(hoverAt(service, uri, 3, 0), "'}' of table")

        // Assigned anonymous function
        assertNull(hoverAt(service, uri, 7, 1), "'.' on M.double")
        assertNull(hoverAt(service, uri, 7, 9), "'=' before anonymous function")
        assertNull(hoverAt(service, uri, 7, 11), "function keyword of anonymous function")
        assertNull(hoverAt(service, uri, 7, 19), "'(' of anonymous function")
        assertNull(hoverAt(service, uri, 7, 21), "')' of anonymous function")
        assertNull(hoverAt(service, uri, 8, 0), "blank line inside anonymous function")
        assertNull(hoverAt(service, uri, 9, 0), "indentation inside anonymous function")
        assertNull(hoverAt(service, uri, 9, 13), "'*' operator")
        assertNull(hoverAt(service, uri, 10, 0), "blank line before end of anonymous function")
        assertNull(hoverAt(service, uri, 11, 0), "end of anonymous function")

        // Callback anonymous function inside call expression
        assertNull(hoverAt(service, uri, 17, 17), "'(' of apply call")
        assertNull(hoverAt(service, uri, 17, 18), "function keyword of callback")
        assertNull(hoverAt(service, uri, 18, 0), "blank line inside callback")
        assertNull(hoverAt(service, uri, 20, 0), "blank line before end of callback")
        assertNull(hoverAt(service, uri, 21, 0), "end of callback")
        assertNull(hoverAt(service, uri, 21, 3), "')' of apply call")

        // Multiline member chain: blank lines, indentation, ':', '(', ')' must not leak member hover
        assertNull(hoverAt(service, uri, 30, 0), "leading indentation before :step()")
        assertNull(hoverAt(service, uri, 30, 4), "':' before step")
        assertNull(hoverAt(service, uri, 30, 9), "'(' of :step()")
        assertNull(hoverAt(service, uri, 30, 10), "')' of :step()")
        assertNull(hoverAt(service, uri, 30, 11), "EOL after :step() before :done()")
        assertNull(hoverAt(service, uri, 31, 0), "blank line between :step() and :done()")
        assertNull(hoverAt(service, uri, 32, 0), "leading indentation before :done()")
        assertNull(hoverAt(service, uri, 32, 4), "':' before done")

        // Actual symbols in the same expressions still hover accurately
        val mDoubleHover = assertNotNull(hoverAt(service, uri, 7, 2), "M.double member name")
        assertTrue(mDoubleHover.contains("double") && mDoubleHover.contains("number"), mDoubleHover)

        val applyHover = assertNotNull(hoverAt(service, uri, 17, 12), "apply call callee")
        assertTrue(applyHover.contains("apply"), applyHover)

        val stepHover = assertNotNull(hoverAt(service, uri, 30, 5), "step member identifier")
        assertTrue(stepHover.contains("step"), stepHover)

        val doneHover = assertNotNull(hoverAt(service, uri, 32, 5), "done member identifier")
        assertTrue(doneHover.contains("done"), doneHover)
    }

    @Test
    fun hover_on_blank_lines_across_long_file_never_surfaces_phantom_overlay_builtins() {
        val blankLines = "\n".repeat(120)
        val source = "require \"import\"\n" + blankLines + "local x = 1\nreturn x\n"
        val (service, uri) = openDocument("workspace/hover-no-phantom-builtins.lua", source)

        // Space between require and "import" must not hover; "import" itself still hovers.
        assertNull(hoverAt(service, uri, 0, 7), "space between require and string arg")
        assertNotNull(hoverAt(service, uri, 0, 9), "import target string")

        // Every blank line must return null (no phantom builtin ranges from _G.lua / builtin.lua)
        for (line in 1..120) {
            for (col in listOf(0, 1, 4, 8, 12)) {
                assertNull(
                    hoverAt(service, uri, line, col),
                    "Blank line ${line + 1} col ${col + 1} must not match phantom overlay builtin"
                )
            }
        }

        val xHover = assertNotNull(hoverAt(service, uri, 122, 7), "return x")
        assertTrue(xHover.contains("x") && xHover.contains("1"), xHover)
    }

    private fun openDocument(path: String, source: String): Pair<LuaLanguageService, String> {
        val service = LuaLanguageService()
        service.initialize(InitializeParams())
        val uri = "file:///$path"
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, source)))
        return service to uri
    }

    private fun hoverAt(service: LuaLanguageService, uri: String, line: Int, character: Int): String? {
        val hover = service.hover(HoverParams(TextDocumentIdentifier(uri), Position(line, character)))
            ?: return null
        val contents = hover.contents ?: return null
        return if (contents.isRight) contents.right?.value else contents.left?.joinToString("\n") { it.toString() }
    }
}
