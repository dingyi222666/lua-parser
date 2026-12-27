package integration

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.*
import io.github.dingyi222666.luaparser.parser.ast.visitor.ASTVisitor
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot
import io.github.dingyi222666.luaparser.source.AST2Lua
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentSymbolCapabilities
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.eclipse.lsp4j.Position as LspPosition

/**
 * Wave 4 stress & regression suite covering:
 *  1. Real-world industrial Lua libraries (`src/jvmTest/resources/parser/upstream/realworld/`):
 *     Penlight, Luacheck, Inspect, Serpent, dkjson, Lume, Classic, Middleclass.
 *     Verifies strict Lua 5.3 parsing, zero-diagnostic recovery parsing, AST2Lua round-trip
 *     with structural AST equivalence, SemanticPipeline crash-freedom & timing audit, plus
 *     truncation recovery fuzzing.
 *  2. Advanced ALua+ & LuaJava multi-file corpus (`src/jvmTest/resources/integration/alua-plus-advanced/`):
 *     Canvas/LuaDrawable, Animators/Gestures/ViewPropertyAnimator, SharedPreferences/SQLite/File+defer,
 *     BroadcastReceiver/PendingIntent/Clipboard/Handler, WebView/LuaWebView/CookieManager/Uri,
 *     Lua 5.3 binary/bitops + all 12 ALua+ compound assignments + switch/when/continue/lambda/defer,
 *     and a complex nested `.aly` player overlay layout.
 *
 * All currently-passing assertions are locked 100% GREEN; newly discovered parser/semantic/interop
 * gaps are explicitly audited and tracked in `wave4_realworld_alua_gaps.md` for Wave 5 fixes.
 */
class RealWorldAndAdvancedAluaCorpusTddTest {

    // =========================================================================
    // 1. Real-World Industrial Lua Libraries
    // =========================================================================

    @Test
    fun realWorldLibrariesStrictRecoveryAst2LuaAndSemanticTiming() {
        // Warm up JIT before measuring per-file semantic timing
        repeat(3) {
            val warm = LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse("local a = 1; return a + 2")
            AST2Lua().asCode(warm)
            SemanticPipeline().analyze(warm)
        }

        val slowSemanticFiles = mutableListOf<String>()

        for (relPath in REALWORLD_STANDARD_LUA_PASSING_FILES) {
            val source = readRealWorldResource(relPath)

            // 1) Strict Lua 5.3 parse
            val strictChunk = LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(source)
            val strictBad = collectBadNodes(strictChunk)
            assertTrue(strictBad.isEmpty(), "Strict parse of $relPath produced bad AST nodes: $strictBad")

            // 2) Recovery parse must produce 0 diagnostics and 0 bad nodes
            val recoveryResult = LuaParser(LuaVersion.LUA_5_3, errorRecovery = true)
                .parseWithDiagnostics(source)
            assertEquals(
                emptyList(),
                recoveryResult.recoveryDiagnostics.map {
                    "L${it.range.start.line}:${it.range.start.column} ${it.message}"
                },
                "Recovery parse of strict-valid $relPath emitted false diagnostics"
            )
            val recoveryBad = collectBadNodes(recoveryResult.chunk)
            assertTrue(recoveryBad.isEmpty(), "Recovery parse of $relPath produced bad AST nodes: $recoveryBad")

            // 3) AST2Lua round-trip re-parse + comment-stripped structural equivalence
            assertAst2LuaRoundTrip(LuaVersion.LUA_5_3, "realworld/$relPath", strictChunk)

            // 4) SemanticPipeline crash-freedom + per-file timing check
            val t0 = System.nanoTime()
            SemanticPipeline().analyze(strictChunk)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            println("[RW-AUDIT][SEM-TIME] $relPath => ${elapsedMs}ms (${source.length}B)")
            if (elapsedMs > 100) {
                slowSemanticFiles += "$relPath (${elapsedMs}ms)"
            }
            assertTrue(elapsedMs < 2_000, "SemanticPipeline took ${elapsedMs}ms on $relPath (catastrophic hang?)")
        }

        println("[RW-AUDIT][SEM-OUTLIERS>100ms] count=${slowSemanticFiles.size}: $slowSemanticFiles")
    }

    @Test
    fun realWorldKnownParserGapAuditFiles() {
        // RW-GAP-01 is fixed: `penlight/stringx_spec.lua` and `penlight/xml_spec.lua` are now
        // locked inside `REALWORLD_STANDARD_LUA_PASSING_FILES` (24/24 strict + 0-diag recovery
        // + AST2Lua round-trip + SemanticPipeline).

        // RW-GAP-02: `luacheck/compound_operators.lua` is valid under ANDROLUA_5_3, rejects in
        // strict LUA_5_3, and recovers in LUA_5_3 recovery mode with diagnostics and 0 crashes.
        val compoundSrc = readRealWorldResource("luacheck/compound_operators.lua")
        val aluaChunk = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(compoundSrc)
        assertTrue(collectBadNodes(aluaChunk).isEmpty(), "compound_operators.lua must parse cleanly in ANDROLUA_5_3")
        val aluaRecovery = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parseWithDiagnostics(compoundSrc)
        assertEquals(emptyList(), aluaRecovery.recoveryDiagnostics, "compound_operators.lua must have 0 recovery diags in ANDROLUA_5_3")
        assertAst2LuaRoundTrip(LuaVersion.ANDROLUA_5_3, "realworld/luacheck/compound_operators.lua", aluaChunk)
        SemanticPipeline().analyze(aluaChunk)

        val lua53StrictErr = runCatching {
            LuaParser(LuaVersion.LUA_5_3, errorRecovery = false).parse(compoundSrc)
        }.exceptionOrNull()
        assertNotNull(lua53StrictErr, "compound_operators.lua must still fail in strict LUA_5_3")
        assertTrue(
            lua53StrictErr.message.orEmpty().contains("compound assignment statement is only supported in androlua 5.3"),
            "Unexpected strict LUA_5_3 error: ${lua53StrictErr.message}"
        )

        val lua53Recovery = LuaParser(LuaVersion.LUA_5_3, errorRecovery = true).parseWithDiagnostics(compoundSrc)
        assertTrue(
            lua53Recovery.recoveryDiagnostics.isNotEmpty(),
            "Expected >= 1 recovery diagnostic for compound_operators.lua under LUA_5_3"
        )
        assertTrue(
            lua53Recovery.recoveryDiagnostics.all {
                it.message.contains("compound assignment statement is only supported in androlua 5.3")
            },
            "Unexpected LUA_5_3 recovery diagnostics: ${lua53Recovery.recoveryDiagnostics}"
        )
        assertEquals(
            4,
            lua53Recovery.recoveryDiagnostics.size,
            "Expected 4 compound-assignment diagnostics (+=, -=, /=, *=) in compound_operators.lua"
        )
        SemanticPipeline().analyze(lua53Recovery.chunk)
    }

