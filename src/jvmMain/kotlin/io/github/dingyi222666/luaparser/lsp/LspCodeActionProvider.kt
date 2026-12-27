package io.github.dingyi222666.luaparser.lsp

import io.github.dingyi222666.luaparser.interop.jvm.DexLibraryMounter
import io.github.dingyi222666.luaparser.interop.jvm.JvmClassModuleProvider
import io.github.dingyi222666.luaparser.interop.jvm.JvmClasspathEnumerator
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.binder.isVisibleAtPosition
import io.github.dingyi222666.luaparser.semantic.checker.DiagnosticSuppressionParser
import io.github.dingyi222666.luaparser.semantic.checker.UNUSED_LOCAL_CODE
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSemanticFile
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.Position as LspPosition
import org.eclipse.lsp4j.Range as LspRange
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile

/**
 * LSP `textDocument/codeAction` quick-fix provider:
 * 1. ALua+ auto-import quick fix (`Import '<fqn>'`) for UpperCamel Java/Android/DEX classes.
 * 2. Unused local quick fix (`Prefix '<name>' with '_'`) for `checker.local.unused`.
 * 3. Diagnostic suppression quick fix (`Disable '<alias>' on this line`) inserting
 *    `---@diagnostic disable-next-line: <alias>` for any semantic checker diagnostic.
 */
internal object LspCodeActionProvider {

    private const val GLOBAL_UNRESOLVED_CODE = "checker.global.unresolved"
    private const val MAX_IMPORT_CANDIDATES = 5
    private const val JVM_CLASS_PROVIDER_PREFIX = "__jvm__/classes/"
    private const val JVM_CLASS_PROVIDER_SUFFIX = ".lua"

    private val IMPORT_LINE_REGEX = Regex("""^\s*import\s*(?:\(\s*)?["']([^"'\n]+)["']\s*\)?""")
    private val REQUIRE_IMPORT_REGEX = Regex("""^\s*require\s*(?:\(\s*)?["']import["']\s*\)?""")
    private val UNRESOLVED_GLOBAL_MSG_REGEX = Regex("""Unresolved global '([A-Za-z_][A-Za-z0-9_]*)'""")
    private val DISABLE_NEXT_LINE_REGEX = Regex("""^(\s*---?\s*@diagnostic\s+disable-next-line)\s*:(.*)$""", RegexOption.IGNORE_CASE)

    /** Common Android framework packages probed in addition to `jvm.importPrefixes`. */
    private val COMMON_ANDROID_PACKAGES = listOf(
        "android.widget",
        "android.view",
        "android.content",
        "android.app",
        "android.graphics.drawable",
        "android.graphics",
        "android.os",
        "android.net",
        "android.text",
        "android.util",
        "android.webkit",
        "android.animation",
        "android.database",
        "android.provider",
        "android.media",
        "com.androlua"
    )

    /** Common JDK packages probed in addition to `jvm.importPrefixes`. */
    private val COMMON_JDK_PACKAGES = listOf(
        "java.util",
        "java.io",
        "java.lang",
        "java.net",
        "java.nio.file",
        "java.nio.charset",
        "java.util.concurrent",
        "java.util.regex",
        "java.text",
        "java.math",
        "java.time",
        "java.security",
        "javax.crypto"
    )

    private val DEPRIORITIZED_PACKAGE_PREFIXES = listOf(
        "java.awt.",
        "javax.swing.",
        "org.w3c.",
        "org.xml.",
        "org.ietf.",
        "org.omg."
    )

    private val EXCLUDED_PACKAGE_PREFIXES = listOf(
        "sun.",
        "com.sun.",
        "jdk.internal.",
        "java.lang.invoke."
    )

    private val classpathEnumerator = JvmClasspathEnumerator(
        baseClassLoader = LspCodeActionProvider::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
        analysisCheckpoint = {}
    )

