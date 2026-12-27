package semantic.interop

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import org.junit.Assume
import semantic.support.WorkspaceSemanticHarness
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 5 TDD suite locking fixes for RW-GAP-03 through RW-GAP-07 against real Android SDK
 * (`android-35/android.jar`) and the `alua-plus-advanced/` multi-file corpus:
 * - RW-GAP-03: Lua ternary `cond and truthyA or B` truthiness narrowing & fluent Java chaining
 * - RW-GAP-04: Java overload resolution with Lua `nil` (Java `null`), Lua tables -> Java arrays,
 *   and arity-compatible common-return-type fallback (`SQLiteDatabase.query` -> `Cursor`)
 * - RW-GAP-05: Contextual callback parameter typing for `LuaDrawable(fn)`, SAM proxy tables
 *   (`View.OnTouchListener { onTouch = ... }`, `LuaBroadcastReceiver.OnReceiveListener`),
 *   `luajava.override(WebViewClient, { onPageFinished = ... })`, and ALua+ event properties
 *   (`btn.onClick = function(v)`, `hdSwitch.onCheckedChange = function(btn, isChecked)`)
 * - RW-GAP-06: `Context.getSystemService(Context.*_SERVICE | "service_name")` return-type narrowing
 * - RW-GAP-07: `.aly` layout view class lookup (`android.webkit.WebView`, `com.androlua.*`)
 *   without needing an unrelated workspace import, plus multi-param listener typing
 */
class AdvancedAluaTypeInferenceTddTest {

    // =========================================================================
    // RW-GAP-03: Lua ternary `cond and truthyA or B` type inference
    // =========================================================================

    @Test
    fun rwGap03_luaTernaryNarrowsBooleanAndPreservesViewPropertyAnimatorFluentChain() {
        val harness = androidHarness(
            "main.lua" to """
                require "import"
                import "android.view.View"

                ---@param view View
                ---@param visible boolean
                ---@param maybeText string|nil
                local function animateBar(view, visible, maybeText)
                  local targetAlpha = visible and 1.0 or 0.0
                  local targetY = visible and 0.0 or 64.0
                  local label = maybeText or "default"
                  local dynamicTernary = unknownFlag and 1.0 or 0.0
                  view.animate():alpha(targetAlpha):translationY(targetY):setDuration(300):start()
                  return targetAlpha, label, dynamicTernary
                end
                return animateBar
            """.trimIndent()
        )

        val alphaHover = hoverAt(harness, "main.lua", "targetAlpha", occurrence = 2)
        assertNotNull(alphaHover, "Expected hover for targetAlpha")
        assertFalse(
            alphaHover.contains("boolean"),
            "Ternary `visible and 1.0 or 0.0` must not leak boolean; got: $alphaHover"
        )
        assertTrue(
            alphaHover.contains("1.0") && alphaHover.contains("0.0"),
            "Expected numeric literal union for targetAlpha; got: $alphaHover"
        )

        val labelHover = hoverAt(harness, "main.lua", "label", occurrence = 2)
        assertEquals("string", labelHover, "`maybeText or \"default\"` must strip nil")

        val dynamicHover = hoverAt(harness, "main.lua", "dynamicTernary", occurrence = 2)
        assertNotNull(dynamicHover)
        assertFalse(
            dynamicHover.contains("boolean") || dynamicHover.contains("nil") || dynamicHover == "unknown",
            "Untyped ternary `unknownFlag and 1.0 or 0.0` must narrow to numeric literals; got: $dynamicHover"
        )

        val fluentAfterAlpha = completionLabelsAfter(harness, "main.lua", "alpha(targetAlpha):")
        assertTrue(
            listOf("translationY", "setDuration", "start").all { it in fluentAfterAlpha },
            "Expected ViewPropertyAnimator completions after :alpha(targetAlpha):; got: $fluentAfterAlpha"
        )

        val fluentAfterY = completionLabelsAfter(harness, "main.lua", "translationY(targetY):")
        assertTrue(
            listOf("setDuration", "start").all { it in fluentAfterY },
            "Expected ViewPropertyAnimator completions after :translationY(targetY):; got: $fluentAfterY"
        )
    }

