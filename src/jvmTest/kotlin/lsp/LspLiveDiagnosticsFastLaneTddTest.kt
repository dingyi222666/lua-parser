package lsp

import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.lsp.LuaLanguageService
import io.github.dingyi222666.luaparser.lsp.LuaTextDocumentService
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceFolder
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LspLiveDiagnosticsFastLaneTddTest {

    private fun heavySource(unusedName: String): String =
        "local $unusedName = 1\nlocal item = { value = 1 }\n" +
            List(40) { "print(item.value)" }.joinToString("\n")

    private fun readField(service: LuaLanguageService, name: String): Any? =
        LuaLanguageService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    private fun isLiveDiagnosticsIdle(service: LuaLanguageService): Boolean {
        val lock = readField(service, "liveDiagnosticLock")!!
        return synchronized(lock) {
            readField(service, "liveDiagnosticRunning") == false &&
                readField(service, "editedCheckRunning") == false &&
                readField(service, "pendingLiveDiagnostics") == null &&
                readField(service, "pendingEditedCheck") == null &&
                (readField(service, "inFlightLiveChecks") as Collection<*>).isEmpty()
        }
    }

    private fun await(timeoutSeconds: Long = 15, message: String = "condition did not settle", predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(20)
        }
        assertTrue(predicate(), message)
    }

    @Test
    fun fast_edited_lane_spawns_and_publishes_edited_file_while_slow_lane_is_blocked_on_heavy_file() {
        val root = Files.createTempDirectory("fast-lane-unblocked")
        val heavyPath = root.resolve("heavy.lua")
        val fastPath = root.resolve("fast.lua")
        val heavyInitial = heavySource("unusedHeavyMarker")
        val fastInitial = "local usedFast = 1\nprint(usedFast)"
        Files.writeString(heavyPath, heavyInitial)
        Files.writeString(fastPath, fastInitial)
        val heavyUri = heavyPath.toUri().toString()
        val fastUri = fastPath.toUri().toString()

        val slowLaneBlocked = CountDownLatch(1)
        val releaseSlowLane = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        val checkedByThread = ConcurrentHashMap<String, String>()
        val reports = ConcurrentHashMap<String, List<Diagnostic>>()

        val engine = object : JvmWorkspaceEngine(analysisCheckpoint = {
            if (Thread.currentThread().name == "lsp-live-diagnostics" && blockOnce.compareAndSet(true, false)) {
                slowLaneBlocked.countDown()
                check(releaseSlowLane.await(15, TimeUnit.SECONDS))
            }
        }) {
            override val checkDiagnostics = false
        }

        val service = LuaLanguageService(engine = engine, deferDocumentAnalysis = true)
        service.onLiveDiagnosticsFileChecked = { path ->
            checkedByThread[path.value.substringAfterLast('/')] = Thread.currentThread().name
        }
        val documents = LuaTextDocumentService(service, publishDiagnostics = { reports[it.uri] = it.diagnostics })

        try {
            service.initialize(InitializeParams().apply {
                workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), "workspace"))
            })
            assertTrue(service.flushBackgroundRebuild(10_000))

            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(heavyUri, "lua", 1, heavyInitial)))
            assertTrue(slowLaneBlocked.await(10, TimeUnit.SECONDS), "slow lane should enter heavy.lua check")

            // While slow lane is still blocked on heavy.lua, open and edit fast.lua.
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(fastUri, "lua", 1, fastInitial)))
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(fastUri, 2),
                    listOf(TextDocumentContentChangeEvent("local unusedFastLaneMarker = 1\nprint('fast')"))
                )
            )

            // Fast edited lane must spawn and publish fast.lua diagnostics BEFORE slow lane is released.
            await(message = "fast edited lane did not publish fast.lua while slow lane was blocked: $reports") {
                reports[fastUri].orEmpty().any { it.message.contains("unusedFastLaneMarker") }
            }
            assertEquals(1L, releaseSlowLane.count, "slow lane must still be blocked when fast lane publishes")
            assertEquals(
                "lsp-live-diagnostics-edited",
                checkedByThread["fast.lua"],
                "fast.lua must be checked by the lsp-live-diagnostics-edited fast lane"
            )

            // Now release slow lane and ensure heavy.lua finishes cleanly too.
            releaseSlowLane.countDown()
            await(message = "slow lane did not publish heavy.lua after release: $reports") {
                reports[heavyUri].orEmpty().any { it.message.contains("unusedHeavyMarker") }
            }
            assertEquals("lsp-live-diagnostics", checkedByThread["heavy.lua"])
            await(message = "live diagnostics state did not return to idle") { isLiveDiagnosticsIdle(service) }
        } finally {
            releaseSlowLane.countDown()
            service.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun sequential_edits_v1_v2_then_slow_lane_completes_then_v3_never_starve_or_leave_stale_pending_edited_check() {
        val root = Files.createTempDirectory("fast-lane-v1-v2-v3")
        val heavyPath = root.resolve("heavy.lua")
        val fastPath = root.resolve("fast.lua")
        val heavyV1 = heavySource("unusedHeavyV1")
        val fastV1 = "local cleanFast = 1\nprint(cleanFast)"
        Files.writeString(heavyPath, heavyV1)
        Files.writeString(fastPath, fastV1)
        val heavyUri = heavyPath.toUri().toString()
        val fastUri = fastPath.toUri().toString()

        val slowLaneBlocked = CountDownLatch(1)
        val releaseSlowLane = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        val reports = ConcurrentHashMap<String, List<Diagnostic>>()

        val engine = object : JvmWorkspaceEngine(analysisCheckpoint = {
            if (Thread.currentThread().name == "lsp-live-diagnostics" && blockOnce.compareAndSet(true, false)) {
                slowLaneBlocked.countDown()
                check(releaseSlowLane.await(15, TimeUnit.SECONDS))
            }
        }) {
            override val checkDiagnostics = false
        }

        val service = LuaLanguageService(engine = engine, deferDocumentAnalysis = true)
        val documents = LuaTextDocumentService(service, publishDiagnostics = { reports[it.uri] = it.diagnostics })

        try {
            service.initialize(InitializeParams().apply {
                workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), "workspace"))
            })
            assertTrue(service.flushBackgroundRebuild(10_000))

            // v1: slow lane starts and blocks on heavy.lua.
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(heavyUri, "lua", 1, heavyV1)))
            assertTrue(slowLaneBlocked.await(10, TimeUnit.SECONDS))

            // v2: edit arrives while slow lane is running -> populates pendingEditedCheck and spawns fast lane.
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(fastUri, "lua", 1, fastV1)))
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(fastUri, 2),
                    listOf(TextDocumentContentChangeEvent("local unusedFastV2 = 1\nprint('v2')"))
                )
            )
            await(message = "v2 diagnostics must publish via fast lane while slow lane is blocked: $reports") {
                reports[fastUri].orEmpty().any { it.message.contains("unusedFastV2") }
            }

            // Let slow lane complete v1/v2 and verify all lane state settles cleanly.
            releaseSlowLane.countDown()
            await(message = "heavy.lua v1 diagnostics did not publish: $reports") {
                reports[heavyUri].orEmpty().any { it.message.contains("unusedHeavyV1") }
            }
            await(message = "lanes must settle cleanly after v2") { isLiveDiagnosticsIdle(service) }

            // v3: subsequent edit after slow lane completed must NOT be aborted by a stale pendingEditedCheck.
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(fastUri, 3),
                    listOf(TextDocumentContentChangeEvent("local unusedFastV3 = 1\nprint('v3')"))
                )
            )
            await(message = "v3 diagnostics starved or dropped: $reports") {
                val diag = reports[fastUri].orEmpty()
                diag.any { it.message.contains("unusedFastV3") } &&
                    diag.none { it.message.contains("unusedFastV2") }
            }
            await(message = "lanes must settle cleanly after v3") { isLiveDiagnosticsIdle(service) }

            // v4: edit on heavy.lua also publishes cleanly without starvation.
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(heavyUri, 2),
                    listOf(TextDocumentContentChangeEvent("local unusedHeavyV4 = 1\nprint('v4')"))
                )
            )
            await(message = "v4 diagnostics on heavy.lua did not publish: $reports") {
                val diag = reports[heavyUri].orEmpty()
                diag.any { it.message.contains("unusedHeavyV4") } &&
                    diag.none { it.message.contains("unusedHeavyV1") }
            }
            await(message = "lanes must settle cleanly after v4") { isLiveDiagnosticsIdle(service) }
        } finally {
            releaseSlowLane.countDown()
            service.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun same_file_rapid_edits_v1_v2_v3_never_starve_and_close_resets_lane_flags() {
        val root = Files.createTempDirectory("fast-lane-same-file")
        val mainPath = root.resolve("main.lua")
        val mainV1 = heavySource("unusedSingleV1")
        Files.writeString(mainPath, mainV1)
        val mainUri = mainPath.toUri().toString()

        val slowLaneBlocked = CountDownLatch(1)
        val releaseSlowLane = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        val reports = ConcurrentHashMap<String, List<Diagnostic>>()

        val engine = object : JvmWorkspaceEngine(analysisCheckpoint = {
            if (Thread.currentThread().name == "lsp-live-diagnostics" && blockOnce.compareAndSet(true, false)) {
                slowLaneBlocked.countDown()
                check(releaseSlowLane.await(15, TimeUnit.SECONDS))
            }
        }) {
            override val checkDiagnostics = false
        }

        val service = LuaLanguageService(engine = engine, deferDocumentAnalysis = true)
        val documents = LuaTextDocumentService(service, publishDiagnostics = { reports[it.uri] = it.diagnostics })

        try {
            service.initialize(InitializeParams().apply {
                workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), "workspace"))
            })
            assertTrue(service.flushBackgroundRebuild(10_000))

            // v1 blocked on slow lane.
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(mainUri, "lua", 1, mainV1)))
            assertTrue(slowLaneBlocked.await(10, TimeUnit.SECONDS))

            // v2 edits the same file while slow lane is still blocked on v1.
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(mainUri, 2),
                    listOf(TextDocumentContentChangeEvent("local unusedSingleV2 = 1\nprint('v2')"))
                )
            )
            await(message = "v2 diagnostics for main.lua must publish while slow lane is blocked on v1: $reports") {
                reports[mainUri].orEmpty().any { it.message.contains("unusedSingleV2") }
            }
            assertEquals(1L, releaseSlowLane.count, "v2 must finish before v1 slow lane unblocks")

            // Unblock v1 slow lane; it must abort obsolete v1 and settle cleanly.
            releaseSlowLane.countDown()
            await(message = "lanes did not settle after obsolete v1 abort") { isLiveDiagnosticsIdle(service) }
            assertFalse(reports[mainUri].orEmpty().any { it.message.contains("unusedSingleV1") })

            // v3 edit on the same file must publish cleanly.
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(mainUri, 3),
                    listOf(TextDocumentContentChangeEvent("local unusedSingleV3 = 1\nprint('v3')"))
                )
            )
            await(message = "v3 diagnostics for main.lua starved: $reports") {
                val diag = reports[mainUri].orEmpty()
                diag.any { it.message.contains("unusedSingleV3") } &&
                    diag.none { it.message.contains("unusedSingleV2") } &&
                    diag.none { it.message.contains("unusedSingleV1") }
            }
            await(message = "lanes did not settle after v3") { isLiveDiagnosticsIdle(service) }
        } finally {
            releaseSlowLane.countDown()
            service.close()
            assertFalse(readField(service, "liveDiagnosticRunning") as Boolean)
            assertFalse(readField(service, "editedCheckRunning") as Boolean)
            assertNull(readField(service, "pendingLiveDiagnostics"))
            assertNull(readField(service, "pendingEditedCheck"))
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun edited_lane_preempts_stale_edit_and_publishes_newer_edit_while_slow_lane_remains_blocked() {
        val root = Files.createTempDirectory("fast-lane-coalesce")
        val heavyPath = root.resolve("heavy.lua")
        val fastPath = root.resolve("fast.lua")
        val heavyV1 = heavySource("unusedHeavyCoalesce")
        val fastV1 = "local ok = 1\nprint(ok)"
        Files.writeString(heavyPath, heavyV1)
        Files.writeString(fastPath, fastV1)
        val heavyUri = heavyPath.toUri().toString()
        val fastUri = fastPath.toUri().toString()

        val slowLaneBlocked = CountDownLatch(1)
        val releaseSlowLane = CountDownLatch(1)
        val editedLaneBlocked = CountDownLatch(1)
        val releaseEditedLane = CountDownLatch(1)
        val blockSlowOnce = AtomicBoolean(true)
        val blockEditedOnce = AtomicBoolean(true)
        val reports = ConcurrentHashMap<String, List<Diagnostic>>()

        val engine = object : JvmWorkspaceEngine(analysisCheckpoint = {
            when (Thread.currentThread().name) {
                "lsp-live-diagnostics" -> if (blockSlowOnce.compareAndSet(true, false)) {
                    slowLaneBlocked.countDown()
                    check(releaseSlowLane.await(15, TimeUnit.SECONDS))
                }
                "lsp-live-diagnostics-edited" -> if (blockEditedOnce.compareAndSet(true, false)) {
                    editedLaneBlocked.countDown()
                    check(releaseEditedLane.await(15, TimeUnit.SECONDS))
                }
            }
        }) {
            override val checkDiagnostics = false
        }

        val service = LuaLanguageService(engine = engine, deferDocumentAnalysis = true)
        val documents = LuaTextDocumentService(service, publishDiagnostics = { reports[it.uri] = it.diagnostics })

        try {
            service.initialize(InitializeParams().apply {
                workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), "workspace"))
            })
            assertTrue(service.flushBackgroundRebuild(10_000))

            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(heavyUri, "lua", 1, heavyV1)))
            assertTrue(slowLaneBlocked.await(10, TimeUnit.SECONDS))

            // Edit v2 blocks inside lsp-live-diagnostics-edited.
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(fastUri, "lua", 1, fastV1)))
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(fastUri, 2),
                    listOf(TextDocumentContentChangeEvent(heavySource("unusedFastStaleV2")))
                )
            )
            assertTrue(editedLaneBlocked.await(10, TimeUnit.SECONDS), "fast lane should start checking v2")

            // Edit v3 supersedes v2 while BOTH slow lane and edited lane are blocked.
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(fastUri, 3),
                    listOf(TextDocumentContentChangeEvent("local unusedFastFreshV3 = 1\nprint('fresh-v3')"))
                )
            )
            // Release edited lane; it must preempt v2 and publish v3 while slow lane is STILL blocked.
            releaseEditedLane.countDown()
            await(message = "edited lane did not preempt v2 and publish v3 while slow lane was blocked: $reports") {
                val diag = reports[fastUri].orEmpty()
                diag.any { it.message.contains("unusedFastFreshV3") } &&
                    diag.none { it.message.contains("unusedFastStaleV2") }
            }
            assertEquals(1L, releaseSlowLane.count, "slow lane must still be blocked when fast lane publishes v3")

            // Release slow lane and verify everything settles cleanly.
            releaseSlowLane.countDown()
            await(message = "heavy.lua did not publish after slow lane release: $reports") {
                reports[heavyUri].orEmpty().any { it.message.contains("unusedHeavyCoalesce") }
            }
            await(message = "lanes did not return to idle") { isLiveDiagnosticsIdle(service) }
        } finally {
            releaseEditedLane.countDown()
            releaseSlowLane.countDown()
            service.close()
            root.toFile().deleteRecursively()
        }
    }
}