    /** Process-wide JAR simple-name -> FQNs index keyed by `(absolutePath#lastModified#length)`. */
    private val jarSimpleNameCache = ConcurrentHashMap<String, Map<String, List<String>>>()

    /** Process-wide DEX simple-name -> FQNs index keyed by `DexLibrary.cacheIdentity`. */
    private val dexSimpleNameCache = ConcurrentHashMap<String, Map<String, List<String>>>()

    private data class ExistingImports(
        val explicitFqns: Set<String>,
        val wildcardPackages: Set<String>,
        val simpleNames: Set<String>,
        val dexFilePaths: List<String>
    )

    fun codeActions(
        params: CodeActionParams,
        uri: String,
        source: String,
        semanticFile: WorkspaceSemanticFile?,
        workspaceMetadata: Map<String, String>
    ): List<Either<Command, CodeAction>> {
        val only = params.context?.only
        if (only != null && only.isNotEmpty() && only.none(::allowsQuickFix)) {
            return emptyList()
        }

        val lineEnding = if ("\r\n" in source) "\r\n" else "\n"
        val lines = source.split('\n').map { it.trimEnd('\r') }
        val requestRange = params.range
        val contextDiagnostics = params.context?.diagnostics.orEmpty()
        val matchingDiagnostics = if (requestRange == null) {
            contextDiagnostics
        } else {
            contextDiagnostics.filter { diagnostic ->
                val diagRange = diagnostic.range
                diagRange == null || rangesOverlap(diagRange, requestRange)
            }
        }

        val existingImports = scanExistingImports(lines)
        val actions = mutableListOf<CodeAction>()
        val seenKeys = linkedSetOf<Pair<String, String>>()

        fun addAction(action: CodeAction) {
            val key = (action.kind ?: "") to action.title
            if (seenKeys.add(key)) {
                actions.add(action)
            }
        }

        var emittedAutoImport = false
        for (diagnostic in matchingDiagnostics) {
            val code = diagnosticCodeString(diagnostic)
            if (!DiagnosticSuppressionParser.isCheckerDiagnosticCode(code)) {
                continue
            }
            val normalizedCode = code!!.trim().lowercase()
            val diagRange = diagnostic.range

            // 1. ALua+ Auto-Import Quick Fix for unresolved UpperCamel identifiers.
            if (normalizedCode == GLOBAL_UNRESOLVED_CODE ||
                normalizedCode == "undefined-global" ||
                normalizedCode == "lowercase-global"
            ) {
                val identifier = extractIdentifierFromRange(lines, diagRange)
                    ?: UNRESOLVED_GLOBAL_MSG_REGEX.find(diagnostic.message.orEmpty())?.groupValues?.get(1)
                if (identifier != null && isUpperCamelIdentifier(identifier)) {
                    val diagLine = diagRange?.start?.line?.coerceIn(0, lines.lastIndex) ?: 0
                    val candidates = resolveAutoImportCandidates(
                        simpleName = identifier,
                        existingImports = existingImports,
                        semanticFile = semanticFile,
                        workspaceMetadata = workspaceMetadata
                    ).filterNot { it in existingImports.explicitFqns }

                    candidates.forEachIndexed { index, fqn ->
                        emittedAutoImport = true
                        val edit = buildImportInsertEdit(lines, lineEnding, diagLine, fqn)
                        addAction(
                            CodeAction("Import '$fqn'").apply {
                                kind = CodeActionKind.QuickFix
                                diagnostics = listOf(diagnostic)
                                isPreferred = (index == 0)
                                this.edit = WorkspaceEdit(mapOf(uri to listOf(edit)))
                            }
                        )
                    }
                }
            }

            // 2. Unused Local Quick Fix: Prefix '<name>' with '_'
            if (normalizedCode == UNUSED_LOCAL_CODE || normalizedCode == "unused-local") {
                val identRange = diagRange?.takeIf { isSingleLineValidRange(lines, it) }
                val name = identRange?.let { sliceSingleLineRange(lines, it) }
                if (identRange != null && name != null && isValidLuaIdentifier(name) && !name.startsWith("_")) {
                    addAction(
                        CodeAction("Prefix '$name' with '_'").apply {
                            kind = CodeActionKind.QuickFix
                            diagnostics = listOf(diagnostic)
                            isPreferred = true
                            edit = WorkspaceEdit(mapOf(uri to listOf(TextEdit(identRange, "_$name"))))
                        }
                    )
                }
            }

            // 3. Suppress Diagnostic Quick Fix (for any checker diagnostic).
            if (diagRange != null && diagRange.start.line in lines.indices) {
                val alias = DiagnosticSuppressionParser.preferredLuaLsAlias(code)
                val edit = buildSuppressLineEdit(lines, lineEnding, diagRange.start.line, alias)
                addAction(
                    CodeAction("Disable '$alias' on this line").apply {
                        kind = CodeActionKind.QuickFix
                        diagnostics = listOf(diagnostic)
                        this.edit = WorkspaceEdit(mapOf(uri to listOf(edit)))
                    }
                )
            }
        }

        // Cursor-based ALua+ auto-import when no checker diagnostic triggered an import
        // action (e.g. UpperCamel identifiers that ExpressionUsageChecker skips under S3,
        // or when another diagnostic like unused-local overlaps the requested range).
        if (!emittedAutoImport && requestRange != null) {
            val cursorIdent = extractCursorUpperCamelIdentifier(lines, requestRange)
            if (cursorIdent != null &&
                cursorIdent.name !in existingImports.simpleNames &&
                !isDeclaredInFile(cursorIdent.name, requestRange.start, semanticFile)
            ) {
                val candidates = resolveAutoImportCandidates(
                    simpleName = cursorIdent.name,
                    existingImports = existingImports,
                    semanticFile = semanticFile,
                    workspaceMetadata = workspaceMetadata
                ).filterNot { fqn ->
                    fqn in existingImports.explicitFqns ||
                        fqn.substringBeforeLast('.', "") in existingImports.wildcardPackages
                }
                candidates.forEachIndexed { index, fqn ->
                    val edit = buildImportInsertEdit(lines, lineEnding, requestRange.start.line, fqn)
                    addAction(
                        CodeAction("Import '$fqn'").apply {
                            kind = CodeActionKind.QuickFix
                            isPreferred = (index == 0)
                            this.edit = WorkspaceEdit(mapOf(uri to listOf(edit)))
                        }
                    )
                }
            }
        }

        return actions.map { Either.forRight<Command, CodeAction>(it) }
    }