    @Test
    fun rwGap03_realCorpusAnimatorControlBarFluentChainResolves() {
        val queries = buildAdvancedCorpusQueries()
        val src = readAdvancedAluaResource("mods/animator_and_gestures.lua")

        val targetAlphaHover = queries.hover(
            VirtualPath.of("mods/animator_and_gestures.lua"),
            positionOf(src, "targetAlpha", occurrence = 2)
        )?.typeInfo?.displayName
        assertNotNull(targetAlphaHover)
        assertFalse(
            targetAlphaHover.contains("boolean"),
            "Corpus targetAlpha must not leak boolean; got: $targetAlphaHover"
        )

        val labels = queries.completions(
            VirtualPath.of("mods/animator_and_gestures.lua"),
            positionAfter(src, "alpha(targetAlpha):")
        ).map { it.label }
        assertTrue(
            listOf("translationY", "setDuration", "start").all { it in labels },
            "Expected ViewPropertyAnimator completions in corpus mods/animator_and_gestures.lua; got: $labels"
        )
    }

    // =========================================================================
    // RW-GAP-04: Java overload resolution with `nil` & Lua table -> Java array
    // =========================================================================

    @Test
    fun rwGap04_sqliteDatabaseQueryWithNilAndTableArrayResolvesCursor() {
        val harness = androidHarness(
            "main.lua" to """
                require "import"
                import "android.database.sqlite.SQLiteDatabase"

                ---@param dbPath string
                local function listRows(dbPath)
                  local db = SQLiteDatabase.openOrCreateDatabase(dbPath, nil)
                  local cursor = db.query("bookmarks", { "id", "title", "pos" }, nil, nil, nil, nil, "pos DESC")
                  local ok = cursor.moveToFirst()
                  local idx = cursor.getColumnIndex("title")
                  local title = cursor.getString(idx)
                  cursor.close()
                  return ok, title
                end
                return listRows
            """.trimIndent()
        )

        val cursorHover = hoverAt(harness, "main.lua", "cursor.moveToFirst")
        assertNotNull(cursorHover, "Expected hover for cursor")
        assertTrue(
            cursorHover.contains("Cursor"),
            "SQLiteDatabase.query(...) with nil and string table must resolve Cursor; got: $cursorHover"
        )

        val cursorMembers = completionLabelsAfter(harness, "main.lua", "cursor.")
        assertTrue(
            listOf("moveToFirst", "moveToNext", "getColumnIndex", "getString", "getInt", "close").all {
                it in cursorMembers
            },
            "Expected Cursor completions; got: $cursorMembers"
        )
    }

    @Test
    fun rwGap04_realCorpusStorageAndSqliteCursorResolves() {
        val queries = buildAdvancedCorpusQueries()
        val src = readAdvancedAluaResource("mods/storage_and_sqlite.lua")

        val cursorHover = queries.hover(
            VirtualPath.of("mods/storage_and_sqlite.lua"),
            positionOf(src, "cursor.moveToFirst")
        )?.typeInfo?.displayName
        assertNotNull(cursorHover)
        assertTrue(
            cursorHover.contains("Cursor"),
            "Corpus cursor must resolve to android.database.Cursor; got: $cursorHover"
        )

        val cursorLabels = queries.completions(
            VirtualPath.of("mods/storage_and_sqlite.lua"),
            positionAfter(src, "cursor.")
        ).map { it.label }
        assertTrue(
            listOf("moveToFirst", "moveToNext", "getColumnIndex", "getString", "getInt", "close").all {
                it in cursorLabels
            },
            "Expected Cursor completions in corpus mods/storage_and_sqlite.lua; got: $cursorLabels"
        )
    }

    // =========================================================================
    // RW-GAP-05: Contextual callback parameter typing (`LuaDrawable`, SAM, ALua+ events)
    // =========================================================================

