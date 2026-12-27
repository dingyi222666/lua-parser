package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.parser.ast.node.ConstantNode
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.FunctionDeclaration
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.IndexExpression
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.ReturnStatement
import io.github.dingyi222666.luaparser.parser.ast.node.StringCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableKey
import io.github.dingyi222666.luaparser.parser.ast.node.TableKeyString
import io.github.dingyi222666.luaparser.parser.ast.node.safeParent
import io.github.dingyi222666.luaparser.semantic.SemanticWorkspaceContext
import io.github.dingyi222666.luaparser.semantic.WorkspaceImportedSymbol
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationId
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.types.model.CallableType
import io.github.dingyi222666.luaparser.semantic.types.model.ClassType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceMemberType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaInstanceType
import io.github.dingyi222666.luaparser.semantic.types.model.JavaMemberKind
import io.github.dingyi222666.luaparser.semantic.types.model.ModuleType
import io.github.dingyi222666.luaparser.semantic.types.model.PrimitiveType
import io.github.dingyi222666.luaparser.semantic.types.model.Type
import io.github.dingyi222666.luaparser.semantic.types.model.UnknownType

/**
 * One Lua property key suggested inside an AndroLua layout table (loadlayout context).
 * [detail] is a short human-readable value hint shown next to the completion label.
 */
data class LuaLayoutPropertySuggestion(
    val label: String,
    val detail: String?
)

/**
 * The view class in force at a layout-table position: [sourceName] is the identifier as
 * written in the layout table (extension lookup key), [type] is the resolved class surface.
 */
data class LuaLayoutClassMatch(
    val sourceName: String,
    val type: Type
)

/**
 * Where a `loadlayout(...)` call's layout spec table comes from, kept symbolic at
 * collection time so the one-shot usage walk never resolves types or workspace files.
 */
internal sealed class LoadlayoutLayoutSource {
    class Inline(val table: TableConstructorExpression) : LoadlayoutLayoutSource()
    class LocalTable(val name: String, val from: BaseASTNode) : LoadlayoutLayoutSource()
    class WorkspaceLayout(val path: String) : LoadlayoutLayoutSource()
    class CalleeReturn(val callee: String, val from: BaseASTNode) : LoadlayoutLayoutSource()
}

/**
 * Where the AndroLua runtime registers a loadlayout call's `id="..."` views: a named ids
 * table, the elements of a base table (`_pageids[i]`), or `_G` when no ids table passed.
 */
internal sealed class LoadlayoutIdsSink {
    data class Named(val name: String) : LoadlayoutIdsSink()
    data class Elements(val baseName: String) : LoadlayoutIdsSink()
    object Globals : LoadlayoutIdsSink()
}

internal class LoadlayoutUsage(val sink: LoadlayoutIdsSink, val source: LoadlayoutLayoutSource)

/**
 * AndroLua `loadlayout` / layout-table type & completion support extracted from
 * [ExpressionTypeEvaluator].
 */
