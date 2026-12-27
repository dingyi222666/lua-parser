package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.parser.ast.node.ArrayConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode
import io.github.dingyi222666.luaparser.parser.ast.node.CallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.ConstantNode
import io.github.dingyi222666.luaparser.parser.ast.node.ExpressionNode
import io.github.dingyi222666.luaparser.parser.ast.node.Identifier
import io.github.dingyi222666.luaparser.parser.ast.node.MemberExpression
import io.github.dingyi222666.luaparser.parser.ast.node.StringCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableCallExpression
import io.github.dingyi222666.luaparser.parser.ast.node.TableConstructorExpression
import io.github.dingyi222666.luaparser.parser.ast.node.safeParent
import io.github.dingyi222666.luaparser.parser.compactCallArguments
import io.github.dingyi222666.luaparser.parser.compactCallBase
import io.github.dingyi222666.luaparser.semantic.binder.BinderDeclaration
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin
import io.github.dingyi222666.luaparser.semantic.workspace.splitCreateProxyTargetList

/**
 * Single-pass classification of AndroLua / LuaJava helper callees, shared between
 * [ExpressionTypeEvaluator] and [io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade].
 */
internal enum class LuaJavaHelperKind(val helperName: String) {
    BIND_CLASS("bindClass"),
    NEW("new"),
    NEW_INSTANCE("newInstance"),
    CREATE_PROXY("createProxy"),
    OVERRIDE("override"),
    LOAD_LIB("loadLib"),
    NEW_ARRAY("newArray"),
    CREATE_ARRAY("createArray"),
    GET_CONTEXT("getContext");

    val isClassLoadHelper: Boolean
        get() = this != GET_CONTEXT && this != NEW && this != OVERRIDE

    val allowBareBuiltin: Boolean
        get() = this != NEW && this != OVERRIDE

    companion object {
        fun fromName(name: String): LuaJavaHelperKind? = when (name) {
            "bindClass" -> BIND_CLASS
            "new" -> NEW
            "newInstance" -> NEW_INSTANCE
            "createProxy" -> CREATE_PROXY
            "override" -> OVERRIDE
            "loadLib" -> LOAD_LIB
            "newArray" -> NEW_ARRAY
            "createArray" -> CREATE_ARRAY
            "getContext" -> GET_CONTEXT
            else -> null
        }
    }
}

/**
 * Single owner for the "walk parents until node of type T" ladder, shared by the
 * checker/evaluator and the model layer's ReferenceQueries. Reads [safeParent]
 * directly without throwing/catching [IllegalStateException].
 */
internal inline fun <reified T : BaseASTNode> enclosingAstNodeOf(node: BaseASTNode): T? {
    var current: BaseASTNode? = node
    while (current != null) {
        if (current is T) {
            return current
        }
        current = current.safeParent
    }
    return null
}

/**
 * O(1) direct parent check for string arguments passed to a call expression
 * (`bindClass("...")`, `bindClass "..."`, `loadLib("...", "...")`), avoiding full
 * ancestor walks up to `ChunkNode` on every string literal in a document.
 */
internal fun directEnclosingCallExpression(node: ConstantNode): CallExpression? {
    val parent = node.safeParent ?: return null
    return when (parent) {
        is StringCallExpression -> (parent.safeParent as? CallExpression) ?: parent
        is CallExpression -> parent
        else -> null
    }
}

internal fun stringLiteralOf(expression: BaseASTNode?): String? {
    val constant = expression as? ConstantNode ?: return null
    return constant.takeIf { it.constantType == ConstantNode.TYPE.STRING }?.stringOf()
}

internal fun effectiveLuaCallBase(call: CallExpression): ExpressionNode = call.compactCallBase()

internal fun effectiveLuaCallArguments(call: CallExpression): List<ExpressionNode> = call.compactCallArguments()

internal fun callStringArgumentAt(call: CallExpression, argumentIndex: Int = 0): String? =
    stringLiteralOf(effectiveLuaCallArguments(call).getOrNull(argumentIndex))

internal fun flattenedLuaCallArguments(call: CallExpression): List<ExpressionNode> {
    if (call !is StringCallExpression && call !is TableCallExpression &&
        call.base !is StringCallExpression && call.base !is TableCallExpression
    ) {
        return call.arguments
    }
    return buildList {
        fun appendFrom(expression: ExpressionNode) {
            if (expression !is CallExpression) return
            if (expression is StringCallExpression || expression is TableCallExpression) {
                appendFrom(expression.base)
            } else {
                (expression.base as? StringCallExpression ?: expression.base as? TableCallExpression)?.let(::appendFrom)
            }
            addAll(expression.arguments)
        }
        appendFrom(call)
    }
}

internal fun extractImportCallStringTargets(
    call: CallExpression,
    requireSingleArgument: Boolean = false
): List<String> {
    val arguments = if (requireSingleArgument) effectiveLuaCallArguments(call) else flattenedLuaCallArguments(call)
    val firstArgument = if (requireSingleArgument) arguments.singleOrNull() else arguments.firstOrNull()
    return when (firstArgument) {
        is ConstantNode -> stringLiteralOf(firstArgument)?.let(::listOf).orEmpty()
        is ArrayConstructorExpression -> firstArgument.values.mapNotNull(::stringLiteralOf)
        is TableConstructorExpression -> firstArgument.fields.mapNotNull { stringLiteralOf(it.value) }
        else -> emptyList()
    }
}

internal fun extractCreateProxyTargets(call: CallExpression, flattened: Boolean = false): List<String> {
    // Interface list is the leading string args (comma-lists allowed). Stop at the first
    // non-string argument (implementation table/function) so trailing junk never becomes a target.
    val args = if (flattened) flattenedLuaCallArguments(call) else effectiveLuaCallArguments(call)
    val targets = mutableListOf<String>()
    for (argument in args) {
        val literal = stringLiteralOf(argument) ?: break
        targets += splitCreateProxyTargetList(literal)
    }
    return targets
}

internal fun isLuaJavaOwnerName(name: String, allowCapitalizedAlias: Boolean = false): Boolean =
    name == "luajava" || (allowCapitalizedAlias && name == "LuaJava")

/**
 * TASK-572: Any visible non-builtin binding (local function, local, parameter, free global
 * invent) shadows LuaJava helper surfaces; only true builtin free helpers keep them, so
 * local `function bindClass/createProxy/...` stays ordinary Lua.
 */
internal fun isUnshadowedBuiltinHelperDeclaration(declaration: BinderDeclaration?): Boolean {
    // Null = no visible binding; the builtin helper stays in force.
    if (declaration == null) return true
    if (declaration.origin != DeclarationOrigin.BUILTIN) return false
    // Builtin helpers are never LOCAL/FUNCTION/PARAMETER; reject those kinds defensively
    // so a mis-originated local never re-enters helper typing.
    return declaration.kind != DeclarationKind.LOCAL &&
        declaration.kind != DeclarationKind.FUNCTION &&
        declaration.kind != DeclarationKind.PARAMETER
}