    @Test
    fun rwGap05_luaDrawableAndSamCallbacksAndAluaEventPropertiesTypeParameters() {
        val harness = androidHarness(
            "main.lua" to """
                require "import"
                import "android.view.View"
                import "android.webkit.WebView"
                import "android.webkit.WebViewClient"
                import "android.widget.Button"
                import "android.widget.Switch"
                import "com.androlua.LuaDrawable"

                local drawable = LuaDrawable(function(canvas, paint, selfDrawable)
                  paint.setAntiAlias(true)
                  canvas.drawRect(0, 0, 10, 10, paint)
                  local b = selfDrawable.getBounds()
                  return b
                end)

                ---@param btn Button
                ---@param sw Switch
                ---@param wv WebView
                local function bindCallbacks(btn, sw, wv)
                  btn.onClick = function(clickedView)
                    clickedView.setAlpha(0.5)
                  end
                  sw.onCheckedChange = function(compoundBtn, isChecked)
                    compoundBtn.setChecked(isChecked)
                  end
                  btn.setOnTouchListener(View.OnTouchListener {
                    onTouch = function(touchView, motionEvent)
                      local act = motionEvent.getActionMasked()
                      return act == 0 and touchView.isEnabled()
                    end,
                  })
                  wv.setWebViewClient(luajava.override(WebViewClient, {
                    onPageFinished = function(pageView, url)
                      pageView.getTitle()
                    end,
                  }))
                end
                return drawable, bindCallbacks
            """.trimIndent()
        )

        val canvasLabels = completionLabelsAfter(harness, "main.lua", "canvas.")
        assertTrue(
            listOf("drawRect", "drawRoundRect", "drawPath", "save", "restore").all { it in canvasLabels },
            "Expected Canvas completions inside LuaDrawable callback; got: $canvasLabels"
        )

        val paintLabels = completionLabelsAfter(harness, "main.lua", "paint.")
        assertTrue(
            listOf("setAntiAlias", "setStyle", "setColor", "setShader").all { it in paintLabels },
            "Expected Paint completions inside LuaDrawable callback; got: $paintLabels"
        )

        val selfDrawableLabels = completionLabelsAfter(harness, "main.lua", "selfDrawable.")
        assertTrue(
            listOf("getBounds", "invalidateSelf").all { it in selfDrawableLabels },
            "Expected LuaDrawable/Drawable completions on 3rd callback param; got: $selfDrawableLabels"
        )

        val clickedViewLabels = completionLabelsAfter(harness, "main.lua", "clickedView.")
        assertTrue(
            listOf("setAlpha", "getId", "setVisibility").all { it in clickedViewLabels },
            "Expected View completions for `btn.onClick = function(clickedView)`; got: $clickedViewLabels"
        )

        val compoundBtnLabels = completionLabelsAfter(harness, "main.lua", "compoundBtn.")
        assertTrue(
            listOf("setChecked", "isChecked").all { it in compoundBtnLabels },
            "Expected CompoundButton completions for `sw.onCheckedChange = function(compoundBtn, isChecked)`; got: $compoundBtnLabels"
        )
        assertEquals("boolean", hoverAt(harness, "main.lua", "isChecked", occurrence = 2))

        val motionEventLabels = completionLabelsAfter(harness, "main.lua", "motionEvent.")
        assertTrue(
            listOf("getActionMasked", "getX", "getY").all { it in motionEventLabels },
            "Expected MotionEvent completions inside View.OnTouchListener proxy table; got: $motionEventLabels"
        )

        val touchViewLabels = completionLabelsAfter(harness, "main.lua", "touchView.")
        assertTrue(
            listOf("isEnabled", "setAlpha").all { it in touchViewLabels },
            "Expected View completions inside View.OnTouchListener proxy table; got: $touchViewLabels"
        )

        val pageViewLabels = completionLabelsAfter(harness, "main.lua", "pageView.")
        assertTrue(
            listOf("getTitle", "loadUrl", "getSettings").all { it in pageViewLabels },
            "Expected WebView completions inside luajava.override(WebViewClient, ...); got: $pageViewLabels"
        )
    }