internal class LuaLayoutTypeSupport(
    private val binder: BinderPassResult,
    private val workspaceContext: SemanticWorkspaceContext,
    private val evaluateExpression: (ExpressionNode) -> Type,
    private val findVisibleValueDeclaration: (String, Position, ExpressionTypeEvaluator.Context) -> BinderDeclaration?,
    private val localDeclarationInitializer: (BinderDeclaration) -> ExpressionNode?,
    private val functionNodeForDeclaration: (BinderDeclaration) -> FunctionDeclaration?,
    private val resolveLuaJavaImportTarget: (String) -> WorkspaceImportedSymbol?,
    private val androidLuaHydratedSurface: (String) -> Type,
    private val staticTableKeyName: (TableKey) -> String?
) {
    private data class LayoutRow(val table: TableConstructorExpression, val className: String?)

    private val layoutViewClassTypeCache = mutableMapOf<String, Type>()
    private val layoutSuggestionsCache = mutableMapOf<String, List<LuaLayoutPropertySuggestion>>()
    private val loadlayoutIdsTableTypeCache = mutableMapOf<DeclarationId, Type>()
    private var loadlayoutUsages: List<LoadlayoutUsage>? = null
    private val loadlayoutSinkFieldsCache = mutableMapOf<LoadlayoutIdsSink, Map<String, Type>>()
    private var loadlayoutGlobalIdNames: Set<String>? = null
    private val layoutRowsCache = mutableMapOf<TableConstructorExpression, List<LayoutRow>>()

    fun isPotentialLoadlayoutIdsLocal(declaration: BinderDeclaration): Boolean {
        if (declaration.kind != DeclarationKind.LOCAL) {
            return false
        }
        val initializer = localDeclarationInitializer(declaration) ?: return true
        return initializer is TableConstructorExpression
    }

    fun loadlayoutIdsTableType(
        declaration: BinderDeclaration,
        context: ExpressionTypeEvaluator.Context
    ): Type? {
        loadlayoutIdsTableTypeCache[declaration.id]?.let { return it }
        // Only empty/table locals can be AndroLua ids sinks (local ids = {}). Do not scan the
        // AST for every unrelated local — that re-walk was a primary OOM source under android.jar.
        val fields = if (isPotentialLoadlayoutIdsLocal(declaration)) {
            loadlayoutSinkIdFields(LoadlayoutIdsSink.Named(declaration.name), context)
        } else emptyMap()
        if (fields.isEmpty()) {
            return null
        }
        return loadlayoutIdsTableSurface(fields).also { loadlayoutIdsTableTypeCache[declaration.id] = it }
    }

    fun loadlayoutIdsTableSurface(fields: Map<String, Type>): Type =
        ModuleType(
            moduleName = "LuaLayoutIds",
            fields = fields,
            indexSignature = ModuleType.IndexSignature(
                keyType = PrimitiveType.STRING,
                valueType = androidLuaHydratedSurface("AndroidView")
            )
        )

    fun loadlayoutSinkIdFields(
        sink: LoadlayoutIdsSink,
        context: ExpressionTypeEvaluator.Context
    ): Map<String, Type> {
        loadlayoutSinkFieldsCache[sink]?.let { return it }
        val fields = linkedMapOf<String, Type>()
        loadlayoutUsages().forEach { usage ->
            if (usage.sink != sink) return@forEach
            layoutTableFor(usage.source, context)?.let { fields.putAll(layoutIdFields(it)) }
        }
        val frozen = fields.toMap()
        loadlayoutSinkFieldsCache[sink] = frozen
        return frozen
    }

    fun loadlayoutInjectedGlobalNames(): Set<String> {
        loadlayoutGlobalIdNames?.let { return it }
        val names = linkedSetOf<String>()
        val unusedNamesContext = ExpressionTypeEvaluator.Context(lexicalScopeId = binder.scopeGraph.rootScope.id)
        loadlayoutUsages().forEach { usage ->
            if (usage.sink == LoadlayoutIdsSink.Globals) {
                layoutTableFor(usage.source, unusedNamesContext)?.let { table ->
                    forEachLayoutId(table) { id, _ -> names.add(id) }
                }
            }
        }
        loadlayoutGlobalIdNames = names
        return names
    }

    fun isLoadlayoutInjectedGlobal(name: String): Boolean = name in loadlayoutInjectedGlobalNames()

    fun loadlayoutInjectedGlobals(context: ExpressionTypeEvaluator.Context): Map<String, Type> =
        loadlayoutSinkIdFields(LoadlayoutIdsSink.Globals, context)

    fun layoutListenerParameterType(declaration: BinderDeclaration): Type? {
        if (declaration.kind != DeclarationKind.PARAMETER) {
            return null
        }
        val function = resolveOwningFunctionDeclaration(binder, declaration) ?: return null
        val paramIndex = function.params.indexOfFirst { it.name == declaration.name }
        if (paramIndex < 0) return null
        val parent = function.safeParent as? TableKey ?: return null
        val fieldName = when (val key = parent.key) {
            is Identifier -> key.name
            is ConstantNode -> stringLiteralOf(key)
            else -> null
        } ?: return null
        return when (fieldName) {
            "onClick", "onLongClick" ->
                if (paramIndex == 0) androidLuaHydratedSurface("AndroidView") else null
            "onCheckedChange", "onCheckedChanged" -> when (paramIndex) {
                0 -> resolveLayoutViewClassType("CompoundButton").takeIf { it != UnknownType }
                    ?: androidLuaHydratedSurface("AndroidView")
                1 -> PrimitiveType.BOOLEAN
                else -> null
            }
            "onFocusChange" -> when (paramIndex) {
                0 -> androidLuaHydratedSurface("AndroidView")
                1 -> PrimitiveType.BOOLEAN
                else -> null
            }
            "onTouch" -> when (paramIndex) {
                0 -> androidLuaHydratedSurface("AndroidView")
                1 -> resolveLayoutCandidate("android.view.MotionEvent")
                else -> null
            }
            "onKey" -> when (paramIndex) {
                0 -> androidLuaHydratedSurface("AndroidView")
                1 -> PrimitiveType.NUMBER
                2 -> resolveLayoutCandidate("android.view.KeyEvent")
                else -> null
            }
            "onItemClick", "onItemSelected" -> when (paramIndex) {
                0 -> resolveLayoutViewClassType("AdapterView").takeIf { it != UnknownType }
                    ?: androidLuaHydratedSurface("AndroidView")
                1 -> androidLuaHydratedSurface("AndroidView")
                2, 3 -> PrimitiveType.NUMBER
                else -> null
            }
            else -> null
        }
    }

    fun layoutPropertyClassAt(
        root: TableConstructorExpression,
        target: TableConstructorExpression
    ): LuaLayoutClassMatch? =
        layoutRows(root).firstOrNull { it.table === target }?.className
            ?.let { LuaLayoutClassMatch(it, resolveLayoutViewClassType(it)) }

    fun layoutPropertySuggestions(match: LuaLayoutClassMatch): List<LuaLayoutPropertySuggestion> {
        layoutSuggestionsCache[match.sourceName]?.let { return it }
        val members = (match.type as? JavaInstanceType)?.allInstanceMembers().orEmpty()
        val suggestions = linkedMapOf<String, String>()
        members.values.forEach { member ->
            if (member.memberKind != JavaMemberKind.METHOD || !member.memberName.startsWith("set")) {
                return@forEach
            }
            val property = member.memberName.decapitalizeLuaProperty()
            if (property.isEmpty() || property in suggestions) {
                return@forEach
            }
            val signatures = (member.valueType as? CallableType)?.callSignatures.orEmpty()
            val first = signatures.firstOrNull { it.parameters.isNotEmpty() } ?: return@forEach
            suggestions[property] = first.parameters.joinToString(", ") { it.type.displayName }
        }
        suggestions.remove("layoutParams")
        suggestions.remove("id")

        val result = mutableListOf(LuaLayoutPropertySuggestion("id", LAYOUT_ID_DETAIL))
        val memberNames = members.keys
        if ("setImageBitmap" in memberNames || "setImageResource" in memberNames) {
            result += LuaLayoutPropertySuggestion("src", LAYOUT_SRC_DETAIL)
        }
        if ("setAdapter" in memberNames) {
            result += LuaLayoutPropertySuggestion("items", LAYOUT_ITEMS_DETAIL)
        }
        result += LuaLayoutPropertySuggestion("style", LAYOUT_STYLE_DETAIL)
        result += LuaLayoutPropertySuggestion("onClick", LAYOUT_ON_CLICK_DETAIL)
        suggestions.mapTo(result) { (label, detail) -> LuaLayoutPropertySuggestion(label, detail) }
        val known = result.mapTo(hashSetOf()) { it.label }
        layoutPropertyExtensionEntries(match).filterTo(result) { it.label !in known }
        result += LAYOUT_PARAM_SUGGESTION_ITEMS
        layoutSuggestionsCache[match.sourceName] = result
        return result
    }

    private fun layoutPropertyExtensionEntries(match: LuaLayoutClassMatch): List<LuaLayoutPropertySuggestion> {
        val extensions = workspaceContext.layoutPropertyExtensions
        return extensions[match.sourceName]
            ?: (match.type as? JavaInstanceType)?.javaName?.simpleNames?.lastOrNull()
                ?.let(extensions::get)
            ?: emptyList()
    }

    private fun String.decapitalizeLuaProperty(): String {
        if (length < 4) {
            return ""
        }
        val body = substring(3)
        if (body.isEmpty() || !body[0].isUpperCase()) return ""
        if (body.length > 1 && body[1].isUpperCase()) return body
        return body.replaceFirstChar { it.lowercaseChar() }
    }

    private fun resolveLayoutViewClassType(className: String): Type {
        layoutViewClassTypeCache[className]?.let { return it }
        val surface = resolveLayoutCandidate(className)
            ?: LAYOUT_VIEW_DEFAULT_PACKAGES.firstNotNullOfOrNull { pkg ->
                resolveLayoutCandidate("$pkg.$className")
            }
        return (surface ?: UnknownType).also { layoutViewClassTypeCache[className] = it }
    }

    private fun resolveLayoutCandidate(candidate: String): Type? =
        resolveLuaJavaImportTarget(candidate)?.moduleType?.javaInstanceSurface()
            ?.takeIf { it != UnknownType }

    private fun layoutTableFor(
        source: LoadlayoutLayoutSource,
        context: ExpressionTypeEvaluator.Context
    ): TableConstructorExpression? = when (source) {
        is LoadlayoutLayoutSource.Inline -> source.table
        is LoadlayoutLayoutSource.LocalTable -> localTableInitializerFor(source.name, source.from, context)
        is LoadlayoutLayoutSource.WorkspaceLayout -> workspaceContext.workspaceResolver
            ?.workspaceLayoutChunk(source.path)?.let(::topLevelLayoutTable)
        is LoadlayoutLayoutSource.CalleeReturn -> calleeReturnLayoutTable(source.callee, source.from, context)
    }

    private fun localTableInitializerFor(
        name: String,
        from: BaseASTNode,
        context: ExpressionTypeEvaluator.Context
    ): TableConstructorExpression? =
        findVisibleValueDeclaration(name, from.range.start, context)
            ?.let(localDeclarationInitializer) as? TableConstructorExpression

    private fun topLevelLayoutTable(chunk: ChunkNode): TableConstructorExpression? =
        (chunk.body.returnStatement
            ?: chunk.body.statements.filterIsInstance<ReturnStatement>().firstOrNull())
            ?.arguments?.filterIsInstance<TableConstructorExpression>()?.firstOrNull()

    private fun calleeReturnLayoutTable(
        callee: String,
        from: BaseASTNode,
        context: ExpressionTypeEvaluator.Context
    ): TableConstructorExpression? {
        val declaration = findVisibleValueDeclaration(callee, from.range.start, context) ?: return null
        val function = functionNodeForDeclaration(declaration) ?: return null
        val body = function.body ?: return null
        return body.statements.asSequence()
            .filterIsInstance<ReturnStatement>()
            .firstNotNullOfOrNull { it.arguments.filterIsInstance<TableConstructorExpression>().firstOrNull() }
    }

    private fun layoutRows(root: TableConstructorExpression): List<LayoutRow> =
        layoutRowsCache.getOrPut(root) {
            val rows = mutableListOf<LayoutRow>()
            val pending = ArrayDeque<LayoutRow>()
            val visited = mutableSetOf<TableConstructorExpression>()
            pending.addLast(LayoutRow(root, null))
            while (pending.isNotEmpty()) {
                workspaceContext.analysisCheckpoint()
                val (table, inherited) = pending.removeLast()
                if (!visited.add(table)) continue
                val className = table.fields.firstNotNullOfOrNull { field ->
                    if (isLayoutArrayField(field, staticTableKeyName(field))) {
                        (field.value as? Identifier)?.name?.takeIf(::isLayoutClassIdentifier)
                    } else null
                } ?: inherited
                rows += LayoutRow(table, className)
                table.fields.asReversed().forEach { field ->
                    when (val value = field.value) {
                        is TableConstructorExpression -> pending.addLast(LayoutRow(value, className))
                        is CallExpression -> {
                            val rowClass = (effectiveLuaCallBase(value) as? Identifier)?.name ?: className
                            effectiveLuaCallArguments(value).filterIsInstance<TableConstructorExpression>().asReversed()
                                .forEach { pending.addLast(LayoutRow(it, rowClass)) }
                        }
                        else -> Unit
                    }
                }
            }
            rows
        }

    private fun loadlayoutUsages(): List<LoadlayoutUsage> {
        loadlayoutUsages?.let { return it }
        val collected = mutableListOf<LoadlayoutUsage>()
        binder.scopeGraph.calls.forEach { call ->
            val parent = call.safeParent as? CallExpression
            if (parent?.base === call && (call is StringCallExpression || call is TableCallExpression)) return@forEach
            workspaceContext.analysisCheckpoint()
            recordLoadlayoutUsage(call, collected)
        }
        loadlayoutUsages = collected
        return collected
    }

    private fun recordLoadlayoutUsage(node: CallExpression, output: MutableList<LoadlayoutUsage>) {
        val base = effectiveLuaCallBase(node) as? Identifier ?: return
        if (base.name !in LOADLAYOUT_FAMILY_NAMES) {
            return
        }
        val args = effectiveLuaCallArguments(node)
        val sink = when (val second = args.getOrNull(1)) {
            is Identifier -> LoadlayoutIdsSink.Named(second.name)
            is IndexExpression -> (second.base as? Identifier)?.let { LoadlayoutIdsSink.Elements(it.name) }
                ?: LoadlayoutIdsSink.Globals
            else -> LoadlayoutIdsSink.Globals
        }
        val source = when (val first = args.getOrNull(0)) {
            is TableConstructorExpression -> LoadlayoutLayoutSource.Inline(first)
            is Identifier -> LoadlayoutLayoutSource.LocalTable(first.name, first)
            is ConstantNode -> stringLiteralOf(first)?.let { LoadlayoutLayoutSource.WorkspaceLayout(it) } ?: return
            is CallExpression -> (first.base as? Identifier)
                ?.let { LoadlayoutLayoutSource.CalleeReturn(it.name, first) } ?: return
            else -> return
        }
        output.add(LoadlayoutUsage(sink, source))
    }

    private fun layoutIdFields(table: TableConstructorExpression): Map<String, Type> = buildMap {
        forEachLayoutId(table) { id, row ->
            put(id, layoutIdFieldType(row.className?.let(::resolveLayoutViewClassType), row.table))
        }
    }

    private inline fun forEachLayoutId(table: TableConstructorExpression, onId: (String, LayoutRow) -> Unit) {
        layoutRows(table).forEach { row ->
            row.table.fields.forEach { field ->
                if (staticTableKeyName(field) == "id") stringLiteralOf(field.value)?.let { onId(it, row) }
            }
        }
    }

    private fun layoutIdFieldType(viewClassType: Type?, entry: TableConstructorExpression): Type {
        var fieldType: Type = viewClassType ?: androidLuaHydratedSurface("AndroidView")
        entry.fields.forEach { field ->
            val keyName = staticTableKeyName(field) ?: return@forEach
            if (keyName != "adapter" && keyName != "list") {
                return@forEach
            }
            val call = field.value as? CallExpression ?: return@forEach
            val constructorName = (call.base as? Identifier)?.name ?: return@forEach
            if (!constructorName.startsWith("Lua") || !constructorName.endsWith("Adapter")) return@forEach
            val baseEval = runCatching { evaluateExpression(call.base) }.getOrNull()
            val instanceSurface = when (baseEval) {
                is ModuleType -> baseEval.javaInstanceSurface()
                is ClassType -> baseEval.javaClassName?.let { fqcn ->
                    runCatching {
                        workspaceContext.resolveImportTarget?.invoke(fqcn)
                            ?.moduleType
                            ?.javaInstanceSurface()
                    }.getOrNull()
                }
                else -> null
            } ?: return@forEach
            fieldType = when (val current = fieldType) {
                is JavaInstanceType -> current.copy(
                    classType = current.classType.copy(
                        instanceMembers = current.classType.instanceMembers + (
                            keyName to JavaInstanceMemberType(
                                owner = current.classType.javaName,
                                memberName = keyName,
                                valueType = instanceSurface,
                                memberKind = JavaMemberKind.FIELD
                            )
                        )
                    )
                )
                is ClassType -> current.copy(fields = current.fields + (keyName to instanceSurface))
                else -> current
            }
        }
        return fieldType
    }

    private fun isLayoutArrayField(field: TableKey, keyName: String?): Boolean = when {
        field is TableKeyString -> false
        keyName == null -> true
        else -> (field.key as? ConstantNode)?.constantType == ConstantNode.TYPE.INTERGER
    }

    private fun isLikelyAndroidViewClassName(name: String): Boolean {
        if (name.isEmpty() || !name.first().isUpperCase()) {
            return false
        }
        return ANDROID_VIEW_NAME_SUFFIXES.any(name::endsWith) || name in KNOWN_ANDROID_VIEW_SIMPLE_NAMES
    }

    private fun isLayoutClassIdentifier(name: String): Boolean =
        isLikelyAndroidViewClassName(name) || name in workspaceContext.layoutPropertyExtensions

    private companion object {
        val LOADLAYOUT_FAMILY_NAMES = setOf("loadlayout", "loadlayout2", "loadlayout3")

        val LAYOUT_VIEW_DEFAULT_PACKAGES = listOf(
            "android.widget",
            "android.view",
            "android.webkit",
            "com.androlua",
            "androidx.appcompat.widget",
            "androidx.recyclerview.widget",
            "androidx.cardview.widget",
            "androidx.drawerlayout.widget",
            "androidx.viewpager.widget"
        )

        val ANDROID_VIEW_NAME_SUFFIXES = listOf(
            "Layout", "View", "Button", "EditText", "TextView", "ImageView",
            "ListView", "RecyclerView", "ScrollView", "WebView", "CheckBox",
            "RadioButton", "Switch", "ProgressBar", "SeekBar", "Spinner"
        )

        const val LAYOUT_ID_DETAIL = "view id, also registered into the loadlayout root/ids table"
        const val LAYOUT_SRC_DETAIL = "image path or resource for image-bearing views"
        const val LAYOUT_ITEMS_DETAIL = "adapter items: table, function, or resource name"
        const val LAYOUT_STYLE_DETAIL = "style resource or ?attr reference"
        const val LAYOUT_ON_CLICK_DETAIL = "function(view) click callback"
        const val LAYOUT_PARAM_DETAIL = "ViewGroup.LayoutParams key"

        val LAYOUT_PARAM_SUGGESTION_ITEMS = listOf(
            "layout_width" to "-1(fill/match) / -2(wrap) / \"24dp\"",
            "layout_height" to "-1(fill/match) / -2(wrap) / \"24dp\"",
            "layout_margin" to "all-side margin, number or \"8dp\"",
            "layout_marginLeft" to LAYOUT_PARAM_DETAIL,
            "layout_marginTop" to LAYOUT_PARAM_DETAIL,
            "layout_marginRight" to LAYOUT_PARAM_DETAIL,
            "layout_marginBottom" to LAYOUT_PARAM_DETAIL,
            "layout_marginStart" to LAYOUT_PARAM_DETAIL,
            "layout_marginEnd" to LAYOUT_PARAM_DETAIL,
            "layout_weight" to "LinearLayout weight",
            "layout_gravity" to "gravity in parent (left|top|center...)",
            "layout_x" to "absolute x offset",
            "layout_y" to "absolute y offset"
        ).map { (label, detail) -> LuaLayoutPropertySuggestion(label, detail) }

        val KNOWN_ANDROID_VIEW_SIMPLE_NAMES = setOf(
            "View",
            "Button",
            "TextView",
            "EditText",
            "ImageView",
            "ImageButton",
            "ListView",
            "GridView",
            "ScrollView",
            "HorizontalScrollView",
            "LinearLayout",
            "RelativeLayout",
            "FrameLayout",
            "TableLayout",
            "TableRow",
            "CardView",
            "RecyclerView",
            "WebView",
            "CheckBox",
            "RadioButton",
            "RadioGroup",
            "Switch",
            "ProgressBar",
            "SeekBar",
            "Spinner",
            "TabLayout",
            "Toolbar",
            "ViewPager",
            "ViewPager2",
            "DrawerLayout",
            "NestedScrollView",
            "ConstraintLayout",
            "CoordinatorLayout",
            "AppBarLayout",
            "CollapsingToolbarLayout",
            "SwipeRefreshLayout",
            "FloatingActionButton",
            "LuaEditor",
            "LuaWebView",
            "PageView",
            "PullingLayout"
        )
    }
}
