package kmp

import io.github.dingyi222666.luaparser.interop.dex.DexClass
import io.github.dingyi222666.luaparser.interop.dex.DexField
import io.github.dingyi222666.luaparser.interop.dex.DexFile
import io.github.dingyi222666.luaparser.interop.dex.DexMethod
import io.github.dingyi222666.luaparser.interop.dex.parseDex
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.AssignmentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.BinaryExpression
import io.github.dingyi222666.luaparser.parser.ast.node.CallStatement
import io.github.dingyi222666.luaparser.parser.ast.node.DoStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionOperator
import io.github.dingyi222666.luaparser.parser.ast.node.LambdaDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.LocalStatement
import io.github.dingyi222666.luaparser.parser.ast.node.ReturnStatement
import io.github.dingyi222666.luaparser.parser.ast.node.SwitchStatement
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.WhenStatement
import io.github.dingyi222666.luaparser.semantic.binder.BinderPass
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.comments.CastMode
import io.github.dingyi222666.luaparser.semantic.comments.CastTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.CommentAttachPass
import io.github.dingyi222666.luaparser.semantic.comments.VarargTagSyntax
import io.github.dingyi222666.luaparser.semantic.types.model.AliasType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.LiteralType
import io.github.dingyi222666.luaparser.semantic.types.model.MultiReturnType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.model.VarargType
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeResolver
import io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlayLoader
import io.github.dingyi222666.luaparser.source.AST2Lua
import io.github.dingyi222666.luaparser.util.parseLuaString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Multiplatform core parity suite executed on JVM, JS Node, and Kotlin/Native Linux x64.
 *
 * Verifies:
 * 1. Precompiled [BuiltinOverlayLoader.compiledRevision] across Lua 5.3 / 5.4 / AndroLua 5.3
 *    (`cjson`, `luajava.coding`/`clear`/`package`, `ticker`, `select` `@vararg`).
 * 2. Lazy random-access [DexFile.open] with a compact valid synthetic DEX fixture
 *    (exact lookup, nested child lookup, simple alias lookup, [parseDex] parity).
 * 3. ALua+ dialect (all 12 compound assignments, `defer`, `switch`/`when`, `continue`,
 *    `lambda`, `!=`, `.aly` trailing `};`), [AST2Lua] round-trip edge cases, and
 *    [parseLuaString] escapes.
 * 4. EmmyLua multi-line `---|` unions, `@enum`, `@generic` defaults, `@vararg`, and `@cast`.
 */
class MultiplatformCoreParityTest {

    //region 1. Precompiled BuiltinOverlayLoader parity across all 3 dialects

