import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.source.AST2Lua
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NativePlatformParserTest {

    @Test
    fun parseAndRoundTrip() {
        val parser = LuaParser()
        val parsed = parser.parseWithDiagnostics(source)

        assertTrue(parsed.recoveryDiagnostics.isEmpty(), "Expected clean parse on Native")
        assertTrue(parsed.chunk.body.statements.isNotEmpty(), "Expected non-empty AST body")

        val generated = AST2Lua().asCode(parsed.chunk)
        assertTrue(generated.isNotBlank(), "Expected non-blank generated Lua code")
        assertTrue("local foo" in generated, "Expected generated source to retain declarations")

        val reparsed = parser.parseWithDiagnostics(generated)
        assertTrue(reparsed.recoveryDiagnostics.isEmpty(), "Expected generated Lua to re-parse cleanly")
        assertEquals(parsed.chunk.body.statements.size, reparsed.chunk.body.statements.size)
    }

    @Test
    fun semanticPipelineAnalyzesLuaChunk() {
        val chunk = LuaParser().parse(
            """
            ---@type string
            local greeting = "hello"
            return greeting
            """.trimIndent()
        )
        val result = SemanticPipeline().analyze(chunk)
        val symbol = result.model.getSymbolAt(Position(3, 8))

        assertEquals("greeting", symbol?.name)
        assertEquals(0, result.summary.diagnosticCount)
    }
}
