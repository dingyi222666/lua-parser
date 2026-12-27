package semantic.types

import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.semantic.binder.BinderPass
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.comments.AliasTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.CastMode
import io.github.dingyi222666.luaparser.semantic.comments.CastTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.ClassTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.CommentAttachPass
import io.github.dingyi222666.luaparser.semantic.comments.FieldTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.GenericTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.OverloadTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.ParamTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.ReturnTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.TypeTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.UnknownTagSyntax
import io.github.dingyi222666.luaparser.semantic.comments.VarargTagSyntax
import io.github.dingyi222666.luaparser.semantic.types.model.AliasType
import io.github.dingyi222666.luaparser.semantic.types.model.ArrayType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.LiteralType
import io.github.dingyi222666.luaparser.semantic.types.model.MultiReturnType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.TableType
import io.github.dingyi222666.luaparser.semantic.types.model.TupleType
import io.github.dingyi222666.luaparser.semantic.types.model.TypeParameterType
import io.github.dingyi222666.luaparser.semantic.types.model.UnionType
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType
import io.github.dingyi222666.luaparser.semantic.types.model.VarargType
import io.github.dingyi222666.luaparser.semantic.types.resolve.DocFunctionTypeSyntaxParser
import io.github.dingyi222666.luaparser.semantic.types.resolve.TypeResolver
import io.github.dingyi222666.luaparser.semantic.types.syntax.FunctionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.IndexedAccessTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.KeyOfTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.SubtractionTypeSyntax
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntaxParser
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntaxRenderer
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * End-to-end TDD suite locking in EmmyLua & LuaLS annotation parsing, binding, and type
 * resolution across the 25 real upstream files under `resources/parser/upstream/emmylua/`
 * as well as focused regressions for every EmmyLua / LuaLS feature.
 */
class EmmyLuaUpstreamCorpusTddTest {

    private val corpusRoot = File("src/jvmTest/resources/parser/upstream/emmylua")

    private fun corpusFiles(): List<File> = corpusRoot
        .walkTopDown()
        .filter { it.isFile && it.extension == "lua" }
        .sortedBy { it.relativeTo(corpusRoot).invariantSeparatorsPath }
        .toList()

    private fun bindAndResolve(source: String, version: LuaVersion = LuaVersion.LUA_5_4) =
        LuaParser(version).parse(source).let { chunk ->
            val comments = CommentAttachPass().attach(chunk)
            val binder = BinderPass().bind(chunk, comments)
            TypeResolver().resolve(binder)
        }