    @Test
    fun precompiledBuiltinOverlayRevisionsDecodeAcrossAllDialects() {
        val lua53 = BuiltinOverlayLoader.compiledRevision(LuaVersion.LUA_5_3, includeFramework = false)
        val lua54 = BuiltinOverlayLoader.compiledRevision(LuaVersion.LUA_5_4, includeFramework = false)
        val androlua = BuiltinOverlayLoader.compiledRevision(LuaVersion.ANDROLUA_5_3, includeFramework = false)

        assertEquals(LuaVersion.LUA_5_3, lua53.version)
        assertEquals(LuaVersion.LUA_5_4, lua54.version)
        assertEquals(LuaVersion.ANDROLUA_5_3, androlua.version)
        assertNotEquals(lua53.globals.metadataFingerprint, lua54.globals.metadataFingerprint)
        assertNotEquals(lua53.globals.metadataFingerprint, androlua.globals.metadataFingerprint)

        // Dialect-specific globals
        assertTrue("bit32" in lua53.globals.globalNames)
        assertFalse("warn" in lua53.globals.globalNames)
        assertTrue("warn" in lua54.globals.globalNames)
        assertFalse("bit32" in lua54.globals.globalNames)

        // AndroLua+ bundled cjson module
        val cjson = assertNotNull(
            androlua.providerModules.values.singleOrNull { it.moduleName == "cjson" },
            "Expected cjson module in ANDROLUA_5_3 overlay"
        )
        val cjsonSurface = assertNotNull(cjson.file.moduleExportSurface)
        assertTrue("encode" in cjsonSurface.moduleType.methods || "encode" in cjsonSurface.moduleType.fields)
        assertTrue("decode" in cjsonSurface.moduleType.methods || "decode" in cjsonSurface.moduleType.fields)
        assertTrue("new" in cjsonSurface.moduleType.methods || "new" in cjsonSurface.moduleType.fields)

        // luajava.coding / clear / package
        val luajava = assertNotNull(
            androlua.providerModules.values.singleOrNull { it.moduleName == "luajava" },
            "Expected luajava module in ANDROLUA_5_3 overlay"
        )
        val luajavaSurface = assertNotNull(luajava.file.moduleExportSurface)
        assertNotNull(luajavaSurface.members.singleOrNull { it.name == "coding" }, "Missing luajava.coding")
        assertNotNull(luajavaSurface.members.singleOrNull { it.name == "clear" }, "Missing luajava.clear")
        assertNotNull(luajavaSurface.members.singleOrNull { it.name == "package" }, "Missing luajava.package")

        // ticker global & import helper
        assertTrue("ticker" in androlua.globals.globalNames, "Expected ticker global in ANDROLUA_5_3")
        val androluaGlobalsSurface = assertNotNull(androlua.globals.file.moduleExportSurface)
        assertNotNull(
            androluaGlobalsSurface.members.singleOrNull { it.exportPath == listOf("ticker") },
            "Expected ticker member in ANDROLUA_5_3 globals surface"
        )

        // `select` preserves @vararg across all 3 dialects
        for (revision in listOf(lua53, lua54, androlua)) {
            val globalsSurface = assertNotNull(revision.globals.file.moduleExportSurface)
            val selectMember = assertNotNull(
                globalsSurface.members.singleOrNull { it.exportPath == listOf("select") },
                "Missing select in ${revision.version}"
            )
            val selectFn = assertIs<FunctionType>(selectMember.type)
            val varargParam = selectFn.parameters.last()
            assertEquals("...", varargParam.name)
            assertTrue(varargParam.vararg, "Expected select last param to be vararg in ${revision.version}")
            assertIs<VarargType>(varargParam.type)
        }
    }

    //endregion

    //region 2. Lazy random-access DexFile.open parity across JVM / JS / Linux Native

    @Test
    fun lazyDexFileOpenSupportsExactNestedSimpleAliasAndParseDexParity() {
        val dexBytes = buildSyntheticMultiClassDex()

        val dexFile = assertNotNull(DexFile.open(dexBytes), "DexFile.open must accept valid DEX 035 bytes")
        assertTrue(dexFile.isTypeIdsSorted, "Synthetic DEX type_ids must be sorted")
        assertEquals(6, dexFile.classCount)
        assertEquals(0, dexFile.decodedStringCount(), "DexFile.open must decode zero strings upfront")
        assertEquals(0, dexFile.decodedClassCount(), "DexFile.open must decode zero classes upfront")

        // Exact binary-search lookup
        val widget = assertNotNull(dexFile.findClassBySlashBinaryName("com/example/Widget"))
        assertEquals("com/example/Widget", widget.binaryName)
        assertEquals("Widget", widget.simpleName)
        assertEquals("java/lang/Object", widget.superbinaryName)
        assertEquals(
            listOf(DexField(name = "id", typeDescriptor = "I", accessFlags = 2)),
            widget.fields
        )
        assertEquals(
            listOf(
                DexMethod(
                    name = "render",
                    parameterDescriptors = listOf("Ljava/lang/String;"),
                    returnDescriptor = "V",
                    accessFlags = 1
                )
            ),
            widget.methods
        )
        assertNull(dexFile.findClassBySlashBinaryName("com/example/Missing"))

        // Direct nested child lookup (excludes grandchildren)
        assertEquals(
            listOf("com/example/Widget\$Listener"),
            dexFile.directChildBinaryNames("com/example/Widget")
        )
        assertEquals(
            listOf("com/example/Widget\$Listener\$Callback"),
            dexFile.directChildBinaryNames("com/example/Widget\$Listener")
        )
        assertTrue(dexFile.directChildBinaryNames("com/example/UniqueHelper").isEmpty())

        // Simple alias lookup (unambiguous vs ambiguous vs absent)
        val helper = assertNotNull(dexFile.classForSimpleAlias("UniqueHelper"))
        assertEquals("com/example/UniqueHelper", helper.binaryName)
        assertEquals(DexFile.AMBIGUOUS_CLASS_DEF, dexFile.findClassDefBySimpleAlias("Dup"))
        assertNull(dexFile.classForSimpleAlias("Dup"))
        assertNull(dexFile.classForSimpleAlias("NoSuchAlias"))

        // Full parity with eager parseDex(bytes)
        val eager = parseDex(dexBytes)
        assertTrue(eager.diagnostics.isEmpty(), "Unexpected parseDex diagnostics: ${eager.diagnostics}")
        val lazyAll: List<DexClass> = dexFile.decodeAllClasses()
        assertEquals(eager.classes, lazyAll)
    }