    private fun allowsQuickFix(requestedKind: String): Boolean {
        val trimmed = requestedKind.trim()
        if (trimmed.isEmpty()) return true
        return trimmed == CodeActionKind.QuickFix ||
            trimmed.startsWith("${CodeActionKind.QuickFix}.") ||
            CodeActionKind.QuickFix.startsWith("$trimmed.")
    }

    private fun diagnosticCodeString(diagnostic: Diagnostic): String? {
        val code = diagnostic.code ?: return null
        return if (code.isLeft) code.left else code.right?.toString()
    }

    private fun rangesOverlap(a: LspRange, b: LspRange): Boolean {
        return compareLspPositions(a.start, b.end) <= 0 && compareLspPositions(b.start, a.end) <= 0
    }

    private fun compareLspPositions(a: LspPosition, b: LspPosition): Int {
        val lineCmp = a.line.compareTo(b.line)
        return if (lineCmp != 0) lineCmp else a.character.compareTo(b.character)
    }

    private fun isSingleLineValidRange(lines: List<String>, range: LspRange): Boolean {
        val line = range.start.line
        if (line != range.end.line || line !in lines.indices) return false
        val text = lines[line]
        return range.start.character >= 0 &&
            range.end.character > range.start.character &&
            range.end.character <= text.length
    }

