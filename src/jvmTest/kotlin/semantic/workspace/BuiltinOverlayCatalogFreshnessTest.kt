package semantic.workspace

import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceEngine
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceModuleGraphBuilder
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceModuleResolver
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
import io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlayCatalogCodec
import io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlayLoader
import io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlayResourceAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BuiltinOverlayCatalogFreshnessTest {
    @Test
    fun precompiled_catalog_decodes_identically_to_canonical_source_compilation_for_all_versions() {
        val rawCatalog = assertNotNull(
            BuiltinOverlayResourceAccess.readTextOrNull(BuiltinOverlayLoader.PRECOMPILED_CATALOG_RESOURCE),
            "Precompiled catalog resource ${BuiltinOverlayLoader.PRECOMPILED_CATALOG_RESOURCE} must exist."
        )
        assertTrue(rawCatalog.isNotBlank(), "Precompiled catalog must not be blank.")

        var totalCanonicalMs = 0.0
        var totalDecodeMs = 0.0

        LuaVersion.entries.forEach { version ->
            val decodeStart = System.nanoTime()
            val decoded = assertNotNull(
                BuiltinOverlayLoader.decodePrecompiledCore(version),
                "Precompiled catalog must include $version."
            )
            totalDecodeMs += (System.nanoTime() - decodeStart) / 1_000_000.0

            // Before any caller inspects documentFacts/semanticFile, nothing should be materialized.
            decoded.providerModules.values.forEach { provider ->
                assertFalse(
                    provider.file.isDocumentFactsMaterialized,
                    "Precompiled $version module ${provider.moduleName} must keep documentFacts lazy."
                )
                assertFalse(
                    provider.file.isSemanticFileMaterialized,
                    "Precompiled $version module ${provider.moduleName} must keep semanticFile lazy."
                )
            }
            assertFalse(decoded.globals.file.isDocumentFactsMaterialized)
            assertFalse(decoded.globals.file.isSemanticFileMaterialized)

            val canonicalStart = System.nanoTime()
            val canonical = BuiltinOverlayLoader.compileCanonicalCore(version)
            totalCanonicalMs += (System.nanoTime() - canonicalStart) / 1_000_000.0

            assertEquals(canonical.version, decoded.version)
            assertEquals(
                canonical.providerModules.keys.toList(),
                decoded.providerModules.keys.toList(),
                "$version provider module paths and order must match canonical compilation."
            )

            canonical.providerModules.forEach { (path, canonicalProvider) ->
                val decodedProvider = assertNotNull(decoded.providerModules[path])
                assertEquals(canonicalProvider.moduleName, decodedProvider.moduleName, "$version $path moduleName")
                assertEagerFileFieldsEqual("$version $path", canonicalProvider.file, decodedProvider.file)
            }

            assertEquals(canonical.globals.path, decoded.globals.path, "$version globals path")
            assertEquals(canonical.globals.globalNames, decoded.globals.globalNames, "$version globalNames")
            assertEquals(canonical.globals.moduleFieldNames, decoded.globals.moduleFieldNames, "$version moduleFieldNames")
            assertEquals(canonical.globals.metadataFingerprint, decoded.globals.metadataFingerprint, "$version metadataFingerprint")
            assertEagerFileFieldsEqual("$version _G", canonical.globals.file, decoded.globals.file)
        }

        println(
            "BuiltinOverlayCatalogFreshnessTest: precompiled size=${rawCatalog.length} chars, " +
                "totalDecodeMs=${"%.2f".format(totalDecodeMs)}ms, totalCanonicalCompileMs=${"%.2f".format(totalCanonicalMs)}ms"
        )
    }

    @Test
    fun cold_catalog_decode_completes_under_200ms_on_jvm() {
        val rawCatalog = assertNotNull(
            BuiltinOverlayResourceAccess.readTextOrNull(BuiltinOverlayLoader.PRECOMPILED_CATALOG_RESOURCE)
        )
        val startNs = System.nanoTime()
        val decodedCatalog = BuiltinOverlayCatalogCodec.decodeCatalog(rawCatalog)
        val decodedVersions = LuaVersion.entries.map { version ->
            assertNotNull(decodedCatalog.overlayFor(version), "Missing $version in precompiled catalog")
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        println("Cold catalog decode (Base64 + all 3 versions): ${"%.2f".format(elapsedMs)}ms")

        assertEquals(LuaVersion.entries.size, decodedVersions.size)
        assertTrue(
            elapsedMs < 200.0,
            "Cold precompiled catalog decode took ${"%.2f".format(elapsedMs)}ms (budget: <200ms)."
        )
    }

    @Test
    fun graph_builder_and_module_resolver_never_materialize_lazy_builtin_files() {
        val decoded = assertNotNull(BuiltinOverlayLoader.decodePrecompiledCore(LuaVersion.ANDROLUA_5_3))
        val mainPath = VirtualPath.of("main.lua")
        val mainSource = """
            local math = require("math")
            local io = require("io")
            local luajava = require("luajava")
            local value = math.abs(-1)
            return value
        """.trimIndent()
        val workspaceResult = LuaWorkspaceEngine().build(
            LuaWorkspaceInput(
                files = mapOf(mainPath to mainSource),
                standardLibraryOverlayVersion = LuaVersion.ANDROLUA_5_3
            )
        )
        val userFiles = workspaceResult.snapshot.files
        val graph = WorkspaceModuleGraphBuilder.build(userFiles, decoded)
        val snapshot = WorkspaceSnapshot(files = userFiles, builtinOverlay = decoded, graph = graph)
        val resolver = WorkspaceModuleResolver(snapshot)

        val resolvedMath = assertNotNull(resolver.resolveRequire(mainPath, "math"))
        assertNotNull(resolver.exportedMember(resolvedMath.provider.path, "abs"))
        val resolvedIo = assertNotNull(resolver.resolveRequire(mainPath, "io"))
        assertNotNull(resolver.exportedMember(resolvedIo.provider.path, "open"))
        val resolvedLuajava = assertNotNull(resolver.resolveRequire(mainPath, "luajava"))
        assertNotNull(resolver.exportedMember(resolvedLuajava.provider.path, "bindClass"))

        decoded.providerModules.values.forEach { provider ->
            assertFalse(
                provider.file.isDocumentFactsMaterialized,
                "Graph/resolver materialized documentFacts for builtin ${provider.moduleName}"
            )
            assertFalse(
                provider.file.isSemanticFileMaterialized,
                "Graph/resolver materialized semanticFile for builtin ${provider.moduleName}"
            )
        }
        assertFalse(decoded.globals.file.isDocumentFactsMaterialized)
        assertFalse(decoded.globals.file.isSemanticFileMaterialized)

        // Materializing one file on demand works transparently without touching siblings.
        val mathProvider = decoded.providerModules.values.single { it.moduleName == "math" }
        assertNotNull(mathProvider.file.documentFacts)
        assertTrue(mathProvider.file.isDocumentFactsMaterialized)
        assertFalse(mathProvider.file.isSemanticFileMaterialized)
        assertNotNull(mathProvider.file.semanticFile)
        assertTrue(mathProvider.file.isSemanticFileMaterialized)

        val stringProvider = decoded.providerModules.values.single { it.moduleName == "string" }
        assertFalse(stringProvider.file.isDocumentFactsMaterialized)
        assertFalse(stringProvider.file.isSemanticFileMaterialized)
    }

    private fun assertEagerFileFieldsEqual(
        label: String,
        expected: WorkspaceSnapshot.FileSnapshot,
        actual: WorkspaceSnapshot.FileSnapshot
    ) {
        assertEquals(expected.cacheKey, actual.cacheKey, "$label cacheKey")
        assertEquals(expected.factsSignature, actual.factsSignature, "$label factsSignature")
        assertEquals(expected.publicFingerprint, actual.publicFingerprint, "$label publicFingerprint")
        assertEquals(expected.moduleExportSurface, actual.moduleExportSurface, "$label moduleExportSurface")
    }
}