    //endregion

    //region 3. ALua+ dialect, AST2Lua round-trip & parseLuaString escapes

    @Test
    fun aluaPlusDialectAllCompoundAssignmentsDeferSwitchWhenContinueLambdaAndAly() {
        val strictParser = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false)

        // All 12 compound assignments
        val compoundSpecs = listOf(
            "+=" to ExpressionOperator.ADD,
            "-=" to ExpressionOperator.MINUS,
            "*=" to ExpressionOperator.MULT,
            "/=" to ExpressionOperator.DIV,
            "//=" to ExpressionOperator.DOUBLE_DIV,
            "%=" to ExpressionOperator.MOD,
            "..=" to ExpressionOperator.CONCAT,
            "&=" to ExpressionOperator.BIT_AND,
            "|=" to ExpressionOperator.BIT_OR,
            "^=" to ExpressionOperator.BIT_EXP,
            "<<=" to ExpressionOperator.BIT_LT,
            ">>=" to ExpressionOperator.BIT_GT,
        )
        val compoundSource = compoundSpecs.joinToString("\n") { (op, _) -> "x $op y" }
        val compoundChunk = strictParser.parse(compoundSource)
        assertEquals(12, compoundChunk.body.statements.size)
        for ((index, spec) in compoundSpecs.withIndex()) {
            val assign = assertIs<AssignmentStatement>(compoundChunk.body.statements[index])
            val rhs = assertIs<BinaryExpression>(assign.variables.single())
            assertEquals(spec.second, rhs.operator, "Mismatch for compound operator ${spec.first}")
        }

        // defer, switch/case/default, when/else, continue, lambda, !=, &&, ||
        val dialectSource = """
            local defer = 1
            defer()
            defer cleanup()
            defer function() release() end
            for i = 1, 5 do
                if i != 3 && (i == 1 || i == 2) then
                    continue
                end
            end
            switch mode do
                case 1, 2 then
                    ok = 1
                default
                    ok = 0
            end
            when ready run() else idle()
            local add = lambda (a, b) => a + b
            local dbl = lambda x : x * 2
        """.trimIndent()
        val dialectChunk = strictParser.parse(dialectSource)
        val stmts = dialectChunk.body.statements
        assertIs<LocalStatement>(stmts[0])
        assertIs<CallStatement>(stmts[1])
        assertIs<DoStatement>(stmts[2])
        assertIs<DoStatement>(stmts[3])
        assertTrue(stmts.any { it is SwitchStatement })
        assertTrue(stmts.any { it is WhenStatement })
        val addLocal = assertIs<LocalStatement>(stmts[stmts.size - 2])
        assertIs<LambdaDeclaration>(addLocal.variables.single())
        val dblLocal = assertIs<LocalStatement>(stmts.last())
        assertIs<LambdaDeclaration>(dblLocal.variables.single())

        // Verify continue parsed inside loop
        val loop = dialectChunk.body.statements[4]
        val loopCode = AST2Lua().asCode(dialectChunk)
        assertContains(loopCode, "continue")
        assertNotNull(loop)