    private fun sliceSingleLineRange(lines: List<String>, range: LspRange): String? {
        if (!isSingleLineValidRange(lines, range)) return null
        return lines[range.start.line].substring(range.start.character, range.end.character)
    }

    private fun extractIdentifierFromRange(lines: List<String>, range: LspRange?): String? {
        if (range == null) return null
        val sliced = sliceSingleLineRange(lines, range)?.trim()
        if (!sliced.isNullOrEmpty() && isValidLuaIdentifier(sliced)) {
            return sliced
        }
        return extractIdentifierAtPosition(lines, range.start)?.name
    }

    private data class CursorIdentifier(
        val name: String,
        val startCol: Int,
        val endCol: Int
    )

    private fun extractCursorUpperCamelIdentifier(
        lines: List<String>,
        range: LspRange
    ): CursorIdentifier? {
        if (range.start.line != range.end.line || range.start.line !in lines.indices) {
            return null
        }
        val lineText = lines[range.start.line]
        // Skip comments on the line before the cursor.
        val commentIdx = lineText.indexOf("--")
        if (commentIdx >= 0 && range.start.character >= commentIdx) {
            return null
        }
        val ident = extractIdentifierAtPosition(lines, range.start) ?: return null
        if (!isUpperCamelIdentifier(ident.name)) {
            return null
        }
        // Skip member accesses (`obj.TextView` or `obj:TextView`) and string literals.
        var before = ident.startCol - 1
        while (before >= 0 && lineText[before].isWhitespace()) {
            before--
        }
        if (before >= 0 && (lineText[before] == '.' || lineText[before] == ':' || lineText[before] == '"' || lineText[before] == '\'')) {
            return null
        }
        return ident
    }

    private fun extractIdentifierAtPosition(lines: List<String>, pos: LspPosition): CursorIdentifier? {
        if (pos.line !in lines.indices) return null
        val lineText = lines[pos.line]
        if (lineText.isEmpty()) return null
        var col = pos.character.coerceIn(0, lineText.length)
        if (col == lineText.length || !isLuaIdentPart(lineText[col])) {
            if (col > 0 && isLuaIdentPart(lineText[col - 1])) {
                col -= 1
            } else {
                return null
            }
        }
        var start = col
        while (start > 0 && isLuaIdentPart(lineText[start - 1])) {
            start--
        }
        var end = col + 1
        while (end < lineText.length && isLuaIdentPart(lineText[end])) {
            end++
        }
        val name = lineText.substring(start, end)
        return if (isValidLuaIdentifier(name)) CursorIdentifier(name, start, end) else null
    }

    private fun isLuaIdentPart(ch: Char): Boolean = ch == '_' || ch.isLetterOrDigit()

    private fun isUpperCamelIdentifier(name: String): Boolean {
        if (name.length < 2 || !isValidLuaIdentifier(name)) return false
        val first = name[0]
        return first in 'A'..'Z'
    }

    private fun isDeclaredInFile(
        name: String,
        lspPosition: LspPosition,
        semanticFile: WorkspaceSemanticFile?
    ): Boolean {
        val binder = semanticFile?.snapshot?.binder ?: return false
        val parserPos = lspPosition.toParserPosition()
        var scope = binder.positionQueries.getScopeAt(parserPos) ?: binder.scopeGraph.rootScope
        while (true) {
            val decls = binder.positionQueries.valueDeclarationsInScope(scope.id, name)
            if (decls.any { it.origin == DeclarationOrigin.AST && it.isVisibleAtPosition(parserPos) }) {
                return true
            }
            val parentId = scope.parentId ?: break
            scope = binder.scopeGraph.getScope(parentId) ?: break
        }
        return false
    }

