package io.github.dingyi222666.luaparser.semantic.checker

import io.github.dingyi222666.luaparser.parser.ast.node.ChunkNode
import io.github.dingyi222666.luaparser.semantic.SemanticWorkspaceContext
import io.github.dingyi222666.luaparser.semantic.api.Diagnostic
import io.github.dingyi222666.luaparser.semantic.api.DiagnosticSeverity
import io.github.dingyi222666.luaparser.semantic.binder.BinderPassResult
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationKind
import io.github.dingyi222666.luaparser.semantic.binder.DeclarationOrigin

internal data class CheckedPassWithEvaluator(
    val result: CheckerPassResult,
    val evaluator: ExpressionTypeEvaluator
)

class CheckerPass {
    private data class DiagnosticDedupKey(
        val startLine: Int?,
        val startColumn: Int?,
        val endLine: Int?,
        val endColumn: Int?,
        val severity: DiagnosticSeverity,
        val code: String?,
        val message: String
    )

    internal fun check(
        chunk: ChunkNode,
        binder: BinderPassResult,
        context: SemanticWorkspaceContext = SemanticWorkspaceContext()
    ): CheckerPassResult = checkWithEvaluator(chunk, binder, context).result

    internal fun checkWithEvaluator(
        chunk: ChunkNode,
        binder: BinderPassResult,
        context: SemanticWorkspaceContext = SemanticWorkspaceContext()
    ): CheckedPassWithEvaluator {
        val signatureChecker = FunctionSignatureChecker(binder)
        val evaluator = ExpressionTypeEvaluator(binder, context)
        val returnChecker = ReturnChecker(binder, context, evaluator)
        val declarations = binder.declarationIndex.declarations.filter {
            it.origin != DeclarationOrigin.BUILTIN && (
                it.kind == DeclarationKind.FUNCTION ||
                    it.kind == DeclarationKind.GLOBAL ||
                    it.kind == DeclarationKind.METHOD
                )
        }

        // Fresh expression checker per analyze call so diagnostics never accumulate on reuse.
        val expressionChecker = ExpressionUsageChecker(binder, context, evaluator)
        val expressionMark = kotlin.time.TimeSource.Monotonic.markNow()
        val expressionDiagnostics = expressionChecker.check(chunk)
        val expressionMs = expressionMark.elapsedNow().inWholeMilliseconds
        val signatureMark = kotlin.time.TimeSource.Monotonic.markNow()
        val signatureDiagnostics = buildList {
            declarations.forEach { declaration ->
                addAll(signatureChecker.checkDeclaration(declaration))
                if (declaration.kind == DeclarationKind.FUNCTION || declaration.kind == DeclarationKind.GLOBAL) {
                    addAll(returnChecker.checkDeclaration(declaration))
                }
            }
        }
        val signatureMs = signatureMark.elapsedNow().inWholeMilliseconds
        if (expressionMs > 1_000 || signatureMs > 1_000) {
            println(
                "CHECKER-PERF: expression=${expressionMs}ms signature=${signatureMs}ms " +
                    "declarations=${declarations.size} path=${context.currentPath?.value ?: "?"}"
            )
        }
        val diagnostics = (signatureDiagnostics + expressionDiagnostics)
            .distinctBy { diagnostic ->
                val range = diagnostic.range
                DiagnosticDedupKey(
                    startLine = range?.start?.line,
                    startColumn = range?.start?.column,
                    endLine = range?.end?.line,
                    endColumn = range?.end?.column,
                    severity = diagnostic.severity,
                    code = diagnostic.code,
                    message = diagnostic.message
                )
            }
            .sortedWith(
                compareBy<Diagnostic>(
                    { it.range?.start?.line ?: Int.MAX_VALUE },
                    { it.range?.start?.column ?: Int.MAX_VALUE },
                    { it.severity.ordinal },
                    { it.code ?: "" },
                    { it.message }
                )
            )

        val filteredDiagnostics = DiagnosticSuppressionParser.filterDiagnostics(
            diagnostics = diagnostics,
            comments = binder.commentAttachments
        )

        return CheckedPassWithEvaluator(
            result = CheckerPassResult(
                binder = binder,
                diagnostics = filteredDiagnostics
            ),
            evaluator = evaluator
        )
    }
}

/** Wire-protocol code for an unused local declaration. */
internal const val UNUSED_LOCAL_CODE = "checker.local.unused"
