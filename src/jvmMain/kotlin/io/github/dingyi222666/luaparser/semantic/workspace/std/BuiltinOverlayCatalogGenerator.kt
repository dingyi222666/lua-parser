package io.github.dingyi222666.luaparser.semantic.workspace.std

import io.github.dingyi222666.luaparser.parser.LuaVersion
import java.io.File

/**
 * Generates the precompiled compact builtin overlay catalog (`precompiled-catalog.b64`)
 * from canonical source compilation of all [LuaVersion] core overlays.
 *
 * Run via JVM `main(args)` whenever builtin `.lua` resources under
 * `src/commonMain/resources/io/github/dingyi222666/luaparser/semantic/workspace/` change.
 */
object BuiltinOverlayCatalogGenerator {
    private const val DEFAULT_OUTPUT_PATH =
        "src/commonMain/resources/io/github/dingyi222666/luaparser/semantic/workspace/std/precompiled-catalog.b64"

    @JvmStatic
    fun main(args: Array<String>) {
        val outputPath = args.firstOrNull() ?: DEFAULT_OUTPUT_PATH
        val startNs = System.nanoTime()
        val overlays = LuaVersion.entries.map { version ->
            BuiltinOverlayLoader.compileCanonicalCore(version)
        }
        val compileMs = (System.nanoTime() - startNs) / 1_000_000.0

        val encodeStartNs = System.nanoTime()
        val encoded = BuiltinOverlayCatalogCodec.encode(overlays)
        val encodeMs = (System.nanoTime() - encodeStartNs) / 1_000_000.0

        val target = File(outputPath)
        target.parentFile?.mkdirs()
        target.writeText(encoded)

        println(
            "Generated ${target.path}: ${encoded.length} chars " +
                "(canonical compile=${"%.1f".format(compileMs)}ms, encode=${"%.1f".format(encodeMs)}ms)"
        )
    }
}