    private fun scanExistingImports(lines: List<String>): ExistingImports {
        val explicitFqns = linkedSetOf<String>()
        val wildcardPackages = linkedSetOf<String>()
        val simpleNames = linkedSetOf<String>()
        val dexFilePaths = mutableListOf<String>()

        for (line in lines) {
            val match = IMPORT_LINE_REGEX.find(line) ?: continue
            val rawTarget = match.groupValues[1].trim()
            if (rawTarget.isEmpty()) continue
            val withoutPrefix = rawTarget.substringAfter(':', rawTarget).trim()
            if (':' in rawTarget) {
                val prefixPath = rawTarget.substringBefore(':').trim()
                if (prefixPath.isNotEmpty()) {
                    dexFilePaths += prefixPath
                }
            } else if (rawTarget.endsWith(".dex", ignoreCase = true) || rawTarget.endsWith(".apk", ignoreCase = true)) {
                dexFilePaths += rawTarget
                continue
            }
            if (withoutPrefix.endsWith(".*")) {
                wildcardPackages += withoutPrefix.removeSuffix(".*")
            } else if ('.' in withoutPrefix) {
                explicitFqns += withoutPrefix
                val simple = withoutPrefix.substringAfterLast('.').substringAfterLast('$')
                if (simple.isNotEmpty()) {
                    simpleNames += simple
                }
            }
        }

        return ExistingImports(
            explicitFqns = explicitFqns,
            wildcardPackages = wildcardPackages,
            simpleNames = simpleNames,
            dexFilePaths = dexFilePaths
        )
    }

    private fun buildImportInsertEdit(
        lines: List<String>,
        lineEnding: String,
        diagnosticLine: Int,
        fqn: String
    ): TextEdit {
        val scanLimit = diagnosticLine.coerceIn(0, lines.size)
        var lastHeaderLine = -1
        for (i in 0 until scanLimit) {
            val line = lines[i]
            if (IMPORT_LINE_REGEX.containsMatchIn(line) || REQUIRE_IMPORT_REGEX.containsMatchIn(line)) {
                lastHeaderLine = i
            }
        }
        val insertLine = when {
            lastHeaderLine >= 0 -> lastHeaderLine + 1
            lines.isNotEmpty() && lines[0].startsWith("#!") -> 1
            else -> 0
        }
        val statement = "import \"$fqn\""
        return if (insertLine >= lines.size) {
            val lastLineIdx = (lines.size - 1).coerceAtLeast(0)
            val lastCol = lines.getOrNull(lastLineIdx)?.length ?: 0
            val pos = LspPosition(lastLineIdx, lastCol)
            TextEdit(LspRange(pos, pos), "$lineEnding$statement")
        } else {
            val pos = LspPosition(insertLine, 0)
            TextEdit(LspRange(pos, pos), "$statement$lineEnding")
        }
    }

    private fun buildSuppressLineEdit(
        lines: List<String>,
        lineEnding: String,
        diagnosticLine: Int,
        alias: String
    ): TextEdit {
        // If the immediately preceding line already has a `disable-next-line: ...` directive,
        // append `, <alias>` to it so both codes continue suppressing `diagnosticLine`.
        if (diagnosticLine > 0) {
            val prevLine = lines[diagnosticLine - 1]
            val match = DISABLE_NEXT_LINE_REGEX.matchEntire(prevLine)
            if (match != null) {
                val existingCodes = match.groupValues[2].trim()
                val appendText = if (existingCodes.isEmpty()) " $alias" else ", $alias"
                val endPos = LspPosition(diagnosticLine - 1, prevLine.length)
                return TextEdit(LspRange(endPos, endPos), appendText)
            }
        }
        val lineText = lines[diagnosticLine]
        val indent = lineText.takeWhile { it == ' ' || it == '\t' }
        val insertPos = LspPosition(diagnosticLine, 0)
        return TextEdit(
            LspRange(insertPos, insertPos),
            "${indent}---@diagnostic disable-next-line: $alias$lineEnding"
        )
    }