    @Test
    fun rwGap05_realCorpusCanvasDrawableAndBroadcastCallbacksResolve() {
        val queries = buildAdvancedCorpusQueries()
        val canvasSrc = readAdvancedAluaResource("mods/canvas_drawable.lua")

        val canvasLabels = queries.completions(
            VirtualPath.of("mods/canvas_drawable.lua"),
            positionAfter(canvasSrc, "canvas.")
        ).map { it.label }
        assertTrue(
            listOf("drawRoundRect", "drawPath", "drawCircle", "save", "restore").all { it in canvasLabels },
            "Expected Canvas completions inside corpus LuaDrawable callback; got: $canvasLabels"
        )

        val paintLabels = queries.completions(
            VirtualPath.of("mods/canvas_drawable.lua"),
            positionAfter(canvasSrc, "paint.")
        ).map { it.label }
        assertTrue(
            listOf("setAntiAlias", "setStyle", "setShader", "setColor", "setStrokeWidth").all { it in paintLabels },
            "Expected Paint completions inside corpus LuaDrawable callback; got: $paintLabels"
        )

        val broadcastSrc = readAdvancedAluaResource("mods/service_and_broadcast.lua")
        val intentLabels = queries.completions(
            VirtualPath.of("mods/service_and_broadcast.lua"),
            positionAfter(broadcastSrc, "intent.", occurrence = 1)
        ).map { it.label }
        assertTrue(
            listOf("getAction", "getStringExtra").all { it in intentLabels },
            "Expected Intent completions inside corpus OnReceiveListener callback; got: $intentLabels"
        )
    }

    // =========================================================================
    // RW-GAP-06: `Context.getSystemService(...)` return-type narrowing
    // =========================================================================

    @Test
    fun rwGap06_getSystemServiceNarrowsConstantsAndStringLiterals() {
        val harness = androidHarness(
            "main.lua" to """
                require "import"
                import "android.content.Context"

                local clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE)
                local connectivity = activity.getSystemService(Context.CONNECTIVITY_SERVICE)
                local notification = activity.getSystemService(Context.NOTIFICATION_SERVICE)
                local windowMgr = activity.getSystemService(Context.WINDOW_SERVICE)
                local inflater = activity.getSystemService("layout_inflater")
                local imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                local audio = activity.getSystemService("audio")
                local power = activity.getSystemService(Context.POWER_SERVICE)
                local alarm = activity.getSystemService(Context.ALARM_SERVICE)
                local location = activity.getSystemService(Context.LOCATION_SERVICE)
                local download = activity.getSystemService(Context.DOWNLOAD_SERVICE)
                local actMgr = activity.getSystemService(Context.ACTIVITY_SERVICE)
                local sensor = activity.getSystemService(Context.SENSOR_SERVICE)
                local wifi = activity.getSystemService(Context.WIFI_SERVICE)
                local vibrator = activity.getSystemService("vibrator")

                clipboard.getPrimaryClip()
                connectivity.getActiveNetworkInfo()
                notification.cancelAll()
                windowMgr.getDefaultDisplay()
                inflater.inflate(0, nil)
                imm.hideSoftInputFromWindow(nil, 0)
                audio.getStreamVolume(0)
                power.isInteractive()
                alarm.cancel(nil)
                location.getAllProviders()
                download.enqueue(nil)
                actMgr.getMemoryInfo(nil)
                sensor.getDefaultSensor(0)
                wifi.isWifiEnabled()
                vibrator.hasVibrator()
            """.trimIndent()
        )

        val checks = listOf(
            "clipboard." to listOf("getPrimaryClip", "setPrimaryClip", "hasPrimaryClip"),
            "connectivity." to listOf("getActiveNetworkInfo", "getAllNetworks"),
            "notification." to listOf("cancel", "notify", "cancelAll"),
            "windowMgr." to listOf("getDefaultDisplay", "addView"),
            "inflater." to listOf("inflate"),
            "imm." to listOf("hideSoftInputFromWindow", "showSoftInput"),
            "audio." to listOf("getStreamVolume", "setStreamVolume"),
            "power." to listOf("isInteractive", "newWakeLock"),
            "alarm." to listOf("set", "cancel"),
            "location." to listOf("getAllProviders", "isProviderEnabled"),
            "download." to listOf("enqueue", "query"),
            "actMgr." to listOf("getMemoryInfo", "getRunningAppProcesses"),
            "sensor." to listOf("getDefaultSensor", "getSensorList"),
            "wifi." to listOf("isWifiEnabled", "getConnectionInfo"),
            "vibrator." to listOf("hasVibrator", "cancel"),
        )
        for ((needle, expected) in checks) {
            val labels = completionLabelsAfter(harness, "main.lua", needle)
            assertTrue(
                expected.all { it in labels },
                "Expected $expected for `$needle`; actual: ${labels.take(25)}"
            )
        }
    }

