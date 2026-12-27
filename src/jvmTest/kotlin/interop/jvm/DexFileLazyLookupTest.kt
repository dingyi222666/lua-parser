package interop.jvm

import io.github.dingyi222666.luaparser.interop.dex.DexClass
import io.github.dingyi222666.luaparser.interop.dex.DexFile
import io.github.dingyi222666.luaparser.interop.dex.parseDex
import io.github.dingyi222666.luaparser.interop.jvm.DexLibraryMounter
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionParameter
import io.github.dingyi222666.luaparser.semantic.types.model.FunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.OverloadedFunctionType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceDelta
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DexFileLazyLookupTest {

    private companion object {
        fun locateRepoFile(vararg relativePaths: String): File? {
            var dir: File? = File(System.getProperty("user.dir")).absoluteFile
            var depth = 0
            while (dir != null && depth < 6) {
                for (relativePath in relativePaths) {
                    val candidate = File(dir, relativePath)
                    if (candidate.isFile) return candidate
                }
                dir = dir.parentFile
                depth++
            }
            return null
        }

        val androidDexFile: File? by lazy {
            val env = System.getenv("LUA_ANDROID_DEX")?.let(::File)?.takeIf(File::isFile)
            env ?: locateRepoFile(
                "android/sample/build/generated/assets/androidFrameworkDex/android.dex",
                "android/sample/src/main/assets/android.dex"
            )
        }

        val demoClassesDexFile: File? by lazy {
            locateRepoFile(
                "tools/monaco-lsp-demo/workspace/libs/classes.dex",
                "android/sample/src/main/assets/project/libs/classes.dex"
            )
        }

        val fallbackClassesDexFile: File? by lazy {
            locateRepoFile(
                "android/sample/src/main/assets/project/libs/classes.dex",
                "tools/monaco-lsp-demo/workspace/libs/classes.dex"
            )
        }
    }

    @Test
    fun androidDex_lazyMountIsFast_andDecodesZeroStringsUpfront() {
        val frameworkFile = androidDexFile
        val file = frameworkFile ?: fallbackClassesDexFile
        assumeTrue(file != null && file.isFile)
        val isFrameworkDex = frameworkFile != null
        val bytes = file!!.readBytes()

        // Warm JIT once on a fresh open, then measure mount time.
        assertNotNull(DexFile.open(bytes))
        val openStartNs = System.nanoTime()
        val dexFile = assertNotNull(DexFile.open(bytes))
        val openElapsedMs = (System.nanoTime() - openStartNs) / 1_000_000.0

        assertTrue(dexFile.isTypeIdsSorted, "Real DEX fixture must have sorted type_ids")
        if (isFrameworkDex) {
            assertTrue(dexFile.classCount > 3000, "Expected framework-scale class count, got ${dexFile.classCount}")
        } else {
            assertTrue(dexFile.classCount > 0, "Expected non-empty fallback DEX class count, got ${dexFile.classCount}")
        }
        assertEquals(0, dexFile.decodedStringCount(), "DexFile.open must decode ZERO strings")
        assertEquals(0, dexFile.decodedClassCount(), "DexFile.open must decode ZERO classes")
        assertTrue(
            openElapsedMs < 50.0,
            "Expected ${file.name} lazy open < 50ms, took ${"%.2f".format(openElapsedMs)}ms"
        )

        if (isFrameworkDex) {
            // Query 50 framework classes and verify lazy decoding touches only a small fraction of strings.
            val probeTargets = listOf(
                "android/app/Activity",
                "android/app/ActionBar",
                "android/app/AlertDialog",
                "android/app/Application",
                "android/app/Dialog",
                "android/app/Notification",
                "android/app/PendingIntent",
                "android/app/Service",
                "android/content/BroadcastReceiver",
                "android/content/ClipData",
                "android/content/ComponentName",
                "android/content/ContentResolver",
                "android/content/ContentValues",
                "android/content/Context",
                "android/content/ContextWrapper",
                "android/content/Intent",
                "android/content/IntentFilter",
                "android/content/SharedPreferences",
                "android/content/pm/ApplicationInfo",
                "android/content/pm/PackageInfo",
                "android/content/pm/PackageManager",
                "android/content/res/AssetManager",
                "android/content/res/Configuration",
                "android/content/res/Resources",
                "android/graphics/Bitmap",
                "android/graphics/Canvas",
                "android/graphics/Color",
                "android/graphics/Matrix",
                "android/graphics/Paint",
                "android/graphics/Path",
                "android/graphics/Point",
                "android/graphics/Rect",
                "android/graphics/RectF",
                "android/graphics/Typeface",
                "android/graphics/drawable/Drawable",
                "android/net/Uri",
                "android/os/Bundle",
                "android/os/Environment",
                "android/os/Handler",
                "android/os/Looper",
                "android/os/Message",
                "android/os/Parcel",
                "android/util/DisplayMetrics",
                "android/util/Log",
                "android/view/Gravity",
                "android/view/LayoutInflater",
                "android/view/Menu",
                "android/view/MotionEvent",
                "android/view/View",
                "android/widget/TextView"
            )

            val queryStartNs = System.nanoTime()
            var found = 0
            for (target in probeTargets) {
                val cls = assertNotNull(dexFile.findClassBySlashBinaryName(target), "Expected $target in android.dex")
                assertEquals(target, cls.binaryName)
                found++
            }
            val queryElapsedMs = (System.nanoTime() - queryStartNs) / 1_000_000.0
            assertEquals(50, found)

            val eagerStartNs = System.nanoTime()
            val eagerResult = parseDex(bytes)
            val eagerElapsedMs = (System.nanoTime() - eagerStartNs) / 1_000_000.0
            assertEquals(dexFile.classCount, eagerResult.classes.size)

            val decodedRatio = dexFile.decodedStringCount().toDouble() / dexFile.stringCount.toDouble()
            println(
                "DEX-BENCH android.dex: eagerParse=${"%.2f".format(eagerElapsedMs)}ms, " +
                    "lazyOpen=${"%.2f".format(openElapsedMs)}ms (${"%.1f".format(eagerElapsedMs / openElapsedMs.coerceAtLeast(0.01))}x), " +
                    "50-class-query=${"%.2f".format(queryElapsedMs)}ms, " +
                    "decodedStrings=${dexFile.decodedStringCount()}/${dexFile.stringCount} " +
                    "(${"%.2f".format(decodedRatio * 100)}%)"
            )
            assertTrue(
                dexFile.decodedStringCount() < dexFile.stringCount / 5,
                "Lazy 50-class query decoded too many strings: ${dexFile.decodedStringCount()}/${dexFile.stringCount}"
            )
        } else {
            val eagerStartNs = System.nanoTime()
            val eagerResult = parseDex(bytes)
            val eagerElapsedMs = (System.nanoTime() - eagerStartNs) / 1_000_000.0
            assertEquals(dexFile.classCount, eagerResult.classes.size)

            val probeTargets = eagerResult.classes.take(10).map(DexClass::binaryName)
            val queryStartNs = System.nanoTime()
            for (target in probeTargets) {
                val cls = assertNotNull(dexFile.findClassBySlashBinaryName(target), "Expected $target in ${file.name}")
                assertEquals(target, cls.binaryName)
            }
            val queryElapsedMs = (System.nanoTime() - queryStartNs) / 1_000_000.0
            val decodedRatio = dexFile.decodedStringCount().toDouble() / dexFile.stringCount.coerceAtLeast(1).toDouble()
            println(
                "DEX-BENCH fallback(${file.name}): eagerParse=${"%.2f".format(eagerElapsedMs)}ms, " +
                    "lazyOpen=${"%.2f".format(openElapsedMs)}ms, " +
                    "${probeTargets.size}-class-query=${"%.2f".format(queryElapsedMs)}ms, " +
                    "decodedStrings=${dexFile.decodedStringCount()}/${dexFile.stringCount} " +
                    "(${"%.2f".format(decodedRatio * 100)}%)"
            )
        }
        assertNull(dexFile.findClassBySlashBinaryName("android/view/DoesNotExist"))
    }

    @Test
    fun androidDex_directInnerClasses_andSimpleAliasLookup_areExact() {
        val frameworkFile = androidDexFile
        val file = frameworkFile ?: fallbackClassesDexFile
        assumeTrue(file != null && file.isFile)
        val dexFile = assertNotNull(DexFile.open(file!!.readBytes()))

        if (frameworkFile != null) {
            val viewChildren = dexFile.directChildBinaryNames("android/view/View")
            assertTrue("android/view/View\$OnClickListener" in viewChildren, "Missing OnClickListener in $viewChildren")
            assertTrue(
                viewChildren.all { it.startsWith("android/view/View\$") && '$' !in it.substringAfter("android/view/View\$") },
                "Direct children must exclude grandchildren: $viewChildren"
            )
            assertTrue(dexFile.directChildBinaryNames("android/view/NoSuchClass").isEmpty())

            // Simple alias lookup (lazy index built on first call)
            val actionBar = assertNotNull(dexFile.classForSimpleAlias("ActionBar"))
            assertEquals("android/app/ActionBar", actionBar.binaryName)
            assertNull(dexFile.classForSimpleAlias("NonExistentSimpleAlias"))

            // Verify shell modules for nested classes via DexLibrary
            val library = assertNotNull(DexLibraryMounter.libraryFor(file))
            val viewClass = assertNotNull(library.classForTarget("android.view.View"))
            val viewModule = library.moduleTypeFor(viewClass)
            val onClickModule = assertIs<ModuleType>(viewModule.fields["OnClickListener"])
            assertEquals("OnClickListener", onClickModule.moduleName)
            assertIs<JavaInstanceType>(onClickModule.fields["__class"])
            assertTrue(onClickModule.methods.isEmpty(), "Nested inner classes should be lightweight shell modules")

            // Canonical dotted nested lookup via lazy suffix rewrite
            val listener = assertNotNull(library.classForTarget("android.view.View.OnClickListener"))
            assertEquals("android/view/View\$OnClickListener", listener.binaryName)
        } else {
            assertTrue(dexFile.directChildBinaryNames("com/example/NoSuchClass").isEmpty())
            assertNull(dexFile.classForSimpleAlias("NonExistentSimpleAlias"))
            val eager = parseDex(file.readBytes()).classes
            val topLevel = assertNotNull(eager.firstOrNull { '$' !in it.binaryName })
            val simpleName = topLevel.binaryName.substringAfterLast('/')
            assertNotNull(dexFile.classForSimpleAlias(simpleName))

            val library = assertNotNull(DexLibraryMounter.libraryFor(file))
            val nested = eager.firstOrNull { cls ->
                val idx = cls.binaryName.indexOf('$')
                idx > 0 && '$' !in cls.binaryName.substring(idx + 1) &&
                    cls.binaryName.substring(idx + 1).firstOrNull()?.isLetter() == true
            }
            if (nested != null) {
                val outerBinary = nested.binaryName.substringBefore('$')
                val innerSimple = nested.binaryName.substringAfter('$')
                val children = dexFile.directChildBinaryNames(outerBinary)
                assertTrue(nested.binaryName in children, "Missing ${nested.binaryName} in $children")
                val outerClass = assertNotNull(library.classForTarget(outerBinary.replace('/', '.')))
                val outerModule = library.moduleTypeFor(outerClass)
                val innerModule = assertIs<ModuleType>(outerModule.fields[innerSimple])
                assertEquals(innerSimple, innerModule.moduleName)
                assertIs<JavaInstanceType>(innerModule.fields["__class"])
                assertTrue(innerModule.methods.isEmpty())
                val dotted = "${outerBinary.replace('/', '.')}.$innerSimple"
                assertEquals(nested.binaryName, assertNotNull(library.classForTarget(dotted)).binaryName)
            }
        }
    }

    @Test
    fun lazyDexFile_decodeAllClasses_matchesEagerParseDexExactly() {
        val file = demoClassesDexFile
        assumeTrue(file != null && file.isFile)
        val bytes = file!!.readBytes()

        val eager = parseDex(bytes).classes
        val lazyFile = assertNotNull(DexFile.open(bytes))
        val lazyDecoded = lazyFile.decodeAllClasses()

        assertEquals(eager.size, lazyDecoded.size)
        assertEquals(eager, lazyDecoded, "DexFile.decodeAllClasses must match parseDex(bytes).classes identically")

        // Verify directChildBinaryNames matches full-catalog grouping on every class that has children.
        val expectedChildren = eager
            .filter { '$' in it.binaryName }
            .groupBy { it.binaryName.substringBeforeLast('$') }
            .mapValues { (_, list) -> list.map(DexClass::binaryName).toSet() }
        for ((parent, expected) in expectedChildren) {
            assertEquals(
                expected,
                lazyFile.directChildBinaryNames(parent).toSet(),
                "Direct children mismatch for $parent"
            )
        }
    }

    @Test
    fun androidDex_concurrentLookupsAndModuleAdaptation_areThreadSafe() {
        val frameworkFile = androidDexFile
        val file = frameworkFile ?: fallbackClassesDexFile
        assumeTrue(file != null && file.isFile)
        val library = assertNotNull(DexLibraryMounter.libraryFor(file!!))

        val targets = if (frameworkFile != null) {
            listOf(
                "android.app.Activity",
                "android.app.ActionBar",
                "android.content.Context",
                "android.content.Intent",
                "android.view.View",
                "android.view.View.OnClickListener",
                "android.widget.TextView",
                "android.widget.Button",
                "android.os.Bundle",
                "android.graphics.Bitmap"
            )
        } else {
            parseDex(file.readBytes()).classes
                .filter { '$' !in it.binaryName }
                .take(10)
                .map { it.binaryName.replace('/', '.') }
        }
        val simpleAlias = if (frameworkFile != null) "ActionBar" else targets.first().substringAfterLast('.')

        val threadCount = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures = List(threadCount) { worker ->
                pool.submit(Callable {
                    start.await()
                    val modules = ArrayList<ModuleType>(targets.size)
                    for (i in targets.indices) {
                        val target = targets[(i + worker) % targets.size]
                        val cls = assertNotNull(library.classForTarget(target), "Missing $target")
                        modules.add(library.moduleTypeFor(cls))
                    }
                    assertNotNull(library.classForSimpleAlias(simpleAlias))
                    modules.size
                })
            }
            start.countDown()
            for (future in futures) {
                assertEquals(targets.size, future.get(30, TimeUnit.SECONDS))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun extraProviders_memoizedByReference_onBodyOnlyEdits() {
        val engine = JvmWorkspaceEngine()
        val path = VirtualPath.of("main.lua")
        val initial = engine.build(
            LuaWorkspaceInput(
                files = mapOf(path to "import 'java.util.ArrayList'\nlocal x = ArrayList()\nreturn x")
            )
        ).snapshot

        val edited = engine.update(
            initial,
            WorkspaceDelta(
                upserts = mapOf(path to "import 'java.util.ArrayList'\nlocal y = 1 + 2\nlocal x = ArrayList()\nreturn x")
            )
        ).snapshot

        assertSame(
            initial.extraProviders,
            edited.extraProviders,
            "Body-only edits with unchanged imports/class-loads must reuse extraProviders by reference"
        )
    }

    @Test
    fun functionType_lazyName_preservesEqualityHashCodeCopyAndToString() {
        val a = FunctionType(
            parameters = listOf(FunctionParameter("x", PrimitiveType.NUMBER)),
            returnType = PrimitiveType.STRING
        )
        val b = FunctionType(
            parameters = listOf(FunctionParameter("x", PrimitiveType.NUMBER)),
            returnType = PrimitiveType.STRING
        )
        val explicit = FunctionType(
            parameters = listOf(FunctionParameter("x", PrimitiveType.NUMBER)),
            returnType = PrimitiveType.STRING,
            name = "fun(x: number): string"
        )
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(a, explicit)
        assertEquals(a.hashCode(), explicit.hashCode())
        assertEquals("fun(x: number): string", a.name)
        assertEquals(
            "FunctionType(parameters=${a.parameters}, returnType=${a.returnType}, typeParameters=[], name=fun(x: number): string)",
            a.toString()
        )

        val copied = a.copy(returnType = PrimitiveType.BOOLEAN)
        assertEquals("fun(x: number): boolean", copied.name)
        assertFalse(a == copied)

        val overloaded = OverloadedFunctionType(listOf(a, copied))
        assertEquals("fun(x: number): string (+1 overloads)", overloaded.name)
    }

    @Test
    fun lazyDexFile_unsortedTypeIds_fallsBackSafely() {
        // Minimal hand-built DEX where type_ids descriptor strings are NOT lexicographically
        // sorted ("Lcom/example/Outer;" -> "Lcom/example/Outer$Inner;" -> "I"), exercising
        // DexFile's unsorted fallback path for exact lookup, direct children, and simple alias.
        val out = ArrayList<Byte>(512)
        fun u1(v: Int) = out.add(v.toByte())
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
        fun patch4(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte()
            out[off + 1] = ((v shr 8) and 0xFF).toByte()
            out[off + 2] = ((v shr 16) and 0xFF).toByte()
            out[off + 3] = ((v shr 24) and 0xFF).toByte()
        }

        // Deliberately unsorted: 'L...' before 'I'
        val strings = listOf(
            "Lcom/example/Outer;",
            "Lcom/example/Outer\$Inner;",
            "I"
        )
        val stringIdsOff = 112
        val typeIdsOff = stringIdsOff + strings.size * 4
        val classDefsOff = typeIdsOff + strings.size * 4
        val stringDataOff = classDefsOff + 2 * 32

        repeat(112) { u1(0) }
        repeat(strings.size) { u4(0) } // string_ids
        for (i in strings.indices) u4(i) // type_ids
        // class_def 0: Outer (type 0)
        u4(0); u4(1); u4(-1); u4(0); u4(-1); u4(0); u4(0); u4(0)
        // class_def 1: Outer$Inner (type 1)
        u4(1); u4(1); u4(-1); u4(0); u4(-1); u4(0); u4(0); u4(0)
        check(out.size == stringDataOff)
        val offsets = IntArray(strings.size)
        for (i in strings.indices) {
            offsets[i] = out.size
            uleb(strings[i].length)
            for (ch in strings[i]) u1(ch.code)
            u1(0)
        }
        patch4(0x00, 0x0A786564); patch4(0x04, 0x00353330)
        patch4(0x20, out.size); patch4(0x24, 112); patch4(0x28, 0x12345678)
        patch4(0x38, strings.size); patch4(0x3C, stringIdsOff)
        patch4(0x40, strings.size); patch4(0x44, typeIdsOff)
        patch4(0x60, 2); patch4(0x64, classDefsOff)
        for (i in strings.indices) patch4(stringIdsOff + i * 4, offsets[i])

        val dexFile = assertNotNull(DexFile.open(out.toByteArray()))
        assertFalse(dexFile.isTypeIdsSorted, "Deliberately unsorted descriptors must trigger fallback")
        assertEquals(2, dexFile.classCount)
        assertEquals("com/example/Outer", dexFile.findClassBySlashBinaryName("com/example/Outer")?.binaryName)
        assertEquals("com/example/Outer\$Inner", dexFile.findClassBySlashBinaryName("com/example/Outer\$Inner")?.binaryName)
        assertEquals(listOf("com/example/Outer\$Inner"), dexFile.directChildBinaryNames("com/example/Outer"))
        assertEquals("com/example/Outer\$Inner", dexFile.classForSimpleAlias("Inner")?.binaryName)
    }
}