    private fun resolveAutoImportCandidates(
        simpleName: String,
        existingImports: ExistingImports,
        semanticFile: WorkspaceSemanticFile?,
        workspaceMetadata: Map<String, String>
    ): List<String> {
        val configuration = JvmWorkspaceConfiguration.fromMetadata(workspaceMetadata)
            .normalized(JvmClassModuleProvider.DEFAULT_IMPORT_PREFIXES)
        val classLoader = configuration.classLoader ?: classpathEnumerator.classLoaderFor(configuration)
        val candidates = linkedSetOf<String>()

        // 1. Engine-scoped target resolver (honors custom JvmWorkspaceEngine configurations).
        val resolveImportTarget = semanticFile?.snapshot?.workspaceContext?.resolveImportTarget
        if (resolveImportTarget != null) {
            extractClassFqn(resolveImportTarget(simpleName)?.providerPath?.value)?.let { fqn ->
                if (fqn.substringAfterLast('.') == simpleName) {
                    candidates += fqn
                }
            }
            for (prefix in configuration.importPrefixes) {
                val target = "$prefix.$simpleName"
                extractClassFqn(resolveImportTarget(target)?.providerPath?.value)?.let { fqn ->
                    candidates += fqn
                }
            }
        }

        // 2. Direct ClassLoader probes across configured importPrefixes + common Android/JDK packages.
        val probePackages = linkedSetOf<String>().apply {
            addAll(configuration.importPrefixes)
            addAll(COMMON_ANDROID_PACKAGES)
            addAll(COMMON_JDK_PACKAGES)
        }
        for (pkg in probePackages) {
            val candidate = "$pkg.$simpleName"
            if (candidate !in candidates && classpathEnumerator.loadClassOrNull(candidate, classLoader) != null) {
                candidates += candidate
            }
        }

        // 3. Explicitly configured class FQNs.
        for (configuredClass in configuration.classes) {
            val normalized = configuredClass.substringAfter(':', configuredClass).trim()
            if (normalized.endsWith(".$simpleName")) {
                candidates += normalized
            }
        }

        // 4. Reflective JAR classpath index (android.jar, bundled runtime jar, user jars).
        for (entry in classpathEnumerator.reflectiveClasspathFiles(configuration)) {
            if (entry.isFile && entry.extension.equals("jar", ignoreCase = true)) {
                jarSimpleNameIndex(entry)[simpleName]?.let(candidates::addAll)
            }
        }

        // 5. Mounted DEX/APK libraries (android.dex, jvm.classpath dex entries, bare dex imports).
        val dexFiles = linkedSetOf<String>().apply {
            configuration.androidDex?.let(::add)
            addAll(configuration.classpathEntries)
            addAll(configuration.classes)
            addAll(configuration.androluaImports)
            addAll(existingImports.dexFilePaths)
        }
        for (path in dexFiles) {
            val file = File(path.trim())
            if (DexLibraryMounter.isMountableDexLibrary(file)) {
                DexLibraryMounter.libraryFor(file)?.let { dex ->
                    dexSimpleNameIndex(dex)[simpleName]?.let(candidates::addAll)
                }
            }
        }

        val prefixOrder = configuration.importPrefixes.withIndex().associate { it.value to it.index }
        val androidOrder = COMMON_ANDROID_PACKAGES.withIndex().associate { it.value to it.index }
        val jdkOrder = COMMON_JDK_PACKAGES.withIndex().associate { it.value to it.index }

        return candidates
            .asSequence()
            .filter(::isImportableFqn)
            .sortedWith(
                compareBy<String>(
                    { fqnPriorityTier(it, prefixOrder, androidOrder, jdkOrder) },
                    { fqnSubPriority(it, prefixOrder, androidOrder, jdkOrder) },
                    { it }
                )
            )
            .take(MAX_IMPORT_CANDIDATES)
            .toList()
    }