    @Test
    fun rwGap06_realCorpusSystemServiceCompletionsResolve() {
        val queries = buildAdvancedCorpusQueries()

        val webviewSrc = readAdvancedAluaResource("mods/webview_and_js_bridge.lua")
        val clipboardLabels = queries.completions(
            VirtualPath.of("mods/webview_and_js_bridge.lua"),
            positionAfter(webviewSrc, "clipboard.")
        ).map { it.label }
        assertTrue(
            listOf("getPrimaryClip", "setPrimaryClip", "hasPrimaryClip").all { it in clipboardLabels },
            "Expected ClipboardManager completions in corpus webview_and_js_bridge.lua; got: $clipboardLabels"
        )

        val svcSrc = readAdvancedAluaResource("mods/service_and_broadcast.lua")
        val cmLabels = queries.completions(
            VirtualPath.of("mods/service_and_broadcast.lua"),
            positionAfter(svcSrc, "cm.", occurrence = 2)
        ).map { it.label }
        assertTrue(
            listOf("getActiveNetworkInfo", "getAllNetworks").all { it in cmLabels },
            "Expected ConnectivityManager completions in corpus service_and_broadcast.lua; got: $cmLabels"
        )

        val nmLabels = queries.completions(
            VirtualPath.of("mods/service_and_broadcast.lua"),
            positionAfter(svcSrc, "nm.")
        ).map { it.label }
        assertTrue(
            listOf("cancel", "notify", "cancelAll").all { it in nmLabels },
            "Expected NotificationManager completions in corpus service_and_broadcast.lua; got: $nmLabels"
        )
    }

    // =========================================================================
    // RW-GAP-07: `.aly` layout view class lookup & multi-param listeners
    // =========================================================================