    @Test
    fun all25UpstreamEmmyLuaFilesParseAttachBindAndResolveCleanly() {
        val files = corpusFiles()
        assertEquals(25, files.size, "Expected 25 upstream EmmyLua/LuaLS files")

        val docFunParser = DocFunctionTypeSyntaxParser()
        val failedTypeTexts = mutableListOf<String>()
        val failedOverloads = mutableListOf<String>()
        val badClasses = mutableListOf<String>()
        val emptyReturns = mutableListOf<String>()
        val emptyParams = mutableListOf<String>()
        val crashes = mutableListOf<String>()

        var totalTags = 0
        var totalOverloads = 0
        var parsedOverloads = 0
        var totalTypeChecks = 0
        var parsedTypeChecks = 0

        for (file in files) {
            val rel = file.relativeTo(corpusRoot).invariantSeparatorsPath
            val source = file.readText()
            runCatching {
                val chunk = LuaParser(LuaVersion.LUA_5_4).parse(source)
                val commentIndex = CommentAttachPass().attach(chunk)
                val binder = BinderPass().bind(chunk, commentIndex)
                TypeResolver().resolve(binder)
                SemanticPipeline().analyze(chunk)

                fun checkType(kind: String, text: String?) {
                    val trimmed = text?.trim().orEmpty()
                    if (trimmed.isEmpty()) return
                    totalTypeChecks++
                    if (TypeSyntaxParser.parseOrNull(trimmed) != null) {
                        parsedTypeChecks++
                    } else {
                        failedTypeTexts.add("$rel [$kind]: $trimmed")
                    }
                }

                commentIndex.attachments.forEach { attachment ->
                    attachment.docComment?.tags?.forEach { tag ->
                        totalTags++
                        when (tag) {
                            is TypeTagSyntax -> checkType("@type", tag.typeText)
                            is ParamTagSyntax -> {
                                if (tag.typeText.isNullOrBlank()) {
                                    emptyParams.add("$rel: @param ${tag.name}")
                                } else {
                                    checkType("@param", tag.typeText)
                                }
                            }
                            is ReturnTagSyntax -> {
                                if (tag.typeTexts.isEmpty()) {
                                    emptyReturns.add("$rel: @return (desc=${tag.description})")
                                } else {
                                    tag.typeTexts.forEach { checkType("@return", it) }
                                }
                            }
                            is FieldTagSyntax -> checkType("@field", tag.typeText)
                            is AliasTagSyntax -> checkType("@alias", tag.targetTypeText)
                            is ClassTagSyntax -> {
                                if (tag.name.contains("(") || tag.name.contains(" ")) {
                                    badClasses.add("$rel: @class name='${tag.name}'")
                                }
                                tag.parentName?.let { checkType("@class-parent", it) }
                            }
                            is GenericTagSyntax -> {
                                tag.parameters.forEach { p ->
                                    p.constraintText?.let { checkType("@generic-constraint", it) }
                                    p.defaultTypeText?.let { checkType("@generic-default", it) }
                                }
                            }
                            is OverloadTagSyntax -> {
                                totalOverloads++
                                if (docFunParser.parseOrNull(tag.signatureText) != null) {
                                    parsedOverloads++
                                } else {
                                    failedOverloads.add("$rel: ${tag.signatureText}")
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }.onFailure { err ->
                crashes.add("$rel: ${err::class.simpleName}: ${err.message}")
            }
        }

        assertTrue(crashes.isEmpty(), "Expected zero crashes across 25 upstream files, got: $crashes")
        assertTrue(totalTags >= 1700, "Expected >=1700 doc tags across corpus, got $totalTags")
        assertTrue(badClasses.isEmpty(), "Expected zero malformed class names, got: $badClasses")
        assertTrue(emptyReturns.isEmpty(), "Expected zero empty @return tags, got: $emptyReturns")
        assertTrue(emptyParams.isEmpty(), "Expected zero empty @param tags, got: $emptyParams")
        assertEquals(totalTypeChecks, parsedTypeChecks, "Failed type texts: $failedTypeTexts")
        assertEquals(totalOverloads, parsedOverloads, "Failed overloads: $failedOverloads")
    }

    @Test
    fun verifiesExtractedTypesFromRealUpstreamFiles() {
        // 1. luals-meta/basic.lua: multi-line union aliases (Lua.Type, Lua.LoadMode, Lua.GcOptions) + overloads
        val basicResult = bindAndResolve(File(corpusRoot, "luals-meta/basic.lua").readText())
        val luaTypeAlias = assertIs<AliasType>(
            basicResult.declarationIndex.declarations
                .single { it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Lua.Type" }
                .declaredType
        )
        val luaTypeUnion = assertIs<UnionType>(luaTypeAlias.target)
        val typeLiterals = luaTypeUnion.types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        assertTrue(setOf("nil", "number", "string", "boolean", "table", "function", "thread", "userdata").all { it in typeLiterals })

        val loadModeAlias = assertIs<AliasType>(
            basicResult.declarationIndex.declarations
                .single { it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Lua.LoadMode" }
                .declaredType
        )
        val loadModes = assertIs<UnionType>(loadModeAlias.target).types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        assertEquals(setOf("b", "t", "bt"), loadModes)

        // 2. std/string.lua: `--- @class (partial) string` strips attribute cleanly
        val stdStringResult = bindAndResolve(File(corpusRoot, "std/string.lua").readText())
        val stringClass = stdStringResult.declarationIndex.declarations
            .firstOrNull { it.kind == DeclarationKind.CLASS && it.name == "string" }
        assertNotNull(stringClass, "Expected clean @class string from `--- @class (partial) string`")
        val stringClassTag = assertIs<ClassTagSyntax>(
            stringClass.documentation?.docComment?.tags?.filterIsInstance<ClassTagSyntax>()?.first()
        )
        assertEquals(listOf("partial"), stringClassTag.attributes)

        // 3. std/coroutine.lua: multi-return `@return boolean noerror` + `@return any errorobject` and `---|` return union
        val coroutineResult = bindAndResolve(File(corpusRoot, "std/coroutine.lua").readText())
        val closeDecl = coroutineResult.declarationIndex.declarations
            .first { it.kind == DeclarationKind.METHOD && it.name == "close" }
        val closeType = assertIs<FunctionType>(closeDecl.declaredType)
        val closeReturn = assertIs<MultiReturnType>(closeType.returnType)
        assertEquals(listOf(PrimitiveType.BOOLEAN, PrimitiveType.ANY), closeReturn.types)

        val statusDecl = coroutineResult.declarationIndex.declarations
            .first { it.kind == DeclarationKind.METHOD && it.name == "status" }
        val statusReturn = assertIs<UnionType>(assertIs<FunctionType>(statusDecl.declaredType).returnType)
        val statusValues = statusReturn.types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        assertEquals(setOf("running", "suspended", "normal", "dead"), statusValues)

        // 4. luals-edge/tools-uri.lua: 3 consecutive @return lines produce 3-slot MultiReturnType
        val uriResult = bindAndResolve(File(corpusRoot, "luals-edge/tools-uri.lua").readText())
        val uriDecls = uriResult.declarationIndex.declarations.filter {
            it.documentation?.resolvedReturnTypes.orEmpty().size >= 3
        }
        assertTrue(uriDecls.isNotEmpty(), "Expected multi-return function with >=3 consecutive @return tags in tools-uri.lua")
    }

    @Test
    fun parsesAndResolvesGenericClassesAttributesAndMultipleInheritance() {
        val result = bindAndResolve(
            """
            ---@class Readable<T>
            ---@field value T

            ---@class Named
            ---@field name string

            ---@class(exact) Node<T> : Readable<T>, Named
            ---@field id integer
            local Node = {}
            """.trimIndent()
        )

        val nodeDecl = result.declarationIndex.declarations.single {
            it.kind == DeclarationKind.CLASS && it.name == "Node"
        }
        val classTag = assertIs<ClassTagSyntax>(
            nodeDecl.documentation?.docComment?.tags?.filterIsInstance<ClassTagSyntax>()?.single()
        )
        assertEquals(listOf("exact"), classTag.attributes)
        assertEquals(listOf("T"), classTag.declaredTypeParameters)

        val nodeClass = assertIs<ClassType>(nodeDecl.declaredType)
        val allFields = nodeClass.getAllFields()
        assertEquals(setOf("id", "value", "name"), allFields.keys)
        assertSame(PrimitiveType.NUMBER, allFields["id"])
        assertSame(PrimitiveType.STRING, allFields["name"])
        assertEquals("T", allFields["value"]?.name)
    }

    @Test
    fun parsesAndResolvesMultiLineUnionAliasAndEnumModes() {
        val result = bindAndResolve(
            """
            ---@alias Mode
            ---| '"read"' # read mode
            ---| '"write"' # write mode

            ---@enum Color
            local Color = {
                RED = 1,
                GREEN = 2,
                BLUE = 3,
            }

            ---@enum(key) Direction
            local Direction = {
                UP = 1,
                DOWN = 2,
            }

            ---@param mode Mode
            ---@param color Color
            ---@param dir Direction
            local function paint(mode, color, dir) end
            """.trimIndent()
        )

        val modeAlias = assertIs<AliasType>(
            result.declarationIndex.declarations.single { it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Mode" }.declaredType
        )
        val modeUnion = assertIs<UnionType>(modeAlias.target)
        assertEquals(2, modeUnion.types.size)

        val colorAlias = assertIs<AliasType>(
            result.declarationIndex.declarations.single { it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Color" }.declaredType
        )
        val colorValues = assertIs<UnionType>(colorAlias.target).types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        assertEquals(setOf(1L, 2L, 3L), colorValues)

        val dirAlias = assertIs<AliasType>(
            result.declarationIndex.declarations.single { it.kind == DeclarationKind.TYPE_ALIAS && it.name == "Direction" }.declaredType
        )
        val dirKeys = assertIs<UnionType>(dirAlias.target).types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        assertEquals(setOf("UP", "DOWN"), dirKeys)
    }

    @Test
    fun parsesFieldVisibilityIndexedAndLiteralKeys() {
        val source = """
            ---@class Config
            ---@field public host string
            ---@field private secret? string
            ---@field protected port integer
            ---@field package internal boolean
            ---@field [integer] string
            ---@field ["foo-bar"]? number
            local Config = {}
        """.trimIndent()

        val chunk = LuaParser(LuaVersion.LUA_5_4).parse(source)
        val comments = CommentAttachPass().attach(chunk)
        val doc = assertNotNull(comments.attachments.first().docComment)
        val fieldTags = doc.tags.filterIsInstance<FieldTagSyntax>()
        assertEquals(6, fieldTags.size)

        assertEquals("public", fieldTags[0].visibility)
        assertEquals("host", fieldTags[0].name)
        assertEquals("private", fieldTags[1].visibility)
        assertEquals(true, fieldTags[1].optional)
        assertEquals("protected", fieldTags[2].visibility)
        assertEquals("package", fieldTags[3].visibility)

        // Indexed field
        assertEquals(true, fieldTags[4].isIndexed)
        assertEquals("integer", fieldTags[4].keyTypeText)
        assertEquals("string", fieldTags[4].typeText)

        // Literal-key field unquoted
        assertEquals(false, fieldTags[5].isIndexed)
        assertEquals("foo-bar", fieldTags[5].name)
        assertEquals(true, fieldTags[5].optional)
        assertEquals("number", fieldTags[5].typeText)

        // Bound class keeps real fields (including unquoted "foo-bar") without bogus "[integer]" field name
        val resolved = TypeResolver().resolve(BinderPass().bind(chunk, comments))
        val configClass = assertIs<ClassType>(
            resolved.declarationIndex.declarations.single { it.kind == DeclarationKind.CLASS && it.name == "Config" }.declaredType
        )
        assertEquals(setOf("host", "secret", "port", "internal", "foo-bar"), configClass.fields.keys)
        assertEquals("number | nil", configClass.fields.getValue("foo-bar").displayName)
    }

    @Test
    fun parsesAndResolvesVarargCastGenericDefaultsAndMultiReturn() {
        val source = """
            ---@generic T, U: string = "default"
            ---@param first T
            ---@param second? U
            ---@vararg integer
            ---@return boolean ok
            ---@return string? err
            ---@overload async fun(first: string): (boolean, string?)
            ---@deprecated use v2
            ---@async
            ---@nodiscard
            ---@diagnostic disable-next-line: unused-local
            local function run(first, second, ...)
                ---@cast first +nil
                ---@cast second -nil
                ---@cast first string
                return true, nil
            end
        """.trimIndent()

        val chunk = LuaParser(LuaVersion.LUA_5_4).parse(source)
        val comments = CommentAttachPass().attach(chunk)
        val resolved = TypeResolver().resolve(BinderPass().bind(chunk, comments))

        val fn = resolved.declarationIndex.declarations.single { it.kind == DeclarationKind.FUNCTION && it.name == "run" }
        val fnType = assertIs<FunctionType>(fn.declaredType)
        assertEquals(2, fnType.typeParameters.size)
        val uParam = fnType.typeParameters[1]
        assertEquals("U", uParam.name)
        assertSame(PrimitiveType.STRING, uParam.constraint)
        assertEquals(LiteralType("default", PrimitiveType.STRING), uParam.defaultType)

        // @vararg integer resolves onto the `...` parameter
        val varargParam = fnType.parameters.last()
        assertEquals("...", varargParam.name)
        assertTrue(varargParam.vararg)
        assertEquals(VarargType(PrimitiveType.NUMBER), varargParam.type)

        // Multiple @return lines combine into MultiReturnType(boolean, string | nil)
        val ret = assertIs<MultiReturnType>(fnType.returnType)
        assertEquals(2, ret.types.size)
        assertSame(PrimitiveType.BOOLEAN, ret.types[0])
        assertEquals("string | nil", ret.types[1].displayName)

        // @overload async fun(...) resolves cleanly
        val overloads = fn.documentation?.resolvedOverloadTypes.orEmpty()
        assertEquals(1, overloads.size)
        assertIs<MultiReturnType>(overloads.single().returnType)

        // @vararg, @deprecated, @async, @nodiscard, @diagnostic all attach cleanly
        val fnTags = fn.documentation?.docComment?.tags.orEmpty()
        assertTrue(fnTags.any { it is VarargTagSyntax && it.typeText == "integer" })
        assertTrue(fnTags.any { it is UnknownTagSyntax && it.tagName == "deprecated" })
        assertTrue(fnTags.any { it is UnknownTagSyntax && it.tagName == "async" })
        assertTrue(fnTags.any { it is UnknownTagSyntax && it.tagName == "nodiscard" })
        assertTrue(fnTags.any { it is UnknownTagSyntax && it.tagName == "diagnostic" })

        // @cast tags parsed with proper CastMode
        val castTags = comments.attachments.flatMap { it.docComment?.tags.orEmpty() }.filterIsInstance<CastTagSyntax>()
        assertEquals(3, castTags.size)
        assertEquals(CastMode.ADD, castTags[0].mode)
        assertEquals("nil", castTags[0].typeText)
        assertEquals(CastMode.REMOVE, castTags[1].mode)
        assertEquals("nil", castTags[1].typeText)
        assertEquals(CastMode.REPLACE, castTags[2].mode)
        assertEquals("string", castTags[2].typeText)
    }

    @Test
    fun parsesMultiTypeWithLongDescriptionsAndAdvancedTypeExpressions() {
        val result = bindAndResolve(
            """
            ---@class Settings
            ---@field host string
            ---@field port integer

            ---@alias SettingKey keyof Settings
            ---@alias HostType Settings["host"]
            ---@alias Pair [string, integer]
            ---@alias FirstOfPair Pair[1]
            ---@alias NonNilString (string | nil) - nil
            ---@alias AsyncHandler async fun(self: Settings, ...: any): (boolean, string?)
            ---@alias NestedCb fun(cb: fun(a: string): boolean, x: integer): void
            ---@alias UnionArray (string | integer)[]
            ---@alias LiteralSet "ok" | 'err' | 0 | 1 | true
            ---@alias TableLit { [string]: number, a: integer, b?: boolean, }

            ---@type boolean, string this is a very long trailing prose description with well over eight words explaining both variables
            local ok, err = true, "none"
            """.trimIndent()
        )

        fun aliasTarget(name: String) = assertIs<AliasType>(
            result.declarationIndex.declarations.single { it.kind == DeclarationKind.TYPE_ALIAS && it.name == name }.declaredType
        ).target

        // keyof Settings -> "host" | "port"
        val keys = assertIs<UnionType>(aliasTarget("SettingKey")).types.filterIsInstance<LiteralType>().map { it.value }.toSet()
        assertEquals(setOf("host", "port"), keys)

        // Settings["host"] -> string
        assertSame(PrimitiveType.STRING, aliasTarget("HostType"))

        // Pair[1] -> string (1-based Lua tuple indexing)
        assertSame(PrimitiveType.STRING, aliasTarget("FirstOfPair"))

        // (string | nil) - nil -> string
        assertSame(PrimitiveType.STRING, aliasTarget("NonNilString"))

        // async fun(self: Settings, ...: any): (boolean, string?)
        val asyncFn = assertIs<FunctionType>(aliasTarget("AsyncHandler"))
        assertEquals(2, asyncFn.parameters.size)
        assertIs<MultiReturnType>(asyncFn.returnType)

        // fun(cb: fun(a: string): boolean, x: integer): void — inner fun doesn't greedily eat `, x: integer`
        val nestedCb = assertIs<FunctionType>(aliasTarget("NestedCb"))
        assertEquals(2, nestedCb.parameters.size)
        assertEquals("cb", nestedCb.parameters[0].name)
        assertEquals("x", nestedCb.parameters[1].name)

        // (string | integer)[]
        val unionArr = assertIs<ArrayType>(aliasTarget("UnionArray"))
        assertIs<UnionType>(unionArr.elementType)

        // "ok" | 'err' | 0 | 1 | true
        val lits = assertIs<UnionType>(aliasTarget("LiteralSet"))
        assertEquals(5, lits.types.size)

        // { [string]: number, a: integer, b?: boolean, } (including trailing comma)
        val tbl = assertIs<TableType>(aliasTarget("TableLit"))
        assertEquals(setOf("a", "b"), tbl.fields.keys)
        assertSame(PrimitiveType.STRING, tbl.indexSignature?.keyType)
        assertSame(PrimitiveType.NUMBER, tbl.indexSignature?.valueType)

        // Multi-local @type with >8-word description maps BOTH locals
        val okLocal = result.declarationIndex.declarations.single { it.kind == DeclarationKind.LOCAL && it.name == "ok" }
        val errLocal = result.declarationIndex.declarations.single { it.kind == DeclarationKind.LOCAL && it.name == "err" }
        assertSame(PrimitiveType.BOOLEAN, okLocal.declaredType)
        assertSame(PrimitiveType.STRING, errLocal.declaredType)
    }

    @Test
    fun typeSyntaxParserAndRendererRoundTripNewConstructs() {
        val keyOf = assertIs<KeyOfTypeSyntax>(TypeSyntaxParser.parse("keyof Config"))
        assertEquals("keyof Config", TypeSyntaxRenderer.render(keyOf))

        val indexed = assertIs<IndexedAccessTypeSyntax>(TypeSyntaxParser.parse("MT['__index']"))
        assertEquals("MT['__index']", TypeSyntaxRenderer.render(indexed))

        val subtraction = assertIs<SubtractionTypeSyntax>(TypeSyntaxParser.parse("V - nil"))
        assertEquals("V - nil", TypeSyntaxRenderer.render(subtraction))

        val asyncFn = assertIs<FunctionTypeSyntax>(TypeSyntaxParser.parse("async fun<...P>(f: async fun(...P): ...): (boolean, string?)"))
        assertTrue(asyncFn.isAsync)
        assertEquals(1, asyncFn.typeParameters.size)
        assertTrue(asyncFn.typeParameters.single().vararg)
        assertTrue(TypeSyntaxRenderer.render(asyncFn).startsWith("async fun<...P>("))
    }
}