    private fun extractClassFqn(providerPath: String?): String? {
        if (providerPath == null) return null
        if (!providerPath.startsWith(JVM_CLASS_PROVIDER_PREFIX) || !providerPath.endsWith(JVM_CLASS_PROVIDER_SUFFIX)) {
            return null
        }
        val binary = providerPath
            .removePrefix(JVM_CLASS_PROVIDER_PREFIX)
            .removeSuffix(JVM_CLASS_PROVIDER_SUFFIX)
        if ('$' in binary) return null
        return binary.replace('/', '.')
    }

    private fun isImportableFqn(fqn: String): Boolean {
        if ('.' !in fqn || '$' in fqn) return false
        val simple = fqn.substringAfterLast('.')
        if (simple.isEmpty() || simple == "package-info" || simple == "module-info") return false
        return EXCLUDED_PACKAGE_PREFIXES.none { fqn.startsWith(it) }
    }

    private fun fqnPriorityTier(
        fqn: String,
        prefixOrder: Map<String, Int>,
        androidOrder: Map<String, Int>,
        jdkOrder: Map<String, Int>
    ): Int {
        val pkg = fqn.substringBeforeLast('.')
        return when {
            pkg in prefixOrder -> 0
            pkg in androidOrder -> 1
            pkg in jdkOrder -> 2
            pkg.startsWith("android.") || pkg.startsWith("androidx.") || pkg.startsWith("com.androlua") -> 3
            DEPRIORITIZED_PACKAGE_PREFIXES.any { fqn.startsWith(it) } -> 6
            pkg.startsWith("java.") || pkg.startsWith("javax.") -> 4
            else -> 5
        }
    }

    private fun fqnSubPriority(
        fqn: String,
        prefixOrder: Map<String, Int>,
        androidOrder: Map<String, Int>,
        jdkOrder: Map<String, Int>
    ): Int {
        val pkg = fqn.substringBeforeLast('.')
        return prefixOrder[pkg] ?: androidOrder[pkg] ?: jdkOrder[pkg] ?: Int.MAX_VALUE
    }

    private fun jarSimpleNameIndex(file: File): Map<String, List<String>> {
        val key = "${file.absolutePath}#${file.lastModified()}#${file.length()}"
        jarSimpleNameCache[key]?.let { return it }
        val built = runCatching {
            val index = HashMap<String, MutableList<String>>()
            JarFile(file).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (entry.isDirectory || !name.endsWith(".class")) continue
                    val withoutExt = name.removeSuffix(".class")
                    val lastSlash = withoutExt.lastIndexOf('/')
                    if (lastSlash <= 0) continue
                    val simpleName = withoutExt.substring(lastSlash + 1)
                    if ('$' in simpleName || simpleName == "package-info" || simpleName == "module-info") continue
                    val fqn = withoutExt.replace('/', '.')
                    index.getOrPut(simpleName) { mutableListOf() }.add(fqn)
                }
            }
            index
        }.getOrDefault(emptyMap())
        return jarSimpleNameCache.putIfAbsent(key, built) ?: built
    }

    private fun dexSimpleNameIndex(library: DexLibraryMounter.DexLibrary): Map<String, List<String>> {
        dexSimpleNameCache[library.cacheIdentity]?.let { return it }
        val index = HashMap<String, MutableList<String>>()
        for (binaryName in library.classBinaryNames()) {
            val lastSlash = binaryName.lastIndexOf('/')
            if (lastSlash <= 0) continue
            val simpleName = binaryName.substring(lastSlash + 1)
            if ('$' in simpleName || simpleName == "package-info" || simpleName == "module-info") continue
            val fqn = binaryName.replace('/', '.')
            index.getOrPut(simpleName) { mutableListOf() }.add(fqn)
        }
        return dexSimpleNameCache.putIfAbsent(library.cacheIdentity, index) ?: index
    }
}