    @Test
    fun rwGap07_alyLayoutResolvesWebViewAndAndroLuaWidgetsWithoutExplicitImportAndTypesListeners() {
        // Deliberately NO `import "android.webkit.WebView"` or `import "com.androlua.LuaWebView"` anywhere!
        val harness = androidHarness(
            "layout/isolated.aly" to """
                {
                  LinearLayout,
                  id = "rootBox",
                  {
                    WebView,
                    id = "isolatedWebView",
                  },
                  {
                    LuaWebView,
                    id = "androluaWebView",
                  },
                  {
                    Switch,
                    id = "toggleSwitch",
                    onCheckedChange = function(btn, isChecked)
                      btn.setChecked(isChecked)
                    end,
                    onFocusChange = function(fv, hasFocus)
                      fv.setAlpha(hasFocus and 1.0 or 0.5)
                    end,
                    onTouch = function(tv, ev)
                      return ev.getActionMasked() == 0 and tv.isEnabled()
                    end,
                    onKey = function(kv, keyCode, keyEv)
                      return keyEv.getAction() == 0 and kv.isFocused()
                    end,
                  },
                  {
                    Spinner,
                    id = "modeSpinner",
                    onItemSelected = function(parentAdapter, selectedView, position, rowId)
                      parentAdapter.getCount()
                      selectedView.setVisibility(0)
                    end,
                  },
                }
            """.trimIndent(),
            "main.lua" to """
                require "import"
                activity.setContentView(loadlayout("layout/isolated"))
                isolatedWebView.loadUrl("https://example.com")
                androluaWebView.loadUrl("https://example.com")
            """.trimIndent()
        )

        // WebView resolved from android.webkit without any explicit import
        val webViewHover = hoverAt(harness, "main.lua", "isolatedWebView")
        assertNotNull(webViewHover)
        assertTrue(
            webViewHover.contains("WebView"),
            "Expected WebView from android.webkit without explicit import; got: $webViewHover"
        )
        val webViewLabels = completionLabelsAfter(harness, "main.lua", "isolatedWebView.")
        assertTrue(
            listOf("loadUrl", "getSettings", "setWebViewClient").all { it in webViewLabels },
            "Expected WebView completions on isolatedWebView; got: $webViewLabels"
        )

        // LuaWebView resolved from com.androlua without any explicit import
        val luaWebViewLabels = completionLabelsAfter(harness, "main.lua", "androluaWebView.")
        assertTrue(
            listOf("loadUrl", "getSettings").all { it in luaWebViewLabels },
            "Expected LuaWebView completions on androluaWebView; got: $luaWebViewLabels"
        )

        // Multi-param layout listeners inside .aly
        val btnLabels = completionLabelsAfter(harness, "layout/isolated.aly", "btn.")
        assertTrue(
            listOf("setChecked", "isChecked").all { it in btnLabels },
            "Expected CompoundButton completions on onCheckedChange param 0; got: $btnLabels"
        )
        assertEquals("boolean", hoverAt(harness, "layout/isolated.aly", "isChecked", occurrence = 2))

        val fvLabels = completionLabelsAfter(harness, "layout/isolated.aly", "fv.")
        assertTrue("setAlpha" in fvLabels, "Expected View completions on onFocusChange param 0; got: $fvLabels")
        assertEquals("boolean", hoverAt(harness, "layout/isolated.aly", "hasFocus", occurrence = 2))

        val evLabels = completionLabelsAfter(harness, "layout/isolated.aly", "ev.")
        assertTrue(
            listOf("getActionMasked", "getX").all { it in evLabels },
            "Expected MotionEvent completions on onTouch param 1; got: $evLabels"
        )

        val keyEvLabels = completionLabelsAfter(harness, "layout/isolated.aly", "keyEv.")
        assertTrue(
            listOf("getAction", "getKeyCode").all { it in keyEvLabels },
            "Expected KeyEvent completions on onKey param 2; got: $keyEvLabels"
        )
        assertEquals("number", hoverAt(harness, "layout/isolated.aly", "keyCode", occurrence = 1))

        val parentAdapterLabels = completionLabelsAfter(harness, "layout/isolated.aly", "parentAdapter.")
        assertTrue(
            listOf("getCount", "getSelectedItemPosition").all { it in parentAdapterLabels },
            "Expected AdapterView completions on onItemSelected param 0; got: $parentAdapterLabels"
        )
        val selectedViewLabels = completionLabelsAfter(harness, "layout/isolated.aly", "selectedView.")
        assertTrue(
            "setVisibility" in selectedViewLabels,
            "Expected View completions on onItemSelected param 1; got: $selectedViewLabels"
        )
    }

    // =========================================================================
    // Helpers
    // =========================================================================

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

    private fun buildAdvancedCorpusQueries(): LuaWorkspaceQueryFacade {
        val jar = resolveAndroidJar()
        Assume.assumeTrue("Android SDK android.jar required for corpus assertions", jar != null)
        val files = linkedMapOf<VirtualPath, String>()
        for (relPath in ADVANCED_ALUA_WORKSPACE_FILES) {
            files[VirtualPath.of(relPath)] = readAdvancedAluaResource(relPath)
        }
        val result = JvmWorkspaceEngine().build(
            LuaWorkspaceInput(
                files = files,
                metadata = mapOf(JvmWorkspaceConfiguration.ANDROID_JAR_METADATA_KEY to jar!!.path)
            )
        )
        return LuaWorkspaceQueryFacade(result.snapshot)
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

    private fun readAdvancedAluaResource(relativePath: String): String {
        val resourcePath = "/integration/alua-plus-advanced/$relativePath"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test resource: $resourcePath")
        return stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
    }

    private fun positionOf(source: String, needle: String, occurrence: Int = 1): Position {
        var idx = -1
        var from = 0
        repeat(occurrence) {
            idx = source.indexOf(needle, from)
            require(idx >= 0) { "Occurrence $occurrence of `$needle` not found" }
            from = idx + 1
        }
        return offsetToPosition(source, idx)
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

    private companion object {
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
    }
}