    @Test
    fun realWorldLibrariesTruncationRecoveryFuzzing() {
        val fuzzFiles = listOf(
            "luacheck/parser.lua",
            "luacheck/lexer.lua",
            "penlight/tablex.lua",
            "penlight/xml.lua",
            "ecosystem/dkjson.lua",
            "ecosystem/serpent.lua",
        )
        var totalCuts = 0
        for (relPath in fuzzFiles) {
            val source = readRealWorldResource(relPath)
            val steps = 100
            val offsets = (1..steps).map { (it.toLong() * source.length / steps).toInt() }.distinct()
            offsets.forEachIndexed { idx, cut ->
                totalCuts++
                val prefix = source.substring(0, cut)
                val t0 = System.nanoTime()
                val chunk = LuaParser(LuaVersion.LUA_5_3, errorRecovery = true).parse(prefix)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000
                assertTrue(elapsedMs < 2_000, "Potential hang (${elapsedMs}ms) truncating $relPath at $cut")
                if (idx % 20 == 0) {
                    SemanticPipeline().analyze(chunk)
                }
            }
        }
        assertTrue(totalCuts >= 550, "Expected >= 550 truncation cuts, ran $totalCuts")
    }

    // =========================================================================
    // 2. Advanced ALua+ & LuaJava Corpus — Parser, AST2Lua, SemanticPipeline
    // =========================================================================

    @Test
    fun advancedAluaCorpusStrictRecoveryAst2LuaAndSemantic() {
        val luaFiles = ADVANCED_ALUA_WORKSPACE_FILES.filter { it.endsWith(".lua") }
        assertTrue(luaFiles.size >= 8, "Expected at least 8 Lua files in advanced ALua+ corpus")

        val printer = AST2Lua()
        for (relPath in luaFiles) {
            val source = readAdvancedAluaResource(relPath)

            val strictChunk = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(source)
            val strictBad = collectBadNodes(strictChunk)
            assertTrue(strictBad.isEmpty(), "Strict parse of $relPath produced bad nodes: $strictBad")

            val recoveryRes = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                .parseWithDiagnostics(source)
            assertEquals(
                emptyList(),
                recoveryRes.recoveryDiagnostics.map {
                    "L${it.range.start.line}:${it.range.start.column} ${it.message}"
                },
                "Recovery parse of $relPath produced false diagnostics"
            )
            assertTrue(collectBadNodes(recoveryRes.chunk).isEmpty(), "Recovery parse of $relPath produced bad nodes")

            val printed = printer.asCode(strictChunk)
            val reparsed = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true)
                .parseWithDiagnostics(printed)
            assertEquals(
                emptyList(),
                reparsed.recoveryDiagnostics.map { "L${it.range.start.line}:${it.range.start.column} ${it.message}" },
                "AST2Lua round-trip reparse failed on $relPath:\n$printed"
            )

            SemanticPipeline().analyze(strictChunk)
        }

