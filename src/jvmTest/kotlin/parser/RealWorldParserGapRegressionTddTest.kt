package parser

import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.*
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.source.AST2Lua
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 5 regression tests for:
 *  - RW-GAP-01: Valid Lua newlines/comments between `.` / `:` and member name (`parseFieldSet`),
 *    plus non-silent diagnostics & sibling statement recovery when recovery marks a member bad.
 *  - RW-GAP-02: `LuaParser.androLuaOnly` / version gates must record recovery diagnostics and
 *    never throw `IllegalStateException` when `errorRecovery = true`, while keeping strict mode
 *    throwing the exact historical error messages.
 */
class RealWorldParserGapRegressionTddTest {

    // =========================================================================
    // RW-GAP-01: Multi-line member access vs incomplete member recovery
    // =========================================================================

    @Test
    fun validMultiLineDotAndColonMemberAccessParsesCleanlyInStrictAndRecoveryModes() {
        val validSamples = listOf(
            "penlight stringx_spec parenthesized string colon newline" to """
                print(
                  ("fmt %s %s"):
                  format("a", "b")
                )
            """.trimIndent(),
            "penlight xml_spec fluent colon chain across newlines" to """
                local function build()
                  return xml.new 'children' :
                    addtag 'child' :
                      addtag 'name' :
                        text 'alice' :
                        up() :
                    addtag('toy', { type = 'fluffy' })
                end
            """.trimIndent(),
            "statement-level fluent call chain across newlines" to """
                xml.new 'children' :
                  addtag 'child' :
                  up()
            """.trimIndent(),
            "local initializer dot newline bare member" to """
                local x = obj.
                  bar
                return x
            """.trimIndent(),
            "expression dot newline binary continuation" to """
                local x = obj.
                  foo + obj.
                  bar
                return x
            """.trimIndent(),
            "multi-value return dot newline comma separated" to """
                local x, y = obj.
                  foo, bar
                return x, y
            """.trimIndent(),
            "call argument dot newline comma separated" to """
                f(obj.
                  foo, bar)
            """.trimIndent(),
            "local initializer colon newline method call" to """
                local s = obj:
                  format(1, 2)
                return s
            """.trimIndent(),
            "comment between dot and member name across newline" to """
                local x = obj. -- field on next line
                  bar
                return x
            """.trimIndent(),
            "function declaration dot and colon across newline" to """
                function M.
                  foo(a)
                  return a
                end
                function M:
                  bar(b)
                  return self, b
                end
            """.trimIndent(),
        )

        val printer = AST2Lua()
        for (version in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4, LuaVersion.ANDROLUA_5_3)) {
            for ((label, source) in validSamples) {
                val strictChunk = LuaParser(version, errorRecovery = false).parse(source)
                assertTrue(
                    collectBadNodes(strictChunk).isEmpty(),
                    "[$version][$label] strict parse produced bad nodes"
                )

                val recovered = LuaParser(version, errorRecovery = true).parseWithDiagnostics(source)
                assertEquals(
                    emptyList(),
                    recovered.recoveryDiagnostics.map { it.message },
                    "[$version][$label] recovery emitted false diagnostics"
                )
                assertTrue(
                    collectBadNodes(recovered.chunk).isEmpty(),
                    "[$version][$label] recovery produced bad nodes"
                )

                val printed = printer.asCode(strictChunk)
                val reparsed = LuaParser(version, errorRecovery = false).parse(printed)
                assertEquals(
                    renderShape(strictChunk),
                    renderShape(reparsed),
                    "[$version][$label] AST2Lua round-trip mismatch:\n$printed"
                )
            }
        }
    }

    @Test
    fun incompleteDotOrColonBeforeNewlineStatementRecoversWithDiagnosticAndPreservesSibling() {
        data class Case(
            val label: String,
            val source: String,
            val requiredFragments: List<String>,
            val expectStrictReject: Boolean,
        )

        val cases = listOf(
            Case(
                label = "dot before local statement",
                source = "obj.\nlocal x = 1\nreturn x",
                requiredFragments = listOf(
                    "CallStmt(Call(Member(Id(obj).):))",
                    "Local(Id(x)=Const(1))",
                    "Return(Id(x))"
                ),
                expectStrictReject = true,
            ),
            Case(
                label = "dot before return statement",
                source = "local function f(obj)\n  obj.\n  return obj\nend",
                requiredFragments = listOf(
                    "CallStmt(Call(Member(Id(obj).):))",
                    "Return(Id(obj))"
                ),
                expectStrictReject = true,
            ),
            Case(
                label = "dot before assignment statement",
                source = "obj.\nfoo = 1",
                requiredFragments = listOf(
                    "CallStmt(Call(Member(Id(obj).):))",
                    "Assign(Id(foo)=Const(1))"
                ),
                expectStrictReject = false, // strict Lua allows `obj.\nfoo = 1` as `obj.foo = 1`
            ),
            Case(
                label = "colon before assignment statement",
                source = "obj:\nfoo = 1",
                requiredFragments = listOf(
                    "CallStmt(Call(Member(Id(obj):):))",
                    "Assign(Id(foo)=Const(1))"
                ),
                expectStrictReject = true,
            ),
            Case(
                label = "local initializer incomplete dot before assignment statement",
                source = "local x = obj.\nfoo = 1",
                requiredFragments = listOf(
                    "Local(Id(x)=Member(Id(obj).))",
                    "Assign(Id(foo)=Const(1))"
                ),
                expectStrictReject = true,
            ),
            Case(
                label = "table field incomplete dot before next table field without comma",
                source = "local t = {\n  a = obj.\n  b = 2\n}",
                requiredFragments = listOf(
                    "TableKeyString(Id(a)=Member(Id(obj).))",
                    "Assign(Id(b)=Const(2))"
                ),
                expectStrictReject = true,
            ),
            Case(
                label = "table field incomplete dot before comma and next table field",
                source = "local t = {\n  a = obj.,\n  b = 2\n}",
                requiredFragments = listOf(
                    "TableKeyString(Id(a)=Member(Id(obj).))",
                    "TableKeyString(Id(b)=Const(2))"
                ),
                expectStrictReject = true,
            ),
            Case(
                label = "statement-level incomplete dot before print call",
                source = "obj.\nprint(obj)",
                requiredFragments = listOf(
                    "CallStmt(Call(Member(Id(obj).):))",
                    "CallStmt(Call(Id(print):Id(obj)))"
                ),
                expectStrictReject = false, // strict Lua allows `obj.\nprint(obj)`
            ),
            Case(
                label = "statement-level incomplete colon before print call",
                source = "obj:\nprint(obj)",
                requiredFragments = listOf(
                    "CallStmt(Call(Member(Id(obj):):))",
                    "CallStmt(Call(Id(print):Id(obj)))"
                ),
                expectStrictReject = false, // strict Lua allows `obj:\nprint(obj)`
            ),
            Case(
                label = "trailing dot at EOF",
                source = "local x = obj.",
                requiredFragments = listOf("Local(Id(x)=Member(Id(obj).))"),
                expectStrictReject = true,
            ),
            Case(
                label = "trailing colon at EOF",
                source = "local x = obj:",
                requiredFragments = listOf("Local(Id(x)=Member(Id(obj):))"),
                expectStrictReject = true,
            ),
            Case(
                label = "function name missing after dot preserves parens and body",
                source = "function M.() return 1 end",
                requiredFragments = listOf("Function(Member(Id(M).),Block[Return(Const(1))])"),
                expectStrictReject = true,
            ),
        )

        for (case in cases) {
            if (case.expectStrictReject) {
                assertFailsWith<IllegalStateException>("[${case.label}] expected strict LUA_5_3 failure") {
                    LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(case.source)
                }
            } else {
                val strictChunk = LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(case.source)
                assertTrue(collectBadNodes(strictChunk).isEmpty(), "[${case.label}] strict valid Lua had bad nodes")
            }

            val recovered = LuaParser(LuaVersion.LUA_5_3, errorRecovery = true).parseWithDiagnostics(case.source)
            val shape = renderShape(recovered.chunk)
            for (fragment in case.requiredFragments) {
                assertTrue(
                    shape.contains(fragment),
                    "[${case.label}] expected '$fragment' in shape:\n$shape"
                )
            }
            assertTrue(
                recovered.recoveryDiagnostics.any { it.message.contains("<name> expected") },
                "[${case.label}] bad MemberExpression must emit '<name> expected' diagnostic; got ${recovered.recoveryDiagnostics}"
            )
            assertTrue(
                collectBadNodes(recovered.chunk).any { it is MemberExpression },
                "[${case.label}] expected bad MemberExpression node"
            )
            SemanticPipeline().analyze(recovered.chunk)
        }
    }

    // =========================================================================
    // RW-GAP-02: AndroLua-only syntax in LUA_5_3 / LUA_5_4 recovery mode
    // =========================================================================

    @Test
    fun allCompoundAssignmentsRecoverWithDiagnosticsInLua53AndLua54WithoutThrowing() {
        val operators = listOf("+=", "-=", "*=", "/=", "//=", "%=", "..=", "&=", "|=", "^=", "<<=", ">>=")
        for (version in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4)) {
            for (op in operators) {
                val source = "local n = 1\nn $op 2\nreturn n"
                val strictErr = assertFailsWith<IllegalStateException>("[$version][$op] strict must throw") {
                    LuaParser(version, errorRecovery = false).parse(source)
                }
                assertTrue(
                    strictErr.message.orEmpty()
                        .contains("compound assignment statement is only supported in androlua 5.3"),
                    "[$version][$op] unexpected strict error: ${strictErr.message}"
                )

                val recovered = LuaParser(version, errorRecovery = true).parseWithDiagnostics(source)
                assertEquals(
                    1,
                    recovered.recoveryDiagnostics.size,
                    "[$version][$op] expected 1 recovery diagnostic; got ${recovered.recoveryDiagnostics}"
                )
                assertTrue(
                    recovered.recoveryDiagnostics.single().message
                        .contains("compound assignment statement is only supported in androlua 5.3"),
                    "[$version][$op] unexpected recovery diagnostic: ${recovered.recoveryDiagnostics}"
                )
                assertTrue(
                    collectBadNodes(recovered.chunk).any { it is AssignmentStatement },
                    "[$version][$op] recovered compound assignment must be marked bad"
                )
                assertTrue(
                    renderShape(recovered.chunk).contains("Return(Id(n))"),
                    "[$version][$op] following return statement must remain reachable"
                )
                SemanticPipeline().analyze(recovered.chunk)
            }
        }
    }

    @Test
    fun androLuaOnlyConstructsRecoverWithoutCrashInLua53AndLua54WhileStrictStillRejects() {
        val gatedSamples = listOf(
            Triple(
                "array constructor",
                "local a = [1, 2, 3]\nreturn a",
                "array constructor is only supported in androlua 5.3"
            ),
            Triple(
                "colon lambda expression",
                "local f = lambda x: x + 1\nreturn f",
                "lambda expression is only supported in androlua 5.3"
            ),
            Triple(
                "arrow lambda expression",
                "local f = lambda(x) -> x + 1\nreturn f",
                "lambda expression is only supported in androlua 5.3"
            ),
            Triple(
                "fat arrow lambda expression",
                "local f = lambda x => x + 1\nreturn f",
                "lambda expression is only supported in androlua 5.3"
            ),
            Triple(
                "dollar-prefixed local",
                "\$x = 1\nreturn x",
                "local variables with prefix $ are not supported in this version"
            ),
        )

        for (version in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4)) {
            for ((label, source, expectedMsg) in gatedSamples) {
                val strictErr = assertFailsWith<IllegalStateException>("[$version][$label] strict must throw") {
                    LuaParser(version, errorRecovery = false).parse(source)
                }
                assertTrue(
                    strictErr.message.orEmpty().contains(expectedMsg),
                    "[$version][$label] expected '$expectedMsg' in strict error: ${strictErr.message}"
                )

                val recovered = LuaParser(version, errorRecovery = true).parseWithDiagnostics(source)
                assertTrue(
                    recovered.recoveryDiagnostics.any { it.message.contains(expectedMsg) },
                    "[$version][$label] expected '$expectedMsg' in recovery diagnostics: ${recovered.recoveryDiagnostics}"
                )
                assertTrue(
                    collectBadNodes(recovered.chunk).isNotEmpty(),
                    "[$version][$label] recovered construct must mark at least one bad node"
                )
                SemanticPipeline().analyze(recovered.chunk)
            }
        }

        // Also ensure keyword-based AndroLua constructs (switch/when/continue/defer) never crash
        // in plain Lua 5.3/5.4 recovery mode.
        val keywordSnippets = listOf(
            "while true do continue end",
            "when ready print(1) else print(2)",
            "switch mode do case 1 then print(1) default print(2) end",
            "defer print('cleanup')",
        )
        for (version in listOf(LuaVersion.LUA_5_3, LuaVersion.LUA_5_4)) {
            for (snippet in keywordSnippets) {
                val recovered = LuaParser(version, errorRecovery = true).parseWithDiagnostics(snippet)
                SemanticPipeline().analyze(recovered.chunk)
            }
        }
    }

    private fun collectBadNodes(chunk: ChunkNode): List<BaseASTNode> {
        val bad = mutableListOf<BaseASTNode>()
        val visitor = object : ASTVisitor<Unit> {
            private fun record(node: BaseASTNode) {
                if (node.bad) bad += node
            }

            override fun visitChunkNode(node: ChunkNode, value: Unit) {
                record(node); super<ASTVisitor>.visitChunkNode(node, value)
            }

            override fun visitBlockNode(node: BlockNode, value: Unit) {
                record(node); super<ASTVisitor>.visitBlockNode(node, value)
            }

            override fun visitStatementNode(node: StatementNode, value: Unit) {
                record(node); super<ASTVisitor>.visitStatementNode(node, value)
            }

            override fun visitExpressionNode(node: ExpressionNode, value: Unit) {
                record(node); super<ASTVisitor>.visitExpressionNode(node, value)
            }

            override fun visitAttributeIdentifier(identifier: AttributeIdentifier, value: Unit) {
                record(identifier)
            }
        }
        visitor.visitChunkNode(chunk, Unit)
        return bad
    }
}