        // Verify .aly bare table with trailing `};`
        val alyChunk = strictParser.parse(
            """
            {
                LinearLayout;
                orientation = "vertical";
                {
                    TextView;
                    text = "hello";
                };
            };
            """.trimIndent()
        )
        val alyReturn = assertNotNull(alyChunk.body.returnStatement)
        assertIs<ReturnStatement>(alyReturn)
        assertIs<TableConstructorExpression>(alyReturn.arguments.single())
    }

    @Test
    fun ast2LuaRoundTripEdgeCasesAndParseLuaStringEscapes() {
        val strictParser = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false)

        val cases = listOf(
            """local s = ("hello %s"):format("world")""",
            """local n = - -x""",
            """local v = t[ [[a]] ]""",
            "#!/usr/bin/env lua\nlocal x = 1\nreturn x",
        )
        for (src in cases) {
            val firstAst = strictParser.parse(src)
            val emitted = AST2Lua().asCode(firstAst)
            if (src.startsWith("#!")) {
                assertTrue(emitted.startsWith("#!/usr/bin/env lua"), "Shebang must stay at offset 0: $emitted")
            }
            if (src.contains("- -x")) {
                assertFalse(emitted.contains("--x"), "Double unary minus must not collapse into comment: $emitted")
            }
            if (src.contains("[[a]]")) {
                assertFalse(emitted.contains("[[["), "Bracketed long string must keep spacing: $emitted")
            }
            // Re-parsing emitted Lua must succeed strictly
            val reparsed = strictParser.parse(emitted)
            assertEquals(emitted, AST2Lua().asCode(reparsed), "AST2Lua round-trip must be idempotent for: $src")
        }

        // parseLuaString escapes
        assertEquals("\u0001", parseLuaString("\"\\1\""))
        assertEquals("\u0007", parseLuaString("\"\\a\""))
        assertEquals("xy", parseLuaString("\"x\\z   \n\t  y\""))
        assertEquals("A", parseLuaString("\"\\x41\""))
        assertEquals("\uD83D\uDE00", parseLuaString("\"\\u{1F600}\""))
        assertEquals("hello", parseLuaString("[=[\nhello]=]"))
    }

    //endregion

    //region 4. EmmyLua multi-line unions, @enum, @generic defaults, @vararg, @cast

    @Test
    fun emmyLuaAnnotationsResolveIdenticallyAcrossTargets() {
        val source = """
            ---@alias Mode
            ---| '"read"' # read mode
            ---| '"write"' # write mode

            ---@enum Color
            local Color = {
                RED = 1,
                GREEN = 2,
            }

            ---@enum(key) Axis
            local Axis = {
                X = 10,
                Y = 20,
            }

            ---@generic T, U: string = "fallback"
            ---@param first T
            ---@param second? U
            ---@vararg integer
            ---@return boolean ok
            ---@return string? err
            local function execute(first, second, ...)
                ---@cast first +nil
                ---@cast second -nil
                ---@cast first string
                return true, nil
            end
        """.trimIndent()

        val chunk = LuaParser(LuaVersion.LUA_5_4, errorRecovery = false).parse(source)
        val comments = CommentAttachPass().attach(chunk)
        val resolved = TypeResolver().resolve(BinderPass().bind(chunk, comments))

        val modeAlias = assertIs<AliasType>(
            resolved.declarationIndex.declarations.single {
                it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Mode"
            }.declaredType
        )
        assertEquals(2, assertIs<UnionType>(modeAlias.target).types.size)

        val colorAlias = assertIs<AliasType>(
            resolved.declarationIndex.declarations.single {
                it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Color"
            }.declaredType
        )
        assertEquals(
            setOf(1L, 2L),
            assertIs<UnionType>(colorAlias.target).types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        )

        val axisAlias = assertIs<AliasType>(
            resolved.declarationIndex.declarations.single {
                it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Axis"
            }.declaredType
        )
        assertEquals(
            setOf("X", "Y"),
            assertIs<UnionType>(axisAlias.target).types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        )

        val fnDecl = resolved.declarationIndex.declarations.single {
            it.kind == DeclarationKind.FUNCTION && it.name == "execute"
        }
        val fnType = assertIs<FunctionType>(fnDecl.declaredType)
        assertEquals(2, fnType.typeParameters.size)
        val uParam = fnType.typeParameters[1]
        assertEquals("U", uParam.name)
        assertSame(PrimitiveType.STRING, uParam.constraint)
        assertEquals(LiteralType("fallback", PrimitiveType.STRING), uParam.defaultType)

        val varargParam = fnType.parameters.last()
        assertEquals("...", varargParam.name)
        assertTrue(varargParam.vararg)
        assertEquals(VarargType(PrimitiveType.NUMBER), varargParam.type)

        val ret = assertIs<MultiReturnType>(fnType.returnType)
        assertEquals(2, ret.types.size)
        assertSame(PrimitiveType.BOOLEAN, ret.types[0])
        assertEquals("string | nil", ret.types[1].displayName)

        assertTrue(fnDecl.documentation?.docComment?.tags.orEmpty().any { it is VarargTagSyntax && it.typeText == "integer" })

        val castTags = comments.attachments.flatMap { it.docComment?.tags.orEmpty() }.filterIsInstance<CastTagSyntax>()
        assertEquals(3, castTags.size)
        assertEquals(CastMode.ADD, castTags[0].mode)
        assertEquals(CastMode.REMOVE, castTags[1].mode)
        assertEquals(CastMode.REPLACE, castTags[2].mode)
    }

    //endregion

    //region Compact Synthetic DEX 035 Fixture Builder

    private class MiniDexWriter {
        val out = ArrayList<Byte>(1024)
        val size: Int get() = out.size

        fun u1(v: Int) { out.add(v.toByte()) }
        fun u2(v: Int) { u1(v and 0xFF); u1((v shr 8) and 0xFF) }
        fun u4(v: Int) { u2(v and 0xFFFF); u2((v ushr 16) and 0xFFFF) }
        fun uleb(value: Int) {
            var v = value
            do {
                var b = v and 0x7F
                v = v ushr 7
                if (v != 0) b = b or 0x80
                u1(b)
            } while (v != 0)
        }
        fun asciiBytes(s: String) { for (ch in s) u1(ch.code) }
        fun align4() { while (out.size % 4 != 0) u1(0) }
        fun patch4(offset: Int, v: Int) {
            out[offset] = (v and 0xFF).toByte()
            out[offset + 1] = ((v shr 8) and 0xFF).toByte()
            out[offset + 2] = ((v shr 16) and 0xFF).toByte()
            out[offset + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    /**
     * Builds a spec-valid DEX 035 with 6 classes and lexicographically sorted `type_ids`:
     * - `com/example/UniqueHelper`
     * - `com/example/Widget` (with field `id: I` and method `render(Ljava/lang/String;)V`)
     * - `com/example/Widget$Listener`
     * - `com/example/Widget$Listener$Callback`
     * - `com/example/a/Dup`
     * - `com/example/b/Dup`
     */
    private fun buildSyntheticMultiClassDex(): ByteArray {
        // Strictly ASCII-sorted descriptors ('$' = 36 < ';' = 59) so type_ids is sorted.
        val typeDescriptors = listOf(
            "I",                                       // type 0
            "Lcom/example/UniqueHelper;",              // type 1 (classDef 0)
            "Lcom/example/Widget\$Listener\$Callback;",// type 2 (classDef 1)
            "Lcom/example/Widget\$Listener;",          // type 3 (classDef 2)
            "Lcom/example/Widget;",                    // type 4 (classDef 3)
            "Lcom/example/a/Dup;",                     // type 5 (classDef 4)
            "Lcom/example/b/Dup;",                     // type 6 (classDef 5)
            "Ljava/lang/Object;",                      // type 7
            "Ljava/lang/String;",                      // type 8
            "V"                                        // type 9
        )
        val extraStrings = listOf(
            "VL",     // string 10: shorty of render
            "id",     // string 11
            "render"  // string 12
        )
        val strings = typeDescriptors + extraStrings

        val w = MiniDexWriter()
        val stringIdsOffset = 112
        val typeIdsOffset = stringIdsOffset + strings.size * 4
        val protoIdsOffset = typeIdsOffset + typeDescriptors.size * 4
        val fieldIdsOffset = protoIdsOffset + 12
        val methodIdsOffset = fieldIdsOffset + 8
        val classDefsOffset = methodIdsOffset + 8
        val classCount = 6
        val typeListOffset = classDefsOffset + classCount * 32

        // Reserve header + tables
        repeat(112) { w.u1(0) }
        repeat(strings.size) { w.u4(0) } // string_ids patched later
        for (i in typeDescriptors.indices) w.u4(i) // type_ids sorted 0..9

        // proto_ids: shorty="VL"(10), return_type="V"(9), params=typeListOffset
        w.u4(10)
        w.u4(9)
        w.u4(typeListOffset)

        // field_ids: class=Widget(4), type=I(0), name="id"(11)
        w.u2(4)
        w.u2(0)
        w.u4(11)

        // method_ids: class=Widget(4), proto=0, name="render"(12)
        w.u2(4)
        w.u2(0)
        w.u4(12)

        // class_defs placeholders (patched with Widget's class_data_off once emitted)
        val classTypeIndices = intArrayOf(1, 2, 3, 4, 5, 6)
        for (classTypeIdx in classTypeIndices) {
            w.u4(classTypeIdx) // class_idx
            w.u4(1)            // ACC_PUBLIC
            w.u4(7)            // superclass = java/lang/Object
            w.u4(0)            // interfaces_off
            w.u4(-1)           // source_file_idx = NO_INDEX
            w.u4(0)            // annotations_off
            w.u4(0)            // class_data_off (patched for Widget)
            w.u4(0)            // static_values_off
        }

        // type_list for render(String): [type 8]
        check(w.size == typeListOffset)
        w.u4(1)
        w.u2(8)
        w.align4()

        // string_data_items
        val stringDataOffsets = IntArray(strings.size)
        for (i in strings.indices) {
            stringDataOffsets[i] = w.size
            val s = strings[i]
            w.uleb(s.length)
            w.asciiBytes(s)
            w.u1(0)
        }

        // class_data_item for Widget (classDef index 1)
        w.align4()
        val widgetClassDataOff = w.size
        w.uleb(0) // static_fields_size
        w.uleb(1) // instance_fields_size
        w.uleb(1) // direct_methods_size
        w.uleb(0) // virtual_methods_size
        w.uleb(0) // field_idx_diff = 0
        w.uleb(2) // ACC_PRIVATE
        w.uleb(0) // method_idx_diff = 0
        w.uleb(1) // ACC_PUBLIC
        w.uleb(0) // code_off = 0
        w.align4()

        // Patch Widget class_data_off (classDef #3, field at +24)
        w.patch4(classDefsOffset + 3 * 32 + 24, widgetClassDataOff)
        // Patch string_ids
        for (i in strings.indices) {
            w.patch4(stringIdsOffset + i * 4, stringDataOffsets[i])
        }

        // Patch DEX header
        w.patch4(0x00, 0x0A786564) // "dex\n"
        w.patch4(0x04, 0x00353330) // "035\0"
        w.patch4(0x20, w.size)     // file_size
        w.patch4(0x24, 112)        // header_size
        w.patch4(0x28, 0x12345678) // endian_tag
        w.patch4(0x38, strings.size)
        w.patch4(0x3C, stringIdsOffset)
        w.patch4(0x40, typeDescriptors.size)
        w.patch4(0x44, typeIdsOffset)
        w.patch4(0x48, 1)
        w.patch4(0x4C, protoIdsOffset)
        w.patch4(0x50, 1)
        w.patch4(0x54, fieldIdsOffset)
        w.patch4(0x58, 1)
        w.patch4(0x5C, methodIdsOffset)
        w.patch4(0x60, classCount)
        w.patch4(0x64, classDefsOffset)
        w.patch4(0x68, w.size - typeListOffset)
        w.patch4(0x6C, typeListOffset)

        return w.toByteArray()
    }

    //endregion
}