        // Complex nested player_overlay.aly layout
        val alySource = readAdvancedAluaResource("layout/player_overlay.aly")
        val wrappedAly = "return $alySource"
        val strictAly = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(wrappedAly)
        assertTrue(collectBadNodes(strictAly).isEmpty(), "Strict parse of player_overlay.aly failed")
        val recAly = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = true).parseWithDiagnostics(wrappedAly)
        assertEquals(emptyList(), recAly.recoveryDiagnostics.map { it.message }, "Recovery parse of player_overlay.aly had diagnostics")
        val rawAly = LuaParser(LuaVersion.ANDROLUA_5_3, errorRecovery = false).parse(alySource)
        assertTrue(collectBadNodes(rawAly).isEmpty(), "Raw .aly parse of player_overlay.aly failed")
        SemanticPipeline().analyze(strictAly)
    }

    // =========================================================================
    // 3. Advanced ALua+ & LuaJava Corpus — Completions Audit
    // =========================================================================

    @Test
    fun advancedAluaCompletionsAuditAcrossAndroidAndAluaSurfaces() {
        val (snapshot, queries) = buildAdvancedWorkspaceSnapshot()
        val hasAndroidFramework = findAndroidDexFile() != null || File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH).isFile
        println("[RW-ALUA-AUDIT][ENV] hasAndroidFramework=$hasAndroidFramework androidDex=${findAndroidDexFile()?.path} androidJar=${JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH}")

        fun completeAfter(relPath: String, needle: String, occurrence: Int = 1): List<String> {
            val source = readAdvancedAluaResource(relPath)
            val pos = positionAfter(source, needle, occurrence)
            return queries.completions(VirtualPath.of(relPath), pos).map { it.label }
        }

        fun completeAt(relPath: String, needle: String, occurrence: Int = 1): List<String> {
            val source = readAdvancedAluaResource(relPath)
            val pos = positionOf(source, needle, occurrence)
            return queries.completions(VirtualPath.of(relPath), pos).map { it.label }
        }

        val probes = linkedMapOf<String, Pair<List<String>, List<String>>>(
            // Canvas & Drawable
            "Canvas (LuaDrawable param canvas.)" to (
                completeAfter("mods/canvas_drawable.lua", "canvas.") to
                    listOf("drawRoundRect", "drawPath", "drawCircle", "save", "restore")
                ),
            "Canvas (Canvas(bitmap) instance)" to (
                completeAfter("mods/canvas_drawable.lua", "  local frame = RectF(4, 4, sizePx - 4, sizePx - 4)\n  canvas.") to
                    listOf("drawOval", "drawPath", "drawRect", "drawBitmap")
                ),
            "Paint (LuaDrawable param paint.)" to (
                completeAfter("mods/canvas_drawable.lua", "paint.") to
                    listOf("setAntiAlias", "setStyle", "setShader", "setColor", "setStrokeWidth")
                ),
            "Paint (Paint(...) instance strokePaint.)" to (
                completeAfter("mods/canvas_drawable.lua", "strokePaint.") to
                    listOf("setStyle", "setStrokeWidth", "setColor", "setAntiAlias")
                ),
            "Path (wave.)" to (
                completeAfter("mods/canvas_drawable.lua", "wave.") to
                    listOf("moveTo", "quadTo", "lineTo", "close", "reset")
                ),
            "Color static" to (
                completeAfter("mods/canvas_drawable.lua", "Color.") to
                    listOf("parseColor", "rgb", "argb", "RED", "WHITE")
                ),
            "Bitmap static" to (
                completeAfter("mods/canvas_drawable.lua", "Bitmap.") to
                    listOf("createBitmap", "Config")
                ),
            "TypedValue static" to (
                completeAfter("mods/canvas_drawable.lua", "TypedValue.") to
                    listOf("applyDimension", "COMPLEX_UNIT_DIP")
                ),
            "Paint.Style enum" to (
                completeAfter("mods/canvas_drawable.lua", "Paint.Style.") to
                    listOf("FILL", "STROKE", "FILL_AND_STROKE")
                ),
            "Shader.TileMode enum" to (
                completeAfter("mods/canvas_drawable.lua", "Shader.TileMode.") to
                    listOf("CLAMP", "REPEAT", "MIRROR")
                ),
            "PorterDuff.Mode enum" to (
                completeAfter("mods/canvas_drawable.lua", "PorterDuff.Mode.") to
                    listOf("SRC_IN", "CLEAR", "MULTIPLY")
                ),

            // Animator & Gestures
            "ObjectAnimator static" to (
                completeAfter("mods/animator_and_gestures.lua", "ObjectAnimator.") to
                    listOf("ofFloat", "ofInt", "ofArgb")
                ),
            "ObjectAnimator instance (fadeIn.)" to (
                completeAfter("mods/animator_and_gestures.lua", "fadeIn.") to
                    listOf("setDuration", "start", "cancel", "setInterpolator")
                ),
            "ValueAnimator static" to (
                completeAfter("mods/animator_and_gestures.lua", "ValueAnimator.") to
                    listOf("ofInt", "ofFloat")
                ),
            "ValueAnimator instance (pulse.)" to (
                completeAfter("mods/animator_and_gestures.lua", "pulse.") to
                    listOf("setDuration", "setInterpolator", "start")
                ),
            "AnimatorSet instance (set.)" to (
                completeAfter("mods/animator_and_gestures.lua", "set.") to
                    listOf("playTogether", "setInterpolator", "addListener", "start")
                ),
            "VelocityTracker instance (tracker.)" to (
                completeAfter("mods/animator_and_gestures.lua", "tracker.") to
                    listOf("clear", "addMovement", "computeCurrentVelocity", "getXVelocity", "getYVelocity")
                ),
            "GestureDetector instance (detector.)" to (
                completeAfter("mods/animator_and_gestures.lua", "detector.") to
                    listOf("onTouchEvent")
                ),
            "MotionEvent static" to (
                completeAfter("mods/animator_and_gestures.lua", "MotionEvent.") to
                    listOf("ACTION_DOWN", "ACTION_MOVE", "ACTION_UP")
                ),
            "ViewPropertyAnimator fluent (view.animate():)" to (
                completeAfter("mods/animator_and_gestures.lua", "view.animate():") to
                    listOf("alpha", "translationY", "setDuration", "start")
                ),
            "ViewPropertyAnimator fluent chained (:alpha(targetAlpha):)" to (
                completeAfter("mods/animator_and_gestures.lua", "alpha(targetAlpha):") to
                    listOf("translationY", "setDuration", "start")
                ),
            "ViewPropertyAnimator fluent chained literal (:alpha(1.0):)" to (
                completeAfter("mods/animator_and_gestures.lua", "alpha(1.0):") to
                    listOf("translationY", "setDuration", "start")
                ),

            // Storage & SQLite
            "SharedPreferences (prefs.)" to (
                completeAfter("mods/storage_and_sqlite.lua", "prefs.") to
                    listOf("edit", "getString", "getInt", "getBoolean")
                ),
            "SharedPreferences.Editor fluent (prefs:edit()\\n    :)" to (
                completeAfter("mods/storage_and_sqlite.lua", "prefs:edit()\n    :") to
                    listOf("putString", "putInt", "putBoolean", "apply", "commit")
                ),
            "SharedPreferences.Editor fluent chained (:putString(...)\\n    :)" to (
                completeAfter("mods/storage_and_sqlite.lua", ":putString(\"last_stream_id\", streamId)\n    :") to
                    listOf("putInt", "putBoolean", "apply", "commit")
                ),
            "SQLiteDatabase static" to (
                completeAfter("mods/storage_and_sqlite.lua", "SQLiteDatabase.") to
                    listOf("openOrCreateDatabase", "create")
                ),
            "SQLiteDatabase instance (db.)" to (
                completeAfter("mods/storage_and_sqlite.lua", "db.") to
                    listOf("execSQL", "replace", "query", "close")
                ),
            "ContentValues instance (values.)" to (
                completeAfter("mods/storage_and_sqlite.lua", "values.") to
                    listOf("put", "clear", "size")
                ),
            "Cursor instance (cursor.)" to (
                completeAfter("mods/storage_and_sqlite.lua", "cursor.") to
                    listOf("moveToFirst", "moveToNext", "getColumnIndex", "getString", "getInt", "close")
                ),
            "File instance (file.)" to (
                completeAfter("mods/storage_and_sqlite.lua", "file.") to
                    listOf("exists", "getAbsolutePath", "length", "isFile")
                ),
            "BufferedReader instance (reader.)" to (
                completeAfter("mods/storage_and_sqlite.lua", "reader.") to
                    listOf("readLine", "close", "ready")
                ),
            "Base64 static" to (
                completeAfter("mods/storage_and_sqlite.lua", "Base64.") to
                    listOf("encodeToString", "decode", "NO_WRAP", "DEFAULT")
                ),
            "MessageDigest instance (digest.)" to (
                completeAfter("mods/storage_and_sqlite.lua", "digest.") to
                    listOf("update", "digest", "reset")
                ),

            // Service & Broadcast
            "IntentFilter instance (filter.)" to (
                completeAfter("mods/service_and_broadcast.lua", "filter.") to
                    listOf("addAction", "countActions")
                ),
            "Intent instance (intent.)" to (
                completeAfter("mods/service_and_broadcast.lua", "intent.", occurrence = 2) to
                    listOf("putExtra", "addFlags", "getAction", "setData")
                ),
            "PendingIntent static" to (
                completeAfter("mods/service_and_broadcast.lua", "PendingIntent.") to
                    listOf("getActivity", "getBroadcast", "FLAG_IMMUTABLE")
                ),
            "ClipData static" to (
                completeAfter("mods/service_and_broadcast.lua", "ClipData.") to
                    listOf("newPlainText")
                ),
            "Handler instance (mainHandler.)" to (
                completeAfter("mods/service_and_broadcast.lua", "mainHandler.") to
                    listOf("post", "postDelayed", "removeCallbacksAndMessages")
                ),

            // WebView & JS Bridge
            "Uri static" to (
                completeAfter("mods/webview_and_js_bridge.lua", "Uri.") to
                    listOf("parse", "fromFile", "encode")
                ),
            "Uri instance (parsed.)" to (
                completeAfter("mods/webview_and_js_bridge.lua", "parsed.") to
                    listOf("buildUpon", "getHost", "getPath", "toString")
                ),
            "Uri.Builder instance (builder.)" to (
                completeAfter("mods/webview_and_js_bridge.lua", "builder.") to
                    listOf("appendQueryParameter", "build", "path", "scheme")
                ),
            "URLEncoder static" to (
                completeAfter("mods/webview_and_js_bridge.lua", "URLEncoder.") to
                    listOf("encode")
                ),
            "WebView param (webView.)" to (
                completeAfter("mods/webview_and_js_bridge.lua", "webView.") to
                    listOf("getSettings", "setWebViewClient", "setWebChromeClient", "loadUrl")
                ),
            "WebSettings instance (settings.)" to (
                completeAfter("mods/webview_and_js_bridge.lua", "settings.") to
                    listOf("setJavaScriptEnabled", "setDomStorageEnabled", "setCacheMode")
                ),
            "CookieManager instance (cookies.)" to (
                completeAfter("mods/webview_and_js_bridge.lua", "cookies.") to
                    listOf("setAcceptCookie", "setCookie", "getCookie")
                ),
            "LuaWebView instance (lwv.)" to (
                completeAfter("mods/webview_and_js_bridge.lua", "lwv.") to
                    listOf("getSettings", "loadUrl")
                ),
            "getSystemService(CLIPBOARD_SERVICE) (clipboard.)" to (
                completeAfter("mods/webview_and_js_bridge.lua", "clipboard.") to
                    listOf("getPrimaryClip", "setPrimaryClip", "hasPrimaryClip")
                ),
            "getSystemService(CONNECTIVITY_SERVICE) (cm.)" to (
                completeAfter("mods/service_and_broadcast.lua", "cm.", occurrence = 2) to
                    listOf("getActiveNetworkInfo", "getAllNetworks")
                ),
            "getSystemService(NOTIFICATION_SERVICE) (nm.)" to (
                completeAfter("mods/service_and_broadcast.lua", "nm.") to
                    listOf("cancel", "notify", "cancelAll")
                ),

            // Layout IDs & ALY keys & Bitwise/Binary exports
            "Layout IDs in main.lua" to (
                completeAt("main.lua", "hdSwitch") to
                    listOf("overlayRoot", "playerCanvasHost", "progressSpinner", "statusBadgeTv", "timeLabelTv", "hdSwitch", "qualitySpinner", "bottomControlBar", "playPauseBtn", "seekSlider", "infoWebView")
                ),
            "Layout SeekBar (seekSlider.)" to (
                completeAfter("main.lua", "seekSlider.") to
                    listOf("setProgress", "getProgress", "setMax")
                ),
            "Layout Switch (hdSwitch.)" to (
                completeAfter("main.lua", "hdSwitch.") to
                    listOf("setChecked", "isChecked")
                ),
            "Layout WebView (infoWebView.)" to (
                completeAt("main.lua", "hdSwitch") to
                    listOf("infoWebView")
                ),
            "ALY SeekBar property keys" to (
                completeAt("layout/player_overlay.aly", "progress = 250") to
                    listOf("max", "progress", "id", "layout_width")
                ),
            "binaryKit module exports" to (
                completeAfter("main.lua", "binaryKit.") to
                    listOf("packFrame", "unpackFrame", "inspectUtf8Text", "accumulateAllCompoundOps")
                ),
            "string.pack / string.unpack" to (
                completeAfter("mods/binary_and_bitops.lua", "string.") to
                    listOf("pack", "unpack", "packsize")
                ),
            "utf8.codes / utf8.char" to (
                completeAfter("mods/binary_and_bitops.lua", "utf8.") to
                    listOf("codes", "char", "len")
                ),
        )

        for ((label, pair) in probes) {
            val (actual, expected) = pair
            val hit = expected.filter { it in actual }
            val missing = expected.filter { it !in actual }
            println("[RW-ALUA-AUDIT][COMPLETION] $label | total=${actual.size} | hit=$hit | missing=$missing")
        }

        // Hard assertions for JDK + Lua 5.3 + cross-file exports (always available)
        assertTrue(listOf("exists", "getAbsolutePath").all { it in probes.getValue("File instance (file.)").first })
        assertTrue(listOf("readLine", "close").all { it in probes.getValue("BufferedReader instance (reader.)").first })
        assertTrue(listOf("update", "digest").all { it in probes.getValue("MessageDigest instance (digest.)").first })
        assertTrue("encode" in probes.getValue("URLEncoder static").first)
        assertTrue(
            listOf("packFrame", "unpackFrame", "inspectUtf8Text", "accumulateAllCompoundOps")
                .all { it in probes.getValue("binaryKit module exports").first }
        )
        assertTrue(listOf("pack", "unpack").all { it in probes.getValue("string.pack / string.unpack").first })
        assertTrue(listOf("codes", "char").all { it in probes.getValue("utf8.codes / utf8.char").first })

        // Strict assertions for RW-GAP-03..07 corpus type probes + completions (unlocked in Wave 6)
        val targetAlphaHover = queries.hover(
            VirtualPath.of("mods/animator_and_gestures.lua"),
            positionOf(readAdvancedAluaResource("mods/animator_and_gestures.lua"), "targetAlpha", occurrence = 2)
        )
        println("[RW-ALUA-AUDIT][TYPE-PROBE] targetAlpha => ${targetAlphaHover?.typeInfo?.displayName}")
        val targetAlphaDisplay = targetAlphaHover?.typeInfo?.displayName
        assertNotNull(targetAlphaDisplay, "RW-GAP-03: expected hover type for targetAlpha")
        assertFalse(
            targetAlphaDisplay.contains("boolean"),
            "RW-GAP-03: targetAlpha must not leak boolean; got: $targetAlphaDisplay"
        )
        assertTrue(
            targetAlphaDisplay.contains("1.0") && targetAlphaDisplay.contains("0.0"),
            "RW-GAP-03: expected numeric literal union for targetAlpha; got: $targetAlphaDisplay"
        )

        val cursorHover = queries.hover(
            VirtualPath.of("mods/storage_and_sqlite.lua"),
            positionOf(readAdvancedAluaResource("mods/storage_and_sqlite.lua"), "cursor.moveToFirst")
        )
        println("[RW-ALUA-AUDIT][TYPE-PROBE] cursor (db.query) => ${cursorHover?.typeInfo?.displayName}")
        val infoWebViewHover = queries.hover(
            VirtualPath.of("main.lua"),
            positionOf(readAdvancedAluaResource("main.lua"), "infoWebView")
        )
        println("[RW-ALUA-AUDIT][TYPE-PROBE] infoWebView (.aly WebView) => ${infoWebViewHover?.typeInfo?.displayName}")

        if (hasAndroidFramework) {
            // RW-GAP-05: LuaDrawable callback parameter typing (canvas, paint)
            assertTrue(
                listOf("drawRoundRect", "drawPath", "drawCircle", "save", "restore")
                    .all { it in probes.getValue("Canvas (LuaDrawable param canvas.)").first },
                "RW-GAP-05: expected Canvas completions on LuaDrawable callback param canvas."
            )
            assertTrue(
                listOf("setAntiAlias", "setStyle", "setShader", "setColor", "setStrokeWidth")
                    .all { it in probes.getValue("Paint (LuaDrawable param paint.)").first },
                "RW-GAP-05: expected Paint completions on LuaDrawable callback param paint."
            )
            assertTrue(listOf("drawOval", "drawPath").all { it in probes.getValue("Canvas (Canvas(bitmap) instance)").first })
            assertTrue(listOf("setStyle", "setStrokeWidth", "setColor").all { it in probes.getValue("Paint (Paint(...) instance strokePaint.)").first })
            assertTrue(listOf("moveTo", "quadTo", "lineTo", "close").all { it in probes.getValue("Path (wave.)").first })
            assertTrue("parseColor" in probes.getValue("Color static").first)
            assertTrue("createBitmap" in probes.getValue("Bitmap static").first)
            assertTrue("applyDimension" in probes.getValue("TypedValue static").first)
            assertTrue(listOf("FILL", "STROKE", "FILL_AND_STROKE").all { it in probes.getValue("Paint.Style enum").first })
            assertTrue(listOf("CLAMP", "REPEAT", "MIRROR").all { it in probes.getValue("Shader.TileMode enum").first })
            assertTrue(listOf("SRC_IN", "CLEAR", "MULTIPLY").all { it in probes.getValue("PorterDuff.Mode enum").first })
            assertTrue("ofFloat" in probes.getValue("ObjectAnimator static").first)
            assertTrue("setDuration" in probes.getValue("ObjectAnimator instance (fadeIn.)").first)
            assertTrue("ofInt" in probes.getValue("ValueAnimator static").first)
            assertTrue("setDuration" in probes.getValue("ValueAnimator instance (pulse.)").first)
            assertTrue("playTogether" in probes.getValue("AnimatorSet instance (set.)").first)
            assertTrue("computeCurrentVelocity" in probes.getValue("VelocityTracker instance (tracker.)").first)
            assertTrue("onTouchEvent" in probes.getValue("GestureDetector instance (detector.)").first)
            assertTrue("ACTION_DOWN" in probes.getValue("MotionEvent static").first)
            assertTrue(listOf("alpha", "translationY", "setDuration", "start").all { it in probes.getValue("ViewPropertyAnimator fluent (view.animate():)").first })
            // RW-GAP-03: ViewPropertyAnimator fluent chaining with ternary targetAlpha
            assertTrue(
                listOf("translationY", "setDuration", "start")
                    .all { it in probes.getValue("ViewPropertyAnimator fluent chained (:alpha(targetAlpha):)").first },
                "RW-GAP-03: expected ViewPropertyAnimator completions after :alpha(targetAlpha):"
            )
            assertTrue(listOf("translationY", "setDuration", "start").all { it in probes.getValue("ViewPropertyAnimator fluent chained literal (:alpha(1.0):)").first })
            assertTrue(listOf("edit", "getString", "getInt", "getBoolean").all { it in probes.getValue("SharedPreferences (prefs.)").first })
            assertTrue(listOf("putString", "putInt", "putBoolean", "apply").all { it in probes.getValue("SharedPreferences.Editor fluent (prefs:edit()\\n    :)").first })
            assertTrue(listOf("putInt", "putBoolean", "apply").all { it in probes.getValue("SharedPreferences.Editor fluent chained (:putString(...)\\n    :)").first })
            assertTrue(listOf("execSQL", "replace", "query", "close").all { it in probes.getValue("SQLiteDatabase instance (db.)").first })
            assertTrue("put" in probes.getValue("ContentValues instance (values.)").first)
            // RW-GAP-04: Cursor from SQLiteDatabase.query(...) with Lua nil & table-array args
            assertTrue(
                cursorHover?.typeInfo?.displayName?.contains("Cursor") == true,
                "RW-GAP-04: expected Cursor hover for db.query(...); got: ${cursorHover?.typeInfo?.displayName}"
            )
            assertTrue(
                listOf("moveToFirst", "moveToNext", "getColumnIndex", "getString", "getInt", "close")
                    .all { it in probes.getValue("Cursor instance (cursor.)").first },
                "RW-GAP-04: expected Cursor completions on cursor."
            )
            assertTrue(listOf("encodeToString", "decode").all { it in probes.getValue("Base64 static").first })
            assertTrue("addAction" in probes.getValue("IntentFilter instance (filter.)").first)
            assertTrue(listOf("putExtra", "addFlags").all { it in probes.getValue("Intent instance (intent.)").first })
            assertTrue("getActivity" in probes.getValue("PendingIntent static").first)
            assertTrue("newPlainText" in probes.getValue("ClipData static").first)
            assertTrue("postDelayed" in probes.getValue("Handler instance (mainHandler.)").first)
            assertTrue("parse" in probes.getValue("Uri static").first)
            assertTrue("buildUpon" in probes.getValue("Uri instance (parsed.)").first)
            assertTrue("appendQueryParameter" in probes.getValue("Uri.Builder instance (builder.)").first)
            assertTrue(listOf("getSettings", "setWebViewClient", "setWebChromeClient", "loadUrl").all { it in probes.getValue("WebView param (webView.)").first })
            assertTrue(listOf("setJavaScriptEnabled", "setDomStorageEnabled", "setCacheMode").all { it in probes.getValue("WebSettings instance (settings.)").first })
            assertTrue(listOf("setAcceptCookie", "setCookie").all { it in probes.getValue("CookieManager instance (cookies.)").first })
            assertTrue(listOf("getSettings", "loadUrl").all { it in probes.getValue("LuaWebView instance (lwv.)").first })
            // RW-GAP-06: Context.getSystemService(Context.*_SERVICE) return-type narrowing
            assertTrue(
                listOf("getPrimaryClip", "setPrimaryClip", "hasPrimaryClip")
                    .all { it in probes.getValue("getSystemService(CLIPBOARD_SERVICE) (clipboard.)").first },
                "RW-GAP-06: expected ClipboardManager completions on clipboard."
            )
            assertTrue(
                listOf("getActiveNetworkInfo", "getAllNetworks")
                    .all { it in probes.getValue("getSystemService(CONNECTIVITY_SERVICE) (cm.)").first },
                "RW-GAP-06: expected ConnectivityManager completions on cm."
            )
            assertTrue(
                listOf("cancel", "notify", "cancelAll")
                    .all { it in probes.getValue("getSystemService(NOTIFICATION_SERVICE) (nm.)").first },
                "RW-GAP-06: expected NotificationManager completions on nm."
            )
            assertTrue(
                listOf("overlayRoot", "playerCanvasHost", "progressSpinner", "statusBadgeTv", "timeLabelTv", "hdSwitch", "qualitySpinner", "bottomControlBar", "playPauseBtn", "seekSlider", "infoWebView")
                    .all { it in probes.getValue("Layout IDs in main.lua").first }
            )
            assertTrue(listOf("setProgress", "getProgress").all { it in probes.getValue("Layout SeekBar (seekSlider.)").first })
            assertTrue(listOf("setChecked", "isChecked").all { it in probes.getValue("Layout Switch (hdSwitch.)").first })
            // RW-GAP-07: .aly layout WebView class resolution + ALY property key completions
            assertTrue(
                infoWebViewHover?.typeInfo?.displayName?.contains("WebView") == true,
                "RW-GAP-07: expected WebView hover for infoWebView; got: ${infoWebViewHover?.typeInfo?.displayName}"
            )
            assertTrue(
                "infoWebView" in probes.getValue("Layout WebView (infoWebView.)").first,
                "RW-GAP-07: expected infoWebView in layout completions"
            )
            assertTrue(
                listOf("max", "progress", "id", "layout_width")
                    .all { it in probes.getValue("ALY SeekBar property keys").first },
                "RW-GAP-07: expected ALY SeekBar property keys"
            )
        }

        assertNotNull(snapshot)
    }

    // =========================================================================
    // 4. Advanced ALua+ & LuaJava Corpus — Hover (Valid + Non-Symbol Zero-Leak)
    // =========================================================================

    @Test
    fun advancedAluaHoverValidSymbolsAndZeroNonSymbolLeaks() {
        withAdvancedService { service, uriOf ->
            val mainUri = uriOf("main.lua")
            val mainSrc = readAdvancedAluaResource("main.lua")
            val canvasUri = uriOf("mods/canvas_drawable.lua")
            val canvasSrc = readAdvancedAluaResource("mods/canvas_drawable.lua")
            val animUri = uriOf("mods/animator_and_gestures.lua")
            val animSrc = readAdvancedAluaResource("mods/animator_and_gestures.lua")
            val sqliteUri = uriOf("mods/storage_and_sqlite.lua")
            val sqliteSrc = readAdvancedAluaResource("mods/storage_and_sqlite.lua")
            val svcUri = uriOf("mods/service_and_broadcast.lua")
            val svcSrc = readAdvancedAluaResource("mods/service_and_broadcast.lua")
            val webUri = uriOf("mods/webview_and_js_bridge.lua")
            val webSrc = readAdvancedAluaResource("mods/webview_and_js_bridge.lua")
            val binUri = uriOf("mods/binary_and_bitops.lua")
            val binSrc = readAdvancedAluaResource("mods/binary_and_bitops.lua")

            val validProbes = listOf(
                Triple(mainUri, mainSrc, "seekSlider") to "seekSlider layout global",
                Triple(mainUri, mainSrc, "hdSwitch") to "hdSwitch layout global",
                Triple(mainUri, mainSrc, "infoWebView") to "infoWebView layout global",
                Triple(mainUri, mainSrc, "packFrame") to "binaryKit.packFrame member",
                Triple(canvasUri, canvasSrc, "parseColor") to "Color.parseColor static method",
                Triple(canvasUri, canvasSrc, "drawOval") to "canvas.drawOval method",
                Triple(animUri, animSrc, "ofFloat") to "ObjectAnimator.ofFloat static method",
                Triple(animUri, animSrc, "playTogether") to "AnimatorSet.playTogether method",
                Triple(sqliteUri, sqliteSrc, "openOrCreateDatabase") to "SQLiteDatabase.openOrCreateDatabase",
                Triple(sqliteUri, sqliteSrc, "readLine") to "BufferedReader.readLine method",
                Triple(svcUri, svcSrc, "mainHandler.postDelayed") to "Handler.postDelayed method",
                Triple(webUri, webSrc, "buildUpon") to "Uri.buildUpon method",
                Triple(binUri, binSrc, "accumulateAllCompoundOps") to "M.accumulateAllCompoundOps",
            )

            val nullValidHovers = mutableListOf<String>()
            for ((probe, desc) in validProbes) {
                val (uri, src, needle) = probe
                val pos = if (needle.contains('.')) {
                    val memberOffset = needle.indexOf('.') + 1
                    val p = positionOf(src, needle)
                    LspPosition(p.line - 1, p.column - 1 + memberOffset)
                } else {
                    lspPositionOf(src, needle)
                }
                val hover = hoverText(service, uri, pos.line, pos.character)
                println("[RW-ALUA-AUDIT][HOVER-VALID] $desc ($needle) => ${hover?.replace("\n", " | ")?.take(140)}")
                if (hover == null) nullValidHovers += "$desc ($needle)"
            }
            println("[RW-ALUA-AUDIT][HOVER-VALID-NULLS] count=${nullValidHovers.size}: $nullValidHovers")

            // Non-symbol positions MUST return null
            val nonSymbolChecks = listOf(
                Triple(mainUri, lspLineOf(mainSrc, "local streamId") - 1, 0) to "blank line in main.lua",
                Triple(mainUri, lspLineOf(mainSrc, "local streamId"), 0) to "'local' keyword in main.lua",
                Triple(mainUri, lspLineOf(mainSrc, "function onDestroy()"), 0) to "'function' keyword in main.lua",
                Triple(canvasUri, lspLineOf(canvasSrc, "  local metrics ="), 0) to "indentation in canvas_drawable.lua",
                Triple(animUri, lspLineOf(animSrc, "  view.animate():alpha"), animSrc.lineText(lspLineOf(animSrc, "  view.animate():alpha")).indexOf(':')) to "':' in fluent chain",
                Triple(sqliteUri, lspLineOf(sqliteSrc, "  defer db.close()"), 2) to "'defer' keyword in storage_and_sqlite.lua",
                Triple(sqliteUri, lspLineOf(sqliteSrc, "  local values = ContentValues()"), sqliteSrc.lineText(lspLineOf(sqliteSrc, "  local values = ContentValues()")).indexOf('=')) to "'=' punctuation",
                Triple(binUri, lspLineOf(binSrc, "    switch (v & 3) do"), 4) to "'switch' keyword in binary_and_bitops.lua",
                Triple(binUri, lspLineOf(binSrc, "      case 0 then"), 6) to "'case' keyword in binary_and_bitops.lua",
                Triple(binUri, lspLineOf(binSrc, "      continue"), 6) to "'continue' keyword in binary_and_bitops.lua",
                Triple(binUri, lspLineOf(binSrc, "    when v > 50"), 4) to "'when' keyword in binary_and_bitops.lua",
                Triple(binUri, lspLineOf(binSrc, "  defer cleanupRan = true"), 2) to "'defer' keyword in binary_and_bitops.lua",
                Triple(binUri, lspLineOf(binSrc, "---@class PacketHeader"), 0) to "doc comment line in binary_and_bitops.lua",
            )

            val leakedHovers = mutableListOf<String>()
            for ((loc, desc) in nonSymbolChecks) {
                val (uri, line, col) = loc
                if (line < 0 || col < 0) continue
                val got = hoverText(service, uri, line, col)
                if (got != null) {
                    val entry = "$desc (L${line + 1}:C${col + 1}) leaked => ${got.replace("\n", " | ").take(100)}"
                    leakedHovers += entry
                    println("[RW-ALUA-AUDIT][HOVER-LEAK] $entry")
                }
            }
            println("[RW-ALUA-AUDIT][HOVER-NONSYMBOL-LEAKS] count=${leakedHovers.size}")
            assertTrue(nullValidHovers.isEmpty(), "Missing hovers on valid symbols:\n${nullValidHovers.joinToString("\n")}")
            assertTrue(leakedHovers.isEmpty(), "Non-symbol hover leaks:\n${leakedHovers.joinToString("\n")}")
        }
    }

    // =========================================================================
    // 5. Advanced ALua+ & LuaJava Corpus — Workspace Diagnostics Audit
    // =========================================================================

    @Test
    fun advancedAluaDiagnosticsAuditAcrossWorkspace() {
        withAdvancedService { service, uriOf ->
            var total = 0
            val errors = mutableListOf<String>()
            val warnings = mutableListOf<String>()
            for (relPath in ADVANCED_ALUA_WORKSPACE_FILES) {
                val uri = uriOf(relPath)
                val diags = service.diagnosticsForUri(uri).diagnostics
                total += diags.size
                println("[RW-ALUA-AUDIT][DIAG-FILE] $relPath => count=${diags.size}")
                for (d in diags) {
                    val code = if (d.code?.isLeft == true) d.code.left else d.code?.right?.toString()
                    val line = "$relPath:L${d.range.start.line + 1}:C${d.range.start.character + 1} [${d.severity}][$code] ${d.message}"
                    println("[RW-ALUA-AUDIT][DIAG] $line")
                    if (d.severity == org.eclipse.lsp4j.DiagnosticSeverity.Error) {
                        errors += line
                    } else {
                        warnings += line
                    }
                }
            }
            println("[RW-ALUA-AUDIT][DIAG-SUMMARY] total=$total errors=${errors.size} nonErrors=${warnings.size}")
            assertTrue(errors.isEmpty(), "Expected 0 Error diagnostics across advanced ALua+ corpus; got:\n${errors.joinToString("\n")}")
            assertEquals(0, total, "Expected 0 total diagnostics across advanced ALua+ corpus; got:\n${(errors + warnings).joinToString("\n")}")
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun withAdvancedService(block: (LuaLanguageService, (String) -> String) -> Unit) {
        val tempRoot: Path = Files.createTempDirectory("alua-plus-advanced-ws-")
        val uris = linkedMapOf<String, String>()
        val service = LuaLanguageService(initialWorkspaceMetadata = buildCorpusMetadata())
        try {
            for (relPath in ADVANCED_ALUA_WORKSPACE_FILES) {
                val target = tempRoot.resolve(relPath)
                target.parent?.createDirectories()
                target.writeText(readAdvancedAluaResource(relPath))
                uris[relPath] = target.toUri().toString()
            }
            service.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(tempRoot.toUri().toString(), "alua-plus-advanced"))
                    capabilities = ClientCapabilities().apply {
                        textDocument = TextDocumentClientCapabilities().apply {
                            documentSymbol = DocumentSymbolCapabilities().apply {
                                hierarchicalDocumentSymbolSupport = true
                            }
                        }
                    }
                }
            )
            check(service.awaitWorkspaceReady()) { "Background workspace build did not finish" }
            val ordered = ADVANCED_ALUA_WORKSPACE_FILES.sortedBy { if (it.endsWith(".aly")) 0 else 1 }
            for (relPath in ordered) {
                val uri = uris.getValue(relPath)
                service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "lua", 1, readAdvancedAluaResource(relPath))))
            }
            block(service) { relPath -> uris.getValue(relPath) }
        } finally {
            service.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    private fun buildAdvancedWorkspaceSnapshot(): Pair<WorkspaceSnapshot, LuaWorkspaceQueryFacade> {
        val files = linkedMapOf<VirtualPath, String>()
        for (relPath in ADVANCED_ALUA_WORKSPACE_FILES) {
            files[VirtualPath.of(relPath)] = readAdvancedAluaResource(relPath)
        }
        val result = JvmWorkspaceEngine().build(
            LuaWorkspaceInput(
                files = files,
                metadata = buildCorpusMetadata(),
            )
        )
        return result.snapshot to LuaWorkspaceQueryFacade(result.snapshot)
    }

    private fun buildCorpusMetadata(): Map<String, String> = buildMap {
        findAndroidDexFile()?.let { put(JvmWorkspaceConfiguration.ANDROID_DEX_METADATA_KEY, it.path) }
            ?: File(JvmWorkspaceConfiguration.DEFAULT_ANDROID_JAR_PATH)
                .takeIf(File::isFile)
                ?.let { put(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY, it.path) }
    }

    private fun readRealWorldResource(relPath: String): String {
        val path = "/parser/upstream/realworld/$relPath"
        val stream = checkNotNull(javaClass.getResourceAsStream(path)) { "Missing real-world corpus resource: $path" }
        return stream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
    }

    private fun readAdvancedAluaResource(relPath: String): String {
        val path = "/integration/alua-plus-advanced/$relPath"
        val stream = checkNotNull(javaClass.getResourceAsStream(path)) { "Missing advanced ALua+ resource: $path" }
        return stream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
    }

    private fun hoverText(service: LuaLanguageService, uri: String, line: Int, character: Int): String? {
        val hover: Hover = service.hover(HoverParams(TextDocumentIdentifier(uri), LspPosition(line, character)))
            ?: return null
        val contents = hover.contents ?: return null
        return if (contents.isRight) {
            contents.right?.value
        } else {
            contents.left?.joinToString("\n") { it.toString() }
        }
    }

    private fun lspLineOf(source: String, needle: String): Int =
        source.lines().indexOfFirst { it.contains(needle) }

    private fun String.lineText(zeroBasedLine: Int): String = lines().getOrElse(zeroBasedLine) { "" }

    private fun positionOf(source: String, needle: String, occurrence: Int = 1): Position =
        offsetToOneBasedPosition(source, indexOfOccurrence(source, needle, occurrence))

    private fun positionAfter(source: String, needle: String, occurrence: Int = 1): Position =
        offsetToOneBasedPosition(source, indexOfOccurrence(source, needle, occurrence) + needle.length)

    private fun lspPositionOf(source: String, needle: String, occurrence: Int = 1): LspPosition {
        val p = positionOf(source, needle, occurrence)
        return LspPosition(p.line - 1, p.column - 1)
    }

    private fun indexOfOccurrence(source: String, needle: String, occurrence: Int): Int {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            check(idx >= 0) { "Needle '$needle' (occurrence #$occurrence) not found" }
            from = idx + needle.length
        }
        return idx
    }

    private fun offsetToOneBasedPosition(source: String, offset: Int): Position {
        var line = 1
        var col = 1
        for (i in 0 until offset.coerceAtMost(source.length)) {
            if (source[i] == '\n') {
                line++
                col = 1
            } else {
                col++
            }
        }
        return Position(line, col)
    }

    private fun assertAst2LuaRoundTrip(version: LuaVersion, label: String, original: ChunkNode) {
        val printed = AST2Lua().asCode(original)
        val reparsed = LuaParser(version, errorRecovery = false).parse(printed)
        assertEquals(
            renderShapeWithoutComments(original),
            renderShapeWithoutComments(reparsed),
            "AST2Lua round-trip AST mismatch for $label",
        )
    }

    private fun collectBadNodes(chunk: ChunkNode): List<String> {
        val bad = mutableListOf<String>()
        val visitor = object : ASTVisitor<Unit> {
            private fun record(node: BaseASTNode) {
                if (node.bad) bad += "${node::class.simpleName}@L${node.range.start.line}:${node.range.start.column}"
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

    private fun renderShapeWithoutComments(node: BaseASTNode): String = when (node) {
        is ChunkNode -> "Chunk(${renderShapeWithoutComments(node.body)})"
        is BlockNode -> buildString {
            val stmts = node.statements.filterNot { it is CommentStatement }
            append("Block[")
            append(stmts.joinToString(";") { renderShapeWithoutComments(it) })
            node.returnStatement?.let {
                if (stmts.isNotEmpty()) append(';')
                append(renderShapeWithoutComments(it))
            }
            append(']')
        }
        is ReturnStatement -> "Return(${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
        is LocalStatement -> "Local(${node.init.joinToString(",") { renderShapeWithoutComments(it) }}=${node.variables.joinToString(",") { renderShapeWithoutComments(it) }})"
        is AssignmentStatement -> "Assign(${node.init.joinToString(",") { renderShapeWithoutComments(it) }}=${node.variables.joinToString(",") { renderShapeWithoutComments(it) }})"
        is CallStatement -> "CallStmt(${renderShapeWithoutComments(node.expression)})"
        is WhileStatement -> "While(${renderShapeWithoutComments(node.condition)}:${renderShapeWithoutComments(node.body)})"
        is RepeatStatement -> "Repeat(${renderShapeWithoutComments(node.body)}:${renderShapeWithoutComments(node.condition)})"
        is DoStatement -> "Do(${renderShapeWithoutComments(node.body)})"
        is BreakStatement -> "Break"
        is ContinueStatement -> "Continue"
        is LabelStatement -> "Label(${renderShapeWithoutComments(node.identifier)})"
        is GotoStatement -> "Goto(${renderShapeWithoutComments(node.identifier)})"
        is ForNumericStatement -> "ForNumeric(${renderShapeWithoutComments(node.variable)}=${renderShapeWithoutComments(node.start)},${renderShapeWithoutComments(node.end)},${node.step?.let(::renderShapeWithoutComments) ?: "null"}:${renderShapeWithoutComments(node.body)})"
        is ForGenericStatement -> "ForGeneric(${node.variables.joinToString(",") { renderShapeWithoutComments(it) }} in ${node.iterators.joinToString(",") { renderShapeWithoutComments(it) }}:${renderShapeWithoutComments(node.body)})"
        is WhenStatement -> "When(${renderShapeWithoutComments(node.condition)}?${renderShapeWithoutComments(node.ifCause)}:${node.elseCause?.let(::renderShapeWithoutComments) ?: "null"})"
        is SwitchStatement -> "Switch(${renderShapeWithoutComments(node.condition)}:${node.causes.joinToString(",") { renderShapeWithoutComments(it) }})"
        is CaseCause -> "Case(${node.conditions.joinToString(",") { renderShapeWithoutComments(it) }}:${renderShapeWithoutComments(node.body)})"
        is DefaultCause -> "Default(${renderShapeWithoutComments(node.body)})"
        is IfStatement -> "If(${node.causes.joinToString(",") { renderShapeWithoutComments(it) }})"
        is ElseIfClause -> "ElseIf(${renderShapeWithoutComments(node.condition)}:${renderShapeWithoutComments(node.body)})"
        is ElseClause -> "Else(${renderShapeWithoutComments(node.body)})"
        is IfClause -> "Clause(${renderShapeWithoutComments(node.condition)}:${renderShapeWithoutComments(node.body)})"
        is FunctionDeclaration -> "Function(${node.identifier?.let(::renderShapeWithoutComments)},${node.params.joinToString(",") { renderShapeWithoutComments(it) }},${node.body?.let(::renderShapeWithoutComments) ?: "null"})"
        is LambdaDeclaration -> "Lambda(${node.params.joinToString(",") { renderShapeWithoutComments(it) }}:${renderShapeWithoutComments(node.expression)})"
        is BinaryExpression -> "Binary(${node.operator},${renderShapeWithoutComments(node.left!!)},${renderShapeWithoutComments(node.right!!)})"
        is UnaryExpression -> "Unary(${node.operator},${renderShapeWithoutComments(node.arg)})"
        is StringCallExpression -> "StringCall(${renderShapeWithoutComments(node.base)}:${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
        is TableCallExpression -> "TableCall(${renderShapeWithoutComments(node.base)}:${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
        is CallExpression -> "Call(${renderShapeWithoutComments(node.base)}:${node.arguments.joinToString(",") { renderShapeWithoutComments(it) }})"
        is MemberExpression -> "Member(${renderShapeWithoutComments(node.base)}${node.indexer}${node.identifier.name})"
        is IndexExpression -> "Index(${renderShapeWithoutComments(node.base)}[${renderShapeWithoutComments(node.index)}])"
        is TableConstructorExpression -> "Table(${node.fields.joinToString(",") { renderShapeWithoutComments(it) }})"
        is TableKeyString -> "TableKeyString(${renderShapeWithoutComments(node.key)}=${renderShapeWithoutComments(node.value)})"
        is TableKey -> "TableKey(${renderShapeWithoutComments(node.key)}=${renderShapeWithoutComments(node.value)})"
        is ArrayConstructorExpression -> "Array(${node.values.joinToString(",") { renderShapeWithoutComments(it) }})"
        is AttributeIdentifier -> "AttrId(${node.name}${node.attributeName?.let { "<$it>" } ?: ""})"
        is Identifier -> "Id(${node.name})"
        is ConstantNode -> "Const(${node.rawValue})"
        is VarargLiteral -> "Vararg"
        is CommentStatement -> ""
        is StatementNode -> node::class.simpleName ?: "Statement"
        else -> node::class.simpleName ?: "Node"
    }

    private companion object {
        val REALWORLD_STANDARD_LUA_PASSING_FILES = listOf(
            "penlight/class.lua",
            "penlight/tablex.lua",
            "penlight/stringx.lua",
            "penlight/stringx_spec.lua",
            "penlight/pretty.lua",
            "penlight/path.lua",
            "penlight/lexer.lua",
            "penlight/template.lua",
            "penlight/List.lua",
            "penlight/Date.lua",
            "penlight/xml.lua",
            "penlight/xml_spec.lua",
            "luacheck/parser.lua",
            "luacheck/lexer.lua",
            "luacheck/resolve_locals.lua",
            "luacheck/linearize.lua",
            "luacheck/filter.lua",
            "ecosystem/inspect.lua",
            "ecosystem/serpent.lua",
            "ecosystem/dkjson.lua",
            "ecosystem/lume.lua",
            "ecosystem/classic.lua",
            "ecosystem/middleclass.lua",
            "ecosystem/middleclass_metamethods_53.lua",
        )

        val ADVANCED_ALUA_WORKSPACE_FILES = listOf(
            "init.lua",
            "layout/player_overlay.aly",
            "mods/canvas_drawable.lua",
            "mods/animator_and_gestures.lua",
            "mods/storage_and_sqlite.lua",
            "mods/service_and_broadcast.lua",
            "mods/webview_and_js_bridge.lua",
            "mods/binary_and_bitops.lua",
            "main.lua",
        )

        fun locateRepoFile(vararg relativePaths: String): File? {
            var dir: File? = File(System.getProperty("user.dir")).absoluteFile
            var depth = 0
            while (dir != null && depth < 6) {
                for (rel in relativePaths) {
                    val candidate = File(dir, rel)
                    if (candidate.isFile) return candidate
                }
                dir = dir.parentFile
                depth++
            }
            return null
        }

        fun findAndroidDexFile(): File? {
            val env = System.getenv("LUA_ANDROID_DEX")?.let(::File)?.takeIf(File::isFile)
            return env ?: locateRepoFile(
                "android/sample/build/generated/assets/androidFrameworkDex/android.dex",
                "android/sample/src/main/assets/android.dex",
            )
        }
    }
}
